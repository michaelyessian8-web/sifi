package com.sifirepeater

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var controller: WifiDirectController
    private lateinit var signalMonitor: WifiSignalMonitor
    private lateinit var statusView: TextView
    private lateinit var clientsView: TextView
    private lateinit var endpointView: TextView
    private lateinit var signalView: TextView
    private lateinit var placementView: TextView
    private lateinit var latencyView: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var placementButton: Button
    private lateinit var latencyButton: Button
    private val latencyExecutor = Executors.newSingleThreadExecutor()
    private var placementSamples = mutableListOf<Int>()
    private var placementSamplesRemaining = 0
    private var bestPlacementRssi: Int? = null
    private var latestSignalRssi: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        signalMonitor = WifiSignalMonitor(this, ::updateSignal)
        controller = WifiDirectController(
            context = this,
            onStatus = { status -> runOnUiThread { statusView.text = status } },
            onClients = { clients ->
                runOnUiThread {
                    clientsView.text = if (clients.isEmpty()) {
                        "No client devices connected"
                    } else {
                        clients.joinToString(
                            prefix = "Connected devices (${clients.size}):\n",
                            separator = "\n",
                        )
                    }
                }
            },
            onEndpoint = { address ->
                runOnUiThread {
                    endpointView.text = address?.let {
                        "Proxy endpoints\nHTTP CONNECT: http://$it:8080\nSOCKS5 TCP: $it:1080"
                    } ?: "Proxy endpoints unavailable"
                }
            },
        )

        startButton.setOnClickListener {
            if (hasRequiredPermissions()) {
                controller.createGroup()
            } else {
                requestPermissions(requiredPermissions(), PERMISSION_REQUEST)
            }
        }
        stopButton.setOnClickListener { controller.stopGroup() }
        placementButton.setOnClickListener { startPlacementMeasurement() }
        latencyButton.setOnClickListener { runLatencyTest() }
    }

    override fun onResume() {
        super.onResume()
        if (::controller.isInitialized) controller.register()
        if (::signalMonitor.isInitialized) signalMonitor.start()
    }

    override fun onPause() {
        if (::signalMonitor.isInitialized) signalMonitor.stop()
        if (placementSamplesRemaining > 0) {
            placementSamplesRemaining = 0
            placementSamples.clear()
            placementButton.isEnabled = true
            placementView.text = "Placement measurement paused; measure this spot again when ready."
        }
        if (::controller.isInitialized) controller.unregister()
        super.onPause()
    }

    override fun onDestroy() {
        if (::controller.isInitialized) controller.close()
        latencyExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST) {
            if (hasRequiredPermissions()) {
                controller.createGroup()
            } else {
                statusView.text = "Nearby Wi-Fi permission is required to create a group."
            }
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
            text = "Ready to create a Wi-Fi Direct group"
            textSize = 16f
            setPadding(0, 20, 0, 16)
        }
        startButton = Button(this).apply { text = "Start repeater" }
        stopButton = Button(this).apply { text = "Stop repeater" }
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
            text = "Configure each client app to use one of these proxies. " +
                "HTTP and SOCKS5 support TCP; this is not transparent tethering."
            textSize = 14f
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
            endpointView,
            clientsView,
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

    companion object {
        private const val PERMISSION_REQUEST = 41
        private const val PLACEMENT_SAMPLE_COUNT = 5
    }
}
