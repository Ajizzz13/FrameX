@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.framex.app.ui

import android.os.Build
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.framex.app.R
import io.framex.app.recorder.BitrateModeOption
import io.framex.app.recorder.CodecOption
import io.framex.app.recorder.EventKind
import io.framex.app.recorder.FpsOption
import io.framex.app.recorder.RecorderEvent
import io.framex.app.recorder.RecorderPhase
import io.framex.app.recorder.RecorderRepository
import io.framex.app.recorder.RecorderStats
import io.framex.app.recorder.RecorderUiState
import io.framex.app.recorder.RecordingSettings
import io.framex.app.recorder.RefreshRateOption
import io.framex.app.recorder.ResolutionOption
import io.framex.app.recorder.formatBitrate
import io.framex.app.recorder.formatBuffer
import io.framex.app.recorder.formatClock
import io.framex.app.recorder.formatDuration
import io.framex.app.recorder.formatFps
import io.framex.app.recorder.replayLengthChoices

private val PillShape = RoundedCornerShape(percent = 50)
private val ControlShape = RoundedCornerShape(Radius.sm)

@Composable
fun RecorderScreen(
    themeMode: ThemeMode,
    onCycleTheme: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onSaveReplay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by RecorderRepository.state.collectAsStateWithLifecycle()
    val colors = LocalFrameXColors.current
    val scrollState = rememberScrollState()
    Box(modifier = modifier.fillMaxSize().background(colors.canvas)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(scrollState),
        ) {
            HeaderTile(themeMode = themeMode, onCycleTheme = onCycleTheme)
            HeroTile(state = state, onStart = onStart, onStop = onStop, onSaveReplay = onSaveReplay)
            SetupTile(state = state)
            EventLogTile(events = state.events)
        }
    }
}

@Composable
private fun HeaderTile(themeMode: ThemeMode, onCycleTheme: () -> Unit) {
    val colors = LocalFrameXColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.canvas)
            .padding(start = Space.lg, end = Space.lg, top = Space.lg, bottom = Space.md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FrameXIcon(
                icon = FrameXIcon.VIEWFINDER,
                contentDescription = null,
                modifier = Modifier.size(32.dp),
                tint = colors.ink,
            )
            Spacer(Modifier.width(Space.sm))
            Text(
                text = stringResource(R.string.app_name),
                style = FrameXType.displayLg,
                color = colors.ink,
                modifier = Modifier.semantics { heading() },
            )
        }
        Spacer(Modifier.height(Space.xs))
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.header_subtitle),
                style = FrameXType.body,
                color = colors.inkMuted,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Space.sm))
            ThemePill(themeMode = themeMode, onCycleTheme = onCycleTheme)
        }
    }
}

@Composable
private fun ThemePill(themeMode: ThemeMode, onCycleTheme: () -> Unit) {
    val colors = LocalFrameXColors.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val modeLabel = when (themeMode) {
        ThemeMode.SYSTEM -> stringResource(R.string.theme_system)
        ThemeMode.LIGHT -> stringResource(R.string.theme_light)
        ThemeMode.DARK -> stringResource(R.string.theme_dark)
    }
    val icon = when (themeMode) {
        ThemeMode.SYSTEM -> FrameXIcon.SYSTEM
        ThemeMode.LIGHT -> FrameXIcon.SUN
        ThemeMode.DARK -> FrameXIcon.MOON
    }
    val description = stringResource(R.string.theme_label, modeLabel)
    val changeLabel = stringResource(R.string.theme_change)
    val shape = PillShape
    Row(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(colors.chipSurface)
            .then(
                if (focused) {
                    Modifier.border(2.dp, colors.focusRing, shape)
                } else {
                    Modifier.border(1.dp, colors.controlBorder, shape)
                },
            )
            .clickable(
                interactionSource = source,
                indication = LocalIndication.current,
                onClickLabel = changeLabel,
                role = Role.Button,
                onClick = onCycleTheme,
            )
            .semantics { contentDescription = description }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FrameXIcon(
            icon = icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = colors.ink,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = modeLabel,
            style = FrameXType.captionStrong,
            color = colors.ink,
            modifier = Modifier.clearAndSetSemantics {},
        )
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
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.hero)
            .padding(horizontal = Space.lg, vertical = Space.xl),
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
                style = FrameXType.heroDisplay,
                color = colors.onDark,
                modifier = Modifier.fillMaxWidth(),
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
                style = FrameXType.displayLg,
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
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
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
private fun PillButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean,
    containerColor: Color,
    contentColor: Color,
    focusColor: Color,
    modifier: Modifier = Modifier,
    borderColor: Color? = null,
    icon: FrameXIcon? = null,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val shape = PillShape
    Row(
        modifier = modifier
            .heightIn(min = 52.dp)
            .clip(shape)
            .background(containerColor)
            .then(
                when {
                    focused -> Modifier.border(2.dp, focusColor, shape)
                    borderColor != null -> Modifier.border(1.dp, borderColor, shape)
                    else -> Modifier
                },
            )
            .clickable(
                interactionSource = source,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = Space.lg, vertical = 13.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            FrameXIcon(
                icon = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = contentColor,
            )
            Spacer(Modifier.width(Space.xs))
        }
        Text(
            text = text,
            style = FrameXType.body,
            color = contentColor,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun SetupTile(state: RecorderUiState) {
    val colors = LocalFrameXColors.current
    val editable = state.canEditSettings
    val settings = state.settings
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.canvas)
            .padding(horizontal = Space.lg, vertical = Space.xxl),
    ) {
        Text(
            text = stringResource(R.string.setup_title),
            style = FrameXType.displayLg,
            color = colors.ink,
            modifier = Modifier.semantics { heading() },
        )
        if (!editable) {
            Spacer(Modifier.height(Space.xs))
            Text(
                text = stringResource(R.string.setup_locked_hint),
                style = FrameXType.body,
                color = colors.inkMuted,
            )
        }
        state.errorMessage?.let { message ->
            Spacer(Modifier.height(Space.lg))
            ErrorCard(message = message)
        }
        Spacer(Modifier.height(Space.lg))
        Column(verticalArrangement = Arrangement.spacedBy(Space.lg)) {
            OptionChips(
                label = stringResource(R.string.resolution_label),
                options = ResolutionOption.entries,
                selected = settings.resolution,
                enabled = editable,
                optionText = { option -> option.label },
                onSelect = { option -> RecorderRepository.updateSettings { it.copy(resolution = option) } },
            )
            OptionChips(
                label = stringResource(R.string.fps_label),
                options = FpsOption.entries,
                selected = settings.fps,
                enabled = editable,
                optionText = { option ->
                    if (option.isAuto) {
                        stringResource(R.string.option_auto)
                    } else {
                        stringResource(R.string.fps_value, option.label)
                    }
                },
                onSelect = { option -> RecorderRepository.updateSettings { it.copy(fps = option) } },
            )
            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                OptionChips(
                    label = stringResource(R.string.refresh_rate_label),
                    options = RefreshRateOption.entries,
                    selected = settings.refreshRate,
                    enabled = editable,
                    optionText = { option ->
                        if (option.isAuto) {
                            stringResource(R.string.option_auto)
                        } else {
                            stringResource(R.string.refresh_value, option.label)
                        }
                    },
                    onSelect = { option ->
                        RecorderRepository.updateSettings { it.copy(refreshRate = option) }
                    },
                )
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    Text(
                        text = stringResource(R.string.refresh_rate_legacy_note),
                        style = FrameXType.caption,
                        color = colors.inkMuted,
                    )
                }
            }
            OptionChips(
                label = stringResource(R.string.codec_label),
                options = CodecOption.entries,
                selected = settings.codec,
                enabled = editable,
                optionText = { option ->
                    if (option == CodecOption.AUTO) stringResource(R.string.option_auto) else option.label
                },
                onSelect = { option -> RecorderRepository.updateSettings { it.copy(codec = option) } },
            )
            OptionChips(
                label = stringResource(R.string.bitrate_mode_label),
                options = BitrateModeOption.entries,
                selected = settings.bitrateMode,
                enabled = editable,
                optionText = { option -> option.label },
                onSelect = { option -> RecorderRepository.updateSettings { it.copy(bitrateMode = option) } },
            )
        }

        Spacer(Modifier.height(Space.xl))
        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(
                text = stringResource(R.string.audio_title),
                style = FrameXType.tagline,
                color = colors.ink,
                modifier = Modifier.semantics { heading() },
            )
            ToggleRow(
                title = stringResource(R.string.mic_title),
                description = stringResource(R.string.mic_desc),
                checked = settings.audioMic,
                enabled = editable,
                onCheckedChange = { checked ->
                    RecorderRepository.updateSettings { it.copy(audioMic = checked) }
                },
            )
            ToggleRow(
                title = stringResource(R.string.internal_title),
                description = stringResource(R.string.internal_desc),
                checked = settings.audioInternal,
                enabled = editable,
                onCheckedChange = { checked ->
                    RecorderRepository.updateSettings { it.copy(audioInternal = checked) }
                },
            )
            if (!settings.audioEnabled) {
                Text(
                    text = stringResource(R.string.audio_off_note),
                    style = FrameXType.body,
                    color = colors.inkMuted,
                )
            }
        }

        Spacer(Modifier.height(Space.xl))
        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(
                text = stringResource(R.string.replay_title),
                style = FrameXType.tagline,
                color = colors.ink,
                modifier = Modifier.semantics { heading() },
            )
            ToggleRow(
                title = stringResource(R.string.replay_toggle_title),
                description = stringResource(R.string.replay_toggle_desc),
                checked = settings.replayEnabled,
                enabled = editable,
                onCheckedChange = { checked ->
                    RecorderRepository.updateSettings { it.copy(replayEnabled = checked) }
                },
            )
            if (settings.replayEnabled) {
                Spacer(Modifier.height(Space.xs))
                OptionChips(
                    label = stringResource(R.string.replay_length_label),
                    options = replayLengthChoices,
                    selected = settings.replaySeconds,
                    enabled = editable,
                    optionText = { value -> stringResource(R.string.seconds_short, value) },
                    onSelect = { value -> RecorderRepository.updateSettings { it.copy(replaySeconds = value) } },
                )
            }
        }
    }
}

@Composable
private fun ErrorCard(message: String) {
    val colors = LocalFrameXColors.current
    val shape = RoundedCornerShape(Radius.lg)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.card)
            .border(1.dp, colors.controlBorder, shape)
            .padding(Space.lg)
            .semantics { liveRegion = LiveRegionMode.Assertive },
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FrameXIcon(
                icon = FrameXIcon.WARNING,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = colors.ink,
            )
            Spacer(Modifier.width(Space.xs))
            Text(
                text = stringResource(R.string.error_title),
                style = FrameXType.bodyStrong,
                color = colors.ink,
            )
        }
        Text(text = message, style = FrameXType.body, color = colors.ink)
        PillButton(
            text = stringResource(R.string.error_dismiss),
            onClick = { RecorderRepository.dismissError() },
            enabled = true,
            containerColor = Color.Transparent,
            contentColor = colors.primary,
            borderColor = colors.primary,
            focusColor = colors.focusRing,
        )
    }
}

@Composable
private fun <T> OptionChips(
    label: String,
    options: List<T>,
    selected: T,
    enabled: Boolean,
    optionText: @Composable (T) -> String,
    onSelect: (T) -> Unit,
) {
    val colors = LocalFrameXColors.current
    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        Text(text = label, style = FrameXType.captionStrong, color = colors.inkMuted)
        FlowRow(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            options.forEach { option ->
                FrameXChip(
                    label = optionText(option),
                    selected = option == selected,
                    enabled = enabled,
                    onClick = { onSelect(option) },
                )
            }
        }
    }
}

@Composable
private fun FrameXChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalFrameXColors.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val shape = PillShape
    val borderColor = when {
        focused -> colors.focusRing
        selected -> colors.primary
        else -> colors.controlBorder
    }
    val borderWidth = if (focused || selected) 2.dp else 1.dp
    Row(
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clip(shape)
            .background(colors.chipSurface)
            .border(borderWidth, borderColor, shape)
            .selectable(
                selected = selected,
                interactionSource = source,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            FrameXIcon(
                icon = FrameXIcon.CHECK,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = colors.primary,
            )
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text = label,
            style = if (selected) FrameXType.captionStrong else FrameXType.caption,
            color = if (enabled) colors.ink else colors.inkMuted,
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = LocalFrameXColors.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val shape = ControlShape
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(shape)
            .then(if (focused) Modifier.border(2.dp, colors.focusRing, shape) else Modifier)
            .toggleable(
                value = checked,
                interactionSource = source,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = Space.xs, horizontal = Space.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = FrameXType.bodyStrong,
                color = if (enabled) colors.ink else colors.inkMuted,
            )
            Spacer(Modifier.height(2.dp))
            Text(text = description, style = FrameXType.caption, color = colors.inkMuted)
        }
        Spacer(Modifier.width(Space.sm))
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = frameXSwitchColors(colors),
        )
    }
}

@Composable
private fun frameXSwitchColors(colors: FrameXColors): SwitchColors = SwitchDefaults.colors(
    checkedThumbColor = colors.switchThumbOn,
    checkedTrackColor = colors.primary,
    checkedBorderColor = colors.primary,
    uncheckedThumbColor = Color.White,
    uncheckedTrackColor = colors.switchOffTrack,
    uncheckedBorderColor = colors.switchOffTrack,
    disabledCheckedThumbColor = colors.onPrimary,
    disabledCheckedTrackColor = colors.primary,
    disabledCheckedBorderColor = colors.primary,
    disabledUncheckedThumbColor = colors.disabledContent,
    disabledUncheckedTrackColor = colors.disabledContainer,
    disabledUncheckedBorderColor = colors.disabledOutline,
)

@Composable
private fun EventLogTile(events: List<RecorderEvent>) {
    val colors = LocalFrameXColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.event)
            .padding(horizontal = Space.lg, vertical = Space.xl),
    ) {
        Text(
            text = stringResource(R.string.event_log_title),
            style = FrameXType.displayLg,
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
    val resolution = settings.resolution.label
    val fps = if (settings.fps.isAuto) {
        stringResource(R.string.option_auto)
    } else {
        stringResource(R.string.fps_value, settings.fps.label)
    }
    val refresh = if (settings.refreshRate.isAuto) {
        stringResource(R.string.option_auto)
    } else {
        stringResource(R.string.refresh_value, settings.refreshRate.label)
    }
    val codec = if (settings.codec == CodecOption.AUTO) {
        stringResource(R.string.option_auto)
    } else {
        settings.codec.label
    }
    return stringResource(
        R.string.hero_setup_summary,
        resolution,
        fps,
        refresh,
        codec,
        settings.bitrateMode.label,
    )
}
