package io.framex.app.recorder

import android.content.SharedPreferences

/**
 * Persists [RecordingSettings] in app-private SharedPreferences so user choices
 * survive process restarts instead of resetting to defaults.
 */
class SettingsPreferences(private val prefs: SharedPreferences) {
    fun load(): RecordingSettings {
        val defaults = RecordingSettings()
        return RecordingSettings(
            resolution = ResolutionOption.fromKey(
                prefs.getString(KEY_RESOLUTION, defaults.resolution.key),
            ),
            orientation = OrientationOption.fromKey(
                prefs.getString(KEY_ORIENTATION, defaults.orientation.key),
            ),
            fps = FpsOption.fromKey(
                prefs.getString(KEY_FPS, defaults.fps.key),
            ),
            codec = CodecOption.fromKey(
                prefs.getString(KEY_CODEC, defaults.codec.key),
            ),
            encoderProfile = EncoderProfileOption.fromKey(
                prefs.getString(KEY_ENCODER_PROFILE, defaults.encoderProfile.key),
            ),
            bitrateMode = BitrateModeOption.fromKey(
                prefs.getString(KEY_BITRATE_MODE, defaults.bitrateMode.key),
            ),
            bitrateAuto = prefs.getBoolean(KEY_BITRATE_AUTO, defaults.bitrateAuto),
            manualBitrateKbps = prefs.getInt(
                KEY_MANUAL_BITRATE_KBPS,
                defaults.manualBitrateKbps,
            ),
            audioMic = prefs.getBoolean(KEY_AUDIO_MIC, defaults.audioMic),
            audioInternal = prefs.getBoolean(KEY_AUDIO_INTERNAL, defaults.audioInternal),
            replayEnabled = prefs.getBoolean(KEY_REPLAY_ENABLED, defaults.replayEnabled),
            replaySeconds = prefs.getInt(KEY_REPLAY_SECONDS, defaults.replaySeconds),
            thermalProtection = prefs.getBoolean(
                KEY_THERMAL_PROTECTION,
                defaults.thermalProtection,
            ),
        ).sanitized()
    }

    fun save(settings: RecordingSettings) {
        val safe = settings.sanitized()
        prefs.edit()
            .putString(KEY_RESOLUTION, safe.resolution.key)
            .putString(KEY_ORIENTATION, safe.orientation.key)
            .putString(KEY_FPS, safe.fps.key)
            .putString(KEY_CODEC, safe.codec.key)
            .putString(KEY_ENCODER_PROFILE, safe.encoderProfile.key)
            .putString(KEY_BITRATE_MODE, safe.bitrateMode.key)
            .putBoolean(KEY_BITRATE_AUTO, safe.bitrateAuto)
            .putInt(KEY_MANUAL_BITRATE_KBPS, safe.manualBitrateKbps)
            .putBoolean(KEY_AUDIO_MIC, safe.audioMic)
            .putBoolean(KEY_AUDIO_INTERNAL, safe.audioInternal)
            .putBoolean(KEY_REPLAY_ENABLED, safe.replayEnabled)
            .putInt(KEY_REPLAY_SECONDS, safe.replaySeconds)
            .putBoolean(KEY_THERMAL_PROTECTION, safe.thermalProtection)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "framex_prefs"

        private const val KEY_RESOLUTION = "settings_resolution"
        private const val KEY_ORIENTATION = "settings_orientation"
        private const val KEY_FPS = "settings_fps"
        private const val KEY_CODEC = "settings_codec"
        private const val KEY_ENCODER_PROFILE = "settings_encoder_profile"
        private const val KEY_BITRATE_MODE = "settings_bitrate_mode"
        private const val KEY_BITRATE_AUTO = "settings_bitrate_auto"
        private const val KEY_MANUAL_BITRATE_KBPS = "settings_manual_bitrate_kbps"
        private const val KEY_AUDIO_MIC = "settings_audio_mic"
        private const val KEY_AUDIO_INTERNAL = "settings_audio_internal"
        private const val KEY_REPLAY_ENABLED = "settings_replay_enabled"
        private const val KEY_REPLAY_SECONDS = "settings_replay_seconds"
        private const val KEY_THERMAL_PROTECTION = "settings_thermal_protection"
    }
}
