package com.sifirepeater

import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Encodes the MediaProjection surface to H.264 and emits codec config plus
 * access units. The receiver is responsible for decoding into a Surface.
 */
class ScreenVideoEncoder(
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val densityDpi: Int,
    private val onConfig: (CastVideoConfig) -> Unit,
    private val onFrame: (ByteArray, Long, Boolean) -> Unit,
    private val onError: (Exception) -> Unit,
) : Closeable {
    private val codec = MediaCodec.createEncoderByType(VIDEO_MIME_TYPE)
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null
    private var inputSurface: Surface? = null
    private var worker: Thread? = null
    @Volatile
    private var running = false

    fun start() {
        check(!running) { "Screen encoder has already been started" }
        val format = MediaFormat.createVideoFormat(VIDEO_MIME_TYPE, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateFor(width, height))
            setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SECONDS)
            // Keep a frame moving even when the screen is mostly static. This
            // avoids long receiver read timeouts and stale surfaces.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, FRAME_REPEAT_US)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        inputSurface = surface
        codec.start()
        running = true
        virtualDisplay = projection.createVirtualDisplay(
            "Sifi screen capture",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null,
        )
        worker = Thread(::drainEncoder, "sifi-video-encoder").apply {
            isDaemon = true
            start()
        }
    }

    private fun drainEncoder() {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                when (val index = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> publishCodecConfig()
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    else -> {
                        if (index < 0) continue
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val data = ByteArray(info.size)
                            buffer.get(data)
                            onFrame(
                                data,
                                info.presentationTimeUs,
                                info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0,
                            )
                        }
                        val endOfStream =
                            info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(index, false)
                        if (endOfStream) break
                    }
                }
            }
        } catch (error: Exception) {
            if (running) onError(error)
        }
    }

    private fun publishCodecConfig() {
        val outputFormat = codec.outputFormat
        val actualWidth = runCatching { outputFormat.getInteger(MediaFormat.KEY_WIDTH) }
            .getOrDefault(width)
        val actualHeight = runCatching { outputFormat.getInteger(MediaFormat.KEY_HEIGHT) }
            .getOrDefault(height)
        val csd0 = outputFormat.getByteBuffer("csd-0")?.copyBytes() ?: ByteArray(0)
        val csd1 = outputFormat.getByteBuffer("csd-1")?.copyBytes()
        onConfig(
            CastVideoConfig(
                mimeType = VIDEO_MIME_TYPE,
                width = actualWidth,
                height = actualHeight,
                csd0 = csd0,
                csd1 = csd1,
            ),
        )
    }

    override fun close() {
        running = false
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        worker?.let { runCatching { it.join(CLOSE_JOIN_MS) } }
        worker = null
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { inputSurface?.release() }
        inputSurface = null
    }

    private fun ByteBuffer.copyBytes(): ByteArray {
        val copy = duplicate()
        val bytes = ByteArray(copy.remaining())
        copy.get(bytes)
        return bytes
    }

    private fun bitrateFor(width: Int, height: Int): Int {
        val bitsPerSecond = width.toLong() * height * FRAME_RATE * BITS_PER_PIXEL
        return bitsPerSecond.toInt().coerceIn(MIN_BITRATE, MAX_BITRATE)
    }

    companion object {
        private const val VIDEO_MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val FRAME_RATE = 30
        private const val I_FRAME_INTERVAL_SECONDS = 1
        private const val FRAME_REPEAT_US = 1_000_000L
        private const val BITS_PER_PIXEL = 0.12
        private const val MIN_BITRATE = 2_000_000
        private const val MAX_BITRATE = 12_000_000
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val CLOSE_JOIN_MS = 1_000L
    }
}
