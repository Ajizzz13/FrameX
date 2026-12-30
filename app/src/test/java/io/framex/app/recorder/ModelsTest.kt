package io.framex.app.recorder

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {
    @Test
    fun configJsonCarriesEveryNativeField() {
        val settings = RecordingSettings(
            resolution = ResolutionOption.P720,
            fps = FpsOption.F90,
            codec = CodecOption.H264,
            bitrateMode = BitrateModeOption.CBR,
            bitrateAuto = false,
            manualBitrateKbps = DEFAULT_CBR_BITRATE_KBPS,
            audioMic = true,
            audioInternal = false,
            replayEnabled = true,
            replaySeconds = 15,
        )
        val json = JSONObject(settings.toConfigJson("/tmp/out", "/tmp/out/rec.mp4"))
        assertEquals("720p", json.getString("resolution"))
        assertEquals("90", json.getString("fps_mode"))
        assertEquals("h264", json.getString("codec"))
        assertEquals("cbr", json.getString("bitrate_mode"))
        assertEquals(DEFAULT_CBR_BITRATE_KBPS, json.getInt("bitrate_kbps"))
        assertEquals("mp4", json.getString("container"))
        assertEquals("/tmp/out", json.getString("output_dir"))
        assertEquals("/tmp/out/rec.mp4", json.getString("output_file"))
        val audio = json.getJSONObject("audio")
        assertTrue(audio.getBoolean("enabled"))
        assertTrue(audio.getBoolean("mic"))
        assertFalse(audio.getBoolean("internal"))
        val replay = json.getJSONObject("instant_replay")
        assertTrue(replay.getBoolean("enabled"))
        assertEquals(15, replay.getInt("seconds"))
    }

    @Test
    fun disabledAudioStillMarksSectionDisabled() {
        val settings = RecordingSettings(audioMic = false, audioInternal = false)
        val audio = JSONObject(settings.toConfigJson("/tmp", "/tmp/a.mp4")).getJSONObject("audio")
        assertFalse(audio.getBoolean("enabled"))
        assertFalse(settings.audioEnabled)
    }

    @Test
    fun replaySecondsAreSanitizedToKnownChoices() {
        assertEquals(30, RecordingSettings(replaySeconds = 45).sanitized().replaySeconds)
        assertEquals(60, RecordingSettings(replaySeconds = 60).sanitized().replaySeconds)
        assertEquals(15, RecordingSettings(replaySeconds = 15).sanitized().replaySeconds)
    }

    @Test
    fun statsParserReadsNativeSnapshot() {
        val raw = """
            {
              "state": "recording",
              "uptime_ms": 12500,
              "game_fps_estimated": 59,
              "recorded_fps": 58.4,
              "bitrate_current_kbps": 7200,
              "bitrate_target_kbps": 8000,
              "queue_depth": 2,
              "frames_dropped": 3,
              "frames_encoded": 700,
              "thermal_status": "fair",
              "thermal_temp_c": 46.5,
              "replay_buffer_used_kb": 2048,
              "replay_buffer_capacity_kb": 8192,
              "replay_saved_count": 1,
              "output_file": "/tmp/rec.mp4",
              "codec_mime": "video/hevc",
              "resolution": "1080p",
              "fps_mode": "auto",
              "audio_enabled": true,
              "last_bitrate_change_reason": "queue_depth_high",
              "error": null
            }
        """.trimIndent()
        val stats = StatsParser.parse(raw)!!
        assertEquals("recording", stats.state)
        assertEquals(12_500L, stats.uptimeMs)
        assertEquals(59, stats.gameFpsEstimated)
        assertEquals(58.4f, stats.recordedFps, 0.01f)
        assertEquals(7200, stats.bitrateCurrentKbps)
        assertEquals("HEVC", stats.codecLabel)
        assertEquals(46.5f, stats.thermalTempC!!, 0.01f)
        assertTrue(stats.isThermalWarning)
        assertNull(stats.error)
    }

    @Test
    fun statsParserHandlesNullTemperatureAndBadJson() {
        val stats = StatsParser.parse(
            """{"state":"recording","thermal_status":"nominal","thermal_temp_c":null}""",
        )!!
        assertNull(stats.thermalTempC)
        assertFalse(stats.isThermalWarning)
        assertNull(StatsParser.parse("not json"))
        assertNull(StatsParser.parse(""))
        assertNull(StatsParser.parse("""{"uptime_ms": 5}"""))
    }

    @Test
    fun thermalWarningTriggersFromStatusOrTemperature() {
        assertTrue(RecorderStats(thermalStatus = "serious").isThermalWarning)
        assertTrue(RecorderStats(thermalStatus = "critical").isThermalWarning)
        assertTrue(RecorderStats(thermalStatus = "fair", thermalTempC = 45f).isThermalWarning)
        assertFalse(RecorderStats(thermalStatus = "fair", thermalTempC = 44.9f).isThermalWarning)
    }

    @Test
    fun settingsSanitizeReplayLengthOnLoad() {
        val state = RecorderUiState(settings = RecordingSettings(replaySeconds = 99).sanitized())
        assertEquals(30, state.settings.replaySeconds)
    }

    @Test
    fun manualBitrateSerializesAndClampsToNativeLimits() {
        val autoSettings = RecordingSettings(resolution = ResolutionOption.P720, bitrateAuto = true)
        assertEquals(4_500, autoSettings.bitrateKbps)
        assertEquals(0, JSONObject(autoSettings.toConfigJson("/tmp", "/tmp/a.mp4")).getInt("bitrate_kbps"))

        val manual = RecordingSettings(bitrateAuto = false, manualBitrateKbps = 12_000)
        assertEquals(12_000, manual.bitrateKbps)
        assertEquals(12_000, JSONObject(manual.toConfigJson("/tmp", "/tmp/a.mp4")).getInt("bitrate_kbps"))

        val tooLow = RecordingSettings(bitrateAuto = false, manualBitrateKbps = 100).sanitized()
        assertEquals(MIN_BITRATE_KBPS, tooLow.manualBitrateKbps)
        assertEquals(MIN_BITRATE_KBPS, tooLow.bitrateKbps)

        val tooHigh = RecordingSettings(bitrateAuto = false, manualBitrateKbps = 250_000).sanitized()
        assertEquals(MAX_BITRATE_KBPS, tooHigh.manualBitrateKbps)
        assertEquals(MAX_BITRATE_KBPS, tooHigh.bitrateKbps)
    }

    @Test
    fun nativeResolutionUsesFullDisplayAndMapsToSupportedNativeConfig() {
        assertEquals(ResolutionOption.NATIVE, ResolutionOption.fromKey("native"))
        assertNull(ResolutionOption.NATIVE.targetLongSide)
        val settings = RecordingSettings(resolution = ResolutionOption.NATIVE, bitrateAuto = true)
        val json = JSONObject(settings.toConfigJson("/tmp", "/tmp/a.mp4"))
        assertEquals("1080p", json.getString("resolution"))
        assertEquals(0, json.getInt("bitrate_kbps"))
        assertEquals(8_000, settings.bitrateKbps)
    }

    @Test
    fun orientationDefaultsToAutoAndResolvesCaptureDimensionsForRotation() {
        val defaults = RecordingSettings()
        assertEquals(OrientationOption.AUTO, defaults.orientation)
        assertTrue(defaults.orientation.isAuto)
        assertEquals(OrientationOption.PORTRAIT, OrientationOption.fromKey("portrait"))
        assertEquals(OrientationOption.LANDSCAPE, OrientationOption.fromKey("landscape"))
        assertEquals(OrientationOption.AUTO, OrientationOption.fromKey("unknown"))

        val autoPortrait = resolveCaptureDimensions(
            displayWidth = 1080,
            displayHeight = 2400,
            displayDensityDpi = 420,
            resolution = ResolutionOption.P1080,
            orientation = OrientationOption.AUTO,
            displayIsLandscape = false,
        )
        assertEquals(864, autoPortrait.width)
        assertEquals(1920, autoPortrait.height)

        val autoLandscape = resolveCaptureDimensions(
            displayWidth = 1080,
            displayHeight = 2400,
            displayDensityDpi = 420,
            resolution = ResolutionOption.P1080,
            orientation = OrientationOption.AUTO,
            displayIsLandscape = true,
        )
        assertEquals(1920, autoLandscape.width)
        assertEquals(864, autoLandscape.height)

        val lockedLandscapeOnPortraitDisplay = resolveCaptureDimensions(
            displayWidth = 1080,
            displayHeight = 2400,
            displayDensityDpi = 420,
            resolution = ResolutionOption.P720,
            orientation = OrientationOption.LANDSCAPE,
            displayIsLandscape = false,
        )
        assertEquals(1280, lockedLandscapeOnPortraitDisplay.width)
        assertEquals(576, lockedLandscapeOnPortraitDisplay.height)

        val lockedPortraitOnLandscapeDisplay = resolveCaptureDimensions(
            displayWidth = 2400,
            displayHeight = 1080,
            displayDensityDpi = 420,
            resolution = ResolutionOption.NATIVE,
            orientation = OrientationOption.PORTRAIT,
            displayIsLandscape = true,
        )
        assertEquals(1080, lockedPortraitOnLandscapeDisplay.width)
        assertEquals(2400, lockedPortraitOnLandscapeDisplay.height)
    }

    @Test
    fun cbrDisablesAutoBitrateAndDefaultsToTwelveMbpsManual() {
        val cbrFromDefault = RecordingSettings(
            bitrateMode = BitrateModeOption.CBR,
            bitrateAuto = true,
        ).sanitized()
        assertFalse(cbrFromDefault.bitrateAuto)
        assertFalse(cbrFromDefault.isBitrateAutoEffective)
        assertEquals(DEFAULT_CBR_BITRATE_KBPS, cbrFromDefault.manualBitrateKbps)
        assertEquals(DEFAULT_CBR_BITRATE_KBPS, cbrFromDefault.bitrateKbps)
        assertEquals(
            DEFAULT_CBR_BITRATE_KBPS,
            JSONObject(cbrFromDefault.toConfigJson("/tmp", "/tmp/a.mp4")).getInt("bitrate_kbps"),
        )

        val cbrKeepHigherManual = RecordingSettings(
            bitrateMode = BitrateModeOption.CBR,
            bitrateAuto = true,
            manualBitrateKbps = 16_000,
        ).sanitized()
        assertFalse(cbrKeepHigherManual.bitrateAuto)
        assertEquals(16_000, cbrKeepHigherManual.manualBitrateKbps)

        val vbrAuto = RecordingSettings(
            resolution = ResolutionOption.NATIVE,
            bitrateMode = BitrateModeOption.VBR,
            bitrateAuto = true,
        ).sanitized()
        assertTrue(vbrAuto.bitrateAuto)
        assertTrue(vbrAuto.isBitrateAutoEffective)
        assertEquals(0, JSONObject(vbrAuto.toConfigJson("/tmp", "/tmp/b.mp4")).getInt("bitrate_kbps"))
    }

    @Test
    fun encoderProfileDefaultsToGameAndMapsKeys() {
        val defaults = RecordingSettings()
        assertEquals(EncoderProfileOption.GAME, defaults.encoderProfile)
        assertTrue(defaults.encoderProfile.isGame)
        assertEquals(EncoderProfileOption.BALANCED, EncoderProfileOption.fromKey("balanced"))
        assertFalse(EncoderProfileOption.BALANCED.isGame)
        assertEquals(EncoderProfileOption.GAME, EncoderProfileOption.fromKey("game"))
        assertEquals(EncoderProfileOption.GAME, EncoderProfileOption.fromKey("unknown"))
    }
}
