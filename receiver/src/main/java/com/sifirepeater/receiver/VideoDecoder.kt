package com.sifirepeater.receiver

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.LinkedList

/**
 * Decodes H.264 access units directly into the TV's Surface. Input is kept in a
 * tiny queue and non-key frames are dropped first when decoding falls behind.
 */
class VideoDecoder(
    private val surface: Surface,
    private val config: CastVideoConfig,
    private val onError: (Exception) -> Unit,
) : Closeable {
    private val codec = MediaCodec.createDecoderByType(config.mimeType)
    private val queue = LinkedList<AccessUnit>()
    private val queueLock = Object()
    private val worker = Thread(::decodeLoop, "sifi-video-decoder").apply { isDaemon = true }
    @Volatile
    private var closed = false

    fun start() {
        val format = MediaFormat.createVideoFormat(config.mimeType, config.width, config.height)
        if (config.csd0.isNotEmpty()) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(config.csd0))
        }
        if (config.csd1?.isNotEmpty() == true) {
            format.setByteBuffer("csd-1", ByteBuffer.wrap(config.csd1))
        }
        codec.configure(format, surface, null, 0)
        codec.start()
        worker.start()
    }

    fun queueFrame(data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        synchronized(queueLock) {
            if (closed) return
            while (queue.size >= MAX_QUEUED_FRAMES) {
                val dropIndex = queue.indexOfFirst { !it.keyFrame }
                if (dropIndex < 0) break
                queue.removeAt(dropIndex)
            }
            queue.addLast(AccessUnit(data, ptsUs, keyFrame))
            queueLock.notifyAll()
        }
    }

    private fun decodeLoop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (!closed) {
                val accessUnit = synchronized(queueLock) {
                    while (!closed && queue.isEmpty()) {
                        queueLock.wait(200)
                    }
                    if (closed) null else queue.removeFirst()
                }
                if (accessUnit == null) {
                    if (closed) break else continue
                }
                val inputIndex = awaitInputBuffer()
                if (inputIndex < 0) break
                val buffer = codec.getInputBuffer(inputIndex)
                if (buffer == null) {
                    codec.queueInputBuffer(inputIndex, 0, 0, accessUnit.ptsUs, 0)
                } else {
                    buffer.clear()
                    buffer.put(accessUnit.data)
                    val flags = if (accessUnit.keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    codec.queueInputBuffer(
                        inputIndex,
                        0,
                        accessUnit.data.size,
                        accessUnit.ptsUs,
                        flags,
                    )
                }
                drainOutput(info)
            }
        } catch (error: Exception) {
            if (!closed) onError(error)
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private fun awaitInputBuffer(): Int {
        while (!closed) {
            val index = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
            if (index >= 0) return index
        }
        return -1
    }

    private fun drainOutput(info: MediaCodec.BufferInfo) {
        while (!closed) {
            when (val index = codec.dequeueOutputBuffer(info, 0L)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                else -> {
                    if (index < 0) return
                    codec.releaseOutputBuffer(index, true)
                }
            }
        }
    }

    override fun close() {
        synchronized(queueLock) {
            closed = true
            queue.clear()
            queueLock.notifyAll()
        }
        if (Thread.currentThread() !== worker) {
            runCatching { worker.join(CLOSE_JOIN_MS) }
        }
    }

    private data class AccessUnit(
        val data: ByteArray,
        val ptsUs: Long,
        val keyFrame: Boolean,
    )

    companion object {
        private const val MAX_QUEUED_FRAMES = 2
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val CLOSE_JOIN_MS = 1_000L
    }
}
