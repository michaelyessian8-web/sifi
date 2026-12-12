package com.sifirepeater.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.Closeable
import java.util.LinkedList
import kotlin.math.max

/**
 * Plays the raw 16-bit PCM stream from the phone.
 *
 * Received chunks are queued and written by a dedicated thread. Playback starts
 * only after a short pre-buffer, and writes are non-blocking so closing the
 * player can never leave a thread stuck inside AudioTrack. The bounded backlog
 * drops the oldest chunk if the TV stops consuming audio.
 */
class AudioPlayer(
    config: CastAudioConfig,
    private val onError: (Exception) -> Unit,
) : Closeable {
    private val bytesPerSecond = config.sampleRate * config.channelCount * BYTES_PER_SAMPLE
    private val prebufferBytes = max(bytesPerSecond / 10, BYTES_PER_SAMPLE)
    private val maxBacklogBytes = bytesPerSecond * MAX_BACKLOG_SECONDS
    private val channelMask =
        if (config.channelCount == 1) AudioFormat.CHANNEL_OUT_MONO
        else AudioFormat.CHANNEL_OUT_STEREO
    private val minBuffer = AudioTrack.getMinBufferSize(
        config.sampleRate,
        channelMask,
        AudioFormat.ENCODING_PCM_16BIT,
    )
    private val track = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build(),
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setSampleRate(config.sampleRate)
                .setChannelMask(channelMask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build(),
        )
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(
            max(max(minBuffer * 2, AUDIO_BUFFER_BYTES), prebufferBytes * 2),
        )
        .build()
    private val queueLock = Object()
    private val queue = LinkedList<ByteArray>()
    private val writer = Thread(::writeLoop, "sifi-audio-playback").apply { isDaemon = true }
    private var queuedBytes = 0
    private var overflowReported = false
    @Volatile
    private var closed = false
    @Volatile
    private var failed = false

    fun start() {
        if (minBuffer <= 0) {
            throw IllegalStateException("Audio output buffer is unavailable")
        }
        writer.start()
    }

    fun write(data: ByteArray) {
        if (closed || failed || data.isEmpty()) return
        var reportOverflow = false
        synchronized(queueLock) {
            if (closed || failed) return
            while (queuedBytes + data.size > maxBacklogBytes && queue.isNotEmpty()) {
                val dropped = queue.removeFirst()
                queuedBytes -= dropped.size
                if (!overflowReported) {
                    overflowReported = true
                    reportOverflow = true
                }
            }
            queue.addLast(data)
            queuedBytes += data.size
            queueLock.notifyAll()
        }
        if (reportOverflow) {
            onError(
                IllegalStateException(
                    "TV audio buffer overflowed; dropping the oldest audio.",
                ),
            )
        }
    }

    private fun writeLoop() {
        try {
            waitForPrebuffer()
            startPlayback()
            while (!closed) {
                val chunk = synchronized(queueLock) {
                    while (!closed && queue.isEmpty()) {
                        queueLock.wait(500)
                    }
                    if (closed) null else queue.removeFirst().also { queuedBytes -= it.size }
                } ?: break
                writeFully(chunk)
            }
        } catch (error: Exception) {
            if (!closed) {
                failed = true
                onError(error)
            }
        }
    }

    private fun waitForPrebuffer() {
        val deadline = System.nanoTime() + PREBUFFER_TIMEOUT_MS * 1_000_000L
        synchronized(queueLock) {
            while (!closed && queuedBytes < prebufferBytes) {
                val remainingNs = deadline - System.nanoTime()
                if (remainingNs <= 0L) break
                val waitMs = remainingNs / 1_000_000L
                queueLock.wait(if (waitMs > 0L) waitMs else 1L)
            }
        }
    }

    private fun startPlayback() {
        if (closed) return
        track.setVolume(1f)
        track.play()
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            throw IllegalStateException(
                "TV audio output did not start (state ${track.playState})",
            )
        }
    }

    private fun writeFully(chunk: ByteArray) {
        var offset = 0
        while (offset < chunk.size && !closed) {
            val written = track.write(
                chunk,
                offset,
                chunk.size - offset,
                AudioTrack.WRITE_NON_BLOCKING,
            )
            if (written < 0) {
                throw IllegalStateException("Audio playback failed ($written)")
            }
            if (written == 0) {
                // The TV's audio buffer is full. Yielding here keeps close()
                // responsive and lets the queue absorb any network burst.
                Thread.sleep(2)
            } else {
                offset += written
            }
        }
    }

    override fun close() {
        if (closed) return
        synchronized(queueLock) {
            closed = true
            queue.clear()
            queuedBytes = 0
            queueLock.notifyAll()
        }
        runCatching { track.pause() }
        runCatching { track.flush() }
        if (Thread.currentThread() !== writer) {
            runCatching { writer.join(CLOSE_JOIN_MS) }
        }
        runCatching { track.release() }
    }

    companion object {
        private const val BYTES_PER_SAMPLE = 2
        private const val AUDIO_BUFFER_BYTES = 64 * 1024
        private const val MAX_BACKLOG_SECONDS = 2
        private const val PREBUFFER_TIMEOUT_MS = 250L
        private const val CLOSE_JOIN_MS = 750L
    }
}
