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
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * The MediaProjection session, owned by [CaptureService] and NOT by any activity.
 *
 * ## Why this is a singleton with a persistent VirtualDisplay
 *
 * The previous version created a fresh [VirtualDisplay] on every grab and released
 * it afterwards. That breaks on Android 14 (API 34): a [MediaProjection] may be
 * used to call `createVirtualDisplay` **only once**. The first capture worked and
 * every later one threw, which is exactly the "GO dies" symptom on device.
 *
 * So the display and its [ImageReader] are created once in [init] and reused for
 * the life of the projection. [grab] only reads the newest frame from the reader.
 *
 * ## Why the state is explicit
 *
 * "Never granted" and "granted but the session ended" are different problems with
 * different fixes, and the old code collapsed both into `projection == null`. The
 * overlay can now say which one happened instead of always telling the user to
 * grant permission again.
 */
object ScreenCapture {

    /** Where the projection session stands. */
    enum class State {
        /** No consent has ever been given in this process. */
        NEVER_GRANTED,

        /** A projection is live and [grab] can return frames. */
        READY,

        /** Consent was given, but the session was stopped (revoked, or the service died). */
        ENDED
    }

    /** Thrown by [grab] when there is no usable frame, with a user-facing [message]. */
    class CaptureUnavailableException(
        message: String,
        val state: State
    ) : Exception(message)

    private const val TAG = "GTO_CAPTURE"

    @Volatile
    var state: State = State.NEVER_GRANTED
        private set

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    private var width = 0
    private var height = 0
    private var densityDpi = 0

    /** Newest decoded frame, replaced by the reader's listener. */
    @Volatile
    private var latest: Bitmap? = null

    /**
     * Guards [latest] against the listener recycling a frame while [grab] is
     * copying it. The listener runs on the main looper and [grab] on a worker, so
     * without this a capture could read a recycled bitmap.
     */
    private val frameLock = Any()

    /** Increments on every frame, so [grab] can wait for one newer than its call. */
    private val frameSeq = MutableStateFlow(0L)

    private val mutex = Mutex()

    /**
     * Called when the system stops the projection (user revokes it, or the
     * foreground service is torn down). [CaptureService] uses it to tell the
     * overlay, so the user sees why capture stopped instead of a silent failure.
     */
    @Volatile
    var onEnded: (() -> Unit)? = null

    /**
     * Creates the projection and its single VirtualDisplay.
     *
     * Must be called from [CaptureService] AFTER `startForeground`, because
     * Android 14 refuses `getMediaProjection` for an app without a running
     * mediaProjection foreground service.
     *
     * @return true when the session is live.
     */
    fun init(context: Context, resultCode: Int, data: Intent): Boolean {
        if (state == State.READY && projection != null) return true

        val mpm = context.getSystemService(MediaProjectionManager::class.java)
            ?: return false

        val p = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            Log.e(TAG, "getMediaProjection failed: ${t.javaClass.simpleName}: ${t.message}", t)
            null
        } ?: run {
            Log.e(TAG, "getMediaProjection returned null (consent token already used?)")
            state = State.ENDED
            return false
        }

        // The callback MUST be registered before createVirtualDisplay on Android 14,
        // otherwise createVirtualDisplay throws SecurityException.
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.w(TAG, "projection stopped by the system")
                releaseInternal()
                state = State.ENDED
                onEnded?.invoke()
            }
        }, Handler(Looper.getMainLooper()))

        val dm: DisplayMetrics = context.resources.displayMetrics
        width = dm.widthPixels
        height = dm.heightPixels
        densityDpi = dm.densityDpi

        val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        val vd = try {
            p.createVirtualDisplay(
                "gto-capture",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                r.surface,
                null,
                Handler(Looper.getMainLooper())
            )
        } catch (t: Throwable) {
            Log.e(TAG, "createVirtualDisplay failed: ${t.javaClass.simpleName}: ${t.message}", t)
            runCatching { r.close() }
            runCatching { p.stop() }
            state = State.ENDED
            return false
        }

        r.setOnImageAvailableListener({ rd ->
            val img = try {
                rd.acquireLatestImage()
            } catch (t: Throwable) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                val plane = img.planes[0]
                val rowPadding = plane.rowStride - plane.pixelStride * width
                val padded = Bitmap.createBitmap(
                    width + rowPadding / plane.pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                padded.copyPixelsFromBuffer(plane.buffer)
                val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
                if (cropped !== padded) padded.recycle()
                synchronized(frameLock) {
                    latest?.recycle()
                    latest = cropped
                }
                frameSeq.value = frameSeq.value + 1
            } catch (t: Throwable) {
                Log.e(TAG, "frame decode failed: ${t.javaClass.simpleName}: ${t.message}", t)
            } finally {
                img.close()
            }
        }, Handler(Looper.getMainLooper()))

        projection = p
        reader = r
        virtualDisplay = vd
        state = State.READY
        Log.d(TAG, "projection ready ${width}x$height @${densityDpi}dpi")
        return true
    }

    fun isReady(): Boolean = state == State.READY && projection != null

    /**
     * Returns the newest frame.
     *
     * Waits briefly for a frame newer than this call (the mirror only emits on
     * change), then falls back to the last frame seen. A static screen therefore
     * still captures, which is the common case for a poker table between hands.
     */
    suspend fun grab(): Bitmap = mutex.withLock {
        if (!isReady()) {
            throw CaptureUnavailableException(
                message = when (state) {
                    State.NEVER_GRANTED ->
                        "Screen capture not set up \u2014 open GTO Coach and allow capture once"
                    State.ENDED ->
                        "Screen capture session ended \u2014 tap GO to re-allow it"
                    State.READY -> "Screen capture not ready"
                },
                state = state
            )
        }

        val start = frameSeq.value
        withTimeoutOrNull(1_200) { frameSeq.first { it > start } }

        // Copy under the lock: the listener may recycle the stored frame at any
        // moment, and a recycled bitmap cannot be copied.
        val copy = synchronized(frameLock) {
            latest?.let { frame ->
                runCatching { frame.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
            }
        } ?: throw CaptureUnavailableException(
            message = "No frame from the screen yet \u2014 tap GO again",
            state = state
        )

        withContext(Dispatchers.Default) { copy }
    }

    /** Tears the session down. Called by [CaptureService.onDestroy]. */
    fun release() {
        releaseInternal()
        if (state == State.READY) state = State.ENDED
    }

    private fun releaseInternal() {
        runCatching { virtualDisplay?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.stop() }
        virtualDisplay = null
        reader = null
        projection = null
        synchronized(frameLock) {
            latest?.recycle()
            latest = null
        }
    }
}

/** Downscales and JPEG-encodes a frame for the Gemini request. */
fun Bitmap.toJpegBase64(maxDim: Int = 1280, quality: Int = 72): String {
    val scale = min(1f, maxDim.toFloat() / max(width, height))
    val scaled = if (scale < 1f)
        Bitmap.createScaledBitmap(this, (width * scale).toInt(), (height * scale).toInt(), true)
    else this
    val bos = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, quality, bos)
    if (scaled !== this) scaled.recycle()
    return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
}
