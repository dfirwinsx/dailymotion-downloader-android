package com.dailymotiondownloader.android.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailymotiondownloader.android.CompletedDownload
import com.dailymotiondownloader.android.MainViewModel
import com.dailymotiondownloader.android.StatusKind
import com.dailymotiondownloader.android.UiEvent
import com.dailymotiondownloader.android.UiState
import com.dailymotiondownloader.android.data.DownloadService
import com.dailymotiondownloader.android.data.VideoQuality

@Composable
fun MainScreen(viewModel: MainViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current

    // "Open video when finished" events from the ViewModel.
    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is UiEvent.OpenVideo -> viewModel.openVideo(event.file)
            }
        }
    }

    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                // Some providers grant only temporary access; writing may still work for this session.
            }
            val name = DocumentFile.fromTreeUri(context, uri)?.name ?: uri.toString()
            viewModel.setSaveFolder(uri.toString(), name)
        }
    }

    var pendingDownload by remember { mutableStateOf(false) }
    val storagePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val shouldStart = pendingDownload
        pendingDownload = false
        if (granted && shouldStart) viewModel.download()
        if (!granted) viewModel.reportStoragePermissionDenied()
    }

    // Android 13+: the foreground service still runs if this is denied, the notification is
    // just hidden. Asked once when a download starts, not at app launch.
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    val startDownload: () -> Unit = {
        focusManager.clearFocus()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val needsLegacyPermission = Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            state.treeUri == null &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED

        if (needsLegacyPermission) {
            pendingDownload = true
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            viewModel.download()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Bg)
            .systemBarsPadding()
            .imePadding(),
    ) {
        Column(Modifier.fillMaxSize()) {
            Header(state)

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                UrlCard(
                    state = state,
                    onUrlChange = viewModel::updateUrl,
                    onFetch = {
                        focusManager.clearFocus()
                        viewModel.fetch()
                    },
                    focusManager = focusManager,
                )

                VideoInfoCard(state)

                SettingsCard(
                    state = state,
                    onToggleEpisode = viewModel::toggleEpisode,
                    onSetAllEpisodes = viewModel::setAllEpisodes,
                    onSelectQuality = viewModel::selectQuality,
                    onBrowse = { folderLauncher.launch(state.treeUri?.let { android.net.Uri.parse(it) }) },
                    onClearFolder = viewModel::clearSaveFolder,
                    onRemuxChange = viewModel::setRemux,
                    onOpenWhenDoneChange = viewModel::setOpenWhenDone,
                )

                ProgressCard(state)

                ActivityCard(
                    logLines = state.logLines,
                    onClear = viewModel::clearLog,
                )
            }

            FooterBar(
                state = state,
                onDownload = startDownload,
                onTogglePause = viewModel::togglePause,
                onCancel = viewModel::cancel,
                onOpen = viewModel::openPublished,
            )
        }
    }

    state.errorMessage?.let { message ->
        AlertDialog(
            onDismissRequest = viewModel::dismissError,
            containerColor = Card,
            titleContentColor = TextColor,
            textContentColor = Muted,
            title = { Text("Dailymotion Downloader", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = { Text(message, fontSize = 13.sp, lineHeight = 19.sp) },
            confirmButton = {
                TextButton(onClick = viewModel::dismissError) {
                    Text("OK", color = Accent, fontWeight = FontWeight.SemiBold)
                }
            },
        )
    }

    state.completed?.let { done ->
        CompletedDialog(
            done = done,
            onOpen = {
                viewModel.dismissCompleted()
                viewModel.openPublished()
            },
            onClose = viewModel::dismissCompleted,
        )
    }
}

@Composable
private fun CompletedDialog(done: CompletedDownload, onOpen: () -> Unit, onClose: () -> Unit) {
    val isBatch = done.batchSize > 1
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = Card,
        titleContentColor = TextColor,
        textContentColor = Muted,
        title = {
            Text(
                if (isBatch) "${done.batchSize} downloads finished" else "Download finished",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column {
                if (isBatch) {
                    Text(
                        "Saved to ${done.location}",
                        color = TextColor,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                    )
                    Spacer(Modifier.height(6.dp))
                    for (name in done.names.take(8)) {
                        Text(
                            "• $name",
                            color = Muted,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (done.names.size > 8) {
                        Text("…and ${done.names.size - 8} more", color = Muted, fontSize = 11.5.sp)
                    }
                } else {
                    Text(
                        "${done.location}/${done.displayName}",
                        color = TextColor,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(DownloadService.formatBytes(done.bytes), color = Muted, fontSize = 12.sp)
                if (done.warning != null) {
                    Spacer(Modifier.height(10.dp))
                    Text("Note: ${done.warning}", color = Accent, fontSize = 11.5.sp, lineHeight = 16.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onOpen) {
                Text(
                    if (isBatch) "Open latest" else "Open video",
                    color = Accent,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onClose) {
                Text("Close", color = Muted, fontWeight = FontWeight.SemiBold)
            }
        },
    )
}

// ---------------------------------------------------------------------------- header

@Composable
private fun Header(state: UiState) {
    val statusColor = when (state.statusKind) {
        StatusKind.IDLE -> Muted
        StatusKind.ACCENT -> Accent
        StatusKind.SUCCESS -> Success
        StatusKind.DANGER -> Danger
    }

    Surface(color = Color(0xFF0D0F13)) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Accent),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "D",
                        color = Color(0xFF111318),
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }

                Spacer(Modifier.width(12.dp))

                Column(Modifier.weight(1f)) {
                    Text(
                        "Dailymotion Downloader",
                        color = TextColor,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(1.dp))
                    Text(
                        "Save Dailymotion and Deep Drama videos as standard MP4 — built-in HLS remuxer, no ffmpeg needed",
                        color = Muted,
                        fontSize = 10.5.sp,
                        lineHeight = 13.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.width(8.dp))

                Surface(
                    color = Color(0xFF1D2430),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Line),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(statusColor),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            state.statusText,
                            color = statusColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.4.sp,
                            maxLines = 1,
                        )
                    }
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(Line),
            )
        }
    }
}

// ---------------------------------------------------------------------------- cards

@Composable
private fun AppCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = Card,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Line),
    ) {
        Column(Modifier.padding(14.dp), content = content)
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(
        text,
        color = Muted,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(bottom = 5.dp),
    )
}

@Composable
private fun UrlCard(
    state: UiState,
    onUrlChange: (String) -> Unit,
    onFetch: () -> Unit,
    focusManager: androidx.compose.ui.focus.FocusManager,
) {
    AppCard {
        FieldLabel("Video URL (Dailymotion or Deep Drama)")
        Row(verticalAlignment = Alignment.CenterVertically) {
            DarkInputField(
                value = state.url,
                onValueChange = onUrlChange,
                modifier = Modifier.weight(1f),
                enabled = state.canEdit,
                placeholder = "https://www.dailymotion.com/video/… or https://www.deep-drama.net/e/…",
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(
                    onGo = {
                        focusManager.clearFocus()
                        onFetch()
                    },
                ),
            )
            Spacer(Modifier.width(8.dp))
            PrimaryButton(
                text = if (state.fetching) "Fetching…" else "Fetch info",
                onClick = onFetch,
                enabled = state.canEdit,
            )
        }
    }
}

@Composable
private fun VideoInfoCard(state: UiState) {
    val thumbnail = remember(state.thumbnailBytes) {
        state.thumbnailBytes?.let { bytes ->
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }
    }

    AppCard {
        Row {
            Box(
                modifier = Modifier
                    .width(128.dp)
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF10141A))
                    .border(1.dp, Line, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (thumbnail != null) {
                    Image(
                        bitmap = thumbnail,
                        contentDescription = "Video thumbnail",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Text(
                        if (state.fetching) "Loading…" else "No video loaded",
                        color = Muted,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                    )
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(Modifier.weight(1f)) {
                Text(
                    state.titleText,
                    color = TextColor,
                    fontSize = 15.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    state.metaText,
                    color = Muted,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (state.descriptionText.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        state.descriptionText,
                        color = BodyText,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    state: UiState,
    onToggleEpisode: (Int) -> Unit,
    onSetAllEpisodes: (Boolean) -> Unit,
    onSelectQuality: (Int) -> Unit,
    onBrowse: () -> Unit,
    onClearFolder: () -> Unit,
    onRemuxChange: (Boolean) -> Unit,
    onOpenWhenDoneChange: (Boolean) -> Unit,
) {
    val episodes = state.info?.episodes.orEmpty()
    val qualities = state.info?.qualities.orEmpty()
    val episodeScroll = rememberScrollState()

    AppCard {
        if (episodes.size > 1) {
            val selectedEpisodes = state.selectedEpisodes
            val allSelected = episodes.all { it.number in selectedEpisodes }

            FieldLabel("Episodes")
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "${selectedEpisodes.size} of ${episodes.size} selected",
                    color = Muted,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f),
                )
                GhostButton(
                    text = if (allSelected) "Clear all" else "Select all",
                    onClick = { onSetAllEpisodes(!allSelected) },
                    enabled = state.canEdit,
                    modifier = Modifier.height(28.dp),
                )
            }

            Spacer(Modifier.height(4.dp))

            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = Input,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, Line),
            ) {
                Column(
                    modifier = Modifier
                        .heightIn(max = 190.dp)
                        .verticalScroll(episodeScroll)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    for (episode in episodes) {
                        EpisodeCheckRow(
                            number = episode.number,
                            duration = DownloadService.formatDuration(episode.durationSeconds),
                            checked = episode.number in selectedEpisodes,
                            enabled = state.canEdit,
                            onToggle = { onToggleEpisode(episode.number) },
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
        }

        FieldLabel("Quality")
        SelectionDropdown(
            labels = qualities.map { it.label },
            selectedIndex = state.selectedQuality,
            emptyLabel = if (qualities.isEmpty()) "No qualities" else "Select quality",
            enabled = state.canEdit && qualities.isNotEmpty(),
            onSelect = onSelectQuality,
        )

        Spacer(Modifier.height(14.dp))

        FieldLabel("Save folder")
        Row(verticalAlignment = Alignment.CenterVertically) {
            DarkInputField(
                value = state.saveFolderLabel,
                onValueChange = {},
                modifier = Modifier.weight(1f),
                enabled = state.canEdit,
                readOnly = true,
            )
            Spacer(Modifier.width(8.dp))
            SecondaryButton(
                text = "Browse",
                onClick = onBrowse,
                enabled = state.canEdit,
            )
        }

        if (state.treeUri != null) {
            TextButton(
                onClick = onClearFolder,
                enabled = state.canEdit,
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp),
            ) {
                Text("Use default folder", color = Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        Text(
            "Each download is saved in a new subfolder named after the video or series.",
            color = Muted,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 4.dp),
        )

        Spacer(Modifier.height(12.dp))

        DarkCheckBox(
            checked = state.remuxToMp4,
            onCheckedChange = onRemuxChange,
            label = "Remux to standard MP4 (built-in muxer)",
            enabled = state.canEdit,
        )
        Spacer(Modifier.height(10.dp))
        DarkCheckBox(
            checked = state.openWhenDone,
            onCheckedChange = onOpenWhenDoneChange,
            label = "Open video when finished",
            enabled = state.canEdit,
        )
    }
}

@Composable
private fun ProgressCard(state: UiState) {
    val animatedFraction by animateFloatAsState(
        targetValue = state.fraction.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 160),
        label = "progress",
    )

    AppCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                state.phaseText,
                color = TextColor,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (state.percentText.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                Text(state.percentText, color = Muted, fontSize = 11.sp)
            }
        }

        Spacer(Modifier.height(8.dp))

        Box(
            Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color(0xFF0F1217)),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(animatedFraction)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(4.dp))
                    .background(Accent),
            )
        }

        if (state.progressDetail.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                state.progressDetail,
                color = Muted,
                fontSize = 10.5.sp,
                lineHeight = 14.5.sp,
            )
        }
    }
}

@Composable
private fun ActivityCard(logLines: List<String>, onClear: () -> Unit) {
    val scrollState = rememberScrollState()

    LaunchedEffect(logLines.size) {
        scrollState.animateScrollTo(scrollState.maxValue)
    }

    AppCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Activity", color = TextColor, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            GhostButton(text = "Clear", onClick = onClear)
        }

        Spacer(Modifier.height(4.dp))

        Box(
            Modifier
                .fillMaxWidth()
                .height(148.dp)
                .verticalScroll(scrollState),
        ) {
            Column {
                if (logLines.isEmpty()) {
                    Text("No activity yet.", color = Muted, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp)
                } else {
                    for (line in logLines) {
                        Text(
                            line,
                            color = BodyText,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            lineHeight = 15.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FooterBar(
    state: UiState,
    onDownload: () -> Unit,
    onTogglePause: () -> Unit,
    onCancel: () -> Unit,
    onOpen: () -> Unit,
) {
    Surface(color = Color(0xFF0D0F13)) {
        Column {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(Line),
            )
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.running) {
                        PrimaryButton(
                            text = when {
                                !state.pausable -> "Finishing…"
                                state.paused -> "Resume"
                                else -> "Pause"
                            },
                            onClick = onTogglePause,
                            enabled = state.pausable && !state.cancelling,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        PrimaryButton(
                            text = if (state.preparing) "Preparing…" else "Download",
                            onClick = onDownload,
                            enabled = state.canDownload,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    SecondaryButton(
                        text = if (state.cancelling) "Cancelling…" else "Cancel",
                        onClick = onCancel,
                        enabled = (state.running || state.preparing) && !state.cancelling,
                        modifier = Modifier.height(40.dp),
                    )
                    GhostButton(
                        text = "Open",
                        onClick = onOpen,
                        enabled = state.published != null,
                    )
                }

                Spacer(Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        state.saveFolderLabel,
                        color = Muted,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(state.footerStatus, color = Muted, fontSize = 10.sp)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------- widgets

@Composable
private fun DarkInputField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    placeholder: String = "",
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    textSize: TextUnit = 13.sp,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val borderColor = if (focused && enabled && !readOnly) Accent else Line

    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier
            .height(40.dp)
            .background(Input, RoundedCornerShape(8.dp))
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        enabled = enabled,
        readOnly = readOnly,
        singleLine = true,
        textStyle = TextStyle(
            color = if (enabled) TextColor else Muted,
            fontSize = textSize,
            fontFamily = FontFamily.SansSerif,
        ),
        cursorBrush = SolidColor(Accent),
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        interactionSource = interaction,
        decorationBox = { innerTextField ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    Text(
                        placeholder,
                        color = Muted,
                        fontSize = textSize,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                innerTextField()
            }
        },
    )
}

@Composable
private fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        modifier = modifier.height(40.dp),
        enabled = enabled,
        shape = RoundedCornerShape(9.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        elevation = ButtonDefaults.buttonElevation(
            defaultElevation = 0.dp,
            pressedElevation = 0.dp,
            focusedElevation = 0.dp,
            hoveredElevation = 0.dp,
            disabledElevation = 0.dp,
        ),
        colors = ButtonDefaults.buttonColors(
            containerColor = Accent,
            contentColor = Color(0xFF111318),
            disabledContainerColor = Accent.copy(alpha = 0.40f),
            disabledContentColor = Color(0xFF111318),
        ),
    ) {
        Text(
            text,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        modifier = modifier.height(36.dp),
        enabled = enabled,
        shape = RoundedCornerShape(9.dp),
        contentPadding = PaddingValues(horizontal = 14.dp),
        border = BorderStroke(1.dp, Line),
        elevation = ButtonDefaults.buttonElevation(
            defaultElevation = 0.dp,
            pressedElevation = 0.dp,
            focusedElevation = 0.dp,
            hoveredElevation = 0.dp,
            disabledElevation = 0.dp,
        ),
        colors = ButtonDefaults.buttonColors(
            containerColor = CardAlt,
            contentColor = TextColor,
            disabledContainerColor = CardAlt.copy(alpha = 0.40f),
            disabledContentColor = TextColor,
        ),
    ) {
        Text(
            text,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun GhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.height(34.dp),
        enabled = enabled,
        shape = RoundedCornerShape(6.dp),
        contentPadding = PaddingValues(horizontal = 10.dp),
        colors = ButtonDefaults.textButtonColors(
            contentColor = Muted,
            disabledContentColor = Muted.copy(alpha = 0.40f),
        ),
    ) {
        Text(text, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun CheckBoxMark(checked: Boolean) {
    Box(
        modifier = Modifier
            .size(17.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(if (checked) Accent else Input)
            .border(
                1.4.dp,
                if (checked) Accent else Color(0xFF3A4353),
                RoundedCornerShape(4.dp),
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Canvas(Modifier.size(10.dp)) {
                val path = Path().apply {
                    moveTo(0f, size.height * 0.52f)
                    lineTo(size.width * 0.38f, size.height * 0.88f)
                    lineTo(size.width, size.height * 0.12f)
                }
                drawPath(
                    path,
                    Color(0xFF111318),
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}

@Composable
private fun DarkCheckBox(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String,
    enabled: Boolean,
) {
    Row(
        modifier = Modifier.clickable(enabled = enabled) { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CheckBoxMark(checked = checked)
        Spacer(Modifier.width(8.dp))
        Text(
            label,
            color = if (enabled) TextColor else Muted.copy(alpha = 0.6f),
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
    }
}

@Composable
private fun EpisodeCheckRow(
    number: Int,
    duration: String,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onToggle)
            .padding(horizontal = 4.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CheckBoxMark(checked = checked)
        Spacer(Modifier.width(9.dp))
        Text(
            "Episode ${number.toString().padStart(2, '0')}",
            color = if (enabled) TextColor else Muted.copy(alpha = 0.6f),
            fontSize = 12.5.sp,
            fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f),
        )
        Text(duration, color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun SelectionDropdown(
    labels: List<String>,
    selectedIndex: Int,
    emptyLabel: String,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = labels.getOrNull(selectedIndex)

    Box(Modifier.fillMaxWidth()) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp),
            color = Input,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(1.dp, if (expanded) Accent else Line),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(enabled = enabled) { expanded = true }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    selected ?: emptyLabel,
                    color = if (selected != null) TextColor else Muted,
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Chevron()
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 340.dp)
                .background(Color(0xFF171C24))
                .border(1.dp, Line, RoundedCornerShape(8.dp)),
        ) {
            labels.forEachIndexed { index, label ->
                DropdownMenuItem(
                    text = {
                        Text(
                            label,
                            color = TextColor,
                            fontSize = 12.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(index)
                    },
                    modifier = if (index == selectedIndex) {
                        Modifier.background(Color(0xFF333D4F))
                    } else {
                        Modifier
                    },
                )
            }
        }
    }
}

@Composable
private fun Chevron() {
    Canvas(Modifier.size(10.dp)) {
        val path = Path().apply {
            moveTo(0f, size.height * 0.25f)
            lineTo(size.width / 2f, size.height * 0.75f)
            lineTo(size.width, size.height * 0.25f)
        }
        drawPath(
            path,
            Muted,
            style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}
