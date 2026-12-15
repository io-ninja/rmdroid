package id.rmdroid.app.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import id.rmdroid.app.R
import id.rmdroid.app.data.ActionLogStore
import id.rmdroid.app.data.PairingParseResult
import id.rmdroid.app.data.PairingPayloadParser
import id.rmdroid.app.data.PreferencesStore
import id.rmdroid.app.databinding.ActivityMainBinding
import id.rmdroid.app.service.ConnectionStatus
import id.rmdroid.app.service.RelayForegroundService
import id.rmdroid.app.service.RelayWebSocketClient
import id.rmdroid.app.service.RmdroidAccessibilityService
import id.rmdroid.app.service.RmdroidNotificationListener
import id.rmdroid.app.service.ScreenCaptureManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PreferencesStore
    private lateinit var logAdapter: ActionLogAdapter
    private lateinit var deviceId: String
    private var isPairingInProgress: Boolean = false

    private val pairHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val screenCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                RelayForegroundService.attachMediaProjection(this, result.resultCode, result.data!!)
                Toast.makeText(this, "Izin screenshot aktif", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Izin screenshot dibatalkan", Toast.LENGTH_SHORT).show()
            }
            refreshPermissionsSummary()
        }

    private val runtimePermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshPermissionsSummary()
        }

    private val qrScanLauncher =
        registerForActivityResult(ScanContract()) { result ->
            val contents = result.contents
            if (contents.isNullOrBlank()) {
                Toast.makeText(this, "Scan QR dibatalkan", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            applyPairingText(contents, allowPlainFallback = false, sourceLabel = "QR")
        }

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                launchQrScanner()
            } else {
                Toast.makeText(
                    this,
                    "Izin kamera ditolak. Masukkan kode 6 digit atau gunakan Paste Pairing.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PreferencesStore(this)
        deviceId = prefs.getOrCreateDeviceId()

        val savedUrl = prefs.relayUrl
        val displayUrl = if (savedUrl.isBlank() || savedUrl == DEFAULT_PLACEHOLDER_URL) {
            DEFAULT_PUBLIC_RELAY_URL
        } else {
            savedUrl
        }
        binding.editRelayUrl.setText(displayUrl)
        binding.editPhoneToken.setText(prefs.phoneToken)
        binding.txtDeviceId.text = "Device ID: $deviceId"

        logAdapter = ActionLogAdapter()
        binding.recyclerActionLogs.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = logAdapter
        }

        setupListeners()
        observeState()
        updateKillSwitchUi()
        refreshPermissionsSummary()
    }

    override fun onResume() {
        super.onResume()
        updateKillSwitchUi()
        refreshPermissionsSummary()
    }

    private fun setupListeners() {
        binding.btnPairCode.setOnClickListener {
            submitPairCodeInput()
        }

        binding.editPairCode.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitPairCodeInput()
                true
            } else {
                false
            }
        }

        binding.btnScanQrPairing.setOnClickListener {
            val hasCameraPerm = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (hasCameraPerm) {
                launchQrScanner()
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }

        binding.btnPastePairing.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip
            val raw = if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
            } else {
                ""
            }
            applyPairingText(raw, allowPlainFallback = true, sourceLabel = "clipboard")
        }

        binding.btnCopyDeviceId.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("rmdroid Device ID", deviceId))
            Toast.makeText(this, "Device ID disalin: $deviceId", Toast.LENGTH_SHORT).show()
        }

        binding.btnConnect.setOnClickListener {
            if (prefs.killSwitchActive) {
                Toast.makeText(this, "Nonaktifkan Mode Darurat terlebih dahulu", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val url = binding.editRelayUrl.text?.toString().orEmpty().trim()
            val token = binding.editPhoneToken.text?.toString().orEmpty().trim()
            if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
                Toast.makeText(this, "URL harus diawali wss:// atau ws://", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (token.length < 24) {
                Toast.makeText(this, "PHONE_TOKEN minimal 24 karakter", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (RelayWebSocketClient.isActiveFor(url, token, deviceId)) {
                val msg = if (RelayWebSocketClient.isConnected()) {
                    "Sudah terhubung ke relay"
                } else {
                    "Sedang menghubungkan ke relay..."
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.relayUrl = url
            prefs.phoneToken = token
            RelayForegroundService.start(this)
            Toast.makeText(this, "Menghubungkan ke relay...", Toast.LENGTH_SHORT).show()
        }

        binding.btnDisconnect.setOnClickListener {
            RelayForegroundService.stop(this)
        }

        binding.btnKillSwitch.setOnClickListener {
            if (prefs.killSwitchActive) {
                prefs.killSwitchActive = false
                RelayWebSocketClient.markDisconnected()
                ActionLogStore.record("kill-switch", "emergency_kill_switch", "DISABLED", "Mode darurat dinonaktifkan manual")
                Toast.makeText(this, "Mode darurat dinonaktifkan. Tekan Hubungkan untuk menyambung ulang.", Toast.LENGTH_LONG).show()
            } else {
                RelayForegroundService.triggerEmergencyKillSwitch(this)
                Toast.makeText(this, "MATIKAN DARURAT AKTIF: semua koneksi diputus", Toast.LENGTH_LONG).show()
            }
            updateKillSwitchUi()
        }

        binding.btnPermAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnPermNotification.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        binding.btnPermScreenCapture.setOnClickListener {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
        }

        binding.btnPermRuntime.setOnClickListener {
            val perms = buildList {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    add(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            }.toTypedArray()
            runtimePermissionsLauncher.launch(perms)
        }

        binding.btnPermStorage.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                runtimePermissionsLauncher.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
            }
        }

        binding.btnPermOverlay.setOnClickListener {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }

        binding.btnClearLogs.setOnClickListener {
            ActionLogStore.clear()
        }
    }

    private fun submitPairCodeInput() {
        val raw = binding.editPairCode.text?.toString().orEmpty()
        val code = PairingPayloadParser.normalizeSixDigitCode(raw)
        if (!PairingPayloadParser.isValidSixDigitCode(code)) {
            Toast.makeText(this, "Masukkan kode pairing 6 digit angka", Toast.LENGTH_SHORT).show()
            return
        }
        exchangePairCode(code)
    }

    private fun resolvePairExchangeUrl(): String {
        val rawRelayUrl = binding.editRelayUrl.text?.toString().orEmpty().trim()
        if (rawRelayUrl.isBlank() || rawRelayUrl == DEFAULT_PLACEHOLDER_URL) {
            return "$DEFAULT_PUBLIC_PAIR_BASE_URL/pair/exchange"
        }
        val parsed = runCatching { Uri.parse(rawRelayUrl) }.getOrNull()
        val authority = parsed?.encodedAuthority
        if (parsed == null || authority.isNullOrBlank()) {
            return "$DEFAULT_PUBLIC_PAIR_BASE_URL/pair/exchange"
        }
        val httpScheme = when (parsed.scheme?.lowercase()) {
            "ws", "http" -> "http"
            "wss", "https" -> "https"
            else -> return "$DEFAULT_PUBLIC_PAIR_BASE_URL/pair/exchange"
        }
        return "$httpScheme://$authority/pair/exchange"
    }

    private fun setPairUiLoading(loading: Boolean) {
        isPairingInProgress = loading
        binding.btnPairCode.isEnabled = !loading
        binding.editPairCode.isEnabled = !loading
        binding.btnPairCode.text = getString(
            if (loading) R.string.btn_pairing_in_progress else R.string.btn_pair_code
        )
    }

    private fun exchangePairCode(code: String) {
        if (isPairingInProgress) return
        setPairUiLoading(true)

        val exchangeUrl = resolvePairExchangeUrl()
        val requestJson = JSONObject().apply {
            put("code", code)
            put("deviceId", deviceId)
        }.toString()

        lifecycleScope.launch {
            try {
                val (httpCode, responseBody) = withContext(Dispatchers.IO) {
                    val reqBody = requestJson.toRequestBody(JSON_MEDIA_TYPE)
                    val request = Request.Builder()
                        .url(exchangeUrl)
                        .post(reqBody)
                        .build()
                    pairHttpClient.newCall(request).execute().use { resp ->
                        resp.code to resp.body?.string().orEmpty()
                    }
                }

                val json = runCatching { JSONObject(responseBody) }.getOrNull()
                if (httpCode == 200 && json != null && json.optBoolean("ok", false)) {
                    val relayUrl = json.optString("relay_url", "").trim()
                    val phoneToken = json.optString("phone_token", "").trim()
                    if ((relayUrl.startsWith("wss://") || relayUrl.startsWith("ws://")) && phoneToken.length >= 24) {
                        binding.editRelayUrl.setText(relayUrl)
                        binding.editPhoneToken.setText(phoneToken)
                        binding.editPairCode.setText("")
                        prefs.relayUrl = relayUrl
                        prefs.phoneToken = phoneToken
                        prefs.pendingPairCode = ""
                        ActionLogStore.record(
                            "pairing",
                            "pair_code_exchange",
                            "OK",
                            "Pairing kode 6 digit berhasil"
                        )
                        if (!prefs.killSwitchActive) {
                            RelayForegroundService.start(this@MainActivity)
                            Toast.makeText(
                                this@MainActivity,
                                "Pairing berhasil! Menghubungkan ke relay...",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            Toast.makeText(
                                this@MainActivity,
                                "Pairing berhasil! Nonaktifkan Mode Darurat lalu tekan Hubungkan.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "Respons pairing dari relay tidak lengkap.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    val serverError = json?.optString("error", "").orEmpty().trim()
                    val msg = serverError.ifEmpty {
                        when (httpCode) {
                            429 -> "Terlalu banyak percobaan salah. Coba lagi nanti."
                            404 -> "Kode pairing tidak valid, sudah digunakan, atau kedaluwarsa."
                            else -> "Pairing gagal (HTTP $httpCode)"
                        }
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this@MainActivity,
                    "Gagal menghubungi relay: ${e.message ?: "kesalahan jaringan"}",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                setPairUiLoading(false)
            }
        }
    }

    private fun launchQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt(getString(R.string.qr_scan_prompt))
            setBeepEnabled(false)
            setOrientationLocked(false)
            setBarcodeImageEnabled(false)
        }
        qrScanLauncher.launch(options)
    }

    private fun applyPairingText(raw: String, allowPlainFallback: Boolean, sourceLabel: String) {
        when (val parsed = PairingPayloadParser.parse(raw, allowPlainFallback)) {
            is PairingParseResult.FullPairing -> {
                binding.editRelayUrl.setText(parsed.relayUrl)
                binding.editPhoneToken.setText(parsed.phoneToken)
                prefs.relayUrl = parsed.relayUrl
                prefs.phoneToken = parsed.phoneToken
                prefs.pendingPairCode = parsed.pairCode
                ActionLogStore.record(
                    "pairing",
                    "pair_imported",
                    "OK",
                    "URL & token diisi otomatis dari $sourceLabel"
                )
                if (!prefs.killSwitchActive) {
                    RelayForegroundService.start(this)
                    Toast.makeText(
                        this,
                        "Pairing dari $sourceLabel berhasil! Menghubungkan ke relay...",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        "Pairing dari $sourceLabel berhasil! Nonaktifkan Mode Darurat lalu tekan Hubungkan.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            is PairingParseResult.PairCodeOnly -> {
                binding.editPairCode.setText(parsed.pairCode)
                exchangePairCode(parsed.pairCode)
            }
            is PairingParseResult.TokenOnly -> {
                binding.editPhoneToken.setText(parsed.phoneToken)
                prefs.phoneToken = parsed.phoneToken
                val currentUrl = binding.editRelayUrl.text?.toString().orEmpty().trim()
                if (currentUrl.isEmpty() || currentUrl == DEFAULT_PLACEHOLDER_URL) {
                    binding.editRelayUrl.setText(DEFAULT_PUBLIC_RELAY_URL)
                    prefs.relayUrl = DEFAULT_PUBLIC_RELAY_URL
                }
                ActionLogStore.record(
                    "pairing",
                    "pair_token_pasted",
                    "OK",
                    "Token diisi dari $sourceLabel"
                )
                Toast.makeText(
                    this,
                    "Token dari $sourceLabel berhasil diisi. Periksa URL lalu tekan Hubungkan.",
                    Toast.LENGTH_LONG
                ).show()
            }
            is PairingParseResult.UrlOnly -> {
                binding.editRelayUrl.setText(parsed.relayUrl)
                prefs.relayUrl = parsed.relayUrl
                Toast.makeText(
                    this,
                    "Relay URL dari $sourceLabel berhasil diisi.",
                    Toast.LENGTH_SHORT
                ).show()
            }
            is PairingParseResult.Error -> {
                Toast.makeText(this, parsed.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(RelayWebSocketClient.status, RelayWebSocketClient.lastError) { status, err ->
                        status to err
                    }.collect { (status, err) ->
                        val effectiveStatus = if (prefs.killSwitchActive) ConnectionStatus.KILL_SWITCH else status
                        val suffix = if (!err.isNullOrBlank() && effectiveStatus == ConnectionStatus.DISCONNECTED) {
                            " ($err)"
                        } else {
                            ""
                        }
                        binding.txtConnectionStatus.text = "Status: ${effectiveStatus.label}$suffix"
                        updateKillSwitchUi()
                    }
                }

                launch {
                    ActionLogStore.entries.collect { list ->
                        logAdapter.submitList(list)
                        binding.txtEmptyLogs.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
            }
        }
    }

    private fun updateKillSwitchUi() {
        if (prefs.killSwitchActive) {
            binding.btnKillSwitch.text = getString(R.string.reenable_kill_switch)
            binding.btnKillSwitch.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.warning_amber))
            binding.btnConnect.isEnabled = false
        } else {
            binding.btnKillSwitch.text = getString(R.string.emergency_kill_switch)
            binding.btnKillSwitch.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.danger_red))
            binding.btnConnect.isEnabled = true
        }
    }

    private fun refreshPermissionsSummary() {
        val acc = RmdroidAccessibilityService.isReady
        val notif = RmdroidNotificationListener.isConnected
        val accShot = ScreenCaptureManager.isAccessibilityScreenshotReady
        val proj = ScreenCaptureManager.isMediaProjectionReady
        val loc = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        val storage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
        val overlay = Settings.canDrawOverlays(this)
        val postNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        fun flag(ok: Boolean) = if (ok) "[OK]" else "[BELUM]"

        binding.txtPermissionsSummary.text = buildString {
            appendLine("${flag(acc)} Accessibility (kontrol layar, UI tree & screenshot)")
            appendLine("${flag(notif)} Notification Listener (baca notifikasi)")
            if (ScreenCaptureManager.isAccessibilityScreenshotSupported) {
                val shotStatus = when {
                    accShot -> "[OK] Screenshot via Accessibility (utama)"
                    proj -> "[OK] Screenshot via MediaProjection (fallback)"
                    else -> "[BELUM] Screenshot (aktifkan Accessibility atau MediaProjection)"
                }
                appendLine(shotStatus)
            } else {
                appendLine("${flag(proj)} MediaProjection (screenshot)")
            }
            appendLine("${flag(loc)} Lokasi GPS/Jaringan")
            appendLine("${flag(storage)} Akses File (/sdcard)")
            appendLine("${flag(postNotif)} Izin Notifikasi Popup")
            append("${flag(overlay)} Popup Overlay (direkomendasikan)")
        }
    }

    companion object {
        private const val DEFAULT_PLACEHOLDER_URL = "wss://your-relay.example.com/ws/phone"
        private const val DEFAULT_PUBLIC_RELAY_URL = "wss://rmdroid.i-o.my.id/ws/phone"
        private const val DEFAULT_PUBLIC_PAIR_BASE_URL = "https://rmdroid.i-o.my.id"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
