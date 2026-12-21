package com.dailymotiondownloader.android.data

import java.io.File

/** One downloadable rendition of a video: either an HLS playlist or a progressive MP4 file. */
data class VideoQuality(
    val label: String,
    val kind: String,
    val url: String,
    val width: Int,
    val height: Int,
    val bandwidth: Long,
    val codecs: String,
)

/** One episode of a series landing page (Deep Drama multi-episode dramas). */
data class VideoEpisode(
    val number: Int,
    val durationSeconds: Double = 0.0,
    val streamUrl: String = "",
)

data class VideoInfo(
    val id: String = "",
    val title: String = "",
    val owner: String = "",
    val channel: String = "",
    val durationSeconds: Double = 0.0,
    val thumbnailUrl: String = "",
    val pageUrl: String = "",
    val description: String = "",
    val qualities: List<VideoQuality> = emptyList(),
    /** Series title when this video is one episode of a multi-episode series. */
    val seriesTitle: String = "",
    /** All episodes of the series, ordered by [VideoEpisode.number]. */
    val episodes: List<VideoEpisode> = emptyList(),
    /** Episode number of the currently selected [qualities], or 0 for a single video. */
    val episodeNumber: Int = 0,
)

enum class DownloadPhase { PREPARING, DOWNLOADING, REMUXING, SAVING }

data class DownloadProgress(
    val phase: DownloadPhase,
    val fraction: Double,
    val bytes: Long,
    val bytesPerSecond: Double,
    val etaSeconds: Double?,
    val detail: String,
)

class DownloadResult(
    val outputFile: File,
    val bytes: Long,
    /** True when the file is a raw concatenated fMP4 (or TS) rather than a standard remuxed MP4. */
    val isFragmented: Boolean,
    val warning: String?,
    val segments: Int,
    val durationSeconds: Double,
    val width: Int,
    val height: Int,
)

/** HTTP error that still carries the status code, so callers can decide whether to retry. */
class HttpStatusException(val code: Int, message: String) : java.io.IOException(message)

/** Error raised for problems that should be shown directly to the user. */
class DailymotionException(message: String, val statusCode: Int? = null, cause: Throwable? = null) :
    java.io.IOException(message, cause)
