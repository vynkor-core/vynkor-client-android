package dev.vynkor.agent

import android.content.Intent
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.vynkor.agent.agent.Chat
import dev.vynkor.agent.agent.ChatStore
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.agent.ProfileStore
import dev.vynkor.agent.agent.ProjectStore
import dev.vynkor.agent.agent.SecurityStore
import dev.vynkor.agent.databinding.ActivityChatBinding
import dev.vynkor.agent.databinding.ItemProjectRowBinding

/** The history panel's content: host name, search, projects and the chat list. */
internal class ChatDrawer(
    private val activity: AppCompatActivity,
    private val binding: ActivityChatBinding,
    private val library: ChatLibraryActions,
    private val profile: () -> HostProfile?,
    private val openChatId: () -> String,
    onOpen: (chat: Chat, matchedMessageId: String?) -> Unit,
    private val onSwitchHost: (profileId: String) -> Unit,
) {

    /** Chat-search text; blank = search off (plain list). */
    var searchQuery: String = ""
        private set

    private val adapter = ChatListAdapter(
        onOpen = onOpen,
        onLongPress = { library.showChatMenu(it) },
    )

    init {
        binding.addProject.setOnClickListener { library.showNewProjectDialog() }
        binding.drawerSections.setOnCheckedStateChangeListener { _, _ -> showSection() }
        binding.searchToggle.setOnClickListener { toggleSearch() }
        val chats = binding.drawerChats
        chats.layoutManager = LinearLayoutManager(activity)
        chats.adapter = adapter
        ChatSwipe.attach(
            chats,
            chatAt = { pos -> (adapter.currentList.getOrNull(pos) as? DrawerItem.ChatEntry)?.row?.chat },
            onPin = { library.togglePin(it) },
            onDeleteAsk = { library.confirmDelete(it) },
        )
        // Title + message contents.
        binding.drawerSearch.doAfterTextChanged { text ->
            searchQuery = text?.toString().orEmpty()
            refresh()
        }
        binding.drawerSearch.setOnEditorActionListener { v, _, _ ->
            v.clearFocus()
            false
        }
    }

    /** The text watcher refreshes the list with [query]. */
    fun search(query: String) {
        binding.drawerSearchLayout.isVisible = query.isNotEmpty()
        binding.drawerSearch.setText(query)
        binding.drawerSearch.setSelection(query.length)
    }

    private fun toggleSearch() {
        val open = !binding.drawerSearchLayout.isVisible
        if (!open) {
            search("")
            WindowCompat.getInsetsController(activity.window, binding.drawerSearch).hide(WindowInsetsCompat.Type.ime())
            return
        }
        // the search is in the chats
        binding.sectionChats.isChecked = true
        binding.drawerSearchLayout.isVisible = true
        binding.drawerSearch.requestFocus()
        WindowCompat.getInsetsController(activity.window, binding.drawerSearch).show(WindowInsetsCompat.Type.ime())
    }

    private fun showSection() {
        val projects = binding.sectionProjects.isChecked
        if (projects && binding.drawerSearchLayout.isVisible) search("")
        binding.projectsPane.isVisible = projects
        binding.drawerChats.isVisible = !projects
        val shown = if (projects) binding.projectsPane else binding.drawerChats
        shown.alpha = 0f
        shown.animate().alpha(1f).setDuration(180).start()
        refresh()
    }

    fun refresh() {
        val active = profile()
        binding.drawerProfileName.text =
            if (active == null) activity.getString(R.string.no_profile)
            else active.name.ifBlank { activity.getString(R.string.unnamed_profile) }
        binding.drawerHost.setOnClickListener { showHostSwitcher() }
        binding.lockNow.isVisible = SecurityStore.get(activity).enabled
        renderProjectRows()
        val query = searchQuery.trim()
        val filtered = if (active == null || query.isEmpty()) {
            if (active == null) emptyList() else ChatStore.list(activity, active.id)
        } else {
            ChatStore.search(activity, active.id, query)
        }
        binding.searchEmpty.setText(
            when {
                query.isNotEmpty() -> R.string.no_search_results
                active == null -> R.string.no_host_body
                else -> R.string.chat_history_empty
            },
        )
        binding.searchEmpty.visibility = if (filtered.isEmpty() && binding.drawerChats.isVisible) View.VISIBLE else View.GONE
        // a chat just pinned goes above the first row: a list at its top stays there
        val atTop = !binding.drawerChats.canScrollVertically(-1)
        adapter.submit(filtered, query = query.ifEmpty { null }, selectedId = openChatId()) {
            if (atTop) binding.drawerChats.scrollToPosition(0)
        }
    }

    /**
     * Tap the profile name in the drawer: pick another paired host without
     * leaving the chat. Switching stops the old agent and starts a new one
     * bound to the selected profile.
     */
    fun showHostSwitcher() {
        val profiles = ProfileStore.list(activity)
        if (profiles.isEmpty()) {
            activity.startActivity(Intent(activity, HostsActivity::class.java))
            return
        }
        val activeId = profile()?.id
        val labels = mutableListOf(activity.getString(R.string.hosts_manage_row)).also { list ->
            profiles.forEach { list += it.name.ifBlank { activity.getString(R.string.unnamed_profile) } }
        }
        val ids = mutableListOf<String?>("manage").also { list ->
            profiles.forEach { list += it.id }
        }
        val checked = ids.indexOf(activeId).coerceAtLeast(0)
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.hosts_title)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                when (val id = ids[which]) {
                    "manage" -> activity.startActivity(Intent(activity, HostsActivity::class.java))
                    null -> Unit
                    else -> {
                        if (id != activeId) onSwitchHost(id)
                    }
                }
            }
            .show()
    }

    fun showProjects() {
        binding.sectionProjects.isChecked = true
    }

    private fun renderProjectRows() {
        val active = profile()
        val projects = if (active == null) emptyList() else ProjectStore.list(activity, active.id)
        val inflater = activity.layoutInflater
        val title = activity.getString(R.string.projects_title)
        binding.sectionProjects.text = if (projects.isEmpty()) title else "$title ${projects.size}"
        binding.projectRows.removeAllViews()
        projects.forEach { project ->
            val row = ItemProjectRowBinding.inflate(inflater, binding.projectRows, false)
            row.projectName.text = project.name.ifBlank { activity.getString(R.string.unnamed_profile) }
            val chats = ChatStore.list(activity, active?.id.orEmpty()).count { it.projectId == project.id }
            row.projectCount.text = chats.toString()
            row.root.setOnClickListener {
                activity.startActivity(ProjectChatsActivity.intent(activity, active?.id.orEmpty(), project.id, project.name))
            }
            row.root.setOnLongClickListener { library.showProjectMenu(project); true }
            binding.projectRows.addView(row.root)
        }
    }
}
