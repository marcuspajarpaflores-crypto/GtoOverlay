package com.example.gtooverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that owns the camera while "Use back camera" is on.
 *
 * CameraX is bound to this service's lifecycle, not an activity's, so the camera
 * keeps running when the user switches to the poker game — the same reason
 * [CaptureService] owns the projection. A camera foreground service is required
 * from Android 11 onward for background camera access.
 */
class CameraService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        val n = notification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIF_ID, n)
        }

        val lens = when (intent?.getStringExtra(EXTRA_LENS)) {
            LENS_FRONT -> CameraCapture.Lens.FRONT
            else -> CameraCapture.Lens.BACK
        }

        scope.launch {
            val ok = CameraCapture.start(this@CameraService, lens)
            if (!ok) {
                Log.e(TAG, "camera failed to start")
                OverlayService.setStatus(
                    "Camera unavailable \u2014 check camera permission, or switch back to screen capture"
                )
                stopSelf()
            }
        }
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)!!
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Camera capture", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun notification(): Notification =
        Notification.Builder(this, CHANNEL)
            .setContentTitle("GTO Coach")
            .setContentText("Camera capture active")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

    override fun onDestroy() {
        // Unbind synchronously: cancelling the scope first would kill the coroutine
        // before it ran, leaving the camera bound to a dead service.
        runCatching { CameraCapture.stopNow() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GTO_CAMERA"
        const val EXTRA_LENS = "lens"
        const val LENS_BACK = "back"
        const val LENS_FRONT = "front"
        private const val CHANNEL = "gto_camera"
        private const val NOTIF_ID = 1002

        /** Starts (or restarts) the camera service for [lens]. */
        fun start(context: Context, lens: String = LENS_BACK) {
            val i = Intent(context, CameraService::class.java).putExtra(EXTRA_LENS, lens)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i)
            else context.startService(i)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CameraService::class.java))
        }
    }
}
