package com.example.gtooverlay

import android.content.Context

/**
 * Which frame source a GO tap uses.
 *
 * Persisted in SharedPreferences so the choice survives a restart, and read on
 * every capture rather than cached, so flipping the toggle takes effect on the
 * very next tap.
 */
enum class CaptureSource {
    /** MediaProjection screenshot of the screen. The default. */
    SCREEN,

    /** The phone's rear camera, pointed at another device's table. */
    BACK_CAMERA
}

/**
 * Capture-source preference.
 *
 * File `capture_prefs`, key `source`. Kept separate from [ApiKeyStore] so clearing
 * the API key never resets the capture mode.
 */
object CaptureSettings {
    private const val PREFS = "capture_prefs"
    private const val KEY_SOURCE = "source"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The stored source, defaulting to [CaptureSource.SCREEN]. */
    fun source(ctx: Context): CaptureSource {
        val raw = prefs(ctx).getString(KEY_SOURCE, null) ?: return CaptureSource.SCREEN
        return runCatching { CaptureSource.valueOf(raw) }.getOrDefault(CaptureSource.SCREEN)
    }

    fun setSource(ctx: Context, source: CaptureSource) {
        prefs(ctx).edit().putString(KEY_SOURCE, source.name).apply()
    }

    /** True when the back camera is the selected source. */
    fun useBackCamera(ctx: Context): Boolean = source(ctx) == CaptureSource.BACK_CAMERA
}
