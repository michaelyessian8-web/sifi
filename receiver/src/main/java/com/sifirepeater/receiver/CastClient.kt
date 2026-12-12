package com.sifirepeater.receiver

import android.view.Surface
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connects to the phone's cast port, configures a hardware decoder for the
 * advertised stream, and feeds video/audio as frames arrive.
 *
 * Video is tied to a Surface, but the socket and audio player are independent
 * of the Activity. If the Activity is destroyed, [setSurface] can be called
 * with `null` while audio keeps playing.
 */
class CastClient(
    private val host: String,
    initialSurface: Surface,
    private val onStatus: (String) -> Unit,
    private val onStopped: (String?) -> Unit,
) : Closeable {
    private val running = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    private val decoderLock = Any()
    @Volatile
    private var socket: Socket? = null
    private var surface: Surface? = initialSurface
    private var videoConfig: CastVideoConfig? = null
    private var decoder: VideoDecoder? = null
    @Volatile
    private var audioPlayer: AudioPlayer? = null
    @Volatile
    private var failure: String? = null

    fun start() {
        if (finished.get() || !running.compareAndSet(false, true)) return
        Thread(::runClient, "sifi-cast-client").apply {
            isDaemon = true
            start()
        }
    }

    private fun runClient() {
        try {
            onStatus("Connecting to phone at $host:$SIFI_CAST_PORT…")
            val connection = Socket().apply {
                tcpNoDelay = true
                soTimeout = READ_TIMEOUT_MS
                connect(InetSocketAddress(host, SIFI_CAST_PORT), CONNECT_TIMEOUT_MS)
            }
            if (!running.get()) {
                runCatching { connection.close() }
                return
            }
            socket = connection
            onStatus("Connected; waiting for video…")
            val reader = CastFrameReader(connection.getInputStream())
            while (running.get()) {
                val frame = reader.readFrame()
                when (frame.type) {
                    CAST_TYPE_HELLO -> onStatus("Connected to phone. Waiting for video…")
                    CAST_TYPE_VIDEO_CONFIG -> replaceVideoDecoder(frame.payload)
                    CAST_TYPE_VIDEO_FRAME -> {
                        synchronized(decoderLock) {
                            decoder?.queueFrame(
                                frame.payload,
                                frame.ptsUs,
                                frame.flags and CAST_FLAG_KEY_FRAME != 0,
                            )
                        }
                    }
                    CAST_TYPE_AUDIO_CONFIG -> replaceAudioPlayer(frame.payload)
                    CAST_TYPE_AUDIO_FRAME -> audioPlayer?.write(frame.payload)
                    CAST_TYPE_END -> break
                }
            }
        } catch (error: Exception) {
            if (running.get()) {
                val message = "Stream error: ${error.readableMessage()}"
                failure = message
                onStatus(message)
            }
        } finally {
            closeInternal()
        }
    }

    private fun replaceVideoDecoder(payload: ByteArray) {
        val config = try {
            parseVideoConfig(payload)
        } catch (error: Exception) {
            onStatus("Video configuration is invalid: ${error.readableMessage()}")
            return
        }
        var message: String
        synchronized(decoderLock) {
            videoConfig = config
            decoder?.close()
            decoder = null
            if (surface?.isValid == true) {
                try {
                    decoder = createDecoder(config)
                    message = "Streaming ${config.width}×${config.height} video."
                } catch (error: Exception) {
                    message = "Video decoder is unavailable: ${error.readableMessage()}"
                }
            } else {
                message = "Video is paused because the TV surface is unavailable; audio continues."
            }
        }
        onStatus(message)
    }

    /**
     * Called when the Activity's SurfaceView is destroyed or recreated. Video
     * decoding stops without closing the network stream, so audio continues
     * while the receiver app is in the background.
     */
    fun setSurface(newSurface: Surface?) {
        var message: String? = null
        synchronized(decoderLock) {
            if (newSurface != null && surface === newSurface && decoder != null) return
            surface = newSurface
            decoder?.close()
            decoder = null
            if (newSurface == null || !newSurface.isValid) {
                message = "Video is paused; audio continues in the background."
            } else {
                videoConfig?.let { config ->
                    try {
                        decoder = createDecoder(config)
                        message = "Video resumed."
                    } catch (error: Exception) {
                        message = "Video decoder could not resume: ${error.readableMessage()}"
                    }
                }
            }
        }
        message?.let(onStatus)
    }

    fun clearSurface(lostSurface: Surface) {
        synchronized(decoderLock) {
            if (surface !== lostSurface) return
            surface = null
            decoder?.close()
            decoder = null
        }
    }

    private fun createDecoder(config: CastVideoConfig): VideoDecoder {
        val currentSurface = surface
            ?: throw IllegalStateException("Video surface is unavailable")
        val newDecoder = VideoDecoder(currentSurface, config, ::onDecoderError)
        try {
            newDecoder.start()
            return newDecoder
        } catch (error: Exception) {
            newDecoder.close()
            throw error
        }
    }

    private fun replaceAudioPlayer(payload: ByteArray) {
        val config = try {
            parseAudioConfig(payload)
        } catch (error: Exception) {
            onStatus("Audio configuration is invalid: ${error.readableMessage()}")
            return
        }
        val newPlayer = try {
            AudioPlayer(config, ::onAudioError)
        } catch (error: Exception) {
            onStatus("Audio playback is unavailable: ${error.readableMessage()}")
            return
        }
        try {
            newPlayer.start()
        } catch (error: Exception) {
            newPlayer.close()
            onStatus("Audio playback is unavailable: ${error.readableMessage()}")
            return
        }
        audioPlayer?.close()
        audioPlayer = newPlayer
        onStatus("Playing ${config.sampleRate / 1_000} kHz audio.")
    }

    private fun onDecoderError(error: Exception) {
        onStatus("Video decoder stopped: ${error.readableMessage()}")
    }

    private fun onAudioError(error: Exception) {
        onStatus("Audio playback stopped: ${error.readableMessage()}")
    }

    override fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
        synchronized(decoderLock) {
            runCatching { decoder?.close() }
            decoder = null
            surface = null
        }
        runCatching { audioPlayer?.close() }
        audioPlayer = null
        if (finished.compareAndSet(false, true)) {
            onStopped(failure)
        }
    }

    private fun Exception.readableMessage(): String =
        message?.takeIf(String::isNotBlank) ?: "unknown error"

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 120_000
    }
}
