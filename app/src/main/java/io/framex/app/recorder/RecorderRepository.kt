package io.framex.app.recorder

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/**
 * In-process store shared by the activity and the recording service. Both live
 * in the same process, so a StateFlow singleton keeps the UI in sync without
 * binding boilerplate.
 */
object RecorderRepository {
    private const val MAX_EVENTS = 40
    private val nextEventId = AtomicLong(1L)
    private val _state = MutableStateFlow(RecorderUiState())
    val state: StateFlow<RecorderUiState> = _state.asStateFlow()

    @Volatile
    var isUiVisible: Boolean = true
        private set

    @Volatile
    private var settingsPreferences: SettingsPreferences? = null

    fun setUiVisible(visible: Boolean) {
        isUiVisible = visible
    }

    fun attachPreferences(preferences: SettingsPreferences) {
        settingsPreferences = preferences
        _state.update { current ->
            if (current.canEditSettings) {
                current.copy(settings = preferences.load())
            } else {
                current
            }
        }
    }

    internal fun detachPreferences() {
        settingsPreferences = null
    }

    fun updateSettings(transform: (RecordingSettings) -> RecordingSettings) {
        var persisted: RecordingSettings? = null
        _state.update { current ->
            if (current.canEditSettings) {
                val next = transform(current.settings).sanitized()
                persisted = next
                current.copy(settings = next)
            } else {
                persisted = null
                current
            }
        }
        persisted?.let { settingsPreferences?.save(it) }
    }

    fun loadSettings(settings: RecordingSettings) {
        _state.update { it.copy(settings = settings.sanitized()) }
    }

    fun beginStart() {
        _state.update {
            it.copy(
                phase = RecorderPhase.STARTING,
                errorMessage = null,
                lastOutputName = null,
                lastReplayName = null,
                savingReplay = false,
                stats = RecorderStats(),
            )
        }
    }

    fun onRecordingStarted(outputName: String) {
        _state.update {
            it.copy(phase = RecorderPhase.RECORDING, errorMessage = null, lastOutputName = outputName)
        }
    }

    fun beginStop() {
        _state.update {
            if (it.phase == RecorderPhase.RECORDING || it.phase == RecorderPhase.STARTING) {
                it.copy(phase = RecorderPhase.STOPPING)
            } else {
                it
            }
        }
    }

    fun onRecordingStopped(finalStats: RecorderStats?, savedPath: String? = null) {
        _state.update { current ->
            current.copy(
                phase = RecorderPhase.IDLE,
                stats = finalStats ?: current.stats,
                lastOutputName = savedPath ?: current.lastOutputName,
                savingReplay = false,
            )
        }
    }

    fun reportError(message: String) {
        _state.update { it.copy(phase = RecorderPhase.ERROR, errorMessage = message, savingReplay = false) }
    }

    fun reportInlineError(message: String) {
        _state.update { it.copy(errorMessage = message) }
    }

    fun dismissError() {
        _state.update { current ->
            current.copy(
                errorMessage = null,
                phase = if (current.phase == RecorderPhase.ERROR) RecorderPhase.IDLE else current.phase,
            )
        }
    }

    fun clearInlineError() {
        _state.update { current ->
            if (current.phase == RecorderPhase.ERROR) current else current.copy(errorMessage = null)
        }
    }

    fun onStats(stats: RecorderStats) {
        _state.update { it.copy(stats = stats) }
    }

    fun setSavingReplay(saving: Boolean) {
        _state.update { it.copy(savingReplay = saving) }
    }

    fun onReplaySaved(path: String) {
        _state.update { it.copy(lastReplayName = path) }
        addEvent(EventKind.REPLAY_SAVED, path)
    }

    fun addEvent(kind: EventKind, detail: String) {
        val event = RecorderEvent(
            id = nextEventId.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            kind = kind,
            detail = detail,
        )
        _state.update { current ->
            current.copy(events = (listOf(event) + current.events).take(MAX_EVENTS))
        }
    }
}
