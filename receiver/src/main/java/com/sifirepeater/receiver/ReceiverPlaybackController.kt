package com.sifirepeater.receiver

import android.content.Context
import android.view.Surface
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-scoped owner of the cast connection and audio player.
 *
 * The Activity is allowed to be destroyed and recreated, and the TV may put the
 * app in the background, without stopping playback. A small foreground service
 * keeps the process alive; only an explicit user stop tears the stream down.
 */
object ReceiverPlaybackController {
    interface Listener {
        fun onPlaybackState(active: Boolean, status: String)
    }

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private var client: CastClient? = null

    @Volatile
    var active: Boolean = false
        private set

    @Volatile
    var status: String = "Receiver is idle."
        private set

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
        listener.onPlaybackState(active, status)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun start(context: Context, hosts: List<String>, surface: Surface) {
        val newClient = synchronized(lock) {
            if (client != null || active) return
            active = true
            status = "Connecting to phone at ${hosts.firstOrNull() ?: "…"}:$SIFI_CAST_PORT…"
            CastClient(
                context.applicationContext,
                hosts,
                surface,
                ::updateStatus,
                ::onClientStopped,
            ).also {
                client = it
            }
        }
        notifyListeners()
        newClient.start()
    }

    fun stop(message: String) {
        val current = synchronized(lock) { client }
        current?.close()
        synchronized(lock) {
            client = null
            active = false
        }
        status = message
        notifyListeners()
    }

    fun attachSurface(surface: Surface) {
        synchronized(lock) { client }?.setSurface(surface)
    }

    fun detachSurface(surface: Surface) {
        synchronized(lock) { client }?.clearSurface(surface)
    }

    private fun updateStatus(message: String) {
        status = message
        notifyListeners()
    }

    private fun onClientStopped(reason: String?) {
        synchronized(lock) {
            client = null
            active = false
        }
        status = reason ?: "Stream ended. Tap Start smart TV stream to reconnect."
        notifyListeners()
    }

    private fun notifyListeners() {
        val activeNow = active
        val statusNow = status
        listeners.forEach { listener ->
            runCatching { listener.onPlaybackState(activeNow, statusNow) }
        }
    }
}
