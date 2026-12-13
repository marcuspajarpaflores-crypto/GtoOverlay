package com.example.gtooverlay

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Invisible activity that raises the system screen-capture consent dialog.
 *
 * ## Why this exists
 *
 * `createScreenCaptureIntent()` must be launched with `startActivityForResult`,
 * which only an Activity can do. The GO button lives in [OverlayService] and the
 * user is inside the poker game, so the old code relaunched [MainActivity] just to
 * get an Activity — which yanked the user out of their game and, worse, only
 * worked if the activity happened to be alive.
 *
 * This activity is transparent, has no UI, and finishes immediately after the
 * dialog. It can be started from the overlay with `FLAG_ACTIVITY_NEW_TASK`, so the
 * consent flow works with no other activity in the process.
 *
 * It is the EXCEPTION path: once consent is granted the projection lives in
 * [CaptureService] and GO never comes back here.
 */
class ConsentActivity : Activity() {

    private val requestCode = 0x0C0A

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No content view: the system dialog is the only thing the user sees.

        val mpm = getSystemService(MediaProjectionManager::class.java)
        if (mpm == null) {
            Log.e(TAG, "no MediaProjectionManager")
            finish()
            return
        }

        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), requestCode)
        } catch (t: Throwable) {
            Log.e(TAG, "consent launch failed: ${t.javaClass.simpleName}: ${t.message}", t)
            OverlayService.setStatus("Could not open the capture dialog \u2014 try again")
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != this.requestCode) {
            finish()
            return
        }

        if (resultCode == RESULT_OK && data != null) {
            val i = Intent(this, CaptureService::class.java)
                .putExtra(CaptureService.EXTRA_CODE, resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data)
            ContextCompat.startForegroundService(this, i)
        } else {
            // Declined: clear the waiting callback so a later GO tap does not
            // silently resume a capture the user just refused.
            OverlayService.onCaptureReady = null
            OverlayService.setStatus("Screen capture permission denied")
        }
        finish()
    }

    companion object {
        private const val TAG = "GTO_CAPTURE"

        /** Starts the consent flow from any context, including a service. */
        fun launch(context: android.content.Context) {
            val i = Intent(context, ConsentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            runCatching { context.startActivity(i) }
                .onFailure {
                    Log.e(TAG, "could not start ConsentActivity: ${it.message}", it)
                    OverlayService.setStatus("Could not open the capture dialog \u2014 try again")
                }
        }
    }
}
