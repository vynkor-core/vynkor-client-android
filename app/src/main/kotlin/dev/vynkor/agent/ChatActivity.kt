package dev.vynkor.agent

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import dev.vynkor.agent.agent.AiContext
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.databinding.ActivityChatBinding
import dev.vynkor.agent.databinding.ItemProjectRowBinding
import dev.vynkor.agent.agent.AgentHolder
import dev.vynkor.agent.agent.HostStatus
import dev.vynkor.agent.agent.AgentService
import dev.vynkor.agent.agent.AiAgent
import dev.vynkor.agent.agent.AiClient
import dev.vynkor.agent.agent.AiException
import dev.vynkor.agent.agent.AiModel
import dev.vynkor.agent.agent.Attachment
import dev.vynkor.agent.agent.AttachmentStore
import dev.vynkor.agent.agent.Chat
import dev.vynkor.agent.agent.ChatMessage
import dev.vynkor.agent.agent.ChatRequests
import dev.vynkor.agent.agent.ChatRequests.Reply
import dev.vynkor.agent.agent.ChatStore
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.agent.ProfileStore
import dev.vynkor.agent.agent.Project
import dev.vynkor.agent.agent.ProjectFilesStore
import dev.vynkor.agent.agent.ProjectStore
import dev.vynkor.agent.agent.SttEngine
import dev.vynkor.agent.agent.TtsEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar

/**
 * ACTION_IMAGE_CAPTURE with the output-URI grants spelled out. Android 17
 * stops granting them implicitly (enforced for apps targeting 18); without
 * the flags the camera app cannot write the photo into our FileProvider.
 */
private class TakePictureWithGrants : ActivityResultContracts.TakePicture() {
    override fun createIntent(context: Context, input: Uri): Intent =
        super.createIntent(context, input).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
}

class ChatActivity : AppCompatActivity() {

    private lateinit var adapter: ChatAdapter
    private lateinit var drawerAdapter: ChatListAdapter
    private lateinit var historyPanel: ChatHistoryPanel
    private lateinit var binding: ActivityChatBinding
    private var profile: HostProfile? = null
    private lateinit var chat: Chat

    /**
     * A request is in flight. It lives in [ChatRequests], not here, so a
     * rotation mid-request no longer drops the host's reply.
     */
    private val busy: Boolean get() = ChatRequests.inFlight.value != null

    private val replyListener = ChatRequests.Listener { profileId, chatId, reply ->
        onReply(profileId, chatId, reply)
    }
    private var tts: TtsEngine? = null

    private var hostModels: List<AiModel> = emptyList()
    private var hostAgents: List<AiAgent> = emptyList()

    private lateinit var dictation: DictationController

    private val pendingAttachments = mutableListOf<Attachment>()

    private val mediaPicker =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            uri?.let { addPendingAttachment(it, null, null) }
        }

    private val filePicker =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            uris?.forEach { uri -> addPendingAttachment(uri, null, null) }
        }

    private var pendingCameraFile: java.io.File? = null

    private var pendingAutoAction: String? = null

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) launchCameraCapture() else snack(R.string.camera_denied)
        }

    private val cameraLauncher =
        registerForActivityResult(TakePictureWithGrants()) { ok ->
            val file = pendingCameraFile
            pendingCameraFile = null
            if (ok && file != null && file.length() > 0) {
                addPendingAttachment(
                    Uri.fromFile(file),
                    displayName = "photo_${System.currentTimeMillis() / 1000}.jpg",
                    mimeHint = "image/jpeg",
                ) { runCatching { file.delete() } }
            }
        }

    /** Set when the host-stream flow asked for RECORD_AUDIO and is waiting. */
    @Volatile
    private var pendingHostStream = false

    private val connection = HostConnectionStarter(this)

    private var typingJob: Job? = null

    /**
     * Unsent composer text per chat id — switching conversations no longer
     * loses what was typed. Bounded: oldest drafts evicted beyond the cap.
     */
    private val drafts = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > DRAFT_CACHE_LIMIT
    }

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (pendingHostStream) {
                    pendingHostStream = false
                    toggleHostStream()
                } else {
                    dictation.start()
                }
            } else {
                pendingHostStream = false
                snack(R.string.mic_permission_denied)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppPrefs.applyTheme(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        dictation = DictationController(
            scope = lifecycleScope,
            source = LocalDictationSource(SttEngine.get(this)),
            readDraft = { binding.input.text?.toString().orEmpty() },
            readCursor = { binding.input.selectionStart },
            writeDraft = {
                binding.input.setText(it.text)
                binding.input.setSelection(it.cursor)
            },
            onPhase = { phase ->
                if (phase == DictationController.Phase.LISTENING ||
                    phase == DictationController.Phase.RECOGNIZING
                ) hapticTick()
                renderVoiceStatus()
            },
            onIssue = { issue ->
                when (issue) {
                    DictationController.Issue.MODEL_UNAVAILABLE -> snack(R.string.stt_not_ready)
                    DictationController.Issue.MICROPHONE_FAILED -> snack(R.string.mic_start_failed)
                    DictationController.Issue.SESSION_LIMIT -> snack(R.string.mic_session_limit, Snackbar.LENGTH_LONG)
                    DictationController.Issue.NO_SPEECH -> snack(R.string.voice_no_speech)
                }
            },
        )

        profile = ProfileStore.active(this)
        chat = Chat()
        pendingAutoAction = if (savedInstanceState == null) {
            intent?.getStringExtra(EXTRA_AUTO_ACTION)
        } else {
            savedInstanceState.getString(STATE_PENDING_AUTO_ACTION)
        }

        historyPanel = ChatHistoryPanel(binding, onBackPressedDispatcher)
        bindPrimaryNavigation(binding.root, binding.primaryNavigation.root, R.id.home_chats) {
            toggleHistory()
        }
        val toolbar = binding.toolbar
        refreshTitle()
        refreshModelChip()
        if (historyPanel.isSideBySide) {
            toolbar.setNavigationIcon(R.drawable.ic_back)
            toolbar.setNavigationContentDescription(R.string.back)
            toolbar.setNavigationOnClickListener { finish() }
        } else {
            toolbar.setNavigationOnClickListener { toggleHistory() }
        }
        toolbar.setOnClickListener { showModelPicker() }

        val list = binding.messages
        val input = binding.input

        adapter = ChatAdapter(
            onUserLongPress = { message, anchor -> showUserMessageMenu(message, anchor) },
            onCopy = { copyMessage(it) },
            onMore = { message, anchor -> showAssistantMoreMenu(message, anchor) },
            onSpeak = { toggleSpeak(it) },
            onTypingTap = { skipTypewriter() },
            onAttachmentTap = { chatId, attachment -> openAttachment(chatId, attachment) },
            onRetry = { retryAfterError(it) },
        )
        adapter.liveId = liveMessageId
        list.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        list.adapter = adapter
        // Typewriter ticks rebind via payload; change cross-fades would flicker.
        (list.itemAnimator as? DefaultItemAnimator)?.apply {
            supportsChangeAnimations = false
            addDuration = 200
            changeDuration = 0
        }
        adapter.submit(chat.messages)

        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                updateScrollDownButton()
            }
        })
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() {
                list.post { updateScrollDownButton() }
            }

            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                list.post { updateScrollDownButton() }
            }
        })
        binding.scrollDown.setOnClickListener {
            if (adapter.itemCount > 0) list.smoothScrollToPosition(adapter.itemCount - 1)
        }

        // Single composer action slot: mic when empty/dictating, send when
        // there is text to send. Same position, icon swaps.
        binding.composerAction.setOnClickListener {
            when {
                dictation.inProgress -> toggleDictation()
                busy -> abortGeneration()
                AgentHolder.micStreaming.value -> toggleHostStream()
                input.text?.isNotBlank() == true || pendingAttachments.isNotEmpty() -> sendMessage(input)
                else -> toggleDictation()
            }
        }
        binding.composerAction.setOnLongClickListener {
            if (!dictation.inProgress) {
                pendingHostStream = false
                toggleHostStream()
            }
            true
        }
        input.doAfterTextChanged {
            dictation.onDraftChanged(it)
            updateComposerButtons()
        }

        binding.attachButton.setOnClickListener { showAttachMenu() }

        binding.setUpHost.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }

        binding.approvalHistory.setOnClickListener { showApprovalHistory() }
        binding.newChat.setOnClickListener {
            loadChat(null)
            historyPanel.close()
        }
        projectsExpanded = AppPrefs.projectsExpanded(this)
        binding.addProject.setOnClickListener { showNewProjectDialog() }
        binding.projectsHeader.setOnClickListener { toggleProjects() }
        binding.lockNow.setOnClickListener {
            // Manual lock: drop the session flag and show the lock screen.
            AppLock.unlocked = false
            historyPanel.close()
            startActivity(Intent(this, LockActivity::class.java))
        }

        val drawerChats = binding.drawerChats
        drawerAdapter = ChatListAdapter(
            onOpen = { chat, matchId -> openChatFromDrawer(chat, matchId) },
            onLongPress = { showChatMenu(it) },
        )
        drawerChats.layoutManager = LinearLayoutManager(this)
        drawerChats.adapter = drawerAdapter
        ChatSwipe.attach(
            drawerChats,
            chatAt = { pos ->
                (drawerAdapter.currentList.getOrNull(pos) as? DrawerItem.ChatEntry)?.row?.chat
            },
            onPin = { target ->
                profile?.let {
                    ChatStore.setPinned(this, it.id, target.id, !target.pinned)
                }
                refreshChatList()
            },
            onDeleteAsk = { confirmDelete(it) },
        )

        // Drawer search: title + message contents, composed with the
        // selected project chip inside refreshChatList().
        binding.drawerSearch.doAfterTextChanged { text ->
            searchQuery = text?.toString().orEmpty()
            refreshChatList()
        }
        binding.drawerSearch.setOnEditorActionListener { v, _, _ ->
            v.clearFocus()
            false
        }

        updateHostState()
        refreshChatList()
        updateWelcome()
        if (intent?.getBooleanExtra(EXTRA_NEW_CHAT, false) == true &&
            savedInstanceState == null
        ) {
            chat = Chat()
            adapter.submit(chat.messages)
            refreshTitle()
            updateWelcome()
        }
        restoreState(savedInstanceState)
        WidgetSync.pushAll(this)
        intent?.getStringExtra(EXTRA_CHAT_ID)?.let { chatId ->
            profile?.let { p -> ChatStore.load(this, p.id, chatId) }?.let { loadChat(it) }
        }
        applySharedText(savedInstanceState == null)
        val showHistory = savedInstanceState?.getBoolean(STATE_HISTORY_VISIBLE)
            ?: intent.getBooleanExtra(EXTRA_SHOW_HISTORY, false)
        if (showHistory) historyPanel.open()
        autoConnect()

        val welcomeChips = binding.welcomeChips
        listOf(
            R.string.welcome_suggest_1,
            R.string.welcome_suggest_2,
            R.string.welcome_suggest_3,
        ).forEach { res ->
            welcomeChips.addView(
                Chip(ContextThemeWrapper(this, com.google.android.material.R.style.Widget_Material3_Chip_Suggestion)).apply {
                    text = getString(res)
                    isCheckable = false
                    setOnClickListener {
                        input.setText(text)
                        input.setSelection(input.text?.length ?: 0)
                    }
                }
            )
        }

        lifecycleScope.launch {
            AgentHolder.hostStatus.collect { st ->
                val colorRes = when (st) {
                    is HostStatus.Connected -> R.color.connected
                    is HostStatus.Connecting -> R.color.connecting
                    is HostStatus.Reconnecting -> R.color.connecting
                    is HostStatus.Unreachable -> R.color.unreachable
                    is HostStatus.Idle -> R.color.disconnected
                }
                binding.drawerStatusDot.backgroundTintList =
                    android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this@ChatActivity, colorRes))
                binding.drawerStatus.text =
                    if (st is HostStatus.Unreachable) getString(R.string.status_unreachable_fmt, st.reason.take(48))
                    else getString(
                        when (st) {
                            is HostStatus.Connected -> R.string.status_connected
                            is HostStatus.Connecting -> R.string.status_connecting
                            is HostStatus.Reconnecting -> R.string.status_reconnecting
                            else -> R.string.status_disconnected
                        }
                    )
                updateToolbarProgress()
                if (st is HostStatus.Connected) refreshHostAi()
            }
        }

        lifecycleScope.launch {
            AgentHolder.micStreaming.collect { renderVoiceStatus() }
        }

        binding.ttsStop.setOnClickListener { stopSpeaking() }

        // Replies (and the busy state) outlive this activity instance; a
        // recreated one picks both up here — plus any unanswered confirm.
        ChatRequests.attach(replyListener)
        lifecycleScope.launch {
            ChatRequests.inFlight.collect { setBusyUi() }
        }
        lifecycleScope.launch {
            ChatRequests.partial.collect { renderPartial(it) }
        }
        showPendingConfirm()
    }

    override fun onStart() {
        super.onStart()
        // App entry gate: fingerprint/device credential on cold start AND
        // after >= configured minutes in background (auto-relock).
        applyBiometricGate()
    }

    override fun onResume() {
        super.onResume()
        tryRunAutoAction()
        val current = ProfileStore.active(this)
        if (current?.id != profile?.id) {
            profile = current
            hostModels = emptyList()
            hostAgents = emptyList()
            AgentService.restartIfRunning(this)
            // Different host — its chats have nothing to do with the query.
            searchQuery = ""
            binding.drawerSearch.setText("")
            loadChat(null)
        } else {
            profile = current
        }
        refreshModelChip()
        updateHostState()
        refreshChatList()
        updateWelcome()
        autoConnect()
    }

    /** R-18: rotation recreates the activity — keep the open chat + draft. */
    private fun restoreState(state: Bundle?) {
        state?.getString(STATE_CHAT_ID)?.let { chatId ->
            // An unsent new chat is not in the store yet — keep its id, the
            // pending attachments below are filed under it.
            loadChat(profile?.let { p -> ChatStore.load(this, p.id, chatId) } ?: Chat(id = chatId))
        }
        state?.let { restorePendingAttachments(it) }
        state?.getString(STATE_DRAFT)?.let { draft ->
            binding.input.setText(draft)
            binding.input.setSelection(draft.length)
        }
        state?.getString(STATE_SEARCH)?.let { query ->
            // setText fires the watcher → refreshChatList() with the query.
            binding.drawerSearch.setText(query)
            binding.drawerSearch.setSelection(query.length)
        }
    }

    /** Share-into-app: text shared from other apps lands in the composer.
     *  Cold start only — a recreated activity must keep its restored draft. */
    private fun applySharedText(coldStart: Boolean) {
        if (!coldStart) return
        val shared = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> intent?.getStringExtra(EXTRA_PROMPT)
        }?.trim().orEmpty()
        if (shared.isEmpty()) return
        binding.input.setText(shared)
        binding.input.setSelection(shared.length)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_AUTO_ACTION, pendingAutoAction)
        outState.putBoolean(STATE_HISTORY_VISIBLE, !historyPanel.isSideBySide && historyPanel.isOpen)
        outState.putString(STATE_DRAFT, binding.input.text?.toString())
        outState.putString(STATE_CHAT_ID, chat.id)
        savePendingAttachments(outState)
        if (searchQuery.isNotBlank()) outState.putString(STATE_SEARCH, searchQuery)
    }

    override fun onStop() {
        approvalHistoryDialog?.dismiss()
        super.onStop()
        dictation.leaveComposer()
    }

    override fun onDestroy() {
        super.onDestroy()
        skipTypewriter()
        dictation.cancel()
        ChatRequests.detach(replyListener)
        confirmDialog?.dismiss()
        confirmDialog = null
        // Rotation keeps the unsent attachments (restored from the bundle).
        if (!isChangingConfigurations) discardPendingAttachments()
        if (AgentHolder.micStreaming.value) {
            // Leaving the chat ends the user's explicit streaming context.
            Thread({ AgentHolder.micSession?.stopSession("chat closed") }, "mic-session-stop")
                .apply { isDaemon = true }
                .start()
        }
        tts?.shutdown()
        tts = null
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_NEW_CHAT, false)) {
            loadChat(null)
        }
        if (intent.getBooleanExtra(EXTRA_SHOW_HISTORY, false)) historyPanel.open()
        intent.getStringExtra(EXTRA_AUTO_ACTION)?.let { pendingAutoAction = it }
        tryRunAutoAction()
    }

    /**
     * Widget tiles land here; the action fires only after the biometric gate
     * (AppLock.unlocked) so mic/camera never run behind the lock screen.
     */
    private fun tryRunAutoAction() {
        if (!AppLock.unlocked || connection.isAwaitingPermissions) return
        val action = pendingAutoAction ?: return
        pendingAutoAction = null
        when (action) {
            AUTO_VOICE -> if (profile != null) toggleDictation()
            AUTO_CAMERA -> ensureCameraPermissionThenCapture()
        }
    }

    private fun refreshTitle() {
        binding.toolbar.title =
            chat.title.ifBlank { getString(R.string.new_chat) }
    }

    /**
     * Toolbar subtitle = where the next message goes: "Agent" (host agent
     * plugin) or the model id (+ ai profile name when one is selected). One
     * function — the old model/agent pair overwrote each other's text.
     */
    private fun refreshModelChip() {
        val active = profile
        binding.toolbar.subtitle = when {
            active == null -> null
            active.usesAgent -> getString(R.string.chat_target_agent)
            else -> {
                val model = active.hostModel(hostModels)
                val agentId = active.aiAgent
                val name = if (agentId.isBlank()) null
                else hostAgents.firstOrNull { it.id == agentId }?.name ?: agentId
                listOfNotNull(model.ifBlank { null }, name).joinToString(" · ").ifBlank { null }
            }
        }
    }

    private fun refreshAgentChip() = refreshModelChip()

    /** Pull the host's model/agent lists (list_models/list_agents). */
    private fun refreshHostAi() {
        val agent = AgentHolder.agent ?: return
        val profileId = profile?.id ?: return
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { AiClient.listModels(agent) to AiClient.listAgents(agent) }
            }
            if (profile?.id != profileId || AgentHolder.agent !== agent) return@launch
            result.onSuccess { (models, agents) ->
                hostModels = models
                hostAgents = agents
                refreshModelChip()
            }.onFailure { e ->
                // R-24: silent getOrDefault left the user staring at stale/empty
                // lists with no hint why.
                Snackbar.make(
                    findViewById(android.R.id.content),
                    getString(R.string.host_ai_unavailable, e.message ?: ""),
                    Snackbar.LENGTH_LONG,
                ).setAction(R.string.retry) { refreshHostAi() }.show()
            }
        }
    }

    private fun updateHostState() {
        val hasProfile = profile != null
        binding.emptyState.visibility =
            if (hasProfile) View.GONE else View.VISIBLE
        binding.composerCard.visibility =
            if (hasProfile) View.VISIBLE else View.GONE
        if (!hasProfile) {
            binding.typing.visibility = View.GONE
            binding.listening.visibility = View.GONE
        }
    }

    private fun refreshChatList() {
        val active = profile
        binding.drawerProfileName.text =
            if (active == null) getString(R.string.no_profile)
            else active.name.ifBlank { getString(R.string.unnamed_profile) }
        binding.drawerProfileName.setOnClickListener { showHostSwitcher() }
        renderProjectRows()
        val query = searchQuery.trim()
        val filtered = if (active == null || query.isEmpty()) {
            if (active == null) emptyList() else ChatStore.list(this, active.id)
        } else {
            ChatStore.search(this, active.id, query)
        }
        binding.searchEmpty.setText(
            when {
                query.isNotEmpty() -> R.string.no_search_results
                active == null -> R.string.no_host_body
                else -> R.string.chat_history_empty
            },
        )
        binding.searchEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        drawerAdapter.submit(filtered, query = query.ifEmpty { null }, selectedId = chat.id)
    }

    /**
     * Tap the profile name in the drawer: pick another paired host without
     * leaving the chat. Switching stops the old agent and starts a new one
     * bound to the selected profile.
     */
    private fun showHostSwitcher() {
        val profiles = ProfileStore.list(this)
        if (profiles.isEmpty()) {
            startActivity(Intent(this, HostsActivity::class.java))
            return
        }
        val activeId = profile?.id
        val labels = mutableListOf(getString(R.string.hosts_manage_row)).also { list ->
            profiles.forEach { list += it.name.ifBlank { getString(R.string.unnamed_profile) } }
        }
        val ids = mutableListOf<String?>("manage").also { list ->
            profiles.forEach { list += it.id }
        }
        val checked = ids.indexOf(activeId).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.hosts_title)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                when (val id = ids[which]) {
                    "manage" -> startActivity(Intent(this, HostsActivity::class.java))
                    null -> Unit
                    else -> {
                        if (id != activeId) switchHost(id)
                    }
                }
            }
            .show()
    }

    private fun switchHost(profileId: String) {
        ProfileStore.setActive(this, profileId)
        profile = ProfileStore.active(this)
        hostModels = emptyList()
        hostAgents = emptyList()
        // One RESTART instead of stop()+start(): the two separate commands
        // raced (stopSelf() from the first could tear down the service the
        // second one was about to use).
        AgentService.restartIfRunning(this)
        searchQuery = ""
        binding.drawerSearch.setText("")
        loadChat(null)
        refreshModelChip()
        refreshAgentChip()
        updateHostState()
        refreshChatList()
        autoConnect()
    }

    // ------------------------------------------------------------- projects

    /** Drawer chat-search text; blank = search off (plain list). */
    private var searchQuery: String = ""

    /** Message to scroll to + pulse after the next loadChat (search open). */
    private var pendingHighlightMessageId: String? = null

    /** Projects section fold state survives restarts; read in onCreate. */
    private var projectsExpanded: Boolean = true

    private fun toggleProjects() {
        projectsExpanded = !projectsExpanded
        AppPrefs.setProjectsExpanded(this, projectsExpanded)
        renderProjectRows()
    }

    private fun renderProjectRows() {
        val active = profile
        val projects = if (active == null) emptyList() else ProjectStore.list(this, active.id)
        val inflater = LayoutInflater.from(this)
        binding.projectsTitle.text = getString(R.string.projects_title)
        binding.projectsCount.text = if (projects.isEmpty()) "" else getString(
            R.string.projects_count_fmt,
            projects.size,
        )
        binding.projectsArrow.animate().rotation(if (projectsExpanded) 180f else 0f).setDuration(150).start()
        binding.projectRows.visibility = if (projectsExpanded) View.VISIBLE else View.GONE
        binding.projectRows.removeAllViews()
        projects.forEach { project ->
            val row = ItemProjectRowBinding.inflate(inflater, binding.projectRows, false)
            row.projectName.text = project.name.ifBlank { getString(R.string.unnamed_profile) }
            val chats = ChatStore.list(this, active?.id.orEmpty()).count { it.projectId == project.id }
            row.projectCount.text = chats.toString()
            row.root.setOnClickListener {
                startActivity(ProjectChatsActivity.intent(this, active?.id.orEmpty(), project.id, project.name))
            }
            row.root.setOnLongClickListener { showProjectMenu(project); true }
            binding.projectRows.addView(row.root)
        }
    }

    /** Long-press on a project row: files / rename / delete. */
    private fun showProjectMenu(project: dev.vynkor.agent.agent.Project) {
        val active = profile ?: return
        val options = arrayOf(
            getString(R.string.project_files_menu),
            getString(R.string.rename_chat),
            getString(R.string.delete_chat),
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(project.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> ProjectFilesActivity.start(this, active.id, project.id, project.name)
                    1 -> {
                        val input = EditText(this)
                        input.hint = getString(R.string.project_name_hint)
                        input.setText(project.name)
                        val holder = FrameLayout(this)
                        val pad = (24 * resources.displayMetrics.density).toInt()
                        holder.setPadding(pad, pad, pad, 0)
                        holder.addView(input)
                        MaterialAlertDialogBuilder(this)
                            .setTitle(R.string.rename_project)
                            .setView(holder)
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                val name = input.text.toString().trim()
                                if (name.isNotBlank()) {
                                    ProjectStore.rename(this, active.id, project.id, name)
                                    refreshChatList()
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                    2 -> MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.delete_project)
                        .setMessage(R.string.delete_project_confirm)
                        .setPositiveButton(R.string.delete_chat) { _, _ ->
                            ProjectStore.delete(this, active.id, project.id)
                            ProjectFilesStore.deleteProjectDir(this, active.id, project.id)
                            ChatStore.clearProject(this, active.id, project.id)
                            refreshChatList()
                            refreshTitle()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            }
            .show()
    }

    private fun showNewProjectDialog() {
        val active = profile ?: return
        val input = EditText(this)
        input.hint = getString(R.string.project_name_hint)
        input.inputType = android.text.InputType.TYPE_CLASS_TEXT
        val holder = FrameLayout(this)
        val pad = (24 * resources.displayMetrics.density).toInt()
        holder.setPadding(pad, pad, pad, 0)
        holder.addView(input)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.new_project)
            .setView(holder)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotBlank()) {
                    ProjectStore.save(this, active.id, Project(name = name))
                    projectsExpanded = true
                    AppPrefs.setProjectsExpanded(this, true)
                    refreshChatList()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateWelcome() {
        val show = profile != null && chat.messages.isEmpty()
        binding.welcomeState.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            binding.welcomeGreeting.text = "${greetingText()}, ${profile?.name?.ifBlank { null } ?: "vynkor"}"
        }
    }

    private fun greetingText(): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return getString(
            when (hour) {
                in 5..11 -> R.string.greeting_morning
                in 12..17 -> R.string.greeting_afternoon
                in 18..22 -> R.string.greeting_evening
                else -> R.string.greeting_night
            },
        )
    }
    private fun showAttachMenu() {
        val popup = PopupMenu(this, binding.attachButton)
        popup.menu.add(0, 1, 0, R.string.attach_camera_photo)
        popup.menu.add(0, 2, 1, R.string.attach_photo)
        popup.menu.add(0, 3, 2, R.string.attach_file)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    ensureCameraPermissionThenCapture()
                    true
                }
                2 -> {
                    mediaPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                    )
                    true
                }
                3 -> {
                    filePicker.launch(arrayOf("*/*"))
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    /**
     * The manifest declares CAMERA, so ACTION_IMAGE_CAPTURE needs the runtime
     * grant on modern Android even though the system camera app does the work.
     */
    private fun ensureCameraPermissionThenCapture() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            launchCameraCapture()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchCameraCapture() {
        val dir = java.io.File(cacheDir, "camera").apply { mkdirs() }
        val target = java.io.File(dir, "pending_${System.currentTimeMillis()}.jpg")
        pendingCameraFile = target
        val ok = runCatching {
            cameraLauncher.launch(
                androidx.core.content.FileProvider.getUriForFile(
                    this,
                    "$packageName.fileprovider",
                    target,
                ),
            )
        }
        if (ok.isFailure) {
            pendingCameraFile = null
            snack(R.string.camera_capture_failed)
        }
    }

    /**
     * Copies off the main thread (up to 100 MB — the old inline copy could
     * ANR). A chat switched meanwhile gets nothing; the orphan is removed.
     */
    private fun addPendingAttachment(uri: Uri, displayName: String?, mimeHint: String?, afterCopy: () -> Unit = {}) {
        val chatId = chat.id
        lifecycleScope.launch {
            val attachment = withContext(Dispatchers.IO) {
                AttachmentStore.copyIn(this@ChatActivity, chatId, uri, displayName, mimeHint)
            }
            afterCopy()
            if (attachment == null) {
                snack(R.string.attachment_failed_copy_generic)
                return@launch
            }
            if (chat.id != chatId) {
                AttachmentStore.deleteAll(this@ChatActivity, chatId, listOf(attachment))
                return@launch
            }
            pendingAttachments.add(attachment)
            renderPendingAttachmentChips()
        }
    }

    private fun renderPendingAttachmentChips() {
        val group: ChipGroup = binding.pendingAttachments
        group.removeAllViews()
        pendingAttachments.forEach { attachment ->
            val chip = Chip(ContextThemeWrapper(this, com.google.android.material.R.style.Widget_Material3_Chip_Input))
            chip.text = "${attachment.name} · ${attachment.humanSize()}"
            chip.isCloseIconVisible = true
            chip.closeIconContentDescription = getString(R.string.attachment_remove)
            chip.setOnCloseIconClickListener {
                AttachmentStore.deleteAll(this, chat.id, listOf(attachment))
                pendingAttachments.remove(attachment)
                renderPendingAttachmentChips()
            }
            group.addView(chip)
        }
        updateComposerButtons()
    }

    private fun savePendingAttachments(out: Bundle) {
        if (pendingAttachments.isEmpty()) return
        out.putStringArrayList(STATE_ATT_IDS, ArrayList(pendingAttachments.map { it.id }))
        out.putStringArrayList(STATE_ATT_NAMES, ArrayList(pendingAttachments.map { it.name }))
        out.putStringArrayList(STATE_ATT_MIMES, ArrayList(pendingAttachments.map { it.mime }))
        out.putLongArray(STATE_ATT_SIZES, pendingAttachments.map { it.sizeBytes }.toLongArray())
    }

    private fun restorePendingAttachments(state: Bundle) {
        val ids = state.getStringArrayList(STATE_ATT_IDS) ?: return
        val names = state.getStringArrayList(STATE_ATT_NAMES) ?: return
        val mimes = state.getStringArrayList(STATE_ATT_MIMES) ?: return
        val sizes = state.getLongArray(STATE_ATT_SIZES) ?: return
        ids.indices.forEach { i ->
            val attachment = Attachment(ids[i], names[i], mimes[i], sizes[i])
            // Skip entries whose bytes are gone (e.g. swept after process death).
            if (AttachmentStore.fileFor(this, chat.id, attachment).exists()) {
                pendingAttachments.add(attachment)
            }
        }
        renderPendingAttachmentChips()
    }

    private fun clearPendingAttachmentChips() {
        pendingAttachments.clear()
        binding.pendingAttachments.removeAllViews()
        updateComposerButtons()
    }

    private fun discardPendingAttachments() {
        AttachmentStore.deleteAll(this, chat.id, pendingAttachments.toList())
        clearPendingAttachmentChips()
    }

    private fun openAttachment(chatId: String, attachment: Attachment) {
        val intent = AttachmentStore.viewIntent(this, chatId, attachment)
        if (intent == null) {
            snack(R.string.file_view_failed)
            return
        }
        runCatching { startActivity(intent) }.onFailure { snack(R.string.file_view_failed) }
    }

    /** Tries to reach the last active host as soon as the app opens. */
    private fun autoConnect() {
        if (profile != null && AgentHolder.agent == null) {
            connection.start()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (connection.onPermissionResult(requestCode)) tryRunAutoAction()
    }

    private fun loadChat(loaded: Chat?) {
        dictation.cancel()
        skipTypewriter()
        drafts[chat.id] = binding.input.text?.toString().orEmpty()
        discardPendingAttachments()
        // A fresh chat lands in the default inbox ("No project"); project
        // chats are created from the project screen.
        chat = loaded ?: Chat()
        adapter.chatId = chat.id
        adapter.submit(chat.messages)
        refreshTitle()
        updateWelcome()
        setBusyUi()
        historyPanel.close()
        val draft = drafts[chat.id].orEmpty()
        if (binding.input.text?.toString() != draft) {
            binding.input.setText(draft)
            binding.input.setSelection(draft.length)
        }
        refreshChatList()
        consumePendingHighlight()
    }

    /** Opens a chat from search results, aiming at the matched message. */
    private fun openChatFromDrawer(target: Chat, scrollToMessageId: String?) {
        pendingHighlightMessageId = scrollToMessageId
        loadChat(target)
    }

    private fun consumePendingHighlight() {
        val id = pendingHighlightMessageId ?: return
        pendingHighlightMessageId = null
        val list = binding.messages
        list.post {
            val idx = adapter.currentList.indexOfFirst { it.id == id }
            if (idx < 0) return@post
            (list.layoutManager as? LinearLayoutManager)?.scrollToPosition(idx)
            list.post {
                val vh = list.findViewHolderForAdapterPosition(idx) ?: return@post
                vh.itemView.animate()
                    .scaleX(PULSE_SCALE)
                    .scaleY(PULSE_SCALE)
                    .setDuration(150)
                    .withEndAction {
                        vh.itemView.animate().scaleX(1f).scaleY(1f).duration = 250
                    }
            }
        }
    }

    private fun showChatMenu(target: Chat) {
        val options = arrayOf(
            getString(if (target.pinned) R.string.unpin_chat else R.string.pin_chat),
            getString(R.string.rename_chat),
            getString(R.string.chat_duplicate),
            getString(R.string.move_to_project),
            getString(R.string.export_chat),
            getString(R.string.delete_chat),
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(target.title.ifBlank { getString(R.string.new_chat) })
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        profile?.let {
                            ChatStore.setPinned(this, it.id, target.id, !target.pinned)
                        }
                        refreshChatList()
                    }
                    1 -> renameChat(target)
                    2 -> duplicateChat(target)
                    3 -> moveToProjectDialog(target)
                    4 -> exportChat(target)
                    5 -> confirmDelete(target)
                }
            }
            .show()
    }

    /** Twin of [target]: same project and content, fresh ids everywhere. */
    private fun duplicateChat(target: Chat) {
        val active = profile ?: return
        if (ChatStore.cloneChat(this, active.id, target.id) != null) {
            com.google.android.material.snackbar.Snackbar.make(
                binding.root,
                R.string.chat_duplicated,
                com.google.android.material.snackbar.Snackbar.LENGTH_SHORT,
            ).show()
        }
        refreshChatList()
    }

    private fun exportChat(target: Chat) {
        val title = target.title.ifBlank { getString(R.string.new_chat) }
        val markdown = buildString {
            append("# ").appendLine(title)
            target.messages.forEach { message ->
                appendLine()
                val who = when (message.role) {
                    "user" -> getString(R.string.export_role_user)
                    "error" -> getString(R.string.export_role_error)
                    else -> getString(R.string.export_role_ai)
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
        startActivity(Intent.createChooser(send, getString(R.string.export_chat)))
    }

    private fun moveToProjectDialog(target: Chat) {
        val active = profile ?: return
        val projects = ProjectStore.list(this, active.id)
        val labels = mutableListOf(getString(R.string.no_project_item))
        labels.addAll(projects.map { it.name })
        val ids = mutableListOf<String?>(null)
        ids.addAll(projects.map { it.id })
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.move_to_project)
            .setItems(labels.toTypedArray()) { _, which ->
                ChatStore.moveToProject(this, active.id, target.id, ids[which])
                if (target.id == chat.id) chat = chat.copy(projectId = ids[which].orEmpty())
                refreshChatList()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun renameChat(target: Chat) {
        val input = EditText(this)
        input.hint = getString(R.string.rename_chat_hint)
        input.setText(target.title)
        input.setSelection(input.text.length)
        val holder = FrameLayout(this)
        val pad = (24 * resources.displayMetrics.density).toInt()
        holder.setPadding(pad, pad, pad, 0)
        holder.addView(input)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rename_chat)
            .setView(holder)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val title = input.text.toString().trim()
                profile?.let { ChatStore.rename(this, it.id, target.id, title) }
                if (target.id == chat.id) {
                    chat = chat.copy(title = title)
                    refreshTitle()
                }
                refreshChatList()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDelete(target: Chat) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_chat)
            .setMessage(R.string.delete_chat_confirm)
            .setPositiveButton(R.string.delete_chat) { _, _ ->
                profile?.let { ChatStore.delete(this, it.id, target.id) }
                if (target.id == chat.id) {
                    loadChat(null)
                }
                refreshChatList()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------------ send

    private fun sendMessage(input: EditText) {
        val text = input.text?.toString()?.trim().orEmpty()
        if (busy) return
        if (text.isEmpty() && pendingAttachments.isEmpty()) return
        if (profile != null && !AgentHolder.connectionState.value) {
            val status = AgentHolder.hostStatus.value
            val message = when (status) {
                is HostStatus.Unreachable -> getString(R.string.status_unreachable_fmt, status.reason)
                HostStatus.Connecting -> getString(R.string.status_connecting)
                HostStatus.Reconnecting -> getString(R.string.status_reconnecting)
                else -> getString(R.string.not_connected)
            }
            val feedback = Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG)
            if (status !is HostStatus.Connecting) {
                feedback.setAction(R.string.retry) {
                    connection.start(retry = AgentHolder.agent != null)
                }
            }
            feedback.show()
            return
        }
        // Checked before the composer is cleared: a config error used to eat
        // the typed text.
        aiConfigErrorOrNull()?.let {
            snack(it)
            return
        }
        skipTypewriter()
        input.setText("")

        val attachments = pendingAttachments.toList()
        clearPendingAttachmentChips()
        appendMessage(ChatMessage("user", text, attachments = attachments))
        hapticTick()
        if (chat.title.isBlank()) {
            chat = ChatStore.autoTitle(chat)
            profile?.let { ChatStore.save(this, it.id, chat) }
            refreshChatList()
            refreshTitle()
        }

        requestCompletion()
    }

    /** Null when a completion request may go out, error text otherwise. */
    private fun aiConfigErrorOrNull(): String? {
        val active = profile ?: return getString(R.string.not_connected)
        if (AgentHolder.agent == null) return getString(R.string.not_connected)
        // Agent mode needs nothing local; model mode needs a model (or an ai
        // profile) — the key lives on the host.
        return if (!active.usesAgent && active.aiAgent.isBlank() && active.hostModel(hostModels).isBlank()) {
            getString(R.string.ai_not_configured)
        } else {
            null
        }
    }

    private fun requestCompletion() {
        if (busy) return
        val active = profile ?: return
        val agent = AgentHolder.agent ?: return
        val target = chat
        runRequest(active.id, target.id) {
            if (active.usesAgent) askAgent(agent, active, target) else askModel(agent, active, target)
        }
    }

    /**
     * Runs [call] off the main thread (in [ChatRequests], so it survives
     * rotation) and delivers its reply to chat [chatId] — which need not be
     * the open one any more. Busy UI follows [ChatRequests.inFlight].
     */
    private fun runRequest(profileId: String, chatId: String, call: () -> Reply) {
        ChatRequests.start(this, profileId, chatId, getString(R.string.ai_error), call)
    }

    private fun onReply(profileId: String, chatId: String, reply: Reply) {
        when (reply) {
            is Reply.Text -> deliver(profileId, chatId, ChatMessage("assistant", reply.content), reveal = !reply.streamed)
            is Reply.Error -> deliver(profileId, chatId, ChatMessage("error", reply.message))
            is Reply.Confirm -> showPendingConfirm()
        }
    }

    /** Model route: bare ai.chat_completion over the bounded history. */
    private fun askModel(agent: dev.vynkor.agent.Agent, active: HostProfile, target: Chat): Reply {
        // R-05: bounded history window. Only roles the API accepts — local
        // "error" bubbles used to be sent and made the provider reject the
        // whole request.
        val history = conversation(target).takeLast(HISTORY_WINDOW)
            .map { it.role to it.content.ifBlank { ATTACHMENT_ONLY } }
        val contextBlock = buildContextBlock(active.id, target)
        val messages = if (contextBlock != null) listOf("system" to contextBlock) + history else history
        // CD-03: streamed — text shows up as it is generated, and Stop ends
        // the generation host-side instead of just hiding the reply
        val reply = AiClient.chatStream(
            agent,
            active.copy(aiModel = active.hostModel(hostModels)),
            messages,
            onDelta = { ChatRequests.appendPartial(active.id, target.id, it) },
            onCancelable = ChatRequests::setCancelHook,
        )
        return Reply.Text(reply.content, streamed = true)
    }

    /** Agent route: the last user turn is the goal, the rest is context. */
    private fun askAgent(agent: dev.vynkor.agent.Agent, active: HostProfile, target: Chat): Reply {
        val turns = conversation(target)
        val lastUser = turns.indexOfLast { it.role == "user" }
        val goal = turns.getOrNull(lastUser)?.content?.ifBlank { ATTACHMENT_ONLY } ?: return Reply.Error(getString(R.string.agent_goal_empty))
        val prior = turns.take(maxOf(lastUser, 0)).takeLast(HISTORY_WINDOW)
            .joinToString("\n") { "${if (it.role == "user") "User" else "Assistant"}: ${it.content}" }
        val context = listOfNotNull(
            buildContextBlock(active.id, target),
            prior.ifBlank { null }?.let { "Conversation so far:\n$it" },
        ).joinToString("\n\n").ifBlank { null }
        return goalReply(AiClient.goalStart(agent, active, goal, context, target.title))
    }

    private fun goalReply(outcome: dev.vynkor.agent.agent.GoalOutcome): Reply = when (outcome) {
        is dev.vynkor.agent.agent.GoalOutcome.Answer ->
            if (outcome.text.isBlank()) Reply.Error(getString(R.string.agent_goal_empty))
            else Reply.Text(outcome.text)
        is dev.vynkor.agent.agent.GoalOutcome.NeedsConfirmation -> Reply.Confirm(outcome.goalId, outcome.tool, outcome.approvalStep)
        is dev.vynkor.agent.agent.GoalOutcome.Declined ->
            Reply.Text(getString(R.string.agent_goal_declined, outcome.detail))
        is dev.vynkor.agent.agent.GoalOutcome.Failed ->
            if (outcome.status == "max_steps_reached" && outcome.detail.isBlank()) {
                Reply.Error(getString(R.string.agent_goal_max_steps))
            } else if (outcome.status == "max_steps_reached") {
                Reply.Text(outcome.detail)
            } else {
                Reply.Error(getString(R.string.agent_goal_failed, outcome.detail.ifBlank { outcome.status }))
            }
    }

    /**
     * The agent halted before a tool marked requires_confirmation. The
     * prompt stays parked in [ChatRequests] until answered, so a dialog that
     * rotation dismissed is shown again instead of stalling the goal.
     */
    private fun showPendingConfirm() {
        val pending = ChatRequests.pendingConfirm ?: return
        if (isFinishing || isDestroyed || confirmDialog?.isShowing == true) return
        fun resume(approve: Boolean) {
            confirmDialog = null
            // Offline: keep the confirm parked so the next screen asks again
            // instead of the goal stalling host-side forever.
            val agent = AgentHolder.agent ?: run { snack(getString(R.string.not_connected)); return }
            val taken = ChatRequests.takeConfirm(pending.confirm.goalId, pending.confirm.approvalStep) ?: return
            runRequest(taken.profileId, taken.chatId) {
                goalReply(AiClient.goalResume(agent, taken.confirm.goalId, approve, taken.confirm.approvalStep))
            }
        }
        confirmDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.agent_confirm_title)
            .setMessage(getString(R.string.agent_confirm_message, pending.confirm.tool))
            .setCancelable(false)
            .setPositiveButton(R.string.agent_confirm_allow) { _, _ -> resume(true) }
            .setNegativeButton(R.string.agent_confirm_deny) { _, _ -> resume(false) }
            .show()
    }

    private var approvalHistoryDialog: androidx.appcompat.app.AlertDialog? = null

    private fun showApprovalHistory() {
        val agent = AgentHolder.agent
        val host = profile?.id
        if (agent == null || host == null || !AgentHolder.connectionState.value) {
            snack(getString(R.string.not_connected))
            return
        }
        approvalHistoryDialog?.dismiss()
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.approval_history)
            .setMessage(R.string.approval_loading)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.approval_refresh) { _, _ -> showApprovalHistory() }
            .show()
        approvalHistoryDialog = dialog
        val job = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { AiClient.recentApprovals(agent) { isActive && AgentHolder.agent === agent } }
            }
            if (!dialog.isShowing || profile?.id != host || AgentHolder.agent !== agent) {
                dialog.dismiss()
                return@launch
            }
            val page = result.getOrNull()
            if (page == null) {
                dialog.setMessage(getString(R.string.approval_unavailable))
                return@launch
            }
            val header = getString(when {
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
                    append("\n\n").append(getString(label))
                    if (entry.updated > 0) append(" · ").append(format.format(java.util.Date(entry.updated)))
                    append("\n").append(entry.tool)
                }
            })
        }
        dialog.setOnDismissListener {
            job.cancel()
            if (approvalHistoryDialog === dialog) approvalHistoryDialog = null
        }
    }

    private var confirmDialog: androidx.appcompat.app.AlertDialog? = null

    /** user/assistant turns only — local error bubbles never go to the host. */
    private fun conversation(target: Chat): List<ChatMessage> =
        target.messages.filter { it.role == "user" || it.role == "assistant" }

    /**
     * Appends a reply to the chat it belongs to. When the user switched chats
     * meanwhile it is saved into that chat instead of the one now open.
     */
    private fun deliver(profileId: String, chatId: String, message: ChatMessage, reveal: Boolean = true) {
        if (profile?.id == profileId && chat.id == chatId) {
            // a streamed reply replaces the live bubble with a taller one
            // (footer added); follow it or the buttons end up below the fold
            appendMessage(message, scrollToEnd = !reveal)
            if (reveal) typewriterReveal(message)
            return
        }
        val stored = ChatStore.load(this, profileId, chatId) ?: return
        ChatStore.save(
            this,
            profileId,
            stored.copy(messages = stored.messages + message, updatedAt = System.currentTimeMillis()),
        )
        refreshChatList()
    }

    /**
     * Composer Stop: unlock the UI immediately and drop the reply when it
     * eventually arrives. The model route (CD-03 stream) also stops the
     * generation host-side; an agent goal still runs to completion there
     * until CD-04.
     */
    private fun abortGeneration() {
        // keep what the model already said; the stream is stopped host-side
        val partial = ChatRequests.partial.value
        if (!ChatRequests.abort()) return
        if (partial != null && partial.text.isNotBlank()) {
            deliver(partial.profileId, partial.chatId, ChatMessage("assistant", partial.text), reveal = false)
        }
        snack(if (profile?.usesAgent == true) R.string.generation_stop_waiting else R.string.generation_stopped)
    }

    /** Stable id so DiffUtil updates the live bubble in place. */
    private val liveMessageId = java.util.UUID.randomUUID().toString()

    /**
     * CD-03: shows the streaming answer as an unsaved bubble after the
     * chat's messages; the final reply replaces it through [deliver].
     */
    private fun renderPartial(partial: ChatRequests.Partial?) {
        val here = partial != null && partial.chatId == chat.id && partial.profileId == profile?.id
        if (!here && !showingPartial) return
        skipTypewriter()
        showingPartial = here
        val live = if (here) listOf(ChatMessage("assistant", partial!!.text, id = liveMessageId)) else emptyList()
        adapter.submit(chat.messages + live)
        if (here) binding.messages.scrollToPosition(adapter.itemCount - 1)
    }

    private var showingPartial = false

    /** System-role block: project name + project files + last user attachments. */
    private fun buildContextBlock(profileId: String, chat: Chat): String? {
        val projectId = chat.projectId.takeIf { it.isNotBlank() }
        val sources = mutableListOf<AiContext.Source>()
        sources += ProjectFilesStore.contextSources(this, profileId, projectId)
        chat.messages.lastOrNull { it.role == "user" && it.attachments.isNotEmpty() }
            ?.attachments
            ?.forEach { attachment ->
                sources += AiContext.Source(
                    name = attachment.name,
                    typeLabel = attachmentTypeLabel(attachment),
                    sizeLabel = attachment.humanSize(),
                    textContent = AttachmentStore.readTextForContext(this, chat.id, attachment),
                )
            }
        val projectName = projectId?.let { pid ->
            ProjectStore.list(this, profileId).firstOrNull { it.id == pid }?.name
        }
        return AiContext.buildBlock(projectName, sources)
    }

    private fun attachmentTypeLabel(attachment: Attachment): String = when {
        attachment.isImage -> "photo"
        attachment.isVideo -> "video"
        else -> "file"
    }

    private fun appendMessage(message: ChatMessage, scrollToEnd: Boolean = false) {
        val updated = chat.copy(
            messages = chat.messages + message,
            updatedAt = System.currentTimeMillis(),
        )
        chat = updated
        adapter.append(message) {
            if (scrollToEnd) binding.messages.scrollToPosition(adapter.itemCount - 1)
        }
        profile?.let { ChatStore.save(this, it.id, updated) }
        updateWelcome()
        refreshChatList()
    }

    // -------------------------------------------------- message operations

    private fun updateMessages(transform: (List<ChatMessage>) -> List<ChatMessage>) {
        skipTypewriter()
        val updated = chat.copy(
            messages = transform(chat.messages),
            updatedAt = System.currentTimeMillis(),
        )
        chat = updated
        adapter.submit(updated.messages)
        profile?.let { ChatStore.save(this, it.id, updated) }
        updateWelcome()
        refreshChatList()
    }

    private fun editMessage(message: ChatMessage) {
        val input = EditText(this)
        input.hint = getString(R.string.edit_message_hint)
        input.setText(message.content)
        input.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        val holder = FrameLayout(this)
        val pad = (24 * resources.displayMetrics.density).toInt()
        holder.setPadding(pad, pad, pad, 0)
        holder.addView(input)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.edit_message)
            .setView(holder)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val text = input.text.toString().trim()
                if (text.isEmpty()) return@setPositiveButton
                stopSpeaking()
                // timestamp bump so DiffUtil's content check sees the change
                updateMessages { list ->
                    list.map {
                        if (it.id == message.id) {
                            it.copy(content = text, timestamp = System.currentTimeMillis())
                        } else {
                            it
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun deleteMessage(message: ChatMessage) {
        stopSpeaking()
        updateMessages { list -> list.filterNot { it.id == message.id } }
    }

    /** Drops the reply and everything after it, then re-asks with the rest. */
    private fun regenerateAt(message: ChatMessage) {
        if (busy || message.role != "assistant") return
        aiConfigErrorOrNull()?.let {
            snack(it)
            return
        }
        stopSpeaking()
        val idx = chat.messages.indexOfFirst { it.id == message.id }
        if (idx < 0) return
        updateMessages { it.take(idx) }
        requestCompletion()
    }

    /** Error bubble Retry: drop the failed turn and ask again. */
    private fun retryAfterError(message: ChatMessage) {
        if (busy || message.role != "error") return
        aiConfigErrorOrNull()?.let {
            snack(it)
            return
        }
        val idx = chat.messages.indexOfFirst { it.id == message.id }
        if (idx < 0) return
        updateMessages { it.take(idx) }
        requestCompletion()
    }

    private fun typewriterReveal(message: ChatMessage) {
        if (message.role != "assistant") return
        if (!AppPrefs.typewriterEnabled(this)) return
        typingJob?.cancel()
        adapter.startTyping(message)
        val step = maxOf(1, message.content.length / TYPEWRITER_TICKS)
        typingJob = lifecycleScope.launch {
            while (isActive) {
                delay(TYPEWRITER_INTERVAL_MS)
                if (adapter.stepTyping(message.id, step)) break
            }
            adapter.finishTyping()
            typingJob = null
        }
    }

    private fun skipTypewriter() {
        typingJob?.cancel()
        typingJob = null
        adapter.finishTyping()
    }

    private fun setBusyUi() {
        // Dots only under the chat that is waiting; Stop stays global since a
        // second request cannot start meanwhile.
        val waitingHere = ChatRequests.inFlight.value?.let {
            it.chatId == chat.id && it.profileId == profile?.id
        } == true
        binding.typing.visibility = if (waitingHere) View.VISIBLE else View.GONE
        updateToolbarProgress()
        updateComposerButtons()
    }

    /** R-14: one bar covers both long operations — AI request and connecting. */
    private fun updateToolbarProgress() {
        val connecting = AgentHolder.agent != null && !AgentHolder.connectionState.value
        binding.toolbarProgress.visibility =
            if (busy || connecting) View.VISIBLE else View.GONE
    }

    private fun updateScrollDownButton() {
        val lm = binding.messages.layoutManager as? LinearLayoutManager
        val last = lm?.findLastVisibleItemPosition() ?: RecyclerView.NO_POSITION
        binding.scrollDown.visibility =
            if (adapter.itemCount > 0 && last != RecyclerView.NO_POSITION &&
                last < adapter.itemCount - 1
            ) View.VISIBLE else View.GONE
    }

    private fun hapticTick() {
        if (AppPrefs.hapticsEnabled(this)) {
            binding.composerAction.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
    }

    /**
     * Single composer action (ui-reference: send swaps with mic in one slot).
     * Text present and idle → filled send; otherwise mic (red while listening).
     */
    private fun updateComposerButtons() {
        val hasText = binding.input.text?.isNotBlank() == true
        val hasAttachments = pendingAttachments.isNotEmpty()
        val hostStreaming = AgentHolder.micStreaming.value
        val action = binding.composerAction
        action.isEnabled = dictation.phase != DictationController.Phase.RECOGNIZING
        if (dictation.inProgress || hostStreaming) {
            val recognizing = dictation.phase == DictationController.Phase.RECOGNIZING
            action.setIconResource(if (recognizing) R.drawable.ic_mic else R.drawable.ic_stop)
            action.setIconTintResource(R.color.on_primary_container)
            action.backgroundTintList = android.content.res.ColorStateList.valueOf(
                com.google.android.material.color.MaterialColors.getColor(
                    action,
                    com.google.android.material.R.attr.colorPrimaryContainer,
                ),
            )
            action.contentDescription = getString(
                if (recognizing) R.string.voice_recognizing else R.string.voice_stop,
            )
            return
        }
        if (busy) {
            action.setIconResource(R.drawable.ic_stop)
            action.setIconTintResource(R.color.on_error)
            action.backgroundTintList =
                android.content.res.ColorStateList.valueOf(
                    com.google.android.material.color.MaterialColors.getColor(
                        binding.composerCard,
                        androidx.appcompat.R.attr.colorError,
                    ),
                )
            action.contentDescription = getString(R.string.stop_button)
            return
        }
        if (hasText || hasAttachments) {
            action.setIconResource(R.drawable.ic_send)
            action.iconTint = android.content.res.ColorStateList.valueOf(
                com.google.android.material.color.MaterialColors.getColor(
                    action,
                    com.google.android.material.R.attr.colorOnPrimary,
                ),
            )
            action.backgroundTintList =
                android.content.res.ColorStateList.valueOf(
                    com.google.android.material.color.MaterialColors.getColor(
                        binding.composerCard,
                        androidx.appcompat.R.attr.colorPrimary,
                    ),
                )
            action.contentDescription = getString(R.string.send_button)
        } else {
            action.setIconResource(R.drawable.ic_mic)
            action.iconTint = android.content.res.ColorStateList.valueOf(
                com.google.android.material.color.MaterialColors.getColor(
                    action,
                    androidx.appcompat.R.attr.colorPrimary,
                ),
            )
            action.backgroundTintList = null
            action.contentDescription = getString(R.string.mic_button)
        }
    }

    // ----------------------------------------------------- model switcher

    /**
     * Where messages go: the first entry is the host agent plugin (tools,
     * planning); the rest are bare ai-plugin models.
     */
    private fun showModelPicker() {
        val active = profile ?: return
        val models = hostModels.map { it.id }
        val agentLabel = "${getString(R.string.chat_target_agent)} — ${getString(R.string.chat_target_agent_hint)}"
        val labels = listOf(agentLabel) + models
        val checked = if (active.usesAgent) 0
            else models.indexOf(active.hostModel(hostModels)).let { if (it < 0) -1 else it + 1 }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.model_picker_title)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                dialog.dismiss()
                val updated = if (which == 0) active.copy(chatTarget = HostProfile.CHAT_TARGET_AGENT)
                    else active.copy(chatTarget = HostProfile.CHAT_TARGET_AI, aiModel = models[which - 1], aiAgent = "")
                profile = updated
                ProfileStore.saveChatSettings(this, updated)
                refreshModelChip()
                val label = if (updated.usesAgent) getString(R.string.chat_target_agent) else updated.aiModel
                snack(getString(R.string.model_switched, label), Snackbar.LENGTH_SHORT)
            }
            .show()
    }

    // ------------------------------------------------------- message actions

    private fun showUserMessageMenu(message: ChatMessage, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, R.string.copy_message)
        popup.menu.add(0, 2, 1, R.string.speak_message)
        popup.menu.add(0, 3, 2, R.string.edit_message)
        popup.menu.add(0, 4, 3, R.string.delete_message)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    copyMessage(message)
                    true
                }
                2 -> {
                    toggleSpeak(message)
                    true
                }
                3 -> {
                    editMessage(message)
                    true
                }
                4 -> {
                    deleteMessage(message)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showAssistantMoreMenu(message: ChatMessage, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, R.string.message_fork)
        popup.menu.add(0, 2, 1, R.string.regenerate_reply)
        popup.menu.add(0, 3, 2, R.string.delete_message)
        // Future plugin actions — reserved, disabled for now.
        popup.menu.add(0, 4, 3, R.string.message_gmail_draft).isEnabled = false
        popup.menu.add(0, 5, 4, R.string.message_export_docs).isEnabled = false
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    forkBranchAt(message)
                    true
                }
                2 -> {
                    regenerateAt(message)
                    true
                }
                3 -> {
                    deleteMessage(message)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun forkBranchAt(message: ChatMessage) {
        val active = profile ?: return
        val idx = chat.messages.indexOfFirst { it.id == message.id }
        if (idx < 0) return
        // Attachments live under the owning chat's id — copy them over, or
        // the fork shows bubbles whose files it can never open.
        val branchId = java.util.UUID.randomUUID().toString()
        val messages = chat.messages.take(idx + 1).map { msg ->
            msg.copy(attachments = msg.attachments.mapNotNull { att ->
                val from = AttachmentStore.fileFor(this, chat.id, att)
                val to = AttachmentStore.fileFor(this, branchId, att)
                runCatching { from.copyTo(to, overwrite = true) }.getOrNull()?.let { att }
            })
        }
        val branch = ChatStore.autoTitle(
            Chat(id = branchId, messages = messages, projectId = chat.projectId),
        )
        ChatStore.save(this, active.id, branch)
        loadChat(branch)
        snack(R.string.fork_created)
    }

    private fun copyMessage(message: ChatMessage) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.copy_message), message.content))
        // Android 13+ shows its own clipboard confirmation — ours doubled it.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
            snack(R.string.copied)
        }
    }

    /**
     * TTS is created on first actual use, not at activity creation: devices
     * without a speech engine then only surface the failure when the user
     * really asks to listen — not with a toast on every app entry.
     */
    private fun ttsEngine(): TtsEngine? {
        tts?.let { return it }
        if (ttsFailed) {
            snack(R.string.tts_unavailable)
            return null
        }
        val engine = TtsEngine(this)
        engine.onDone = {
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                hideTtsPill()
                adapter.setSpeaking(null)
                // Conversation mode: reply was read aloud — listen again.
                if (AppPrefs.convMode(this)) {
                    val idle = !busy &&
                        AgentHolder.agent != null &&
                        !dictation.inProgress &&
                        lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                        !AgentHolder.micStreaming.value
                    if (idle && AppLock.unlocked && (!historyPanel.isOpen || historyPanel.isSideBySide)) toggleDictation()
                }
            }
        }
        engine.onInitFailed = {
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                ttsFailed = true
                tts?.shutdown()
                tts = null
                snack(R.string.tts_unavailable)
            }
        }
        tts = engine
        return engine
    }

    @Volatile
    private var ttsFailed = false

    private fun toggleSpeak(message: ChatMessage) {
        val engine = ttsEngine() ?: return
        if (!engine.isUsable()) {
            snack(R.string.tts_unavailable)
            return
        }
        if (engine.isSpeaking()) {
            stopSpeaking()
        } else {
            engine.speak(message.content)
            binding.ttsPill.visibility = View.VISIBLE
            adapter.setSpeaking(message)
        }
    }

    private fun stopSpeaking() {
        tts?.stop()
        hideTtsPill()
        adapter.setSpeaking(null)
    }

    private fun hideTtsPill() {
        binding.ttsPill.visibility = View.GONE
    }

    // ------------------------------------------------------------- dictation

    /**
     * Long-press mic: explicit host-stream session (R-01). The mic leaves the
     * phone only while this session is live; teardown joins a reader thread,
     * so it runs off the main thread.
     */
    private fun toggleHostStream() {
        val controller = AgentHolder.micSession
        if (controller == null || AgentHolder.agent == null || !AgentHolder.connectionState.value) {
            snack(R.string.not_connected)
            return
        }
        if (AgentHolder.micStreaming.value) {
            lifecycleScope.launch(Dispatchers.Default) { controller.stopSession("user") }
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingHostStream = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        lifecycleScope.launch(Dispatchers.Default) {
            val started = controller.startSession(applicationContext, source = "chat-ui")
            runOnUiThread {
                if (started) {
                    hapticTick()
                    snack(R.string.mic_host_started)
                } else {
                    snack(R.string.mic_start_failed)
                }
            }
        }
    }

    private fun toggleHistory() {
        if (!historyPanel.isOpen && !historyPanel.isSideBySide) dictation.leaveComposer()
        historyPanel.toggle()
    }

    private fun toggleDictation() {
        when (dictation.phase) {
            DictationController.Phase.PREPARING -> { dictation.cancel(); return }
            DictationController.Phase.LISTENING -> { dictation.stop(); return }
            DictationController.Phase.RECOGNIZING -> return
            else -> Unit
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        dictation.start()
    }

    private fun renderVoiceStatus() {
        val label = when {
            AgentHolder.micStreaming.value -> R.string.mic_host_listening
            dictation.phase == DictationController.Phase.PREPARING -> R.string.voice_preparing
            dictation.phase == DictationController.Phase.LISTENING -> R.string.mic_listening
            dictation.phase == DictationController.Phase.RECOGNIZING -> R.string.voice_recognizing
            dictation.phase == DictationController.Phase.READY -> R.string.voice_ready
            else -> null
        }
        if (label != null) binding.listening.setText(label)
        binding.listening.visibility = if (label == null) View.GONE else View.VISIBLE
        updateComposerButtons()
    }

    companion object {
        private const val STATE_PENDING_AUTO_ACTION = "state_pending_auto_action"
        private const val STATE_HISTORY_VISIBLE = "state_history_visible"
        private const val STATE_DRAFT = "state_draft"
        private const val STATE_CHAT_ID = "state_chat_id"
        private const val STATE_SEARCH = "state_search"
        private const val STATE_ATT_IDS = "state_att_ids"
        private const val STATE_ATT_NAMES = "state_att_names"
        private const val STATE_ATT_MIMES = "state_att_mimes"
        private const val STATE_ATT_SIZES = "state_att_sizes"

        /** Widget/shortcut deep actions (voice or camera right after unlock). */
        const val EXTRA_AUTO_ACTION = "auto_action"
        const val EXTRA_NEW_CHAT = "extra_new_chat"
        /** Text placed in the composer of a new chat (Home suggestion chips). */
        const val EXTRA_PROMPT = "extra_prompt"
        internal const val EXTRA_SHOW_HISTORY = "extra_show_history"

        /** Cold-open a specific chat (project chat list). */
        const val EXTRA_CHAT_ID = "extra_chat_id"
        const val AUTO_VOICE = "voice"
        const val AUTO_CAMERA = "camera"

        /** Stand-in text for a turn that carried only attachments. */
        private const val ATTACHMENT_ONLY = "(see attached files)"

        /** History window sent to the host AI per message (R-05 payload budget). */
        private const val HISTORY_WINDOW = 20

        /** Typewriter pacing: full reveal in ~1.5 s regardless of length. */
        private const val TYPEWRITER_TICKS = 60
        private const val TYPEWRITER_INTERVAL_MS = 25L

        /** Per-chat drafts kept in memory; oldest evicted beyond this. */
        private const val DRAFT_CACHE_LIMIT = 50

        /** Scale pulse on the bubble a search result points at. */
        private const val PULSE_SCALE = 1.04f
    }
}
