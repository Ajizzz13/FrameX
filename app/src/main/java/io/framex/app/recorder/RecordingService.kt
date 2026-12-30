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
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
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
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Foreground service that owns the capture pipeline:
 * MediaProjection + VirtualDisplay feed the hardware encoder surface, the Rust
 * engine muxes and buffers, and audio flows from Oboe and internal playback
 * capture into the Rust mixer before AAC encoding.
 */
class RecordingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val mainHandler = Handler(android.os.Looper.getMainLooper())
    private val stopStarted = AtomicBoolean(false)
    private val cleanupDone = AtomicBoolean(false)
    private val startRequested = AtomicBoolean(false)
    private val replaySaving = AtomicBoolean(false)
    private val audioLock = Any()
    private val eosLatch = CountDownLatch(1)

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

    private var pollJob: Job? = null
    private var outputFileName: String = ""
    private var codecMime: String = ""
    private var captureWidth: Int = 0
    private var captureHeight: Int = 0
    private var appliedBitrateKbps: Int = 0
    private var appliedBitrateMode: Int = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
    private var lastFramesDropped: Long = 0L
    private var lastThermalWarning: Boolean = false
    private var lastThermalPollMs: Long = 0L

    private data class CaptureSize(val width: Int, val height: Int, val densityDpi: Int)

    private data class CreatedEncoder(
        val codec: MediaCodec,
        val surface: Surface,
        val mime: String,
        val label: String,
        val bitrateMode: Int,
    )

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

            val directory = recordingsDir()
            if (!directory.exists() && !directory.mkdirs()) {
                throw RecordingFailure("Cannot create the recordings folder")
            }
            val stamp = System.currentTimeMillis()
            outputFileName = recordingFileName(stamp)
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

            val size = computeCaptureSize()
            captureWidth = size.width
            captureHeight = size.height
            val created = createVideoEncoder(size)
            encoder = created.codec
            inputSurface = created.surface
            if (stopStarted.get()) return
            if (!FrameXNative.nativeStart(newHandle, resultCode, created.surface)) {
                val message = FrameXNative.nativeLastError(newHandle)
                    .ifBlank { getString(R.string.error_unknown) }
                throw RecordingFailure(message)
            }
            if (stopStarted.get()) return
            appliedBitrateKbps = settings.bitrateKbps
            appliedBitrateMode = created.bitrateMode
            val display = createVirtualDisplay(projection, size, created.surface)
            virtualDisplay = display
            acceptVideoSamples = true
            recordingStarted = true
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

    private fun createVirtualDisplay(
        projection: MediaProjection,
        size: CaptureSize,
        surface: Surface,
    ): VirtualDisplay {
        if (settings.refreshRate.isAuto) {
            val display = createLegacyVirtualDisplay(projection, size, surface)
            RecorderRepository.addEvent(
                EventKind.DISPLAY_REFRESH,
                getString(R.string.event_detail_refresh_default),
            )
            return display
        }
        val desiredHz = resolveVirtualDisplayRefreshRate(
            settings.refreshRate,
            displayPeakRefreshRateHz(),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val builder = VirtualDisplayConfig.Builder(
                    VIRTUAL_DISPLAY_NAME,
                    size.width,
                    size.height,
                    size.densityDpi,
                )
                    .setFlags(DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
                    .setSurface(surface)
                    .setRequestedRefreshRate(desiredHz)
                val configured = HiddenApiBypass.invoke(
                    MediaProjection::class.java,
                    projection,
                    "createVirtualDisplay",
                    builder,
                    null,
                    null,
                ) as? VirtualDisplay
                if (configured != null) {
                    RecorderRepository.addEvent(
                        EventKind.DISPLAY_REFRESH,
                        getString(
                            R.string.event_detail_refresh_applied,
                            appliedRefreshRateHz(configured, desiredHz),
                        ),
                    )
                    return configured
                }
                Log.w(TAG, "Configured VirtualDisplay returned null")
            } catch (t: Throwable) {
                Log.w(TAG, "Configured VirtualDisplay failed", t)
            }
            val fallback = createLegacyVirtualDisplay(projection, size, surface)
            RecorderRepository.addEvent(
                EventKind.DISPLAY_REFRESH,
                getString(R.string.event_detail_refresh_fallback),
            )
            return fallback
        }
        val display = createLegacyVirtualDisplay(projection, size, surface)
        RecorderRepository.addEvent(
            EventKind.DISPLAY_REFRESH,
            getString(R.string.event_detail_refresh_legacy),
        )
        return display
    }

    @Suppress("DEPRECATION")
    private fun createLegacyVirtualDisplay(
        projection: MediaProjection,
        size: CaptureSize,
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

    private fun appliedRefreshRateHz(display: VirtualDisplay, fallbackHz: Float): Int {
        val actual = try {
            display.display.refreshRate
        } catch (_: Throwable) {
            0f
        }
        val hz = if (actual > 0f) actual else fallbackHz
        return hz.roundToInt().coerceAtLeast(1)
    }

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

    private fun computeCaptureSize(): CaptureSize {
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
        val safeWidth = realWidth.coerceAtLeast(2)
        val safeHeight = realHeight.coerceAtLeast(2)
        val longSide = max(safeWidth, safeHeight)
        val targetLong = settings.resolution.targetLongSide
        val scale = if (targetLong == null) {
            1.0
        } else {
            min(1.0, targetLong.toDouble() / longSide.toDouble())
        }
        val width = makeEven((safeWidth * scale).roundToInt())
        val height = makeEven((safeHeight * scale).roundToInt())
        val density = (resources.displayMetrics.densityDpi * scale).roundToInt().coerceAtLeast(120)
        return CaptureSize(width, height, density)
    }

    private fun makeEven(value: Int): Int = max(2, if (value % 2 == 0) value else value + 1)

    private fun findEncoderInfo(mime: String): MediaCodecInfo? {
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (_: Throwable) {
            return null
        }
        val encoders = infos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
        return encoders.firstOrNull { it.isHardwareAccelerated } ?: encoders.firstOrNull()
    }

    private fun createVideoEncoder(size: CaptureSize): CreatedEncoder {
        val candidates: List<Pair<String, String>> = when (settings.codec) {
            CodecOption.AUTO -> listOf(
                MediaFormat.MIMETYPE_VIDEO_HEVC to "HEVC",
                MediaFormat.MIMETYPE_VIDEO_AVC to "H.264",
            )
            CodecOption.HEVC -> listOf(MediaFormat.MIMETYPE_VIDEO_HEVC to "HEVC")
            CodecOption.H264 -> listOf(MediaFormat.MIMETYPE_VIDEO_AVC to "H.264")
        }
        var lastError: String? = null
        for ((mime, label) in candidates) {
            val info = findEncoderInfo(mime)
            if (info == null) {
                lastError = "$label encoder not found"
                continue
            }
            var createdCodec: MediaCodec? = null
            var createdSurface: Surface? = null
            var thread: HandlerThread? = null
            try {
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
                val frameRate = resolvedEncoderFrameRate()
                val peakHz = displayPeakRefreshRateHz()
                val activeDisplayHz = if (settings.refreshRate.isAuto) {
                    peakHz
                } else {
                    resolveVirtualDisplayRefreshRate(settings.refreshRate, peakHz)
                }
                val format = MediaFormat.createVideoFormat(mime, size.width, size.height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, settings.bitrateKbps * 1000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    // Only cap raw input frames pre-encode when the VirtualDisplay runs faster than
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
                codecMime = mime
                codec.setCallback(VideoCallback(codecThread.looper), Handler(codecThread.looper))
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = codec.createInputSurface()
                createdSurface = surface
                codec.start()
                encoderThread = codecThread
                return CreatedEncoder(codec, surface, mime, label, resolvedMode)
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                runCatching { createdSurface?.release() }
                runCatching { createdCodec?.release() }
                runCatching { thread?.quitSafely() }
            }
        }
        val detail = lastError ?: getString(R.string.error_no_encoder)
        throw RecordingFailure(
            if (settings.codec == CodecOption.AUTO) getString(R.string.error_no_encoder) else detail,
        )
    }

    private fun resolvedEncoderFrameRate(): Int {
        if (!settings.fps.isAuto) return settings.fps.hintFps
        val peak = displayPeakRefreshRateHz()
        if (peak <= 0f) return 60
        return peak.roundToInt().coerceIn(30, 120)
    }

    private inner class VideoCallback(looper: android.os.Looper) : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            // Surface input; the encoder pulls frames from its input surface.
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            var bytes: ByteArray? = null
            var samplePtsUs = info.presentationTimeUs
            var sampleFlags = info.flags
            var submitHandle = 0L
            val isEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            try {
                val size = info.size
                val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                val sessionHandle = handle
                if (size > 0 && !isConfig && acceptVideoSamples && sessionHandle != 0L) {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + size)
                        val copy = ByteArray(size)
                        buffer.get(copy)
                        bytes = copy
                        samplePtsUs = info.presentationTimeUs
                        sampleFlags = info.flags
                        submitHandle = sessionHandle
                    }
                }
            } catch (t: Throwable) {
                failAsync(t.message ?: getString(R.string.error_unknown))
            } finally {
                // Return the encoder buffer before touching JNI or the muxer.
                runCatching { codec.releaseOutputBuffer(index, false) }
            }
            val pending = bytes
            if (pending != null && submitHandle != 0L) {
                try {
                    FrameXNative.nativeSubmitVideoSample(
                        submitHandle,
                        pending,
                        samplePtsUs,
                        sampleFlags,
                    )
                    reportLatency(submitHandle, samplePtsUs)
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

    private fun reportLatency(sessionHandle: Long, presentationTimeUs: Long) {
        val nowUs = System.nanoTime() / 1_000L
        val latencyUs = (nowUs - presentationTimeUs).coerceIn(0L, 200_000L)
        val frameIntervalUs = 1_000_000L / settings.fps.hintFps.coerceAtLeast(1)
        // Encoder latency expressed in frame intervals is the queue-depth
        // estimate handed to the adaptive bitrate controller.
        val depth = ((latencyUs + frameIntervalUs - 1L) / frameIntervalUs).coerceIn(0L, 30L).toInt()
        runCatching { FrameXNative.nativeReportQueueDepth(sessionHandle, depth) }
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
            onFrame = { data, ptsUs, sampleCount ->
                if (audioEngineActive) {
                    FrameXNative.nativeSubmitAudioSample(sessionHandle, data, ptsUs, sampleCount)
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
                override fun onMicPcm(data: ByteArray, length: Int, ptsUs: Long) {
                    if (!audioEngineActive) return
                    val limit = length.coerceIn(0, data.size)
                    if (limit == 0) return
                    val slice = if (limit == data.size) data else data.copyOf(limit)
                    FrameXNative.nativeOnAudioData(sessionHandle, slice, limit, ptsUs, true)
                }
            }
            micRunning = try {
                OboeMicCapture.start(sink, AacEncoder.SAMPLE_RATE, AacEncoder.CHANNELS)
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
            val source = PlaybackCaptureSource(projection) { data, length, ptsUs ->
                if (audioEngineActive) {
                    val limit = length.coerceIn(0, data.size)
                    if (limit > 0) {
                        val slice = if (limit == data.size) data else data.copyOf(limit)
                        FrameXNative.nativeOnAudioData(sessionHandle, slice, limit, ptsUs, false)
                    }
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
        val tick = object : Runnable {
            override fun run() {
                if (!audioEngineActive || !recordingStarted || stopStarted.get()) return
                val encoder = aacEncoder ?: return
                val drained = try {
                    FrameXNative.nativeDrainMixedAudio(sessionHandle, DRAIN_MAX_SAMPLES)
                } catch (_: Throwable) {
                    ByteArray(0)
                }
                if (drained.isNotEmpty()) {
                    val ok = encoder.queuePcm(drained)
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
                delay(1_000L)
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

        updateOngoingNotification(stats)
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
        val temperature = readBatteryTemperatureC()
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
        return status to (temperature ?: -1f)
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
            lastFramesDropped = 0L
            lastThermalWarning = false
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

    private fun buildOngoingNotification(text: String): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setContentIntent(openAppPendingIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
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

    private fun updateOngoingNotification(stats: RecorderStats) {
        val bitrate = if (stats.bitrateCurrentKbps > 0) stats.bitrateCurrentKbps else stats.bitrateTargetKbps
        val text = getString(
            R.string.notif_text,
            formatDuration(stats.uptimeMs),
            formatBitrate(bitrate),
        )
        postNotification(NOTIFICATION_ID, buildOngoingNotification(text))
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
        private const val EXTRA_FPS = "extra_fps"
        private const val EXTRA_REFRESH_RATE = "extra_refresh_rate"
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
        private const val THERMAL_POLL_INTERVAL_MS = 2_000L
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
            putExtra(EXTRA_FPS, settings.fps.key)
            putExtra(EXTRA_REFRESH_RATE, settings.refreshRate.key)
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
            fps = FpsOption.fromKey(intent.getStringExtra(EXTRA_FPS)),
            refreshRate = RefreshRateOption.fromKey(intent.getStringExtra(EXTRA_REFRESH_RATE)),
            codec = CodecOption.fromKey(intent.getStringExtra(EXTRA_CODEC)),
            bitrateMode = BitrateModeOption.fromKey(intent.getStringExtra(EXTRA_BITRATE_MODE)),
            bitrateAuto = intent.getBooleanExtra(EXTRA_BITRATE_AUTO, true),
            manualBitrateKbps = intent.getIntExtra(
                EXTRA_MANUAL_BITRATE_KBPS,
                ResolutionOption.P1080.defaultBitrateKbps,
            ),
            audioMic = intent.getBooleanExtra(EXTRA_AUDIO_MIC, true),
            audioInternal = intent.getBooleanExtra(EXTRA_AUDIO_INTERNAL, true),
            replayEnabled = intent.getBooleanExtra(EXTRA_REPLAY_ENABLED, true),
            replaySeconds = intent.getIntExtra(EXTRA_REPLAY_SECONDS, 30),
            thermalProtection = intent.getBooleanExtra(EXTRA_THERMAL_PROTECTION, true),
        ).sanitized()
    }
}
