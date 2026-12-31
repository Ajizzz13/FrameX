package io.framex.app

import android.app.Activity
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import io.framex.app.recorder.EventKind
import io.framex.app.recorder.RecorderRepository
import io.framex.app.recorder.RecordingService
import io.framex.app.recorder.SettingsPreferences
import io.framex.app.ui.AppLanguage
import io.framex.app.ui.FrameXTheme
import io.framex.app.ui.LanguagePreferences
import io.framex.app.ui.LocalFrameXColors
import io.framex.app.ui.RecorderScreen
import io.framex.app.ui.ThemePreferences
import io.framex.app.ui.readSavedAppLanguage
import io.framex.app.ui.wrapWithAppLanguage

class MainActivity : ComponentActivity() {
    private lateinit var themePreferences: ThemePreferences
    private lateinit var languagePreferences: LanguagePreferences

    override fun attachBaseContext(newBase: Context) {
        val language = newBase.readSavedAppLanguage()
        super.attachBaseContext(newBase.wrapWithAppLanguage(language))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        val prefs = getSharedPreferences(ThemePreferences.PREFS_NAME, Context.MODE_PRIVATE)
        themePreferences = ThemePreferences(prefs)
        languagePreferences = LanguagePreferences(prefs)
        RecorderRepository.attachPreferences(SettingsPreferences(prefs))
        setContent {
            val context = this@MainActivity
            var themeMode by remember { mutableStateOf(themePreferences.load()) }
            var appLanguage by remember { mutableStateOf(languagePreferences.load()) }
            FrameXTheme(themeMode = themeMode) {
                val colors = LocalFrameXColors.current
                val view = LocalView.current
                SideEffect {
                    val controller = WindowCompat.getInsetsController(window, view)
                    controller.isAppearanceLightStatusBars = !colors.isDark
                    controller.isAppearanceLightNavigationBars = !colors.isDark
                }

                val reportError: (String) -> Unit = { message ->
                    RecorderRepository.reportError(message)
                    RecorderRepository.addEvent(EventKind.ERROR, message)
                }

                val projectionManager = remember {
                    context.getSystemService(MediaProjectionManager::class.java)
                }

                val projectionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult(),
                ) { result ->
                    val data = result.data
                    if (result.resultCode == Activity.RESULT_OK && data != null) {
                        val settings = RecorderRepository.state.value.settings
                        RecorderRepository.beginStart()
                        try {
                            ContextCompat.startForegroundService(
                                context,
                                RecordingService.startIntent(context, result.resultCode, data, settings),
                            )
                        } catch (t: Throwable) {
                            reportError(
                                context.getString(
                                    R.string.error_start_failed,
                                    t.message ?: context.getString(R.string.error_unknown),
                                ),
                            )
                        }
                    } else {
                        reportError(context.getString(R.string.error_projection_denied))
                    }
                }

                fun launchProjection() {
                    val manager = projectionManager
                    if (manager == null) {
                        reportError(context.getString(R.string.error_media_projection_unavailable))
                        return
                    }
                    try {
                        projectionLauncher.launch(manager.createScreenCaptureIntent())
                    } catch (_: Throwable) {
                        reportError(context.getString(R.string.error_media_projection_unavailable))
                    }
                }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions(),
                ) {
                    val current = RecorderRepository.state.value
                    if (current.canStart) {
                        if (current.settings.audioEnabled &&
                            !PermissionManager.hasAudioPermission(context)
                        ) {
                            reportError(context.getString(R.string.error_audio_permission))
                        } else {
                            launchProjection()
                        }
                    }
                }

                val onStart: () -> Unit = {
                    val current = RecorderRepository.state.value
                    if (current.canStart) {
                        val missing = PermissionManager.missingPermissions(context, current.settings)
                        if (missing.isNotEmpty()) {
                            try {
                                permissionLauncher.launch(missing.toTypedArray())
                            } catch (_: Throwable) {
                                reportError(context.getString(R.string.error_start_failed, context.getString(R.string.error_unknown)))
                            }
                        } else {
                            launchProjection()
                        }
                    }
                }

                val onStop: () -> Unit = {
                    try {
                        context.startService(RecordingService.stopIntent(context))
                    } catch (t: Throwable) {
                        reportError(
                            context.getString(
                                R.string.error_recording_failed,
                                t.message ?: context.getString(R.string.error_unknown),
                            ),
                        )
                    }
                }

                val onSaveReplay: () -> Unit = {
                    try {
                        context.startService(RecordingService.saveReplayIntent(context))
                    } catch (t: Throwable) {
                        RecorderRepository.reportInlineError(
                            context.getString(
                                R.string.error_replay_failed,
                                t.message ?: context.getString(R.string.error_unknown),
                            ),
                        )
                    }
                }

                RecorderScreen(
                    themeMode = themeMode,
                    onCycleTheme = {
                        val next = themeMode.next()
                        themePreferences.save(next)
                        themeMode = next
                    },
                    onStart = onStart,
                    onStop = onStop,
                    onSaveReplay = onSaveReplay,
                    appLanguage = appLanguage,
                    onSelectLanguage = { selected: AppLanguage ->
                        if (selected != appLanguage) {
                            languagePreferences.save(selected)
                            appLanguage = selected
                            recreate()
                        }
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        RecorderRepository.setUiVisible(true)
    }

    override fun onStop() {
        RecorderRepository.setUiVisible(false)
        super.onStop()
    }
}
