package dev.vynkor.agent

import android.content.Intent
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
        val options = arrayOf(
            activity.getString(R.string.project_files_menu),
            activity.getString(R.string.rename_chat),
            activity.getString(R.string.delete_chat),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(project.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> ProjectFilesActivity.start(activity, active.id, project.id, project.name)
                    1 -> activity.askText(R.string.rename_project, R.string.project_name_hint, project.name) { name ->
                        if (name.isNotBlank()) {
                            ProjectStore.rename(activity, active.id, project.id, name)
                            host.refreshChatList()
                        }
                    }
                    2 -> MaterialAlertDialogBuilder(activity)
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
            }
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
        val options = arrayOf(
            activity.getString(if (target.pinned) R.string.unpin_chat else R.string.pin_chat),
            activity.getString(R.string.rename_chat),
            activity.getString(R.string.chat_duplicate),
            activity.getString(R.string.move_to_project),
            activity.getString(R.string.export_chat),
            activity.getString(R.string.delete_chat),
        )
        MaterialAlertDialogBuilder(activity)
            .setTitle(target.title.ifBlank { activity.getString(R.string.new_chat) })
            .setItems(options) { _, which ->
                when (which) {
                    0 -> togglePin(target)
                    1 -> renameChat(target)
                    2 -> duplicateChat(target)
                    3 -> moveToProjectDialog(target)
                    4 -> exportChat(target)
                    5 -> confirmDelete(target)
                }
            }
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
