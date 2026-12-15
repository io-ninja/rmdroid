package id.rmdroid.app.approval

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import id.rmdroid.app.R
import id.rmdroid.app.RmdroidApp
import id.rmdroid.app.protocol.ActionPolicy
import id.rmdroid.app.protocol.ApprovalDecision
import id.rmdroid.app.ui.ApprovalActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

object ApprovalManager {

    private data class PendingApproval(
        val commandId: String,
        val notifId: Int,
        val deferred: CompletableDeferred<ApprovalDecision>
    )

    private val pending = ConcurrentHashMap<String, PendingApproval>()

    suspend fun requestApproval(
        context: Context,
        commandId: String,
        action: String,
        params: JSONObject,
        timeoutMs: Long
    ): ApprovalDecision {
        val safeTimeoutMs = timeoutMs.coerceIn(3_000L, 60_000L)
        val notifId = (commandId.hashCode() and 0x0FFFFFFF) + 2000
        val deferred = CompletableDeferred<ApprovalDecision>()
        pending[commandId] = PendingApproval(commandId, notifId, deferred)

        val title = ActionPolicy.humanLabel(action)
        val summary = ActionPolicy.summarizeParams(action, params)

        showApprovalPrompt(context, commandId, notifId, title, summary, safeTimeoutMs)

        val decision = withTimeoutOrNull(safeTimeoutMs) {
            deferred.await()
        } ?: ApprovalDecision.TIMEOUT

        cleanup(context, commandId, notifId)
        return decision
    }

    fun resolve(context: Context, commandId: String, decision: ApprovalDecision) {
        val item = pending.remove(commandId) ?: return
        item.deferred.complete(decision)
        cancelNotification(context, item.notifId)
        broadcastDismiss(context, commandId)
    }

    fun cancelCommand(context: Context, commandId: String) {
        resolve(context, commandId, ApprovalDecision.CANCELLED)
    }

    fun cancelAll(context: Context, decision: ApprovalDecision = ApprovalDecision.DENIED) {
        val keys = pending.keys.toList()
        keys.forEach { id -> resolve(context, id, decision) }
    }

    private fun showApprovalPrompt(
        context: Context,
        commandId: String,
        notifId: Int,
        title: String,
        summary: String,
        timeoutMs: Long
    ) {
        val dialogIntent = Intent(context, ApprovalActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(ApprovalActivity.EXTRA_COMMAND_ID, commandId)
            putExtra(ApprovalActivity.EXTRA_TITLE, title)
            putExtra(ApprovalActivity.EXTRA_SUMMARY, summary)
            putExtra(ApprovalActivity.EXTRA_TIMEOUT_MS, timeoutMs)
        }

        // Launch popup Activity directly (works when app in foreground or overlay permission granted)
        runCatching {
            context.startActivity(dialogIntent)
        }

        // Also post a high-priority heads-up + fullScreenIntent notification with Approve/Deny buttons
        val fullScreenPending = PendingIntent.getActivity(
            context,
            notifId,
            dialogIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val approveIntent = Intent(context, ApprovalActionReceiver::class.java).apply {
            action = ApprovalActionReceiver.ACTION_APPROVE
            putExtra(ApprovalActionReceiver.EXTRA_COMMAND_ID, commandId)
        }
        val approvePending = PendingIntent.getBroadcast(
            context,
            notifId + 1,
            approveIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val denyIntent = Intent(context, ApprovalActionReceiver::class.java).apply {
            action = ApprovalActionReceiver.ACTION_DENY
            putExtra(ApprovalActionReceiver.EXTRA_COMMAND_ID, commandId)
        }
        val denyPending = PendingIntent.getBroadcast(
            context,
            notifId + 2,
            denyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, RmdroidApp.CHANNEL_APPROVAL)
            .setSmallIcon(R.drawable.ic_rmdroid_notif)
            .setContentTitle("Izin rmdroid: $title")
            .setContentText(summary.replace("\n", " | "))
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(false)
            .setOngoing(true)
            .setTimeoutAfter(timeoutMs)
            .setContentIntent(fullScreenPending)
            .setFullScreenIntent(fullScreenPending, true)
            .addAction(0, context.getString(R.string.btn_deny), denyPending)
            .addAction(0, context.getString(R.string.btn_approve), approvePending)
            .build()

        val nm = context.getSystemService(NotificationManager::class.java)
        nm?.notify(notifId, notification)
    }

    private fun cleanup(context: Context, commandId: String, notifId: Int) {
        pending.remove(commandId)
        cancelNotification(context, notifId)
        broadcastDismiss(context, commandId)
    }

    private fun cancelNotification(context: Context, notifId: Int) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm?.cancel(notifId)
    }

    private fun broadcastDismiss(context: Context, commandId: String) {
        val intent = Intent(ApprovalActivity.ACTION_DISMISS_APPROVAL).apply {
            setPackage(context.packageName)
            putExtra(ApprovalActivity.EXTRA_COMMAND_ID, commandId)
        }
        context.sendBroadcast(intent)
    }
}
