package io.framex.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.framex.app.recorder.RecordingSettings

/** Runtime permissions FrameX asks for before a recording starts. */
object PermissionManager {
    fun hasAudioPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * Returns the permissions still missing for these settings. RECORD_AUDIO is
     * required for both microphone and internal playback capture. Notification
     * permission is requested alongside it but never blocks recording.
     */
    fun missingPermissions(context: Context, settings: RecordingSettings): List<String> {
        val missing = mutableListOf<String>()
        if (settings.audioEnabled && !hasAudioPermission(context)) {
            missing += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasNotificationPermission(context)
        ) {
            missing += Manifest.permission.POST_NOTIFICATIONS
        }
        return missing
    }
}
