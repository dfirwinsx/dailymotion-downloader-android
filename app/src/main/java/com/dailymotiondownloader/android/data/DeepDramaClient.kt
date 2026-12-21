package com.dailymotiondownloader.android.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/** The HLS configuration embedded in a Deep Drama episode page (`window.ddHls`). */
internal data class DeepDramaConfig(
    val tokenUrl: String,
    val masterHint: String,
    val subtitleUrl: String,
    val language: String,
)

/** The episode-list configuration embedded in a Deep Drama series page (`window.ddEps`). */
internal data class DeepDramaSeriesConfig(
    val episodesUrl: String,
    val cloudUrl: String,
    val count: Int,
    val totalDuration: Double,
    val language: String,
)

internal data class DeepDramaEpisodeList(
    val title: String,
    val episodes: List<VideoEpisode>,
)

/**
 * Resolves deep-drama.net pages. Two page layouts exist:
 *
 *  - Single-episode pages embedding `window.ddHls`: the token endpoint returns a short-lived HLS
 *    master playlist proxied by the site. The segments are MPEG-TS on the original CDN.
 *  - Series pages embedding `window.ddEps`: an episode-list JSON (direct or via the site's cloud
 *    endpoint) lists every episode with a duration and an HLS master playlist URL. The master
 *    playlists are hosted on the video CDN and use HEVC/H.265 video with HE-AAC audio.
 *
 * [DownloadService] downloads the selected playlist and [com.dailymotiondownloader.android.remux.TsRemuxer]
 * converts the MPEG-TS segments into a standard MP4.
 */
class DeepDramaClient(private val client: DailymotionClient) {

    /** Fetches a Deep Drama page and resolves it to a single episode or the first episode of a series. */
    suspend fun getVideoInfo(url: String): VideoInfo = withContext(Dispatchers.IO) {
        val requestedPage = normalizePageUrl(url)

        val (pageHtml, finalPageUri) = client.fetchText(requestedPage, requestedPage, "the Deep Drama page")
        val pageUrl = finalPageUri.toString()
        val page = parsePageMetadata(pageHtml)

        val config = parseConfig(pageHtml)
        if (config != null) {
            return@withContext resolveTokenEpisode(config, page, pageUrl)
        }

        val seriesConfig = parseSeriesConfig(pageHtml)
            ?: throw DailymotionException(
                "This Deep Drama page does not embed a playable stream. It may not be an episode or series page.",
            )

        val list = fetchEpisodeList(seriesConfig, pageUrl)
        val seriesTitle = list.title.ifBlank { page.title.ifBlank { "Deep Drama" } }
        val first = list.episodes.firstOrNull()
            ?: throw DailymotionException("The Deep Drama series page did not list any episodes.")

        buildSeriesEpisodeInfo(pageUrl, page, seriesTitle, list.episodes, first)
    }

    /** Loads the qualities of another episode of the series described by [series]. */
    suspend fun getEpisodeInfo(series: VideoInfo, episode: VideoEpisode): VideoInfo = withContext(Dispatchers.IO) {
        val pageUrl = series.pageUrl
        val seriesTitle = series.seriesTitle.ifBlank { series.title.substringBefore(" — Episode").trim() }
        val page = PageMetadata(seriesTitle, series.thumbnailUrl, series.description)
        buildSeriesEpisodeInfo(pageUrl, page, seriesTitle, series.episodes, episode)
    }

    private suspend fun resolveTokenEpisode(
        config: DeepDramaConfig,
        page: PageMetadata,
        pageUrl: String,
    ): VideoInfo {
        val (tokenText, _) = client.fetchText(config.tokenUrl, pageUrl, "the Deep Drama stream token")
        val streamUrl = parseTokenStreamUrl(tokenText, config.tokenUrl)
            ?: throw DailymotionException("The Deep Drama stream token did not include a playlist URL.")

        val (masterText, masterUri) = client.fetchText(streamUrl, pageUrl, "the HLS playlist")
        val (options, duration) = resolveQualities(masterText, masterUri, pageUrl, 0.0)
        val episodeId = episodeId(config, pageUrl)

        return VideoInfo(
            id = episodeId,
            title = page.title.ifBlank { "Deep Drama $episodeId" },
            owner = "Deep Drama",
            channel = "",
            durationSeconds = duration,
            thumbnailUrl = page.thumbnailUrl,
            pageUrl = pageUrl,
            description = page.description,
            qualities = options,
        )
    }

    private suspend fun buildSeriesEpisodeInfo(
        pageUrl: String,
        page: PageMetadata,
        seriesTitle: String,
        episodes: List<VideoEpisode>,
        episode: VideoEpisode,
    ): VideoInfo {
        val (masterText, masterUri) = client.fetchText(
            episode.streamUrl,
            pageUrl,
            "the Deep Drama HLS playlist",
        )
        val (options, probedDuration) = resolveQualities(
            masterText,
            masterUri,
            pageUrl,
            episode.durationSeconds,
        )

        val slug = seriesSlug(pageUrl)
        val padded = episode.number.toString().padStart(2, '0')

        return VideoInfo(
            id = "$slug-e$padded",
            title = "$seriesTitle — Episode $padded",
            owner = "Deep Drama",
            channel = "",
            durationSeconds = if (episode.durationSeconds > 0) episode.durationSeconds else probedDuration,
            thumbnailUrl = page.thumbnailUrl,
            pageUrl = pageUrl,
            description = page.description,
            qualities = options,
            seriesTitle = seriesTitle,
            episodes = episodes,
            episodeNumber = episode.number,
        )
    }

    private suspend fun resolveQualities(
        masterText: String,
        masterUri: URI,
        pageUrl: String,
        durationHint: Double,
    ): Pair<List<VideoQuality>, Double> {
        val options = mutableListOf<VideoQuality>()
        var duration = durationHint

        if (HlsPlaylist.isMasterPlaylist(masterText)) {
            val variants = HlsPlaylist.parseMaster(masterText, masterUri)
            if (variants.isEmpty()) {
                throw DailymotionException("The Deep Drama HLS playlist did not list any playable rendition.")
            }

            for (variant in variants.sortedWith(
                compareByDescending<HlsVariant> { it.height }.thenByDescending { it.bandwidth },
            )) {
                options.add(
                    VideoQuality(
                        label = variantLabel(variant),
                        kind = "hls",
                        url = variant.uri.toString(),
                        width = variant.width,
                        height = variant.height,
                        bandwidth = variant.bandwidth,
                        codecs = variant.codecs,
                    ),
                )
            }

            // The master playlist does not carry a duration; the smallest media playlist is quick
            // to read and contains the sum of all segment durations. Series pages already provide
            // the duration in their episode list, so no probe is needed there.
            if (duration <= 0.0) {
                val probe = variants.minByOrNull { it.bandwidth } ?: variants.first()
                try {
                    val (mediaText, mediaUri) = client.fetchText(
                        probe.uri.toString(),
                        pageUrl,
                        "the HLS media playlist",
                    )
                    val media = HlsPlaylist.parseMedia(mediaText, mediaUri)
                    duration = media.totalDuration
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Duration is decorative; the download still works without it.
                }
            }
        } else {
            val media = HlsPlaylist.parseMedia(masterText, masterUri)
            if (media.segments.isEmpty()) {
                throw DailymotionException("The Deep Drama HLS playlist did not contain any segments.")
            }
            duration = if (duration > 0) duration else media.totalDuration
            options.add(
                VideoQuality(
                    label = "Auto · HLS",
                    kind = "hls",
                    url = masterUri.toString(),
                    width = 0,
                    height = 0,
                    bandwidth = 0,
                    codecs = "",
                ),
            )
        }

        return options to duration
    }

    private suspend fun fetchEpisodeList(
        config: DeepDramaSeriesConfig,
        pageUrl: String,
    ): DeepDramaEpisodeList {
        val sources = listOf(config.cloudUrl, config.episodesUrl)
            .filter { it.isNotBlank() }
            .distinct()
        if (sources.isEmpty()) {
            throw DailymotionException("The Deep Drama series page did not include an episode list URL.")
        }

        var failure: Exception? = null
        for (source in sources) {
            try {
                val (text, uri) = client.fetchText(source, pageUrl, "the Deep Drama episode list")
                val parsed = parseEpisodeList(text, uri)
                    ?: throw DailymotionException("The Deep Drama episode list could not be read.")
                if (parsed.episodes.isEmpty()) {
                    throw DailymotionException("The Deep Drama series did not list any playable episodes.")
                }
                return parsed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
            }
        }

        throw failure ?: DailymotionException("Could not load the Deep Drama episode list.")
    }

    companion object {
        private const val EXAMPLE_URL = "https://www.deep-drama.net/e/prison-daddys-obsession/"

        private val ddHlsRegex = Regex(
            """window\.ddHls\s*=\s*(\{.*?\})\s*;""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
        private val ddEpsRegex = Regex(
            """window\.ddEps\s*=\s*(\{.*?\})\s*;""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
        private val metaTagRegex = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val attributeRegex = Regex(
            """([A-Za-z_:][-A-Za-z0-9_:.]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))""",
        )
        private val h1Regex = Regex("""<h1[^>]*>(.*?)</h1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val titleRegex = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val heroPosterRegex = Regex("""<img\b[^>]*id=["']xr-hero-poster["'][^>]*>""", RegexOption.IGNORE_CASE)
        private val episodeIdRegex = Regex("""/(?:token|hd)/(\d+)""")
        private val siteSuffixRegex = Regex("""\s*[|–—-]\s*Deep Drama\s*$""", RegexOption.IGNORE_CASE)

        internal data class PageMetadata(
            val title: String,
            val thumbnailUrl: String,
            val description: String,
        )

        /** True when [input] points at a Deep Drama page under `/e/` (episode or series). */
        fun isDeepDramaUrl(input: String): Boolean {
            val uri = parseUri(input) ?: return false
            val host = normalizeHost(uri.host) ?: return false
            if (!isDeepDramaHost(host)) return false
            return (uri.path ?: "").startsWith("/e/")
        }

        /**
         * Validates a Deep Drama URL and returns a canonical page URL with a trailing slash,
         * which the site's token endpoint expects in the Referer header.
         */
        fun normalizePageUrl(input: String): String {
            val uri = parseUri(input)
                ?: throw IllegalArgumentException("That does not look like a Deep Drama URL.")
            val host = normalizeHost(uri.host)
                ?: throw IllegalArgumentException("That does not look like a Deep Drama URL.")

            if (!isDeepDramaHost(host)) {
                throw IllegalArgumentException("Unsupported URL. Use a Deep Drama link like $EXAMPLE_URL")
            }

            val path = uri.path ?: ""
            if (!path.startsWith("/e/") || path.length <= 3) {
                throw IllegalArgumentException("Unsupported URL. Use a Deep Drama episode or series link like $EXAMPLE_URL")
            }

            val scheme = if (uri.scheme.isNullOrBlank()) "https" else uri.scheme.lowercase(Locale.ROOT)
            val normalizedPath = if (path.endsWith("/")) path else "$path/"
            val query = uri.rawQuery?.let { "?$it" } ?: ""
            return "$scheme://$host$normalizedPath$query"
        }

        /** Extracts the `window.ddHls` JSON object embedded in a single-episode page. */
        internal fun parseConfig(html: String): DeepDramaConfig? {
            val match = ddHlsRegex.find(html) ?: return null
            val json = try {
                JSONObject(match.groupValues[1])
            } catch (_: Exception) {
                return null
            }

            val token = json.optString("token").trim()
            if (token.isEmpty()) return null

            return DeepDramaConfig(
                tokenUrl = token,
                masterHint = json.optString("url").trim(),
                subtitleUrl = json.optString("vtt").trim(),
                language = json.optString("lang").trim(),
            )
        }

        /** Extracts the `window.ddEps` JSON object embedded in a series landing page. */
        internal fun parseSeriesConfig(html: String): DeepDramaSeriesConfig? {
            val match = ddEpsRegex.find(html) ?: return null
            val json = try {
                JSONObject(match.groupValues[1])
            } catch (_: Exception) {
                return null
            }

            val url = json.optString("url").trim()
            val cloud = json.optString("cloud").trim()
            if (url.isEmpty() && cloud.isEmpty()) return null

            val total = json.optDouble("total", 0.0)
            return DeepDramaSeriesConfig(
                episodesUrl = url,
                cloudUrl = cloud,
                count = json.optInt("count", 0),
                totalDuration = if (total.isFinite() && total > 0) total else 0.0,
                language = json.optString("lang").trim(),
            )
        }

        /** Parses the episode-list JSON used by series pages (`title` + `episodes[{n,d,src}]`). */
        internal fun parseEpisodeList(
            jsonText: String,
            baseUri: URI = URI("https://www.deep-drama.net/"),
        ): DeepDramaEpisodeList? {
            val root = try {
                JSONObject(jsonText)
            } catch (_: Exception) {
                return null
            }

            val array = root.optJSONArray("episodes") ?: return null
            val episodes = ArrayList<VideoEpisode>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val number = item.optInt("n", i + 1).takeIf { it > 0 } ?: (i + 1)
                val rawDuration = item.optDouble("d", 0.0)
                val duration = if (rawDuration.isFinite() && rawDuration > 0) rawDuration else 0.0
                val reference = item.optString("src").trim()
                val streamUrl = resolveStreamUrl(reference, baseUri) ?: continue
                episodes.add(VideoEpisode(number = number, durationSeconds = duration, streamUrl = streamUrl))
            }
            episodes.sortBy { it.number }

            return DeepDramaEpisodeList(root.optString("title").trim(), episodes)
        }

        /** Reads the temporary HLS playlist URL from the token endpoint's JSON response. */
        internal fun parseTokenStreamUrl(jsonText: String, tokenUrl: String): String? {
            val json = try {
                JSONObject(jsonText)
            } catch (_: Exception) {
                return null
            }

            val src = json.optString("src").trim()
            if (src.isNotEmpty()) return src
            val direct = json.optString("direct").trim()
            return direct.ifEmpty { null }
        }

        /** Reads the title, thumbnail and description from the page's meta tags and heading. */
        internal fun parsePageMetadata(html: String): PageMetadata {
            val metas = parseMetaTags(html)

            fun meta(vararg keys: String): String {
                for (key in keys) {
                    val value = metas[key.lowercase(Locale.ROOT)]
                    if (!value.isNullOrBlank()) return value
                }
                return ""
            }

            val h1 = h1Regex.find(html)?.groupValues?.get(1)
                ?.let { DailymotionClient.cleanDescription(it) }
                .orEmpty()
            val titleTag = titleRegex.find(html)?.groupValues?.get(1)
                ?.let { DailymotionClient.cleanDescription(it) }
                .orEmpty()

            var title = h1.ifBlank { meta("og:title", "twitter:title") }
            if (title.isBlank()) title = titleTag
            title = siteSuffixRegex.replace(title, "").trim()

            var thumbnail = meta("og:image", "twitter:image")
            if (thumbnail.isBlank()) {
                val posterTag = heroPosterRegex.find(html)?.value
                if (posterTag != null) {
                    val attrs = parseAttributes(posterTag)
                    val dataSrc = attrs["data-src"].orEmpty()
                    val src = attrs["src"].orEmpty()
                    thumbnail = dataSrc.takeUnless { it.startsWith("data:", ignoreCase = true) } ?: src
                }
            }
            thumbnail = thumbnail.trim()

            val description = DailymotionClient.cleanDescription(
                meta("og:description", "twitter:description", "description"),
            )

            return PageMetadata(title, thumbnail, description)
        }

        internal fun variantLabel(variant: HlsVariant): String {
            val res = if (variant.width > 0 && variant.height > 0) {
                "${variant.width}×${variant.height}"
            } else {
                "Auto"
            }
            val rate = when {
                variant.bandwidth >= 1_000_000 ->
                    String.format(Locale.US, "%.1f Mbps", variant.bandwidth / 1_000_000.0)
                variant.bandwidth > 0 ->
                    String.format(Locale.US, "%.0f kbps", variant.bandwidth / 1000.0)
                else -> ""
            }
            val codec = when {
                variant.codecs.contains("hvc1", ignoreCase = true) ||
                    variant.codecs.contains("hev1", ignoreCase = true) -> "HEVC"
                variant.codecs.contains("avc1", ignoreCase = true) -> "H.264"
                else -> ""
            }
            return listOf(res, rate, codec, "HLS").filter { it.isNotEmpty() }.joinToString(" · ")
        }

        private fun episodeId(config: DeepDramaConfig, pageUrl: String): String {
            val fromToken = episodeIdRegex.find(config.tokenUrl)?.groupValues?.get(1)
            if (!fromToken.isNullOrEmpty()) return fromToken
            val fromHint = episodeIdRegex.find(config.masterHint)?.groupValues?.get(1)
            if (!fromHint.isNullOrEmpty()) return fromHint

            val slug = try {
                URI(pageUrl).path.orEmpty().trim('/').substringAfterLast('/')
            } catch (_: Exception) {
                ""
            }
            return slug.ifEmpty { "deepdrama" }
        }

        private fun seriesSlug(pageUrl: String): String {
            val slug = try {
                URI(pageUrl).path.orEmpty().trim('/').substringAfterLast('/')
            } catch (_: Exception) {
                ""
            }
            return slug.ifEmpty { "deepdrama" }
        }

        private fun resolveStreamUrl(reference: String, baseUri: URI): String? {
            if (reference.isEmpty()) return null
            return try {
                val uri = URI(reference)
                if (uri.isAbsolute) uri.toString() else baseUri.resolve(uri)?.toString()
            } catch (_: Exception) {
                null
            }
        }

        private fun parseMetaTags(html: String): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            for (match in metaTagRegex.findAll(html)) {
                val attrs = parseAttributes(match.value)
                val key = (attrs["property"] ?: attrs["name"] ?: attrs["itemprop"])?.lowercase(Locale.ROOT)
                val content = attrs["content"]
                if (!key.isNullOrEmpty() && content != null && result[key] == null) {
                    result[key] = HtmlText.decode(content)
                }
            }
            return result
        }

        private fun parseAttributes(tag: String): Map<String, String> {
            val result = HashMap<String, String>()
            for (match in attributeRegex.findAll(tag)) {
                val name = match.groupValues[1].lowercase(Locale.ROOT)
                val value = match.groupValues[2].ifEmpty { match.groupValues[3] }.ifEmpty { match.groupValues[4] }
                result.putIfAbsent(name, value)
            }
            return result
        }

        private fun parseUri(input: String): URI? {
            val text = input.trim()
            if (text.isEmpty()) return null
            val withScheme = if (text.contains("://")) text else "https://$text"
            return try {
                URI(withScheme)
            } catch (_: Exception) {
                null
            }
        }

        private fun normalizeHost(host: String?): String? =
            host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

        private fun isDeepDramaHost(host: String): Boolean =
            host == "deep-drama.net" || host.endsWith(".deep-drama.net") ||
                host == "deep-drama.com" || host.endsWith(".deep-drama.com")
    }
}
