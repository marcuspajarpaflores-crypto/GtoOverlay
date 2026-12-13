package com.example.gtooverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Foreground service that owns the MediaProjection session.
 *
 * The projection lives here, not in [MainActivity], so it survives the user
 * switching to the poker game. Android 14 also requires a running
 * `mediaProjection` foreground service before `getMediaProjection` will return a
 * usable projection, so the order below (startForeground, then init) is required.
 */
class CaptureService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data = intent?.let {
            if (Build.VERSION.SDK_INT >= 33) it.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            else @Suppress("DEPRECATION") it.getParcelableExtra(EXTRA_DATA)
        }
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        createChannel()
        val n = notification()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else
            startForeground(NOTIF_ID, n)

        // Tell the overlay when the system ends the session, so the user gets a
        // reason and a one-tap way back instead of a silent failure.
        ScreenCapture.onEnded = {
            OverlayService.setStatus("Screen capture ended \u2014 tap GO to re-allow it")
        }

        val ok = ScreenCapture.init(this, code, data)
        if (!ok) {
            Log.e(TAG, "projection init failed")
            OverlayService.setStatus("Screen capture could not start \u2014 tap GO to re-allow it")
            stopSelf()
            return START_NOT_STICKY
        }

        // A capture may have been waiting on this session (the GO tap that had to
        // ask for consent). Run it now that frames are available.
        OverlayService.onCaptureReady?.invoke()

        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)!!
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Screen capture", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun notification(): Notification =
        Notification.Builder(this, CHANNEL)
            .setContentTitle("GTO Coach")
            .setContentText("Screen capture active")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

    override fun onDestroy() {
        ScreenCapture.onEnded = null
        ScreenCapture.release()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GTO_CAPTURE"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "gto_capture"
        private const val NOTIF_ID = 1001
    }
}
