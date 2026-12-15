package id.rmdroid.app.service

import android.os.Build
import id.rmdroid.app.BuildConfig
import id.rmdroid.app.protocol.IncomingCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

enum class ConnectionStatus(val label: String) {
    DISCONNECTED("Terputus"),
    CONNECTING("Menghubungkan..."),
    CONNECTED("Terhubung ke Relay"),
    KILL_SWITCH("MATI DARURAT AKTIF")
}

class RelayWebSocketClient(
    private val scope: CoroutineScope,
    private val onCommand: (IncomingCommand) -> Unit,
    private val onCancel: (String) -> Unit,
    private val capabilitiesProvider: () -> JSONObject
) {
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var shouldRun = false

    private var currentUrl: String = ""
    private var currentToken: String = ""
    private var currentDeviceId: String = ""
    private var reconnectDelayMs: Long = 2_000L
    private var reconnectJob: Job? = null

    fun connect(url: String, token: String, deviceId: String) {
        currentUrl = url
        currentToken = token
        currentDeviceId = deviceId
        shouldRun = true
        reconnectDelayMs = 2_000L
        openSocket()
    }

    fun disconnect(reason: String = "Client disconnected", isKillSwitch: Boolean = false) {
        shouldRun = false
        reconnectJob?.cancel()
        reconnectJob = null
        val ws = webSocket
        webSocket = null
        if (isKillSwitch && ws != null) {
            runCatching {
                ws.send(
                    JSONObject().apply {
                        put("type", "kill_switch")
                        put("active", true)
                        put("reason", reason)
                    }.toString()
                )
            }
        }
        ws?.close(if (isKillSwitch) 4009 else 1000, reason)
        _status.value = if (isKillSwitch) ConnectionStatus.KILL_SWITCH else ConnectionStatus.DISCONNECTED
    }

    fun sendResponse(
        commandId: String,
        status: String,
        approval: String,
        result: JSONObject? = null,
        error: String? = null
    ) {
        val payload = JSONObject().apply {
            put("type", "response")
            put("id", commandId)
            put("status", status)
            put("approval", approval)
            if (result != null) put("result", result)
            if (error != null) put("error", error)
        }
        webSocket?.send(payload.toString())
    }

    private fun openSocket() {
        if (!shouldRun) return
        if (currentUrl.isBlank() || currentToken.isBlank()) {
            _status.value = ConnectionStatus.DISCONNECTED
            return
        }

        _status.value = ConnectionStatus.CONNECTING

        val request = try {
            Request.Builder()
                .url(currentUrl)
                .header("Authorization", "Bearer $currentToken")
                .header("X-Device-Id", currentDeviceId)
                .build()
        } catch (e: Exception) {
            _lastError.value = "URL relay tidak valid: ${e.message}"
            _status.value = ConnectionStatus.DISCONNECTED
            return
        }

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectDelayMs = 2_000L
                _lastError.value = null
                _status.value = ConnectionStatus.CONNECTED

                val hello = JSONObject().apply {
                    put("type", "hello")
                    put("model", Build.MODEL)
                    put("manufacturer", Build.MANUFACTURER)
                    put("androidVersion", Build.VERSION.RELEASE)
                    put("sdkInt", Build.VERSION.SDK_INT)
                    put("appVersion", BuildConfig.VERSION_NAME)
                    put("killSwitchActive", false)
                    put("capabilities", capabilitiesProvider())
                }
                ws.send(hello.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                runCatching {
                    val msg = JSONObject(text)
                    when (msg.optString("type")) {
                        "command" -> {
                            val id = msg.optString("id")
                            val action = msg.optString("action")
                            if (id.isNotBlank() && action.isNotBlank()) {
                                val cmd = IncomingCommand(
                                    id = id,
                                    action = action,
                                    params = msg.optJSONObject("params") ?: JSONObject(),
                                    approvalTimeoutMs = msg.optLong("approvalTimeoutMs", 30_000L)
                                )
                                onCommand(cmd)
                            }
                        }
                        "cancel" -> {
                            val id = msg.optString("id")
                            if (id.isNotBlank()) onCancel(id)
                        }
                    }
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(code, reason)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (webSocket === ws) webSocket = null
                if (shouldRun) {
                    _status.value = ConnectionStatus.DISCONNECTED
                    scheduleReconnect()
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === ws) webSocket = null
                val httpCode = response?.code
                _lastError.value = if (httpCode != null) {
                    "HTTP $httpCode: ${response.message}"
                } else {
                    t.message ?: "Koneksi gagal"
                }
                // Stop retrying automatically on explicit auth/device rejection (401/403)
                if (httpCode == 401 || httpCode == 403) {
                    shouldRun = false
                    _status.value = ConnectionStatus.DISCONNECTED
                    return
                }
                if (shouldRun) {
                    _status.value = ConnectionStatus.DISCONNECTED
                    scheduleReconnect()
                }
            }
        })
    }

    private fun scheduleReconnect() {
        if (!shouldRun) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(reconnectDelayMs)
            reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(30_000L)
            if (isActive && shouldRun) {
                openSocket()
            }
        }
    }

    companion object {
        private val _status = MutableStateFlow(ConnectionStatus.DISCONNECTED)
        val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError.asStateFlow()

        fun markKillSwitch() {
            _status.value = ConnectionStatus.KILL_SWITCH
        }

        fun markDisconnected() {
            _status.value = ConnectionStatus.DISCONNECTED
        }
    }
}
