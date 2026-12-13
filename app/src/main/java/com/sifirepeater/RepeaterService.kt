package com.sifirepeater

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

object RepeaterServiceContract {
    const val ACTION_START = "com.sifirepeater.action.START_REPEATER"
    const val ACTION_STOP = "com.sifirepeater.action.STOP_REPEATER"
    const val ACTION_RESTART = "com.sifirepeater.action.RESTART_AP"
    const val ACTION_DISCOVER = "com.sifirepeater.action.DISCOVER_RECEIVERS"
    const val ACTION_STATUS = "com.sifirepeater.action.REPEATER_STATUS"
    const val EXTRA_STATUS = "status"
    const val EXTRA_RUNNING = "running"
    const val EXTRA_ENDPOINT = "endpoint"
    const val EXTRA_CLIENTS = "clients"
    const val EXTRA_PEERS = "peers"
    const val EXTRA_AP_SSID = "ap_ssid"
    const val EXTRA_AP_PASSWORD = "ap_password"
}

/** In-process snapshot used to restore the UI after an activity recreation. */
object RepeaterRuntimeState {
    @Volatile
    var running: Boolean = false
    @Volatile
    var status: String = "Repeater is idle."
    @Volatile
    var endpoint: String? = null
    @Volatile
    var clients: List<String> = emptyList()
    @Volatile
    var peers: List<String> = emptyList()
    @Volatile
    var apSsid: String? = null
    @Volatile
    var apPassword: String? = null
}

/**
 * Owns the Wi-Fi Direct group and TCP proxy listeners. Keeping this in a
 * foreground service means rotating the screen, opening another app, or
 * removing the task does not tear the repeater down. Only ACTION_STOP does.
 */
class RepeaterService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var controller: WifiDirectController
    private var notificationManager: NotificationManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastStatus = RepeaterRuntimeState.status

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this, "phone")
        notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Sifi repeater",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps the Sifi Wi-Fi Direct repeater running"
                setShowBadge(false)
            },
        )
        controller = WifiDirectController(
            context = this,
            onStatus = { status ->
                mainHandler.post { updateStatus(status) }
            },
            onClients = { clients ->
                mainHandler.post {
                    RepeaterRuntimeState.clients = clients
                    broadcastState()
                }
            },
            onEndpoint = { endpoint ->
                mainHandler.post {
                    RepeaterRuntimeState.endpoint = endpoint
                    broadcastState()
                }
            },
            onPeers = { peers ->
                mainHandler.post {
                    RepeaterRuntimeState.peers = peers
                    broadcastState()
                }
            },
            onApDetails = { ssid, password ->
                mainHandler.post {
                    RepeaterRuntimeState.apSsid = ssid
                    RepeaterRuntimeState.apPassword = password
                    broadcastState()
                }
            },
        )
        controller.register()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            RepeaterServiceContract.ACTION_STOP -> {
                controller.stopGroup()
                stopRepeater()
                return START_NOT_STICKY
            }
            RepeaterServiceContract.ACTION_RESTART -> {
                if (!promoteToForeground()) return START_NOT_STICKY
                if (!RepeaterRuntimeState.running) {
                    startRepeater()
                } else {
                    controller.restartGroup()
                }
            }
            RepeaterServiceContract.ACTION_DISCOVER -> {
                if (!RepeaterRuntimeState.running) {
                    updateStatus("Start the repeater before searching for receivers.")
                } else {
                    controller.discoverReceivers()
                }
            }
            RepeaterServiceContract.ACTION_START, null -> {
                if (!promoteToForeground()) return START_NOT_STICKY
                startRepeater()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (::controller.isInitialized) controller.close()
        releaseWakeLock()
        RepeaterRuntimeState.running = false
        RepeaterRuntimeState.endpoint = null
        RepeaterRuntimeState.apSsid = null
        RepeaterRuntimeState.apPassword = null
        RepeaterRuntimeState.clients = emptyList()
        super.onDestroy()
    }

    /** Swiping the task away must not stop the group or the proxy listeners. */
    override fun onTaskRemoved(rootIntent: Intent?) = Unit

    private fun startRepeater() {
        if (!RepeaterRuntimeState.running) {
            RepeaterRuntimeState.running = true
            acquireWakeLock()
        }
        controller.register()
        controller.startGroup()
    }

    private fun stopRepeater() {
        RepeaterRuntimeState.running = false
        RepeaterRuntimeState.endpoint = null
        RepeaterRuntimeState.apSsid = null
        RepeaterRuntimeState.apPassword = null
        RepeaterRuntimeState.clients = emptyList()
        RepeaterRuntimeState.peers = emptyList()
        updateStatus("Repeater stopped.")
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateStatus(message: String) {
        lastStatus = message
        RepeaterRuntimeState.status = message
        notificationManager?.let { manager ->
            runCatching { manager.notify(NOTIFICATION_ID, buildNotification(message)) }
        }
        broadcastState()
    }

    private fun broadcastState() {
        sendBroadcast(
            Intent(RepeaterServiceContract.ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(RepeaterServiceContract.EXTRA_STATUS, RepeaterRuntimeState.status)
                .putExtra(RepeaterServiceContract.EXTRA_RUNNING, RepeaterRuntimeState.running)
                .putExtra(RepeaterServiceContract.EXTRA_ENDPOINT, RepeaterRuntimeState.endpoint)
                .putExtra(RepeaterServiceContract.EXTRA_AP_SSID, RepeaterRuntimeState.apSsid)
                .putExtra(RepeaterServiceContract.EXTRA_AP_PASSWORD, RepeaterRuntimeState.apPassword)
                .putStringArrayListExtra(
                    RepeaterServiceContract.EXTRA_CLIENTS,
                    ArrayList(RepeaterRuntimeState.clients),
                )
                .putStringArrayListExtra(
                    RepeaterServiceContract.EXTRA_PEERS,
                    ArrayList(RepeaterRuntimeState.peers),
                ),
        )
    }

    /**
     * Returns false (and stops the service) instead of crashing the process
     * when Android refuses the foreground promotion — e.g. a
     * SecurityException for the connectedDevice type on Android 14+.
     */
    private fun promoteToForeground(): Boolean {
        val notification = buildNotification(lastStatus)
        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
        if (promoted.isFailure) {
            updateStatus(
                "Android refused the repeater foreground service " +
                    "(${promoted.exceptionOrNull()?.message ?: "security restriction"}); " +
                    "open Sifi Repeater and tap Start repeater again.",
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return false
        }
        return true
    }

    private fun buildNotification(message: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Sifi repeater")
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentIntent(pendingIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Sifi:Repeater",
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.release() }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "sifi_repeater"
        private const val NOTIFICATION_ID = 50
    }
}
