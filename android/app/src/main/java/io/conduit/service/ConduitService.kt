package io.conduit.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import io.conduit.features.FeatureHub
import io.conduit.logging.ConduitLog
import io.conduit.network.ConduitNode
import io.conduit.runtime.ConduitRuntime
import io.conduit.storage.AppStore
import io.conduit.storage.IdentityStorageException
import io.conduit.ui.MainActivity

/**
 * Long-running foreground service that owns the ConduitNode, keeps discovery + the encrypted
 * session alive, and routes packets into the feature hub.
 */
class ConduitService : Service() {
    private val log = ConduitLog.tag("Service")
    private lateinit var node: ConduitNode
    private lateinit var hub: FeatureHub
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }
        try {
            node = ConduitNode(AppStore(this))
        } catch (e: IdentityStorageException) {
            ConduitRuntime.lastEvent.value = e.message.orEmpty()
            stopSelf()
            return
        }
        acquireMulticastLock()

        hub = FeatureHub(applicationContext, node)

        node.onDevicesChanged = { ConduitRuntime.refreshDevices() }
        node.onPeerConnected = { peer ->
            ConduitRuntime.lastEvent.value = "Connected: ${peer.name}"
            hub.pushStatus()
        }
        node.onPeerDisconnected = { peer ->
            ConduitRuntime.lastEvent.value = "Disconnected: ${peer.name}"
        }
        node.onPairingRequest = ConduitRuntime::requestPairing

        ConduitRuntime.node = node
        ConduitRuntime.files = hub.files
        try {
            node.start()
        } catch (e: java.io.IOException) {
            log.w("Could not start networking (errorType=${e.javaClass.simpleName})")
            ConduitRuntime.lastEvent.value = "Could not start Conduit networking"
            stopSelf()
            return
        }
        hub.start()

        instance = this
        log.i("Conduit service started")
    }

    /**
     * Adds/removes the camera foreground-service type on the running service. Android 14+ blocks
     * camera access from a plain dataSync foreground service (openCamera fails with
     * ERROR_CAMERA_DISABLED / "camera error 3"), so the webcam feature promotes the service to
     * include the camera type only while it is actively streaming, then drops it again. The base
     * service still starts as dataSync so it never needs the camera permission just to run.
     */
    fun setCameraActive(active: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val type = if (active) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        try {
            startForeground(NOTIF_ID, buildNotification(), type)
            log.i("Foreground camera type ${if (active) "enabled" else "disabled"}")
        } catch (e: Exception) {
            log.e(e, "Could not update foreground service type for camera")
        }
    }

    /**
     * Adds/removes the mediaProjection foreground-service type while mirroring the screen. Android
     * 14+ requires the FGS to include the mediaProjection type *before* MediaProjectionManager
     * hands over the projection, so the screen feature promotes the service only while streaming.
     */
    fun setMediaProjectionActive(active: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val type = if (active) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        try {
            startForeground(NOTIF_ID, buildNotification(), type)
            log.i("Foreground mediaProjection type ${if (active) "enabled" else "disabled"}")
        } catch (e: Exception) {
            log.e(e, "Could not update foreground service type for mediaProjection")
        }
    }

    /** Called by ScreenCaptureActivity once the user answers the screen-capture consent dialog. */
    fun onScreenCaptureResult(prompt: String, resultCode: Int, data: Intent?) {
        hub.screen.onPermissionResult(prompt, resultCode, data)
    }

    fun isScreenCapturePending(prompt: String) = hub.screen.isPending(prompt)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        if (::node.isInitialized) START_STICKY else START_NOT_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        instance = null
        if (::node.isInitialized) node.stop()
        if (::hub.isInitialized) hub.stop()
        ConduitRuntime.node = null
        ConduitRuntime.files = null
        ConduitRuntime.refreshDevices()
        multicastLock?.let { if (it.isHeld) it.release() }
        log.i("Conduit service stopped")
        super.onDestroy()
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("conduit").apply {
                setReferenceCounted(true)
                acquire()
            }
            log.d("Multicast lock acquired")
        } catch (e: Exception) {
            log.w(e, "Could not acquire multicast lock")
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Conduit", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Keeps your phone and PC connected"
                },
            )
        }
        val pending = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Conduit")
            .setContentText("Connected to your ecosystem")
            .setSmallIcon(io.conduit.R.drawable.ic_stat_conduit)
            .setLargeIcon(appIconBitmap()) // the real (colored) app icon, shown on the notification card
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    /** Renders the launcher (adaptive) icon into a bitmap so it can be a notification large icon. */
    private fun appIconBitmap(): android.graphics.Bitmap? = try {
        val d = packageManager.getApplicationIcon(packageName)
        val size = 192
        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        d.setBounds(0, 0, size, size)
        d.draw(canvas)
        bmp
    } catch (e: Exception) {
        log.w(e, "Could not render app icon for notification")
        null
    }

    companion object {
        private const val CHANNEL_ID = "conduit_service"
        private const val NOTIF_ID = 1001

        /** The running service, so features (e.g. the webcam) can adjust its foreground type. */
        @Volatile
        var instance: ConduitService? = null
            private set

        fun start(context: Context) {
            val intent = Intent(context, ConduitService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
