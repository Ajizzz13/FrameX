@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.framex.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.framex.app.R
import io.framex.app.recorder.BITRATE_SLIDER_STEP_KBPS
import io.framex.app.recorder.BitrateModeOption
import io.framex.app.recorder.BitrateSelectionOption
import io.framex.app.recorder.CodecOption
import io.framex.app.recorder.DEFAULT_CBR_BITRATE_KBPS
import io.framex.app.recorder.EncoderProfileOption
import io.framex.app.recorder.FpsOption
import io.framex.app.recorder.MAX_BITRATE_KBPS
import io.framex.app.recorder.MIN_BITRATE_KBPS
import io.framex.app.recorder.OrientationOption
import io.framex.app.recorder.RecorderRepository
import io.framex.app.recorder.RecorderUiState
import io.framex.app.recorder.ResolutionOption
import io.framex.app.recorder.SLIDER_MAX_BITRATE_KBPS
import io.framex.app.recorder.formatBitrate
import io.framex.app.recorder.manualBitratePresetsKbps
import io.framex.app.recorder.replayLengthChoices
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    state: RecorderUiState,
    modifier: Modifier = Modifier,
) {
    val colors = LocalFrameXColors.current
    val metrics = LocalFrameXMetrics.current
    val editable = state.canEditSettings
    val settings = state.settings
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = metrics.screenPaddingH, vertical = metrics.screenPaddingV),
    ) {
        Text(
            text = stringResource(R.string.setup_title),
            style = metrics.screenTitleStyle,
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
            Spacer(Modifier.height(metrics.sectionGap))
            ErrorCard(message = message)
        }
        Spacer(Modifier.height(metrics.sectionGap))
        Column(verticalArrangement = Arrangement.spacedBy(if (metrics.isCompact) Space.sm else Space.md)) {
            OptionChips(
                label = stringResource(R.string.resolution_label),
                options = ResolutionOption.entries,
                selected = settings.resolution,
                enabled = editable,
                optionText = { option ->
                    if (option == ResolutionOption.NATIVE) {
                        stringResource(R.string.option_native)
                    } else {
                        option.label
                    }
                },
                onSelect = { option ->
                    RecorderRepository.updateSettings { it.copy(resolution = option) }
                },
            )
            OptionChips(
                label = stringResource(R.string.orientation_label),
                options = OrientationOption.entries,
                selected = settings.orientation,
                enabled = editable,
                optionText = { option ->
                    when (option) {
                        OrientationOption.AUTO -> stringResource(R.string.option_auto)
                        OrientationOption.PORTRAIT -> stringResource(R.string.orientation_portrait)
                        OrientationOption.LANDSCAPE -> stringResource(R.string.orientation_landscape)
                    }
                },
                onSelect = { option ->
                    RecorderRepository.updateSettings { it.copy(orientation = option) }
                },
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
                onSelect = { option ->
                    RecorderRepository.updateSettings { it.copy(fps = option) }
                },
            )
            OptionChips(
                label = stringResource(R.string.codec_label),
                options = CodecOption.entries,
                selected = settings.codec,
                enabled = editable,
                optionText = { option ->
                    if (option == CodecOption.AUTO) {
                        stringResource(R.string.option_auto)
                    } else {
                        option.label
                    }
                },
                onSelect = { option ->
                    RecorderRepository.updateSettings { it.copy(codec = option) }
                },
            )
            OptionChips(
                label = stringResource(R.string.encoder_profile_label),
                options = EncoderProfileOption.entries,
                selected = settings.encoderProfile,
                enabled = editable,
                optionText = { option ->
                    when (option) {
                        EncoderProfileOption.GAME -> stringResource(R.string.encoder_profile_game)
                        EncoderProfileOption.BALANCED -> stringResource(R.string.encoder_profile_balanced)
                    }
                },
                onSelect = { option ->
                    RecorderRepository.updateSettings { it.copy(encoderProfile = option) }
                },
            )
            Text(
                text = stringResource(
                    if (settings.encoderProfile.isGame) {
                        R.string.encoder_profile_game_hint
                    } else {
                        R.string.encoder_profile_balanced_hint
                    },
                ),
                style = FrameXType.caption,
                color = colors.inkMuted,
            )
            OptionChips(
                label = stringResource(R.string.bitrate_mode_label),
                options = BitrateModeOption.entries,
                selected = settings.bitrateMode,
                enabled = editable,
                optionText = { option -> option.label },
                onSelect = { option ->
                    RecorderRepository.updateSettings { current ->
                        if (option == BitrateModeOption.CBR && current.bitrateAuto) {
                            current.copy(
                                bitrateMode = option,
                                bitrateAuto = false,
                                manualBitrateKbps = maxOf(
                                    current.manualBitrateKbps,
                                    DEFAULT_CBR_BITRATE_KBPS,
                                ),
                            )
                        } else {
                            current.copy(bitrateMode = option)
                        }
                    }
                },
            )
            BitrateTargetSection(
                bitrateMode = settings.bitrateMode,
                bitrateAuto = settings.bitrateAuto,
                manualBitrateKbps = settings.manualBitrateKbps,
                resolution = settings.resolution,
                enabled = editable,
            )
        }

        Spacer(Modifier.height(metrics.blockGap))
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

        Spacer(Modifier.height(metrics.blockGap))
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
                    onSelect = { value ->
                        RecorderRepository.updateSettings { it.copy(replaySeconds = value) }
                    },
                )
            }
        }

        Spacer(Modifier.height(metrics.blockGap))
        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(
                text = stringResource(R.string.thermal_section_title),
                style = FrameXType.tagline,
                color = colors.ink,
                modifier = Modifier.semantics { heading() },
            )
            ToggleRow(
                title = stringResource(R.string.thermal_toggle_title),
                description = stringResource(R.string.thermal_toggle_desc),
                checked = settings.thermalProtection,
                enabled = editable,
                onCheckedChange = { checked ->
                    RecorderRepository.updateSettings { it.copy(thermalProtection = checked) }
                },
            )
            if (!settings.thermalProtection) {
                Text(
                    text = stringResource(R.string.thermal_off_note),
                    style = FrameXType.body,
                    color = colors.inkMuted,
                )
            }
        }
        Spacer(Modifier.height(metrics.sectionGap))
    }
}

@Composable
private fun BitrateTargetSection(
    bitrateMode: BitrateModeOption,
    bitrateAuto: Boolean,
    manualBitrateKbps: Int,
    resolution: ResolutionOption,
    enabled: Boolean,
) {
    val colors = LocalFrameXColors.current
    val isCbr = bitrateMode == BitrateModeOption.CBR
    val isAutoEffective = bitrateAuto && !isCbr
    val selectedOption = if (isAutoEffective) {
        BitrateSelectionOption.AUTO
    } else {
        BitrateSelectionOption.MANUAL
    }
    var inputText by remember { mutableStateOf(manualBitrateKbps.toString()) }
    var inputError by remember { mutableStateOf(false) }

    LaunchedEffect(manualBitrateKbps, isAutoEffective) {
        val currentParsed = inputText.toIntOrNull()
        if (currentParsed != manualBitrateKbps) {
            inputText = manualBitrateKbps.toString()
            inputError = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        OptionChips(
            label = stringResource(R.string.bitrate_target_label),
            options = BitrateSelectionOption.entries,
            selected = selectedOption,
            enabled = enabled,
            optionEnabled = { option -> !(isCbr && option.isAuto) },
            optionText = { option ->
                if (option.isAuto) {
                    stringResource(R.string.bitrate_option_auto)
                } else {
                    stringResource(R.string.bitrate_option_manual)
                }
            },
            onSelect = { option ->
                if (!(isCbr && option.isAuto)) {
                    RecorderRepository.updateSettings { current ->
                        current.copy(bitrateAuto = option.isAuto)
                    }
                }
            },
        )

        if (isCbr) {
            Text(
                text = stringResource(R.string.bitrate_cbr_manual_note),
                style = FrameXType.caption,
                color = colors.inkMuted,
            )
        }

        if (isAutoEffective) {
            val resolutionLabel = if (resolution == ResolutionOption.NATIVE) {
                stringResource(R.string.option_native)
            } else {
                resolution.label
            }
            Text(
                text = stringResource(
                    R.string.bitrate_auto_hint,
                    formatBitrate(resolution.defaultBitrateKbps),
                    resolutionLabel,
                ),
                style = FrameXType.caption,
                color = colors.inkMuted,
            )
        } else {
            val cardShape = RoundedCornerShape(Radius.lg)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(colors.card)
                    .border(1.dp, colors.hairline, cardShape)
                    .padding(Space.md),
                verticalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                Text(
                    text = stringResource(
                        R.string.bitrate_manual_value,
                        formatBitrate(manualBitrateKbps),
                        manualBitrateKbps,
                    ),
                    style = FrameXType.numeric,
                    color = if (enabled) colors.ink else colors.inkMuted,
                )

                val sliderValue = manualBitrateKbps
                    .coerceIn(MIN_BITRATE_KBPS, SLIDER_MAX_BITRATE_KBPS)
                    .toFloat()
                Slider(
                    value = sliderValue,
                    onValueChange = { raw ->
                        val snapped = ((raw / BITRATE_SLIDER_STEP_KBPS).roundToInt() *
                            BITRATE_SLIDER_STEP_KBPS)
                            .coerceIn(MIN_BITRATE_KBPS, SLIDER_MAX_BITRATE_KBPS)
                        inputText = snapped.toString()
                        inputError = false
                        RecorderRepository.updateSettings { it.copy(manualBitrateKbps = snapped) }
                    },
                    valueRange = MIN_BITRATE_KBPS.toFloat()..SLIDER_MAX_BITRATE_KBPS.toFloat(),
                    steps = ((SLIDER_MAX_BITRATE_KBPS - MIN_BITRATE_KBPS) /
                        BITRATE_SLIDER_STEP_KBPS) - 1,
                    enabled = enabled,
                    colors = SliderDefaults.colors(
                        thumbColor = colors.primary,
                        activeTrackColor = colors.primary,
                        inactiveTrackColor = colors.hairline,
                        disabledThumbColor = colors.controlBorder,
                        disabledActiveTrackColor = colors.controlBorder,
                        disabledInactiveTrackColor = colors.hairline,
                    ),
                )

                Text(
                    text = stringResource(R.string.bitrate_presets_label),
                    style = FrameXType.captionStrong,
                    color = colors.inkMuted,
                )
                val metrics = LocalFrameXMetrics.current
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(metrics.chipGap),
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                ) {
                    manualBitratePresetsKbps.forEach { presetKbps ->
                        FrameXChip(
                            label = stringResource(
                                R.string.bitrate_preset_mbps,
                                presetKbps / 1_000,
                            ),
                            selected = manualBitrateKbps == presetKbps,
                            enabled = enabled,
                            onClick = {
                                inputText = presetKbps.toString()
                                inputError = false
                                RecorderRepository.updateSettings {
                                    it.copy(manualBitrateKbps = presetKbps)
                                }
                            },
                        )
                    }
                }

                OutlinedTextField(
                    value = inputText,
                    onValueChange = { raw ->
                        val digitsOnly = raw.filter { it.isDigit() }.take(6)
                        inputText = digitsOnly
                        val parsed = digitsOnly.toIntOrNull()
                        if (parsed != null && parsed in MIN_BITRATE_KBPS..MAX_BITRATE_KBPS) {
                            inputError = false
                            RecorderRepository.updateSettings {
                                it.copy(manualBitrateKbps = parsed)
                            }
                        } else {
                            inputError = digitsOnly.isNotEmpty()
                        }
                    },
                    label = {
                        Text(
                            text = stringResource(R.string.bitrate_manual_input_label),
                            style = FrameXType.caption,
                        )
                    },
                    supportingText = {
                        val hintText = if (inputError) {
                            stringResource(
                                R.string.bitrate_manual_input_error,
                                MIN_BITRATE_KBPS,
                                MAX_BITRATE_KBPS,
                            )
                        } else {
                            stringResource(
                                R.string.bitrate_manual_input_hint,
                                MIN_BITRATE_KBPS,
                                MAX_BITRATE_KBPS,
                            )
                        }
                        Text(
                            text = hintText,
                            style = FrameXType.finePrint,
                        )
                    },
                    trailingIcon = if (inputError) {
                        {
                            FrameXIcon(
                                icon = FrameXIcon.WARNING,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = colors.ink,
                            )
                        }
                    } else {
                        null
                    },
                    isError = inputError,
                    enabled = enabled,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = FrameXType.numeric.copy(
                        color = if (enabled) colors.ink else colors.inkMuted,
                    ),
                    shape = RoundedCornerShape(Radius.md),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.primary,
                        unfocusedBorderColor = colors.controlBorder,
                        disabledBorderColor = colors.controlBorder,
                        errorBorderColor = colors.ink,
                        focusedLabelColor = colors.primary,
                        unfocusedLabelColor = colors.inkMuted,
                        disabledLabelColor = colors.inkMuted,
                        errorLabelColor = colors.ink,
                        focusedTextColor = colors.ink,
                        unfocusedTextColor = colors.ink,
                        disabledTextColor = colors.inkMuted,
                        errorTextColor = colors.ink,
                        disabledSupportingTextColor = colors.inkMuted,
                        errorSupportingTextColor = colors.ink,
                        cursorColor = colors.primary,
                        errorCursorColor = colors.ink,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
