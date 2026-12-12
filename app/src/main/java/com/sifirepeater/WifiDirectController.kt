package com.sifirepeater

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.SparseIntArray
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.Executor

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
    private val handler = Handler(Looper.getMainLooper())
    private var registered = false
    private var proxyServer: ProxyServer? = null
    private var advertisedService: WifiP2pDnsSdServiceInfo? = null
    private var starting = false
    private var addressRetryAttempt = 0
    private var lohsReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var lohsStartRequested = false
    private var lohsPublicRequested = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> refreshGroup()
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestPeers()
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> Unit
            }
        }
    }

    private val localHotspotCallback = object : WifiManager.LocalOnlyHotspotCallback() {
        override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
            onLocalHotspotStarted(reservation)
        }

        override fun onStopped() {
            onLocalHotspotStopped()
        }

        override fun onFailed(reason: Int) {
            onLocalHotspotFailed(reason)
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
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifi != null && !wifi.isWifiEnabled) {
            starting = false
            onApDetails(null, null)
            onStatus("Wi-Fi is off. Turn on Wi-Fi, then tap Restart access point.")
            return
        }
        onStatus("Creating the $NETWORK_NAME Wi-Fi Direct access point on 2.4 GHz…")
        onApDetails(NETWORK_NAME, PASSPHRASE)
        starting = true
        createNamedGroup(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
    }

    /**
     * Tries autonomous group creation in stages: the named 2.4 GHz group
     * first (most TVs/sticks can see 2.4 GHz), then the named group on any
     * band, then the phone's default group. A null [band] means any band.
     */
    private fun createNamedGroup(band: Int?) {
        if (Build.VERSION.SDK_INT < 29) {
            manager.createGroup(channel, groupActionListener(GROUP_STAGE_DEFAULT))
            return
        }
        // Wi-Fi Direct requires the SSID to start with "DIRECT-xy". The
        // public networkName API is the closest a normal app can get to a
        // stable "Sifi" access-point name.
        val config = runCatching {
            val builder = WifiP2pConfig.Builder()
                .setNetworkName(NETWORK_NAME)
                .setPassphrase(PASSPHRASE)
            if (band != null) {
                builder.setGroupOperatingBand(band)
            }
            runCatching { builder.enablePersistentMode(false) }
            builder.build()
        }.getOrNull()
        if (config == null) {
            if (band != null) {
                createNamedGroup(null)
            } else {
                manager.createGroup(channel, groupActionListener(GROUP_STAGE_DEFAULT))
            }
            return
        }
        val stage = if (band != null) GROUP_STAGE_NAMED_2GHZ else GROUP_STAGE_NAMED_AUTO
        manager.createGroup(channel, config, groupActionListener(stage))
    }

    private fun groupActionListener(stage: Int): WifiP2pManager.ActionListener =
        object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onStatus("Access point created; waiting for Wi-Fi Direct to become ready…")
                requestGroupInfoWithRetry()
            }

            override fun onFailure(reason: Int) {
                val description = failureDescription(reason)
                when (stage) {
                    GROUP_STAGE_NAMED_2GHZ -> {
                        onStatus(
                            "Could not create $NETWORK_NAME on 2.4 GHz ($description); " +
                                "retrying on any band…",
                        )
                        onApDetails(NETWORK_NAME, PASSPHRASE)
                        handler.postDelayed({ createNamedGroup(null) }, GROUP_RETRY_MS)
                    }

                    GROUP_STAGE_NAMED_AUTO -> {
                        onStatus(
                            "Could not create $NETWORK_NAME ($description); " +
                                "retrying with the phone's default group name…",
                        )
                        handler.postDelayed(
                            {
                                manager.createGroup(
                                    channel,
                                    groupActionListener(GROUP_STAGE_DEFAULT),
                                )
                            },
                            GROUP_RETRY_MS,
                        )
                    }

                    else -> {
                        starting = false
                        onApDetails(null, null)
                        onStatus(
                            "Wi-Fi Direct failed ($description). Starting a local " +
                                "hotspot the TV can join by Wi-Fi…",
                        )
                        startLocalOnlyHotspotFallback(description)
                    }
                }
            }
        }

    /**
     * Group info is not always ready at the same moment as the createGroup
     * callback. Poll briefly so the access-point name/password appear without
     * needing a peer to connect first.
     */
    private fun requestGroupInfoWithRetry() {
        requestGroupInfoWithRetry(0)
    }

    private fun requestGroupInfoWithRetry(attempt: Int) {
        if (!hasPermission()) return
        manager.requestGroupInfo(channel) { group ->
            if (group != null) {
                updateGroup(group)
                return@requestGroupInfo
            }
            if (attempt < GROUP_INFO_MAX_ATTEMPTS) {
                onStatus("Waiting for the $NETWORK_NAME access point to appear…")
                handler.postDelayed(
                    { requestGroupInfoWithRetry(attempt + 1) },
                    GROUP_INFO_RETRY_MS,
                )
            } else {
                starting = false
                onStatus(
                    "The $NETWORK_NAME access point did not appear yet; starting a " +
                        "local hotspot fallback…",
                )
                startLocalOnlyHotspotFallback("group info unavailable")
            }
        }
    }

    /** Resumes an existing group or creates one when the service starts. */
    fun startGroup() {
        if (!hasPermission()) {
            onStatus("Nearby Wi-Fi permission is required.")
            return
        }
        stopLocalHotspot()
        onApDetails(NETWORK_NAME, PASSPHRASE)
        starting = true
        advertiseCastService()
        manager.requestGroupInfo(channel) { group ->
            if (group == null) {
                createGroup()
            } else {
                updateGroup(group)
            }
        }
    }

    /** Removes a stale group and creates the access point again. */
    fun restartGroup() {
        if (!hasPermission()) {
            onStatus("Nearby Wi-Fi permission is required.")
            return
        }
        onStatus("Restarting the $NETWORK_NAME access point…")
        stopLocalHotspot()
        stopProxy()
        handler.removeCallbacksAndMessages(null)
        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                handler.postDelayed({ startGroup() }, 1000)
            }

            override fun onFailure(reason: Int) {
                onStatus(
                    "Could not remove the old group (${failureDescription(reason)}); " +
                        "trying to create it again…",
                )
                handler.postDelayed({ startGroup() }, 1000)
            }
        })
    }

    fun stopGroup() {
        starting = false
        handler.removeCallbacksAndMessages(null)
        stopLocalHotspot()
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
        handler.removeCallbacksAndMessages(null)
        stopLocalHotspot()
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
                if (lohsReservation != null || lohsStartRequested) {
                    return@requestGroupInfo
                }
                addressRetryAttempt = 0
                stopProxy()
                onClients(emptyList())
                onEndpoint(null)
                if (!starting) {
                    onApDetails(null, null)
                    onStatus("Ready to create a Wi-Fi Direct group")
                }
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
            starting = false
            stopProxy()
            onEndpoint(null)
            onApDetails(null, null)
            onStatus("Connected as a Wi-Fi Direct client; proxy hosting requires group-owner mode.")
            return
        }
        starting = false
        val ssid = group.networkName?.takeIf(String::isNotBlank) ?: NETWORK_NAME
        val passphrase = group.passphrase?.takeIf(String::isNotBlank) ?: PASSPHRASE
        onApDetails(ssid, passphrase)

        val address = findApAddress()
        if (address == null) {
            if (addressRetryAttempt < ADDRESS_RETRY_MAX_ATTEMPTS) {
                addressRetryAttempt++
                handler.postDelayed({ refreshGroup() }, ADDRESS_RETRY_MS)
            }
            onStatus("Access point \"$ssid\" is active, but its local address is not available yet.")
            return
        }
        addressRetryAttempt = 0
        if (!startProxyOn(address)) return
        onStatus(
            "Access point \"$ssid\" is live at ${address.hostAddress}. " +
                "Join it from the TV's Wi-Fi settings.",
        )
    }

    private fun startProxyOn(address: Inet4Address): Boolean {
        if (proxyServer?.bindAddress == address) {
            onEndpoint(address.hostAddress)
            return true
        }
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
        return try {
            server.start()
            onEndpoint(address.hostAddress)
            true
        } catch (error: Exception) {
            proxyServer = null
            onEndpoint(null)
            onStatus("Could not start proxy listeners: ${error.message ?: "unknown error"}")
            false
        }
    }

    // --- Local-only hotspot fallback -------------------------------------
    // If Wi-Fi Direct cannot create a group on this phone, fall back to a
    // SoftAP-style local hotspot. The TV joins it like any Wi-Fi network
    // (no receiver app needed), then uses the same proxy/APK HTTP server.

    private fun startLocalOnlyHotspotFallback(reason: String) {
        if (lohsReservation != null || lohsStartRequested) return
        if (!hasPermission()) {
            onStatus("Nearby Wi-Fi permission is required for the hotspot fallback ($reason).")
            return
        }
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifi == null) {
            onStatus("Wi-Fi service unavailable; could not start hotspot fallback ($reason).")
            return
        }
        if (!wifi.isWifiEnabled) {
            onStatus("Wi-Fi is off. Turn on Wi-Fi, then tap Restart access point. ($reason)")
            return
        }
        lohsStartRequested = true
        onStatus(
            "Wi-Fi Direct unavailable ($reason). Starting a local hotspot " +
                "the TV can join by Wi-Fi…",
        )
        if (!tryStartNamedLocalHotspot(wifi)) {
            startPublicLocalHotspot(wifi)
        }
    }

    private fun startPublicLocalHotspot(wifi: WifiManager) {
        if (lohsPublicRequested) return
        lohsPublicRequested = true
        try {
            wifi.startLocalOnlyHotspot(localHotspotCallback, handler)
        } catch (error: Exception) {
            onStatus("Could not start local hotspot: ${error.message ?: "unknown error"}")
            onLocalHotspotFailed(-1)
        }
    }

    /**
     * Best-effort SoftAP named "Sifi" via WifiManager's configuration API
     * (public on newer Android, hidden/system on Android 13-15). Any
     * failure falls back to the public framework-named hotspot.
     */
    private fun tryStartNamedLocalHotspot(wifi: WifiManager): Boolean {
        return runCatching {
            val configClass = Class.forName("android.net.wifi.SoftApConfiguration")
            val builderClass = Class.forName("android.net.wifi.SoftApConfiguration\$Builder")
            val builder = builderClass.getConstructor().newInstance()
            val ssidSet = runCatching {
                val wifiSsidClass = Class.forName("android.net.wifi.WifiSsid")
                val ssidObject = wifiSsidClass
                    .getMethod("fromUtf8Text", CharSequence::class.java)
                    .invoke(null, HOTSPOT_SSID)
                builderClass.getMethod("setWifiSsid", wifiSsidClass)
                    .invoke(builder, ssidObject)
                true
            }.getOrDefault(false)
            if (!ssidSet) {
                builderClass.getMethod("setSsid", String::class.java)
                    .invoke(builder, HOTSPOT_SSID)
            }
            builderClass.getMethod(
                "setPassphrase",
                String::class.java,
                Int::class.javaPrimitiveType,
            ).invoke(builder, PASSPHRASE, SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
            val channelsSet = runCatching {
                // SoftApConfiguration.BAND_2GHZ (removed in API 35) is 1.
                val channels = SparseIntArray().apply { put(1, 0) }
                builderClass.getMethod("setChannels", SparseIntArray::class.java)
                    .invoke(builder, channels)
                true
            }.getOrDefault(false)
            if (!channelsSet) {
                runCatching {
                    builderClass.getMethod("setBand", Int::class.javaPrimitiveType)
                        .invoke(builder, 1) // BAND_2GHZ
                }
            }
            runCatching {
                builderClass.getMethod(
                    "setAutoShutdownEnabled",
                    Boolean::class.javaPrimitiveType,
                ).invoke(builder, false)
            }
            val config = builderClass.getMethod("build").invoke(builder)
            val executor = Executor { command -> command.run() }
            val method = try {
                wifi.javaClass.getMethod(
                    "startLocalOnlyHotspotWithConfiguration",
                    configClass,
                    Executor::class.java,
                    WifiManager.LocalOnlyHotspotCallback::class.java,
                )
            } catch (error: NoSuchMethodException) {
                wifi.javaClass.getMethod(
                    "startLocalOnlyHotspot",
                    configClass,
                    Executor::class.java,
                    WifiManager.LocalOnlyHotspotCallback::class.java,
                )
            }
            method.invoke(wifi, config, executor, localHotspotCallback)
            true
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun onLocalHotspotStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
        lohsReservation = reservation
        lohsStartRequested = false
        val config = reservation.softApConfiguration
        val ssid = config.ssid?.takeIf(String::isNotBlank) ?: HOTSPOT_SSID
        val passphrase = config.passphrase?.takeIf(String::isNotBlank) ?: PASSPHRASE
        onApDetails(ssid, passphrase)
        bindProxyForHotspot(ssid, 0)
    }

    private fun onLocalHotspotStopped() {
        lohsReservation = null
        lohsStartRequested = false
        lohsPublicRequested = false
        stopProxy()
        onEndpoint(null)
        onApDetails(null, null)
        onStatus("Access point stopped. Tap Restart access point to start it again.")
    }

    private fun onLocalHotspotFailed(reason: Int) {
        if (!lohsPublicRequested) {
            val wifi = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifi != null) {
                startPublicLocalHotspot(wifi)
                return
            }
        }
        lohsStartRequested = false
        lohsPublicRequested = false
        onEndpoint(null)
        onApDetails(null, null)
        onStatus(
            "Could not start an access point (${localHotspotErrorDescription(reason)}). " +
                "Turn Wi-Fi ON and Location ON (Android 12 and below), turn the " +
                "phone hotspot/tethering OFF, then tap Restart access point.",
        )
    }

    private fun stopLocalHotspot() {
        val reservation = lohsReservation
        lohsReservation = null
        lohsStartRequested = false
        lohsPublicRequested = false
        runCatching { reservation?.close() }
    }

    private fun bindProxyForHotspot(ssid: String, attempt: Int) {
        if (lohsReservation == null) return
        val address = findApAddress()
        if (address == null) {
            if (attempt < ADDRESS_RETRY_MAX_ATTEMPTS) {
                handler.postDelayed(
                    { bindProxyForHotspot(ssid, attempt + 1) },
                    ADDRESS_RETRY_MS,
                )
            } else {
                onStatus("Hotspot \"$ssid\" is on, but its local address is not available yet.")
            }
            return
        }
        if (startProxyOn(address)) {
            onStatus(
                "Hotspot \"$ssid\" is live at ${address.hostAddress}. Join it from " +
                    "the TV's Wi-Fi settings, then set its proxy (see below).",
            )
        }
    }

    private fun localHotspotErrorDescription(reason: Int): String = when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "no usable Wi-Fi channel"
        WifiManager.LocalOnlyHotspotCallback.ERROR_GENERIC -> "generic error"
        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
            "another Wi-Fi mode (tethering/hotspot) is active"

        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
            "tethering is disallowed"

        else -> "error $reason"
    }

    private fun stopProxy() {
        proxyServer?.close()
        proxyServer = null
    }

    private fun findApAddress(): Inet4Address? {
        // Prefer p2p* (Wi-Fi Direct group owner), then SoftAP (ap*/softap*)
        // from the local-hotspot fallback, then wlan*.
        val prefixes = listOf("p2p", "ap", "softap", "wlan")
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp }
            for (prefix in prefixes) {
                interfaces
                    .filter { it.name.startsWith(prefix, ignoreCase = true) }
                    .flatMap { it.inetAddresses.toList() }
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    ?.let { return it }
            }
            null
        } catch (error: SocketException) {
            onStatus("Could not inspect Wi-Fi interfaces: ${error.message ?: "system error"}")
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

        /** Stable WPA2 passphrase shown before the group details are available. */
        const val PASSPHRASE = "sifi-tv-2026"

        /** SoftAP name used by the local-hotspot fallback when honored. */
        const val HOTSPOT_SSID = "Sifi"

        private const val GROUP_STAGE_NAMED_2GHZ = 0
        private const val GROUP_STAGE_NAMED_AUTO = 1
        private const val GROUP_STAGE_DEFAULT = 2

        private const val GROUP_RETRY_MS = 600L
        private const val GROUP_INFO_MAX_ATTEMPTS = 12
        private const val GROUP_INFO_RETRY_MS = 750L
        private const val ADDRESS_RETRY_MAX_ATTEMPTS = 10
        private const val ADDRESS_RETRY_MS = 600L
    }
}
