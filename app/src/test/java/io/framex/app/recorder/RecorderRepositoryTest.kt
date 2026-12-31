package io.framex.app.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderRepositoryTest {
    @Test
    fun recordingLocksSettingsAndErrorsAreDismissable() {
        val initial = RecorderRepository.state.value
        RecorderRepository.loadSettings(RecordingSettings())
        assertTrue(RecorderRepository.state.value.canStart)

        RecorderRepository.updateSettings { it.copy(audioInternal = false) }
        assertFalse(RecorderRepository.state.value.settings.audioInternal)
        RecorderRepository.loadSettings(RecordingSettings(replayEnabled = true))

        RecorderRepository.beginStart()
        assertFalse(RecorderRepository.state.value.canEditSettings)
        RecorderRepository.updateSettings { it.copy(resolution = ResolutionOption.P720) }
        assertEquals(ResolutionOption.P1080, RecorderRepository.state.value.settings.resolution)

        RecorderRepository.onRecordingStarted("rec_test.mp4")
        assertEquals(RecorderPhase.RECORDING, RecorderRepository.state.value.phase)
        assertFalse(RecorderRepository.state.value.canSaveReplay)

        RecorderRepository.onStats(
            RecorderStats(
                state = "recording",
                framesEncoded = 12,
                replayBufferUsedKb = 512,
                replayBufferCapacityKb = 4096,
            ),
        )
        assertTrue(RecorderRepository.state.value.canSaveReplay)

        RecorderRepository.setSavingReplay(true)
        RecorderRepository.onReplaySaved("Movies/FrameX/replay_test.mp4")
        assertEquals("Movies/FrameX/replay_test.mp4", RecorderRepository.state.value.lastReplayName)
        assertEquals(EventKind.REPLAY_SAVED, RecorderRepository.state.value.events.first().kind)
        assertEquals("Movies/FrameX/replay_test.mp4", RecorderRepository.state.value.events.first().detail)

        RecorderRepository.reportInlineError("replay failed")
        assertEquals("replay failed", RecorderRepository.state.value.errorMessage)
        RecorderRepository.dismissError()
        assertNull(RecorderRepository.state.value.errorMessage)
        assertEquals(RecorderPhase.RECORDING, RecorderRepository.state.value.phase)

        RecorderRepository.onRecordingStopped(null)
        assertEquals(RecorderPhase.IDLE, RecorderRepository.state.value.phase)
        assertTrue(RecorderRepository.state.value.canEditSettings)
        assertEquals("rec_test.mp4", RecorderRepository.state.value.lastOutputName)
        RecorderRepository.onRecordingStopped(null, "Movies/FrameX/rec_test.mp4")
        assertEquals("Movies/FrameX/rec_test.mp4", RecorderRepository.state.value.lastOutputName)

        RecorderRepository.reportError("start failed")
        assertEquals(RecorderPhase.ERROR, RecorderRepository.state.value.phase)
        RecorderRepository.dismissError()
        assertEquals(RecorderPhase.IDLE, RecorderRepository.state.value.phase)
        assertNull(RecorderRepository.state.value.errorMessage)
        RecorderRepository.loadSettings(initial.settings)
    }

    @Test
    fun eventLogKeepsNewestFortyOnly() {
        RecorderRepository.loadSettings(RecordingSettings())
        repeat(50) { index ->
            RecorderRepository.addEvent(EventKind.BITRATE_CHANGED, "event $index")
        }
        val events = RecorderRepository.state.value.events
        assertEquals(40, events.size)
        assertEquals("event 49", events.first().detail)
    }
}
