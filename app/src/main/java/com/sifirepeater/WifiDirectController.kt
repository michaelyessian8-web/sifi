package com.sifirepeater

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException

class WifiDirectController(
    private val context: Context,
    private val onStatus: (String) -> Unit,
    private val onClients: (List<String>) -> Unit,
    private val onEndpoint: (String?) -> Unit,
    private val onPeers: (List<String>) -> Unit = {},
) {
    private val manager =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
    private val channel = manager.initialize(context, Looper.getMainLooper(), null)
    private var registered = false
    private var proxyServer: ProxyServer? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> refreshGroup()
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestPeers()
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> Unit
            }
        }
    }

    fun register() {
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }
        registered = true
        refreshGroup()
    }

    fun unregister() {
        if (!registered) return
        context.unregisterReceiver(receiver)
        registered = false
    }

    fun createGroup() {
        if (!hasPermission()) {
            onStatus("Nearby Wi-Fi permission is required.")
            return
        }
        onStatus("Creating Wi-Fi Direct group…")
        manager.createGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onStatus("Group created; waiting for Wi-Fi Direct to become ready…")
                refreshGroup()
            }

            override fun onFailure(reason: Int) {
                onStatus("Could not create group (${failureDescription(reason)}).")
            }
        })
    }

    /** Resumes an existing group or creates one when the service starts. */
    fun startGroup() {
        if (!hasPermission()) {
            onStatus("Nearby Wi-Fi permission is required.")
            return
        }
        runCatching {
            manager.setDeviceName(
                channel,
                DEVICE_NAME,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = Unit

                    override fun onFailure(reason: Int) = Unit
                },
            )
        }
        manager.requestGroupInfo(channel) { group ->
            if (group == null) {
                createGroup()
            } else {
                updateGroup(group)
            }
        }
    }

    fun stopGroup() {
        stopProxy()
        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onClients(emptyList())
                onPeers(emptyList())
                onEndpoint(null)
                onStatus("Repeater stopped")
            }

            override fun onFailure(reason: Int) {
                onStatus("Could not stop group (${failureDescription(reason)}).")
            }
        })
    }

    fun discoverReceivers() {
        if (!hasPermission()) {
            onStatus("Nearby Wi-Fi permission is required to find receivers.")
            return
        }
        onStatus("Searching for nearby Wi-Fi Direct receivers…")
        manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onStatus("Searching for nearby Wi-Fi Direct receivers…")
            }

            override fun onFailure(reason: Int) {
                onStatus(
                    "Could not search for receivers (${failureDescription(reason)}). " +
                        "Some phones cannot scan while hosting a group.",
                )
            }
        })
    }

    fun close() {
        stopProxy()
        unregister()
    }

    fun proxyStatsSnapshot(): ProxyStatsSnapshot =
        proxyServer?.statsSnapshot() ?: ProxyStatsSnapshot(0, 0, 0, 0)

    fun resetProxyStats() {
        proxyServer?.resetStats()
    }

    private fun refreshGroup() {
        if (!hasPermission()) return
        manager.requestGroupInfo(channel) { group ->
            if (group == null) {
                stopProxy()
                onClients(emptyList())
                onEndpoint(null)
                onStatus("Ready to create a Wi-Fi Direct group")
                return@requestGroupInfo
            }
            updateGroup(group)
        }
    }

    private fun requestPeers() {
        if (!hasPermission()) return
        manager.requestPeers(channel) { peers ->
            onPeers(
                peers.deviceList.map { device ->
                    device.deviceName?.takeIf(String::isNotBlank) ?: device.deviceAddress
                },
            )
        }
    }

    private fun updateGroup(group: WifiP2pGroup) {
        val clientNames = group.clientList.map { device ->
            device.deviceName?.takeIf(String::isNotBlank) ?: device.deviceAddress
        }
        onClients(clientNames)
        if (!group.isGroupOwner) {
            stopProxy()
            onEndpoint(null)
            onStatus("Connected as a Wi-Fi Direct client; proxy hosting requires group-owner mode.")
            return
        }

        val address = findGroupOwnerAddress()
        if (address == null) {
            onStatus("Wi-Fi Direct group is active, but its local address is not available yet.")
            return
        }
        if (proxyServer?.bindAddress != address) {
            stopProxy()
            val server = ProxyServer(address) { error ->
                onStatus("Proxy server error: ${error.message ?: "unknown error"}")
            }
            proxyServer = server
            try {
                server.start()
            } catch (error: Exception) {
                proxyServer = null
                onEndpoint(null)
                onStatus("Could not start proxy listeners: ${error.message ?: "unknown error"}")
                return
            }
        }
        onEndpoint(address.hostAddress)
        onStatus("Wi-Fi Direct group is active. Proxy connections use the phone's network/VPN policy.")
    }

    private fun stopProxy() {
        proxyServer?.close()
        proxyServer = null
    }

    private fun findGroupOwnerAddress(): Inet4Address? {
        return try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.name.startsWith("p2p", ignoreCase = true) && it.isUp }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        } catch (error: SocketException) {
            onStatus("Could not inspect Wi-Fi Direct interfaces: ${error.message ?: "system error"}")
            null
        }
    }

    private fun hasPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun failureDescription(reason: Int): String = when (reason) {
        WifiP2pManager.BUSY -> "Wi-Fi Direct is busy"
        WifiP2pManager.ERROR -> "system error"
        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct is unsupported"
        else -> "reason $reason"
    }

    companion object {
        const val DEVICE_NAME = "Sifi Repeater"
    }
}
