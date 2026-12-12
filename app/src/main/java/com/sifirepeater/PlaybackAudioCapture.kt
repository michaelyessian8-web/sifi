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
        // Ask for every usage Android exposes to playback capture. Some apps
        // still opt out at the platform level, but Sifi itself no longer limits
        // capture to media/game/unknown. If a device rejects the broad rule,
        // fall back to the three usages guaranteed on Android 10+.
        val recorder = createRecorder(CAPTURE_USAGES)
            ?: createRecorder(BASE_CAPTURE_USAGES)
            ?: throw IllegalStateException("Audio playback capture could not be initialized")
        record = recorder
        running = true
        onConfig(CastAudioConfig(SAMPLE_RATE, CHANNEL_COUNT, BITS_PER_SAMPLE))
        worker = Thread(::captureLoop, "sifi-audio-capture").apply {
            isDaemon = true
            start()
        }
    }

    private fun createRecorder(usages: IntArray): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return null
        val captureConfig = runCatching {
            AudioPlaybackCaptureConfiguration.Builder(projection).apply {
                usages.forEach { usage -> addMatchingUsage(usage) }
            }.build()
        }.getOrNull() ?: return null
        val recorder = runCatching {
            AudioRecord.Builder()
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(max(minBuffer, CHUNK_BYTES * 4))
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
        }.getOrNull() ?: return null
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return null
        }
        return runCatching {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("Audio playback capture did not start")
            }
            recorder
        }.getOrElse {
            runCatching { recorder.release() }
            null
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

        private val BASE_CAPTURE_USAGES = intArrayOf(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_UNKNOWN,
        )

        private val CAPTURE_USAGES = BASE_CAPTURE_USAGES + intArrayOf(
            AudioAttributes.USAGE_ALARM,
            AudioAttributes.USAGE_NOTIFICATION,
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
            AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST,
            AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT,
            AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_DELAYED,
            AudioAttributes.USAGE_NOTIFICATION_EVENT,
            AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
            AudioAttributes.USAGE_ASSISTANT,
        )
    }
}
