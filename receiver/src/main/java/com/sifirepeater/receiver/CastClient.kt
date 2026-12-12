package com.sifirepeater.receiver

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.view.Surface
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Connects to the phone's cast port, configures a hardware decoder for the
 * advertised stream, and feeds video/audio as frames arrive.
 *
 * The TV may reach the phone over Wi-Fi Direct or over the phone's
 * local-hotspot fallback, so [hosts] is an ordered list of candidate phone
 * addresses (group owner, DHCP gateway, subnet gateways). Each socket is
 * created through the [android.net.Network] whose subnet contains the
 * target: a plain socket would follow the TV's default (internet) network
 * and fail with "No route to host" for the Wi-Fi Direct subnet. Connecting
 * is retried with backoff until the user stops the stream, which absorbs
 * DHCP/interface races right after joining the access point.
 *
 * Video is tied to a Surface, but the socket and audio player are independent
 * of the Activity. If the Activity is destroyed, [setSurface] can be called
 * with `null` while audio keeps playing.
 */
class CastClient(
    private val context: Context,
    private val hosts: List<String>,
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
            val connection = connectWithRetry()
            if (connection == null) return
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

    /**
     * Tries each candidate phone address in order, retrying with backoff
     * until one connects or the user stops the stream. A failed attempt
     * (including an immediate "No route to host" while the Wi-Fi Direct
     * interface is still being addressed) is reported but never fatal.
     */
    private fun connectWithRetry(): Socket? {
        var backoffMs = CONNECT_RETRY_INITIAL_MS
        var attempt = 0
        var lastError: String? = null
        while (running.get()) {
            attempt++
            for (host in hosts) {
                if (!running.get()) return null
                val candidate = tryCreateRoutedSocket(host)
                socket = candidate
                try {
                    candidate.tcpNoDelay = true
                    candidate.soTimeout = READ_TIMEOUT_MS
                    candidate.connect(
                        InetSocketAddress(host, SIFI_CAST_PORT),
                        CONNECT_TIMEOUT_MS,
                    )
                    onStatus("Connected to phone at $host:$SIFI_CAST_PORT.")
                    return candidate
                } catch (error: Exception) {
                    lastError = "$host: ${error.readableMessage()}"
                    runCatching { candidate.close() }
                }
            }
            if (!running.get()) return null
            socket = null
            onStatus(
                "Could not reach the phone yet" +
                    (lastError?.let { " ($it)" } ?: "") +
                    ". Retrying… (attempt $attempt) Join DIRECT-Sifi or Sifi " +
                    "in the TV's Wi-Fi settings if it does not connect.",
            )
            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                return null
            }
            backoffMs = (backoffMs * 2).coerceAtMost(CONNECT_RETRY_MAX_MS)
        }
        return null
    }

    /**
     * Creates a socket bound to the Android network whose subnet contains
     * [host] (the Wi-Fi Direct network or the joined hotspot network), so
     * the connection does not leak onto the TV's default internet network.
     * Falls back to a plain socket when no such network is found; the TV's
     * default route is never altered.
     */
    private fun tryCreateRoutedSocket(host: String): Socket {
        val connectivity =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return Socket()
        val target = runCatching { InetAddress.getByName(host) }.getOrNull()
            ?: return Socket()
        val networks = runCatching { connectivity.allNetworks.toList() }
            .getOrDefault(emptyList())
        // Preferred: the network whose connected subnet contains the phone.
        for (network in networks) {
            val properties = runCatching { connectivity.getLinkProperties(network) }
                .getOrNull() ?: continue
            if (properties.linkAddresses.any { it.contains(target) }) {
                runCatching { return network.socketFactory.createSocket() }
            }
        }
        // Fallback: any Wi-Fi Direct (p2p*) network.
        for (network in networks) {
            val properties = runCatching { connectivity.getLinkProperties(network) }
                .getOrNull() ?: continue
            val interfaceName = properties.interfaceName ?: continue
            if (interfaceName.startsWith("p2p", ignoreCase = true)) {
                runCatching { return network.socketFactory.createSocket() }
            }
        }
        return Socket()
    }

    private fun LinkAddress.contains(host: InetAddress): Boolean {
        val localAddress = address
        if (localAddress !is Inet4Address || host !is Inet4Address) return false
        val local = localAddress.address ?: return false
        val target = host.address ?: return false
        if (local.size != target.size) return false
        var remaining = prefixLength.coerceIn(0, local.size * 8)
        for (index in local.indices) {
            if (remaining <= 0) return true
            val mask = if (remaining >= 8) {
                0xFF
            } else {
                (0xFF shl (8 - remaining)) and 0xFF
            }
            if ((local[index].toInt() and mask) != (target[index].toInt() and mask)) {
                return false
            }
            remaining -= 8
        }
        return true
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
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val CONNECT_RETRY_INITIAL_MS = 1_000L
        private const val CONNECT_RETRY_MAX_MS = 5_000L
        private const val READ_TIMEOUT_MS = 120_000
    }
}
