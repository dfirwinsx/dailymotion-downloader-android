package com.dailymotiondownloader.android

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dailymotiondownloader.android.data.AppSettings
import com.dailymotiondownloader.android.data.AppSettingsData
import com.dailymotiondownloader.android.data.DailymotionClient
import com.dailymotiondownloader.android.data.DailymotionException
import com.dailymotiondownloader.android.data.DeepDramaClient
import com.dailymotiondownloader.android.data.DownloadJob
import com.dailymotiondownloader.android.data.DownloadService
import com.dailymotiondownloader.android.data.DownloadSession
import com.dailymotiondownloader.android.data.PublishedFile
import com.dailymotiondownloader.android.data.QualityMatcher
import com.dailymotiondownloader.android.data.SessionState
import com.dailymotiondownloader.android.data.VideoEpisode
import com.dailymotiondownloader.android.data.VideoInfo
import com.dailymotiondownloader.android.data.VideoQuality
import com.dailymotiondownloader.android.service.DownloadForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.Locale

enum class StatusKind { IDLE, ACCENT, SUCCESS, DANGER }

data class CompletedDownload(
    val displayName: String,
    val location: String,
    val bytes: Long,
    val warning: String?,
    /** Number of files saved; more than one for a batch download. */
    val batchSize: Int = 1,
    /** Display names of every saved file, in download order. */
    val names: List<String> = emptyList(),
)

data class UiState(
    val url: String = AppSettings.DefaultUrl,
    val info: VideoInfo? = null,
    val selectedQuality: Int = 0,
    val selectedEpisodes: Set<Int> = emptySet(),
    val thumbnailBytes: ByteArray? = null,
    val fetching: Boolean = false,
    val preparing: Boolean = false,
    val running: Boolean = false,
    val paused: Boolean = false,
    val pausable: Boolean = false,
    val cancelling: Boolean = false,
    val remuxToMp4: Boolean = true,
    val openWhenDone: Boolean = false,
    val treeUri: String? = null,
    val treeName: String? = null,
    val titleText: String = "No video loaded",
    val metaText: String = "Paste a Dailymotion or Deep Drama link above and press Fetch info.",
    val descriptionText: String = "",
    val statusText: String = "READY",
    val statusKind: StatusKind = StatusKind.IDLE,
    val phaseText: String = "Idle",
    val fraction: Float = 0f,
    val percentText: String = "",
    val progressDetail: String = "",
    val logLines: List<String> = emptyList(),
    val footerStatus: String = "Idle",
    val errorMessage: String? = null,
    val completed: CompletedDownload? = null,
    val published: PublishedFile? = null,
) {
    val selectedQualityValue: com.dailymotiondownloader.android.data.VideoQuality?
        get() = info?.qualities?.getOrNull(selectedQuality)

    val saveFolderLabel: String
        get() = treeName ?: "Movies/Dailymotion"

    val canEdit: Boolean
        get() = !running && !fetching && !preparing

    val canDownload: Boolean
        get() = canEdit && info != null && selectedQualityValue != null &&
            (info?.episodes.isNullOrEmpty() || selectedEpisodes.isNotEmpty())
}

sealed interface UiEvent {
    data class OpenVideo(val file: PublishedFile) : UiEvent
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val client = DailymotionClient()
    private val deepDramaClient = DeepDramaClient(client)
    private val settingsStore = AppSettings(application)

    private val initialSettings = settingsStore.load()
    private var concurrency = initialSettings.concurrency

    private val _state = MutableStateFlow(
        UiState(
            url = initialSettings.url,
            remuxToMp4 = initialSettings.remuxToMp4,
            openWhenDone = initialSettings.openWhenDone,
            treeUri = initialSettings.treeUri,
            treeName = initialSettings.treeName,
        ),
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    private var fetchJob: Job? = null
    private var prepareJob: Job? = null
    private var thumbnailJob: Job? = null

    private var lastCompletedEvent = DownloadSession.state.value.completedEvent
    private var lastFailedEvent = DownloadSession.state.value.failedEvent
    private var lastCancelledEvent = DownloadSession.state.value.cancelledEvent
    private var openWhenDoneRequested = false

    init {
        viewModelScope.launch {
            DownloadSession.state.collect { onSessionChanged(it) }
        }
        appendLog("Ready. Paste a Dailymotion or Deep Drama video URL and press Fetch info.")
        if (initialSettings.url.isNotBlank()) fetch()
    }

    // ------------------------------------------------------------------ inputs and settings

    fun updateUrl(value: String) {
        _state.update { it.copy(url = value) }
    }

    fun selectQuality(index: Int) {
        val qualities = _state.value.info?.qualities ?: return
        if (index in qualities.indices) {
            _state.update { it.copy(selectedQuality = index) }
        }
    }

    /** Checks or unchecks one episode of the loaded series. */
    fun toggleEpisode(number: Int) {
        val snapshot = _state.value
        if (!snapshot.canEdit) return
        val episodes = snapshot.info?.episodes.orEmpty()
        if (episodes.none { it.number == number }) return
        _state.update {
            val selected = it.selectedEpisodes
            it.copy(
                selectedEpisodes = if (number in selected) selected - number else selected + number,
            )
        }
    }

    /** Checks or unchecks every episode of the loaded series. */
    fun setAllEpisodes(selected: Boolean) {
        val snapshot = _state.value
        if (!snapshot.canEdit) return
        val episodes = snapshot.info?.episodes.orEmpty()
        if (episodes.isEmpty()) return
        _state.update {
            it.copy(
                selectedEpisodes = if (selected) {
                    episodes.map { episode -> episode.number }.toSet()
                } else {
                    emptySet()
                },
            )
        }
    }

    fun setRemux(value: Boolean) {
        _state.update { it.copy(remuxToMp4 = value) }
        saveSettings()
    }

    fun setOpenWhenDone(value: Boolean) {
        _state.update { it.copy(openWhenDone = value) }
        saveSettings()
    }

    fun setSaveFolder(uri: String, name: String) {
        _state.update { it.copy(treeUri = uri, treeName = name) }
        saveSettings()
    }

    fun clearSaveFolder() {
        _state.update { it.copy(treeUri = null, treeName = null) }
        saveSettings()
    }

    // ------------------------------------------------------------------ fetching info

    fun fetch() {
        val snapshot = _state.value
        if (snapshot.fetching || snapshot.running || snapshot.preparing) return

        val url = snapshot.url.trim()
        if (url.isEmpty()) {
            _state.update { it.copy(errorMessage = "Paste a Dailymotion or Deep Drama URL first.") }
            return
        }

        val isDeepDrama = DeepDramaClient.isDeepDramaUrl(url)
        saveSettings()

        fetchJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    fetching = true,
                    info = null,
                    selectedQuality = 0,
                    selectedEpisodes = emptySet(),
                    thumbnailBytes = null,
                    titleText = "Fetching video info…",
                    metaText = if (isDeepDrama) "Contacting Deep Drama." else "Contacting Dailymotion.",
                    descriptionText = "",
                    statusText = "LOADING",
                    statusKind = StatusKind.ACCENT,
                    phaseText = "Idle",
                    fraction = 0f,
                    percentText = "",
                    progressDetail = "",
                    published = null,
                    completed = null,
                    errorMessage = null,
                    footerStatus = "Fetching…",
                )
            }
            appendLog("Fetching info: $url")

            try {
                val info = withTimeout(45_000) {
                    if (isDeepDrama) deepDramaClient.getVideoInfo(url) else client.getVideoInfo(url)
                }
                applyInfo(info)
                appendLog(
                    "Loaded “${info.title}” — ${info.qualities.size} quality option(s), " +
                        "duration ${DownloadService.formatDuration(info.durationSeconds)}.",
                )
                _state.update { it.copy(statusText = "READY", statusKind = StatusKind.SUCCESS) }

                if (info.thumbnailUrl.isNotEmpty()) loadThumbnail(info.thumbnailUrl)
            } catch (e: TimeoutCancellationException) {
                _state.update {
                    it.copy(
                        titleText = "Could not load video",
                        metaText = "The video site took too long to respond. Check your connection and try again.",
                        statusText = "READY",
                        statusKind = StatusKind.IDLE,
                    )
                }
                appendLog("Fetch timed out.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "Could not load the video information."
                _state.update {
                    it.copy(
                        titleText = "Could not load video",
                        metaText = message,
                        statusText = "READY",
                        statusKind = StatusKind.IDLE,
                        errorMessage = message,
                    )
                }
                appendLog("Fetch failed: $message")
            } finally {
                fetchJob = null
                _state.update { it.copy(fetching = false, footerStatus = "Idle") }
            }
        }
    }

    private fun metaLine(info: VideoInfo): String = buildList {
        if (info.episodeNumber > 0 && info.episodes.size > 1) {
            add("Episode ${info.episodeNumber} of ${info.episodes.size}")
        }
        if (info.durationSeconds > 0) add(DownloadService.formatDuration(info.durationSeconds))
        if (info.owner.isNotEmpty()) add(info.owner)
        if (info.channel.isNotEmpty()) add("#${info.channel}")
        if (info.episodeNumber == 0) add(info.id)
    }.joinToString(" · ")

    private fun applyInfo(info: VideoInfo) {
        _state.update {
            it.copy(
                info = info,
                selectedQuality = 0,
                selectedEpisodes = if (info.episodes.isNotEmpty()) setOf(info.episodeNumber) else emptySet(),
                titleText = info.title,
                metaText = metaLine(info),
                descriptionText = info.description,
                published = null,
                completed = null,
            )
        }
    }

    private fun loadThumbnail(url: String) {
        thumbnailJob?.cancel()
        thumbnailJob = viewModelScope.launch {
            val referer = _state.value.info?.pageUrl
            val bytes = client.fetchThumbnail(url, referer) ?: return@launch
            if (_state.value.info?.thumbnailUrl == url) {
                _state.update { it.copy(thumbnailBytes = bytes) }
            }
        }
    }

    // ------------------------------------------------------------------ downloading

    fun download() {
        val snapshot = _state.value
        val info = snapshot.info ?: return
        if (snapshot.running || snapshot.fetching || snapshot.preparing) return
        val target = info.qualities.getOrNull(snapshot.selectedQuality) ?: return

        val episodes = info.episodes
        val selected = if (episodes.isEmpty()) {
            emptyList()
        } else {
            episodes.filter { it.number in snapshot.selectedEpisodes }
        }
        if (episodes.isNotEmpty() && selected.isEmpty()) {
            _state.update { it.copy(errorMessage = "Select at least one episode to download.") }
            return
        }

        openWhenDoneRequested = snapshot.openWhenDone
        saveSettings()

        if (selected.isEmpty()) {
            startDownload(
                jobs = listOf(DownloadJob(info, target)),
                remuxToMp4 = snapshot.remuxToMp4,
                treeUri = snapshot.treeUri,
                treeName = snapshot.treeName,
            )
            return
        }

        prepareAndStart(
            series = info,
            episodes = selected,
            target = target,
            remuxToMp4 = snapshot.remuxToMp4,
            treeUri = snapshot.treeUri,
            treeName = snapshot.treeName,
        )
    }

    /**
     * Resolves the master playlist of every checked episode and picks the rendition matching the
     * quality chosen on screen, then hands the whole queue to the foreground service.
     */
    private fun prepareAndStart(
        series: VideoInfo,
        episodes: List<VideoEpisode>,
        target: VideoQuality,
        remuxToMp4: Boolean,
        treeUri: String?,
        treeName: String?,
    ) {
        _state.update {
            it.copy(
                preparing = true,
                statusText = "LOADING",
                statusKind = StatusKind.ACCENT,
                metaText = "Preparing ${episodes.size} episode(s)…",
                phaseText = "Preparing…",
                fraction = 0f,
                percentText = "",
                progressDetail = "${episodes.size} episode(s) selected",
                published = null,
                completed = null,
                errorMessage = null,
                footerStatus = "Preparing…",
            )
        }
        appendLog("Preparing ${episodes.size} episode(s)…")

        prepareJob = viewModelScope.launch {
            try {
                val jobs = ArrayList<DownloadJob>(episodes.size)
                for ((index, episode) in episodes.withIndex()) {
                    _state.update {
                        it.copy(
                            metaText = "Preparing Episode ${episode.number} (${index + 1} of ${episodes.size})…",
                        )
                    }
                    val episodeInfo = if (episode.number == series.episodeNumber && series.qualities.isNotEmpty()) {
                        series
                    } else {
                        withTimeout(45_000) { deepDramaClient.getEpisodeInfo(series, episode) }
                    }
                    val quality = QualityMatcher.match(episodeInfo.qualities, target)
                        ?: throw DailymotionException("Episode ${episode.number} did not offer a downloadable quality.")
                    jobs.add(DownloadJob(episodeInfo, quality))
                    appendLog("Prepared Episode ${episode.number}: ${quality.label}")
                }
                _state.update { it.copy(metaText = metaLine(series)) }
                startDownload(jobs, remuxToMp4, treeUri, treeName)
            } catch (e: TimeoutCancellationException) {
                _state.update {
                    it.copy(
                        metaText = "The video site took too long to respond. Try again.",
                        statusText = "READY",
                        statusKind = StatusKind.IDLE,
                        phaseText = "Idle",
                        progressDetail = "",
                        footerStatus = "Idle",
                    )
                }
                appendLog("Preparing episodes timed out.")
            } catch (e: CancellationException) {
                _state.update {
                    it.copy(
                        statusText = "READY",
                        statusKind = StatusKind.IDLE,
                        phaseText = "Idle",
                        progressDetail = "",
                        footerStatus = "Idle",
                    )
                }
                appendLog("Preparing episodes cancelled.")
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "Could not prepare the selected episodes."
                _state.update {
                    it.copy(
                        metaText = message,
                        statusText = "READY",
                        statusKind = StatusKind.IDLE,
                        phaseText = "Idle",
                        progressDetail = "",
                        footerStatus = "Idle",
                        errorMessage = message,
                    )
                }
                appendLog("Preparing episodes failed: $message")
            } finally {
                prepareJob = null
                _state.update { it.copy(preparing = false) }
            }
        }
    }

    private fun startDownload(
        jobs: List<DownloadJob>,
        remuxToMp4: Boolean,
        treeUri: String?,
        treeName: String?,
    ) {
        val first = jobs.first()
        _state.update {
            it.copy(
                running = true,
                paused = false,
                pausable = true,
                cancelling = false,
                published = null,
                completed = null,
                errorMessage = null,
                statusText = "DOWNLOADING",
                statusKind = StatusKind.ACCENT,
                phaseText = "Preparing…",
                fraction = 0f,
                percentText = "",
                progressDetail = if (jobs.size > 1) {
                    "${jobs.size} episodes queued"
                } else {
                    first.quality.label
                },
                footerStatus = "Starting…",
            )
        }

        val intent = DownloadForegroundService.startIntent(
            context = getApplication(),
            jobs = jobs,
            remuxToMp4 = remuxToMp4,
            treeUri = treeUri,
            treeName = treeName,
            concurrency = concurrency,
        )
        ContextCompat.startForegroundService(getApplication(), intent)
    }

    fun togglePause() {
        val snapshot = _state.value
        if (!snapshot.running || snapshot.cancelling || !snapshot.pausable) return
        val action = if (snapshot.paused) {
            DownloadForegroundService.ACTION_RESUME
        } else {
            DownloadForegroundService.ACTION_PAUSE
        }
        getApplication<Application>().startService(
            DownloadForegroundService.actionIntent(getApplication(), action),
        )
    }

    fun cancel() {
        val snapshot = _state.value
        if (snapshot.cancelling) return
        val preparing = prepareJob
        if (preparing != null && preparing.isActive) {
            preparing.cancel()
            return
        }
        if (!snapshot.running) return
        _state.update {
            it.copy(cancelling = true, phaseText = "Cancelling…", footerStatus = "Cancelling…")
        }
        getApplication<Application>().startService(
            DownloadForegroundService.actionIntent(
                getApplication(),
                DownloadForegroundService.ACTION_CANCEL,
            ),
        )
    }

    /** Mirrors the foreground service's progress into the UI state. */
    private fun onSessionChanged(session: SessionState) {
        if (session.completedEvent != lastCompletedEvent) {
            lastCompletedEvent = session.completedEvent
            val result = session.result
            if (result != null) {
                val batchSize = result.batchSize.coerceAtLeast(1)
                val detailParts = buildList {
                    if (batchSize > 1) add("$batchSize videos")
                    add(DownloadService.formatBytes(result.bytes))
                    if (result.durationSeconds > 0) add(DownloadService.formatDuration(result.durationSeconds))
                    if (result.width > 0 && result.height > 0) add("${result.width}×${result.height}")
                    add(result.published.displayName)
                }
                _state.update {
                    it.copy(
                        running = false,
                        paused = false,
                        pausable = false,
                        cancelling = false,
                        statusText = "READY",
                        statusKind = StatusKind.SUCCESS,
                        phaseText = when {
                            result.isFragmented -> "Finished (fragmented file)"
                            batchSize > 1 -> "Finished · $batchSize videos"
                            else -> "Finished"
                        },
                        fraction = 1f,
                        percentText = "100%",
                        progressDetail = detailParts.joinToString(" · "),
                        published = result.published,
                        completed = CompletedDownload(
                            displayName = if (batchSize > 1) "$batchSize videos" else result.published.displayName,
                            location = result.published.location,
                            bytes = result.bytes,
                            warning = result.warning,
                            batchSize = batchSize,
                            names = result.names,
                        ),
                        footerStatus = "Idle",
                    )
                }
                if (openWhenDoneRequested) {
                    openWhenDoneRequested = false
                    if (batchSize <= 1) {
                        _events.tryEmit(UiEvent.OpenVideo(result.published))
                    } else {
                        appendLog("Batch finished: open the videos from the save folder.")
                    }
                }
            }
        }

        if (session.failedEvent != lastFailedEvent) {
            lastFailedEvent = session.failedEvent
            val message = session.failure?.message ?: "Unknown error."
            _state.update {
                it.copy(
                    running = false,
                    paused = false,
                    pausable = false,
                    cancelling = false,
                    statusText = "READY",
                    statusKind = StatusKind.DANGER,
                    phaseText = "Failed",
                    footerStatus = "Idle",
                    errorMessage = message,
                )
            }
        }

        if (session.cancelledEvent != lastCancelledEvent) {
            lastCancelledEvent = session.cancelledEvent
            _state.update {
                it.copy(
                    running = false,
                    paused = false,
                    pausable = false,
                    cancelling = false,
                    statusText = "READY",
                    statusKind = StatusKind.IDLE,
                    phaseText = "Cancelled",
                    fraction = 0f,
                    percentText = "",
                    progressDetail = "The partial download was removed.",
                    footerStatus = "Idle",
                )
            }
        }

        if (session.running) {
            _state.update {
                it.copy(
                    running = true,
                    paused = session.paused,
                    pausable = session.pausable,
                    cancelling = session.cancelling,
                    statusText = if (session.paused) "PAUSED" else "DOWNLOADING",
                    statusKind = StatusKind.ACCENT,
                    phaseText = session.phaseText,
                    fraction = session.fraction,
                    percentText = session.percentText,
                    progressDetail = session.progressDetail,
                    footerStatus = session.footerStatus,
                    logLines = session.logLines,
                )
            }
        } else {
            _state.update { it.copy(logLines = session.logLines) }
        }
    }

    // ------------------------------------------------------------------ actions

    fun openPublished() {
        val published = _state.value.published
        if (published == null) {
            appendLog("No finished video to open yet.")
            return
        }
        openVideo(published)
    }

    fun openVideo(published: PublishedFile) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(published.uri, published.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            getApplication<Application>().startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            appendLog("No app can play this video. Install a video player and try again.")
        } catch (e: Exception) {
            appendLog("Could not open the video: ${e.message}")
        }
    }

    fun clearLog() {
        DownloadSession.clearLog()
        _state.update { it.copy(logLines = emptyList()) }
    }

    fun dismissError() {
        _state.update { it.copy(errorMessage = null) }
    }

    fun dismissCompleted() {
        _state.update { it.copy(completed = null) }
    }

    fun reportStoragePermissionDenied() {
        _state.update {
            it.copy(
                errorMessage = "Storage permission is required to save videos to Movies/Dailymotion. " +
                    "You can grant it in Settings > Apps > Dailymotion Downloader > Permissions.",
            )
        }
        appendLog("Storage permission denied.")
    }

    // ------------------------------------------------------------------ log

    private fun appendLog(message: String) {
        DownloadSession.appendLog(message)
    }

    // ------------------------------------------------------------------ storage and lifecycle

    private fun saveSettings() {
        val snapshot = _state.value
        settingsStore.save(
            AppSettingsData(
                url = snapshot.url.trim(),
                remuxToMp4 = snapshot.remuxToMp4,
                openWhenDone = snapshot.openWhenDone,
                treeUri = snapshot.treeUri,
                treeName = snapshot.treeName,
                concurrency = concurrency,
            ),
        )
    }

    override fun onCleared() {
        saveSettings()
        client.cancelAll()
        client.close()
        super.onCleared()
    }
}
