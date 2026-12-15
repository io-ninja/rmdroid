package id.rmdroid.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ActionLogEntry(
    val id: String,
    val timestampMs: Long,
    val action: String,
    val outcome: String,
    val detail: String
) {
    fun formattedTime(): String {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        return fmt.format(Date(timestampMs))
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("timestampMs", timestampMs)
        put("action", action)
        put("outcome", outcome)
        put("detail", detail)
    }

    companion object {
        fun fromJson(obj: JSONObject): ActionLogEntry = ActionLogEntry(
            id = obj.optString("id", ""),
            timestampMs = obj.optLong("timestampMs", System.currentTimeMillis()),
            action = obj.optString("action", "unknown"),
            outcome = obj.optString("outcome", "unknown"),
            detail = obj.optString("detail", "")
        )
    }
}

object ActionLogStore {
    private const val MAX_ENTRIES = 200
    private const val FILE_NAME = "action_logs.json"

    private val lock = Any()
    private var logFile: File? = null

    private val _entries = MutableStateFlow<List<ActionLogEntry>>(emptyList())
    val entries: StateFlow<List<ActionLogEntry>> = _entries.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            val file = File(context.applicationContext.filesDir, FILE_NAME)
            logFile = file
            if (file.exists()) {
                runCatching {
                    val arr = JSONArray(file.readText())
                    val loaded = buildList {
                        for (i in 0 until arr.length()) {
                            add(ActionLogEntry.fromJson(arr.getJSONObject(i)))
                        }
                    }
                    _entries.value = loaded.take(MAX_ENTRIES)
                }
            }
        }
    }

    fun record(id: String, action: String, outcome: String, detail: String = "") {
        synchronized(lock) {
            val item = ActionLogEntry(
                id = id,
                timestampMs = System.currentTimeMillis(),
                action = action,
                outcome = outcome,
                detail = detail.take(240)
            )
            val updated = (listOf(item) + _entries.value).take(MAX_ENTRIES)
            _entries.value = updated
            persistLocked(updated)
        }
    }

    fun clear() {
        synchronized(lock) {
            _entries.value = emptyList()
            persistLocked(emptyList())
        }
    }

    private fun persistLocked(items: List<ActionLogEntry>) {
        val file = logFile ?: return
        runCatching {
            val arr = JSONArray()
            items.forEach { arr.put(it.toJson()) }
            file.writeText(arr.toString())
        }
    }
}
