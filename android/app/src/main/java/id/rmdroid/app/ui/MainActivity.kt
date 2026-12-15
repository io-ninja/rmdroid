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
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import id.rmdroid.app.R
import id.rmdroid.app.data.ActionLogStore
import id.rmdroid.app.data.PreferencesStore
import id.rmdroid.app.databinding.ActivityMainBinding
import id.rmdroid.app.service.ConnectionStatus
import id.rmdroid.app.service.RelayForegroundService
import id.rmdroid.app.service.RelayWebSocketClient
import id.rmdroid.app.service.RmdroidAccessibilityService
import id.rmdroid.app.service.RmdroidNotificationListener
import id.rmdroid.app.service.ScreenCaptureManager
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PreferencesStore
    private lateinit var logAdapter: ActionLogAdapter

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PreferencesStore(this)
        val deviceId = prefs.getOrCreateDeviceId()

        binding.editRelayUrl.setText(prefs.relayUrl)
        binding.editPhoneToken.setText(prefs.phoneToken)
        binding.txtDeviceId.text = "Device ID: $deviceId"

        logAdapter = ActionLogAdapter()
        binding.recyclerActionLogs.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = logAdapter
        }

        setupListeners(deviceId)
        observeState()
        updateKillSwitchUi()
        refreshPermissionsSummary()
    }

    override fun onResume() {
        super.onResume()
        updateKillSwitchUi()
        refreshPermissionsSummary()
    }

    private fun setupListeners(deviceId: String) {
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
        val proj = ScreenCaptureManager.isReady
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
            appendLine("${flag(acc)} Accessibility (kontrol layar & UI tree)")
            appendLine("${flag(notif)} Notification Listener (baca notifikasi)")
            appendLine("${flag(proj)} MediaProjection (screenshot)")
            appendLine("${flag(loc)} Lokasi GPS/Jaringan")
            appendLine("${flag(storage)} Akses File (/sdcard)")
            appendLine("${flag(postNotif)} Izin Notifikasi Popup")
            append("${flag(overlay)} Popup Overlay (direkomendasikan)")
        }
    }
}
