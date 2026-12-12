package com.sifirepeater

import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.roundToLong

class NetworkLatencyProbe {
    fun measureMedianTcpConnectMs(): Long {
        val results = ArrayList<Long>(PROBE_COUNT)
        repeat(PROBE_COUNT) {
            val startedAt = System.nanoTime()
            Socket().use { socket ->
                socket.connect(
                    InetSocketAddress(PROBE_HOST, PROBE_PORT),
                    CONNECT_TIMEOUT_MS,
                )
            }
            results += ((System.nanoTime() - startedAt) / NANOS_PER_MILLI).roundToLong()
        }
        return results.sorted()[results.size / 2]
    }

    companion object {
        private const val PROBE_HOST = "connectivitycheck.gstatic.com"
        private const val PROBE_PORT = 443
        private const val PROBE_COUNT = 3
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val NANOS_PER_MILLI = 1_000_000.0
    }
}
