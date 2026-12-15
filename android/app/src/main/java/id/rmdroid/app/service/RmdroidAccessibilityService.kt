package id.rmdroid.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

class RmdroidAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand queries only; no continuous telemetry scraping
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun dumpUiTree(maxDepth: Int, includeInvisible: Boolean): JSONObject {
        val root = rootInActiveWindow
            ?: throw IllegalStateException("Active window root not available")

        val pkg = root.packageName?.toString().orEmpty()
        val tree = serializeNode(root, 0, maxDepth.coerceIn(1, 25), includeInvisible)
        return JSONObject().apply {
            put("packageName", pkg)
            put("root", tree ?: JSONObject.NULL)
        }
    }

    private fun serializeNode(
        node: AccessibilityNodeInfo?,
        depth: Int,
        maxDepth: Int,
        includeInvisible: Boolean
    ): JSONObject? {
        if (node == null || depth > maxDepth) return null
        if (!includeInvisible && !node.isVisibleToUser) return null

        val rect = Rect()
        node.getBoundsInScreen(rect)

        val obj = JSONObject().apply {
            put("className", node.className?.toString().orEmpty())
            val text = node.text?.toString()
            if (!text.isNullOrEmpty()) put("text", text)
            val desc = node.contentDescription?.toString()
            if (!desc.isNullOrEmpty()) put("contentDescription", desc)
            val viewId = node.viewIdResourceName
            if (!viewId.isNullOrEmpty()) put("resourceId", viewId)
            put("clickable", node.isClickable)
            put("editable", node.isEditable)
            put("focused", node.isFocused)
            put("enabled", node.isEnabled)
            put("bounds", JSONArray().apply {
                put(rect.left)
                put(rect.top)
                put(rect.right)
                put(rect.bottom)
            })
        }

        if (depth < maxDepth && node.childCount > 0) {
            val children = JSONArray()
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val childJson = serializeNode(child, depth + 1, maxDepth, includeInvisible)
                if (childJson != null) children.put(childJson)
            }
            if (children.length() > 0) {
                obj.put("children", children)
            }
        }
        return obj
    }

    suspend fun performTap(x: Float, y: Float, durationMs: Long): Boolean {
        val safeDur = durationMs.coerceIn(20L, 3000L)
        val path = Path().apply {
            moveTo(x.coerceAtLeast(0f), y.coerceAtLeast(0f))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDur)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture, safeDur + 3000L)
    }

    suspend fun performSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long
    ): Boolean {
        val safeDur = durationMs.coerceIn(50L, 5000L)
        val path = Path().apply {
            moveTo(x1.coerceAtLeast(0f), y1.coerceAtLeast(0f))
            lineTo(x2.coerceAtLeast(0f), y2.coerceAtLeast(0f))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDur)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture, safeDur + 3000L)
    }

    fun performTypeText(text: String, clearFirst: Boolean): JSONObject {
        val root = rootInActiveWindow
            ?: throw IllegalStateException("Active window root not available")

        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: throw IllegalStateException("No focused or editable text field found")

        val finalText = if (clearFirst) {
            text
        } else {
            val existing = target.text?.toString().orEmpty()
            existing + text
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return JSONObject().apply {
            put("typed", ok)
            put("length", text.length)
            put("resourceId", target.viewIdResourceName.orEmpty())
        }
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditable(child)
            if (found != null) return found
        }
        return null
    }

    private suspend fun dispatchGestureAwait(
        gesture: GestureDescription,
        timeoutMs: Long
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    deferred.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    deferred.complete(false)
                }
            },
            null
        )
        if (!dispatched) return false
        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
    }

    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun captureScreenshotBitmap(timeoutMs: Long = 5000L): Bitmap {
        val firstAttempt = takeScreenshotOnce(timeoutMs)
        val finalAttempt = if (
            firstAttempt is ScreenshotAttempt.Error &&
            firstAttempt.errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
        ) {
            delay(1100L)
            takeScreenshotOnce(timeoutMs)
        } else {
            firstAttempt
        }

        return when (finalAttempt) {
            is ScreenshotAttempt.Success -> finalAttempt.bitmap
            is ScreenshotAttempt.Error -> throw IllegalStateException(finalAttempt.message)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun takeScreenshotOnce(timeoutMs: Long): ScreenshotAttempt {
        val deferred = CompletableDeferred<ScreenshotAttempt>()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                Dispatchers.IO.asExecutor(),
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hardwareBuffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        var hwBitmap: Bitmap? = null
                        try {
                            hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                            if (hwBitmap == null) {
                                deferred.complete(
                                    ScreenshotAttempt.Error(
                                        -1,
                                        "Accessibility screenshot gagal: HardwareBuffer tidak dapat dikonversi ke Bitmap"
                                    )
                                )
                                return
                            }
                            val softwareBitmap: Bitmap? = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            if (softwareBitmap == null) {
                                deferred.complete(
                                    ScreenshotAttempt.Error(
                                        -1,
                                        "Accessibility screenshot gagal: Bitmap ARGB_8888 tidak dapat dibuat"
                                    )
                                )
                                return
                            }
                            if (!deferred.complete(ScreenshotAttempt.Success(softwareBitmap))) {
                                softwareBitmap.recycle()
                            }
                        } catch (t: Throwable) {
                            deferred.complete(
                                ScreenshotAttempt.Error(
                                    -1,
                                    "Accessibility screenshot gagal saat memproses gambar: ${t.message ?: t.javaClass.simpleName}"
                                )
                            )
                        } finally {
                            runCatching { hwBitmap?.recycle() }
                            runCatching { hardwareBuffer.close() }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        deferred.complete(
                            ScreenshotAttempt.Error(errorCode, formatTakeScreenshotError(errorCode))
                        )
                    }
                }
            )
        } catch (t: Throwable) {
            return ScreenshotAttempt.Error(
                -1,
                "AccessibilityService.takeScreenshot gagal dipanggil: ${t.message ?: t.javaClass.simpleName}"
            )
        }

        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (result == null) {
            deferred.cancel()
            return ScreenshotAttempt.Error(
                -1,
                "Timeout saat mengambil screenshot via AccessibilityService"
            )
        }
        return result
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun formatTakeScreenshotError(errorCode: Int): String = when (errorCode) {
        ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR ->
            "AccessibilityService.takeScreenshot error internal (code=$errorCode)"
        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
            "AccessibilityService belum memiliki izin takeScreenshot (code=$errorCode). Nonaktifkan lalu aktifkan ulang layanan Accessibility rmdroid setelah update."
        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
            "Interval pengambilan screenshot Accessibility terlalu cepat (code=$errorCode)"
        ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY ->
            "Display default tidak valid untuk screenshot Accessibility (code=$errorCode)"
        5 ->
            "Window aktif tidak valid untuk screenshot Accessibility (code=$errorCode)"
        6 ->
            "Layar saat ini dilindungi FLAG_SECURE sehingga screenshot diblokir sistem (code=$errorCode)"
        else ->
            "AccessibilityService.takeScreenshot gagal (code=$errorCode)"
    }

    private sealed class ScreenshotAttempt {
        data class Success(val bitmap: Bitmap) : ScreenshotAttempt()
        data class Error(val errorCode: Int, val message: String) : ScreenshotAttempt()
    }

    companion object {
        @Volatile
        var instance: RmdroidAccessibilityService? = null
            private set

        val isReady: Boolean
            get() = instance != null
    }
}
