package id.rmdroid.app.service

import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import id.rmdroid.app.R
import id.rmdroid.app.RmdroidApp
import id.rmdroid.app.approval.ApprovalActionReceiver
import id.rmdroid.app.approval.ApprovalManager
import id.rmdroid.app.data.ActionLogStore
import id.rmdroid.app.data.PreferencesStore
import id.rmdroid.app.executor.CommandExecutor
import id.rmdroid.app.protocol.ApprovalDecision
import id.rmdroid.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class RelayForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: PreferencesStore
    private lateinit var executor: CommandExecutor
    private var hasMediaProjectionType = false

    override fun onCreate() {
        super.onCreate()
        prefs = PreferencesStore(this)
        executor = CommandExecutor(this, prefs)
        synchronized(serviceLock) {
            activeServiceInstance = this
            isServiceRunning.set(true)
        }
        RelayWebSocketClient.attachHandlers(
            owner = this,
            onCommand = { cmd ->
                serviceScope.launch {
                    val outcome = executor.handle(cmd)
                    RelayWebSocketClient.sendResponse(
                        commandId = cmd.id,
                        status = outcome.status,
                        approval = outcome.approval,
                        result = outcome.result,
                        error = outcome.error
                    )
                }
            },
            onCancel = { commandId ->
                ApprovalManager.cancelCommand(this, commandId)
            },
            capabilitiesProvider = { executor.buildCapabilitiesJson() }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_KILL_SWITCH -> {
                handleKillSwitch()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                RelayWebSocketClient.disconnect("Stopped by user", isKillSwitch = false)
                ApprovalManager.cancelAll(this, ApprovalDecision.CANCELLED)
                ScreenCaptureManager.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ATTACH_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode == Activity.RESULT_OK && data != null) {
                    hasMediaProjectionType = true
                    promoteForeground(includeMediaProjection = true)
                    ScreenCaptureManager.setProjection(this, resultCode, data)
                    ActionLogStore.record("media-proj", "media_projection", "ENABLED", "Izin screenshot aktif")
                }
                return START_STICKY
            }
            else -> {
                if (prefs.killSwitchActive) {
                    RelayWebSocketClient.markKillSwitch()
                    stopSelf()
                    return START_NOT_STICKY
                }
                promoteForeground(includeMediaProjection = hasMediaProjectionType)
                val url = prefs.relayUrl
                val token = prefs.phoneToken
                val deviceId = prefs.getOrCreateDeviceId()
                val pairCode = prefs.pendingPairCode
                if (pairCode.isNotBlank()) {
                    prefs.pendingPairCode = ""
                }
                if (url.isBlank() || token.isBlank()) {
                    RelayWebSocketClient.disconnect("Missing relay configuration", isKillSwitch = false)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                // Singleton client ignores duplicate connect calls when already connecting/connected
                RelayWebSocketClient.connect(url, token, deviceId, pairCode)
                return START_STICKY
            }
        }
    }

    private fun handleKillSwitch() {
        prefs.killSwitchActive = true
        ApprovalManager.cancelAll(this, ApprovalDecision.DENIED)
        RelayWebSocketClient.disconnect("Emergency kill switch activated", isKillSwitch = true)
        ScreenCaptureManager.release()
        ActionLogStore.record("kill-switch", "emergency_kill_switch", "ACTIVATED", "Semua koneksi diputus")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun promoteForeground(includeMediaProjection: Boolean) {
        val notification = buildServiceNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (includeMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification, fgsType)
    }

    private fun buildServiceNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val killIntent = Intent(this, ApprovalActionReceiver::class.java).apply {
            action = ApprovalActionReceiver.ACTION_KILL_SWITCH
        }
        val killPending = PendingIntent.getBroadcast(
            this,
            101,
            killIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, RmdroidApp.CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_rmdroid_notif)
            .setContentTitle("rmdroid aktif")
            .setContentText("Terhubung keluar ke relay. Semua aksi sensitif butuh persetujuan.")
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.emergency_kill_switch), killPending)
            .build()
    }

    override fun onDestroy() {
        val isActiveInstance = synchronized(serviceLock) {
            if (activeServiceInstance === this) {
                activeServiceInstance = null
                isServiceRunning.set(false)
                true
            } else {
                false
            }
        }
        if (isActiveInstance) {
            RelayWebSocketClient.disconnectIfOwner(
                owner = this,
                reason = "Service destroyed",
                isKillSwitch = prefs.killSwitchActive
            )
            RelayWebSocketClient.detachHandlers(this)
            ScreenCaptureManager.release()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIF_ID = 1001
        const val ACTION_START = "id.rmdroid.app.service.START"
        const val ACTION_STOP = "id.rmdroid.app.service.STOP"
        const val ACTION_KILL_SWITCH = "id.rmdroid.app.service.KILL_SWITCH"
        const val ACTION_ATTACH_PROJECTION = "id.rmdroid.app.service.ATTACH_PROJECTION"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private val serviceLock = Any()

        @Volatile
        private var activeServiceInstance: RelayForegroundService? = null

        private val isServiceRunning = AtomicBoolean(false)

        fun start(context: Context) {
            val prefs = PreferencesStore(context)
            val url = prefs.relayUrl
            val token = prefs.phoneToken
            val deviceId = prefs.getOrCreateDeviceId()
            if (isServiceRunning.get() && RelayWebSocketClient.isActiveFor(url, token, deviceId)) {
                return
            }
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            RelayWebSocketClient.disconnect("Stopped by user", isKillSwitch = false)
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun triggerEmergencyKillSwitch(context: Context) {
            val prefs = PreferencesStore(context)
            prefs.killSwitchActive = true
            ApprovalManager.cancelAll(context, ApprovalDecision.DENIED)
            RelayWebSocketClient.disconnect("Emergency kill switch activated", isKillSwitch = true)
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_KILL_SWITCH
            }
            runCatching { context.startService(intent) }
        }

        fun attachMediaProjection(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, RelayForegroundService::class.java).apply {
                action = ACTION_ATTACH_PROJECTION
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
