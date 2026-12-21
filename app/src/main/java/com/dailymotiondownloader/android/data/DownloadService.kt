package com.dailymotiondownloader.android.data

import com.dailymotiondownloader.android.remux.Fmp4Remuxer
import com.dailymotiondownloader.android.remux.TsRemuxer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.util.Locale
import kotlin.math.min
import kotlin.random.Random

/**
 * Cooperative pause/resume switch for a running download. The download coroutine calls
 * [checkpoint] between segments and while streaming bytes; when paused it simply suspends
 * in place, keeping the partial file and all progress so the transfer can resume instantly.
 */
class DownloadControl {
    @Volatile
    private var paused = false

    val isPaused: Boolean get() = paused

    fun pause() {
        paused = true
    }

    fun resume() {
        paused = false
    }

    /** Suspends the calling coroutine while paused; returns immediately when running. */
    suspend fun checkpoint() {
        while (paused) {
            currentCoroutineContext().ensureActive()
            delay(120)
        }
    }
}

class DownloadOptions(
    val outputDirectory: File,
    val concurrency: Int = 8,
    val maxRetries: Int = 4,
    val remuxToMp4: Boolean = true,
    /** Overrides the generated file name (without extension). Used by tests. */
    val fileNameOverride: String? = null,
    /** Only download the first N HLS segments. Used to test the pipeline quickly. */
    val maxSegments: Int? = null,
    /** Optional pause/resume switch checked while the transfer runs. */
    val control: DownloadControl? = null,
)

/**
 * Downloads videos from Dailymotion and Deep Drama. Supports progressive MP4 files, fragmented
 * MP4 HLS streams (joined and remuxed into a standard MP4 by [Fmp4Remuxer]) and MPEG-TS HLS
 * streams (joined and remuxed into a standard MP4 by [TsRemuxer]).
 */
class DownloadService(private val client: DailymotionClient) {

    suspend fun download(
        info: VideoInfo,
        quality: VideoQuality,
        options: DownloadOptions,
        progress: ((DownloadProgress) -> Unit)? = null,
        log: ((String) -> Unit)? = null,
    ): DownloadResult = withContext(Dispatchers.IO) {
        if (options.outputDirectory.path.isBlank()) {
            throw IllegalArgumentException("An output directory is required.")
        }

        if (!options.outputDirectory.exists() && !options.outputDirectory.mkdirs()) {
            throw IOException("Could not create the output folder: ${options.outputDirectory.path}")
        }

        // Series titles already contain the episode number ("Series - Episode 01"), so the ID
        // suffix would only be redundant there. Other videos keep the ID to avoid collisions.
        val baseName = options.fileNameOverride ?: if (info.episodeNumber > 0) {
            sanitizeFileName(info.title)
        } else {
            "${sanitizeFileName(info.title)} [${info.id}]"
        }
        val referer = info.pageUrl.ifBlank { "https://www.dailymotion.com/" }

        if (quality.kind.equals("mp4", ignoreCase = true)) {
            downloadProgressive(info, quality, baseName, options, referer, progress, log)
        } else {
            downloadHls(info, quality, baseName, options, referer, progress, log)
        }
    }

    // ------------------------------------------------------------------ progressive MP4

    private suspend fun downloadProgressive(
        info: VideoInfo,
        quality: VideoQuality,
        baseName: String,
        options: DownloadOptions,
        referer: String,
        progress: ((DownloadProgress) -> Unit)?,
        log: ((String) -> Unit)?,
    ): DownloadResult {
        val finalFile = uniqueFile(options.outputDirectory, baseName, ".mp4")
        val partFile = File(finalFile.path + ".part")

        progress?.invoke(DownloadProgress(DownloadPhase.PREPARING, 0.0, 0, 0.0, null, "Connecting…"))
        log?.invoke("Downloading progressive MP4: ${quality.label}")

        try {
            val request = client.requestBuilder(quality.url, referer).build()
            client.send(request, 30_000).use { response ->
                if (!response.isSuccessful) {
                    throw IOException(
                        "The video server returned HTTP ${response.code}. The link may have expired — fetch the info again.",
                    )
                }

                val body = response.body ?: throw IOException("The video server returned an empty response.")
                val total = body.contentLength()
                var received = 0L
                val startNs = System.nanoTime()
                var lastReportNs = 0L

                FileOutputStream(partFile).use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            options.control?.checkpoint()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            received += read

                            val now = System.nanoTime()
                            if (now - lastReportNs >= 150_000_000L) {
                                lastReportNs = now
                                val seconds = maxOf(0.05, (now - startNs) / 1_000_000_000.0)
                                val speed = received / seconds
                                val eta = if (total > 0 && speed > 0) {
                                    maxOf(0L, total - received) / speed
                                } else {
                                    null
                                }
                                val fraction = if (total > 0) (received.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
                                progress?.invoke(
                                    DownloadProgress(
                                        DownloadPhase.DOWNLOADING,
                                        fraction,
                                        received,
                                        speed,
                                        eta,
                                        if (total > 0) {
                                            "${formatBytes(received)} / ${formatBytes(total)}"
                                        } else {
                                            formatBytes(received)
                                        },
                                    ),
                                )
                            }
                        }
                    }
                }

                moveReplacing(partFile, finalFile)
                log?.invoke("Saved progressive MP4 (${formatBytes(received)}).")

                return DownloadResult(
                    outputFile = finalFile,
                    bytes = received,
                    isFragmented = false,
                    warning = null,
                    segments = 1,
                    durationSeconds = info.durationSeconds,
                    width = quality.width,
                    height = quality.height,
                )
            }
        } catch (e: CancellationException) {
            partFile.delete()
            throw e
        } catch (e: Throwable) {
            partFile.delete()
            throw e
        }
    }

    // ------------------------------------------------------------------ HLS

    private suspend fun downloadHls(
        info: VideoInfo,
        quality: VideoQuality,
        baseName: String,
        options: DownloadOptions,
        referer: String,
        progress: ((DownloadProgress) -> Unit)?,
        log: ((String) -> Unit)?,
    ): DownloadResult {
        progress?.invoke(DownloadProgress(DownloadPhase.PREPARING, 0.0, 0, 0.0, null, "Resolving playlist…"))

        var (playlistText, playlistUri) = client.fetchText(quality.url, referer)
        var audioCodecs = quality.codecs

        if (HlsPlaylist.isMasterPlaylist(playlistText)) {
            val variants = HlsPlaylist.parseMaster(playlistText, playlistUri)
            if (variants.isEmpty()) {
                throw IllegalStateException("The HLS master playlist did not list any playable variant.")
            }

            val chosen = variants.sortedWith(
                compareByDescending<HlsVariant> { if (it.height == quality.height) 1 else 0 }
                    .thenByDescending { it.height }
                    .thenByDescending { it.bandwidth },
            ).first()

            log?.invoke("Master playlist offers ${variants.size} variant(s); using ${describeVariant(chosen)}.")
            if (audioCodecs.isBlank()) audioCodecs = chosen.codecs
            val fetched = client.fetchText(chosen.uri.toString(), referer)
            playlistText = fetched.first
            playlistUri = fetched.second
        }

        val playlist = HlsPlaylist.parseMedia(playlistText, playlistUri)

        if (playlist.isEncrypted) {
            throw UnsupportedOperationException(
                "This stream is encrypted (${playlist.encryptionMethod}); encrypted streams are not supported.",
            )
        }

        if (playlist.isLive) {
            throw UnsupportedOperationException("This is a live stream. Only recorded (VOD) videos are supported.")
        }

        if (playlist.segments.isEmpty()) {
            throw IllegalStateException("The stream playlist did not contain any segments.")
        }

        var segments: List<URI> = playlist.segments
        val limit = options.maxSegments
        if (limit != null && limit > 0 && limit < segments.size) {
            segments = segments.take(limit)
        }

        val isFmp4 = playlist.isFragmentedMp4 || playlist.initUri != null
        // TS streams are remuxed to a standard MP4 when remuxing is enabled; if that fails the
        // finished stream is saved as .ts instead (see the fallback below).
        val extension = if (isFmp4 || options.remuxToMp4) ".mp4" else ".ts"
        val finalFile = uniqueFile(options.outputDirectory, baseName, extension)
        val partFile = File(finalFile.path + ".part")

        log?.invoke(
            "HLS playlist: ${segments.size} segment(s), ${formatDuration(playlist.totalDuration)}, " +
                if (isFmp4) "fragmented MP4 (H.264/AAC)" else "MPEG-TS",
        )

        val concurrency = options.concurrency.coerceIn(1, 16)
        val window = (concurrency * 2).coerceIn(4, 32)
        val gate = Semaphore(concurrency)

        options.control?.checkpoint()

        var initBytes: ByteArray? = null
        if (playlist.initUri != null) {
            initBytes = downloadBytesWithRetry(
                playlist.initUri!!,
                referer,
                "init ${fileName(playlist.initUri!!)}",
                options.maxRetries,
                30_000,
            )
        }

        var totalBytes = 0L
        var writtenSegments = 0
        val segmentCount = segments.size

        try {
            FileOutputStream(partFile).use { output ->
                if (initBytes != null && initBytes.isNotEmpty()) {
                    output.write(initBytes)
                    totalBytes += initBytes.size
                }

                val pending = HashMap<Int, kotlinx.coroutines.Deferred<ByteArray>>()
                var nextToStart = 0
                var nextToWrite = 0
                val startNs = System.nanoTime()
                var lastReportNs = 0L

                coroutineScope {
                    while (nextToWrite < segmentCount) {
                        currentCoroutineContext().ensureActive()
                        options.control?.checkpoint()

                        while (nextToStart < segmentCount && nextToStart - nextToWrite < window) {
                            val index = nextToStart++
                            pending[index] = async {
                                downloadSegment(segments[index], referer, gate, options.maxRetries)
                            }
                        }

                        val current = nextToWrite
                        val data = pending.remove(current)!!.await()
                        options.control?.checkpoint()

                        output.write(data)
                        totalBytes += data.size
                        nextToWrite++
                        writtenSegments = nextToWrite

                        val now = System.nanoTime()
                        if (nextToWrite == segmentCount || now - lastReportNs >= 120_000_000L) {
                            lastReportNs = now
                            val seconds = maxOf(0.05, (now - startNs) / 1_000_000_000.0)
                            val speed = totalBytes / seconds
                            val eta = if (nextToWrite >= 3 && nextToWrite < segmentCount) {
                                seconds / nextToWrite * (segmentCount - nextToWrite)
                            } else {
                                null
                            }

                            progress?.invoke(
                                DownloadProgress(
                                    DownloadPhase.DOWNLOADING,
                                    nextToWrite.toDouble() / segmentCount,
                                    totalBytes,
                                    speed,
                                    eta,
                                    "Segment $nextToWrite / $segmentCount",
                                ),
                            )
                        }
                    }
                }

                output.flush()
            }
        } catch (e: CancellationException) {
            partFile.delete()
            throw e
        } catch (e: Throwable) {
            partFile.delete()
            throw e
        }

        log?.invoke("Downloaded $writtenSegments segment(s), ${formatBytes(totalBytes)}.")

        // ---- finish the file
        if (isFmp4 && options.remuxToMp4) {
            val remuxFile = File(finalFile.path + ".tmp")
            progress?.invoke(
                DownloadProgress(DownloadPhase.REMUXING, 0.0, totalBytes, 0.0, null, "Building standard MP4…"),
            )

            try {
                val context = currentCoroutineContext()
                val job = context[Job]

                val summary = Fmp4Remuxer.remux(
                    inputFile = partFile,
                    outputFile = remuxFile,
                    progress = { fraction ->
                        val clamped = fraction.coerceIn(0.0, 1.0)
                        progress?.invoke(
                            DownloadProgress(
                                DownloadPhase.REMUXING,
                                clamped,
                                totalBytes,
                                0.0,
                                null,
                                "Remuxing ${(clamped * 100).toInt()}%",
                            ),
                        )
                    },
                    log = log,
                    isCancelled = { job != null && !job.isActive },
                )

                partFile.delete()
                moveReplacing(remuxFile, finalFile)
                log?.invoke(
                    "Remux complete: ${summary.width}×${summary.height}, " +
                        "${summary.videoSamples} video / ${summary.audioSamples} audio samples, " +
                        formatDuration(summary.durationSeconds) + ".",
                )

                return DownloadResult(
                    outputFile = finalFile,
                    bytes = totalBytes,
                    isFragmented = false,
                    warning = null,
                    segments = writtenSegments,
                    durationSeconds = summary.durationSeconds,
                    width = summary.width,
                    height = summary.height,
                )
            } catch (e: CancellationException) {
                remuxFile.delete()
                partFile.delete()
                throw e
            } catch (e: Exception) {
                remuxFile.delete()
                log?.invoke("Remux failed: ${e.message}")
                log?.invoke("Falling back to the concatenated fragmented MP4 (plays in VLC, MPV and Chrome).")

                if (partFile.exists()) {
                    moveReplacing(partFile, finalFile)
                    return DownloadResult(
                        outputFile = finalFile,
                        bytes = totalBytes,
                        isFragmented = true,
                        warning = "The built-in remux failed, so the video was saved as a fragmented MP4. " +
                            "VLC, MPV and Chrome can play it.",
                        segments = writtenSegments,
                        durationSeconds = info.durationSeconds,
                        width = quality.width,
                        height = quality.height,
                    )
                }

                throw IOException("Remux failed and the partial download is no longer available: ${e.message}", e)
            }
        }

        if (!isFmp4 && options.remuxToMp4) {
            val remuxFile = File(finalFile.path + ".tmp")
            progress?.invoke(
                DownloadProgress(DownloadPhase.REMUXING, 0.0, totalBytes, 0.0, null, "Building standard MP4…"),
            )

            try {
                val context = currentCoroutineContext()
                val job = context[Job]

                val summary = TsRemuxer.remux(
                    inputFile = partFile,
                    outputFile = remuxFile,
                    progress = { fraction ->
                        val clamped = fraction.coerceIn(0.0, 1.0)
                        progress?.invoke(
                            DownloadProgress(
                                DownloadPhase.REMUXING,
                                clamped,
                                totalBytes,
                                0.0,
                                null,
                                "Remuxing ${(clamped * 100).toInt()}%",
                            ),
                        )
                    },
                    log = log,
                    audioCodecs = audioCodecs,
                    isCancelled = { job != null && !job.isActive },
                )

                partFile.delete()
                moveReplacing(remuxFile, finalFile)
                log?.invoke(
                    "Remux complete: ${summary.width}×${summary.height}, " +
                        "${summary.videoSamples} video / ${summary.audioSamples} audio samples, " +
                        formatDuration(summary.durationSeconds) + ".",
                )

                return DownloadResult(
                    outputFile = finalFile,
                    bytes = totalBytes,
                    isFragmented = false,
                    warning = null,
                    segments = writtenSegments,
                    durationSeconds = summary.durationSeconds,
                    width = summary.width,
                    height = summary.height,
                )
            } catch (e: CancellationException) {
                remuxFile.delete()
                partFile.delete()
                throw e
            } catch (e: Exception) {
                remuxFile.delete()
                log?.invoke("MPEG-TS remux failed: ${e.message}")
                log?.invoke("Saving the MPEG-TS stream as .ts instead (plays in VLC and most players).")

                if (partFile.exists()) {
                    val tsFile = uniqueFile(options.outputDirectory, baseName, ".ts")
                    moveReplacing(partFile, tsFile)
                    return DownloadResult(
                        outputFile = tsFile,
                        bytes = totalBytes,
                        isFragmented = true,
                        warning = "The MPEG-TS stream could not be converted to MP4 (${e.message}). " +
                            "It was saved as a .ts file instead.",
                        segments = writtenSegments,
                        durationSeconds = playlist.totalDuration,
                        width = quality.width,
                        height = quality.height,
                    )
                }

                throw IOException("MPEG-TS remux failed and the partial download is no longer available: ${e.message}", e)
            }
        }

        moveReplacing(partFile, finalFile)

        val warning: String?
        if (isFmp4) {
            warning = "Saved without remuxing (fragmented MP4). VLC, MPV and Chrome can play it; " +
                "enable remuxing for a standard MP4."
            log?.invoke("Saved as fragmented MP4 (remux disabled).")
        } else {
            warning = "The stream is MPEG-TS; it was saved as .ts without converting to MP4."
            log?.invoke("Saved as MPEG-TS (.ts).")
        }

        return DownloadResult(
            outputFile = finalFile,
            bytes = totalBytes,
            isFragmented = true,
            warning = warning,
            segments = writtenSegments,
            durationSeconds = playlist.totalDuration,
            width = quality.width,
            height = quality.height,
        )
    }

    private suspend fun downloadSegment(
        uri: URI,
        referer: String,
        gate: Semaphore,
        maxRetries: Int,
    ): ByteArray {
        var lastError: Exception? = null

        for (attempt in 0..maxRetries) {
            currentCoroutineContext().ensureActive()

            try {
                return downloadBytes(uri, referer, 45_000, gate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpStatusException) {
                when (e.code) {
                    404, 410 -> throw IOException("Segment not found on the server (HTTP ${e.code}).", e)
                    401, 403 -> throw IOException(
                        "The video server rejected the request (HTTP ${e.code}). " +
                            "The stream link may have expired — fetch the info again. " +
                            (e.message ?: ""),
                        e,
                    )

                    else -> lastError = e
                }
            } catch (e: Exception) {
                lastError = e
            }

            if (attempt < maxRetries) {
                val delayMs = min(8000L, 500L * (1L shl attempt)) + Random.nextLong(0, 200)
                delay(delayMs)
            }
        }

        currentCoroutineContext().ensureActive()
        throw IOException(
            "Segment download failed after ${maxRetries + 1} attempts: ${lastError?.message}",
            lastError,
        )
    }

    private suspend fun downloadBytesWithRetry(
        uri: URI,
        referer: String,
        what: String,
        maxRetries: Int,
        timeoutMs: Long,
    ): ByteArray {
        var lastError: Exception? = null

        for (attempt in 0..maxRetries) {
            currentCoroutineContext().ensureActive()

            try {
                return downloadBytes(uri, referer, timeoutMs, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt < maxRetries) {
                    val delayMs = min(6000L, 500L * (1L shl attempt)) + Random.nextLong(0, 200)
                    delay(delayMs)
                }
            }
        }

        currentCoroutineContext().ensureActive()
        throw IOException(
            "Could not download $what after ${maxRetries + 1} attempts: ${lastError?.message}",
            lastError,
        )
    }

    private suspend fun downloadBytes(
        uri: URI,
        referer: String,
        timeoutMs: Long,
        gate: Semaphore?,
    ): ByteArray {
        if (gate != null) gate.acquire()

        try {
            val diagnostics = LinkedHashSet<String>()
            val profiles = DailymotionClient.requestProfiles

            for (profile in profiles) {
                val request = client.requestBuilder(uri.toString(), referer, profile).build()
                client.send(request, timeoutMs, profile.useHttp2).use { response ->
                    if (!response.isSuccessful) {
                        val detail = client.describeHttpFailure(response)
                        if (detail.isNotEmpty()) diagnostics.add("${profile.name}: $detail")

                        // Only 403 is worth retrying with another request profile (HEAD/GET
                        // with different headers or HTTP/2); other statuses are reported as-is.
                        if (response.code != 403) {
                            throw HttpStatusException(
                                response.code,
                                "HTTP ${response.code} for ${fileName(uri)}",
                            )
                        }
                        return@use
                    }

                    val body = response.body ?: throw IOException("${fileName(uri)} returned an empty response.")
                    val contentLength = body.contentLength()
                    val capacity = if (contentLength in 1L..(64L * 1024 * 1024)) contentLength.toInt() else 256 * 1024
                    val memory = ByteArrayOutputStream(capacity)

                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read > 0) memory.write(buffer, 0, read)
                        }
                    }

                    val bytes = memory.toByteArray()
                    if (bytes.isEmpty()) {
                        throw IOException("${fileName(uri)} returned an empty response.")
                    }

                    return bytes
                }
            }

            val suffix = if (diagnostics.isEmpty()) "" else " [${diagnostics.joinToString(" || ")}]"
            throw HttpStatusException(
                403,
                "HTTP 403 for ${fileName(uri)} (refused with all ${profiles.size} request variants)$suffix",
            )
        } finally {
            gate?.release()
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun describeVariant(variant: HlsVariant): String {
        val res = if (variant.width > 0) "${variant.width}×${variant.height}" else "auto"
        return if (variant.bandwidth > 0) {
            "$res @ ${String.format(Locale.US, "%.0f", variant.bandwidth / 1000.0)} kbps"
        } else {
            res
        }
    }

    companion object {
        private val INVALID_FILE_CHARS = "\\/:*?\"<>|"

        fun sanitizeFileName(name: String): String {
            if (name.isBlank()) return "video"

            val cleaned = buildString(name.length) {
                for (c in name) {
                    append(if (c in INVALID_FILE_CHARS || c.code < 32) ' ' else c)
                }
            }

            var result = cleaned.split(' ').filter { it.isNotEmpty() }.joinToString(" ")
            result = result.trim().trimEnd('.', ' ')
            if (result.length > 100) result = result.substring(0, 100).trimEnd()
            return result.ifEmpty { "video" }
        }

        fun uniqueFile(directory: File, baseName: String, extension: String): File {
            var candidate = File(directory, baseName + extension)
            var i = 1
            while (candidate.exists()) {
                candidate = File(directory, "$baseName ($i)$extension")
                i++
            }
            return candidate
        }

        private fun moveReplacing(from: File, to: File) {
            if (to.exists()) to.delete()
            if (from.renameTo(to)) return
            from.copyTo(to, overwrite = true)
            from.delete()
        }

        private fun fileName(uri: URI): String {
            val path = uri.path ?: return uri.toString()
            val name = path.substringAfterLast('/')
            return name.ifEmpty { path }
        }

        fun formatBytes(bytes: Long): String = when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
            else -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
        }

        fun formatDuration(seconds: Double): String {
            if (seconds.isNaN() || seconds.isInfinite() || seconds <= 0) return "00:00"

            val roundedMillis = Math.round(seconds * 1000.0)
            val totalSeconds = roundedMillis / 1000
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val secs = totalSeconds % 60

            return if (hours >= 1) {
                String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
            } else {
                String.format(Locale.US, "%02d:%02d", minutes, secs)
            }
        }
    }
}
