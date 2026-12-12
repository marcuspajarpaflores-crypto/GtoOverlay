package com.example.gtooverlay

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Standard Android accessibility service used to read on-screen text from any app.
 *
 * It is declared in AndroidManifest.xml with
 * android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE", the
 * ACCESSIBILITY_SERVICE intent filter, and the meta-data file
 * res/xml/accessibility_service_config.xml (canRetrieveWindowContent="true",
 * accessibilityEventTypes="typeWindowStateChanged|typeWindowContentChanged").
 *
 * The user enables it from the system accessibility settings; the app only
 * deep-links there (Settings.ACTION_ACCESSIBILITY_SETTINGS).
 */
class ScreenReaderService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> capture()
        }
    }

    override fun onInterrupt() {
        // Nothing to interrupt: we only read the window tree on demand.
    }

    override fun onDestroy() {
        connected = false
        super.onDestroy()
    }

    private fun capture() {
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString().orEmpty()
        val sb = StringBuilder()
        collect(root, sb, 0)
        val text = sb.toString().trim()
        if (text.isNotEmpty()) {
            latestText = text
            latestPackage = pkg
            lastUpdateMs = System.currentTimeMillis()
        }
    }

    private fun collect(node: AccessibilityNodeInfo, out: StringBuilder, depth: Int) {
        if (depth > MAX_DEPTH) return

        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.append(it).append('\n') }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            ?.let { out.append(it).append('\n') }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collect(child, out, depth + 1)
        }
    }

    companion object {
        private const val MAX_DEPTH = 40

        /** True while the system has the service bound (i.e. the user enabled it). */
        @Volatile
        var connected: Boolean = false
            private set

        /** Most recent screen text captured from the active window. */
        @Volatile
        var latestText: String = ""
            private set

        /** Package name of the app the latest text came from. */
        @Volatile
        var latestPackage: String = ""
            private set

        /** System.currentTimeMillis() of the latest capture, 0 if none. */
        @Volatile
        var lastUpdateMs: Long = 0L
            private set

        /**
         * Simple accessor for the rest of the app: the latest captured screen text,
         * or an empty string if the service is off or has not captured anything yet.
         */
        fun latestScreenText(): String = latestText

        fun isEnabled(): Boolean = connected

        fun clear() {
            latestText = ""
            latestPackage = ""
            lastUpdateMs = 0L
        }
    }
}
