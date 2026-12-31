package io.framex.app.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.nio.ByteBuffer

/**
 * Feeds interleaved 16-bit stereo PCM at 48 kHz into a platform AAC-LC
 * encoder using reusable direct buffers to minimize GC churn.
 * Call [queuePcmDirect] and [stop] from a single pump thread; the encoder
 * buffers partial frames between calls. [onConfig] receives the
 * AudioSpecificConfig once, [onFrame] receives each raw AAC access unit.
 */
class AacEncoder(
    private val onConfig: (ByteArray) -> Unit,
    private val onFrame: (buffer: ByteBuffer, offset: Int, length: Int, ptsUs: Long, sampleCount: Int) -> Unit,
) {
    private val lock = Any()
    private var codec: MediaCodec? = null
    private var pending = ByteArray(FRAME_BYTES * 4)
    private var pendingHead = 0
    private var pendingTail = 0
    private var outputDirect = ByteBuffer.allocateDirect(MAX_OUTPUT_BUFFER_BYTES)
    private val outputInfo = MediaCodec.BufferInfo()
    private var framesFed = 0L
    private var configEmitted = false
    private var started = false

    fun start(): Boolean = synchronized(lock) {
        if (started) return true
        try {
            val created = MediaCodec.createEncoderByType(MIME)
            codec = created
            val format = MediaFormat.createAudioFormat(MIME, SAMPLE_RATE, CHANNELS)
            format.setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC,
            )
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
            created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            created.start()
            pendingHead = 0
            pendingTail = 0
            framesFed = 0L
            configEmitted = false
            started = true
            true
        } catch (_: Throwable) {
            releaseLocked()
            false
        }
    }

    /**
     * Buffers PCM bytes from a direct [ByteBuffer] and passes complete
     * 1024-sample frames to the encoder.
     */
    fun queuePcmDirect(buffer: ByteBuffer, length: Int): Boolean = synchronized(lock) {
        if (!started) return false
        if (length <= 0) return true
        try {
            appendDirectLocked(buffer, length)
            feedInputLocked()
            drainOutputLocked()
            true
        } catch (_: Throwable) {
            releaseLocked()
            false
        }
    }

    /**
     * Buffers PCM bytes and passes complete 1024-sample frames to the encoder.
     */
    fun queuePcm(data: ByteArray): Boolean = synchronized(lock) {
        if (!started) return false
        if (data.isEmpty()) return true
        try {
            appendLocked(data)
            feedInputLocked()
            drainOutputLocked()
            true
        } catch (_: Throwable) {
            releaseLocked()
            false
        }
    }

    fun stop() = synchronized(lock) {
        releaseLocked()
    }

    private fun ensurePendingCapacity(extraBytes: Int) {
        if (pendingHead == pendingTail) {
            pendingHead = 0
            pendingTail = 0
        }
        val freeTail = pending.size - pendingTail
        if (extraBytes <= freeTail) return
        val live = pendingTail - pendingHead
        val needed = live + extraBytes
        if (needed <= pending.size) {
            if (live > 0) {
                System.arraycopy(pending, pendingHead, pending, 0, live)
            }
            pendingHead = 0
            pendingTail = live
            return
        }
        var newSize = pending.size
        while (newSize < needed) newSize *= 2
        val grown = ByteArray(newSize)
        if (live > 0) {
            System.arraycopy(pending, pendingHead, grown, 0, live)
        }
        pending = grown
        pendingHead = 0
        pendingTail = live
    }

    private fun appendDirectLocked(buffer: ByteBuffer, length: Int) {
        ensurePendingCapacity(length)
        val duplicate = buffer.duplicate()
        duplicate.position(0)
        duplicate.limit(length)
        duplicate.get(pending, pendingTail, length)
        pendingTail += length
    }

    private fun appendLocked(data: ByteArray) {
        ensurePendingCapacity(data.size)
        System.arraycopy(data, 0, pending, pendingTail, data.size)
        pendingTail += data.size
    }

    private fun feedInputLocked() {
        val encoder = codec ?: return
        while (pendingTail - pendingHead >= FRAME_BYTES) {
            val inputIndex = encoder.dequeueInputBuffer(0L)
            if (inputIndex < 0) return
            val input = encoder.getInputBuffer(inputIndex) ?: return
            if (input.capacity() < FRAME_BYTES) {
                encoder.queueInputBuffer(inputIndex, 0, 0, 0L, 0)
                return
            }
            input.clear()
            input.put(pending, pendingHead, FRAME_BYTES)
            val ptsUs = framesFed * FRAME_SAMPLES * 1_000_000L / SAMPLE_RATE
            encoder.queueInputBuffer(inputIndex, 0, FRAME_BYTES, ptsUs, 0)
            framesFed += 1L
            pendingHead += FRAME_BYTES
            if (pendingHead == pendingTail) {
                pendingHead = 0
                pendingTail = 0
            }
        }
    }

    private fun drainOutputLocked() {
        val encoder = codec ?: return
        val info = outputInfo
        while (true) {
            val outputIndex = encoder.dequeueOutputBuffer(info, 0L)
            if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                emitFormatConfigLocked(encoder)
                continue
            }
            if (outputIndex < 0) break
            try {
                val buffer = encoder.getOutputBuffer(outputIndex)
                val size = info.size
                if (buffer != null && size > 0) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + size)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        if (!configEmitted) {
                            val configBytes = ByteArray(size)
                            buffer.get(configBytes)
                            configEmitted = true
                            onConfig(configBytes)
                        }
                    } else if (buffer.isDirect) {
                        onFrame(buffer, info.offset, size, info.presentationTimeUs, FRAME_SAMPLES)
                    } else {
                        if (size > outputDirect.capacity()) {
                            outputDirect = ByteBuffer.allocateDirect(size)
                        }
                        outputDirect.clear()
                        outputDirect.put(buffer)
                        outputDirect.flip()
                        onFrame(outputDirect, 0, size, info.presentationTimeUs, FRAME_SAMPLES)
                    }
                }
            } finally {
                encoder.releaseOutputBuffer(outputIndex, false)
            }
        }
    }

    private fun emitFormatConfigLocked(encoder: MediaCodec) {
        if (configEmitted) return
        val format = encoder.outputFormat
        val buffer = format.getByteBuffer(CSD_KEY) ?: return
        val duplicate = buffer.duplicate()
        val bytes = ByteArray(duplicate.remaining())
        if (bytes.isEmpty()) return
        duplicate.get(bytes)
        configEmitted = true
        onConfig(bytes)
    }

    private fun releaseLocked() {
        val encoder = codec
        codec = null
        started = false
        pendingHead = 0
        pendingTail = 0
        if (encoder != null) {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
        }
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2
        const val BIT_RATE = 128_000
        const val FRAME_SAMPLES = 1024
        const val MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val CSD_KEY = "csd-0"
        private const val MAX_INPUT_SIZE = 16_384
        private const val MAX_OUTPUT_BUFFER_BYTES = 16_384
        private const val FRAME_BYTES = FRAME_SAMPLES * CHANNELS * 2
    }
}
