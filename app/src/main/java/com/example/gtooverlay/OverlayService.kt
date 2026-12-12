package com.example.gtooverlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * Draw-over-apps overlay using the standard WindowManager + TYPE_APPLICATION_OVERLAY
 * window type (API 26+). The panel is draggable and its content is data-driven:
 * call [OverlayService.show] / [OverlayService.update] with whatever text the app's
 * logic produces (equity, advice, parsed cards, ...).
 *
 * Requires android.permission.SYSTEM_ALERT_WINDOW, granted by the user through
 * Settings.ACTION_MANAGE_OVERLAY_PERMISSION (see [canDrawOverlays] / [requestIntent]).
 */
class OverlayService : Service() {

    private var wm: WindowManager? = null
    private var root: View? = null
    private var titleView: TextView? = null
    private var bodyView: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (root == null) attach()
        intent?.getStringExtra(EXTRA_TEXT)?.let { update(it) }
        intent?.getStringExtra(EXTRA_TITLE)?.let { setTitle(it) }
        return START_STICKY
    }

    private fun attach() {
        val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = manager

        val view = LayoutInflater.from(this).inflate(R.layout.overlay_panel, null)
        // minSdk is 26, so TYPE_APPLICATION_OVERLAY is always available.
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 160
        }

        titleView = view.findViewById(R.id.overlay_title)
        bodyView = view.findViewById(R.id.overlay_body)
        view.findViewById<View>(R.id.overlay_close).setOnClickListener { stopSelf() }

        view.setOnTouchListener(DragListener(lp, manager))

        manager.addView(view, lp)
        root = view
    }

    /** Drag the panel around the screen; a tap without movement is passed through. */
    private inner class DragListener(
        private val lp: WindowManager.LayoutParams,
        private val manager: WindowManager
    ) : View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var touchX = 0f
        private var touchY = 0f

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x
                    startY = lp.y
                    touchX = event.rawX
                    touchY = event.rawY
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (event.rawX - touchX).toInt()
                    lp.y = startY + (event.rawY - touchY).toInt()
                    root?.let { manager.updateViewLayout(it, lp) }
                    return true
                }
            }
            return false
        }
    }

    fun setTitle(text: String) {
        titleView?.text = text
    }

    fun update(text: String) {
        bodyView?.text = text
        bodyView?.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
    }

    override fun onDestroy() {
        root?.let { v ->
            runCatching { wm?.removeView(v) }
        }
        root = null
        wm = null
        instance = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TEXT = "overlay_text"
        const val EXTRA_TITLE = "overlay_title"

        @Volatile
        private var instance: OverlayService? = null

        /** True when the user has granted the draw-over-apps permission. */
        fun canDrawOverlays(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) Settings.canDrawOverlays(context)
            else true

        /** The documented settings intent for granting the permission. */
        fun requestIntent(context: Context): Intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            android.net.Uri.parse("package:${context.packageName}")
        )

        /** Start (or reuse) the overlay service. No-op if the permission is missing. */
        fun show(context: Context, text: String? = null, title: String? = null) {
            if (!canDrawOverlays(context)) return
            val i = Intent(context, OverlayService::class.java)
            text?.let { i.putExtra(EXTRA_TEXT, it) }
            title?.let { i.putExtra(EXTRA_TITLE, it) }
            context.startService(i)
        }

        fun hide(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }

        /** Push new content into a running overlay. Safe to call from any thread. */
        fun update(text: String) {
            instance?.update(text)
        }

        fun isShowing(): Boolean = instance != null
    }
}
