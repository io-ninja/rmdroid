package id.rmdroid.app.approval

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import id.rmdroid.app.protocol.ApprovalDecision
import id.rmdroid.app.service.RelayForegroundService

class ApprovalActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_APPROVE -> {
                val commandId = intent.getStringExtra(EXTRA_COMMAND_ID) ?: return
                ApprovalManager.resolve(context, commandId, ApprovalDecision.APPROVED)
            }
            ACTION_DENY -> {
                val commandId = intent.getStringExtra(EXTRA_COMMAND_ID) ?: return
                ApprovalManager.resolve(context, commandId, ApprovalDecision.DENIED)
            }
            ACTION_KILL_SWITCH -> {
                RelayForegroundService.triggerEmergencyKillSwitch(context)
            }
        }
    }

    companion object {
        const val ACTION_APPROVE = "id.rmdroid.app.ACTION_APPROVE"
        const val ACTION_DENY = "id.rmdroid.app.ACTION_DENY"
        const val ACTION_KILL_SWITCH = "id.rmdroid.app.ACTION_KILL_SWITCH"
        const val EXTRA_COMMAND_ID = "extra_command_id"
    }
}
