package id.rmdroid.app.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream

object ScreenCaptureManager {

    private val captureMutex = Mutex()

    @Volatile
    private var mediaProjection: MediaProjection? = null

    private var callbackThread: HandlerThread? = null
    private var callbackHandler: Handler? = null

    val isReady: Boolean
        get() = mediaProjection != null

    fun setProjection(context: Context, resultCode: Int, data: Intent) {
        release()
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, data) ?: return

        val thread = HandlerThread("rmdroid-screen-capture").apply { start() }
        val handler = Handler(thread.looper)
        callbackThread = thread
        callbackHandler = handler

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mediaProjection = null
            }
        }, handler)

        mediaProjection = projection
    }

    fun release() {
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        callbackThread?.quitSafely()
        callbackThread = null
        callbackHandler = null
    }

    suspend fun capture(context: Context, quality: Int, maxWidth: Int): JSONObject =
        captureMutex.withLock {
            val projection = mediaProjection
                ?: throw IllegalStateException(
                    "Izin MediaProjection belum aktif. Buka aplikasi rmdroid dan tap tombol Screenshot untuk memberi izin."
                )

            val metrics = context.resources.displayMetrics
            val width = metrics.widthPixels.coerceAtLeast(1)
            val height = metrics.heightPixels.coerceAtLeast(1)
            val densityDpi = metrics.densityDpi

            val handler = callbackHandler
                ?: throw IllegalStateException("Screen capture handler unavailable")

            val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            val deferred = CompletableDeferred<Bitmap?>()

            imageReader.setOnImageAvailableListener({ reader ->
                val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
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
                    deferred.complete(cropped)
                } catch (e: Exception) {
                    deferred.complete(null)
                } finally {
                    image.close()
                }
            }, handler)

            val virtualDisplay = projection.createVirtualDisplay(
                "rmdroid-capture",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.surface,
                null,
                handler
            )

            try {
                val bitmap = withTimeoutOrNull(5000L) { deferred.await() }
                    ?: throw IllegalStateException("Timeout capturing screen frame")

                val safeMaxW = maxWidth.coerceIn(240, 2160)
                val scaled = if (bitmap.width > safeMaxW) {
                    val targetH = (bitmap.height.toFloat() * safeMaxW / bitmap.width).toInt().coerceAtLeast(1)
                    val out = Bitmap.createScaledBitmap(bitmap, safeMaxW, targetH, true)
                    bitmap.recycle()
                    out
                } else {
                    bitmap
                }

                val baos = ByteArrayOutputStream()
                val safeQuality = quality.coerceIn(20, 100)
                scaled.compress(Bitmap.CompressFormat.JPEG, safeQuality, baos)
                val outW = scaled.width
                val outH = scaled.height
                scaled.recycle()

                val base64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                JSONObject().apply {
                    put("mimeType", "image/jpeg")
                    put("width", outW)
                    put("height", outH)
                    put("imageBase64", base64)
                }
            } finally {
                virtualDisplay.release()
                imageReader.setOnImageAvailableListener(null, null)
                imageReader.close()
            }
        }
}
