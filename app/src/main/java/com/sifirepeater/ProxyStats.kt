package com.sifirepeater

import java.util.concurrent.atomic.AtomicLong

data class ProxyStatsSnapshot(
    val activeConnections: Long,
    val totalConnections: Long,
    val bytesFromClients: Long,
    val bytesToClients: Long,
)

class ProxyStats {
    private val activeConnections = AtomicLong()
    private val totalConnections = AtomicLong()
    private val bytesFromClients = AtomicLong()
    private val bytesToClients = AtomicLong()

    fun connectionOpened() {
        activeConnections.incrementAndGet()
        totalConnections.incrementAndGet()
    }

    fun connectionClosed() {
        activeConnections.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
    }

    fun recordFromClient(bytes: Int) {
        bytesFromClients.addAndGet(bytes.toLong())
    }

    fun recordToClient(bytes: Int) {
        bytesToClients.addAndGet(bytes.toLong())
    }

    fun snapshot() = ProxyStatsSnapshot(
        activeConnections = activeConnections.get(),
        totalConnections = totalConnections.get(),
        bytesFromClients = bytesFromClients.get(),
        bytesToClients = bytesToClients.get(),
    )

    fun resetTotals() {
        totalConnections.set(0)
        bytesFromClients.set(0)
        bytesToClients.set(0)
    }
}
