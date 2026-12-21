package com.dailymotiondownloader.android.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

/**
 * One request shape used when talking to Dailymotion's CDN. When the CDN refuses a request
 * (typically HTTP 403), the client tries the next profile before giving up.
 */
data class RequestProfile(
    val name: String,
    val useHttp2: Boolean,
    val sendOrigin: Boolean,
    val rootReferer: Boolean = false,
)

/**
 * Resolves Dailymotion video pages to metadata and a list of downloadable qualities
 * using Dailymotion's public player metadata endpoint and the HLS master playlist.
 */
class DailymotionClient {
    private val dispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 32
    }
    private val connectionPool = ConnectionPool(32, 5, TimeUnit.MINUTES)
    private val cookieJar = MemoryCookieJar()

    /**
     * Primary client. Forces HTTP/1.1 with ALPN "http/1.1". Dailymotion's CDN (Cloudflare)
     * rejects some clients that do not negotiate ALPN properly with HTTP 403 (X-Error-Code: E005).
     */
    private val client: OkHttpClient = buildClient(forceHttp1 = true)

    /**
     * Fallback client that lets OkHttp negotiate HTTP/2 (ALPN h2). Some networks / edge nodes
     * answer HTTP/1.1 requests from mobile clients with 403, while browser-like HTTP/2 succeeds.
     */
    private val http2Client: OkHttpClient = buildClient(forceHttp1 = false)

    private fun buildClient(forceHttp1: Boolean): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .cookieJar(cookieJar)
            // Prefer IPv4: signed CDN URLs can be bound to the address family used to fetch the
            // metadata, and mobile networks often route IPv6 through a different egress address.
            .dns(PreferIpv4Dns)
            .connectionPool(connectionPool)
            .dispatcher(dispatcher)
        if (forceHttp1) builder.protocols(listOf(Protocol.HTTP_1_1))
        return builder.build()
    }

    fun close() {
        try {
            dispatcher.executorService.shutdown()
            connectionPool.evictAll()
        } catch (_: Exception) {
            // Best effort.
        }
    }

    /** Aborts in-flight requests so a cancelled download is not stuck in a socket read. */
    fun cancelAll() {
        try {
            dispatcher.cancelAll()
        } catch (_: Exception) {
            // Best effort.
        }
    }

    /**
     * Base request builder carrying the browser-like headers Dailymotion's CDN expects.
     * [profile] selects one of the fallback strategies used when the CDN refuses a request.
     */
    fun requestBuilder(
        url: String,
        referer: String? = null,
        profile: RequestProfile = requestProfiles.first(),
    ): Request.Builder {
        val actualReferer = when {
            profile.rootReferer && isDailymotionHost(url) -> "https://www.dailymotion.com/"
            referer != null -> referer
            else -> null
        }
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", DefaultUserAgent)
            .header("Accept", "*/*")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("sec-fetch-dest", "empty")
            .header("sec-fetch-mode", "cors")
            .header("sec-fetch-site", fetchSite(url, actualReferer))
            .header("sec-ch-ua", "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"")
            .header("sec-ch-ua-mobile", "?0")
            .header("sec-ch-ua-platform", "\"Windows\"")
        // Only Dailymotion's own hosts accept a Dailymotion Origin. Deep Drama's HLS proxy
        // rejects any foreign Origin with HTTP 403, so other hosts must not receive one.
        if (profile.sendOrigin && isDailymotionHost(url)) {
            builder.header("Origin", "https://www.dailymotion.com")
        }
        if (actualReferer != null) builder.header("Referer", actualReferer)
        return builder
    }

    /**
     * Value for the `Sec-Fetch-Site` header. Deep Drama's HLS endpoints refuse requests marked
     * `cross-site` with HTTP 403 even when the Referer is its own page, so the header has to
     * follow the actual Referer host.
     */
    private fun fetchSite(url: String, referer: String?): String {
        if (referer == null) return "cross-site"
        val target = hostOf(url) ?: return "cross-site"
        val source = hostOf(referer) ?: return "cross-site"
        return when {
            target == source -> "same-origin"
            target.endsWith(".$source") || source.endsWith(".$target") -> "same-site"
            else -> "cross-site"
        }
    }

    private fun hostOf(url: String): String? = try {
        URI(url).host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    /**
     * Sends a request with a per-request timeout that is independent from the caller's
     * cancellation. Returns as soon as the response headers arrive.
     */
    suspend fun send(request: Request, timeoutMs: Long, useHttp2: Boolean = false): Response {
        val activeClient = if (useHttp2) http2Client else client
        val call = activeClient.newCall(request)
        return try {
            withTimeout(timeoutMs) { call.await() }
        } catch (e: TimeoutCancellationException) {
            throw TimeoutException("${request.url.host} did not respond within ${timeoutMs / 1000} seconds.")
        }
    }

    /**
     * Compact description of an unsuccessful response (Cloudflare/Dailymotion error headers and a
     * short body excerpt) so the UI can show why the CDN refused the request.
     */
    fun describeHttpFailure(response: Response): String {
        val parts = mutableListOf<String>()
        response.header("server")?.let { parts += "server=$it" }
        response.header("x-error-code")?.let { parts += "error=$it" }
        response.header("cf-mitigated")?.let { parts += "cf-mitigated=$it" }
        response.header("content-type")?.substringBefore(';')?.trim()?.let {
            if (it.isNotEmpty()) parts += "type=$it"
        }
        val body = try {
            response.peekBody(2048).string()
        } catch (_: Exception) {
            ""
        }
        val clean = body.replace(Regex("\\s+"), " ").trim().take(160)
        if (clean.isNotEmpty()) parts += "body=$clean"
        return parts.joinToString(", ")
    }

    /**
     * Downloads a playlist (or any text resource) and returns it together with the final
     * (redirected) URI. A refused request (403) is retried with every request profile (plain,
     * without Origin, HTTP/2, root Referer) and then once more after a pause, since rate limits
     * are transient.
     */
    suspend fun fetchText(
        url: String,
        referer: String,
        what: String = "the stream playlist",
    ): Pair<String, URI> {
        var failure: Exception? = null
        val diagnostics = LinkedHashSet<String>()
        val maxAttempts = requestProfiles.size * 2

        for (attempt in 0 until maxAttempts) {
            val profile = requestProfiles[attempt % requestProfiles.size]
            var retryable = false
            var statusCode = 0

            try {
                val request = requestBuilder(url, referer, profile).build()
                send(request, 30_000, profile.useHttp2).use { response ->
                    if (response.isSuccessful) {
                        val body = response.body?.string() ?: ""
                        return body to response.request.url.toUri()
                    }

                    statusCode = response.code
                    val detail = describeHttpFailure(response)
                    if (detail.isNotEmpty()) diagnostics.add("${profile.name}: $detail")

                    val base = when (statusCode) {
                        403 -> "The video server refused $what (HTTP 403). It may be rate-limiting or blocking this connection — wait a few seconds and try again."
                        429 -> "The video server is rate-limiting requests (HTTP 429). Wait a few seconds and try again."
                        else -> "HTTP $statusCode while loading $what."
                    }
                    val suffix = if (diagnostics.isEmpty()) "" else " [${diagnostics.joinToString(" || ")}]"
                    failure = DailymotionException(base + suffix, statusCode)
                    retryable = statusCode == 403 || statusCode == 429 || statusCode >= 500
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TimeoutException) {
                failure = e
                retryable = true
            } catch (e: IOException) {
                currentCoroutineContext().ensureActiveOrThrow()
                failure = e
                retryable = true
            }

            if (!retryable) throw failure ?: IOException("Could not load the stream playlist.")

            if (attempt + 1 < maxAttempts) {
                val pauseMs = if (statusCode == 403 && attempt % requestProfiles.size == requestProfiles.size - 1) {
                    900L
                } else {
                    350L * ((attempt % requestProfiles.size) + 1)
                }
                delay(pauseMs + Random.nextLong(0, 150))
            }
        }
        throw failure ?: IOException("Could not load the stream playlist.")
    }

    /** Fetches the video metadata and resolves all available qualities. */
    suspend fun getVideoInfo(url: String): VideoInfo = withContext(Dispatchers.IO) {
        val id = extractVideoId(url)
        val pageUrl = "https://www.dailymotion.com/video/$id"
        val metadataUrl = "https://www.dailymotion.com/player/metadata/video/${URLEncoder.encode(id, "UTF-8")}"

        val request = Request.Builder()
            .url(metadataUrl)
            .header("User-Agent", DefaultUserAgent)
            .header("Referer", pageUrl)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()

        val json = send(request, 25_000).use { response ->
            when {
                response.code == 404 -> throw DailymotionException("Video '$id' was not found on Dailymotion.", 404)
                !response.isSuccessful -> throw DailymotionException(
                    "Dailymotion returned HTTP ${response.code} while loading video info.", response.code
                )
                else -> response.body?.string() ?: ""
            }
        }

        val (info, hlsUrls) = parseMetadata(json, id, pageUrl)

        if (hlsUrls.isEmpty() && info.qualities.isEmpty()) {
            val mode = if (info.durationSeconds <= 0) "live or unavailable" else "not downloadable"
            throw DailymotionException(
                "No downloadable stream was found for '$id' ($mode). The video may be private, geo-blocked or password protected."
            )
        }

        val options = mutableListOf<VideoQuality>()
        val seen = HashSet<String>()

        fun addUnique(quality: VideoQuality) {
            if (seen.add(quality.url)) options.add(quality)
        }

        options.addAll(info.qualities)
        info.qualities.forEach { seen.add(it.url) }

        for (hlsUrl in hlsUrls) {
            try {
                val (text, finalUri) = fetchText(hlsUrl, pageUrl)

                if (!HlsPlaylist.isMasterPlaylist(text)) {
                    addUnique(VideoQuality("Auto · HLS", "hls", finalUri.toString(), 0, 0, 0, ""))
                    continue
                }

                val variants = HlsPlaylist.parseMaster(text, finalUri)
                if (variants.isEmpty()) {
                    addUnique(VideoQuality("Auto · HLS", "hls", finalUri.toString(), 0, 0, 0, ""))
                    continue
                }

                for (variant in variants.sortedWith(compareByDescending<HlsVariant> { it.height }.thenByDescending { it.bandwidth })) {
                    val res = if (variant.width > 0 && variant.height > 0) "${variant.width}×${variant.height}" else "Auto"
                    val rate = if (variant.bandwidth >= 1_000_000) {
                        String.format(Locale.US, "%.1f Mbps", variant.bandwidth / 1_000_000.0)
                    } else {
                        String.format(Locale.US, "%.0f kbps", variant.bandwidth / 1000.0)
                    }
                    val label = if (variant.bandwidth > 0) "$res · $rate · HLS" else "$res · HLS"
                    addUnique(VideoQuality(label, "hls", variant.uri.toString(), variant.width, variant.height, variant.bandwidth, variant.codecs))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // If the master playlist cannot be read, still offer the raw HLS URL as a fallback.
                addUnique(VideoQuality("Auto · HLS", "hls", hlsUrl, 0, 0, 0, ""))
            }
        }

        val sorted = options.sortedWith(compareByDescending<VideoQuality> { it.height }.thenByDescending { it.bandwidth })
        info.copy(qualities = sorted)
    }

    /** Downloads a thumbnail (decorative) and returns null when it is unavailable. */
    suspend fun fetchThumbnail(url: String, referer: String? = null): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val actualReferer = referer?.takeIf { it.isNotBlank() } ?: "https://www.dailymotion.com/"
            val request = requestBuilder(url, actualReferer).build()
            send(request, 15_000).use { response ->
                if (!response.isSuccessful) return@withContext null
                val bytes = response.body?.bytes()
                if (bytes == null || bytes.isEmpty()) null else bytes
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val DefaultUserAgent =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        /**
         * Request shapes tried in order when the CDN refuses a request: plain browser-like
         * headers first, then without Origin, then the same two over HTTP/2.
         */
        internal val requestProfiles = listOf(
            RequestProfile("standard", useHttp2 = false, sendOrigin = true),
            RequestProfile("no-origin", useHttp2 = false, sendOrigin = false),
            RequestProfile("http2", useHttp2 = true, sendOrigin = true),
            RequestProfile("http2-root-referer", useHttp2 = true, sendOrigin = true, rootReferer = true),
        )

        private val bareIdRegex = Regex("^[A-Za-z0-9]{4,24}$")
        private val xIdRegex = Regex("^x[0-9A-Za-z]+$")

        /** True for Dailymotion page and CDN hosts, which expect the Dailymotion Origin header. */
        private fun isDailymotionHost(url: String): Boolean {
            val host = try {
                URI(url).host?.lowercase(Locale.ROOT)
            } catch (_: Exception) {
                null
            } ?: return false

            return host == "dailymotion.com" || host.endsWith(".dailymotion.com") ||
                host == "dmcdn.net" || host.endsWith(".dmcdn.net")
        }

        /** Extracts the Dailymotion video id from a page URL, embed URL, short link or bare id. */
        fun extractVideoId(input: String): String {
            if (input.isBlank()) throw IllegalArgumentException("Enter a Dailymotion video URL.")

            var text = input.trim()
            if (bareIdRegex.matches(text)) return text.lowercase(Locale.ROOT)

            if (!text.contains("://")) text = "https://$text"

            val uri = try {
                URI(text)
            } catch (_: Exception) {
                throw IllegalArgumentException("That does not look like a Dailymotion URL.")
            }

            val host = (uri.host ?: "").lowercase(Locale.ROOT)
            if (host.isEmpty()) throw IllegalArgumentException("That does not look like a Dailymotion URL.")
            val segments = (uri.path ?: "").split('/').filter { it.isNotEmpty() }

            if (host == "dai.ly" || host.endsWith(".dai.ly")) {
                if (segments.isNotEmpty()) return segments[0].lowercase(Locale.ROOT)
            }

            if (host == "dailymotion.com" || host.endsWith(".dailymotion.com")) {
                for (i in 0 until segments.size - 1) {
                    if (segments[i].equals("video", ignoreCase = true)) {
                        return segments[i + 1].lowercase(Locale.ROOT)
                    }
                }
                for (segment in segments) {
                    if (xIdRegex.matches(segment)) return segment.lowercase(Locale.ROOT)
                }
            }

            throw IllegalArgumentException("Unsupported URL. Use a link like https://www.dailymotion.com/video/xc1j2zu")
        }

        internal fun parseMetadata(json: String, id: String, pageUrl: String): Pair<VideoInfo, List<String>> {
            val hlsUrls = mutableListOf<String>()
            val root = try {
                JSONObject(json)
            } catch (_: JSONException) {
                throw DailymotionException("Unexpected response from Dailymotion.")
            }

            var title = decodeHtml(getString(root, "title")).trim()
            if (title.isEmpty()) title = "Dailymotion video $id"

            var owner = ""
            val ownerObj = root.optJSONObject("owner")
            if (ownerObj != null) {
                owner = decodeHtml(getString(ownerObj, "screenname")).trim()
                if (owner.isEmpty()) owner = decodeHtml(getString(ownerObj, "username")).trim()
            }

            var thumbnail = ""
            val thumbs = root.optJSONObject("thumbnails")
            if (thumbs != null) {
                for (size in listOf("1080", "720", "480", "360", "240", "180")) {
                    val candidate = getString(thumbs, size)
                    if (candidate.isNotEmpty()) {
                        thumbnail = candidate
                        break
                    }
                }
                if (thumbnail.isEmpty()) {
                    val keys = thumbs.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = thumbs.opt(key)
                        if (value is String) {
                            thumbnail = value
                            break
                        }
                    }
                }
            }

            val description = cleanDescription(getString(root, "description"))
            val options = mutableListOf<VideoQuality>()

            val qualities = root.optJSONObject("qualities")
            if (qualities != null) {
                val qualityKeys = qualities.keys()
                while (qualityKeys.hasNext()) {
                    val qualityName = qualityKeys.next()
                    val array: JSONArray = qualities.optJSONArray(qualityName) ?: continue
                    for (i in 0 until array.length()) {
                        val entry = array.optJSONObject(i) ?: continue
                        val type = getString(entry, "type")
                        val streamUrl = getString(entry, "url")
                        if (streamUrl.isEmpty()) continue

                        if (type.contains("mpegurl", ignoreCase = true)) {
                            if (!hlsUrls.contains(streamUrl)) hlsUrls.add(streamUrl)
                        } else if (type.startsWith("video/", ignoreCase = true)) {
                            val height = qualityName.toIntOrNull() ?: 0
                            val label = if (height > 0) "${height}p · MP4 (progressive)" else "MP4 (progressive)"
                            options.add(VideoQuality(label, "mp4", streamUrl, 0, height, 0, type))
                        }
                    }
                }
            }

            val info = VideoInfo(
                id = id,
                title = title,
                owner = owner,
                channel = getString(root, "channel"),
                durationSeconds = getDouble(root, "duration"),
                thumbnailUrl = thumbnail,
                pageUrl = pageUrl,
                description = description,
                qualities = options,
            )
            return info to hlsUrls
        }

        internal fun cleanDescription(raw: String): String {
            if (raw.isEmpty()) return ""
            var text = Regex("<\\s*br\\s*/?\\s*>", RegexOption.IGNORE_CASE).replace(raw, " ")
            text = Regex("<[^>]+>").replace(text, " ")
            text = decodeHtml(text)
            text = text.replace('\u00A0', ' ')
            text = Regex("\\s+").replace(text, " ")
            return text.trim()
        }

        private fun getString(element: JSONObject, name: String): String {
            if (!element.has(name) || element.isNull(name)) return ""
            return when (val value = element.opt(name)) {
                is String -> value
                is Number -> value.toString()
                else -> ""
            }
        }

        private fun getDouble(element: JSONObject, name: String): Double {
            if (!element.has(name) || element.isNull(name)) return 0.0
            return when (val value = element.opt(name)) {
                is Number -> value.toDouble()
                is String -> value.toDoubleOrNull() ?: 0.0
                else -> 0.0
            }
        }

        private fun decodeHtml(input: String): String = HtmlText.decode(input)
    }
}

/** In-memory cookie jar so the `v1st`/`dmvk` cookies set by the metadata endpoint reach the CDN. */
private class MemoryCookieJar : CookieJar {
    private val cookies = mutableListOf<Cookie>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        synchronized(this.cookies) {
            for (cookie in cookies) {
                this.cookies.removeAll {
                    it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path
                }
                if (cookie.expiresAt > System.currentTimeMillis()) this.cookies.add(cookie)
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        synchronized(cookies) {
            cookies.removeAll { it.expiresAt <= now }
            return cookies.filter { it.matches(url) }
        }
    }
}

/** Resolves addresses with IPv4 first, keeping IPv6 as a fallback if no IPv4 address connects. */
private object PreferIpv4Dns : Dns {
    override fun lookup(hostname: String): List<java.net.InetAddress> =
        Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
}

private fun kotlin.coroutines.CoroutineContext.ensureActiveOrThrow() {
    if (!isActive) throw CancellationException("The coroutine was cancelled.")
}

private fun okhttp3.HttpUrl.toUri(): URI = URI(toString())

private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isCancelled) return
            cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isCancelled) {
                response.close()
                return
            }
            cont.resume(response) { _, _, _ -> response.close() }
        }
    })
}
