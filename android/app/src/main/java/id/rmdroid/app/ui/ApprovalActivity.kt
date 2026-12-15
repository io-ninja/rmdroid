package id.rmdroid.app.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import id.rmdroid.app.approval.ApprovalManager
import id.rmdroid.app.databinding.ActivityApprovalBinding
import id.rmdroid.app.protocol.ApprovalDecision

class ApprovalActivity : AppCompatActivity() {

    private lateinit var binding: ActivityApprovalBinding
    private var commandId: String = ""
    private var resolved: Boolean = false
    private var countDownTimer: CountDownTimer? = null

    private val dismissReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val targetId = intent.getStringExtra(EXTRA_COMMAND_ID)
            if (targetId == commandId) {
                resolved = true
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        binding = ActivityApprovalBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setFinishOnTouchOutside(false)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                submitDecision(ApprovalDecision.DENIED)
            }
        })

        ContextCompat.registerReceiver(
            this,
            dismissReceiver,
            IntentFilter(ACTION_DISMISS_APPROVAL),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        bindFromIntent(intent)

        binding.btnApprove.setOnClickListener {
            submitDecision(ApprovalDecision.APPROVED)
        }
        binding.btnDeny.setOnClickListener {
            submitDecision(ApprovalDecision.DENIED)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        bindFromIntent(intent)
    }

    private fun bindFromIntent(intent: Intent) {
        commandId = intent.getStringExtra(EXTRA_COMMAND_ID).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "Permintaan Aksi"
        val summary = intent.getStringExtra(EXTRA_SUMMARY) ?: "-"
        val timeoutMs = intent.getLongExtra(EXTRA_TIMEOUT_MS, 30_000L)

        if (commandId.isBlank()) {
            finish()
            return
        }

        resolved = false
        binding.txtApprovalTitle.text = title
        binding.txtApprovalDetails.text = summary

        countDownTimer?.cancel()
        countDownTimer = object : CountDownTimer(timeoutMs, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val secs = (millisUntilFinished / 1000L) + 1
                binding.txtApprovalCountdown.text = "Otomatis ditolak dalam $secs detik"
            }

            override fun onFinish() {
                submitDecision(ApprovalDecision.TIMEOUT)
            }
        }.start()
    }

    private fun submitDecision(decision: ApprovalDecision) {
        if (resolved) return
        resolved = true
        countDownTimer?.cancel()
        if (commandId.isNotBlank()) {
            ApprovalManager.resolve(this, commandId, decision)
        }
        finish()
    }

    override fun onDestroy() {
        countDownTimer?.cancel()
        runCatching { unregisterReceiver(dismissReceiver) }
        if (!resolved && commandId.isNotBlank()) {
            ApprovalManager.resolve(this, commandId, ApprovalDecision.DENIED)
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_DISMISS_APPROVAL = "id.rmdroid.app.ACTION_DISMISS_APPROVAL"
        const val EXTRA_COMMAND_ID = "extra_command_id"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_SUMMARY = "extra_summary"
        const val EXTRA_TIMEOUT_MS = "extra_timeout_ms"
    }
}
