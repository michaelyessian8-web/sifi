package com.sifirepeater

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.Display
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import kotlin.math.min

object CastServiceContract {
    const val ACTION_START = "com.sifirepeater.action.START_CAST"
    const val ACTION_STOP = "com.sifirepeater.action.STOP_CAST"
    const val ACTION_STATUS = "com.sifirepeater.action.CAST_STATUS"
    const val EXTRA_RESULT_CODE = "result_code"
    const val EXTRA_RESULT_DATA = "result_data"
    const val EXTRA_AUDIO_ENABLED = "audio_enabled"
    const val EXTRA_STATUS = "status"
    const val EXTRA_ACTIVE = "active"
}

/** Small in-process snapshot so a recreated activity can restore cast state. */
object CastRuntimeState {
    @Volatile
    var active: Boolean = false
    @Volatile
    var status: String = "Screen cast is idle."
}

class ScreenCastService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var notificationManager: NotificationManager? = null
    private var projection: MediaProjection? = null
    private var encoder: ScreenVideoEncoder? = null
    private var audioCapture: PlaybackAudioCapture? = null
    private var castServer: CastServer? = null
    private var active = false
    private var lastStatus = "Screen cast is starting…"
    private var currentCaptureSize: CaptureSize? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var displayManager: DisplayManager? = null
    private var displayListenerRegistered = false

    private val restartEncoderRunnable = Runnable { restartVideoEncoder() }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !active) return
            mainHandler.removeCallbacks(restartEncoderRunnable)
            mainHandler.postDelayed(restartEncoderRunnable, DISPLAY_CHANGE_DEBOUNCE_MS)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post { handleProjectionStoppedBySystem() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this, "phone")
        notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Screen cast",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps Sifi screen casting active"
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            CastServiceContract.ACTION_STOP -> {
                stopCasting("Screen cast stopped.", stopService = true)
            }
            CastServiceContract.ACTION_START -> {
                if (!promoteToForeground()) {
                    fail("Android refused the screen-cast foreground service; cast not started.")
                    return START_NOT_STICKY
                }
                startCasting(intent)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    /** Removing the task must not tear down an active cast. */
    override fun onTaskRemoved(rootIntent: Intent?) = Unit

    private fun handleProjectionStoppedBySystem() {
        if (!active) return
        cleanup()
        updateStatus(
            "Android ended screen capture. Start screen cast again when ready, " +
                "or press Stop screen cast.",
            broadcast = true,
        )
        // Deliberately keep the foreground service alive. The user, not a
        // lifecycle or display event, decides when it stops.
    }

    private fun startCasting(intent: Intent) {
        if (active) {
            updateStatus("Screen cast is already running.", broadcast = true)
            return
        }
        active = true
        val resultCode = intent.getIntExtra(CastServiceContract.EXTRA_RESULT_CODE, 0)
        @Suppress("DEPRECATION")
        val resultData = intent.getParcelableExtra(CastServiceContract.EXTRA_RESULT_DATA) as? Intent
        if (resultData == null) {
            fail("Screen capture permission data is missing.")
            return
        }
        // The cast listener binds all interfaces, so casting can start even
        // before the access-point interface has an address; the TV reaches
        // the phone as soon as it joins the group/hotspot. The AP address is
        // still looked up for the status display.
        val displayAddress = findP2pAddress()

        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        val mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)
        if (mediaProjection == null) {
            fail("Android did not grant screen capture permission.")
            return
        }
        projection = mediaProjection
        mediaProjection.registerCallback(projectionCallback, mainHandler)

        val server = CastServer(
            onStatus = { message -> mainHandler.post { updateStatus(message, broadcast = true) } },
            onReceiverCount = { count ->
                mainHandler.post {
                    if (active) {
                        if (count > 0) {
                            updateStatus("Receiver connected. Streaming screen capture.", true)
                        } else {
                            updateStatus("Screen cast is live. Waiting for a receiver.", true)
                        }
                    }
                }
            },
            onError = { error ->
                mainHandler.post {
                    if (active) updateStatus("Cast transport error: ${error.readableMessage()}", true)
                }
            },
        )
        castServer = server
        try {
            server.start()
        } catch (error: Exception) {
            fail("Could not open the cast port: ${error.readableMessage()}")
            return
        }

        if (!startVideoEncoder(mediaProjection, captureSize())) {
            fail("Could not start screen encoding.")
            return
        }
        registerDisplayListener()
        acquireWakeLock()
        startAudioIfAvailable(mediaProjection)
        updateStatus(
            if (displayAddress != null) {
                "Screen cast is live at ${displayAddress.hostAddress}:$SIFI_CAST_PORT. " +
                    "Waiting for a receiver."
            } else {
                "Screen cast is live on all interfaces. Waiting for a receiver; " +
                    "start the repeater access point so the TV can join."
            },
            broadcast = true,
        )
    }

    private fun startVideoEncoder(
        mediaProjection: MediaProjection,
        size: CaptureSize,
    ): Boolean {
        val videoEncoder = ScreenVideoEncoder(
            projection = mediaProjection,
            width = size.width,
            height = size.height,
            densityDpi = size.densityDpi,
            onConfig = { config -> castServer?.publishVideoConfig(config) },
            onFrame = { data, ptsUs, keyFrame ->
                castServer?.publishVideoFrame(data, ptsUs, keyFrame)
            },
            onError = { error ->
                mainHandler.post {
                    if (active) {
                        updateStatus("Video encoder stopped: ${error.readableMessage()}", true)
                    }
                }
            },
        )
        return try {
            videoEncoder.start()
            encoder = videoEncoder
            currentCaptureSize = size
            true
        } catch (error: Exception) {
            runCatching { videoEncoder.close() }
            updateStatus(
                "Could not start screen encoding: ${error.readableMessage()}",
                broadcast = true,
            )
            false
        }
    }

    private fun restartVideoEncoder() {
        if (!active) return
        val mediaProjection = projection ?: return
        val newSize = captureSize()
        if (newSize == currentCaptureSize) return
        updateStatus("Screen size changed; reconfiguring video…", broadcast = true)
        runCatching { encoder?.close() }
        encoder = null
        if (!startVideoEncoder(mediaProjection, newSize)) {
            // Keep the service and transport alive so the user can start the
            // cast again without the app closing itself.
            updateStatus(
                "Video could not be reconfigured after the screen changed. " +
                    "Stop and restart screen cast when ready.",
                broadcast = true,
            )
        }
    }

    private fun startAudioIfAvailable(mediaProjection: MediaProjection) {
        if (Build.VERSION.SDK_INT < 29) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateStatus(
                "Screen cast is live without audio; grant microphone permission and restart " +
                    "the cast to capture playback audio.",
                true,
            )
            return
        }
        val capture = PlaybackAudioCapture(
            projection = mediaProjection,
            onConfig = { config -> castServer?.publishAudioConfig(config) },
            onFrame = { data, ptsUs -> castServer?.publishAudioFrame(data, ptsUs) },
            onError = { error ->
                mainHandler.post {
                    if (active) {
                        updateStatus(
                            "Playback audio stopped: ${error.readableMessage()}. Video continues.",
                            true,
                        )
                    }
                }
            },
        )
        try {
            capture.start()
            audioCapture = capture
        } catch (error: Exception) {
            capture.close()
            updateStatus(
                "Screen cast is live without audio: ${error.readableMessage()}",
                broadcast = true,
            )
        }
    }

    private fun stopCasting(message: String, stopService: Boolean) {
        val wasActive = active
        cleanup()
        if (wasActive) {
            updateStatus(message, broadcast = true)
        }
        CastRuntimeState.active = false
        CastRuntimeState.status = message
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (stopService) stopSelf()
    }

    private fun fail(message: String) {
        cleanup()
        updateStatus(message, broadcast = true)
        CastRuntimeState.active = false
        CastRuntimeState.status = message
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup() {
        active = false
        mainHandler.removeCallbacks(restartEncoderRunnable)
        unregisterDisplayListener()
        releaseWakeLock()
        runCatching { encoder?.close() }
        encoder = null
        currentCaptureSize = null
        runCatching { audioCapture?.close() }
        audioCapture = null
        runCatching { castServer?.close() }
        castServer = null
        runCatching { projection?.unregisterCallback(projectionCallback) }
        runCatching { projection?.stop() }
        projection = null
    }

    private fun updateStatus(message: String, broadcast: Boolean) {
        lastStatus = message
        CastRuntimeState.active = active
        CastRuntimeState.status = message
        notificationManager?.let { manager ->
            runCatching { manager.notify(NOTIFICATION_ID, buildNotification(message)) }
        }
        if (broadcast) {
            sendBroadcast(
                Intent(CastServiceContract.ACTION_STATUS)
                    .setPackage(packageName)
                    .putExtra(CastServiceContract.EXTRA_STATUS, message)
                    .putExtra(CastServiceContract.EXTRA_ACTIVE, active),
            )
        }
    }

    /**
     * Returns false instead of crashing the process when Android refuses
     * the foreground promotion (e.g. a SecurityException for the
     * mediaProjection type); the caller then fails the cast cleanly.
     */
    private fun promoteToForeground(): Boolean {
        val notification = buildNotification(lastStatus)
        return runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                // Playback audio is captured through MediaProjection, which is
                // covered by the mediaProjection foreground-service type. The
                // microphone type is for microphone access, not playback capture.
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.isSuccess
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
            .setContentTitle("Sifi screen cast")
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentIntent(pendingIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    private fun registerDisplayListener() {
        if (displayListenerRegistered) return
        displayManager = getSystemService(DisplayManager::class.java)
        runCatching { displayManager?.registerDisplayListener(displayListener, mainHandler) }
        displayListenerRegistered = true
    }

    private fun unregisterDisplayListener() {
        if (!displayListenerRegistered) return
        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        displayListenerRegistered = false
        displayManager = null
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Sifi:ScreenCast",
        ).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.release() }
        wakeLock = null
    }

    private fun captureSize(): CaptureSize {
        val metrics = DisplayMetrics()
        val displayManager = getSystemService(DisplayManager::class.java)
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        display?.getRealMetrics(metrics)
        val fallback = resources.displayMetrics
        val sourceWidth = metrics.widthPixels.takeIf { it > 0 } ?: fallback.widthPixels
        val sourceHeight = metrics.heightPixels.takeIf { it > 0 } ?: fallback.heightPixels
        val scale = min(
            1f,
            min(
                MAX_CAPTURE_WIDTH.toFloat() / sourceWidth.coerceAtLeast(1),
                MAX_CAPTURE_HEIGHT.toFloat() / sourceHeight.coerceAtLeast(1),
            ),
        )
        val width = ((sourceWidth * scale).toInt() / 2 * 2).coerceAtLeast(2)
        val height = ((sourceHeight * scale).toInt() / 2 * 2).coerceAtLeast(2)
        val densityDpi = metrics.densityDpi.takeIf { it > 0 } ?: fallback.densityDpi
        return CaptureSize(width, height, densityDpi)
    }

    private fun findP2pAddress(): Inet4Address? {
        // Prefer the Wi-Fi Direct (p2p*) interface, then a SoftAP (ap*/softap*)
        // interface used by the local-hotspot fallback, then wlan*.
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
        } catch (_: SocketException) {
            null
        }
    }

    private fun Exception.readableMessage(): String =
        message?.takeIf(String::isNotBlank) ?: "unknown error"

    private data class CaptureSize(
        val width: Int,
        val height: Int,
        val densityDpi: Int,
    )

    companion object {
        private const val CHANNEL_ID = "sifi_screen_cast"
        private const val NOTIFICATION_ID = 51
        private const val MAX_CAPTURE_WIDTH = 1_920
        private const val MAX_CAPTURE_HEIGHT = 1_080
        private const val DISPLAY_CHANGE_DEBOUNCE_MS = 750L
    }
}
