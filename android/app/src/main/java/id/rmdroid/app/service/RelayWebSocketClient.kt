package id.rmdroid.app.service

import android.os.Build
import android.os.SystemClock
import id.rmdroid.app.BuildConfig
import id.rmdroid.app.protocol.IncomingCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
import java.util.concurrent.atomic.AtomicBoolean

enum class ConnectionStatus(val label: String) {
    DISCONNECTED("Terputus"),
    CONNECTING("Menghubungkan..."),
    CONNECTED("Terhubung ke Relay"),
    KILL_SWITCH("MATI DARURAT AKTIF")
}

object RelayWebSocketClient {

    private const val INITIAL_RECONNECT_DELAY_MS = 2_000L
    private const val MAX_RECONNECT_DELAY_MS = 30_000L
    private const val REPLACED_MIN_BACKOFF_MS = 5_000L
    private const val STABLE_CONNECTION_MS = 10_000L
    private const val CLOSE_WAIT_TIMEOUT_MS = 2_500L
    private const val CLOSE_CODE_REPLACED = 4000

    private val clientScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val lock = Any()

    private val connecting = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)

    @Volatile
    private var activeSocket: WebSocket? = null

    @Volatile
    private var activeGeneration: Long = 0L

    @Volatile
    private var isClosing: Boolean = false

    @Volatile
    private var shouldRun: Boolean = false

    @Volatile
    private var pendingReconnectAfterClose: Boolean = false

    @Volatile
    private var lastOpenedAtMs: Long = 0L

    private var currentUrl: String = ""
    private var currentToken: String = ""
    private var currentDeviceId: String = ""
    private var currentPairCode: String = ""
    private var reconnectDelayMs: Long = INITIAL_RECONNECT_DELAY_MS
    private var reconnectJob: Job? = null
    private var closeWaitJob: Job? = null

    @Volatile
    private var handlerOwner: Any? = null

    @Volatile
    private var onCommandHandler: ((IncomingCommand) -> Unit)? = null

    @Volatile
    private var onCancelHandler: ((String) -> Unit)? = null

    @Volatile
    private var capabilitiesProvider: (() -> JSONObject)? = null

    private val _status = MutableStateFlow(ConnectionStatus.DISCONNECTED)
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun isConnecting(): Boolean = connecting.get()

    fun isConnected(): Boolean = connected.get()

    fun isActiveFor(url: String, token: String, deviceId: String): Boolean = synchronized(lock) {
        val sameConfig = currentUrl == url && currentToken == token && currentDeviceId == deviceId
        sameConfig && !isClosing && activeSocket != null && (connecting.get() || connected.get())
    }

    fun attachHandlers(
        owner: Any,
        onCommand: (IncomingCommand) -> Unit,
        onCancel: (String) -> Unit,
        capabilitiesProvider: () -> JSONObject
    ) {
        synchronized(lock) {
            this.handlerOwner = owner
            this.onCommandHandler = onCommand
            this.onCancelHandler = onCancel
            this.capabilitiesProvider = capabilitiesProvider
        }
    }

    fun detachHandlers(owner: Any) {
        synchronized(lock) {
            if (handlerOwner === owner) {
                handlerOwner = null
                onCommandHandler = null
                onCancelHandler = null
                capabilitiesProvider = null
            }
        }
    }

    fun connect(url: String, token: String, deviceId: String, pairCode: String = "") {
        val socketToClose: WebSocket?
        synchronized(lock) {
            if (url.isBlank() || token.isBlank()) {
                shouldRun = false
                pendingReconnectAfterClose = false
                reconnectJob?.cancel()
                reconnectJob = null
                _status.value = ConnectionStatus.DISCONNECTED
                return
            }

            val sameConfig = currentUrl == url && currentToken == token && currentDeviceId == deviceId
            if (!isClosing && activeSocket != null && (connecting.get() || connected.get()) && sameConfig) {
                // Already connecting or connected with identical config: ignore duplicate connect
                return
            }

            currentUrl = url
            currentToken = token
            currentDeviceId = deviceId
            currentPairCode = pairCode.trim()
            shouldRun = true
            reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
            reconnectJob?.cancel()
            reconnectJob = null

            val existing = activeSocket
            if (existing != null) {
                // Wait until old socket finishes closing before opening a new one
                pendingReconnectAfterClose = true
                _status.value = ConnectionStatus.CONNECTING
                if (!isClosing) {
                    isClosing = true
                    connecting.set(false)
                    connected.set(false)
                    startCloseWaitLocked(existing, activeGeneration)
                    socketToClose = existing
                } else {
                    socketToClose = null
                }
            } else {
                pendingReconnectAfterClose = false
                socketToClose = null
                openSocketLocked()
            }
        }

        if (socketToClose != null) {
            runCatching { socketToClose.close(1000, "Reconnecting with updated config") }
        }
    }

    fun disconnectIfOwner(
        owner: Any,
        reason: String = "Client disconnected",
        isKillSwitch: Boolean = false
    ) {
        val shouldDisconnect = synchronized(lock) { handlerOwner === owner }
        if (shouldDisconnect) {
            disconnect(reason, isKillSwitch)
        }
    }

    fun disconnect(reason: String = "Client disconnected", isKillSwitch: Boolean = false) {
        val socketToClose: WebSocket?
        synchronized(lock) {
            shouldRun = false
            pendingReconnectAfterClose = false
            reconnectJob?.cancel()
            reconnectJob = null
            connecting.set(false)
            connected.set(false)
            _status.value = if (isKillSwitch) ConnectionStatus.KILL_SWITCH else ConnectionStatus.DISCONNECTED

            val existing = activeSocket
            if (existing != null && !isClosing) {
                isClosing = true
                startCloseWaitLocked(existing, activeGeneration)
                socketToClose = existing
            } else {
                socketToClose = null
            }
        }

        if (socketToClose != null) {
            if (isKillSwitch) {
                runCatching {
                    socketToClose.send(
                        JSONObject().apply {
                            put("type", "kill_switch")
                            put("active", true)
                            put("reason", reason)
                        }.toString()
                    )
                }
            }
            runCatching {
                socketToClose.close(if (isKillSwitch) 4009 else 1000, reason)
            }
        }
    }

    fun sendResponse(
        commandId: String,
        status: String,
        approval: String,
        result: JSONObject? = null,
        error: String? = null
    ) {
        val ws = synchronized(lock) {
            if (connected.get() && !isClosing) activeSocket else null
        } ?: return

        val payload = JSONObject().apply {
            put("type", "response")
            put("id", commandId)
            put("status", status)
            put("approval", approval)
            if (result != null) put("result", result)
            if (error != null) put("error", error)
        }
        ws.send(payload.toString())
    }

    fun markKillSwitch() {
        _status.value = ConnectionStatus.KILL_SWITCH
    }

    fun markDisconnected() {
        _status.value = ConnectionStatus.DISCONNECTED
    }

    private fun openSocketLocked() {
        if (!shouldRun) return
        if (activeSocket != null || isClosing) return
        if (connected.get()) return
        if (!connecting.compareAndSet(false, true)) return

        if (currentUrl.isBlank() || currentToken.isBlank()) {
            connecting.set(false)
            _status.value = ConnectionStatus.DISCONNECTED
            return
        }

        val request = try {
            Request.Builder()
                .url(currentUrl)
                .header("Authorization", "Bearer $currentToken")
                .header("X-Device-Id", currentDeviceId)
                .apply {
                    if (currentPairCode.isNotBlank()) {
                        header("X-Pair-Code", currentPairCode)
                    }
                }
                .build()
        } catch (e: Exception) {
            connecting.set(false)
            shouldRun = false
            _lastError.value = "URL relay tidak valid: ${e.message}"
            _status.value = ConnectionStatus.DISCONNECTED
            return
        }

        _status.value = ConnectionStatus.CONNECTING
        val gen = ++activeGeneration

        try {
            val ws = httpClient.newWebSocket(request, createListener(gen))
            activeSocket = ws
        } catch (e: Exception) {
            connecting.set(false)
            activeSocket = null
            _lastError.value = e.message ?: "Gagal membuka koneksi WebSocket"
            _status.value = ConnectionStatus.DISCONNECTED
            scheduleReconnectLocked()
        }
    }

    private fun createListener(gen: Long): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(ws: WebSocket, response: Response) {
            var provider: (() -> JSONObject)? = null
            val isCurrent = synchronized(lock) {
                if (gen != activeGeneration || activeSocket !== ws || !shouldRun || isClosing) {
                    false
                } else {
                    connecting.set(false)
                    connected.set(true)
                    currentPairCode = ""
                    lastOpenedAtMs = SystemClock.elapsedRealtime()
                    _lastError.value = null
                    _status.value = ConnectionStatus.CONNECTED
                    provider = capabilitiesProvider
                    true
                }
            }

            if (!isCurrent) {
                // Socket became stale or was stopped before onOpen completed
                runCatching { ws.close(1000, "Stale socket closed") }
                return
            }

            val hello = JSONObject().apply {
                put("type", "hello")
                put("model", Build.MODEL)
                put("manufacturer", Build.MANUFACTURER)
                put("androidVersion", Build.VERSION.RELEASE)
                put("sdkInt", Build.VERSION.SDK_INT)
                put("appVersion", BuildConfig.VERSION_NAME)
                put("killSwitchActive", false)
                put("capabilities", runCatching { provider?.invoke() ?: JSONObject() }.getOrElse { JSONObject() })
            }
            ws.send(hello.toString())
        }

        override fun onMessage(ws: WebSocket, text: String) {
            val (cmdHandler, cancelHandler) = synchronized(lock) {
                if (gen != activeGeneration || activeSocket !== ws || !shouldRun || isClosing) {
                    return
                }
                onCommandHandler to onCancelHandler
            }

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
                            cmdHandler?.invoke(cmd)
                        }
                    }
                    "cancel" -> {
                        val id = msg.optString("id")
                        if (id.isNotBlank()) cancelHandler?.invoke(id)
                    }
                }
            }
        }

        override fun onClosing(ws: WebSocket, code: Int, reason: String) {
            ws.close(code, reason)
        }

        override fun onClosed(ws: WebSocket, code: Int, reason: String) {
            synchronized(lock) {
                // Ignore callbacks from any stale socket so old sockets can never trigger reconnects
                if (gen != activeGeneration || activeSocket !== ws) {
                    return
                }

                closeWaitJob?.cancel()
                closeWaitJob = null
                activeSocket = null
                isClosing = false
                connecting.set(false)
                val wasConnected = connected.getAndSet(false)

                if (pendingReconnectAfterClose) {
                    pendingReconnectAfterClose = false
                    if (shouldRun) {
                        reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
                        openSocketLocked()
                    } else {
                        _status.value = ConnectionStatus.DISCONNECTED
                    }
                    return
                }

                if (!shouldRun) {
                    return
                }

                _status.value = ConnectionStatus.DISCONNECTED

                if (wasConnected && lastOpenedAtMs > 0L &&
                    (SystemClock.elapsedRealtime() - lastOpenedAtMs) >= STABLE_CONNECTION_MS &&
                    code != CLOSE_CODE_REPLACED
                ) {
                    reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
                } else if (code == CLOSE_CODE_REPLACED) {
                    reconnectDelayMs = maxOf(reconnectDelayMs, REPLACED_MIN_BACKOFF_MS)
                }

                scheduleReconnectLocked()
            }
        }

        override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
            synchronized(lock) {
                // Ignore callbacks from any stale socket
                if (gen != activeGeneration || activeSocket !== ws) {
                    return
                }

                closeWaitJob?.cancel()
                closeWaitJob = null
                activeSocket = null
                isClosing = false
                connecting.set(false)
                val wasConnected = connected.getAndSet(false)

                if (pendingReconnectAfterClose) {
                    pendingReconnectAfterClose = false
                    if (shouldRun) {
                        reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
                        openSocketLocked()
                    } else {
                        _status.value = ConnectionStatus.DISCONNECTED
                    }
                    return
                }

                val httpCode = response?.code
                _lastError.value = if (httpCode != null) {
                    "HTTP $httpCode: ${response.message}"
                } else {
                    t.message ?: "Koneksi gagal"
                }

                // Stop retrying automatically on explicit auth/device rejection (401/403)
                if (httpCode == 401 || httpCode == 403) {
                    shouldRun = false
                    reconnectJob?.cancel()
                    reconnectJob = null
                    _status.value = ConnectionStatus.DISCONNECTED
                    return
                }

                if (!shouldRun) {
                    return
                }

                _status.value = ConnectionStatus.DISCONNECTED

                if (wasConnected && lastOpenedAtMs > 0L &&
                    (SystemClock.elapsedRealtime() - lastOpenedAtMs) >= STABLE_CONNECTION_MS
                ) {
                    reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
                }

                scheduleReconnectLocked()
            }
        }
    }

    private fun startCloseWaitLocked(wsToClose: WebSocket, genToClose: Long) {
        closeWaitJob?.cancel()
        closeWaitJob = clientScope.launch {
            delay(CLOSE_WAIT_TIMEOUT_MS)
            var shouldForceCancel = false
            synchronized(lock) {
                if (activeGeneration == genToClose && activeSocket === wsToClose && isClosing) {
                    shouldForceCancel = true
                    activeSocket = null
                    isClosing = false
                    connecting.set(false)
                    connected.set(false)
                    closeWaitJob = null
                    if (pendingReconnectAfterClose) {
                        pendingReconnectAfterClose = false
                        if (shouldRun) {
                            reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
                            openSocketLocked()
                        }
                    }
                }
            }
            if (shouldForceCancel) {
                runCatching { wsToClose.cancel() }
            }
        }
    }

    private fun scheduleReconnectLocked() {
        if (!shouldRun) return
        if (activeSocket != null || isClosing || connecting.get() || connected.get()) return
        reconnectJob?.cancel()
        val delayMs = reconnectDelayMs
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
        val expectedGen = activeGeneration
        reconnectJob = clientScope.launch {
            delay(delayMs)
            synchronized(lock) {
                if (!isActive || !shouldRun) return@synchronized
                if (activeGeneration != expectedGen) return@synchronized
                if (activeSocket != null || isClosing || connecting.get() || connected.get()) return@synchronized
                reconnectJob = null
                openSocketLocked()
            }
        }
    }
}
