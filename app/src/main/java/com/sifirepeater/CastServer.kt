package com.sifirepeater

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.LinkedList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Accepts one receiver connection at a time on the cast port.
 *
 * The listener binds the wildcard address rather than one guessed interface:
 * the TV may reach the phone over the Wi-Fi Direct group interface or over
 * the local-hotspot fallback, and which interface address exists (and is
 * up) at cast-start time is racy. Binding all interfaces makes the cast
 * reachable on every network the phone is serving. Only one receiver is
 * streamed to at a time; a new connection replaces the previous one.
 *
 * Frames are queued per connection and old droppable frames are discarded when
 * the queue fills, so a slow or stalled receiver cannot grow an unbounded
 * latency backlog. The latest key frame is retained for receivers that connect
 * after the encoder has already started.
 */
class CastServer(
    private val onStatus: (String) -> Unit,
    private val onReceiverCount: (Int) -> Unit,
    private val onError: (Exception) -> Unit,
) : Closeable {
    private val workers = Executors.newCachedThreadPool()
    private val lock = Any()
    @Volatile
    private var closed = false
    private var listener: ServerSocket? = null
    private var connection: ReceiverConnection? = null
    private var videoConfig: CastVideoConfig? = null
    private var audioConfig: CastAudioConfig? = null
    private var lastKeyFrame: VideoFrame? = null

    @Synchronized
    fun start() {
        check(listener == null) { "Cast server has already been started" }
        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(SIFI_CAST_PORT), 8)
        }
        listener = server
        workers.execute { acceptLoop(server) }
    }

    fun publishVideoConfig(config: CastVideoConfig) {
        synchronized(lock) {
            videoConfig = config
            lastKeyFrame = null
            connection?.writeVideoConfig(config)
        }
    }

    fun publishVideoFrame(data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        val frame = VideoFrame(data, ptsUs, keyFrame)
        synchronized(lock) {
            if (keyFrame) lastKeyFrame = frame
            connection?.writeVideoFrame(frame)
        }
    }

    fun publishAudioConfig(config: CastAudioConfig) {
        synchronized(lock) {
            audioConfig = config
            connection?.writeAudioConfig(config)
        }
    }

    fun publishAudioFrame(data: ByteArray, ptsUs: Long) {
        synchronized(lock) {
            connection?.writeAudioFrame(data, ptsUs)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { listener?.close() }
        listener = null
        val active = synchronized(lock) {
            connection.also { connection = null }
        }
        active?.close()
        workers.shutdownNow()
        onReceiverCount(0)
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!closed) {
            val socket = try {
                server.accept()
            } catch (error: Exception) {
                if (!closed) onError(error)
                return
            }
            socket.tcpNoDelay = true
            val newConnection = ReceiverConnection(socket, ::onConnectionClosed)
            val previous = synchronized(lock) {
                val old = connection
                connection = newConnection
                newConnection.writeHello("Sifi Cast ${SIFI_CAST_VERSION} from Sifi Repeater")
                videoConfig?.let(newConnection::writeVideoConfig)
                audioConfig?.let(newConnection::writeAudioConfig)
                lastKeyFrame?.let(newConnection::writeVideoFrame)
                old
            }
            previous?.close()
            newConnection.start()
            onReceiverCount(1)
            onStatus(
                "Receiver connected at ${socket.inetAddress?.hostAddress ?: "unknown address"}.",
            )
        }
    }

    private fun onConnectionClosed(connection: ReceiverConnection) {
        val wasActive = synchronized(lock) {
            if (this.connection !== connection) {
                false
            } else {
                this.connection = null
                true
            }
        }
        if (wasActive) {
            onReceiverCount(0)
            onStatus("Receiver disconnected.")
        }
    }

    private data class VideoFrame(
        val data: ByteArray,
        val ptsUs: Long,
        val keyFrame: Boolean,
    )

    private class QueuedFrame(
        val kind: FrameKind,
        val writeAction: (CastFrameWriter) -> Unit,
    )

    private enum class FrameKind {
        CONFIG,
        VIDEO,
        AUDIO,
    }

    private inner class ReceiverConnection(
        private val socket: Socket,
        private val onClosed: (ReceiverConnection) -> Unit,
    ) : Closeable {
        private val closed = AtomicBoolean(false)
        private val queueLock = Object()
        private val queue = LinkedList<QueuedFrame>()
        private val writer = Thread(::writeLoop, "sifi-cast-writer").apply { isDaemon = true }
        private val reader = Thread(::readLoop, "sifi-cast-reader").apply { isDaemon = true }

        fun start() {
            writer.start()
            reader.start()
        }

        fun writeHello(message: String) {
            enqueue(FrameKind.CONFIG) { it.writeHello(message) }
        }

        fun writeVideoConfig(config: CastVideoConfig) {
            enqueue(FrameKind.CONFIG) { it.writeVideoConfig(config) }
        }

        fun writeVideoFrame(frame: VideoFrame) {
            enqueue(FrameKind.VIDEO) { it.writeVideoFrame(frame.data, frame.ptsUs, frame.keyFrame) }
        }

        fun writeAudioConfig(config: CastAudioConfig) {
            enqueue(FrameKind.CONFIG) { it.writeAudioConfig(config) }
        }

        fun writeAudioFrame(data: ByteArray, ptsUs: Long) {
            enqueue(FrameKind.AUDIO) { it.writeAudioFrame(data, ptsUs) }
        }

        private fun enqueue(kind: FrameKind, writeAction: (CastFrameWriter) -> Unit) {
            synchronized(queueLock) {
                if (closed.get()) return
                val limit = when (kind) {
                    FrameKind.VIDEO -> MAX_QUEUED_VIDEO_FRAMES
                    FrameKind.AUDIO -> MAX_QUEUED_AUDIO_FRAMES
                    FrameKind.CONFIG -> Int.MAX_VALUE
                }
                while (queue.count { it.kind == kind } >= limit) {
                    val dropIndex = queue.indexOfFirst { it.kind == kind }
                    if (dropIndex < 0) break
                    queue.removeAt(dropIndex)
                }
                queue.addLast(QueuedFrame(kind, writeAction))
                queueLock.notifyAll()
            }
        }

        /**
         * Audio is preferred over video so a large key frame does not starve
         * playback. Configuration frames keep their position in the queue
         * because a frame must never overtake the config that describes it.
         */
        private fun takeNextFrame(): QueuedFrame? {
            synchronized(queueLock) {
                while (!closed.get() && queue.isEmpty()) {
                    queueLock.wait(500)
                }
                if (closed.get()) return null
                val configIndex = queue.indexOfFirst { it.kind == FrameKind.CONFIG }
                if (configIndex == 0) return queue.removeAt(0)
                if (configIndex > 0) return queue.removeAt(0)
                val audioIndex = queue.indexOfFirst { it.kind == FrameKind.AUDIO }
                return if (audioIndex >= 0) queue.removeAt(audioIndex) else queue.removeAt(0)
            }
        }

        private fun writeLoop() {
            try {
                val frameWriter = CastFrameWriter(
                    BufferedOutputStream(socket.getOutputStream(), OUTPUT_BUFFER_BYTES),
                )
                while (!closed.get()) {
                    val frame = takeNextFrame() ?: break
                    frame.writeAction(frameWriter)
                }
            } catch (_: Exception) {
                // A receiver close is the normal way for this loop to stop.
            } finally {
                closeInternal()
            }
        }

        private fun readLoop() {
            try {
                val input = DataInputStream(socket.getInputStream())
                while (!closed.get() && input.read() >= 0) {
                    // The receiver has no control messages today. Reading here
                    // detects its disconnect without waiting for the next frame.
                }
            } catch (_: Exception) {
                // Treated as a disconnect below.
            } finally {
                closeInternal()
            }
        }

        override fun close() {
            closeInternal()
        }

        private fun closeInternal() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(queueLock) {
                queue.clear()
                queueLock.notifyAll()
            }
            runCatching { socket.close() }
            onClosed(this)
        }
    }

    companion object {
        private const val MAX_QUEUED_VIDEO_FRAMES = 3
        private const val MAX_QUEUED_AUDIO_FRAMES = 50
        private const val OUTPUT_BUFFER_BYTES = 64 * 1024
    }
}
