package com.example.gtooverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Camera frame source, used instead of [ScreenCapture] when the "Use back camera"
 * setting is on.
 *
 * The use case is pointing the phone's rear lens at a table shown on another
 * device, so the frames are analysed exactly like a screenshot: [grab] returns a
 * [Bitmap] and [CoachViewModel] hands it to the same Gemini vision call. Nothing
 * downstream knows or cares which source produced the frame.
 *
 * ## Lifecycle
 *
 * CameraX needs a [LifecycleOwner]. The app is in the background while the user
 * taps GO inside the poker game, so the camera is bound to [CameraService]'s own
 * lifecycle rather than an activity's — an activity-scoped binding would be
 * destroyed the moment the user switched apps, which is the same class of bug as
 * the old activity-scoped projection.
 */
object CameraCapture {

    private const val TAG = "GTO_CAMERA"

    /** Which lens to open. */
    enum class Lens { BACK, FRONT }

    /** Thrown when the camera cannot deliver a frame, with a user-facing [message]. */
    class CameraUnavailableException(message: String) : Exception(message)

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    private var lens: Lens = Lens.BACK

    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var owner: CameraLifecycleOwner? = null

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var latest: Bitmap? = null

    private val frameSeq = MutableStateFlow(0L)
    private val mutex = Mutex()

    /** A minimal [LifecycleOwner] the service drives; CameraX only needs STARTED. */
    private class CameraLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry

        fun start() {
            registry.currentState = Lifecycle.State.RESUMED
        }

        fun stop() {
            registry.currentState = Lifecycle.State.DESTROYED
        }
    }

    /**
     * Binds the camera and starts delivering frames.
     *
     * @param lens which lens to open.
     * @return true when the camera is running.
     */
    suspend fun start(context: Context, lens: Lens): Boolean = withContext(Dispatchers.Main) {
        if (isRunning && this@CameraCapture.lens == lens) return@withContext true
        stopInternal()

        this@CameraCapture.lens = lens

        val future = ProcessCameraProvider.getInstance(context)
        val p: ProcessCameraProvider? = try {
            withTimeoutOrNull(5_000) {
                kotlinx.coroutines.suspendCancellableCoroutine<ProcessCameraProvider?> { cont ->
                    future.addListener({
                        val value: ProcessCameraProvider? = try {
                            future.get()
                        } catch (t: Throwable) {
                            Log.e(TAG, "provider get failed: ${t.javaClass.simpleName}: ${t.message}", t)
                            null
                        }
                        if (cont.isActive) cont.resume(value)
                    }, ContextCompat.getMainExecutor(context))
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "camera provider failed: ${t.javaClass.simpleName}: ${t.message}", t)
            null
        }

        if (p == null) {
            Log.e(TAG, "ProcessCameraProvider unavailable")
            return@withContext false
        }

        val selector = when (lens) {
            Lens.BACK -> CameraSelector.DEFAULT_BACK_CAMERA
            Lens.FRONT -> CameraSelector.DEFAULT_FRONT_CAMERA
        }

        // Fail early with a clear reason rather than binding and getting no frames.
        val hasLens = runCatching { p.hasCamera(selector) }.getOrDefault(false)
        if (!hasLens) {
            Log.e(TAG, "no ${lens.name.lowercase()} camera on this device")
            return@withContext false
        }

        val resolution = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    android.util.Size(1280, 720),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val a = ImageAnalysis.Builder()
            .setResolutionSelector(resolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()

        a.setAnalyzer(executor) { proxy -> onFrame(proxy) }

        val o = CameraLifecycleOwner()
        o.start()

        val bound = try {
            p.unbindAll()
            p.bindToLifecycle(o, selector, a)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "bind failed: ${t.javaClass.simpleName}: ${t.message}", t)
            false
        }

        if (!bound) {
            o.stop()
            runCatching { a.clearAnalyzer() }
            return@withContext false
        }

        provider = p
        analysis = a
        owner = o
        isRunning = true
        Log.d(TAG, "camera running (${lens.name})")
        true
    }

    /** Converts one YUV frame to a rotated [Bitmap] and stores it as the newest frame. */
    private fun onFrame(proxy: ImageProxy) {
        try {
            val bmp = proxy.toBitmap() ?: return
            val deg = proxy.imageInfo.rotationDegrees
            val rotated = if (deg == 0) bmp else {
                val m = Matrix().apply { postRotate(deg.toFloat()) }
                Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true).also {
                    if (it !== bmp) bmp.recycle()
                }
            }
            latest?.recycle()
            latest = rotated
            frameSeq.value = frameSeq.value + 1
        } catch (t: Throwable) {
            Log.e(TAG, "frame convert failed: ${t.javaClass.simpleName}: ${t.message}", t)
        } finally {
            proxy.close()
        }
    }

    /**
     * YUV_420_888 -> JPEG -> Bitmap.
     *
     * Built row by row from the three planes rather than by concatenating their
     * buffers: the U and V planes can be interleaved (NV21-style) or planar
     * depending on the device, and their `pixelStride` is not always 1. Copying
     * whole buffers assumes a layout that only some devices have.
     */
    private fun ImageProxy.toBitmap(): Bitmap? {
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride

        val out = ByteArrayOutputStream(width * height * 3 / 2)
        val row = ByteArray(width)

        // Y plane: one row at a time, honouring rowStride padding.
        for (r in 0 until height) {
            val offset = r * yRowStride
            if (offset + width > yBuf.limit()) break
            yBuf.position(offset)
            yBuf.get(row, 0, width)
            out.write(row, 0, width)
        }

        // Interleaved VU (NV21) rows, sampled at the chroma resolution.
        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val vu = ByteArray(chromaWidth * 2)
        for (r in 0 until chromaHeight) {
            val rowStart = r * uvRowStride
            for (c in 0 until chromaWidth) {
                val idx = rowStart + c * uvPixelStride
                if (idx >= vBuf.limit() || idx >= uBuf.limit()) break
                vu[c * 2] = vBuf.get(idx)
                vu[c * 2 + 1] = uBuf.get(idx)
            }
            out.write(vu, 0, chromaWidth * 2)
        }

        val bytes = out.toByteArray()
        val yuv = YuvImage(bytes, ImageFormat.NV21, width, height, null)
        val jpeg = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, width, height), 85, jpeg)
        val jpegBytes = jpeg.toByteArray()
        return BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
    }

    /**
     * Returns the newest camera frame, waiting briefly for a fresh one.
     *
     * A camera emits continuously, so unlike the screen mirror there is almost
     * always a frame newer than the call.
     */
    suspend fun grab(): Bitmap = mutex.withLock {
        if (!isRunning) {
            throw CameraUnavailableException(
                "Camera is not running \u2014 open GTO Coach and allow camera access"
            )
        }

        val start = frameSeq.value
        withTimeoutOrNull(2_000) { frameSeq.first { it > start } }

        val frame = latest
            ?: throw CameraUnavailableException("No frame from the camera yet \u2014 tap GO again")

        withContext(Dispatchers.Default) { frame.copy(Bitmap.Config.ARGB_8888, false) }
    }

    /** Unbinds the camera. Called by [CameraService.onDestroy]. */
    suspend fun stop() = withContext(Dispatchers.Main) { stopInternal() }

    /**
     * Unbinds the camera synchronously, from any thread.
     *
     * [CameraService.onDestroy] runs on the main thread, so it cannot use [stop]:
     * that hops to `Dispatchers.Main`, which would deadlock against the blocked
     * looper. `unbindAll` is safe to call from any thread.
     */
    fun stopNow() {
        stopInternal()
    }

    private fun stopInternal() {
        runCatching { analysis?.clearAnalyzer() }
        runCatching { provider?.unbindAll() }
        runCatching { owner?.stop() }
        analysis = null
        provider = null
        owner = null
        isRunning = false
        latest?.recycle()
        latest = null
    }
}
