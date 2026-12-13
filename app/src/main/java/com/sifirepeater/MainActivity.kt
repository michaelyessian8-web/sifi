package com.sifirepeater

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var signalMonitor: WifiSignalMonitor
    private lateinit var statusView: TextView
    private lateinit var clientsView: TextView
    private lateinit var endpointView: TextView
    private lateinit var peersView: TextView
    private lateinit var signalView: TextView
    private lateinit var placementView: TextView
    private lateinit var latencyView: TextView
    private lateinit var castStatusView: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var restartApButton: Button
    private lateinit var findReceiverButton: Button
    private lateinit var placementButton: Button
    private lateinit var latencyButton: Button
    private lateinit var startCastButton: Button
    private lateinit var stopCastButton: Button
    private lateinit var shareApkButton: Button
    private lateinit var shareApkView: TextView
    private val latencyExecutor = Executors.newSingleThreadExecutor()
    private var placementSamples = mutableListOf<Int>()
    private var placementSamplesRemaining = 0
    private var bestPlacementRssi: Int? = null
    private var latestSignalRssi: Int? = null
    private var groupReady = false
    private var castStatusReceiverRegistered = false
    private var repeaterStatusReceiverRegistered = false

    private val castStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getStringExtra(CastServiceContract.EXTRA_STATUS) ?: return
            CastRuntimeState.active =
                intent.getBooleanExtra(CastServiceContract.EXTRA_ACTIVE, false)
            CastRuntimeState.status = status
            castStatusView.text = status
            updateCastButtons()
        }
    }

    private val repeaterStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            RepeaterRuntimeState.running =
                intent.getBooleanExtra(RepeaterServiceContract.EXTRA_RUNNING, false)
            RepeaterRuntimeState.status =
                intent.getStringExtra(RepeaterServiceContract.EXTRA_STATUS)
                    ?: RepeaterRuntimeState.status
            RepeaterRuntimeState.endpoint =
                intent.getStringExtra(RepeaterServiceContract.EXTRA_ENDPOINT)
            RepeaterRuntimeState.clients =
                intent.getStringArrayListExtra(RepeaterServiceContract.EXTRA_CLIENTS).orEmpty()
            RepeaterRuntimeState.peers =
                intent.getStringArrayListExtra(RepeaterServiceContract.EXTRA_PEERS).orEmpty()
            RepeaterRuntimeState.apSsid =
                intent.getStringExtra(RepeaterServiceContract.EXTRA_AP_SSID)
            RepeaterRuntimeState.apPassword =
                intent.getStringExtra(RepeaterServiceContract.EXTRA_AP_PASSWORD)
            applyRepeaterState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this, "phone")
        buildUi()
        signalMonitor = WifiSignalMonitor(this, ::updateSignal)

        startButton.setOnClickListener {
            if (hasRequiredPermissions()) {
                startRepeater()
            } else {
                requestPermissions(requiredPermissions(), PERMISSION_REQUEST)
            }
        }
        stopButton.setOnClickListener {
            if (CastRuntimeState.active) requestCastStop()
            stopRepeater()
        }
        restartApButton.setOnClickListener {
            if (hasRequiredPermissions()) {
                restartAccessPoint()
            } else {
                requestPermissions(requiredPermissions(), PERMISSION_REQUEST)
            }
        }
        findReceiverButton.setOnClickListener { discoverReceivers() }
        placementButton.setOnClickListener { startPlacementMeasurement() }
        latencyButton.setOnClickListener { runLatencyTest() }
        startCastButton.setOnClickListener { beginScreenCast() }
        stopCastButton.setOnClickListener { requestCastStop() }
        shareApkButton.setOnClickListener { shareReceiverApk() }
        castStatusView.text = CastRuntimeState.status
        applyRepeaterState()
        updateCastButtons()
        startRepeaterOnLaunch()
    }

    /**
     * The repeater is the reason this app exists, so start it as soon as the
     * activity opens. The Stop button still stops it; reopening the app starts
     * it again. The user never has to remember the separate Start step.
     */
    private fun startRepeaterOnLaunch() {
        if (RepeaterRuntimeState.running) return
        if (hasRequiredPermissions()) {
            startRepeater()
        } else {
            requestPermissions(requiredPermissions(), PERMISSION_REQUEST)
        }
    }

    override fun onResume() {
        super.onResume()
        registerStatusReceivers()
        castStatusView.text = CastRuntimeState.status
        applyRepeaterState()
        updateCastButtons()
        if (::signalMonitor.isInitialized) signalMonitor.start()
    }

    override fun onPause() {
        unregisterStatusReceivers()
        if (::signalMonitor.isInitialized) signalMonitor.stop()
        if (placementSamplesRemaining > 0) {
            placementSamplesRemaining = 0
            placementSamples.clear()
            placementButton.isEnabled = true
            placementView.text = "Placement measurement paused; measure this spot again when ready."
        }
        super.onPause()
    }

    override fun onDestroy() {
        latencyExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            PERMISSION_REQUEST -> {
                if (hasRequiredPermissions()) {
                    startRepeater()
                } else {
                    statusView.text = "Nearby Wi-Fi permission is required to create the " +
                        "access point. Grant \"Nearby devices\" (Android 13+) or " +
                        "\"Location\" in Settings > Apps > Sifi Repeater > Permissions, " +
                        "then tap Restart access point."
                }
            }
            CAST_PERMISSION_REQUEST -> requestScreenCapture()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != SCREEN_CAPTURE_REQUEST) return
        if (resultCode != RESULT_OK || data == null) {
            castStatusView.text = "Screen capture permission was not granted."
            return
        }
        val intent = Intent(this, ScreenCastService::class.java).apply {
            action = CastServiceContract.ACTION_START
            putExtra(CastServiceContract.EXTRA_RESULT_CODE, resultCode)
            putExtra(CastServiceContract.EXTRA_RESULT_DATA, data)
        }
        val started = runCatching { startForegroundService(intent) }
        castStatusView.text = if (started.isSuccess) {
            "Starting screen cast…"
        } else {
            "Could not start screen cast: ${started.exceptionOrNull()?.message ?: "Android refused"}"
        }
    }

    private fun buildUi() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 28, 24, 24)
        }
        val title = TextView(this).apply {
            text = "Sifi Repeater"
            textSize = 28f
        }
        statusView = TextView(this).apply {
            text = RepeaterRuntimeState.status
            textSize = 16f
            setPadding(0, 20, 0, 16)
        }
        startButton = Button(this).apply { text = "Start repeater" }
        stopButton = Button(this).apply { text = "Stop repeater" }
        restartApButton = Button(this).apply { text = "Restart access point" }
        endpointView = TextView(this).apply {
            text = "Proxy endpoints unavailable"
            textSize = 16f
            setPadding(0, 20, 0, 16)
        }
        clientsView = TextView(this).apply {
            text = "No client devices connected"
            textSize = 16f
            setPadding(0, 12, 0, 16)
        }
        val receiverTitle = TextView(this).apply {
            text = "Screen cast"
            textSize = 20f
            setPadding(0, 20, 0, 8)
        }
        findReceiverButton = Button(this).apply { text = "Find nearby receivers" }
        peersView = TextView(this).apply {
            text = "Receiver discovery has not run."
            textSize = 14f
            setPadding(0, 4, 0, 12)
        }
        castStatusView = TextView(this).apply {
            text = CastRuntimeState.status
            textSize = 16f
            setPadding(0, 8, 0, 8)
        }
        startCastButton = Button(this).apply { text = "Start screen cast" }
        stopCastButton = Button(this).apply { text = "Stop screen cast" }
        shareApkButton = Button(this).apply {
            text = "Share receiver APK (Bluetooth or files)"
        }
        shareApkView = TextView(this).apply {
            text = "Connect the TV to the Wi-Fi Direct network above and open " +
                "http://<phone-ip>:8080/sifi-receiver.apk in a browser or Downloader " +
                "app, or use the public link below from any internet connection:\n" +
                "${ReceiverApkProvider.PUBLIC_PAGE_URL}\n" +
                "The Downloader app can enter that URL directly; numeric Downloader " +
                "codes are registered by its publisher, so use the URL. You can also " +
                "copy the APK over USB. Android TV may require enabling \"Install " +
                "unknown apps\" for the browser, file manager, or Downloads app."
            textSize = 14f
            setPadding(0, 8, 0, 16)
        }
        val castNote = TextView(this).apply {
            text = "Start the Wi-Fi Direct group, connect the Sifi Receiver app on the " +
                "TV, then start the screen cast and approve capture. Playback audio is " +
                "captured through Android for every usage the platform exposes. Apps " +
                "that explicitly opt out may stay silent, DRM video may appear black, " +
                "and audio/video sync is approximate."
            textSize = 14f
            setPadding(0, 8, 0, 16)
        }
        val signalTitle = TextView(this).apply {
            text = "Placement and connection quality"
            textSize = 20f
            setPadding(0, 20, 0, 8)
        }
        signalView = TextView(this).apply {
            text = "Checking phone-to-router Wi-Fi signal…"
            textSize = 16f
        }
        placementButton = Button(this).apply { text = "Measure this spot (10 seconds)" }
        placementView = TextView(this).apply {
            text = "Measure a few candidate locations and compare their averaged signal."
            textSize = 14f
        }
        latencyButton = Button(this).apply { text = "Test internet connection latency" }
        latencyView = TextView(this).apply {
            text = "Not tested"
            textSize = 14f
        }
        val latencyNote = TextView(this).apply {
            text = "The test makes three TCP connection checks to " +
                "connectivitycheck.gstatic.com:443. It measures latency, not streaming " +
                "throughput, and follows the phone's active VPN/network route."
            textSize = 14f
        }
        val note = TextView(this).apply {
            text = "The proxies work without the TV app. Join the Wi-Fi Direct network " +
                "shown above from the TV's Wi-Fi settings, then set its HTTP proxy to " +
                "http://<phone-ip>:8080 or its SOCKS5 proxy to <phone-ip>:1080. " +
                "Wi-Fi Direct network names must start with \"DIRECT-\", so the network " +
                "appears as DIRECT-Sifi. HTTP and SOCKS5 support TCP; this is not " +
                "transparent tethering."
            textSize = 14f
            setPadding(0, 8, 0, 16)
        }
        val placementNote = TextView(this).apply {
            text = "For placement, compare spots that keep a strong router signal while " +
                "remaining close and unobstructed to your client devices. RSSI and link " +
                "speed are estimates; the app cannot read every client's signal or change " +
                "router channels/transmit power."
            textSize = 14f
            setPadding(0, 8, 0, 16)
        }
        listOf(
            title,
            statusView,
            startButton,
            stopButton,
            restartApButton,
            endpointView,
            clientsView,
            receiverTitle,
            findReceiverButton,
            peersView,
            castStatusView,
            startCastButton,
            stopCastButton,
            shareApkButton,
            shareApkView,
            castNote,
            signalTitle,
            signalView,
            placementButton,
            placementView,
            placementNote,
            latencyButton,
            latencyView,
            latencyNote,
            note,
        )
            .forEach(content::addView)
        val scrollView = ScrollView(this).apply { addView(content) }
        setContentView(scrollView)
    }

    private fun startRepeater() {
        val started = runCatching {
            startForegroundService(
                Intent(this, RepeaterService::class.java)
                    .setAction(RepeaterServiceContract.ACTION_START),
            )
        }
        statusView.text = if (started.isSuccess) {
            "Starting repeater…"
        } else {
            "Could not start repeater: ${started.exceptionOrNull()?.message ?: "Android refused"}"
        }
    }

    private fun stopRepeater() {
        startService(
            Intent(this, RepeaterService::class.java)
                .setAction(RepeaterServiceContract.ACTION_STOP),
        )
        RepeaterRuntimeState.running = false
        RepeaterRuntimeState.endpoint = null
        RepeaterRuntimeState.apSsid = null
        RepeaterRuntimeState.apPassword = null
        RepeaterRuntimeState.clients = emptyList()
        RepeaterRuntimeState.peers = emptyList()
        RepeaterRuntimeState.status = "Repeater stopped."
        applyRepeaterState()
    }

    private fun restartAccessPoint() {
        startService(
            Intent(this, RepeaterService::class.java)
                .setAction(RepeaterServiceContract.ACTION_RESTART),
        )
        statusView.text = "Restarting access point…"
    }

    private fun discoverReceivers() {
        if (!RepeaterRuntimeState.running) {
            peersView.text = "Start the repeater before searching for receivers."
            return
        }
        startService(
            Intent(this, RepeaterService::class.java)
                .setAction(RepeaterServiceContract.ACTION_DISCOVER),
        )
    }

    private fun applyRepeaterState() {
        statusView.text = RepeaterRuntimeState.status
        clientsView.text = if (RepeaterRuntimeState.clients.isEmpty()) {
            "No client devices connected"
        } else {
            RepeaterRuntimeState.clients.joinToString(
                prefix = "Connected devices (${RepeaterRuntimeState.clients.size}):\n",
                separator = "\n",
            )
        }
        endpointView.text = buildString {
            val ssid = RepeaterRuntimeState.apSsid
            if (!ssid.isNullOrBlank()) {
                append("Access point: ").append(ssid)
                val password = RepeaterRuntimeState.apPassword
                if (!password.isNullOrBlank()) {
                    append("\nPassword: ").append(password)
                }
                append('\n')
            }
            val endpoint = RepeaterRuntimeState.endpoint
            if (endpoint != null) {
                append("Proxy endpoints\nHTTP CONNECT: http://$endpoint:8080")
                append("\nSOCKS5 TCP: $endpoint:1080")
                append("\nReceiver APK over Wi-Fi: http://$endpoint:8080/sifi-receiver.apk")
            } else if (!ssid.isNullOrBlank()) {
                append("Access point starting… join \"").append(ssid).append("\"")
                append(" from the TV's Wi-Fi settings; proxy address appears here when live.")
            } else {
                append("Proxy endpoints unavailable")
            }
            append("\nTV install page (Downloader app URL): ")
            append(ReceiverApkProvider.PUBLIC_PAGE_URL)
            append("\nDirect APK: ")
            append(ReceiverApkProvider.PUBLIC_APK_URL)
        }
        peersView.text = if (RepeaterRuntimeState.peers.isEmpty()) {
            "No nearby Wi-Fi Direct devices found."
        } else {
            RepeaterRuntimeState.peers.joinToString(
                prefix = "Nearby Wi-Fi Direct devices (${RepeaterRuntimeState.peers.size}):\n",
                separator = "\n",
            )
        }
        groupReady = RepeaterRuntimeState.endpoint != null
        startButton.isEnabled = !RepeaterRuntimeState.running
        stopButton.isEnabled = RepeaterRuntimeState.running
        findReceiverButton.isEnabled = groupReady
        updateCastButtons()
    }

    private fun beginScreenCast() {
        if (!groupReady) {
            castStatusView.text = "Start the Wi-Fi Direct group before casting."
            return
        }
        if (CastRuntimeState.active) {
            castStatusView.text = "Screen casting is already running."
            return
        }
        if (!hasRequiredPermissions()) {
            requestPermissions(requiredPermissions(), PERMISSION_REQUEST)
            return
        }
        if (hasCastPermissions()) {
            requestScreenCapture()
        } else {
            requestPermissions(castPermissions(), CAST_PERMISSION_REQUEST)
        }
    }

    private fun requestScreenCapture() {
        if (!groupReady) {
            castStatusView.text = "Start the Wi-Fi Direct group before casting."
            return
        }
        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(
            projectionManager.createScreenCaptureIntent(),
            SCREEN_CAPTURE_REQUEST,
        )
    }

    private fun requestCastStop() {
        startService(
            Intent(this, ScreenCastService::class.java)
                .setAction(CastServiceContract.ACTION_STOP),
        )
        CastRuntimeState.active = false
        CastRuntimeState.status = "Screen cast stopped."
        castStatusView.text = CastRuntimeState.status
        updateCastButtons()
    }

    private fun shareReceiverApk() {
        val assetNames = assets.list("").orEmpty().toSet()
        if (ReceiverApkProvider.APK_NAME !in assetNames) {
            shareApkView.text = "The receiver APK is not bundled in this build. " +
                "Download sifi-receiver-debug.apk from the GitHub Actions artifact " +
                "and send it with a file-transfer app instead."
            return
        }
        val apk = File(cacheDir, ReceiverApkProvider.APK_NAME)
        val copied = runCatching {
            assets.open(ReceiverApkProvider.APK_NAME).use { input ->
                apk.outputStream().use { output -> input.copyTo(output) }
            }
        }
        if (copied.isFailure) {
            shareApkView.text = "Could not prepare the receiver APK: " +
                (copied.exceptionOrNull()?.message ?: "storage error")
            return
        }
        val uri = ReceiverApkProvider.uriFor(this)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = ReceiverApkProvider.APK_MIME_TYPE
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("Sifi Receiver APK", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            startActivity(Intent.createChooser(send, "Send Sifi Receiver to the TV"))
        }.onFailure { error ->
            shareApkView.text = "No share target is available: " +
                (error.message ?: "choose a file-transfer app")
        }
    }

    private fun updateCastButtons() {
        startCastButton.isEnabled = groupReady && !CastRuntimeState.active
        stopCastButton.isEnabled = CastRuntimeState.active
    }

    private fun registerStatusReceivers() {
        if (!castStatusReceiverRegistered) {
            registerReceiverCompat(castStatusReceiver, CastServiceContract.ACTION_STATUS)
            castStatusReceiverRegistered = true
        }
        if (!repeaterStatusReceiverRegistered) {
            registerReceiverCompat(repeaterStatusReceiver, RepeaterServiceContract.ACTION_STATUS)
            repeaterStatusReceiverRegistered = true
        }
    }

    private fun registerReceiverCompat(receiver: BroadcastReceiver, action: String) {
        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(receiver, filter)
        }
    }

    private fun unregisterStatusReceivers() {
        if (castStatusReceiverRegistered) {
            unregisterReceiver(castStatusReceiver)
            castStatusReceiverRegistered = false
        }
        if (repeaterStatusReceiverRegistered) {
            unregisterReceiver(repeaterStatusReceiver)
            repeaterStatusReceiverRegistered = false
        }
    }

    private fun updateSignal(sample: WifiSignalSample?) {
        latestSignalRssi = sample?.rssiDbm
        if (sample == null) {
            signalView.text = "Router Wi-Fi signal unavailable. Keep Wi-Fi enabled and " +
                "connected to the upstream router; some phones pause that connection " +
                "while using Wi-Fi Direct."
            if (placementSamplesRemaining > 0) {
                placementSamplesRemaining = 0
                placementSamples.clear()
                placementButton.isEnabled = true
                placementView.text = "Could not measure this spot: upstream Wi-Fi signal unavailable."
            }
            return
        }

        val band = when {
            sample.frequencyMhz >= 5_925 -> "6 GHz"
            sample.frequencyMhz >= 4_900 -> "5 GHz"
            sample.frequencyMhz >= 2_400 -> "2.4 GHz"
            else -> "Wi-Fi"
        }
        val speed = sample.linkSpeedMbps.takeIf { it > 0 }
            ?.let { " · link rate ${it} Mbps" }
            .orEmpty()
        signalView.text = "Phone-to-router: ${sample.rssiDbm} dBm (${signalRating(sample.rssiDbm)})" +
            " · $band$speed\n${signalAdvice(sample.rssiDbm)}"

        if (placementSamplesRemaining > 0) {
            placementSamples += sample.rssiDbm
            placementSamplesRemaining--
            if (placementSamplesRemaining == 0) {
                finishPlacementMeasurement()
            } else {
                placementView.text =
                    "Sampling this spot (${PLACEMENT_SAMPLE_COUNT - placementSamplesRemaining}/" +
                        "$PLACEMENT_SAMPLE_COUNT)…"
            }
        }
    }

    private fun startPlacementMeasurement() {
        if (latestSignalRssi == null) {
            placementView.text = "Connect the phone to the upstream router before measuring a spot."
            return
        }
        placementSamples.clear()
        placementSamplesRemaining = PLACEMENT_SAMPLE_COUNT
        placementButton.isEnabled = false
        placementView.text = "Sampling this spot (0/$PLACEMENT_SAMPLE_COUNT)…"
    }

    private fun finishPlacementMeasurement() {
        val measuredRssi = placementSamples.average().toInt()
        val previousBest = bestPlacementRssi
        if (previousBest == null || measuredRssi > previousBest) {
            bestPlacementRssi = measuredRssi
        }
        val best = bestPlacementRssi ?: measuredRssi
        val result = "Spot average: $measuredRssi dBm. " +
            if (measuredRssi == best) "Best measured spot so far." else "Best so far: $best dBm."
        placementView.text = result
        placementButton.isEnabled = true
    }

    private fun runLatencyTest() {
        latencyButton.isEnabled = false
        latencyView.text = "Testing internet connection latency…"
        latencyExecutor.execute {
            val result = runCatching { NetworkLatencyProbe().measureMedianTcpConnectMs() }
            runOnUiThread {
                latencyButton.isEnabled = true
                result.onSuccess { latency ->
                    latencyView.text = "Median TCP connection setup: ${latency} ms. " +
                        latencyAdvice(latency)
                }.onFailure { error ->
                    latencyView.text = "Latency test failed: " +
                        (error.message ?: "internet connection unavailable")
                }
            }
        }
    }

    private fun signalRating(rssi: Int): String = when {
        rssi >= -50 -> "excellent"
        rssi >= -60 -> "very good"
        rssi >= -67 -> "good"
        rssi >= -75 -> "fair"
        else -> "weak"
    }

    private fun signalAdvice(rssi: Int): String = when {
        rssi >= -60 -> "Strong router signal; compare client-side coverage before choosing."
        rssi >= -67 -> "Usable signal; try a more open or slightly closer position."
        rssi >= -75 -> "Weakening signal; move nearer the router or reduce walls/obstructions."
        else -> "Very weak signal; seek line of sight and avoid cabinets, metal, and appliances."
    }

    private fun latencyAdvice(latencyMs: Long): String = when {
        latencyMs < 50 -> "Low connection latency."
        latencyMs < 100 -> "Moderate latency; avoid extra distance and obstructions."
        else -> "High latency; check router signal, VPN route, and network congestion."
    }

    private fun hasRequiredPermissions(): Boolean =
        requiredPermissions().all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun hasCastPermissions(): Boolean =
        castPermissions().all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

    private fun castPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 29) {
            permissions += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
        }
        return permissions.toTypedArray()
    }

    companion object {
        private const val PERMISSION_REQUEST = 41
        private const val CAST_PERMISSION_REQUEST = 42
        private const val SCREEN_CAPTURE_REQUEST = 43
        private const val PLACEMENT_SAMPLE_COUNT = 5
    }
}
