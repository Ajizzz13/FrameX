package io.framex.app.audio

import java.nio.ByteBuffer

/** Receives interleaved 16-bit stereo PCM from the Oboe capture thread. */
interface MicSink {
    fun onMicPcm(data: ByteArray, length: Int, ptsUs: Long)

    fun onMicPcmDirect(buffer: ByteBuffer, length: Int, ptsUs: Long)
}

/**
 * Thin JNI wrapper around the C++ Oboe microphone stream. Internal playback
 * capture uses the platform AudioRecord API and is handled separately.
 */
object OboeMicCapture {
    init {
        System.loadLibrary("framex_audio")
    }

    private external fun nativeStart(
        sampleRate: Int,
        channels: Int,
        sink: MicSink,
        sessionHandle: Long,
    ): Boolean

    private external fun nativeStop()

    private external fun nativeIsRunning(): Boolean

    fun start(
        sink: MicSink,
        sampleRate: Int = 48_000,
        channels: Int = 2,
        sessionHandle: Long = 0L,
    ): Boolean = nativeStart(sampleRate, channels, sink, sessionHandle)

    fun stop() {
        try {
            nativeStop()
        } catch (_: Throwable) {
            // The library can be unloaded after a fatal teardown; stopping is best effort.
        }
    }

    fun isRunning(): Boolean = try {
        nativeIsRunning()
    } catch (_: Throwable) {
        false
    }
}
