package id.rmdroid.app.protocol

import org.json.JSONObject

enum class ApprovalDecision(val wireValue: String) {
    APPROVED("approved"),
    DENIED("denied"),
    TIMEOUT("timeout"),
    CANCELLED("cancelled")
}

data class IncomingCommand(
    val id: String,
    val action: String,
    val params: JSONObject,
    val approvalTimeoutMs: Long
)

object ActionPolicy {
    /**
     * Hardcoded Android-side allowlist of commands allowed WITHOUT a popup.
     * The app NEVER trusts the relay to bypass user approval for sensitive actions.
     */
    private val NON_SENSITIVE_ACTIONS = setOf("phone_status")

    fun requiresApproval(action: String): Boolean = !NON_SENSITIVE_ACTIONS.contains(action)

    fun humanLabel(action: String): String = when (action) {
        "phone_status" -> "Baca Status & Baterai"
        "phone_notifications" -> "Baca Notifikasi"
        "phone_files" -> "Akses File HP"
        "phone_location" -> "Baca Lokasi GPS"
        "phone_screenshot" -> "Ambil Screenshot Layar"
        "phone_ui_tree" -> "Baca Pohon UI Layar"
        "phone_tap" -> "Tap Layar"
        "phone_swipe" -> "Swipe Layar"
        "phone_type" -> "Ketik Teks di Layar"
        "phone_open_app" -> "Buka Aplikasi"
        else -> "Aksi: $action"
    }

    fun summarizeParams(action: String, params: JSONObject): String = when (action) {
        "phone_notifications" -> {
            val pkg = params.optString("packageName", "")
            val limit = params.optInt("limit", 20)
            if (pkg.isNotBlank()) "Filter aplikasi: $pkg (maks $limit)" else "Maksimal $limit notifikasi terbaru"
        }
        "phone_files" -> {
            val op = params.optString("operation", "list")
            val path = params.optString("path", "/sdcard")
            "Operasi: $op\nPath: $path"
        }
        "phone_location" -> {
            val high = params.optBoolean("highAccuracy", false)
            if (high) "Mode akurasi tinggi (GPS)" else "Mode standar / lokasi terakhir"
        }
        "phone_screenshot" -> {
            val maxW = params.optInt("maxWidth", 1080)
            val q = params.optInt("quality", 75)
            "Ambil tangkapan layar (lebar maks ${maxW}px, kualitas $q%)"
        }
        "phone_ui_tree" -> {
            val depth = params.optInt("maxDepth", 12)
            "Baca elemen UI aktif (kedalaman maks $depth)"
        }
        "phone_tap" -> {
            val x = params.optDouble("x", 0.0).toInt()
            val y = params.optDouble("y", 0.0).toInt()
            val dur = params.optLong("durationMs", 80L)
            "Koordinat: ($x, $y)\nDurasi sentuh: ${dur}ms"
        }
        "phone_swipe" -> {
            val x1 = params.optDouble("x1", 0.0).toInt()
            val y1 = params.optDouble("y1", 0.0).toInt()
            val x2 = params.optDouble("x2", 0.0).toInt()
            val y2 = params.optDouble("y2", 0.0).toInt()
            val dur = params.optLong("durationMs", 300L)
            "Dari ($x1, $y1) ke ($x2, $y2)\nDurasi: ${dur}ms"
        }
        "phone_type" -> {
            val text = params.optString("text", "")
            val preview = if (text.length > 80) text.take(80) + "..." else text
            val clear = params.optBoolean("clearFirst", false)
            "Teks: \"$preview\"\nHapus isi lama: ${if (clear) "Ya" else "Tidak"}"
        }
        "phone_open_app" -> {
            val pkg = params.optString("packageName", "")
            val appName = params.optString("appName", "")
            if (pkg.isNotBlank()) "Paket: $pkg" else "Cari aplikasi: $appName"
        }
        else -> params.toString()
    }
}
