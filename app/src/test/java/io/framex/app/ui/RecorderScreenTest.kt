package io.framex.app.ui

import android.content.Context
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.framex.app.R
import io.framex.app.recorder.BitrateModeOption
import io.framex.app.recorder.CodecOption
import io.framex.app.recorder.DEFAULT_CBR_BITRATE_KBPS
import io.framex.app.recorder.EncoderProfileOption
import io.framex.app.recorder.FpsOption
import io.framex.app.recorder.OrientationOption
import io.framex.app.recorder.RecorderPhase
import io.framex.app.recorder.RecorderRepository
import io.framex.app.recorder.RecorderStats
import io.framex.app.recorder.RecordingSettings
import io.framex.app.recorder.ResolutionOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecorderScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var themeClicks = 0
    private var startClicks = 0
    private var stopClicks = 0
    private var replayClicks = 0

    @Before
    fun resetState() {
        RecorderRepository.onRecordingStopped(null)
        RecorderRepository.loadSettings(RecordingSettings())
        RecorderRepository.dismissError()
        themeClicks = 0
        startClicks = 0
        stopClicks = 0
        replayClicks = 0
    }

    private fun setScreen(
        theme: ThemeMode = ThemeMode.LIGHT,
        initialTab: RecorderTab = RecorderTab.RECORD,
    ) {
        compose.setContent {
            FrameXTheme(themeMode = theme) {
                RecorderScreen(
                    themeMode = theme,
                    onCycleTheme = { themeClicks += 1 },
                    onStart = { startClicks += 1 },
                    onStop = { stopClicks += 1 },
                    onSaveReplay = { replayClicks += 1 },
                    initialTab = initialTab,
                )
            }
        }
    }

    private fun clickText(text: String) {
        compose.onNodeWithText(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun clickTab(labelRes: Int) {
        val label = context.getString(labelRes)
        compose.onNode(
            hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab),
        ).performClick()
        compose.waitForIdle()
    }

    @Test
    fun idleScreenDrivesStartThemeAndSettingsControlsIncludingManualBitrate() {
        setScreen(ThemeMode.LIGHT)

        compose.onNodeWithText("1080p, Auto, Auto, Auto, VBR, Auto").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.button_start)).performClick()
        assertEquals(1, startClicks)

        compose.onNodeWithContentDescription("Theme: Light").performClick()
        assertEquals(1, themeClicks)

        clickTab(R.string.nav_settings)

        clickText("Native")
        assertEquals(ResolutionOption.NATIVE, RecorderRepository.state.value.settings.resolution)

        clickText("720p")
        assertEquals(ResolutionOption.P720, RecorderRepository.state.value.settings.resolution)

        clickText(context.getString(R.string.orientation_portrait))
        assertEquals(OrientationOption.PORTRAIT, RecorderRepository.state.value.settings.orientation)

        clickText(context.getString(R.string.orientation_landscape))
        assertEquals(OrientationOption.LANDSCAPE, RecorderRepository.state.value.settings.orientation)

        clickText("60 fps")
        assertEquals(FpsOption.F60, RecorderRepository.state.value.settings.fps)

        clickText("HEVC")
        assertEquals(CodecOption.HEVC, RecorderRepository.state.value.settings.codec)

        assertEquals(EncoderProfileOption.GAME, RecorderRepository.state.value.settings.encoderProfile)
        clickText(context.getString(R.string.encoder_profile_balanced))
        assertEquals(
            EncoderProfileOption.BALANCED,
            RecorderRepository.state.value.settings.encoderProfile,
        )
        compose.onNodeWithText(context.getString(R.string.encoder_profile_balanced_hint))
            .performScrollTo()
            .assertIsDisplayed()

        clickText(context.getString(R.string.encoder_profile_game))
        assertEquals(EncoderProfileOption.GAME, RecorderRepository.state.value.settings.encoderProfile)
        compose.onNodeWithText(context.getString(R.string.encoder_profile_game_hint))
            .performScrollTo()
            .assertIsDisplayed()

        clickText("CBR")
        assertEquals(BitrateModeOption.CBR, RecorderRepository.state.value.settings.bitrateMode)
        assertFalse(RecorderRepository.state.value.settings.bitrateAuto)
        assertEquals(
            DEFAULT_CBR_BITRATE_KBPS,
            RecorderRepository.state.value.settings.manualBitrateKbps,
        )
        compose.onNodeWithText(context.getString(R.string.bitrate_cbr_manual_note))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onAllNodesWithText(context.getString(R.string.bitrate_option_auto))
            .onLast()
            .performScrollTo()
            .assertIsNotEnabled()

        clickText("16 Mbps")
        assertEquals(16_000, RecorderRepository.state.value.settings.manualBitrateKbps)

        compose.onNodeWithText(context.getString(R.string.bitrate_manual_input_label))
            .performScrollTo()
            .performTextReplacement("24500")
        compose.waitForIdle()
        assertEquals(24_500, RecorderRepository.state.value.settings.manualBitrateKbps)

        clickText("VBR")
        compose.onAllNodesWithText(context.getString(R.string.bitrate_option_auto))
            .onLast()
            .performScrollTo()
            .performClick()
        compose.waitForIdle()
        assertTrue(RecorderRepository.state.value.settings.isBitrateAutoEffective)

        clickText(context.getString(R.string.mic_title))
        assertFalse(RecorderRepository.state.value.settings.audioMic)

        clickText(context.getString(R.string.internal_title))
        assertFalse(RecorderRepository.state.value.settings.audioInternal)
        compose.onNodeWithText(context.getString(R.string.audio_off_note))
            .performScrollTo()
            .assertIsDisplayed()

        clickText("30s")
        val replayBefore = RecorderRepository.state.value.settings.replayEnabled
        clickText(context.getString(R.string.replay_toggle_title))
        assertEquals(!replayBefore, RecorderRepository.state.value.settings.replayEnabled)

        clickText(context.getString(R.string.replay_toggle_title))
        assertEquals(replayBefore, RecorderRepository.state.value.settings.replayEnabled)
        compose.onNodeWithText("30s").performScrollTo().assertIsDisplayed()

        assertTrue(RecorderRepository.state.value.settings.thermalProtection)
        clickText(context.getString(R.string.thermal_toggle_title))
        assertFalse(RecorderRepository.state.value.settings.thermalProtection)
        compose.onNodeWithText(context.getString(R.string.thermal_off_note))
            .performScrollTo()
            .assertIsDisplayed()

        clickText(context.getString(R.string.thermal_toggle_title))
        assertTrue(RecorderRepository.state.value.settings.thermalProtection)
    }

    @Test
    fun galleryTabShowsEmptyStateAndFilterChips() {
        setScreen(ThemeMode.LIGHT)

        clickTab(R.string.nav_gallery)
        val emptyTitle = context.getString(R.string.gallery_empty_title)
        compose.waitUntil(timeoutMillis = 5_000L) {
            compose.onAllNodesWithText(emptyTitle).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(emptyTitle)
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.gallery_filter_recordings))
            .performScrollTo()
            .performClick()
        compose.onNodeWithText(context.getString(R.string.gallery_filter_replays))
            .performScrollTo()
            .performClick()
        compose.onNodeWithText(context.getString(R.string.gallery_refresh))
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun recordingShowsTimerReplayAndThermalBadgeAndLocksSettings() {
        RecorderRepository.beginStart()
        RecorderRepository.onRecordingStarted("rec_test.mp4")
        RecorderRepository.onStats(
            RecorderStats(
                state = "recording",
                uptimeMs = 65_000L,
                recordedFps = 60f,
                bitrateCurrentKbps = 8000,
                bitrateTargetKbps = 8000,
                framesEncoded = 120L,
                replayBufferUsedKb = 1024L,
                replayBufferCapacityKb = 4096L,
                thermalStatus = "serious",
                thermalTempC = 46f,
            ),
        )
        setScreen(ThemeMode.DARK)

        compose.onNodeWithText("01:05").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.hero_thermal_warning))
            .performScrollTo()
            .assertIsDisplayed()

        compose.onNodeWithText(context.getString(R.string.button_stop))
            .performScrollTo()
            .performClick()
        assertEquals(1, stopClicks)

        compose.onNodeWithText(context.getString(R.string.button_save_replay))
            .performScrollTo()
            .performClick()
        assertEquals(1, replayClicks)

        RecorderRepository.setSavingReplay(true)
        compose.waitForIdle()
        compose.onNodeWithText(context.getString(R.string.button_save_replay_busy))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, replayClicks)

        RecorderRepository.onReplaySaved("Movies/FrameX/replay_0001.mp4")
        compose.waitForIdle()
        compose.onNodeWithText("Replay saved: Movies/FrameX/replay_0001.mp4")
            .performScrollTo()
            .assertIsDisplayed()
        assertEquals(RecorderPhase.RECORDING, RecorderRepository.state.value.phase)
        compose.onNodeWithText(context.getString(R.string.button_stop))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithContentDescription("Theme: Dark")
            .assertIsDisplayed()

        clickTab(R.string.nav_settings)
        compose.onNodeWithText(context.getString(R.string.setup_locked_hint))
            .performScrollTo()
            .assertIsDisplayed()
        clickText("720p")
        assertEquals(ResolutionOption.P1080, RecorderRepository.state.value.settings.resolution)
    }

    @Test
    fun projectionDenialExplainsCauseAndDismissRestoresIdle() {
        val message = context.getString(R.string.error_projection_denied)
        RecorderRepository.reportError(message)
        setScreen(ThemeMode.LIGHT)

        compose.onNodeWithText(context.getString(R.string.hero_phase_error)).assertIsDisplayed()
        compose.onNodeWithText(message).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.button_start))
            .performScrollTo()
            .assertIsDisplayed()

        clickText(context.getString(R.string.error_dismiss))
        assertEquals(RecorderPhase.IDLE, RecorderRepository.state.value.phase)
        assertNull(RecorderRepository.state.value.errorMessage)
        compose.onNodeWithText(context.getString(R.string.hero_phase_idle))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText(message).assertDoesNotExist()

        assertTrue(RecorderRepository.state.value.canEditSettings)
    }
}
