package com.sifirepeater.receiver

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

class ReceiverActivity : Activity(), ReceiverPlaybackController.Listener {
    private lateinit var manager: WifiP2pManager
    private lateinit var channel: WifiP2pManager.Channel
    private lateinit var statusView: TextView
    private lateinit var peersLayout: LinearLayout
    private lateinit var scanButton: Button
    private lateinit var streamButton: Button
    private lateinit var stopButton: Button
    private lateinit var proxyView: TextView
    private lateinit var networkButton: Button
    private lateinit var videoView: SurfaceView
    private var registered = false
    private var p2pAvailable = false
    private var surfaceReady = false
    private var groupOwnerHost: String? = null
    private var lastAutoConnectAddress: String? = null
    private var autoScanStarted = false
    private var serviceRequestAdded = false

    private val dnsSdListener = object : WifiP2pManager.DnsSdServiceResponseListener {
        override fun onDnsSdServiceAvailable(
            instanceName: String?,
            registrationType: String?,
            srcDevice: WifiP2pDevice?,
        ) {
            val device = srcDevice ?: return
            val nameMatches = instanceName?.equals(AUTO_CONNECT_NAME, ignoreCase = true) == true ||
                registrationType?.startsWith(SERVICE_TYPE, ignoreCase = true) == true
            if (!nameMatches) return
            autoConnectTo(device)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestPeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> requestConnectionInfo()
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val enabled = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED,
                    ) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    if (!enabled) {
                        stopStream("Wi-Fi Direct is disabled on this device.")
                        groupOwnerHost = null
                    }
                }
            }
        }
    }

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            surfaceReady = true
            if (ReceiverPlaybackController.active) {
                ReceiverPlaybackController.attachSurface(holder.surface)
            } else {
                maybeStartStream()
            }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            if (ReceiverPlaybackController.active) {
                ReceiverPlaybackController.detachSurface(holder.surface)
                statusView.text = "Video hidden; audio continues in the background."
            } else {
                showControls()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this, "receiver")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        ReceiverPlaybackController.addListener(this)
        if (!packageManager.hasSystemFeature("android.hardware.wifi.direct")) {
            statusView.text = "This onn device does not advertise Wi-Fi Direct support."
            return
        }
        val p2pManager = getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (p2pManager == null) {
            statusView.text = "Wi-Fi Direct service is unavailable on this device."
            return
        }
        manager = p2pManager
        channel = manager.initialize(this, mainLooper) {
            statusView.text = "Wi-Fi Direct connection was lost. Reopen this app and scan again."
        }
        p2pAvailable = true
        configureServiceDiscovery()
        if (!hasP2pPermission()) {
            requestPermissions(requiredPermissions(), PERMISSION_REQUEST)
        }
    }

    override fun onResume() {
        super.onResume()
        registerP2pReceiver()
        if (ReceiverPlaybackController.active) {
            startKeepAliveService()
            if (groupOwnerHost == null && p2pAvailable && hasP2pPermission()) {
                requestConnectionInfo()
            } else {
                prepareVideo()
            }
        } else if (p2pAvailable && hasP2pPermission()) {
            requestConnectionInfo()
            if (groupOwnerHost == null && !autoScanStarted) {
                autoScanStarted = true
                discoverPhones()
            }
        }
    }

    override fun onPause() {
        // Deliberately leave playback running. The keep-alive service and the
        // process-scoped controller continue audio while the TV is idle.
        unregisterP2pReceiver()
        super.onPause()
    }

    override fun onDestroy() {
        ReceiverPlaybackController.removeListener(this)
        unregisterP2pReceiver()
        super.onDestroy()
    }

    override fun onPlaybackState(active: Boolean, status: String) {
        runOnUiThread {
            statusView.text = status
            if (active) {
                showVideo()
            } else {
                showControls()
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST) {
            if (hasP2pPermission()) {
                autoScanStarted = true
                discoverPhones()
            } else {
                statusView.text = "Nearby Wi-Fi permission is required to find the phone."
            }
        }
    }

    private fun buildUi() {
        statusView = TextView(this).apply {
            text = "Sifi Receiver\nOpen Sifi Repeater on the phone and start its Wi-Fi Direct group."
            textSize = 22f
            setPadding(24, 24, 24, 24)
        }
        scanButton = Button(this).apply {
            text = "Find Sifi phone"
            setOnClickListener {
                if (hasP2pPermission()) discoverPhones()
                else requestPermissions(requiredPermissions(), PERMISSION_REQUEST)
            }
        }
        streamButton = Button(this).apply {
            text = "Start smart TV stream"
            visibility = View.GONE
            setOnClickListener {
                if (!canAttemptStream()) {
                    statusView.text =
                        "Connect to the phone's DIRECT-Sifi Wi-Fi Direct group or " +
                        "its Sifi hotspot first, then start the stream."
                } else {
                    prepareVideo()
                }
            }
        }
        stopButton = Button(this).apply {
            text = "Stop smart TV stream"
            visibility = View.GONE
            setOnClickListener { stopStream("Stream stopped by user.") }
        }
        proxyView = TextView(this).apply {
            text = "Connect to the phone to see its optional proxy address."
            textSize = 14f
            setPadding(24, 8, 24, 4)
        }
        networkButton = Button(this).apply {
            text = "Open TV network settings"
            visibility = View.GONE
            setOnClickListener { openNetworkSettings() }
        }
        peersLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 24)
        }
        videoView = SurfaceView(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            holder.addCallback(surfaceCallback)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(statusView)
            addView(scanButton)
            addView(streamButton)
            addView(stopButton)
            addView(peersLayout)
            addView(proxyView)
            addView(networkButton)
        }
        val controls = ScrollView(this).apply { addView(content) }
        val root = FrameLayout(this).apply {
            addView(videoView)
            addView(
                controls,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        setContentView(root)
        showControls()
    }

    private fun registerP2pReceiver() {
        if (registered || !p2pAvailable) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(receiver, filter)
        }
        registered = true
    }

    private fun unregisterP2pReceiver() {
        if (!registered) return
        unregisterReceiver(receiver)
        registered = false
    }

    private fun configureServiceDiscovery() {
        if (!p2pAvailable) return
        manager.setDnsSdResponseListeners(channel, dnsSdListener, null)
        addServiceRequest()
    }

    private fun addServiceRequest() {
        if (!hasP2pPermission() || serviceRequestAdded) return
        val request = WifiP2pDnsSdServiceRequest.newInstance(SERVICE_TYPE)
        manager.addServiceRequest(channel, request, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                serviceRequestAdded = true
            }

            override fun onFailure(reason: Int) {
                serviceRequestAdded = false
            }
        })
    }

    private fun discoverPhones() {
        if (!p2pAvailable) {
            statusView.text = "Wi-Fi Direct is unavailable on this device."
            return
        }
        if (ReceiverPlaybackController.active) return
        statusView.text = "Searching for the Sifi phone…"
        addServiceRequest()
        manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                statusView.text = "Searching for the Sifi phone…"
            }

            override fun onFailure(reason: Int) {
                statusView.text = "Could not search for peers (reason $reason)."
            }
        })
        manager.discoverServices(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = Unit

            override fun onFailure(reason: Int) {
                // Peer discovery is still running, so keep the fallback path.
            }
        })
    }

    private fun autoConnectTo(device: WifiP2pDevice) {
        runOnUiThread {
            if (!p2pAvailable || ReceiverPlaybackController.active) return@runOnUiThread
            if (groupOwnerHost != null || device.deviceAddress == lastAutoConnectAddress) {
                return@runOnUiThread
            }
            lastAutoConnectAddress = device.deviceAddress
            statusView.text = "Sifi phone found; connecting automatically…"
            connectTo(device)
        }
    }

    private fun requestPeers() {
        if (!p2pAvailable || !hasP2pPermission() || ReceiverPlaybackController.active) return
        manager.requestPeers(channel) { devices -> showPeers(devices) }
    }

    private fun showPeers(devices: WifiP2pDeviceList) {
        if (ReceiverPlaybackController.active) return
        peersLayout.removeAllViews()
        if (devices.deviceList.isEmpty()) {
            statusView.text = "No nearby Wi-Fi Direct devices found. Keep the phone's repeater running and scan again."
            return
        }
        val sifiDevice = devices.deviceList.firstOrNull {
            it.deviceName?.equals(AUTO_CONNECT_NAME, ignoreCase = true) == true
        } ?: devices.deviceList.firstOrNull {
            it.deviceName?.startsWith("Sifi", ignoreCase = true) == true
        }
        if (groupOwnerHost == null &&
            sifiDevice != null &&
            sifiDevice.deviceAddress != lastAutoConnectAddress
        ) {
            autoConnectTo(sifiDevice)
            return
        }
        if (groupOwnerHost == null &&
            devices.deviceList.size == 1 &&
            devices.deviceList.first().deviceAddress != lastAutoConnectAddress
        ) {
            // The radio may hide the advertised name on some TV models. With a
            // single candidate, connect anyway so the Sifi phone is still usable.
            autoConnectTo(devices.deviceList.first())
            return
        }
        statusView.text = "Choose the Sifi phone from nearby devices."
        devices.deviceList.forEach { device -> addPeerButton(device) }
    }

    private fun addPeerButton(device: WifiP2pDevice) {
        val button = Button(this).apply {
            text = device.deviceName?.takeIf(String::isNotBlank) ?: device.deviceAddress
            setOnClickListener { connectTo(device) }
        }
        peersLayout.addView(button)
    }

    private fun connectTo(device: WifiP2pDevice) {
        if (!hasP2pPermission()) {
            statusView.text = "Nearby Wi-Fi permission is required to connect."
            return
        }
        if (ReceiverPlaybackController.active) return
        statusView.text = "Requesting Wi-Fi Direct connection to ${device.deviceName}…"
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            groupOwnerIntent = 0
        }
        manager.connect(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                statusView.text = "Connection requested; waiting for the phone to accept…"
            }

            override fun onFailure(reason: Int) {
                statusView.text = "Could not connect to phone (reason $reason)."
            }
        })
    }

    private fun requestConnectionInfo() {
        if (!p2pAvailable || !hasP2pPermission()) return
        manager.requestConnectionInfo(channel) { info -> showConnection(info) }
    }

    private fun showConnection(info: WifiP2pInfo) {
        if (!info.groupFormed) {
            val wasInP2pGroup = groupOwnerHost != null
            groupOwnerHost = null
            autoScanStarted = false
            when {
                ReceiverPlaybackController.active && !wasInP2pGroup -> {
                    // Casting over a manually joined Wi-Fi hotspot (no P2P
                    // group exists in that mode). Playback keeps running
                    // until the user stops it.
                    showProxyAddress(dhcpGateway())
                }

                ReceiverPlaybackController.active -> {
                    showProxyAddress(null)
                    stopStream("Not connected to the phone's Wi-Fi Direct group.")
                }

                isWifiConnected() || wifiInterfaceAddresses().isNotEmpty() -> {
                    // The TV joined the phone's hotspot by Wi-Fi settings
                    // instead of Wi-Fi Direct. The receiver can still reach
                    // the phone at the hotspot gateway on Start.
                    showProxyAddress(dhcpGateway())
                    showControls()
                    statusView.text =
                        "Joined a Wi-Fi network. If this is the phone's Sifi " +
                        "hotspot, tap Start smart TV stream; otherwise keep " +
                        "the phone's DIRECT-Sifi group running and scan again."
                }

                else -> {
                    showProxyAddress(null)
                    stopStream("Not connected to the phone's Wi-Fi Direct group.")
                }
            }
            return
        }
        if (info.isGroupOwner) {
            groupOwnerHost = null
            autoScanStarted = false
            showProxyAddress(null)
            stopStream("The TV became the Wi-Fi Direct group owner; restart the connection.")
            return
        }
        val host = info.groupOwnerAddress?.hostAddress
        if (host.isNullOrBlank()) {
            showProxyAddress(null)
            statusView.text = "Connected, but the phone's group address is unavailable."
            return
        }
        groupOwnerHost = host
        showProxyAddress(host)
        if (ReceiverPlaybackController.active) {
            startKeepAliveService()
            if (surfaceReady) prepareVideo()
        } else {
            statusView.text = "Connected to phone at $host. Starting video…"
            prepareVideo()
        }
    }

    private fun prepareVideo() {
        if (!canAttemptStream()) return
        showVideo()
        if (ReceiverPlaybackController.active) {
            val surface = videoView.holder.surface
            if (surfaceReady && surface != null && surface.isValid) {
                ReceiverPlaybackController.attachSurface(surface)
            }
            startKeepAliveService()
        } else if (surfaceReady) {
            maybeStartStream()
        }
    }

    private fun maybeStartStream() {
        if (!surfaceReady || ReceiverPlaybackController.active) return
        if (!canAttemptStream()) return
        val surface = videoView.holder.surface
        if (surface == null || !surface.isValid) return
        val hosts = phoneHostCandidates()
        if (hosts.isEmpty()) return
        ReceiverPlaybackController.start(applicationContext, hosts, surface)
        if (ReceiverPlaybackController.active) {
            startKeepAliveService()
        }
    }

    /**
     * Ordered addresses the phone may have on the network the TV joined:
     * the Wi-Fi Direct group owner first, then the DHCP gateway (the phone
     * in hotspot mode), then the .1 gateway of each of the TV's own Wi-Fi
     * subnets, then the well-known group-owner/hotspot defaults. The cast
     * client tries them in order with retries, so joining either the
     * DIRECT-Sifi group or the Sifi hotspot works.
     */
    private fun phoneHostCandidates(): List<String> {
        val candidates = LinkedHashSet<String>()
        groupOwnerHost?.let(candidates::add)
        dhcpGateway()?.let(candidates::add)
        val locals = wifiInterfaceAddresses()
            .ifEmpty { addressesOf(upInterfaces()) }
        for (address in locals) {
            val bytes = address.address?.copyOf() ?: continue
            if (bytes.size != 4) continue
            bytes[3] = 1
            runCatching { InetAddress.getByAddress(bytes) }
                .getOrNull()?.hostAddress?.let(candidates::add)
        }
        candidates.add("192.168.49.1")
        candidates.add("192.168.43.1")
        return candidates.toList()
    }

    private fun canAttemptStream(): Boolean =
        groupOwnerHost != null || isWifiConnected() || wifiInterfaceAddresses().isNotEmpty()

    private fun isWifiConnected(): Boolean {
        val connectivity =
            getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    @Suppress("DEPRECATION")
    private fun dhcpGateway(): String? = runCatching {
        if (Build.VERSION.SDK_INT >= 31) {
            val connectivity =
                getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val server = connectivity?.activeNetwork?.let { network ->
                connectivity.getLinkProperties(network)?.dhcpServerAddress
            }
            if (server is Inet4Address) {
                server.hostAddress?.let { return it }
            }
        }
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val gateway = wifi?.dhcpInfo?.gateway ?: 0
        if (gateway != 0) formatIpv4(gateway) else null
    }.getOrNull()

    private fun formatIpv4(ip: Int): String =
        "%d.%d.%d.%d".format(ip and 0xFF, (ip shr 8) and 0xFF, (ip shr 16) and 0xFF, (ip shr 24) and 0xFF)

    private fun upInterfaces(): List<NetworkInterface> =
        runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList())
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }

    private fun addressesOf(interfaces: List<NetworkInterface>): List<Inet4Address> =
        interfaces.flatMap { iface ->
            runCatching { iface.inetAddresses.toList() }.getOrDefault(emptyList())
        }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress }

    private fun wifiInterfaceAddresses(): List<Inet4Address> {
        val prefixes = listOf("p2p", "wlan", "ap", "softap")
        return addressesOf(upInterfaces().filter { iface ->
            prefixes.any { iface.name.startsWith(it, ignoreCase = true) }
        })
    }

    private fun showProxyAddress(host: String?) {
        if (host == null) {
            proxyView.text = "Connect to the phone to see its optional proxy address."
            networkButton.visibility = View.GONE
        } else {
            proxyView.text = "Optional proxy for apps that support it:\n" +
                "HTTP: http://$host:8080\n" +
                "SOCKS5: $host:1080\n" +
                "The TV keeps its own internet connection. To use the phone's proxy, " +
                "set it for the direct connection in the TV's network advanced settings."
            networkButton.visibility =
                if (ReceiverPlaybackController.active) View.GONE else View.VISIBLE
        }
    }

    private fun openNetworkSettings() {
        val candidates = listOf(
            Intent(Settings.ACTION_WIFI_SETTINGS),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { startActivity(intent) }.isSuccess) return
        }
        statusView.text = "Could not open the TV's network settings."
    }

    private fun stopStream(message: String) {
        ReceiverPlaybackController.stop(message)
        stopService(Intent(this, ReceiverKeepAliveService::class.java))
        showControls()
        statusView.text = message
    }

    private fun showVideo() {
        scanButton.visibility = View.GONE
        peersLayout.visibility = View.GONE
        streamButton.visibility = View.GONE
        proxyView.visibility = View.GONE
        networkButton.visibility = View.GONE
        stopButton.visibility = View.VISIBLE
        videoView.visibility = View.VISIBLE
    }

    private fun showControls() {
        scanButton.visibility = View.VISIBLE
        peersLayout.visibility = View.VISIBLE
        proxyView.visibility = View.VISIBLE
        videoView.visibility = View.GONE
        stopButton.visibility = View.GONE
        streamButton.visibility =
            if (canAttemptStream()) View.VISIBLE else View.GONE
        networkButton.visibility =
            if (groupOwnerHost == null && dhcpGateway() == null) View.GONE else View.VISIBLE
    }

    private fun startKeepAliveService() {
        if (!ReceiverPlaybackController.active) return
        // Android 14+ requires a connected-device runtime permission for
        // the connectedDevice foreground-service type; without it the
        // service (and process) would be killed with a SecurityException.
        if (Build.VERSION.SDK_INT >= 34 && !hasP2pPermission()) return
        runCatching {
            startForegroundService(
                Intent(this, ReceiverKeepAliveService::class.java)
                    .setAction(ReceiverKeepAliveService.ACTION_START),
            )
        }
    }

    private fun hasP2pPermission(): Boolean =
        requiredPermissions().all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    companion object {
        private const val PERMISSION_REQUEST = 70
        private const val AUTO_CONNECT_NAME = "Sifi Repeater"
        private const val SERVICE_TYPE = "_sifi._tcp"
    }
}
