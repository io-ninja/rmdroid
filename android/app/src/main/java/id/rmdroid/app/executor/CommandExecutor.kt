package id.rmdroid.app.executor

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.os.PowerManager
import androidx.core.content.ContextCompat
import id.rmdroid.app.approval.ApprovalManager
import id.rmdroid.app.data.ActionLogStore
import id.rmdroid.app.data.PreferencesStore
import id.rmdroid.app.protocol.ActionPolicy
import id.rmdroid.app.protocol.ApprovalDecision
import id.rmdroid.app.protocol.IncomingCommand
import id.rmdroid.app.service.RmdroidAccessibilityService
import id.rmdroid.app.service.RmdroidNotificationListener
import id.rmdroid.app.service.ScreenCaptureManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class CommandExecutionOutcome(
    val status: String,
    val approval: String,
    val result: JSONObject? = null,
    val error: String? = null
)

class CommandExecutor(
    private val context: Context,
    private val prefs: PreferencesStore
) {

    suspend fun handle(cmd: IncomingCommand): CommandExecutionOutcome {
        if (prefs.killSwitchActive) {
            ActionLogStore.record(cmd.id, cmd.action, "BLOCKED", "Kill switch aktif")
            return CommandExecutionOutcome(
                status = "blocked",
                approval = "blocked",
                error = "Emergency kill switch active on phone"
            )
        }

        val needsApproval = ActionPolicy.requiresApproval(cmd.action)
        val approvalLabel = if (needsApproval) {
            when (val decision = ApprovalManager.requestApproval(
                context = context,
                commandId = cmd.id,
                action = cmd.action,
                params = cmd.params,
                timeoutMs = cmd.approvalTimeoutMs
            )) {
                ApprovalDecision.APPROVED -> "approved"
                ApprovalDecision.DENIED -> {
                    ActionLogStore.record(
                        cmd.id,
                        cmd.action,
                        "DENIED",
                        ActionPolicy.summarizeParams(cmd.action, cmd.params)
                    )
                    return CommandExecutionOutcome(
                        status = "denied",
                        approval = decision.wireValue,
                        error = "User tapped Tolak on phone"
                    )
                }
                ApprovalDecision.TIMEOUT -> {
                    ActionLogStore.record(cmd.id, cmd.action, "TIMEOUT", "Otomatis ditolak (timeout)")
                    return CommandExecutionOutcome(
                        status = "timeout",
                        approval = decision.wireValue,
                        error = "Approval timed out on phone (default deny)"
                    )
                }
                ApprovalDecision.CANCELLED -> {
                    ActionLogStore.record(cmd.id, cmd.action, "CANCELLED", "Dibatalkan")
                    return CommandExecutionOutcome(
                        status = "cancelled",
                        approval = decision.wireValue,
                        error = "Approval cancelled"
                    )
                }
            }
        } else {
            "not_required"
        }

        return try {
            val result = executeAction(cmd.action, cmd.params)
            ActionLogStore.record(
                cmd.id,
                cmd.action,
                if (needsApproval) "APPROVED" else "AUTO_OK",
                ActionPolicy.summarizeParams(cmd.action, cmd.params)
            )
            CommandExecutionOutcome(
                status = "ok",
                approval = approvalLabel,
                result = result
            )
        } catch (e: Exception) {
            val msg = e.message ?: "Execution failed"
            ActionLogStore.record(cmd.id, cmd.action, "ERROR", msg)
            CommandExecutionOutcome(
                status = "error",
                approval = approvalLabel,
                error = msg
            )
        }
    }

    private suspend fun executeAction(action: String, params: JSONObject): JSONObject =
        withContext(Dispatchers.IO) {
            when (action) {
                "phone_status" -> readPhoneStatus()
                "phone_notifications" -> readNotifications(params)
                "phone_files" -> handleFiles(params)
                "phone_location" -> readLocation(params)
                "phone_screenshot" -> ScreenCaptureManager.capture(
                    context = context,
                    quality = params.optInt("quality", 75),
                    maxWidth = params.optInt("maxWidth", 1080)
                )
                "phone_ui_tree" -> {
                    val svc = requireAccessibility()
                    svc.dumpUiTree(
                        maxDepth = params.optInt("maxDepth", 12),
                        includeInvisible = params.optBoolean("includeInvisible", false)
                    )
                }
                "phone_tap" -> {
                    val svc = requireAccessibility()
                    val x = params.optDouble("x", -1.0).toFloat()
                    val y = params.optDouble("y", -1.0).toFloat()
                    if (x < 0f || y < 0f) throw IllegalArgumentException("Invalid coordinates")
                    val dur = params.optLong("durationMs", 80L)
                    val ok = svc.performTap(x, y, dur)
                    JSONObject().apply {
                        put("tapped", ok)
                        put("x", x.toDouble())
                        put("y", y.toDouble())
                        put("durationMs", dur)
                    }
                }
                "phone_swipe" -> {
                    val svc = requireAccessibility()
                    val x1 = params.optDouble("x1", 0.0).toFloat()
                    val y1 = params.optDouble("y1", 0.0).toFloat()
                    val x2 = params.optDouble("x2", 0.0).toFloat()
                    val y2 = params.optDouble("y2", 0.0).toFloat()
                    val dur = params.optLong("durationMs", 300L)
                    val ok = svc.performSwipe(x1, y1, x2, y2, dur)
                    JSONObject().apply {
                        put("swiped", ok)
                        put("durationMs", dur)
                    }
                }
                "phone_type" -> {
                    val svc = requireAccessibility()
                    val text = params.optString("text", "")
                    if (text.isEmpty()) throw IllegalArgumentException("text cannot be empty")
                    svc.performTypeText(text, params.optBoolean("clearFirst", false))
                }
                "phone_open_app" -> openApp(params)
                else -> throw IllegalArgumentException("Unsupported action: $action")
            }
        }

    fun buildCapabilitiesJson(): JSONObject = JSONObject().apply {
        put("accessibility", RmdroidAccessibilityService.isReady)
        put("accessibilityScreenshot", ScreenCaptureManager.isAccessibilityScreenshotReady)
        put("screenshot", ScreenCaptureManager.isReady)
        put("notificationListener", RmdroidNotificationListener.isConnected)
        put("mediaProjection", ScreenCaptureManager.isMediaProjectionReady)
        put("location", hasLocationPermission())
        put("storage", hasStoragePermission())
    }

    private fun readPhoneStatus(): JSONObject {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val networkType = when {
            caps == null -> "NONE"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            else -> "OTHER"
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

        return JSONObject().apply {
            put("batteryPercent", pct)
            put("isCharging", isCharging)
            put("temperatureC", tempTenths / 10.0)
            put("networkType", networkType)
            put("screenInteractive", pm.isInteractive)
            put("deviceLocked", km.isKeyguardLocked)
            put("model", Build.MODEL)
            put("manufacturer", Build.MANUFACTURER)
            put("androidVersion", Build.VERSION.RELEASE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("permissions", buildCapabilitiesJson())
        }
    }

    private fun readNotifications(params: JSONObject): JSONObject {
        val listener = RmdroidNotificationListener.instance
            ?: throw IllegalStateException("NotificationListenerService belum diaktifkan di Pengaturan Android")
        val limit = params.optInt("limit", 20).coerceIn(1, 100)
        val pkg = params.optString("packageName", "").takeIf { it.isNotBlank() }
        return listener.snapshot(limit, pkg)
    }

    private fun handleFiles(params: JSONObject): JSONObject {
        if (!hasStoragePermission()) {
            throw IllegalStateException("Izin akses penyimpanan belum diberikan")
        }
        val baseDir = Environment.getExternalStorageDirectory().canonicalFile
        val rawPath = params.optString("path", "/sdcard").trim()
        val normalized = when {
            rawPath.isEmpty() || rawPath == "/sdcard" || rawPath == "/" -> baseDir
            rawPath.startsWith("/sdcard/") -> File(baseDir, rawPath.removePrefix("/sdcard/"))
            rawPath.startsWith(baseDir.path) -> File(rawPath)
            rawPath.startsWith("/") -> throw SecurityException("Akses di luar /sdcard diblokir")
            else -> File(baseDir, rawPath)
        }.canonicalFile

        if (normalized != baseDir && !normalized.path.startsWith(baseDir.path + File.separator)) {
            throw SecurityException("Path traversal di luar /sdcard diblokir")
        }

        val op = params.optString("operation", "list")
        if (!normalized.exists()) {
            throw IllegalArgumentException("Path tidak ditemukan: ${normalized.path}")
        }

        return when (op) {
            "stat" -> JSONObject().apply {
                put("path", normalized.path)
                put("isDirectory", normalized.isDirectory)
                put("size", normalized.length())
                put("lastModified", normalized.lastModified())
                put("canRead", normalized.canRead())
            }
            "list" -> {
                if (!normalized.isDirectory) {
                    throw IllegalArgumentException("Path bukan direktori: ${normalized.path}")
                }
                val children = normalized.listFiles()?.sortedBy { it.name.lowercase() }?.take(200).orEmpty()
                JSONObject().apply {
                    put("path", normalized.path)
                    put("count", children.size)
                    put("entries", JSONArray().apply {
                        children.forEach { f ->
                            put(JSONObject().apply {
                                put("name", f.name)
                                put("isDirectory", f.isDirectory)
                                put("size", if (f.isDirectory) 0L else f.length())
                                put("lastModified", f.lastModified())
                            })
                        }
                    })
                }
            }
            "read" -> {
                if (!normalized.isFile) {
                    throw IllegalArgumentException("Path bukan file: ${normalized.path}")
                }
                val maxBytes = params.optInt("maxBytes", 32768).coerceIn(1, 131072)
                val bytes = normalized.inputStream().use { input ->
                    val buf = ByteArray(maxBytes)
                    val n = input.read(buf)
                    if (n <= 0) ByteArray(0) else buf.copyOf(n)
                }
                JSONObject().apply {
                    put("path", normalized.path)
                    put("size", normalized.length())
                    put("bytesRead", bytes.size)
                    put("truncated", normalized.length() > bytes.size)
                    put("content", String(bytes, Charsets.UTF_8))
                }
            }
            else -> throw IllegalArgumentException("Unsupported file operation: $op")
        }
    }

    @Suppress("MissingPermission")
    private suspend fun readLocation(params: JSONObject): JSONObject {
        if (!hasLocationPermission()) {
            throw IllegalStateException("Izin lokasi belum diberikan")
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val highAccuracy = params.optBoolean("highAccuracy", false)
        val provider = when {
            highAccuracy && lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            else -> LocationManager.PASSIVE_PROVIDER
        }

        var location: Location? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val signal = CancellationSignal()
            val deferred = CompletableDeferred<Location?>()
            runCatching {
                lm.getCurrentLocation(provider, signal, context.mainExecutor) { loc ->
                    deferred.complete(loc)
                }
            }.onFailure { deferred.complete(null) }
            location = withTimeoutOrNull(8000L) { deferred.await() }
            if (location == null) signal.cancel()
        }

        if (location == null) {
            val candidates = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            ).mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
            location = candidates.maxByOrNull { it.time }
        }

        if (location == null) {
            throw IllegalStateException("Lokasi tidak tersedia (pastikan GPS/Lokasi HP aktif)")
        }

        return JSONObject().apply {
            put("latitude", location.latitude)
            put("longitude", location.longitude)
            put("accuracyMeters", location.accuracy.toDouble())
            put("altitude", location.altitude)
            put("provider", location.provider ?: provider)
            put("timestamp", location.time)
        }
    }

    private fun openApp(params: JSONObject): JSONObject {
        val pm = context.packageManager
        val requestedPkg = params.optString("packageName", "").trim()
        val requestedName = params.optString("appName", "").trim()

        val resolvedPkg = if (requestedPkg.isNotEmpty()) {
            requestedPkg
        } else if (requestedName.isNotEmpty()) {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = pm.queryIntentActivities(mainIntent, 0)
            val exact = activities.firstOrNull {
                it.loadLabel(pm).toString().equals(requestedName, ignoreCase = true)
            }
            val partial = exact ?: activities.firstOrNull {
                it.loadLabel(pm).toString().contains(requestedName, ignoreCase = true)
            }
            partial?.activityInfo?.packageName
                ?: throw IllegalArgumentException("Aplikasi tidak ditemukan: $requestedName")
        } else {
            throw IllegalArgumentException("packageName atau appName harus diisi")
        }

        val launchIntent = pm.getLaunchIntentForPackage(resolvedPkg)
            ?: throw IllegalArgumentException("Tidak bisa membuka paket: $resolvedPkg")
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)

        return JSONObject().apply {
            put("launched", true)
            put("packageName", resolvedPkg)
        }
    }

    private fun requireAccessibility(): RmdroidAccessibilityService =
        RmdroidAccessibilityService.instance
            ?: throw IllegalStateException("AccessibilityService rmdroid belum aktif di Pengaturan Android")

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED || coarse == PackageManager.PERMISSION_GRANTED
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }
}
