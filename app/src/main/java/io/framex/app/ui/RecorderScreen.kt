@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.framex.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.framex.app.R
import io.framex.app.recorder.CodecOption
import io.framex.app.recorder.EventKind
import io.framex.app.recorder.OrientationOption
import io.framex.app.recorder.RecorderEvent
import io.framex.app.recorder.RecorderPhase
import io.framex.app.recorder.RecorderRepository
import io.framex.app.recorder.RecorderStats
import io.framex.app.recorder.RecorderUiState
import io.framex.app.recorder.RecordingSettings
import io.framex.app.recorder.ResolutionOption
import io.framex.app.recorder.formatBitrate
import io.framex.app.recorder.formatBuffer
import io.framex.app.recorder.formatClock
import io.framex.app.recorder.formatDuration
import io.framex.app.recorder.formatFps

@Composable
fun RecorderScreen(
    themeMode: ThemeMode,
    onCycleTheme: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSaveReplay: () -> Unit,
    modifier: Modifier = Modifier,
    initialTab: RecorderTab = RecorderTab.RECORD,
    appLanguage: AppLanguage = AppLanguage.ENGLISH,
    onSelectLanguage: (AppLanguage) -> Unit = {},
) {
    val state by RecorderRepository.state.collectAsStateWithLifecycle()
    val colors = LocalFrameXColors.current
    var selectedTab by rememberSaveable { mutableStateOf(initialTab) }

    BackHandler(enabled = selectedTab != RecorderTab.RECORD) {
        selectedTab = RecorderTab.RECORD
    }

    val horizontalCutout = WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas),
    ) {
        val metrics = frameXMetricsForWidth(maxWidth)
        CompositionLocalProvider(LocalFrameXMetrics provides metrics) {
            Column(modifier = Modifier.fillMaxSize()) {
                HeaderTile(themeMode = themeMode, onCycleTheme = onCycleTheme)

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .windowInsetsPadding(horizontalCutout),
                ) {
                    when (selectedTab) {
                        RecorderTab.RECORD -> RecordTabContent(
                            state = state,
                            onStart = onStart,
                            onStop = onStop,
                            onSaveReplay = onSaveReplay,
                            onOpenGallery = { selectedTab = RecorderTab.GALLERY },
                            onOpenSettings = { selectedTab = RecorderTab.SETTINGS },
                        )

                        RecorderTab.GALLERY -> GalleryScreen(
                            refreshSignal = "${state.lastOutputName.orEmpty()}|${state.lastReplayName.orEmpty()}",
                        )

                        RecorderTab.SETTINGS -> SettingsScreen(
                            state = state,
                            appLanguage = appLanguage,
                            onSelectLanguage = onSelectLanguage,
                        )
                    }
                }

                FrameXBottomBar(
                    selectedTab = selectedTab,
                    onSelectTab = { selectedTab = it },
                )
            }
        }
    }
}

@Composable
private fun RecordTabContent(
    state: RecorderUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSaveReplay: () -> Unit,
    onOpenGallery: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val colors = LocalFrameXColors.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .verticalScroll(rememberScrollState()),
    ) {
        HeroTile(
            state = state,
            onStart = onStart,
            onStop = onStop,
            onSaveReplay = onSaveReplay,
        )

        val metrics = LocalFrameXMetrics.current
        state.errorMessage?.let { message ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.canvas)
                    .padding(horizontal = metrics.screenPaddingH, vertical = metrics.sectionGap),
            ) {
                ErrorCard(message = message)
            }
        }

        QuickLinksTile(
            onOpenGallery = onOpenGallery,
            onOpenSettings = onOpenSettings,
        )

        EventLogTile(events = state.events)
    }
}

@Composable
private fun QuickLinksTile(
    onOpenGallery: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val colors = LocalFrameXColors.current
    val metrics = LocalFrameXMetrics.current
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.canvas)
            .padding(horizontal = metrics.screenPaddingH, vertical = metrics.sectionGap),
    ) {
        if (maxWidth < 400.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                PillButton(
                    text = stringResource(R.string.open_gallery),
                    onClick = onOpenGallery,
                    enabled = true,
                    containerColor = colors.card,
                    contentColor = colors.ink,
                    borderColor = colors.controlBorder,
                    focusColor = colors.focusRing,
                    icon = FrameXIcon.GALLERY,
                    modifier = Modifier.fillMaxWidth(),
                )
                PillButton(
                    text = stringResource(R.string.open_settings),
                    onClick = onOpenSettings,
                    enabled = true,
                    containerColor = colors.card,
                    contentColor = colors.ink,
                    borderColor = colors.controlBorder,
                    focusColor = colors.focusRing,
                    icon = FrameXIcon.SETTINGS,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                PillButton(
                    text = stringResource(R.string.open_gallery),
                    onClick = onOpenGallery,
                    enabled = true,
                    containerColor = colors.card,
                    contentColor = colors.ink,
                    borderColor = colors.controlBorder,
                    focusColor = colors.focusRing,
                    icon = FrameXIcon.GALLERY,
                    modifier = Modifier.weight(1f),
                )
                PillButton(
                    text = stringResource(R.string.open_settings),
                    onClick = onOpenSettings,
                    enabled = true,
                    containerColor = colors.card,
                    contentColor = colors.ink,
                    borderColor = colors.controlBorder,
                    focusColor = colors.focusRing,
                    icon = FrameXIcon.SETTINGS,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun HeroTile(
    state: RecorderUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSaveReplay: () -> Unit,
) {
    val colors = LocalFrameXColors.current
    val phase = state.phase
    val stats = state.stats
    val recording = phase == RecorderPhase.RECORDING
    val showTimer = phase == RecorderPhase.STARTING ||
        phase == RecorderPhase.RECORDING ||
        phase == RecorderPhase.STOPPING
    val metrics = LocalFrameXMetrics.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.hero)
            .padding(horizontal = metrics.screenPaddingH, vertical = metrics.screenPaddingV),
    ) {
        if (showTimer) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (recording) {
                    FrameXIcon(
                        icon = FrameXIcon.RECORD,
                        contentDescription = null,
                        modifier = Modifier.size(9.dp),
                        tint = colors.heroAccent,
                    )
                    Spacer(Modifier.width(Space.xs))
                }
                Text(
                    text = phaseLabel(phase),
                    style = FrameXType.captionStrong,
                    color = colors.onDarkMuted,
                )
            }
            Spacer(Modifier.height(Space.xs))
            Text(
                text = formatDuration(stats?.uptimeMs ?: 0L),
                style = metrics.heroDisplayStyle,
                color = colors.onDark,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
            Spacer(Modifier.height(Space.sm))
            if (!recording) {
                Text(
                    text = setupSummary(state.settings),
                    style = FrameXType.body,
                    color = colors.onDarkMuted,
                )
            }
        } else {
            Text(
                text = if (phase == RecorderPhase.ERROR) {
                    stringResource(R.string.hero_phase_error)
                } else {
                    stringResource(R.string.hero_phase_idle)
                },
                style = metrics.screenTitleStyle,
                color = colors.onDark,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                text = setupSummary(state.settings),
                style = FrameXType.body,
                color = colors.onDarkMuted,
            )
        }

        if (recording) {
            Spacer(Modifier.height(Space.lg))
            if (stats != null && stats.framesEncoded > 0L) {
                StatsGrid(stats = stats, replayEnabled = state.settings.replayEnabled)
            } else {
                Text(
                    text = stringResource(R.string.stats_waiting),
                    style = FrameXType.body,
                    color = colors.onDarkMuted,
                )
            }
        }

        state.lastOutputName?.let { outputName ->
            if (phase == RecorderPhase.IDLE) {
                Spacer(Modifier.height(Space.md))
                FeedbackLine(text = stringResource(R.string.saved_file, outputName))
            }
        }
        state.lastReplayName?.let { replayName ->
            Spacer(Modifier.height(Space.md))
            FeedbackLine(text = stringResource(R.string.saved_replay, replayName))
        }

        if (recording && stats?.isThermalWarning == true) {
            Spacer(Modifier.height(Space.md))
            ThermalWarning()
        }

        Spacer(Modifier.height(Space.lg))
        PrimaryActionButton(
            phase = phase,
            onStart = onStart,
            onStop = onStop,
        )

        if (recording && state.settings.replayEnabled) {
            Spacer(Modifier.height(Space.sm))
            val canSave = state.canSaveReplay && !state.savingReplay
            val saveLabel = if (state.savingReplay) {
                stringResource(R.string.button_save_replay_busy)
            } else {
                stringResource(R.string.button_save_replay)
            }
            PillButton(
                text = saveLabel,
                onClick = onSaveReplay,
                enabled = canSave,
                containerColor = Color.Transparent,
                contentColor = if (canSave) colors.heroAccent else colors.disabledContent,
                borderColor = if (canSave) colors.heroAccent else colors.disabledOutline,
                focusColor = Color.White,
                icon = if (state.savingReplay) null else FrameXIcon.DOWNLOAD,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun FeedbackLine(text: String) {
    val colors = LocalFrameXColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FrameXIcon(
            icon = FrameXIcon.CHECK,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = colors.heroAccent,
        )
        Spacer(Modifier.width(Space.xs))
        Text(
            text = text,
            style = FrameXType.body,
            color = colors.onDark,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ThermalWarning() {
    val colors = LocalFrameXColors.current
    val shape = RoundedCornerShape(Radius.sm)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, colors.heroAccent, shape)
            .padding(Space.sm)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FrameXIcon(
            icon = FrameXIcon.WARNING,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = colors.heroAccent,
        )
        Spacer(Modifier.width(Space.xs))
        Text(
            text = stringResource(R.string.hero_thermal_warning),
            style = FrameXType.body,
            color = colors.onDark,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun StatsGrid(stats: RecorderStats, replayEnabled: Boolean) {
    val colors = LocalFrameXColors.current
    val cells = mutableListOf<Pair<String, String>>()
    cells += stringResource(R.string.stat_game_fps) to stringResource(
        R.string.fps_value,
        stats.gameFpsEstimated.coerceAtLeast(0).toString(),
    )
    cells += stringResource(R.string.stat_recorded_fps) to stringResource(
        R.string.fps_value,
        formatFps(stats.recordedFps),
    )
    cells += stringResource(R.string.stat_bitrate) to formatBitrate(
        if (stats.bitrateCurrentKbps > 0) stats.bitrateCurrentKbps else stats.bitrateTargetKbps,
    )
    cells += stringResource(R.string.stat_queue) to stats.queueDepth.toString()
    cells += stringResource(R.string.stat_dropped) to stats.framesDropped.toString()
    if (replayEnabled) {
        cells += stringResource(R.string.stat_replay_buffer) to formatBuffer(
            stats.replayBufferUsedKb,
            stats.replayBufferCapacityKb,
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        cells.chunked(2).forEach { rowCells ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.lg),
            ) {
                rowCells.forEach { (label, value) ->
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = label, style = FrameXType.caption, color = colors.onDarkMuted)
                        Text(text = value, style = FrameXType.numeric, color = colors.onDark)
                    }
                }
                if (rowCells.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun PrimaryActionButton(
    phase: RecorderPhase,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val colors = LocalFrameXColors.current
    val label: String
    val enabled: Boolean
    val icon: FrameXIcon?
    val action: () -> Unit
    when (phase) {
        RecorderPhase.IDLE, RecorderPhase.ERROR -> {
            label = stringResource(R.string.button_start)
            enabled = true
            icon = FrameXIcon.RECORD
            action = onStart
        }

        RecorderPhase.STARTING -> {
            label = stringResource(R.string.button_starting)
            enabled = false
            icon = null
            action = {}
        }

        RecorderPhase.RECORDING -> {
            label = stringResource(R.string.button_stop)
            enabled = true
            icon = FrameXIcon.STOP
            action = onStop
        }

        RecorderPhase.STOPPING -> {
            label = stringResource(R.string.hero_phase_stopping)
            enabled = false
            icon = null
            action = {}
        }
    }
    PillButton(
        text = label,
        onClick = action,
        enabled = enabled,
        containerColor = if (enabled) colors.heroAccent else colors.disabledContainer,
        contentColor = if (enabled) colors.onHeroAccent else colors.disabledContent,
        borderColor = if (enabled) null else colors.disabledOutline,
        focusColor = Color.White,
        icon = icon,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun EventLogTile(events: List<RecorderEvent>) {
    val colors = LocalFrameXColors.current
    val metrics = LocalFrameXMetrics.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.event)
            .padding(horizontal = metrics.screenPaddingH, vertical = metrics.screenPaddingV),
    ) {
        Text(
            text = stringResource(R.string.event_log_title),
            style = metrics.screenTitleStyle,
            color = colors.onDark,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(Space.md))
        if (events.isEmpty()) {
            Text(
                text = stringResource(R.string.event_log_empty),
                style = FrameXType.body,
                color = colors.onDarkMuted,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
                events.forEach { event -> EventRow(event) }
            }
        }
    }
}

@Composable
private fun EventRow(event: RecorderEvent) {
    val colors = LocalFrameXColors.current
    val kindLabel = when (event.kind) {
        EventKind.ENCODER_SELECTED -> stringResource(R.string.event_kind_encoder)
        EventKind.DISPLAY_REFRESH -> stringResource(R.string.event_kind_display)
        EventKind.ORIENTATION_CHANGED -> stringResource(R.string.event_kind_orientation)
        EventKind.RECORDING_STARTED -> stringResource(R.string.event_kind_recording_started)
        EventKind.RECORDING_STOPPED -> stringResource(R.string.event_kind_recording_stopped)
        EventKind.BITRATE_CHANGED -> stringResource(R.string.event_kind_bitrate)
        EventKind.FRAMES_DROPPED -> stringResource(R.string.event_kind_frames_dropped)
        EventKind.REPLAY_SAVED -> stringResource(R.string.event_kind_replay_saved)
        EventKind.THERMAL_WARNING -> stringResource(R.string.event_kind_thermal)
        EventKind.AUDIO_STOPPED -> stringResource(R.string.event_kind_audio)
        EventKind.ERROR -> stringResource(R.string.event_kind_error)
    }
    Column(verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = formatClock(event.timestampMs),
                style = FrameXType.caption,
                color = colors.onDarkMuted,
            )
            Text(text = kindLabel, style = FrameXType.captionStrong, color = colors.onDark)
        }
        Text(text = event.detail, style = FrameXType.body, color = colors.onDark)
    }
}

@Composable
private fun phaseLabel(phase: RecorderPhase): String = when (phase) {
    RecorderPhase.IDLE -> stringResource(R.string.hero_phase_idle)
    RecorderPhase.STARTING -> stringResource(R.string.hero_phase_starting)
    RecorderPhase.RECORDING -> stringResource(R.string.hero_phase_recording)
    RecorderPhase.STOPPING -> stringResource(R.string.hero_phase_stopping)
    RecorderPhase.ERROR -> stringResource(R.string.hero_phase_error)
}

@Composable
private fun setupSummary(settings: RecordingSettings): String {
    val resolution = if (settings.resolution == ResolutionOption.NATIVE) {
        stringResource(R.string.option_native)
    } else {
        settings.resolution.label
    }
    val orientation = when (settings.orientation) {
        OrientationOption.AUTO -> stringResource(R.string.option_auto)
        OrientationOption.PORTRAIT -> stringResource(R.string.orientation_portrait)
        OrientationOption.LANDSCAPE -> stringResource(R.string.orientation_landscape)
    }
    val fps = if (settings.fps.isAuto) {
        stringResource(R.string.option_auto)
    } else {
        stringResource(R.string.fps_value, settings.fps.label)
    }
    val codec = if (settings.codec == CodecOption.AUTO) {
        stringResource(R.string.option_auto)
    } else {
        settings.codec.label
    }
    val bitrate = if (settings.isBitrateAutoEffective) {
        stringResource(R.string.bitrate_option_auto)
    } else {
        formatBitrate(settings.bitrateKbps)
    }
    return stringResource(
        R.string.hero_setup_summary,
        resolution,
        orientation,
        fps,
        codec,
        settings.bitrateMode.label,
        bitrate,
    )
}
