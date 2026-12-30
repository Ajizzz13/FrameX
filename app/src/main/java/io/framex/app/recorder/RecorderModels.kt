package io.framex.app.recorder

import org.json.JSONObject
import kotlin.math.roundToInt

enum class ResolutionOption(
    val key: String,
    val label: String,
    val targetLongSide: Int?,
    val nativeConfigKey: String,
    val defaultBitrateKbps: Int,
) {
    P720("720p", "720p", 1280, "720p", 4500),
    P1080("1080p", "1080p", 1920, "1080p", 8000),
    NATIVE("native", "Native", null, "1080p", 8000);

    companion object {
        fun fromKey(key: String?): ResolutionOption = entries.firstOrNull { it.key == key } ?: P1080
    }
}

enum class OrientationOption(val key: String, val label: String) {
    AUTO("auto", "Auto"),
    PORTRAIT("portrait", "Portrait"),
    LANDSCAPE("landscape", "Landscape");

    val isAuto: Boolean get() = this == AUTO

    companion object {
        fun fromKey(key: String?): OrientationOption = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

enum class FpsOption(val key: String, val label: String, val hintFps: Int) {
    AUTO("auto", "Auto", 60),
    F60("60", "60", 60),
    F90("90", "90", 90),
    F120("120", "120", 120);

    val isAuto: Boolean get() = this == AUTO

    companion object {
        fun fromKey(key: String?): FpsOption = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

enum class CodecOption(val key: String, val label: String) {
    AUTO("auto", "Auto"),
    HEVC("hevc", "HEVC"),
    H264("h264", "H.264");

    companion object {
        fun fromKey(key: String?): CodecOption = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

enum class EncoderProfileOption(val key: String, val label: String) {
    GAME("game", "Game"),
    BALANCED("balanced", "Balanced");

    val isGame: Boolean get() = this == GAME

    companion object {
        fun fromKey(key: String?): EncoderProfileOption =
            entries.firstOrNull { it.key == key } ?: GAME
    }
}

enum class BitrateModeOption(val key: String, val label: String) {
    VBR("vbr", "VBR"),
    CBR("cbr", "CBR");

    companion object {
        fun fromKey(key: String?): BitrateModeOption = entries.firstOrNull { it.key == key } ?: VBR
    }
}

val replayLengthChoices: List<Int> = listOf(15, 30, 60)

const val MIN_BITRATE_KBPS = 500
const val MAX_BITRATE_KBPS = 100_000
const val SLIDER_MAX_BITRATE_KBPS = 50_000
const val BITRATE_SLIDER_STEP_KBPS = 500
const val DEFAULT_CBR_BITRATE_KBPS = 12_000

val manualBitratePresetsKbps: List<Int> = listOf(
    2_000,
    4_000,
    8_000,
    12_000,
    16_000,
    24_000,
    32_000,
    50_000,
)

enum class BitrateSelectionOption(val isAuto: Boolean) {
    AUTO(true),
    MANUAL(false),
}

data class RecordingSettings(
    val resolution: ResolutionOption = ResolutionOption.P1080,
    val orientation: OrientationOption = OrientationOption.AUTO,
    val fps: FpsOption = FpsOption.AUTO,
    val codec: CodecOption = CodecOption.AUTO,
    val encoderProfile: EncoderProfileOption = EncoderProfileOption.GAME,
    val bitrateMode: BitrateModeOption = BitrateModeOption.VBR,
    val bitrateAuto: Boolean = true,
    val manualBitrateKbps: Int = ResolutionOption.P1080.defaultBitrateKbps,
    val audioMic: Boolean = true,
    val audioInternal: Boolean = true,
    val replayEnabled: Boolean = true,
    val replaySeconds: Int = 30,
    val thermalProtection: Boolean = true,
) {
    val audioEnabled: Boolean get() = audioMic || audioInternal
    val isBitrateAutoEffective: Boolean
        get() = bitrateAuto && bitrateMode != BitrateModeOption.CBR
    val bitrateKbps: Int
        get() = if (isBitrateAutoEffective) {
            resolution.defaultBitrateKbps
        } else {
            manualBitrateKbps.coerceIn(MIN_BITRATE_KBPS, MAX_BITRATE_KBPS)
        }

    fun sanitized(): RecordingSettings {
        val clampedManual = manualBitrateKbps.coerceIn(MIN_BITRATE_KBPS, MAX_BITRATE_KBPS)
        val cbrForcedManual = bitrateMode == BitrateModeOption.CBR && bitrateAuto
        val resolvedManual = if (cbrForcedManual && clampedManual < DEFAULT_CBR_BITRATE_KBPS) {
            DEFAULT_CBR_BITRATE_KBPS
        } else {
            clampedManual
        }
        return copy(
            bitrateAuto = if (cbrForcedManual) false else bitrateAuto,
            manualBitrateKbps = resolvedManual,
            replaySeconds = if (replaySeconds in replayLengthChoices) replaySeconds else 30,
        )
    }

    /**
     * Builds the config JSON consumed by the native session. `bitrate_kbps` is
     * zero in auto mode so the native side picks its default for the resolution.
     */
    fun toConfigJson(outputDir: String, outputFile: String): String {
        val audio = JSONObject()
            .put("enabled", audioEnabled)
            .put("mic", audioMic)
            .put("internal", audioInternal)
        val replay = JSONObject()
            .put("enabled", replayEnabled)
            .put("seconds", replaySeconds.coerceIn(15, 60))
        return JSONObject()
            .put("resolution", resolution.nativeConfigKey)
            .put("fps_mode", fps.key)
            .put("codec", codec.key)
            .put("bitrate_mode", bitrateMode.key)
            .put("bitrate_kbps", if (isBitrateAutoEffective) 0 else bitrateKbps)
            .put("audio", audio)
            .put("instant_replay", replay)
            .put("container", "mp4")
            .put("output_dir", outputDir)
            .put("output_file", outputFile)
            .toString()
    }
}

data class RecorderStats(
    val state: String = "idle",
    val uptimeMs: Long = 0L,
    val gameFpsEstimated: Int = 0,
    val recordedFps: Float = 0f,
    val bitrateCurrentKbps: Int = 0,
    val bitrateTargetKbps: Int = 0,
    val queueDepth: Int = 0,
    val framesDropped: Long = 0L,
    val framesEncoded: Long = 0L,
    val thermalStatus: String = "nominal",
    val thermalTempC: Float? = null,
    val replayBufferUsedKb: Long = 0L,
    val replayBufferCapacityKb: Long = 0L,
    val replaySavedCount: Long = 0L,
    val outputFile: String = "",
    val codecMime: String = "",
    val resolution: String = "",
    val fpsMode: String = "",
    val audioEnabled: Boolean = false,
    val lastBitrateChangeReason: String = "",
    val error: String? = null,
) {
    val codecLabel: String
        get() = when {
            codecMime.contains("hevc", ignoreCase = true) -> "HEVC"
            codecMime.contains("avc", ignoreCase = true) -> "H.264"
            else -> ""
        }

    val isThermalWarning: Boolean
        get() = thermalStatus == "serious" || thermalStatus == "critical" || (thermalTempC ?: 0f) >= 45f
}

object StatsParser {
    fun parse(json: String): RecorderStats? {
        if (json.isBlank()) return null
        return try {
            val obj = JSONObject(json)
            if (!obj.has("state")) return null
            val temp = if (obj.isNull("thermal_temp_c")) {
                null
            } else {
                obj.optDouble("thermal_temp_c").takeUnless { it.isNaN() }?.toFloat()
            }
            val error = if (obj.isNull("error")) {
                null
            } else {
                obj.optString("error").takeIf { it.isNotBlank() }
            }
            RecorderStats(
                state = obj.optString("state", ""),
                uptimeMs = obj.optLong("uptime_ms", 0L),
                gameFpsEstimated = obj.optInt("game_fps_estimated", 0),
                recordedFps = obj.optDouble("recorded_fps", 0.0).toFloat(),
                bitrateCurrentKbps = obj.optInt("bitrate_current_kbps", 0),
                bitrateTargetKbps = obj.optInt("bitrate_target_kbps", 0),
                queueDepth = obj.optInt("queue_depth", 0),
                framesDropped = obj.optLong("frames_dropped", 0L),
                framesEncoded = obj.optLong("frames_encoded", 0L),
                thermalStatus = obj.optString("thermal_status", "nominal"),
                thermalTempC = temp,
                replayBufferUsedKb = obj.optLong("replay_buffer_used_kb", 0L),
                replayBufferCapacityKb = obj.optLong("replay_buffer_capacity_kb", 0L),
                replaySavedCount = obj.optLong("replay_saved_count", 0L),
                outputFile = obj.optString("output_file", ""),
                codecMime = obj.optString("codec_mime", ""),
                resolution = obj.optString("resolution", ""),
                fpsMode = obj.optString("fps_mode", ""),
                audioEnabled = obj.optBoolean("audio_enabled", false),
                lastBitrateChangeReason = obj.optString("last_bitrate_change_reason", ""),
                error = error,
            )
        } catch (t: Throwable) {
            null
        }
    }
}

enum class EventKind {
    ENCODER_SELECTED,
    DISPLAY_REFRESH,
    ORIENTATION_CHANGED,
    RECORDING_STARTED,
    RECORDING_STOPPED,
    BITRATE_CHANGED,
    FRAMES_DROPPED,
    REPLAY_SAVED,
    THERMAL_WARNING,
    AUDIO_STOPPED,
    ERROR,
}

data class RecorderEvent(
    val id: Long,
    val timestampMs: Long,
    val kind: EventKind,
    val detail: String,
)

enum class RecorderPhase {
    IDLE,
    STARTING,
    RECORDING,
    STOPPING,
    ERROR,
}

data class RecorderUiState(
    val phase: RecorderPhase = RecorderPhase.IDLE,
    val settings: RecordingSettings = RecordingSettings(),
    val stats: RecorderStats? = null,
    val events: List<RecorderEvent> = emptyList(),
    val errorMessage: String? = null,
    val lastOutputName: String? = null,
    val lastReplayName: String? = null,
    val savingReplay: Boolean = false,
) {
    val canEditSettings: Boolean get() = phase == RecorderPhase.IDLE || phase == RecorderPhase.ERROR
    val canStart: Boolean get() = canEditSettings
    val canSaveReplay: Boolean
        get() = phase == RecorderPhase.RECORDING && settings.replayEnabled &&
            (stats?.replayBufferUsedKb ?: 0L) > 0L
}

class RecordingFailure(message: String) : Exception(message)

data class CaptureDimensions(val width: Int, val height: Int, val densityDpi: Int)

fun resolveCaptureDimensions(
    displayWidth: Int,
    displayHeight: Int,
    displayDensityDpi: Int,
    resolution: ResolutionOption,
    orientation: OrientationOption,
    displayIsLandscape: Boolean,
): CaptureDimensions {
    val safeWidth = displayWidth.coerceAtLeast(2)
    val safeHeight = displayHeight.coerceAtLeast(2)
    val shortSide = minOf(safeWidth, safeHeight)
    val longSide = maxOf(safeWidth, safeHeight)
    val targetLandscape = when (orientation) {
        OrientationOption.AUTO -> displayIsLandscape
        OrientationOption.PORTRAIT -> false
        OrientationOption.LANDSCAPE -> true
    }
    val targetLong = resolution.targetLongSide
    val scale = if (targetLong == null) {
        1.0
    } else {
        minOf(1.0, targetLong.toDouble() / longSide.toDouble())
    }
    val scaledShort = makeEvenDimension((shortSide * scale).roundToInt())
    val scaledLong = makeEvenDimension((longSide * scale).roundToInt())
    val width = if (targetLandscape) scaledLong else scaledShort
    val height = if (targetLandscape) scaledShort else scaledLong
    val density = (displayDensityDpi * scale).roundToInt().coerceAtLeast(120)
    return CaptureDimensions(width, height, density)
}

private fun makeEvenDimension(value: Int): Int =
    maxOf(2, if (value % 2 == 0) value else value + 1)
