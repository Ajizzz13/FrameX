package io.framex.app.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Captures internal app and game playback through the platform playback
 * capture API. Always delivers 48 kHz, 16-bit interleaved stereo PCM: devices
 * that only allow a mono capture stream are duplicated to both channels.
 */
class PlaybackCaptureSource(
    private val projection: MediaProjection,
    private val onPcm: (data: ByteArray, length: Int, ptsUs: Long) -> Unit,
) {
    private val running = AtomicBoolean(false)

    @Volatile
    private var recorder: AudioRecord? = null

    @Volatile
    private var worker: Thread? = null

    private data class Capture(val record: AudioRecord, val stereo: Boolean)

    @SuppressLint("MissingPermission") // Caller verifies RECORD_AUDIO before starting capture.
    fun start(): Boolean {
        if (running.get()) return true
        val capture = buildCapture() ?: return false
        val record = capture.record
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        val started = try {
            record.startRecording()
            record.recordingState == AudioRecord.RECORDSTATE_RECORDING
        } catch (_: Throwable) {
            false
        }
        if (!started) {
            runCatching { record.release() }
            return false
        }
        recorder = record
        running.set(true)
        val thread = Thread({ readLoop(record, capture.stereo) }, "framex-internal-audio")
        worker = thread
        thread.start()
        return true
    }

    fun stop() {
        if (!running.getAndSet(false)) {
            releaseQuietly()
            return
        }
        val record = recorder
        if (record != null) {
            runCatching { record.stop() }
        }
        val thread = worker
        worker = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(500L) }
        }
        releaseQuietly()
    }

    private fun releaseQuietly() {
        val record = recorder
        recorder = null
        if (record != null) {
            runCatching { record.release() }
        }
    }

    private fun buildCapture(): Capture? {
        val stereo = buildRecord(AudioFormat.CHANNEL_IN_STEREO)
        if (stereo != null) return Capture(stereo, true)
        val mono = buildRecord(AudioFormat.CHANNEL_IN_MONO)
        return mono?.let { Capture(it, false) }
    }

    @SuppressLint("MissingPermission")
    private fun buildRecord(channelMask: Int): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return null
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(channelMask)
            .build()
        val config = try {
            AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
        } catch (_: Throwable) {
            return null
        }
        return try {
            AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(max(minBuffer * 2, MIN_BUFFER_BYTES))
                .build()
        } catch (_: Throwable) {
            null
        }
    }

    private fun readLoop(record: AudioRecord, stereo: Boolean) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val source = ByteArray(if (stereo) STEREO_CHUNK_BYTES else MONO_CHUNK_BYTES)
        try {
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val read = record.read(source, 0, source.size, AudioRecord.READ_BLOCKING)
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE ||
                        read == AudioRecord.ERROR_DEAD_OBJECT
                    ) {
                        break
                    }
                    continue
                }
                val ptsUs = System.nanoTime() / 1_000L
                if (stereo) {
                    onPcm(if (read == source.size) source.copyOf() else source.copyOf(read), read, ptsUs)
                } else {
                    val frames = read / 2
                    if (frames <= 0) continue
                    val doubled = ByteArray(frames * 4)
                    var src = 0
                    var dst = 0
                    while (src + 1 < read) {
                        val low = source[src]
                        val high = source[src + 1]
                        doubled[dst] = low
                        doubled[dst + 1] = high
                        doubled[dst + 2] = low
                        doubled[dst + 3] = high
                        src += 2
                        dst += 4
                    }
                    onPcm(doubled, doubled.size, ptsUs)
                }
            }
        } catch (_: Throwable) {
            // The capture stream ended. The service still stops explicitly.
        }
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        private const val MIN_BUFFER_BYTES = 48_000
        private const val STEREO_CHUNK_BYTES = 4 * 1024
        private const val MONO_CHUNK_BYTES = 2 * 1024
    }
}
