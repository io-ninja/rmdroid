package id.rmdroid.app.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream

object ScreenCaptureManager {

    private val captureMutex = Mutex()
    private val stateLock = Any()

    @Volatile
    private var mediaProjection: MediaProjection? = null

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    private var callbackThread: HandlerThread? = null
    private var callbackHandler: Handler? = null

    val isAccessibilityScreenshotSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    val isAccessibilityScreenshotReady: Boolean
        get() = isAccessibilityScreenshotSupported && RmdroidAccessibilityService.isReady

    val isMediaProjectionReady: Boolean
        get() = mediaProjection != null

    val isReady: Boolean
        get() = isAccessibilityScreenshotReady || isMediaProjectionReady

    fun setProjection(context: Context, resultCode: Int, data: Intent) {
        release()
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, data) ?: return

        val thread = HandlerThread("rmdroid-screen-capture").apply { start() }
        val handler = Handler(thread.looper)

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                val displayToRelease: VirtualDisplay?
                synchronized(stateLock) {
                    if (mediaProjection === projection) {
                        displayToRelease = virtualDisplay
                        virtualDisplay = null
                        mediaProjection = null
                    } else {
                        displayToRelease = null
                    }
                }
                runCatching { displayToRelease?.release() }
            }
        }, handler)

        synchronized(stateLock) {
            callbackThread = thread
            callbackHandler = handler
            mediaProjection = projection
            virtualDisplay = null
        }
    }

    fun release() {
        val displayToRelease: VirtualDisplay?
        val projToStop: MediaProjection?
        val threadToQuit: HandlerThread?
        synchronized(stateLock) {
            displayToRelease = virtualDisplay
            virtualDisplay = null
            projToStop = mediaProjection
            mediaProjection = null
            threadToQuit = callbackThread
            callbackThread = null
            callbackHandler = null
        }
        runCatching { displayToRelease?.release() }
        runCatching { projToStop?.stop() }
        runCatching { threadToQuit?.quitSafely() }
    }

    suspend fun capture(context: Context, quality: Int, maxWidth: Int): JSONObject =
        captureMutex.withLock {
            // Brief settle delay so ApprovalActivity finishes dismissing before capturing screen
            delay(300L)

            val captured = captureBitmapWithFallback(context)
            encodeBitmapResult(
                bitmap = captured.bitmap,
                method = captured.method,
                quality = quality,
                maxWidth = maxWidth
            )
        }

    private data class CapturedFrame(
        val bitmap: Bitmap,
        val method: String
    )

    private suspend fun captureBitmapWithFallback(context: Context): CapturedFrame {
        var accessibilityError: Throwable? = null

        // Primary mechanism (API 30+): AccessibilityService.takeScreenshot()
        // Can be invoked repeatedly without Android 14+ single-use MediaProjection token limits.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val accessibilityService = RmdroidAccessibilityService.instance
            if (accessibilityService != null) {
                try {
                    val bitmap = accessibilityService.captureScreenshotBitmap()
                    return CapturedFrame(bitmap = bitmap, method = "accessibility")
                } catch (e: Exception) {
                    accessibilityError = e
                }
            }
        }

        // Fallback mechanism: MediaProjection (API 26-29, or when Accessibility is unavailable/fails)
        if (mediaProjection != null) {
            return try {
                val bitmap = captureWithMediaProjection(context)
                CapturedFrame(bitmap = bitmap, method = "media_projection")
            } catch (mpError: Exception) {
                if (accessibilityError != null) {
                    throw IllegalStateException(
                        "Screenshot Accessibility gagal (${accessibilityError.message}) dan fallback MediaProjection juga gagal (${mpError.message})",
                        mpError
                    )
                }
                throw mpError
            }
        }

        if (accessibilityError != null) {
            throw accessibilityError
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            throw IllegalStateException(
                "Izin screenshot belum aktif. Aktifkan AccessibilityService rmdroid di Pengaturan Android (utama), atau berikan izin MediaProjection sebagai fallback."
            )
        }

        throw IllegalStateException(
            "Izin MediaProjection belum aktif. Buka aplikasi rmdroid dan tap tombol Screenshot untuk memberi izin."
        )
    }

    private suspend fun captureWithMediaProjection(context: Context): Bitmap {
        val (projection, handler) = synchronized(stateLock) {
            mediaProjection to callbackHandler
        }
        if (projection == null) {
            throw IllegalStateException(
                "Izin MediaProjection belum aktif. Buka aplikasi rmdroid dan tap tombol Screenshot untuk memberi izin."
            )
        }
        if (handler == null) {
            throw IllegalStateException("Screen capture handler unavailable")
        }

        val metrics = context.resources.displayMetrics
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val densityDpi = metrics.densityDpi.coerceAtLeast(1)

        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val deferred = CompletableDeferred<Bitmap?>()

        imageReader.setOnImageAvailableListener({ reader ->
            val image = runCatching { reader.acquireLatestImage() }.getOrNull()
                ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width
                val rawBitmap = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                rawBitmap.copyPixelsFromBuffer(buffer)
                val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, width, height)
                if (cropped !== rawBitmap) rawBitmap.recycle()
                if (!deferred.complete(cropped)) {
                    cropped.recycle()
                }
            } catch (_: Exception) {
                deferred.complete(null)
            } finally {
                image.close()
            }
        }, handler)

        var activeDisplay: VirtualDisplay? = null
        try {
            val existingDisplay = synchronized(stateLock) { virtualDisplay }
            activeDisplay = if (existingDisplay != null) {
                existingDisplay.resize(width, height, densityDpi)
                existingDisplay.setSurface(imageReader.surface)
                existingDisplay
            } else {
                val created = projection.createVirtualDisplay(
                    "rmdroid-capture",
                    width,
                    height,
                    densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.surface,
                    null,
                    handler
                ) ?: throw IllegalStateException("Gagal membuat VirtualDisplay MediaProjection")
                synchronized(stateLock) {
                    if (mediaProjection === projection) {
                        virtualDisplay = created
                    } else {
                        runCatching { created.release() }
                        throw IllegalStateException("Sesi MediaProjection telah berhenti")
                    }
                }
                created
            }

            val bitmap = withTimeoutOrNull(5000L) { deferred.await() }
            if (bitmap == null) {
                deferred.cancel()
                throw IllegalStateException("Timeout capturing screen frame via MediaProjection")
            }
            return bitmap
        } catch (se: SecurityException) {
            // Android 14+ rejects expired/re-used MediaProjection tokens
            release()
            throw IllegalStateException(
                "Token MediaProjection sudah kedaluwarsa atau tidak valid di Android 14+. Gunakan AccessibilityService atau minta ulang izin Screenshot di rmdroid. (${se.message})",
                se
            )
        } finally {
            // Keep VirtualDisplay alive and detach surface so subsequent fallback captures reuse it
            runCatching { activeDisplay?.setSurface(null) }
            runCatching { imageReader.setOnImageAvailableListener(null, null) }
            runCatching { imageReader.close() }
        }
    }

    private fun encodeBitmapResult(
        bitmap: Bitmap,
        method: String,
        quality: Int,
        maxWidth: Int
    ): JSONObject {
        val safeMaxW = maxWidth.coerceIn(240, 2160)
        val scaled = if (bitmap.width > safeMaxW) {
            val targetH = (bitmap.height.toFloat() * safeMaxW / bitmap.width).toInt().coerceAtLeast(1)
            val out = Bitmap.createScaledBitmap(bitmap, safeMaxW, targetH, true)
            if (out !== bitmap) bitmap.recycle()
            out
        } else {
            bitmap
        }

        val baos = ByteArrayOutputStream()
        val safeQuality = quality.coerceIn(20, 100)
        val outW = scaled.width
        val outH = scaled.height
        try {
            scaled.compress(Bitmap.CompressFormat.JPEG, safeQuality, baos)
        } finally {
            scaled.recycle()
        }

        val base64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        return JSONObject().apply {
            put("mimeType", "image/jpeg")
            put("width", outW)
            put("height", outH)
            put("method", method)
            put("imageBase64", base64)
        }
    }
}
