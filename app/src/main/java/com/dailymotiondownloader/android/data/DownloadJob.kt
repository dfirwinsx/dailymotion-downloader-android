package com.dailymotiondownloader.android.data

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** One resolved video + quality pair queued for download (a single video or one episode). */
data class DownloadJob(
    val info: VideoInfo,
    val quality: VideoQuality,
)

/** Picks the rendition of another episode that matches the quality chosen on the loaded episode. */
internal object QualityMatcher {
    fun match(qualities: List<VideoQuality>, target: VideoQuality): VideoQuality? {
        if (qualities.isEmpty()) return null

        if (target.height > 0) {
            qualities.firstOrNull { it.height == target.height }?.let { return it }
            qualities.filter { it.height > 0 }
                .minByOrNull { abs(it.height - target.height) }
                ?.let { return it }
        }

        if (target.bandwidth > 0) {
            qualities.filter { it.bandwidth > 0 }
                .minByOrNull { abs(it.bandwidth - target.bandwidth) }
                ?.let { return it }
        }

        return qualities.firstOrNull { it.label == target.label } ?: qualities.first()
    }
}

/**
 * Serializes the download queue for the foreground service intent. Only the fields needed to
 * download and name the file are stored, keeping the intent small even for a whole series.
 */
object DownloadJobCodec {
    fun encode(jobs: List<DownloadJob>): String {
        val array = JSONArray()
        for (job in jobs) array.put(encodeJob(job))
        return array.toString()
    }

    fun decode(raw: String?): List<DownloadJob>? {
        if (raw.isNullOrBlank()) return null
        return try {
            val array = JSONArray(raw)
            val jobs = ArrayList<DownloadJob>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val job = decodeJob(obj) ?: continue
                jobs.add(job)
            }
            jobs.ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeJob(job: DownloadJob): JSONObject {
        val info = job.info
        val quality = job.quality
        val infoJson = JSONObject().apply {
            put("id", info.id)
            put("title", info.title)
            put("owner", info.owner)
            put("channel", info.channel)
            put("duration", info.durationSeconds)
            put("thumbnailUrl", info.thumbnailUrl)
            put("pageUrl", info.pageUrl)
            put("description", info.description)
            put("seriesTitle", info.seriesTitle)
            put("episodeNumber", info.episodeNumber)
        }
        val qualityJson = JSONObject().apply {
            put("label", quality.label)
            put("kind", quality.kind)
            put("url", quality.url)
            put("width", quality.width)
            put("height", quality.height)
            put("bandwidth", quality.bandwidth)
            put("codecs", quality.codecs)
        }
        return JSONObject().apply {
            put("info", infoJson)
            put("quality", qualityJson)
        }
    }

    private fun decodeJob(obj: JSONObject): DownloadJob? {
        val infoJson = obj.optJSONObject("info") ?: return null
        val qualityJson = obj.optJSONObject("quality") ?: return null

        val info = VideoInfo(
            id = infoJson.optString("id"),
            title = infoJson.optString("title"),
            owner = infoJson.optString("owner"),
            channel = infoJson.optString("channel"),
            durationSeconds = infoJson.optDouble("duration", 0.0),
            thumbnailUrl = infoJson.optString("thumbnailUrl"),
            pageUrl = infoJson.optString("pageUrl"),
            description = infoJson.optString("description"),
            seriesTitle = infoJson.optString("seriesTitle"),
            episodeNumber = infoJson.optInt("episodeNumber", 0),
        )
        val quality = VideoQuality(
            label = qualityJson.optString("label"),
            kind = qualityJson.optString("kind", "hls"),
            url = qualityJson.optString("url"),
            width = qualityJson.optInt("width"),
            height = qualityJson.optInt("height"),
            bandwidth = qualityJson.optLong("bandwidth"),
            codecs = qualityJson.optString("codecs"),
        ).takeIf { it.url.isNotEmpty() } ?: return null

        return DownloadJob(info = info, quality = quality)
    }
}
