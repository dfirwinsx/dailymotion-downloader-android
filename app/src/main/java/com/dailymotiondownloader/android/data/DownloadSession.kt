package com.dailymotiondownloader.android.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Result of a finished download, published so the UI can show the completion card. */
data class SessionResult(
    val published: PublishedFile,
    val bytes: Long,
    val warning: String?,
    val durationSeconds: Double,
    val width: Int,
    val height: Int,
    val isFragmented: Boolean,
    /** Number of files saved by this session (more than one for a batch download). */
    val batchSize: Int = 1,
    /** Display names of every saved file, in download order. */
    val names: List<String> = emptyList(),
)

/**
 * Download state owned by [com.dailymotiondownloader.android.service.DownloadForegroundService]
 * and observed by the UI. Because it lives in a process-wide singleton, leaving or recreating
 * the activity does not interrupt the transfer or lose its progress.
 */
data class SessionState(
    val running: Boolean = false,
    val paused: Boolean = false,
    val pausable: Boolean = false,
    val cancelling: Boolean = false,
    val title: String = "",
    val phaseText: String = "Idle",
    val fraction: Float = 0f,
    val percentText: String = "",
    val progressDetail: String = "",
    val footerStatus: String = "Idle",
    val logLines: List<String> = emptyList(),
    /** Increments once per finished download, so the UI can react exactly once. */
    val completedEvent: Long = 0L,
    val result: SessionResult? = null,
    /** Increments once per failed download. */
    val failedEvent: Long = 0L,
    val failure: SessionFailure? = null,
    /** Increments once per cancelled download. */
    val cancelledEvent: Long = 0L,
)

data class SessionFailure(val message: String)

/** Process-wide download session shared by the foreground service and the UI. */
object DownloadSession {
    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state.asStateFlow()

    internal fun reset(title: String) {
        _state.update { previous ->
            SessionState(
                running = true,
                pausable = true,
                title = title,
                phaseText = "Preparing…",
                footerStatus = "Starting…",
                logLines = previous.logLines,
                completedEvent = previous.completedEvent,
                failedEvent = previous.failedEvent,
                cancelledEvent = previous.cancelledEvent,
            )
        }
    }

    internal fun update(transform: (SessionState) -> SessionState) {
        _state.update(transform)
    }

    internal fun appendLog(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        _state.update { it.copy(logLines = (it.logLines + "[$stamp] $message").takeLast(250)) }
    }

    fun clearLog() {
        _state.update { it.copy(logLines = emptyList()) }
    }
}
