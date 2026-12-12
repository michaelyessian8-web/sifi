package com.sifirepeater

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import java.io.Closeable
import kotlin.math.max

/**
 * Captures playback audio when Android and the source app allow it. Audio is
 * sent as raw 16-bit PCM; the receiver writes it to an AudioTrack.
 */
class PlaybackAudioCapture(
    private val projection: MediaProjection,
    private val onConfig: (CastAudioConfig) -> Unit,
    private val onFrame: (ByteArray, Long) -> Unit,
    private val onError: (Exception) -> Unit,
) : Closeable {
    private var record: AudioRecord? = null
    private var worker: Thread? = null
    @Volatile
    private var running = false

    fun start() {
        check(!running) { "Audio capture has already been started" }
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            throw IllegalStateException("Audio playback capture buffer is unavailable")
        }
        val recorder = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(max(minBuffer, CHUNK_BYTES * 4))
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("Audio playback capture could not be initialized")
        }
        record = recorder
        recorder.startRecording()
        running = true
        onConfig(CastAudioConfig(SAMPLE_RATE, CHANNEL_COUNT, BITS_PER_SAMPLE))
        worker = Thread(::captureLoop, "sifi-audio-capture").apply {
            isDaemon = true
            start()
        }
    }

    private fun captureLoop() {
        val recorder = record ?: return
        val buffer = ByteArray(CHUNK_BYTES)
        try {
            while (running) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    onFrame(buffer.copyOf(read), System.nanoTime() / 1_000L)
                } else if (read < 0) {
                    throw IllegalStateException("Playback audio capture failed ($read)")
                }
            }
        } catch (error: Exception) {
            if (running) onError(error)
        } finally {
            running = false
        }
    }

    override fun close() {
        running = false
        runCatching { record?.stop() }
        worker?.let { runCatching { it.join(CLOSE_JOIN_MS) } }
        worker = null
        runCatching { record?.release() }
        record = null
    }

    companion object {
        private const val SAMPLE_RATE = 48_000
        private const val CHANNEL_COUNT = 2
        private const val BITS_PER_SAMPLE = 16
        private const val CHUNK_BYTES = 3_840
        private const val CLOSE_JOIN_MS = 500L
    }
}
