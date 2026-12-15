package id.rmdroid.app.data

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom

class PreferencesStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var relayUrl: String
        get() = prefs.getString(KEY_RELAY_URL, DEFAULT_RELAY_URL).orEmpty()
        set(value) = prefs.edit().putString(KEY_RELAY_URL, value.trim()).apply()

    var phoneToken: String
        get() = prefs.getString(KEY_PHONE_TOKEN, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_PHONE_TOKEN, value.trim()).apply()

    var pendingPairCode: String
        get() = prefs.getString(KEY_PENDING_PAIR_CODE, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_PENDING_PAIR_CODE, value.trim()).apply()

    var killSwitchActive: Boolean
        get() = prefs.getBoolean(KEY_KILL_SWITCH, false)
        set(value) = prefs.edit().putBoolean(KEY_KILL_SWITCH, value).apply()

    fun getOrCreateDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val randomBytes = ByteArray(6)
        SecureRandom().nextBytes(randomBytes)
        val hex = randomBytes.joinToString("") { "%02x".format(it) }
        val generated = "rmdroid-$hex"
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    companion object {
        const val DEFAULT_RELAY_URL = "wss://rmdroid.i-o.my.id/ws/phone"
        private const val PREFS_NAME = "rmdroid_prefs"
        private const val KEY_RELAY_URL = "relay_url"
        private const val KEY_PHONE_TOKEN = "phone_token"
        private const val KEY_PENDING_PAIR_CODE = "pending_pair_code"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_KILL_SWITCH = "kill_switch_active"
    }
}
