package io.framex.app.recorder

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SettingsPreferencesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = context.getSharedPreferences("framex_prefs_test", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        prefs.edit().clear().commit()
        RecorderRepository.detachPreferences()
        RecorderRepository.onRecordingStopped(null)
        RecorderRepository.loadSettings(RecordingSettings())
    }

    @After
    fun tearDown() {
        RecorderRepository.detachPreferences()
        RecorderRepository.onRecordingStopped(null)
        RecorderRepository.loadSettings(RecordingSettings())
        prefs.edit().clear().commit()
    }

    @Test
    fun savesAndRestoresEverySettingField() {
        val store = SettingsPreferences(prefs)
        val expected = RecordingSettings(
            resolution = ResolutionOption.NATIVE,
            orientation = OrientationOption.LANDSCAPE,
            fps = FpsOption.F90,
            codec = CodecOption.HEVC,
            encoderProfile = EncoderProfileOption.BALANCED,
            bitrateMode = BitrateModeOption.CBR,
            bitrateAuto = false,
            manualBitrateKbps = 24_000,
            audioMic = false,
            audioInternal = true,
            replayEnabled = false,
            replaySeconds = 60,
            thermalProtection = false,
        )
        store.save(expected)
        assertEquals(expected, store.load())
    }

    @Test
    fun repositoryLoadsAndPersistsUpdatesThroughAttachedPreferences() {
        val store = SettingsPreferences(prefs)
        RecorderRepository.attachPreferences(store)
        assertEquals(RecordingSettings(), RecorderRepository.state.value.settings)

        RecorderRepository.updateSettings {
            it.copy(
                resolution = ResolutionOption.P720,
                orientation = OrientationOption.PORTRAIT,
                fps = FpsOption.F60,
                encoderProfile = EncoderProfileOption.BALANCED,
                thermalProtection = false,
            )
        }

        val reloaded = store.load()
        assertEquals(ResolutionOption.P720, reloaded.resolution)
        assertEquals(OrientationOption.PORTRAIT, reloaded.orientation)
        assertEquals(FpsOption.F60, reloaded.fps)
        assertEquals(EncoderProfileOption.BALANCED, reloaded.encoderProfile)
        assertEquals(false, reloaded.thermalProtection)

        // Simulate a fresh launch with in-memory state reset to defaults.
        RecorderRepository.loadSettings(RecordingSettings())
        RecorderRepository.attachPreferences(SettingsPreferences(prefs))
        assertEquals(reloaded, RecorderRepository.state.value.settings)
    }

    @Test
    fun migratesLegacyCbrAutoPreferenceToManualTwelveMbps() {
        prefs.edit()
            .putString("settings_bitrate_mode", "cbr")
            .putBoolean("settings_bitrate_auto", true)
            .putInt("settings_manual_bitrate_kbps", 8_000)
            .commit()

        val loaded = SettingsPreferences(prefs).load()
        assertEquals(BitrateModeOption.CBR, loaded.bitrateMode)
        assertEquals(false, loaded.bitrateAuto)
        assertEquals(false, loaded.isBitrateAutoEffective)
        assertEquals(DEFAULT_CBR_BITRATE_KBPS, loaded.manualBitrateKbps)
        assertEquals(DEFAULT_CBR_BITRATE_KBPS, loaded.bitrateKbps)
    }
}
