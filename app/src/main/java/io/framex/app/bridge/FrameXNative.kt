package io.framex.app.bridge

import android.view.Surface
import java.nio.ByteBuffer

/**
 * JNI surface of the native FrameX engine (`libframex_core.so`).
 *
 * The first seven methods follow the public contract; the rest are the
 * extensions Kotlin needs to feed configured encoders and collect stats.
 */
object FrameXNative {
    init {
        System.loadLibrary("framex_core")
    }

    external fun nativeInit(configJson: String): Long

    external fun nativeStart(handle: Long, projectionToken: Int, surface: Surface?): Boolean

    external fun nativeStop(handle: Long)

    external fun nativeRelease(handle: Long)

    external fun nativeSaveInstantReplay(handle: Long, outputPath: String): Boolean

    external fun nativeGetStats(handle: Long): String

    external fun nativeOnAudioData(
        handle: Long,
        data: ByteArray,
        length: Int,
        ptsUs: Long,
        isMic: Boolean,
    )

    external fun nativeOnAudioDirect(
        handle: Long,
        buffer: ByteBuffer,
        length: Int,
        ptsUs: Long,
        isMic: Boolean,
    )

    external fun nativeConfigureVideo(
        handle: Long,
        mime: String,
        width: Int,
        height: Int,
        csd0: ByteArray,
        csd1: ByteArray,
    ): Boolean

    external fun nativeConfigureAudio(
        handle: Long,
        mime: String,
        sampleRate: Int,
        channels: Int,
        csd: ByteArray,
    ): Boolean

    external fun nativeSubmitVideoSample(
        handle: Long,
        data: ByteArray,
        ptsUs: Long,
        flags: Int,
    ): Boolean

    external fun nativeSubmitVideoDirect(
        handle: Long,
        buffer: ByteBuffer,
        length: Int,
        ptsUs: Long,
        flags: Int,
    ): Boolean

    external fun nativeSubmitVideoDirectAt(
        handle: Long,
        buffer: ByteBuffer,
        offset: Int,
        length: Int,
        ptsUs: Long,
        flags: Int,
    ): Boolean

    external fun nativeSubmitAudioSample(
        handle: Long,
        data: ByteArray,
        ptsUs: Long,
        sampleCount: Int,
    ): Boolean

    external fun nativeSubmitAudioDirect(
        handle: Long,
        buffer: ByteBuffer,
        length: Int,
        ptsUs: Long,
        sampleCount: Int,
    ): Boolean

    external fun nativeSubmitAudioDirectAt(
        handle: Long,
        buffer: ByteBuffer,
        offset: Int,
        length: Int,
        ptsUs: Long,
        sampleCount: Int,
    ): Boolean

    external fun nativeDrainMixedAudio(handle: Long, maxSamples: Int): ByteArray

    external fun nativeDrainMixedAudioDirect(handle: Long, buffer: ByteBuffer, maxSamples: Int): Int

    external fun nativeReportQueueDepth(handle: Long, depth: Int)

    external fun nativeReportThermal(handle: Long, status: String, tempC: Float)

    external fun nativeSetCallback(handle: Long, callback: RecorderCallback?)

    external fun nativeDisableAudio(handle: Long)

    external fun nativeLastError(handle: Long): String
}
