package dev.vynkor.agent

import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.vynkor.agent.agent.AgentHolder
import dev.vynkor.agent.agent.AiClient
import dev.vynkor.agent.agent.ChatAlerts
import dev.vynkor.agent.agent.ChatRequests
import dev.vynkor.agent.agent.ChatRequests.Reply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The agent's «allow this tool?» prompt and the list of recent decisions. */
internal class AgentApprovals(
    private val activity: AppCompatActivity,
    private val completion: ChatCompletion,
    private val profileId: () -> String?,
    private val run: (profileId: String, chatId: String, call: () -> Reply) -> Unit,
) {

    private var confirmDialog: AlertDialog? = null
    private var historyDialog: AlertDialog? = null

    /**
     * The agent halted before a tool marked requires_confirmation. The
     * prompt stays parked in [ChatRequests] until answered, so a dialog that
     * rotation dismissed is shown again instead of stalling the goal.
     */
    fun showPending() {
        val pending = ChatRequests.pendingConfirm ?: return
        if (activity.isFinishing || activity.isDestroyed || confirmDialog?.isShowing == true) return
        fun resume(approve: Boolean) {
            confirmDialog = null
            // Offline: keep the confirm parked so the next screen asks again
            // instead of the goal stalling host-side forever.
            val agent = AgentHolder.agent ?: run { activity.snack(activity.getString(R.string.not_connected)); return }
            val taken = ChatRequests.takeConfirm(pending.confirm.goalId, pending.confirm.approvalStep) ?: return
            ChatAlerts.seen(activity, taken.chatId)
            run(taken.profileId, taken.chatId) { completion.resume(agent, taken.confirm, approve) }
        }
        confirmDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(ApprovalText.title(activity, pending.confirm.tool))
            .setMessage(ApprovalText.body(activity, pending.confirm.tool, pending.confirm.params))
            .setCancelable(false)
            .setPositiveButton(R.string.agent_confirm_allow) { _, _ -> resume(true) }
            .setNegativeButton(R.string.agent_confirm_deny) { _, _ -> resume(false) }
            .show()
    }

    fun showHistory() {
        val agent = AgentHolder.agent
        val host = profileId()
        if (agent == null || host == null || !AgentHolder.connectionState.value) {
            activity.snack(activity.getString(R.string.not_connected))
            return
        }
        historyDialog?.dismiss()
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.approval_history)
            .setMessage(R.string.approval_loading)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.approval_refresh) { _, _ -> showHistory() }
            .show()
        historyDialog = dialog
        val job = activity.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { AiClient.recentApprovals(agent) { isActive && AgentHolder.agent === agent } }
            }
            if (!dialog.isShowing || profileId() != host || AgentHolder.agent !== agent) {
                dialog.dismiss()
                return@launch
            }
            val page = result.getOrNull()
            if (page == null) {
                dialog.setMessage(activity.getString(R.string.approval_unavailable))
                return@launch
            }
            val header = activity.getString(when {
                page.partial -> R.string.approval_partial
                page.entries.isEmpty() -> R.string.approval_empty
                else -> R.string.approval_scope
            })
            val format = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
            dialog.setMessage(buildString {
                append(header)
                for (entry in page.entries) {
                    val label = when (entry.decision) {
                        AiClient.Decision.PENDING -> R.string.approval_pending
                        AiClient.Decision.DECLINED -> R.string.approval_denied
                        AiClient.Decision.ALLOWED -> R.string.approval_allowed
                        AiClient.Decision.FAILED -> R.string.approval_failed
                        AiClient.Decision.UNKNOWN -> R.string.approval_unknown
                    }
                    append("\n\n").append(activity.getString(label))
                    if (entry.updated > 0) append(" · ").append(format.format(java.util.Date(entry.updated)))
                    append("\n").append(entry.tool)
                }
            })
        }
        dialog.setOnDismissListener {
            job.cancel()
            if (historyDialog === dialog) historyDialog = null
        }
    }

    fun dismissHistory() {
        historyDialog?.dismiss()
    }

    fun dismissPending() {
        confirmDialog?.dismiss()
        confirmDialog = null
    }
}
