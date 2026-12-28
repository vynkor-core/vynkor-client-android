package dev.vynkor.agent

import android.content.Intent
import android.text.format.DateUtils
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import dev.vynkor.agent.agent.Chat
import dev.vynkor.agent.agent.ChatStore
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.agent.Project
import dev.vynkor.agent.agent.ProjectFilesStore
import dev.vynkor.agent.agent.ProjectStore

/** Menus and dialogs of saved chats and projects: rename, move, export, delete. */
internal class ChatLibraryActions(
    private val activity: AppCompatActivity,
    private val host: Host,
) {

    /** The screen that shows the chats; the open one may be among those changed. */
    interface Host {
        val profile: HostProfile?
        fun refreshChatList()
        fun onProjectCreated()
        fun onChatMoved(chatId: String, projectId: String)
        fun onChatPinned(chatId: String, pinned: Boolean)
        fun onChatRenamed(chatId: String, title: String)
        fun onChatDeleted(chatId: String)
    }

    /** Long-press on a project row: files / rename / delete. */
    fun showProjectMenu(project: Project) {
        val active = host.profile ?: return
        ActionSheet(activity, project.name)
            .row(R.drawable.ic_file, R.string.project_files_menu) {
                ProjectFilesActivity.start(activity, active.id, project.id, project.name)
            }
            .row(R.drawable.ic_edit, R.string.rename_chat) {
                activity.askText(R.string.rename_project, R.string.project_name_hint, project.name) { name ->
                    if (name.isNotBlank()) {
                        ProjectStore.rename(activity, active.id, project.id, name)
                        host.refreshChatList()
                    }
                }
            }
            .danger(R.drawable.ic_delete, R.string.delete_project) { confirmDelete(active, project) }
            .show()
    }

    private fun confirmDelete(active: HostProfile, project: Project) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.delete_project)
            .setMessage(R.string.delete_project_confirm)
            .setPositiveButton(R.string.delete_chat) { _, _ ->
                ProjectStore.delete(activity, active.id, project.id)
                ProjectFilesStore.deleteProjectDir(activity, active.id, project.id)
                ChatStore.clearProject(activity, active.id, project.id)
                host.refreshChatList()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun showNewProjectDialog() {
        val active = host.profile ?: return
        activity.askText(R.string.new_project, R.string.project_name_hint) { name ->
            if (name.isNotBlank()) {
                ProjectStore.save(activity, active.id, Project(name = name))
                host.onProjectCreated()
            }
        }
    }

    fun showChatMenu(target: Chat) {
        val project = host.profile?.let { ProjectStore.list(activity, it.id) }.orEmpty().firstOrNull { it.id == target.projectId }
        val count = target.messages.size
        val about = activity.resources.getQuantityString(
            R.plurals.chat_about_fmt, count, count,
            DateUtils.formatDateTime(activity, target.updatedAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME),
        )
        ActionSheet(activity, target.title.ifBlank { activity.getString(R.string.new_chat) }, about.takeIf { count > 0 })
            .quick(R.drawable.ic_pin, if (target.pinned) R.string.unpin_chat else R.string.action_pin) { togglePin(target) }
            .quick(R.drawable.ic_edit, R.string.action_name) { renameChat(target) }
            .quick(R.drawable.ic_share, R.string.action_share) { exportChat(target) }
            .row(R.drawable.ic_folder, R.string.move_to_project, project?.name) { moveToProjectDialog(target) }
            .row(R.drawable.ic_copy, R.string.chat_duplicate) { duplicateChat(target) }
            .danger(R.drawable.ic_delete, R.string.action_delete_chat) { confirmDelete(target) }
            .show()
    }

    fun togglePin(target: Chat) {
        host.profile?.let { ChatStore.setPinned(activity, it.id, target.id, !target.pinned) }
        host.onChatPinned(target.id, !target.pinned)
        host.refreshChatList()
    }

    /** Twin of [target]: same project and content, fresh ids everywhere. */
    private fun duplicateChat(target: Chat) {
        val active = host.profile ?: return
        if (ChatStore.cloneChat(activity, active.id, target.id) != null) {
            Snackbar.make(
                activity.findViewById(android.R.id.content),
                R.string.chat_duplicated,
                Snackbar.LENGTH_SHORT,
            ).show()
        }
        host.refreshChatList()
    }

    private fun exportChat(target: Chat) {
        val title = target.title.ifBlank { activity.getString(R.string.new_chat) }
        val markdown = buildString {
            append("# ").appendLine(title)
            target.messages.forEach { message ->
                appendLine()
                val who = when (message.role) {
                    "user" -> activity.getString(R.string.export_role_user)
                    "error" -> activity.getString(R.string.export_role_error)
                    else -> activity.getString(R.string.export_role_ai)
                }
                appendLine("**$who:**")
                appendLine()
                appendLine(message.content)
            }
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, markdown)
        }
        activity.startActivity(Intent.createChooser(send, activity.getString(R.string.export_chat)))
    }

    private fun moveToProjectDialog(target: Chat) {
        val active = host.profile ?: return
        val projects = ProjectStore.list(activity, active.id)
        val labels = mutableListOf(activity.getString(R.string.no_project_item))
        labels.addAll(projects.map { it.name })
        val ids = mutableListOf<String?>(null)
        ids.addAll(projects.map { it.id })
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.move_to_project)
            .setItems(labels.toTypedArray()) { _, which ->
                ChatStore.moveToProject(activity, active.id, target.id, ids[which])
                host.onChatMoved(target.id, ids[which].orEmpty())
                host.refreshChatList()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun renameChat(target: Chat) {
        activity.askText(R.string.rename_chat, R.string.rename_chat_hint, target.title) { title ->
            host.profile?.let { ChatStore.rename(activity, it.id, target.id, title) }
            host.onChatRenamed(target.id, title)
            host.refreshChatList()
        }
    }

    fun confirmDelete(target: Chat) {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.delete_chat)
            .setMessage(R.string.delete_chat_confirm)
            .setPositiveButton(R.string.delete_chat) { _, _ ->
                host.profile?.let { ChatStore.delete(activity, it.id, target.id) }
                host.onChatDeleted(target.id)
                host.refreshChatList()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
