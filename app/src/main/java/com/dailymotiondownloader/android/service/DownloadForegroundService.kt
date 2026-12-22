package com.dailymotiondownloader.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.dailymotiondownloader.android.MainActivity
import com.dailymotiondownloader.android.data.DailymotionClient
import com.dailymotiondownloader.android.data.DownloadControl
import com.dailymotiondownloader.android.data.DownloadFolders
import com.dailymotiondownloader.android.data.DownloadJob
import com.dailymotiondownloader.android.data.DownloadJobCodec
import com.dailymotiondownloader.android.data.DownloadOptions
import com.dailymotiondownloader.android.data.DownloadPhase
import com.dailymotiondownloader.android.data.DownloadProgress
import com.dailymotiondownloader.android.data.DownloadResult
import com.dailymotiondownloader.android.data.DownloadService
import com.dailymotiondownloader.android.data.DownloadSession
import com.dailymotiondownloader.android.data.OutputPublisher
import com.dailymotiondownloader.android.data.PublishedFile
import com.dailymotiondownloader.android.data.SessionFailure
import com.dailymotiondownloader.android.data.SessionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * Runs a download as a foreground service so it keeps going when the app is minimized,
 * the screen is off or the activity is recreated. Progress is published through
 * [DownloadSession] and mirrored in an ongoing notification that offers pause/resume/cancel.
 */
class DownloadForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var control = DownloadControl()
    private var client: DailymotionClient? = null
    private var downloader: DownloadService? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotificationNs = 0L
    private var pausable = true
    private var treeName: String? = null
    private var cancelled = false
    private var cancelRequested = false

    // Current position in a multi-episode queue (1-based). Zero while idle.
    private var batchIndex = 0
    private var batchTotal = 0
    private var batchEpisode = 0

    private val notifications: NotificationManager
        get() = getSystemService(NotificationManager::class.java)

    override fun onCreate() {
        super.onCreate()
        createChannel()
        client = DailymotionClient()
        downloader = DownloadService(client!!)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_PAUSE -> handlePause()
            ACTION_RESUME -> handleResume()
            ACTION_CANCEL -> handleCancel()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        client?.close()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ start

    private fun handleStart(intent: Intent) {
        if (job?.isActive == true) {
            DownloadSession.appendLog("A download is already running.")
            return
        }

        val jobs = DownloadJobCodec.decode(intent.getStringExtra(EXTRA_JOBS))
        if (jobs.isNullOrEmpty()) {
            DownloadSession.appendLog("Could not start the download: missing video information.")
            // startForegroundService() requires startForeground() even when we bail out.
            startForegroundCompat(
                buildNotification(DownloadSession.state.value, indeterminate = true),
            )
            stopForegroundCompat(removeNotification = true)
            stopSelf()
            return
        }

        val remuxToMp4 = intent.getBooleanExtra(EXTRA_REMUX, true)
        val treeUri = intent.getStringExtra(EXTRA_TREE_URI)
        val concurrency = intent.getIntExtra(EXTRA_CONCURRENCY, 8)
        treeName = intent.getStringExtra(EXTRA_TREE_NAME)

        control = DownloadControl()
        pausable = true
        cancelled = false
        cancelRequested = false
        batchIndex = 0
        batchTotal = jobs.size
        batchEpisode = 0
        DownloadSession.reset(sessionTitle(jobs))
        acquireWakeLock()

        startForegroundCompat(
            buildNotification(DownloadSession.state.value, indeterminate = true),
        )
        appendStartLog(jobs)

        job = scope.launch {
            runBatch(jobs, remuxToMp4, treeUri, concurrency)
        }
    }

    private fun sessionTitle(jobs: List<DownloadJob>): String {
        val first = jobs.first().info
        if (jobs.size <= 1) return first.title
        val series = first.seriesTitle.ifBlank { first.title }
        return "$series · ${jobs.size} episodes"
    }

    private fun appendStartLog(jobs: List<DownloadJob>) {
        if (jobs.size > 1) {
            DownloadSession.appendLog(
                "Starting batch download: ${jobs.size} episodes → ${destinationLabel()}",
            )
            val first = jobs.first()
            DownloadSession.appendLog(
                "“${first.info.seriesTitle.ifBlank { first.info.title }}” · ${first.quality.label}",
            )
            return
        }

        val job = jobs.first()
        DownloadSession.appendLog("Starting download: ${job.quality.label} → ${destinationLabel()}")
        DownloadSession.appendLog(
            "“${job.info.title}” · ${job.quality.kind.uppercase(Locale.US)} · " +
                DownloadService.formatDuration(job.info.durationSeconds),
        )
    }

    // ------------------------------------------------------------------ download pipeline

    private suspend fun runBatch(
        jobs: List<DownloadJob>,
        remuxToMp4: Boolean,
        treeUri: String?,
        concurrency: Int,
    ) {
        val workDir = workDirectory()
        workDir.mkdirs()
        workDir.listFiles()?.forEach { it.delete() }

        val jobCount = jobs.size
        val publisher = OutputPublisher(this)
        val saved = ArrayList<PublishedFile>()
        val warnings = ArrayList<String>()
        val failures = ArrayList<String>()
        var totalBytes = 0L
        var totalDuration = 0.0
        var anyFragmented = false
        var lastResult: DownloadResult? = null

        // Satu folder baru per sesi unduhan: judul seri untuk batch episode, judul video untuk
        // unduhan tunggal. Semua file sesi ini disimpan ke folder tersebut.
        val firstInfo = jobs.first().info
        val folderName = publisher.uniqueFolderName(
            DownloadFolders.baseName(
                title = firstInfo.title,
                seriesTitle = firstInfo.seriesTitle,
                episodeCount = jobCount,
            ),
            treeUri,
        )
        DownloadSession.appendLog("New folder: ${destinationLabel()}/$folderName")

        try {
            for ((index, job) in jobs.withIndex()) {
                // Between episodes: honour a pause before starting the next one.
                control.checkpoint()
                batchIndex = index + 1
                batchEpisode = job.info.episodeNumber

                if (jobCount > 1) {
                    DownloadSession.appendLog(
                        "Episode ${job.info.episodeNumber} ($batchIndex/$jobCount): ${job.quality.label}",
                    )
                    DownloadSession.update {
                        it.copy(
                            phaseText = "Preparing…",
                            fraction = 0f,
                            percentText = "",
                            progressDetail = batchPrefix(),
                            footerStatus = "Downloading…",
                        )
                    }
                    notifyThrottled(force = true)
                }

                try {
                    val options = DownloadOptions(
                        outputDirectory = workDir,
                        concurrency = concurrency,
                        remuxToMp4 = remuxToMp4,
                        control = control,
                    )

                    val result = downloader!!.download(
                        info = job.info,
                        quality = job.quality,
                        options = options,
                        progress = { onProgress(it) },
                        log = { DownloadSession.appendLog(it) },
                    )

                    control.resume()
                    DownloadSession.appendLog("Saving to ${destinationLabel()}/$folderName…")

                    val extension = result.outputFile.extension.lowercase(Locale.ROOT)
                    val mimeType = if (extension == "ts") "video/mp2t" else "video/mp4"

                    val published = publisher.publish(
                        sourceFile = result.outputFile,
                        fileName = result.outputFile.name,
                        mimeType = mimeType,
                        treeUri = treeUri,
                        folderName = folderName,
                        onProgress = { copied, total -> onPublishProgress(copied, total) },
                    )

                    result.outputFile.delete()
                    workDir.listFiles()?.forEach { it.delete() }

                    saved.add(published)
                    totalBytes += result.bytes
                    totalDuration += result.durationSeconds
                    anyFragmented = anyFragmented || result.isFragmented
                    result.warning?.let { warnings.add(it) }
                    lastResult = result

                    DownloadSession.appendLog(
                        "Saved ($batchIndex/$jobCount): ${published.location}/${published.displayName} " +
                            "(${DownloadService.formatBytes(result.bytes)})",
                    )
                    result.warning?.let { DownloadSession.appendLog("Note: $it") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (cancelRequested) throw CancellationException("Cancelled")
                    val label = if (job.info.episodeNumber > 0) {
                        "Episode ${job.info.episodeNumber}"
                    } else {
                        job.info.title
                    }
                    val message = e.message ?: "Unknown error."
                    failures.add("$label: $message")
                    DownloadSession.appendLog("$label failed: $message")
                    workDir.listFiles()?.forEach { it.delete() }
                }
            }

            val last = lastResult
            if (saved.isEmpty() || last == null) {
                finishFailed(workDir, failures.joinToString("; ").ifBlank { "No video could be downloaded." })
            } else {
                finishCompleted(workDir, saved, last, totalBytes, totalDuration, anyFragmented, warnings, failures)
            }
        } catch (e: CancellationException) {
            finishCancelled(workDir)
        } catch (e: Exception) {
            if (cancelRequested) {
                finishCancelled(workDir)
            } else {
                finishFailed(workDir, e.message ?: "Unknown error.")
            }
        } finally {
            batchIndex = 0
            batchTotal = 0
            batchEpisode = 0
            releaseWakeLock()
            job = null
            if (cancelled) {
                stopForegroundCompat(removeNotification = true)
                notifications.cancel(NOTIFICATION_ID)
            } else {
                stopForegroundCompat(removeNotification = false)
            }
            stopSelf()
        }
    }

    private fun finishCompleted(
        workDir: File,
        saved: List<PublishedFile>,
        last: DownloadResult,
        totalBytes: Long,
        totalDuration: Double,
        anyFragmented: Boolean,
        warnings: List<String>,
        failures: List<String>,
    ) {
        workDir.listFiles()?.forEach { it.delete() }

        val warning = buildList {
            warnings.distinct().forEach { add(it) }
            if (failures.isNotEmpty()) {
                add("${failures.size} episode(s) failed: ${failures.joinToString("; ")}")
            }
        }.joinToString(" ").ifBlank { null }

        val detail = buildList {
            if (saved.size > 1) add("${saved.size} videos")
            add(DownloadService.formatBytes(totalBytes))
            if (totalDuration > 0) add(DownloadService.formatDuration(totalDuration))
            if (last.width > 0 && last.height > 0) add("${last.width}×${last.height}")
            add(saved.last().displayName)
        }.joinToString(" · ")

        DownloadSession.appendLog(
            "Saved ${saved.size} video(s), ${DownloadService.formatBytes(totalBytes)} in total.",
        )
        warning?.let { DownloadSession.appendLog("Note: $it") }

        DownloadSession.update {
            it.copy(
                running = false,
                paused = false,
                pausable = false,
                cancelling = false,
                phaseText = "Finished",
                fraction = 1f,
                percentText = "100%",
                progressDetail = detail,
                footerStatus = "Idle",
                completedEvent = it.completedEvent + 1,
                result = SessionResult(
                    published = saved.last(),
                    bytes = totalBytes,
                    warning = warning,
                    durationSeconds = totalDuration,
                    width = last.width,
                    height = last.height,
                    isFragmented = anyFragmented,
                    batchSize = saved.size,
                    names = saved.map { it.displayName },
                ),
            )
        }
        notifyFinished(saved, detail)
    }

    private fun finishCancelled(workDir: File) {
        cancelled = true
        workDir.listFiles()?.forEach { it.delete() }
        DownloadSession.appendLog("Download cancelled.")
        DownloadSession.update {
            it.copy(
                running = false,
                paused = false,
                pausable = false,
                cancelling = false,
                phaseText = "Cancelled",
                footerStatus = "Idle",
                cancelledEvent = it.cancelledEvent + 1,
            )
        }
    }

    private fun finishFailed(workDir: File, message: String) {
        workDir.listFiles()?.forEach { it.delete() }
        DownloadSession.appendLog("Download failed: $message")
        DownloadSession.update {
            it.copy(
                running = false,
                paused = false,
                pausable = false,
                cancelling = false,
                phaseText = "Failed",
                footerStatus = "Idle",
                failedEvent = it.failedEvent + 1,
                failure = SessionFailure(message),
            )
        }
        notifyFailed(message)
    }

    private fun onProgress(progress: DownloadProgress) {
        when (progress.phase) {
            DownloadPhase.PREPARING -> {
                pausable = true
                DownloadSession.update {
                    it.copy(
                        pausable = true,
                        phaseText = "Preparing…",
                        fraction = 0f,
                        percentText = "",
                        progressDetail = withBatch(progress.detail),
                        footerStatus = "Downloading…",
                    )
                }
            }

            DownloadPhase.DOWNLOADING -> {
                pausable = true
                val paused = DownloadSession.state.value.paused
                val parts = mutableListOf(DownloadService.formatBytes(progress.bytes))
                if (progress.bytesPerSecond > 1) {
                    parts.add("${DownloadService.formatBytes(progress.bytesPerSecond.toLong())}/s")
                }
                progress.etaSeconds?.let { parts.add("ETA ${formatEta(it)}") }
                if (progress.detail.isNotEmpty()) parts.add(progress.detail)

                DownloadSession.update {
                    it.copy(
                        pausable = true,
                        paused = paused,
                        phaseText = if (paused) "Paused" else "Downloading",
                        fraction = progress.fraction.coerceIn(0.0, 1.0).toFloat(),
                        percentText = if (progress.fraction > 0) {
                            String.format(Locale.US, "%.1f%%", progress.fraction * 100)
                        } else {
                            ""
                        },
                        progressDetail = withBatch(parts.joinToString(" · ")),
                        footerStatus = if (paused) "Paused" else "Downloading…",
                    )
                }
            }

            DownloadPhase.REMUXING -> {
                pausable = false
                if (control.isPaused) control.resume()
                val fraction = progress.fraction.coerceIn(0.0, 1.0)
                DownloadSession.update {
                    it.copy(
                        pausable = false,
                        paused = false,
                        phaseText = "Remuxing to standard MP4",
                        fraction = fraction.toFloat(),
                        percentText = "${(fraction * 100).toInt()}%",
                        progressDetail = withBatch(
                            "Rebuilding the MP4 container without re-encoding " +
                                "(this can take a moment for long videos).",
                        ),
                        footerStatus = "Remuxing…",
                    )
                }
            }

            DownloadPhase.SAVING -> {
                pausable = false
                if (control.isPaused) control.resume()
                DownloadSession.update {
                    it.copy(
                        pausable = false,
                        paused = false,
                        phaseText = "Saving…",
                        footerStatus = "Saving…",
                        progressDetail = withBatch(progress.detail),
                    )
                }
            }
        }
        notifyThrottled(force = progress.phase != DownloadPhase.DOWNLOADING)
    }

    private fun onPublishProgress(copied: Long, total: Long) {
        val fraction = if (total > 0) copied.toDouble() / total else 0.0
        DownloadSession.update {
            it.copy(
                phaseText = "Saving…",
                fraction = fraction.toFloat().coerceIn(0f, 1f),
                percentText = if (total > 0) "${(fraction * 100).toInt()}%" else "",
                progressDetail = withBatch(
                    "Copying ${DownloadService.formatBytes(copied)} / " +
                        DownloadService.formatBytes(total),
                ),
                footerStatus = "Saving…",
            )
        }
        notifyThrottled()
    }

    // ------------------------------------------------------------------ pause / resume / cancel

    private fun handlePause() {
        if (job?.isActive != true || DownloadSession.state.value.cancelling) return
        if (!pausable) {
            DownloadSession.appendLog("Pause is not available while the file is being finished.")
            return
        }
        control.pause()
        releaseWakeLock()
        DownloadSession.update {
            it.copy(paused = true, phaseText = "Paused", footerStatus = "Paused")
        }
        DownloadSession.appendLog("Paused.")
        notifyThrottled(force = true)
    }

    private fun handleResume() {
        if (job?.isActive != true) return
        if (!DownloadSession.state.value.paused) return
        control.resume()
        acquireWakeLock()
        DownloadSession.update {
            it.copy(paused = false, phaseText = "Downloading", footerStatus = "Downloading…")
        }
        DownloadSession.appendLog("Resumed.")
        notifyThrottled(force = true)
    }

    private fun handleCancel() {
        if (job?.isActive != true || DownloadSession.state.value.cancelling) return
        cancelRequested = true
        DownloadSession.update {
            it.copy(cancelling = true, paused = false, phaseText = "Cancelling…", footerStatus = "Cancelling…")
        }
        DownloadSession.appendLog("Cancelling…")
        control.resume()
        client?.cancelAll()
        job?.cancel()
        notifyThrottled(force = true)
    }

    // ------------------------------------------------------------------ notifications

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Downloads",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Progress of video downloads"
                setShowBadge(false)
            }
            notifications.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(state: com.dailymotiondownloader.android.data.SessionState, indeterminate: Boolean): Notification {
        val text = buildString {
            append(state.phaseText)
            if (state.percentText.isNotEmpty()) append(" · ").append(state.percentText)
            if (state.paused) append(" · paused")
            if (state.progressDetail.isNotEmpty()) {
                append(" · ")
                append(state.progressDetail.take(80))
            }
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(state.title.ifBlank { "Dailymotion Downloader" })
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(state.running)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openAppIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (state.running) {
            val percent = (state.fraction * 100f).toInt().coerceIn(0, 100)
            builder.setProgress(100, percent, indeterminate || state.fraction <= 0f)
            if (state.pausable && !state.cancelling) {
                if (state.paused) {
                    builder.addAction(0, "Resume", servicePendingIntent(ACTION_RESUME, 2))
                } else {
                    builder.addAction(0, "Pause", servicePendingIntent(ACTION_PAUSE, 1))
                }
            }
            if (!state.cancelling) {
                builder.addAction(0, "Cancel", servicePendingIntent(ACTION_CANCEL, 3))
            }
        }
        return builder.build()
    }

    private fun notifyThrottled(force: Boolean = false) {
        val now = System.nanoTime()
        if (!force && now - lastNotificationNs < 500_000_000L) return
        lastNotificationNs = now
        val state = DownloadSession.state.value
        notifications.notify(
            NOTIFICATION_ID,
            buildNotification(state, indeterminate = state.fraction <= 0f),
        )
    }

    private fun notifyFinished(saved: List<PublishedFile>, detail: String) {
        val title = if (saved.size > 1) "${saved.size} videos downloaded" else "Download finished"
        val text = if (saved.size > 1) {
            "Saved to ${saved.last().location}"
        } else {
            saved.last().displayName
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$text\n$detail"))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        notifications.notify(NOTIFICATION_ID, notification)
    }

    private fun notifyFailed(message: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Download failed")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        notifications.notify(NOTIFICATION_ID, notification)
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, DownloadForegroundService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat(removeNotification: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(if (removeNotification) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(removeNotification)
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun workDirectory(): File {
        val base = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        return File(base, "work")
    }

    private fun destinationLabel(): String = treeName ?: "Movies/Dailymotion"

    private fun batchPrefix(): String {
        if (batchTotal <= 1) return ""
        val episode = if (batchEpisode > 0) "Episode $batchEpisode" else "Video"
        return "$episode · $batchIndex/$batchTotal"
    }

    private fun withBatch(detail: String): String {
        val prefix = batchPrefix()
        return when {
            prefix.isEmpty() -> detail
            detail.isBlank() -> prefix
            else -> "$prefix · $detail"
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DailymotionDownloader:download")
            .apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L)
            }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
            // Best effort.
        }
        wakeLock = null
    }

    private fun formatEta(seconds: Double): String {
        val total = Math.round(seconds).coerceAtLeast(0)
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val secs = total % 60
        return if (hours >= 1) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, secs)
        }
    }

    companion object {
        const val ACTION_START = "com.dailymotiondownloader.android.action.START_DOWNLOAD"
        const val ACTION_PAUSE = "com.dailymotiondownloader.android.action.PAUSE_DOWNLOAD"
        const val ACTION_RESUME = "com.dailymotiondownloader.android.action.RESUME_DOWNLOAD"
        const val ACTION_CANCEL = "com.dailymotiondownloader.android.action.CANCEL_DOWNLOAD"

        private const val EXTRA_JOBS = "jobs"
        private const val EXTRA_REMUX = "remux"
        private const val EXTRA_TREE_URI = "treeUri"
        private const val EXTRA_TREE_NAME = "treeName"
        private const val EXTRA_CONCURRENCY = "concurrency"

        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID = 1001

        /** Builds the intent that starts one video or a queue of episodes in the foreground service. */
        fun startIntent(
            context: Context,
            jobs: List<DownloadJob>,
            remuxToMp4: Boolean,
            treeUri: String?,
            treeName: String?,
            concurrency: Int,
        ): Intent = Intent(context, DownloadForegroundService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_JOBS, DownloadJobCodec.encode(jobs))
            putExtra(EXTRA_REMUX, remuxToMp4)
            putExtra(EXTRA_TREE_URI, treeUri)
            putExtra(EXTRA_TREE_NAME, treeName)
            putExtra(EXTRA_CONCURRENCY, concurrency)
        }

        /** Builds an intent for a control action (pause, resume, cancel). */
        fun actionIntent(context: Context, action: String): Intent =
            Intent(context, DownloadForegroundService::class.java).setAction(action)
    }
}
