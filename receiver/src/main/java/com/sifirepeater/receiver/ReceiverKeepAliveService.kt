package com.sifirepeater.receiver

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

/**
 * Keeps the TV process alive while a cast is playing. The Activity may be
 * destroyed or moved to the background; this service owns only the foreground
 * lifecycle and wake lock, while [ReceiverPlaybackController] owns the stream.
 */
class ReceiverKeepAliveService : Service(), ReceiverPlaybackController.Listener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var notificationManager: NotificationManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var hadActivePlayback = false
    private var shuttingDown = false

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this, "receiver")
        notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Screen cast playback",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps the Sifi Receiver stream active"
                setShowBadge(false)
            },
        )
        ReceiverPlaybackController.addListener(this)
        hadActivePlayback = ReceiverPlaybackController.active
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (shuttingDown) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_STOP -> {
                ReceiverPlaybackController.stop("Stream stopped by user.")
                shutdown()
            }
            ACTION_START, null -> {
                promoteToForeground()
                acquireWakeLock()
                hadActivePlayback = ReceiverPlaybackController.active
                updateNotification(ReceiverPlaybackController.status)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Removing the task must not tear down playback. */
    override fun onTaskRemoved(rootIntent: Intent?) = Unit

    override fun onDestroy() {
        ReceiverPlaybackController.removeListener(this)
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onPlaybackState(active: Boolean, status: String) {
        mainHandler.post {
            if (shuttingDown) return@post
            updateNotification(status)
            if (hadActivePlayback && !active) {
                // The network stream ended on its own. Remove the notification
                // instead of leaving a stale foreground service behind.
                shutdown()
            }
            hadActivePlayback = active
        }
    }

    private fun promoteToForeground() {
        if (shuttingDown) return
        val notification = buildNotification(ReceiverPlaybackController.status)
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
            // Android 14+ refuses the connectedDevice type without a
            // connected-device runtime permission. Shut down cleanly
            // instead of crashing the process with a SecurityException.
            shutdown()
        }
    }

    private fun updateNotification(status: String) {
        notificationManager?.let { manager ->
            runCatching { manager.notify(NOTIFICATION_ID, buildNotification(status)) }
        }
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = Intent(this, ReceiverActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, ReceiverKeepAliveService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Sifi Receiver")
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentIntent(openPendingIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop",
                stopPendingIntent,
            )
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Sifi:ReceiverPlayback",
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.release() }
        wakeLock = null
    }

    private fun shutdown() {
        if (shuttingDown) return
        shuttingDown = true
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        const val ACTION_START = "com.sifirepeater.receiver.action.KEEP_ALIVE"
        const val ACTION_STOP = "com.sifirepeater.receiver.action.STOP_PLAYBACK"
        private const val CHANNEL_ID = "sifi_receiver_playback"
        private const val NOTIFICATION_ID = 71
    }
}
