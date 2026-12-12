package com.sifirepeater

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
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
    private val onApDetails: (String?, String?) -> Unit = { _, _ -> },
) {
    private val manager =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
    private val channel = manager.initialize(context, Looper.getMainLooper(), null)
    private var registered = false
    private var proxyServer: ProxyServer? = null
    private var advertisedService: WifiP2pDnsSdServiceInfo? = null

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
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onStatus("Group created; waiting for Wi-Fi Direct to become ready…")
                refreshGroup()
            }

            override fun onFailure(reason: Int) {
                onStatus("Could not create group (${failureDescription(reason)}).")
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            // Wi-Fi Direct requires the SSID to start with "DIRECT-xy". The
            // public networkName API is the closest a normal app can get to a
            // stable "Sifi" access-point name.
            val config = WifiP2pConfig.Builder()
                .setNetworkName(NETWORK_NAME)
                .build()
            manager.createGroup(channel, config, listener)
        } else {
            manager.createGroup(channel, listener)
        }
    }

    /** Resumes an existing group or creates one when the service starts. */
    fun startGroup() {
        if (!hasPermission()) {
            onStatus("Nearby Wi-Fi permission is required.")
            return
        }
        advertiseCastService()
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
        stopAdvertisingCastService()
        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onClients(emptyList())
                onPeers(emptyList())
                onEndpoint(null)
                onApDetails(null, null)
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
        stopAdvertisingCastService()
        unregister()
    }

    /**
     * Advertises the stable "Sifi Repeater" Bonjour name without relying on the
     * hidden WifiP2pManager.setDeviceName API. The TV can discover this service
     * before a group is formed and connect by device address even when the
     * phone's model name is something else.
     */
    private fun advertiseCastService() {
        if (advertisedService != null) return
        val serviceInfo = WifiP2pDnsSdServiceInfo.newInstance(
            DEVICE_NAME,
            SERVICE_TYPE,
            mapOf("name" to DEVICE_NAME),
        )
        manager.addLocalService(channel, serviceInfo, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                advertisedService = serviceInfo
            }

            override fun onFailure(reason: Int) {
                onStatus(
                    "Could not advertise ${DEVICE_NAME} (${failureDescription(reason)}). " +
                        "The TV can still find this phone by its device name.",
                )
            }
        })
    }

    private fun stopAdvertisingCastService() {
        val serviceInfo = advertisedService ?: return
        advertisedService = null
        manager.removeLocalService(channel, serviceInfo, null)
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
                onApDetails(null, null)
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
            onApDetails(null, null)
            onStatus("Connected as a Wi-Fi Direct client; proxy hosting requires group-owner mode.")
            return
        }
        onApDetails(group.networkName, group.passphrase)

        val address = findGroupOwnerAddress()
        if (address == null) {
            onStatus("Wi-Fi Direct group is active, but its local address is not available yet.")
            return
        }
        if (proxyServer?.bindAddress != address) {
            stopProxy()
            val server = ProxyServer(
                bindAddress = address,
                onError = { error ->
                    onStatus("Proxy server error: ${error.message ?: "unknown error"}")
                },
                apkSource = {
                    runCatching {
                        context.assets.open(ReceiverApkProvider.APK_NAME).use { it.readBytes() }
                    }.getOrNull()
                },
            )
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
        const val SERVICE_TYPE = "_sifi._tcp"

        /** Public Wi-Fi Direct group names must start with "DIRECT-xy". */
        const val NETWORK_NAME = "DIRECT-Sifi"
    }
}
