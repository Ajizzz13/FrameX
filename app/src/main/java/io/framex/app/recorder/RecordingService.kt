package io.framex.app.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.framex.app.MainActivity
import io.framex.app.PermissionManager
import io.framex.app.R
import io.framex.app.audio.AacEncoder
import io.framex.app.audio.MicSink
import io.framex.app.audio.OboeMicCapture
import io.framex.app.audio.PlaybackCaptureSource
import io.framex.app.bridge.FrameXNative
import io.framex.app.bridge.RecorderCallback
import io.framex.app.ui.readSavedAppLanguage
import io.framex.app.ui.wrapWithAppLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Foreground service that owns the capture pipeline:
 * MediaProjection + VirtualDisplay feed the hardware encoder surface, the Rust
 * engine muxes and buffers, and audio flows from Oboe and internal playback
 * capture into the Rust mixer before AAC encoding.
 */
class RecordingService : Service() {

    override fun attachBaseContext(newBase: Context) {
        val language = newBase.readSavedAppLanguage()
        super.attachBaseContext(newBase.wrapWithAppLanguage(language))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val mainHandler = Handler(android.os.Looper.getMainLooper())
    private val stopStarted = AtomicBoolean(false)
    private val cleanupDone = AtomicBoolean(false)
    private val startRequested = AtomicBoolean(false)
    private val replaySaving = AtomicBoolean(false)
    private val displayListenerRegistered = AtomicBoolean(false)
    private val audioLock = Any()
    private val pendingPublishJobs = CopyOnWriteArrayList<Job>()

    @Volatile
    private var eosLatch = CountDownLatch(1)

    @Volatile
    private var handle: Long = 0L

    @Volatile
    private var settings: RecordingSettings = RecordingSettings()

    @Volatile
    private var recordingStarted = false

    @Volatile
    private var acceptVideoSamples = false

    @Volatile
    private var audioEngineActive = false

    @Volatile
    private var encoder: MediaCodec? = null

    @Volatile
    private var encoderThread: HandlerThread? = null

    @Volatile
    private var inputSurface: Surface? = null

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    private var mediaProjection: MediaProjection? = null

    @Volatile
    private var projectionCallback: MediaProjection.Callback? = null

    @Volatile
    private var aacEncoder: AacEncoder? = null

    @Volatile
    private var audioPumpThread: HandlerThread? = null

    @Volatile
    private var playbackSource: PlaybackCaptureSource? = null

    @Volatile
    private var micStarted = false

    @Volatile
    private var activeLandscape = false

    @Volatile
    private var targetRolloverLandscape: Boolean? = null

    @Volatile
    private var recordingStartWallMs: Long = 0L

    private var pollJob: Job? = null
    private var orientationRolloverJob: Job? = null
    private var projectionResultCode: Int = Activity.RESULT_OK
    private var sessionStartStampMs: Long = 0L
    private var segmentIndex: Int = 1
    private var outputFileName: String = ""
    private var codecMime: String = ""
    private var activeCodecLabel: String = ""
    private var activeFrameRateHint: Int = 60
    private var captureWidth: Int = 0
    private var captureHeight: Int = 0
    private var appliedBitrateKbps: Int = 0
    private var lastNotifiedBitrateKbps: Int = 0
    private var appliedBitrateMode: Int = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
    private var lastFramesDropped: Long = 0L
    private var lastThermalWarning: Boolean = false
    private var lastThermalPollMs: Long = 0L
    private var lastBatteryPollMs: Long = 0L
    private var cachedBatteryTempC: Float? = null

    private data class CreatedEncoder(
        val codec: MediaCodec,
        val surface: Surface,
        val mime: String,
        val label: String,
        val bitrateMode: Int,
        val frameRate: Int,
    )

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            if (!recordingStarted || stopStarted.get() || !settings.orientation.isAuto) return
            val newLandscape = isDisplayCurrentlyLandscape()
            if (newLandscape == activeLandscape) {
                targetRolloverLandscape = null
                orientationRolloverJob?.cancel()
                orientationRolloverJob = null
                return
            }
            if (targetRolloverLandscape == newLandscape && orientationRolloverJob?.isActive == true) {
                return
            }
            targetRolloverLandscape = newLandscape
            orientationRolloverJob?.cancel()
            orientationRolloverJob = scope.launch {
                delay(ORIENTATION_DEBOUNCE_MS)
                if (!recordingStarted || stopStarted.get()) return@launch
                lifecycleMutex.withLock {
                    if (!recordingStarted || stopStarted.get()) return@withLock
                    val confirmedLandscape = isDisplayCurrentlyLandscape()
                    if (confirmedLandscape != activeLandscape) {
                        rolloverForOrientationChange(confirmedLandscape)
                    }
                }
            }
        }
    }

    private val nativeCallback = object : RecorderCallback {
        override fun onStatsUpdate(statsJson: String) {
            val stats = StatsParser.parse(statsJson) ?: return
            RecorderRepository.onStats(stats)
        }

        override fun onError(code: Int, message: String) {
            // Replay errors return through nativeSaveInstantReplay as well, so
            // they are reported once by saveReplay().
            if (code == 2) return
            RecorderRepository.reportInlineError(message)
            RecorderRepository.addEvent(EventKind.ERROR, message)
        }

        @Suppress("UNUSED_PARAMETER")
        override fun onReplaySaved(path: String) {
            // The native layer reports its private render path. The service
            // announces the public MediaStore path once publishing completes.
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> requestStop()
            ACTION_SAVE_REPLAY -> requestSaveReplay()
            else -> if (!recordingStarted && !stopStarted.get()) {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        if (!startRequested.compareAndSet(false, true)) return
        settings = settingsFrom(intent)
        val projectionData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val initialNotification = buildOngoingNotification(getString(R.string.button_starting))
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                initialNotification,
                foregroundServiceTypes(settings),
            )
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed", t)
            failFast(
                getString(
                    R.string.error_start_failed,
                    t.message ?: getString(R.string.error_unknown),
                ),
            )
            return
        }
        if (settings.audioEnabled && !PermissionManager.hasAudioPermission(this)) {
            failFast(getString(R.string.error_audio_permission))
            return
        }
        if (projectionData == null || resultCode != Activity.RESULT_OK) {
            failFast(getString(R.string.error_media_projection_unavailable))
            return
        }
        scope.launch {
            lifecycleMutex.withLock {
                startRecordingInternal(resultCode, projectionData)
            }
        }
    }

    private fun foregroundServiceTypes(active: RecordingSettings): Int {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (active.audioEnabled && PermissionManager.hasAudioPermission(this) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        ) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return types
    }

    private fun failFast(message: String) {
        stopStarted.set(true)
        RecorderRepository.reportError(message)
        RecorderRepository.addEvent(EventKind.ERROR, message)
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private suspend fun startRecordingInternal(resultCode: Int, projectionData: Intent) {
        if (stopStarted.get()) return
        try {
            val projectionManager = getSystemService(MediaProjectionManager::class.java)
                ?: throw RecordingFailure(getString(R.string.error_media_projection_unavailable))
            val projection = try {
                projectionManager.getMediaProjection(resultCode, projectionData)
            } catch (t: Throwable) {
                Log.e(TAG, "getMediaProjection failed", t)
                null
            } ?: throw RecordingFailure(getString(R.string.error_media_projection_unavailable))
            mediaProjection = projection
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!stopStarted.get()) requestStop()
                }
            }
            projectionCallback = callback
            projection.registerCallback(callback, mainHandler)
            if (stopStarted.get()) return

            projectionResultCode = resultCode
            val directory = recordingsDir()
            if (!directory.exists() && !directory.mkdirs()) {
                throw RecordingFailure("Cannot create the recordings folder")
            }
            sessionStartStampMs = System.currentTimeMillis()
            segmentIndex = 1
            outputFileName = recordingFileName(sessionStartStampMs, partIndex = segmentIndex)
            val outputFile = File(directory, outputFileName)
            // Rust's fixed fps_mode drops already-encoded inter-frames in frame_pacing.rs,
            // breaking the H.264/HEVC reference chain and causing liquid/smearing corruption.
            // Pass "auto" so every encoded frame reaches the muxer intact.
            val configJson = settings.copy(fps = FpsOption.AUTO)
                .toConfigJson(directory.absolutePath, outputFile.absolutePath)
            val newHandle = try {
                FrameXNative.nativeInit(configJson)
            } catch (t: Throwable) {
                throw RecordingFailure(t.message ?: getString(R.string.error_unknown))
            }
            if (newHandle == 0L) throw RecordingFailure(getString(R.string.error_unknown))
            handle = newHandle
            FrameXNative.nativeSetCallback(newHandle, nativeCallback)

            val initialDisplayLandscape = isDisplayCurrentlyLandscape()
            val size = computeCaptureSize(initialDisplayLandscape)
            activeLandscape = initialDisplayLandscape
            captureWidth = size.width
            captureHeight = size.height
            eosLatch = CountDownLatch(1)
            val created = createVideoEncoder(size)
            encoder = created.codec
            inputSurface = created.surface
            activeCodecLabel = created.label
            activeFrameRateHint = created.frameRate
            if (stopStarted.get()) return
            if (!FrameXNative.nativeStart(newHandle, resultCode, created.surface)) {
                val message = FrameXNative.nativeLastError(newHandle)
                    .ifBlank { getString(R.string.error_unknown) }
                throw RecordingFailure(message)
            }
            if (stopStarted.get()) return
            appliedBitrateKbps = settings.bitrateKbps
            lastNotifiedBitrateKbps = appliedBitrateKbps
            appliedBitrateMode = created.bitrateMode
            val display = createVirtualDisplay(projection, size, created.surface)
            virtualDisplay = display
            acceptVideoSamples = true
            recordingStarted = true
            recordingStartWallMs = System.currentTimeMillis()
            registerDisplayListenerIfNeeded()
            RecorderRepository.onRecordingStarted(outputFileName)
            RecorderRepository.addEvent(EventKind.RECORDING_STARTED, outputFileName)
            val modeLabel = if (created.bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) {
                "CBR"
            } else {
                "VBR"
            }
            RecorderRepository.addEvent(
                EventKind.ENCODER_SELECTED,
                getString(
                    R.string.event_detail_encoder,
                    created.label,
                    modeLabel,
                    size.width,
                    size.height,
                ),
            )
            startAudio(projection, newHandle)
            if (stopStarted.get()) return
            postOngoingNotification()
            syncStats()
            startPolling()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            val detail = (t as? RecordingFailure)?.message?.takeIf { it.isNotBlank() }
                ?: t.message?.takeIf { it.isNotBlank() }
                ?: getString(R.string.error_unknown)
            Log.e(TAG, "startRecording failed: $detail", t)
            cleanupInternal(failureDetail = detail, duringStart = true)
        }
    }

    private fun registerDisplayListenerIfNeeded() {
        if (!settings.orientation.isAuto) return
        if (!displayListenerRegistered.compareAndSet(false, true)) return
        val manager = getSystemService(DisplayManager::class.java)
        if (manager == null) {
            displayListenerRegistered.set(false)
            return
        }
        manager.registerDisplayListener(displayListener, mainHandler)
    }

    private fun unregisterDisplayListener() {
        orientationRolloverJob?.cancel()
        orientationRolloverJob = null
        targetRolloverLandscape = null
        if (!displayListenerRegistered.compareAndSet(true, false)) return
        runCatching {
            getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
        }
    }

    private suspend fun rolloverForOrientationChange(newLandscape: Boolean) {
        if (!recordingStarted || stopStarted.get()) return
        val display = virtualDisplay ?: return
        val projection = mediaProjection ?: return
        val oldHandle = handle
        val oldOutputFileName = outputFileName
        val newSize = computeCaptureSize(newLandscape)
        if (newSize.width == captureWidth && newSize.height == captureHeight) {
            activeLandscape = newLandscape
            return
        }
        try {
            stopAudioInternal(oldHandle, disableNative = true)
            val oldCodec = encoder
            if (oldCodec != null && acceptVideoSamples) {
                runCatching { oldCodec.signalEndOfInputStream() }
                runCatching { eosLatch.await(EOS_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                delay(30L)
            }
            acceptVideoSamples = false
            runCatching { display.setSurface(null) }

            var oldStopError: String? = null
            if (oldHandle != 0L) {
                runCatching { FrameXNative.nativeStop(oldHandle) }
                val lastError = runCatching { FrameXNative.nativeLastError(oldHandle) }
                    .getOrDefault("")
                    .trim()
                if (lastError.isNotEmpty()) {
                    oldStopError = lastError
                }
                runCatching { FrameXNative.nativeSetCallback(oldHandle, null) }
                runCatching { FrameXNative.nativeRelease(oldHandle) }
                handle = 0L
            }
            releaseVideoResources()

            if (oldOutputFileName.isNotEmpty()) {
                val oldFile = File(recordingsDir(), oldOutputFileName)
                if (oldStopError == null && oldFile.exists()) {
                    val publishJob = scope.launch {
                        try {
                            MediaStorePublisher.publishVideo(
                                this@RecordingService,
                                oldFile,
                                oldOutputFileName,
                            )
                        } catch (t: Throwable) {
                            Log.e(TAG, "publishing rotated segment failed: $oldOutputFileName", t)
                        } finally {
                            runCatching { oldFile.delete() }
                        }
                    }
                    pendingPublishJobs.add(publishJob)
                    publishJob.invokeOnCompletion { pendingPublishJobs.remove(publishJob) }
                } else {
                    runCatching { oldFile.delete() }
                }
            }

            if (stopStarted.get()) return

            val directory = recordingsDir()
            segmentIndex += 1
            outputFileName = recordingFileName(sessionStartStampMs, partIndex = segmentIndex)
            val nextFile = File(directory, outputFileName)
            val configJson = settings.copy(fps = FpsOption.AUTO)
                .toConfigJson(directory.absolutePath, nextFile.absolutePath)
            val newHandle = try {
                FrameXNative.nativeInit(configJson)
            } catch (t: Throwable) {
                throw RecordingFailure(t.message ?: getString(R.string.error_unknown))
            }
            if (newHandle == 0L) throw RecordingFailure(getString(R.string.error_unknown))
            handle = newHandle
            FrameXNative.nativeSetCallback(newHandle, nativeCallback)

            lastFramesDropped = 0L
            lastThermalWarning = false
            lastThermalPollMs = 0L
            lastBatteryPollMs = 0L
            eosLatch = CountDownLatch(1)

            val created = createVideoEncoder(newSize)
            encoder = created.codec
            inputSurface = created.surface
            activeCodecLabel = created.label
            activeFrameRateHint = created.frameRate
            captureWidth = newSize.width
            captureHeight = newSize.height
            activeLandscape = newLandscape

            if (!FrameXNative.nativeStart(newHandle, projectionResultCode, created.surface)) {
                val message = FrameXNative.nativeLastError(newHandle)
                    .ifBlank { getString(R.string.error_unknown) }
                throw RecordingFailure(message)
            }

            appliedBitrateKbps = settings.bitrateKbps
            lastNotifiedBitrateKbps = appliedBitrateKbps
            appliedBitrateMode = created.bitrateMode

            display.resize(newSize.width, newSize.height, newSize.densityDpi)
            display.setSurface(created.surface)
            acceptVideoSamples = true
            startAudio(projection, newHandle)

            val orientationName = getString(
                if (newLandscape) R.string.orientation_landscape else R.string.orientation_portrait,
            )
            RecorderRepository.addEvent(
                EventKind.ORIENTATION_CHANGED,
                getString(
                    R.string.event_detail_orientation_rollover,
                    orientationName,
                    newSize.width,
                    newSize.height,
                    oldOutputFileName,
                ),
            )
            postOngoingNotification()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            val detail = (t as? RecordingFailure)?.message?.takeIf { it.isNotBlank() }
                ?: t.message?.takeIf { it.isNotBlank() }
                ?: getString(R.string.error_unknown)
            Log.e(TAG, "orientation rollover failed: $detail", t)
            cleanupInternal(failureDetail = detail, duringStart = false)
        }
    }

    private fun createVirtualDisplay(
        projection: MediaProjection,
        size: CaptureDimensions,
        surface: Surface,
    ): VirtualDisplay {
        val display = createLegacyVirtualDisplay(projection, size, surface)
        RecorderRepository.addEvent(
            EventKind.DISPLAY_REFRESH,
            getString(R.string.event_detail_refresh_default),
        )
        return display
    }

    @Suppress("DEPRECATION")
    private fun createLegacyVirtualDisplay(
        projection: MediaProjection,
        size: CaptureDimensions,
        surface: Surface,
    ): VirtualDisplay = projection.createVirtualDisplay(
        VIRTUAL_DISPLAY_NAME,
        size.width,
        size.height,
        size.densityDpi,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
        surface,
        null,
        null,
    ) ?: throw RecordingFailure(getString(R.string.error_media_projection_unavailable))

    private fun displayPeakRefreshRateHz(): Float {
        val display = getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return 0f
        val peak = try {
            display.supportedModes.maxOfOrNull { it.refreshRate } ?: 0f
        } catch (_: Throwable) {
            0f
        }
        if (peak > 0f) return peak
        return try {
            display.refreshRate
        } catch (_: Throwable) {
            0f
        }
    }

    private fun displayActiveRefreshRateHz(): Float {
        val display = getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return 0f
        val active = try {
            display.mode.refreshRate
        } catch (_: Throwable) {
            0f
        }
        if (active > 0f) return active
        val current = try {
            display.refreshRate
        } catch (_: Throwable) {
            0f
        }
        if (current > 0f) return current
        return displayPeakRefreshRateHz()
    }

    private fun isDisplayCurrentlyLandscape(): Boolean {
        val display = getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            val mode = try {
                display.mode
            } catch (_: Throwable) {
                null
            }
            val rotatedQuarterTurn = display.rotation == Surface.ROTATION_90 ||
                display.rotation == Surface.ROTATION_270
            if (mode != null && mode.physicalWidth > 0 && mode.physicalHeight > 0) {
                val naturalLandscape = mode.physicalWidth > mode.physicalHeight
                return naturalLandscape xor rotatedQuarterTurn
            }
            @Suppress("DEPRECATION")
            val point = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(point)
            if (point.x > 0 && point.y > 0) {
                return point.x > point.y
            }
        }
        val resMetrics = resources.displayMetrics
        return resMetrics.widthPixels > resMetrics.heightPixels
    }

    private fun computeCaptureSize(
        displayLandscape: Boolean = isDisplayCurrentlyLandscape(),
    ): CaptureDimensions {
        val windowManager = getSystemService(WindowManager::class.java)
        val realWidth: Int
        val realHeight: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && windowManager != null) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            realWidth = bounds.width()
            realHeight = bounds.height()
        } else {
            val metrics = DisplayMetrics()
            if (windowManager != null) {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.getRealMetrics(metrics)
            } else {
                metrics.setTo(resources.displayMetrics)
            }
            realWidth = metrics.widthPixels
            realHeight = metrics.heightPixels
        }
        return resolveCaptureDimensions(
            displayWidth = realWidth,
            displayHeight = realHeight,
            displayDensityDpi = resources.displayMetrics.densityDpi,
            resolution = settings.resolution,
            orientation = settings.orientation,
            displayIsLandscape = displayLandscape,
        )
    }

    private fun isHardwareEncoder(info: MediaCodecInfo): Boolean {
        if (info.isSoftwareOnly) return false
        val name = info.name.lowercase()
        return !name.startsWith("c2.android.") &&
            !name.startsWith("omx.google.") &&
            !name.startsWith("c2.google.")
    }

    private fun findHardwareEncoderCandidates(mime: String): List<MediaCodecInfo> {
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (_: Throwable) {
            return emptyList()
        }
        return infos
            .filter { info ->
                info.isEncoder &&
                    isHardwareEncoder(info) &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
            .sortedByDescending { it.isHardwareAccelerated }
    }

    private fun createVideoEncoder(size: CaptureDimensions): CreatedEncoder {
        val candidates: List<Pair<String, String>> = when (settings.codec) {
            CodecOption.AUTO -> listOf(
                MediaFormat.MIMETYPE_VIDEO_HEVC to "HEVC",
                MediaFormat.MIMETYPE_VIDEO_AVC to "H.264",
            )
            CodecOption.HEVC -> listOf(MediaFormat.MIMETYPE_VIDEO_HEVC to "HEVC")
            CodecOption.H264 -> listOf(MediaFormat.MIMETYPE_VIDEO_AVC to "H.264")
        }
        val frameRate = resolvedEncoderFrameRate()
        val activeDisplayHz = displayActiveRefreshRateHz()
        val hardwareByMime = candidates.map { (mime, label) ->
            Triple(mime, label, findHardwareEncoderCandidates(mime))
        }
        val tried = mutableSetOf<String>()
        var lastError: String? = null

        // Pass 1: hardware encoders advertising full size and frame rate support.
        for ((mime, label, infos) in hardwareByMime) {
            for (info in infos) {
                val videoCaps = try {
                    info.getCapabilitiesForType(mime).videoCapabilities
                } catch (_: Throwable) {
                    null
                }
                if (videoCaps?.areSizeAndRateSupported(size.width, size.height, frameRate.toDouble()) != true) {
                    continue
                }
                tried.add(info.name)
                val result = tryConfigureVideoEncoder(info, mime, label, size, frameRate, activeDisplayHz)
                if (result.first != null) return result.first!!
                lastError = result.second
            }
        }

        // Pass 2: hardware encoders supporting the size even if OEM rate tables are conservative.
        for ((mime, label, infos) in hardwareByMime) {
            for (info in infos) {
                if (info.name in tried) continue
                val videoCaps = try {
                    info.getCapabilitiesForType(mime).videoCapabilities
                } catch (_: Throwable) {
                    null
                }
                if (videoCaps?.isSizeSupported(size.width, size.height) != true) {
                    continue
                }
                tried.add(info.name)
                val result = tryConfigureVideoEncoder(info, mime, label, size, frameRate, activeDisplayHz)
                if (result.first != null) return result.first!!
                lastError = result.second
            }
        }

        // Pass 3: let hardware encoders validate configure() directly when capability tables
        // reject non-16-aligned capture dimensions (e.g. 1920x844 on MediaTek C2 encoders).
        for ((mime, label, infos) in hardwareByMime) {
            for (info in infos) {
                if (info.name in tried) continue
                tried.add(info.name)
                Log.w(TAG, "Trying hardware encoder ${info.name} ($label) without capability match for ${size.width}x${size.height}@${frameRate}fps")
                val result = tryConfigureVideoEncoder(info, mime, label, size, frameRate, activeDisplayHz)
                if (result.first != null) return result.first!!
                lastError = result.second
            }
        }

        val failureMessage = lastError ?: run {
            val requestedLabel = candidates.joinToString("/") { it.second }
            "${getString(R.string.error_no_encoder)} ($requestedLabel ${size.width}x${size.height}@${frameRate}fps)"
        }
        throw RecordingFailure(failureMessage)
    }

    private fun tryConfigureVideoEncoder(
        info: MediaCodecInfo,
        mime: String,
        label: String,
        size: CaptureDimensions,
        frameRate: Int,
        activeDisplayHz: Float,
    ): Pair<CreatedEncoder?, String?> {
        var createdCodec: MediaCodec? = null
        var createdSurface: Surface? = null
        var thread: HandlerThread? = null
        return try {
            val encoderCaps = try {
                info.getCapabilitiesForType(mime).encoderCapabilities
            } catch (_: Throwable) {
                null
            }
            val requestedMode = if (settings.bitrateMode == BitrateModeOption.CBR) {
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            } else {
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            }
            val resolvedMode = if (encoderCaps?.isBitrateModeSupported(requestedMode) == true) {
                requestedMode
            } else {
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            }
            val format = MediaFormat.createVideoFormat(mime, size.width, size.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, settings.bitrateKbps * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                // Only cap raw input frames pre-encode when the active display runs faster than
                // the chosen FPS target, avoiding jitter drops when Hz matches or is below FPS.
                if (!settings.fps.isAuto && activeDisplayHz > settings.fps.hintFps + 1f) {
                    setFloat(MAX_FPS_TO_ENCODER_KEY, settings.fps.hintFps.toFloat())
                }
                // Avoid KEY_LATENCY=1 so MediaTek/C2 encoders can pipeline freely without stalling input fences.
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_BITRATE_MODE, resolvedMode)
            }
            val codecThread = HandlerThread("framex-video-$label").also { it.start() }
            thread = codecThread
            val codec = MediaCodec.createByCodecName(info.name)
            createdCodec = codec
            codec.setCallback(VideoCallback(), Handler(codecThread.looper))
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            createdSurface = surface
            codecMime = mime
            codec.start()
            encoderThread = codecThread
            CreatedEncoder(codec, surface, mime, label, resolvedMode, frameRate) to null
        } catch (t: Throwable) {
            runCatching { createdSurface?.release() }
            runCatching { createdCodec?.release() }
            runCatching { thread?.quitSafely() }
            val reason = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "Hardware encoder ${info.name} ($label) failed for ${size.width}x${size.height}@${frameRate}fps: $reason")
            null to "$label (${info.name}): $reason"
        }
    }

    private fun resolvedEncoderFrameRate(): Int {
        if (!settings.fps.isAuto) return settings.fps.hintFps
        val peak = displayPeakRefreshRateHz()
        if (peak <= 0f) return 60
        return peak.roundToInt().coerceIn(30, 120)
    }

    private inner class VideoCallback : MediaCodec.Callback() {
        private var directBuffer: ByteBuffer = ByteBuffer.allocateDirect(INITIAL_VIDEO_DIRECT_BYTES)
        private var lastLatencyReportUs: Long = 0L

        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            // Surface input; the encoder pulls frames from its input surface.
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            var sampleLength = 0
            var samplePtsUs = info.presentationTimeUs
            var sampleFlags = info.flags
            var submitHandle = 0L
            var submittedDirect = false
            val isEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            try {
                val size = info.size
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                val sessionHandle = handle
                if (size > 0 && !isConfig && acceptVideoSamples && sessionHandle != 0L) {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null) {
                        if (buffer.isDirect) {
                            FrameXNative.nativeSubmitVideoDirectAt(
                                sessionHandle,
                                buffer,
                                info.offset,
                                size,
                                info.presentationTimeUs,
                                info.flags,
                            )
                            submittedDirect = true
                            samplePtsUs = info.presentationTimeUs
                            submitHandle = sessionHandle
                        } else {
                            if (size > directBuffer.capacity()) {
                                directBuffer = ByteBuffer.allocateDirect(size)
                            }
                            buffer.position(info.offset)
                            buffer.limit(info.offset + size)
                            directBuffer.clear()
                            directBuffer.put(buffer)
                            directBuffer.flip()
                            sampleLength = size
                            samplePtsUs = info.presentationTimeUs
                            sampleFlags = info.flags
                            submitHandle = sessionHandle
                        }
                    }
                }
            } catch (t: Throwable) {
                failAsync(t.message ?: getString(R.string.error_unknown))
            } finally {
                // Return the encoder buffer before latency reporting or fallback JNI.
                runCatching { codec.releaseOutputBuffer(index, false) }
            }
            if (submitHandle != 0L) {
                try {
                    if (!submittedDirect && sampleLength > 0) {
                        FrameXNative.nativeSubmitVideoDirect(
                            submitHandle,
                            directBuffer,
                            sampleLength,
                            samplePtsUs,
                            sampleFlags,
                        )
                    }
                    reportLatencyIfDue(submitHandle, samplePtsUs)
                } catch (t: Throwable) {
                    failAsync(t.message ?: getString(R.string.error_unknown))
                }
            }
            if (isEos) eosLatch.countDown()
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            failAsync(e.diagnosticInfo ?: e.message ?: getString(R.string.error_unknown))
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            try {
                val sessionHandle = handle
                if (sessionHandle == 0L) return
                val csd0 = copyFormatBuffer(format, "csd-0")
                val csd1 = copyFormatBuffer(format, "csd-1")
                if (csd0.isEmpty()) {
                    failAsync("Video encoder did not provide codec configuration")
                    return
                }
                val actualWidth = intFromFormat(format, MediaFormat.KEY_WIDTH, captureWidth)
                val actualHeight = intFromFormat(format, MediaFormat.KEY_HEIGHT, captureHeight)
                val configured = FrameXNative.nativeConfigureVideo(
                    sessionHandle,
                    codecMime,
                    actualWidth,
                    actualHeight,
                    csd0,
                    csd1,
                )
                if (!configured) {
                    val raw = runCatching { FrameXNative.nativeLastError(sessionHandle) }.getOrDefault("")
                    failAsync(raw.ifBlank { "Cannot configure the video track" })
                }
            } catch (t: Throwable) {
                failAsync(t.message ?: getString(R.string.error_unknown))
            }
        }

        private fun reportLatencyIfDue(sessionHandle: Long, presentationTimeUs: Long) {
            // Check interval in monotonic microseconds so queue telemetry stays live
            // without locking the native session on all 60-120 encoded frames per second.
            val nowUs = System.nanoTime() / 1_000L
            val minIntervalUs = if (appliedBitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) {
                LATENCY_REPORT_INTERVAL_CBR_US
            } else {
                LATENCY_REPORT_INTERVAL_VBR_US
            }
            if (lastLatencyReportUs > 0L && nowUs - lastLatencyReportUs < minIntervalUs) {
                return
            }
            lastLatencyReportUs = nowUs
            val latencyUs = (nowUs - presentationTimeUs).coerceIn(0L, 200_000L)
            val frameIntervalUs = 1_000_000L / activeFrameRateHint.coerceAtLeast(1)
            // Encoder latency expressed in frame intervals is the queue-depth
            // estimate handed to the adaptive bitrate controller.
            val depth = ((latencyUs + frameIntervalUs - 1L) / frameIntervalUs).coerceIn(0L, 30L).toInt()
            runCatching { FrameXNative.nativeReportQueueDepth(sessionHandle, depth) }
        }
    }

    private fun copyFormatBuffer(format: MediaFormat, key: String): ByteArray {
        val buffer = try {
            if (format.containsKey(key)) format.getByteBuffer(key) else null
        } catch (_: Throwable) {
            null
        } ?: return ByteArray(0)
        val duplicate = buffer.duplicate()
        val bytes = ByteArray(duplicate.remaining())
        if (bytes.isNotEmpty()) duplicate.get(bytes)
        return bytes
    }

    private fun intFromFormat(format: MediaFormat, key: String, fallback: Int): Int =
        try {
            if (format.containsKey(key)) format.getInteger(key) else fallback
        } catch (_: Throwable) {
            fallback
        }

    private fun failAsync(detail: String) {
        if (!stopStarted.compareAndSet(false, true)) return
        Log.e(TAG, "Encoder failure: $detail")
        scope.launch {
            lifecycleMutex.withLock {
                cleanupInternal(failureDetail = detail, duringStart = false)
            }
        }
    }

    private fun startAudio(projection: MediaProjection, sessionHandle: Long) {
        if (!settings.audioEnabled) return
        if (!PermissionManager.hasAudioPermission(this)) {
            RecorderRepository.addEvent(EventKind.AUDIO_STOPPED, getString(R.string.audio_all_failed))
            runCatching { FrameXNative.nativeDisableAudio(sessionHandle) }
            return
        }
        val encoder = AacEncoder(
            onConfig = { csd ->
                val configured = FrameXNative.nativeConfigureAudio(
                    sessionHandle,
                    AacEncoder.MIME,
                    AacEncoder.SAMPLE_RATE,
                    AacEncoder.CHANNELS,
                    csd,
                )
                if (!configured) {
                    val raw = FrameXNative.nativeLastError(sessionHandle)
                    throw IllegalStateException(raw.ifBlank { "Cannot configure the audio track" })
                }
            },
            onFrame = { buffer, offset, length, ptsUs, sampleCount ->
                if (audioEngineActive && length > 0) {
                    FrameXNative.nativeSubmitAudioDirectAt(
                        sessionHandle,
                        buffer,
                        offset,
                        length,
                        ptsUs,
                        sampleCount,
                    )
                }
            },
        )
        if (!encoder.start()) {
            RecorderRepository.addEvent(EventKind.AUDIO_STOPPED, getString(R.string.audio_aac_failed))
            runCatching { FrameXNative.nativeDisableAudio(sessionHandle) }
            return
        }
        aacEncoder = encoder
        audioEngineActive = true

        var micRunning = false
        var internalRunning = false
        if (settings.audioMic) {
            val sink = object : MicSink {
                private var fallbackDirect: ByteBuffer? = null

                override fun onMicPcm(data: ByteArray, length: Int, ptsUs: Long) {
                    if (!audioEngineActive) return
                    val limit = length.coerceIn(0, data.size)
                    if (limit == 0) return
                    val direct = fallbackDirect?.takeIf { it.capacity() >= limit }
                        ?: ByteBuffer.allocateDirect(limit).also { fallbackDirect = it }
                    direct.clear()
                    direct.put(data, 0, limit)
                    direct.flip()
                    FrameXNative.nativeOnAudioDirect(sessionHandle, direct, limit, ptsUs, true)
                }

                override fun onMicPcmDirect(buffer: ByteBuffer, length: Int, ptsUs: Long) {
                    if (!audioEngineActive || length <= 0) return
                    FrameXNative.nativeOnAudioDirect(sessionHandle, buffer, length, ptsUs, true)
                }
            }
            micRunning = try {
                OboeMicCapture.start(
                    sink,
                    AacEncoder.SAMPLE_RATE,
                    AacEncoder.CHANNELS,
                    sessionHandle,
                )
            } catch (_: Throwable) {
                false
            }
            if (micRunning) {
                micStarted = true
            } else {
                runCatching { OboeMicCapture.stop() }
                RecorderRepository.addEvent(EventKind.AUDIO_STOPPED, getString(R.string.audio_mic_failed))
            }
        }
        if (settings.audioInternal) {
            val source = PlaybackCaptureSource(projection) { buffer, length, ptsUs ->
                if (audioEngineActive && length > 0) {
                    FrameXNative.nativeOnAudioDirect(sessionHandle, buffer, length, ptsUs, false)
                }
            }
            internalRunning = source.start()
            if (internalRunning) {
                playbackSource = source
            } else {
                runCatching { source.stop() }
                RecorderRepository.addEvent(EventKind.AUDIO_STOPPED, getString(R.string.audio_internal_failed))
            }
        }
        if (!micRunning && !internalRunning) {
            RecorderRepository.addEvent(EventKind.AUDIO_STOPPED, getString(R.string.audio_all_failed))
            stopAudioInternal(sessionHandle, disableNative = true)
            return
        }
        startAudioPump(sessionHandle)
    }

    private fun startAudioPump(sessionHandle: Long) {
        val thread = HandlerThread("framex-audio-pump").also { it.start() }
        runCatching {
            Process.setThreadPriority(thread.threadId, Process.THREAD_PRIORITY_AUDIO)
        }
        audioPumpThread = thread
        val handler = Handler(thread.looper)
        val drainDirect = ByteBuffer.allocateDirect(DRAIN_MAX_SAMPLES * 2)
        val tick = object : Runnable {
            override fun run() {
                if (!audioEngineActive || !recordingStarted || stopStarted.get()) return
                val encoder = aacEncoder ?: return
                val drainedBytes = try {
                    FrameXNative.nativeDrainMixedAudioDirect(
                        sessionHandle,
                        drainDirect,
                        DRAIN_MAX_SAMPLES,
                    )
                } catch (_: Throwable) {
                    0
                }
                if (drainedBytes > 0) {
                    val ok = encoder.queuePcmDirect(drainDirect, drainedBytes)
                    if (!ok) {
                        audioRuntimeFailure(sessionHandle)
                        return
                    }
                }
                handler.postDelayed(this, AUDIO_PUMP_INTERVAL_MS)
            }
        }
        handler.post(tick)
    }

    private fun audioRuntimeFailure(sessionHandle: Long) {
        if (!audioEngineActive) return
        RecorderRepository.addEvent(EventKind.AUDIO_STOPPED, getString(R.string.audio_runtime_failed))
        stopAudioInternal(sessionHandle, disableNative = true)
    }

    private fun stopAudioInternal(sessionHandle: Long, disableNative: Boolean) {
        synchronized(audioLock) {
            val wasActive = audioEngineActive
            audioEngineActive = false
            val pump = audioPumpThread
            audioPumpThread = null
            runCatching { pump?.quitSafely() }
            val playback = playbackSource
            playbackSource = null
            runCatching { playback?.stop() }
            if (micStarted) {
                runCatching { OboeMicCapture.stop() }
                micStarted = false
            }
            runCatching { aacEncoder?.stop() }
            aacEncoder = null
            if (disableNative && wasActive && sessionHandle != 0L && sessionHandle == handle) {
                runCatching { FrameXNative.nativeDisableAudio(sessionHandle) }
            }
        }
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && recordingStarted && !stopStarted.get()) {
                val intervalMs = when {
                    RecorderRepository.isUiVisible -> STATS_POLL_FOREGROUND_MS
                    appliedBitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR &&
                        !settings.thermalProtection -> STATS_POLL_BACKGROUND_CBR_MS
                    else -> STATS_POLL_BACKGROUND_MS
                }
                delay(intervalMs)
                if (!isActive || !recordingStarted || stopStarted.get()) break
                syncStats()
            }
        }
    }

    private fun syncStats() {
        if (stopStarted.get() || !recordingStarted) return
        val sessionHandle = handle
        if (sessionHandle == 0L) return
        val now = SystemClock.elapsedRealtime()
        if (settings.thermalProtection && now - lastThermalPollMs >= THERMAL_POLL_INTERVAL_MS) {
            lastThermalPollMs = now
            val (status, temperature) = readThermalState()
            runCatching { FrameXNative.nativeReportThermal(sessionHandle, status, temperature) }
        }
        val json = runCatching { FrameXNative.nativeGetStats(sessionHandle) }.getOrNull() ?: return
        val stats = StatsParser.parse(json) ?: return
        RecorderRepository.onStats(stats)

        if (stats.framesDropped > lastFramesDropped) {
            val delta = stats.framesDropped - lastFramesDropped
            RecorderRepository.addEvent(
                EventKind.FRAMES_DROPPED,
                getString(R.string.event_detail_frames_dropped, delta),
            )
            lastFramesDropped = stats.framesDropped
        }

        if (appliedBitrateMode != MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR &&
            stats.bitrateCurrentKbps > 0 &&
            stats.bitrateCurrentKbps != appliedBitrateKbps
        ) {
            val previous = if (appliedBitrateKbps > 0) appliedBitrateKbps else stats.bitrateTargetKbps
            if (applyBitrate(stats.bitrateCurrentKbps)) {
                appliedBitrateKbps = stats.bitrateCurrentKbps
                if (stats.bitrateCurrentKbps != previous) {
                    RecorderRepository.addEvent(
                        EventKind.BITRATE_CHANGED,
                        getString(
                            R.string.event_detail_bitrate,
                            formatBitrate(previous),
                            formatBitrate(stats.bitrateCurrentKbps),
                            localizedReason(stats.lastBitrateChangeReason),
                        ),
                    )
                }
            }
        }

        val showThermalWarning = settings.thermalProtection && stats.isThermalWarning
        if (showThermalWarning && !lastThermalWarning) {
            RecorderRepository.addEvent(
                EventKind.THERMAL_WARNING,
                getString(R.string.event_detail_thermal, thermalLabel(stats)),
            )
        }
        lastThermalWarning = showThermalWarning

        if (appliedBitrateKbps > 0 && appliedBitrateKbps != lastNotifiedBitrateKbps) {
            lastNotifiedBitrateKbps = appliedBitrateKbps
            postOngoingNotification()
        }
    }

    private fun applyBitrate(kbps: Int): Boolean {
        val codec = encoder ?: return false
        return try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000)
            }
            codec.setParameters(params)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun localizedReason(reason: String): String = when (reason) {
        "queue_depth_high" -> getString(R.string.reason_queue_depth_high)
        "queue_depth_low" -> getString(R.string.reason_queue_depth_low)
        "thermal" -> getString(R.string.reason_thermal)
        else -> reason.ifBlank { getString(R.string.option_auto) }
    }

    private fun thermalLabel(stats: RecorderStats): String {
        val temperature = stats.thermalTempC
        if (temperature != null && temperature > 0f) {
            return String.format(Locale.getDefault(), "%.1f °C", temperature)
        }
        return when (stats.thermalStatus) {
            "fair" -> getString(R.string.thermal_status_fair)
            "serious" -> getString(R.string.thermal_status_serious)
            "critical" -> getString(R.string.thermal_status_critical)
            else -> getString(R.string.thermal_status_fair)
        }
    }

    private fun readThermalState(): Pair<String, Float> {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBatteryPollMs >= BATTERY_TEMP_POLL_INTERVAL_MS || lastBatteryPollMs == 0L) {
            lastBatteryPollMs = now
            cachedBatteryTempC = readBatteryTemperatureC()
        }
        val power = getSystemService(PowerManager::class.java)
        val raw = power?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        val status = when (raw) {
            PowerManager.THERMAL_STATUS_NONE -> "nominal"
            PowerManager.THERMAL_STATUS_LIGHT -> "fair"
            PowerManager.THERMAL_STATUS_MODERATE -> "serious"
            PowerManager.THERMAL_STATUS_SEVERE,
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "critical"
            else -> "nominal"
        }
        return status to (cachedBatteryTempC ?: -1f)
    }

    private fun readBatteryTemperatureC(): Float? {
        val intent = try {
            ContextCompat.registerReceiver(
                this,
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (_: Throwable) {
            null
        } ?: return null
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (tenths == Int.MIN_VALUE || tenths <= 0) return null
        return tenths / 10f
    }

    private fun requestSaveReplay() {
        if (!recordingStarted || stopStarted.get() || !settings.replayEnabled) return
        if (!replaySaving.compareAndSet(false, true)) return
        RecorderRepository.setSavingReplay(true)
        scope.launch {
            var failure: String? = null
            var publicPath: String? = null
            var renderTemp: File? = null
            try {
                lifecycleMutex.withLock {
                    if (stopStarted.get()) return@withLock
                    val sessionHandle = handle
                    if (sessionHandle == 0L) {
                        failure = getString(R.string.error_replay_failed, getString(R.string.error_unknown))
                    } else {
                        val temp = File(recordingsDir(), replayFileName(System.currentTimeMillis()))
                        val saved = FrameXNative.nativeSaveInstantReplay(sessionHandle, temp.absolutePath)
                        if (!saved) {
                            val raw = runCatching { FrameXNative.nativeLastError(sessionHandle) }.getOrDefault("")
                            failure = getString(
                                R.string.error_replay_failed,
                                raw.ifBlank { getString(R.string.error_unknown) },
                            )
                            runCatching { temp.delete() }
                        } else {
                            renderTemp = temp
                        }
                    }
                }
                val temp = renderTemp
                if (failure == null && temp != null) {
                    try {
                        publicPath = MediaStorePublisher.publishVideo(
                            this@RecordingService,
                            temp,
                            temp.name,
                        )
                    } catch (t: Throwable) {
                        Log.e(TAG, "publishing replay failed", t)
                        failure = getString(
                            R.string.error_replay_failed,
                            getString(R.string.error_storage_failed),
                        )
                    } finally {
                        runCatching { temp.delete() }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                failure = getString(
                    R.string.error_replay_failed,
                    t.message ?: getString(R.string.error_unknown),
                )
                renderTemp?.let { runCatching { it.delete() } }
            } finally {
                replaySaving.set(false)
                RecorderRepository.setSavingReplay(false)
                val savedPath = publicPath
                if (savedPath != null) {
                    RecorderRepository.onReplaySaved(savedPath)
                    postReplaySavedNotification(savedPath)
                }
                val message = failure
                if (message != null && !stopStarted.get()) {
                    RecorderRepository.reportInlineError(message)
                    RecorderRepository.addEvent(EventKind.ERROR, message)
                }
            }
        }
    }

    private fun requestStop() {
        if (!stopStarted.compareAndSet(false, true)) return
        RecorderRepository.beginStop()
        scope.launch {
            lifecycleMutex.withLock {
                cleanupInternal(failureDetail = null, duringStart = false)
            }
        }
    }

    private suspend fun cleanupInternal(failureDetail: String?, duringStart: Boolean) {
        if (!cleanupDone.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            stopStarted.set(true)
            unregisterDisplayListener()
            pollJob?.cancel()
            pollJob = null
            val sessionHandle = handle
            stopAudioInternal(sessionHandle, disableNative = true)
            val display = virtualDisplay
            virtualDisplay = null
            runCatching { display?.release() }

            val wasStarted = recordingStarted
            val codec = encoder
            if (codec != null && acceptVideoSamples) {
                runCatching { codec.signalEndOfInputStream() }
                runCatching { eosLatch.await(EOS_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                delay(30L)
            }
            acceptVideoSamples = false

            var finalStats: RecorderStats? = null
            var stopError: String? = null
            if (sessionHandle != 0L) {
                runCatching { FrameXNative.nativeStop(sessionHandle) }
                val lastError = runCatching { FrameXNative.nativeLastError(sessionHandle) }
                    .getOrDefault("")
                    .trim()
                val json = runCatching { FrameXNative.nativeGetStats(sessionHandle) }.getOrDefault("")
                finalStats = StatsParser.parse(json)
                if (wasStarted && failureDetail == null && lastError.isNotEmpty()) {
                    stopError = lastError
                }
                runCatching { FrameXNative.nativeSetCallback(sessionHandle, null) }
                runCatching { FrameXNative.nativeRelease(sessionHandle) }
                handle = 0L
            }
            releaseVideoResources()
            val projection = mediaProjection
            mediaProjection = null
            val callback = projectionCallback
            projectionCallback = null
            if (projection != null) {
                if (callback != null) runCatching { projection.unregisterCallback(callback) }
                runCatching { projection.stop() }
            }
            recordingStarted = false

            val failure = failureDetail ?: stopError
            var publishFailure: String? = null
            var publicPath: String? = null
            if (failure == null && wasStarted && outputFileName.isNotEmpty()) {
                val temp = File(recordingsDir(), outputFileName)
                try {
                    publicPath = MediaStorePublisher.publishVideo(
                        this@RecordingService,
                        temp,
                        outputFileName,
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "publishing recording failed", t)
                    publishFailure = getString(R.string.error_storage_failed)
                } finally {
                    runCatching { temp.delete() }
                }
            } else if (outputFileName.isNotEmpty()) {
                runCatching { File(recordingsDir(), outputFileName).delete() }
            }
            pendingPublishJobs.toList().forEach { job ->
                runCatching { job.join() }
            }
            val finalFailure = failure ?: publishFailure
            val startFailure = duringStart || !wasStarted
            if (finalFailure != null) {
                val message = getString(
                    if (startFailure) R.string.error_start_failed else R.string.error_recording_failed,
                    finalFailure,
                )
                RecorderRepository.reportError(message)
                RecorderRepository.addEvent(EventKind.ERROR, message)
            } else {
                RecorderRepository.onRecordingStopped(finalStats, publicPath)
                if (wasStarted) {
                    RecorderRepository.addEvent(
                        EventKind.RECORDING_STOPPED,
                        getString(
                            R.string.event_detail_recording_stopped,
                            publicPath ?: outputFileName,
                            formatDuration(finalStats?.uptimeMs ?: 0L),
                        ),
                    )
                }
            }
            appliedBitrateKbps = 0
            lastNotifiedBitrateKbps = 0
            lastFramesDropped = 0L
            lastThermalWarning = false
            recordingStartWallMs = 0L
            runCatching { ServiceCompat.stopForeground(this@RecordingService, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
    }

    private fun releaseVideoResources() {
        val codec = encoder
        encoder = null
        if (codec != null) {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        val surface = inputSurface
        inputSurface = null
        runCatching { surface?.release() }
        val thread = encoderThread
        encoderThread = null
        runCatching { thread?.quitSafely() }
    }

    private fun recordingsDir(): File {
        val base = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        return File(base, "recordings")
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            enableVibration(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(channel)
    }

    private fun openAppPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildOngoingNotification(
        text: String,
        showChronometer: Boolean = false,
    ): Notification {
        val useChrono = showChronometer && recordingStartWallMs > 0L
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setContentIntent(openAppPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(useChrono)
            .apply {
                if (useChrono) {
                    setWhen(recordingStartWallMs)
                    setUsesChronometer(true)
                }
            }
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(
                R.drawable.ic_stat_record,
                getString(R.string.notif_action_stop),
                PendingIntent.getService(
                    this,
                    1,
                    stopIntent(this),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        if (settings.replayEnabled) {
            builder.addAction(
                R.drawable.ic_stat_record,
                getString(R.string.notif_action_replay),
                PendingIntent.getService(
                    this,
                    2,
                    saveReplayIntent(this),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
        return builder.build()
    }

    private fun postOngoingNotification() {
        val bitrate = if (appliedBitrateKbps > 0) appliedBitrateKbps else settings.bitrateKbps
        val codecPart = activeCodecLabel.ifBlank { settings.codec.label }
        val modePart = if (captureWidth > 0 && captureHeight > 0) {
            "${captureWidth}x${captureHeight} · $codecPart"
        } else {
            "${settings.resolution.label} · $codecPart"
        }
        val text = getString(R.string.notif_text, modePart, formatBitrate(bitrate))
        postNotification(
            NOTIFICATION_ID,
            buildOngoingNotification(text, showChronometer = true),
        )
    }

    private fun postReplaySavedNotification(path: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setContentTitle(getString(R.string.event_kind_replay_saved))
            .setContentText(getString(R.string.saved_replay, path))
            .setStyle(NotificationCompat.BigTextStyle().bigText(getString(R.string.saved_replay, path)))
            .setContentIntent(openAppPendingIntent())
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        postNotification(REPLAY_NOTIFICATION_ID, notification)
    }

    @SuppressLint("MissingPermission") // postNotification checks POST_NOTIFICATIONS first.
    private fun postNotification(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching { NotificationManagerCompat.from(this).notify(id, notification) }
    }

    override fun onDestroy() {
        unregisterDisplayListener()
        pollJob?.cancel()
        pollJob = null
        stopAudioInternal(handle, disableNative = false)
        acceptVideoSamples = false
        val sessionHandle = handle
        if (sessionHandle != 0L) {
            runCatching { FrameXNative.nativeStop(sessionHandle) }
            runCatching { FrameXNative.nativeSetCallback(sessionHandle, null) }
            runCatching { FrameXNative.nativeRelease(sessionHandle) }
            handle = 0L
        }
        val display = virtualDisplay
        virtualDisplay = null
        runCatching { display?.release() }
        releaseVideoResources()
        val projection = mediaProjection
        val callback = projectionCallback
        mediaProjection = null
        projectionCallback = null
        if (projection != null) {
            if (callback != null) runCatching { projection.unregisterCallback(callback) }
            runCatching { projection.stop() }
        }
        recordingStarted = false
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FrameXService"
        private const val VIRTUAL_DISPLAY_NAME = "FrameX"
        private const val CHANNEL_ID = "framex_recording"
        private const val NOTIFICATION_ID = 1001
        private const val REPLAY_NOTIFICATION_ID = 1002

        const val ACTION_START = "io.framex.app.action.START"
        const val ACTION_STOP = "io.framex.app.action.STOP"
        const val ACTION_SAVE_REPLAY = "io.framex.app.action.SAVE_REPLAY"

        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val EXTRA_RESOLUTION = "extra_resolution"
        private const val EXTRA_ORIENTATION = "extra_orientation"
        private const val EXTRA_FPS = "extra_fps"
        private const val EXTRA_CODEC = "extra_codec"
        private const val EXTRA_BITRATE_MODE = "extra_bitrate_mode"
        private const val EXTRA_BITRATE_AUTO = "extra_bitrate_auto"
        private const val EXTRA_MANUAL_BITRATE_KBPS = "extra_manual_bitrate_kbps"
        private const val EXTRA_AUDIO_MIC = "extra_audio_mic"
        private const val EXTRA_AUDIO_INTERNAL = "extra_audio_internal"
        private const val EXTRA_REPLAY_ENABLED = "extra_replay_enabled"
        private const val EXTRA_REPLAY_SECONDS = "extra_replay_seconds"
        private const val EXTRA_THERMAL_PROTECTION = "extra_thermal_protection"

        private const val AUDIO_PUMP_INTERVAL_MS = 20L
        private const val DRAIN_MAX_SAMPLES = 4_800
        private const val INITIAL_VIDEO_DIRECT_BYTES = 512 * 1024
        private const val ORIENTATION_DEBOUNCE_MS = 350L
        private const val STATS_POLL_FOREGROUND_MS = 1_000L
        private const val STATS_POLL_BACKGROUND_MS = 3_000L
        private const val STATS_POLL_BACKGROUND_CBR_MS = 5_000L
        private const val THERMAL_POLL_INTERVAL_MS = 5_000L
        private const val BATTERY_TEMP_POLL_INTERVAL_MS = 10_000L
        private const val LATENCY_REPORT_INTERVAL_VBR_US = 200_000L
        private const val LATENCY_REPORT_INTERVAL_CBR_US = 500_000L
        private const val EOS_TIMEOUT_MS = 700L
        private const val MAX_FPS_TO_ENCODER_KEY = "max-fps-to-encoder"

        fun startIntent(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            settings: RecordingSettings,
        ): Intent = Intent(context, RecordingService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
            putExtra(EXTRA_RESOLUTION, settings.resolution.key)
            putExtra(EXTRA_ORIENTATION, settings.orientation.key)
            putExtra(EXTRA_FPS, settings.fps.key)
            putExtra(EXTRA_CODEC, settings.codec.key)
            putExtra(EXTRA_BITRATE_MODE, settings.bitrateMode.key)
            putExtra(EXTRA_BITRATE_AUTO, settings.bitrateAuto)
            putExtra(EXTRA_MANUAL_BITRATE_KBPS, settings.manualBitrateKbps)
            putExtra(EXTRA_AUDIO_MIC, settings.audioMic)
            putExtra(EXTRA_AUDIO_INTERNAL, settings.audioInternal)
            putExtra(EXTRA_REPLAY_ENABLED, settings.replayEnabled)
            putExtra(EXTRA_REPLAY_SECONDS, settings.replaySeconds)
            putExtra(EXTRA_THERMAL_PROTECTION, settings.thermalProtection)
        }

        fun stopIntent(context: Context): Intent =
            Intent(context, RecordingService::class.java).setAction(ACTION_STOP)

        fun saveReplayIntent(context: Context): Intent =
            Intent(context, RecordingService::class.java).setAction(ACTION_SAVE_REPLAY)

        private fun settingsFrom(intent: Intent): RecordingSettings = RecordingSettings(
            resolution = ResolutionOption.fromKey(intent.getStringExtra(EXTRA_RESOLUTION)),
            orientation = OrientationOption.fromKey(intent.getStringExtra(EXTRA_ORIENTATION)),
            fps = FpsOption.fromKey(intent.getStringExtra(EXTRA_FPS)),
            codec = CodecOption.fromKey(intent.getStringExtra(EXTRA_CODEC)),
            bitrateMode = BitrateModeOption.fromKey(intent.getStringExtra(EXTRA_BITRATE_MODE)),
            bitrateAuto = intent.getBooleanExtra(EXTRA_BITRATE_AUTO, true),
            manualBitrateKbps = intent.getIntExtra(
                EXTRA_MANUAL_BITRATE_KBPS,
                ResolutionOption.P1080.defaultBitrateKbps,
            ),
            audioMic = intent.getBooleanExtra(EXTRA_AUDIO_MIC, true),
            audioInternal = intent.getBooleanExtra(EXTRA_AUDIO_INTERNAL, true),
            replayEnabled = intent.getBooleanExtra(EXTRA_REPLAY_ENABLED, false),
            replaySeconds = intent.getIntExtra(EXTRA_REPLAY_SECONDS, 30),
            thermalProtection = intent.getBooleanExtra(EXTRA_THERMAL_PROTECTION, false),
        ).sanitized()
    }
}
