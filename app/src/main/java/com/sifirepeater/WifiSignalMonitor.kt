package com.sifirepeater

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import java.util.ArrayDeque

data class WifiSignalSample(
    val rssiDbm: Int,
    val linkSpeedMbps: Int,
    val frequencyMhz: Int,
)

class WifiSignalMonitor(
    context: Context,
    private val onSample: (WifiSignalSample?) -> Unit,
) {
    private val wifiManager = context.applicationContext
        .getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val handler = Handler(Looper.getMainLooper())
    private val samples = ArrayDeque<Int>()
    private var running = false

    private val sampleTask = object : Runnable {
        override fun run() {
            if (!running) return
            val current = readSample()
            if (current != null) {
                samples.addLast(current.rssiDbm)
                while (samples.size > SMOOTHING_WINDOW) samples.removeFirst()
                val averageRssi = samples.average().toInt()
                onSample(current.copy(rssiDbm = averageRssi))
            } else {
                samples.clear()
                onSample(null)
            }
            handler.postDelayed(this, SAMPLE_INTERVAL_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        handler.post(sampleTask)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(sampleTask)
    }

    @Suppress("DEPRECATION")
    private fun readSample(): WifiSignalSample? {
        val info = wifiManager.connectionInfo ?: return null
        if (info.networkId == -1 || info.rssi <= DISCONNECTED_RSSI) return null
        return WifiSignalSample(
            rssiDbm = info.rssi,
            linkSpeedMbps = info.linkSpeed,
            frequencyMhz = info.frequency,
        )
    }

    companion object {
        private const val SAMPLE_INTERVAL_MS = 2_000L
        private const val SMOOTHING_WINDOW = 5
        private const val DISCONNECTED_RSSI = -127
    }
}
