package com.example.gtooverlay

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.DisplayMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

object ScreenCapture {
    private var projection: MediaProjection? = null
    private val mutex = Mutex()

    fun init(context: Context, resultCode: Int, data: Intent) {
        val mpm = context.getSystemService(MediaProjectionManager::class.java)!!
        val p = mpm.getMediaProjection(resultCode, data) ?: return
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { projection = null }
        }, Handler(Looper.getMainLooper()))
        projection = p
    }

    fun isReady() = projection != null

    suspend fun grab(): Bitmap = mutex.withLock {
        withTimeout(3_000) { grabInternal() }
    }

    private suspend fun grabInternal(): Bitmap = withContext(Dispatchers.IO) {
        val p = projection ?: throw IllegalStateException("Screen capture not authorized")
        val dm: DisplayMetrics = android.content.res.Resources.getSystem().displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels

        suspendCancellableCoroutine<Bitmap> { cont ->
            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            var vd: VirtualDisplay? = null
            val done = AtomicBoolean(false)

            vd = p.createVirtualDisplay(
                "gto-grab", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, Handler(Looper.getMainLooper())
            )

            reader.setOnImageAvailableListener({ r ->
                if (!done.compareAndSet(false, true)) return@setOnImageAvailableListener
                val img = r.acquireLatestImage()
                try {
                    if (img == null) {
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("No frame"))
                        return@setOnImageAvailableListener
                    }
                    val plane = img.planes[0]
                    val rowPadding = plane.rowStride - plane.pixelStride * w
                    val bmp = Bitmap.createBitmap(
                        w + rowPadding / plane.pixelStride, h, Bitmap.Config.ARGB_8888
                    )
                    bmp.copyPixelsFromBuffer(plane.buffer)
                    val cropped = Bitmap.createBitmap(bmp, 0, 0, w, h)
                    if (cont.isActive) cont.resume(cropped)
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resumeWithException(t)
                } finally {
                    img?.close()
                    reader.close()
                    vd?.release()
                }
            }, Handler(Looper.getMainLooper()))

            cont.invokeOnCancellation {
                reader.close()
                vd?.release()
            }
        }
    }
}

fun Bitmap.toJpegBase64(maxDim: Int = 1280, quality: Int = 72): String {
    val scale = min(1f, maxDim.toFloat() / max(width, height))
    val scaled = if (scale < 1f)
        Bitmap.createScaledBitmap(this, (width * scale).toInt(), (height * scale).toInt(), true)
    else this
    val bos = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, quality, bos)
    return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
}
