package id.rmdroid.app.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

data class CapturedNotification(
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val subText: String,
    val timestamp: Long,
    val ongoing: Boolean
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("packageName", packageName)
        put("appName", appName)
        put("title", title)
        put("text", text)
        put("subText", subText)
        put("timestamp", timestamp)
        put("ongoing", ongoing)
    }
}

class RmdroidNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        isConnected = true
    }

    override fun onListenerDisconnected() {
        isConnected = false
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn == null) return
        val captured = convert(sbn)
        recentHistory.add(0, captured)
        while (recentHistory.size > MAX_HISTORY) {
            recentHistory.removeAt(recentHistory.lastIndex)
        }
    }

    private fun convert(sbn: StatusBarNotification): CapturedNotification {
        val extras = sbn.notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val text = bigText ?: extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val appName = runCatching {
            val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(sbn.packageName)

        return CapturedNotification(
            packageName = sbn.packageName,
            appName = appName,
            title = title,
            text = text,
            subText = subText,
            timestamp = sbn.postTime,
            ongoing = sbn.isOngoing
        )
    }

    fun snapshot(limit: Int, packageFilter: String?): JSONObject {
        val activeList = runCatching {
            activeNotifications?.map { convert(it) }.orEmpty()
        }.getOrDefault(emptyList())

        val filter = packageFilter?.trim()?.takeIf { it.isNotEmpty() }
        val filteredActive = if (filter != null) {
            activeList.filter { it.packageName.equals(filter, ignoreCase = true) }
        } else {
            activeList
        }.sortedByDescending { it.timestamp }.take(limit)

        val filteredRecent = if (filter != null) {
            recentHistory.filter { it.packageName.equals(filter, ignoreCase = true) }
        } else {
            recentHistory.toList()
        }.take(limit)

        return JSONObject().apply {
            put("activeCount", filteredActive.size)
            put("notifications", JSONArray().apply {
                filteredActive.forEach { put(it.toJson()) }
            })
            put("recentHistory", JSONArray().apply {
                filteredRecent.forEach { put(it.toJson()) }
            })
        }
    }

    companion object {
        private const val MAX_HISTORY = 100
        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var instance: RmdroidNotificationListener? = null
            private set

        private val recentHistory = CopyOnWriteArrayList<CapturedNotification>()
    }
}
