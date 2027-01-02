package dev.vynkor.agent

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.PlainText
import dev.vynkor.agent.agent.Speakable
import dev.vynkor.agent.databinding.ActivityChatBinding
import dev.vynkor.agent.databinding.SelectableTextBinding
import dev.vynkor.agent.agent.AgentHolder
import dev.vynkor.agent.agent.AgentPermissions
import dev.vynkor.agent.agent.HostStatus
import dev.vynkor.agent.agent.AgentService
import dev.vynkor.agent.agent.AiAgent
import dev.vynkor.agent.agent.AiClient
import dev.vynkor.agent.agent.AiModel
import dev.vynkor.agent.agent.AttachmentStore
import dev.vynkor.agent.agent.Chat
import dev.vynkor.agent.agent.ChatAlerts
import dev.vynkor.agent.agent.ChatMessage
import dev.vynkor.agent.agent.ChatRequests
import dev.vynkor.agent.agent.ChatRequests.Reply
import dev.vynkor.agent.agent.ChatStore
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.agent.ProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ChatActivity : AppCompatActivity() {

    private lateinit var adapter: ChatAdapter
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
        // another chat's reply goes to its own screen, or straight to the store
        val mine = profile?.id == profileId && chat.id == chatId
        // a question needs someone to look at it; otherwise it waits, with a notification
        val takes = if (reply is Reply.Confirm) {
            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        } else mine
        if (takes) onReply(profileId, chatId, reply) else binding.root.post { drawer.refresh() }
        takes
    }

    private var hostModels: List<AiModel> = emptyList()
    private var hostAgents: List<AiAgent> = emptyList()

    private lateinit var dictation: DictationController

    private val attachments = ChatAttachments(
        activity = this,
        binding = { binding },
        chatId = { chat.id },
        onChanged = { updateComposerButtons() },
        onAdded = { attachment ->
            val blind = profile?.let { it.cloud || it.usesAgent } == true
            if (attachment.isVideo || attachment.isImage && blind) snack(R.string.attachment_not_seen, Snackbar.LENGTH_LONG)
        },
    )

    private val completion = ChatCompletion(this) { hostModels }

    private val approvals = AgentApprovals(
        activity = this,
        completion = completion,
        profileId = { profile?.id },
        run = ::runRequest,
    )

    private lateinit var speech: ChatSpeech
    private lateinit var drawer: ChatDrawer

    private val library = ChatLibraryActions(this, object : ChatLibraryActions.Host {
        override val profile: HostProfile? get() = this@ChatActivity.profile

        override fun refreshChatList() = drawer.refresh()

        override fun onProjectCreated() {
            drawer.showProjects()
            drawer.refresh()
        }

        override fun onChatMoved(chatId: String, projectId: String) {
            if (chatId == chat.id) chat = chat.copy(projectId = projectId)
        }

        override fun onChatPinned(chatId: String, pinned: Boolean) {
            // the open copy is what the next message saves
            if (chatId == chat.id) chat = chat.copy(pinned = pinned)
        }

        override fun onChatRenamed(chatId: String, title: String) {
            if (chatId != chat.id) return
            chat = chat.copy(title = title)
            refreshTitle()
        }

        override fun onChatDeleted(chatId: String) {
            if (chatId == chat.id) loadChat(null)
        }
    })

    private var pendingAutoAction: String? = null

    /** Set when the host-stream flow asked for RECORD_AUDIO and is waiting. */
    @Volatile
    private var pendingHostStream = false

    private val connection = HostConnectionStarter(this)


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
            source = dictationSource(),
            readDraft = { binding.input.text?.toString().orEmpty() },
            readCursor = { binding.input.selectionStart },
            writeDraft = {
                val before = binding.input.text.toString()
                binding.input.setText(it.text)
                binding.input.setSelection(it.cursor)
                smoothInput.track(dictated, from = before.commonPrefixWith(it.text).length)
            },
            onPhase = { phase ->
                if (phase == DictationController.Phase.PREPARING) dictated = Any()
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
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.chat_new -> loadChat(null)
                R.id.chat_more -> library.showChatMenu(chat)
            }
            true
        }
        binding.offlineRetry.setOnClickListener { connection.start(retry = AgentHolder.agent != null) }

        val list = binding.messages
        val input = binding.input

        adapter = ChatAdapter(
            onMenu = { message, bubble -> showMessageMenu(message, bubble) },
            onCopy = { copyMessage(it) },
            onSpeak = { speech.toggle(it) },
            onTypingTap = { skipTypewriter() },
            onAttachmentTap = { chatId, attachment -> attachments.open(chatId, attachment) },
            onRetry = { retryAfterError(it) },
            onDetails = { showErrorDetails(it) },
        )
        adapter.liveId = liveMessageId
        adapter.fades = { AppPrefs.typewriterEnabled(this) }
        list.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        list.adapter = adapter
        // a growing answer rebinds its row; change cross-fades would flicker
        (list.itemAnimator as? DefaultItemAnimator)?.apply {
            supportsChangeAnimations = false
            addDuration = 120
            moveDuration = 160
            changeDuration = 0
        }
        adapter.submit(chat.messages)
        speech = ChatSpeech(this, binding.ttsPill, adapter, onFinished = { listenAgain() })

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
                input.text?.isNotBlank() == true || !attachments.isEmpty -> sendMessage(input)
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

        binding.attachButton.setOnClickListener { attachments.showMenu() }

        binding.setUpHost.setOnClickListener {
            startActivity(Intent(this, HostsActivity::class.java))
        }

        binding.ttsBars.setImageDrawable(SoundBarsDrawable(this))
        binding.approvalHistory.setOnClickListener { approvals.showHistory() }
        binding.newChat.setOnClickListener {
            loadChat(null)
            historyPanel.close()
        }
        binding.lockNow.setOnClickListener {
            // Manual lock: drop the session flag and show the lock screen.
            AppLock.unlocked = false
            historyPanel.close()
            startActivity(Intent(this, LockActivity::class.java))
        }

        drawer = ChatDrawer(
            activity = this,
            binding = binding,
            library = library,
            profile = { profile },
            openChatId = { chat.id },
            onOpen = { chat, matchId -> openChatFromDrawer(chat, matchId) },
            onSwitchHost = { switchHost(it) },
        )

        updateHostState()
        drawer.refresh()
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
        // a recreated screen keeps the chat it had, whatever it was opened with
        if (savedInstanceState == null) openRequestedChat(intent)
        if (savedInstanceState == null) applySharedText()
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
                (layoutInflater.inflate(R.layout.item_suggestion_chip, welcomeChips, false) as Chip).apply {
                    text = getString(res)
                    setOnClickListener {
                        input.setText(text)
                        input.setSelection(input.text?.length ?: 0)
                    }
                }
            )
        }

        lifecycleScope.launch {
            AgentHolder.hostStatus.collect { st ->
                renderLink()
                if (st is HostStatus.Connected) refreshHostAi()
            }
        }

        lifecycleScope.launch {
            AgentHolder.micStreaming.collect { renderVoiceStatus() }
        }

        binding.ttsStop.setOnClickListener { speech.stop() }

        // Replies (and the busy state) outlive this activity instance; a
        // recreated one picks both up here — plus any unanswered confirm.
        ChatRequests.attach(replyListener)
        lifecycleScope.launch {
            ChatRequests.inFlight.collect { setBusyUi() }
        }
        lifecycleScope.launch {
            ChatRequests.partial.collect { renderPartial(it) }
        }
        approvals.showPending()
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
        syncProfile()
        syncChat()
        ChatAlerts.seen(this, chat.id)
        refreshModelChip()
        updateHostState()
        drawer.refresh()
        updateWelcome()
        autoConnect()
        if (AppLock.unlocked) approvals.showPending()
    }

    /** The active computer may have been switched on another screen. */
    private fun syncProfile() {
        val current = ProfileStore.active(this)
        val previous = profile
        profile = current
        if (current?.id == previous?.id) return
        hostModels = emptyList()
        hostAgents = emptyList()
        AgentService.restartIfRunning(this)
        // Different host — its chats have nothing to do with the query.
        drawer.search("")
        // without a computer only a draft can be here (shared text): it stays
        if (previous != null) loadChat(null)
    }

    /**
     * Takes the open chat from the store, which is what counts: Home, another
     * window or a background reply may have added to it, Settings may have
     * cleared it. Every write starts from here, or it would undo theirs.
     */
    private fun syncChat() {
        val stored = profile?.let { ChatStore.load(this, it.id, chat.id) }
        when {
            stored == chat -> Unit
            stored != null -> {
                chat = stored
                skipTypewriter()
                adapter.submit(chat.messages)
                renderPartial(ChatRequests.partial.value)
                refreshTitle()
                updateWelcome()
            }
            chat.messages.isNotEmpty() -> loadChat(null)
        }
    }

    private fun openRequestedChat(from: Intent?) {
        val chatId = from?.getStringExtra(EXTRA_CHAT_ID) ?: return
        profile?.let { p -> ChatStore.load(this, p.id, chatId) }?.let { loadChat(it) }
    }

    /** R-18: rotation recreates the activity — keep the open chat + draft. */
    private fun restoreState(state: Bundle?) {
        state?.getString(STATE_CHAT_ID)?.let { chatId ->
            // An unsent new chat is not in the store yet — keep its id, the
            // pending attachments below are filed under it.
            loadChat(profile?.let { p -> ChatStore.load(this, p.id, chatId) } ?: Chat(id = chatId))
        }
        state?.let { attachments.restore(it) }
        state?.getString(STATE_DRAFT)?.let { draft ->
            binding.input.setText(draft)
            binding.input.setSelection(draft.length)
        }
        state?.getString(STATE_SEARCH)?.let { query ->
            drawer.search(query)
        }
    }

    /** Share-into-app: text shared from other apps lands in the composer.
     *  Not for a recreated activity: it must keep its restored draft. */
    private fun applySharedText() {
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
        attachments.save(outState)
        if (drawer.searchQuery.isNotBlank()) outState.putString(STATE_SEARCH, drawer.searchQuery)
    }

    override fun onStop() {
        approvals.dismissHistory()
        super.onStop()
        dictation.leaveComposer()
    }

    override fun onDestroy() {
        super.onDestroy()
        skipTypewriter()
        dictation.cancel()
        ChatRequests.detach(replyListener)
        approvals.dismissPending()
        // Rotation keeps the unsent attachments (restored from the bundle).
        if (!isChangingConfigurations) attachments.discard()
        if (AgentHolder.micStreaming.value) {
            // Leaving the chat ends the user's explicit streaming context.
            Thread({ AgentHolder.micSession?.stopSession("chat closed") }, "mic-session-stop")
                .apply { isDaemon = true }
                .start()
        }
        speech.shutdown()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        syncProfile()
        if (intent.getBooleanExtra(EXTRA_NEW_CHAT, false) || intent.action == Intent.ACTION_SEND) loadChat(null)
        openRequestedChat(intent)
        applySharedText()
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
            AUTO_CAMERA -> attachments.captureWithPermission()
            // posted: the keyboard ignores a window that has no focus yet
            AUTO_TYPE -> binding.input.post {
                binding.input.requestFocus()
                WindowCompat.getInsetsController(window, binding.input).show(WindowInsetsCompat.Type.ime())
            }
        }
    }

    private fun linkStatus() = profile.link(AgentHolder.hostStatus.value)

    private fun renderLink() {
        val st = linkStatus()
        val colorRes = when (st) {
            is HostStatus.Connected -> R.color.connected
            is HostStatus.Connecting -> R.color.connecting
            is HostStatus.Reconnecting -> R.color.connecting
            is HostStatus.Unreachable -> R.color.unreachable
            is HostStatus.Idle -> R.color.disconnected
        }
        binding.drawerStatusDot.backgroundTintList =
            android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
        binding.drawerStatus.setText(
            when (st) {
                is HostStatus.Connected ->
                    if (profile?.cloud == true) R.string.cloud_ai_status else R.string.status_connected
                is HostStatus.Connecting -> R.string.status_connecting
                is HostStatus.Reconnecting -> R.string.status_reconnecting
                is HostStatus.Unreachable -> R.string.status_offline
                is HostStatus.Idle -> R.string.status_disconnected
            },
        )
        // approvals are questions of a computer's agent
        binding.approvalHistory.visibility = if (profile?.cloud == true) View.GONE else View.VISIBLE
        renderOffline(st)
        updateToolbarProgress()
    }

    /** Says why sending will not work and offers the way out; the endless bar said neither. */
    private fun renderOffline(status: HostStatus) {
        val offline = status is HostStatus.Unreachable || status is HostStatus.Reconnecting || status is HostStatus.Idle
        binding.offlineBanner.visibility = if (profile != null && offline) View.VISIBLE else View.GONE
        if (!offline) return
        binding.offlineText.text = when (status) {
            is HostStatus.Unreachable -> getString(R.string.status_unreachable_fmt, status.reason)
            is HostStatus.Reconnecting -> getString(R.string.status_reconnecting)
            else -> getString(R.string.not_connected)
        }
        binding.offlineDot.backgroundTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(
                this,
                when (status) {
                    is HostStatus.Unreachable -> R.color.unreachable
                    is HostStatus.Reconnecting -> R.color.connecting
                    else -> R.color.disconnected
                },
            ),
        )
    }

    private fun refreshTitle() {
        binding.toolbar.title =
            chat.title.ifBlank { getString(R.string.new_chat) }
        // an empty chat has nothing to rename, move or export
        binding.toolbar.menu.findItem(R.id.chat_more)?.isVisible = chat.messages.isNotEmpty()
    }

    /**
     * Toolbar subtitle = where the next message goes: "Agent" (host agent
     * plugin) or the model id (+ ai profile name when one is selected). One
     * function — the old model/agent pair overwrote each other's text.
     */
    private fun refreshModelChip() {
        val active = profile
        val target = when {
            active == null -> null
            active.cloud -> active.name
            active.usesAgent -> getString(R.string.chat_target_agent)
            else -> {
                val model = active.hostModel(hostModels)
                val agentId = active.aiAgent
                val name = if (agentId.isBlank()) null
                else hostAgents.firstOrNull { it.id == agentId }?.name ?: agentId
                listOfNotNull(model.ifBlank { null }, name).joinToString(" · ").ifBlank { null }
            }
        }
        // the arrow says the line can be tapped
        binding.toolbar.subtitle = target?.let { "$it ▾" }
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
        renderLink()
        if (!hasProfile) {
            binding.typing.visibility = View.GONE
            binding.listening.visibility = View.GONE
        }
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
        drawer.search("")
        loadChat(null)
        refreshModelChip()
        refreshAgentChip()
        updateHostState()
        drawer.refresh()
        autoConnect()
    }

    /** Message to scroll to + pulse after the next loadChat (search open). */
    private var pendingHighlightMessageId: String? = null

    private fun updateWelcome() {
        val show = profile != null && chat.messages.isEmpty()
        binding.welcomeState.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            binding.welcomeGreeting.text = greeting()
        }
    }

    /** Tries to reach the last active host as soon as the app opens. */
    private fun autoConnect() {
        if (profile != null && AgentHolder.agent == null) {
            connection.start(explicit = false)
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
        attachments.discard()
        // A fresh chat lands in the default inbox ("No project"); project
        // chats are created from the project screen.
        chat = loaded ?: Chat()
        adapter.chatId = chat.id
        val highlight = pendingHighlightMessageId != null
        adapter.submit(chat.messages) {
            // the list keeps the place it had in the previous chat
            if (!highlight && adapter.itemCount > 0) binding.messages.scrollToPosition(adapter.itemCount - 1)
        }
        refreshTitle()
        updateWelcome()
        setBusyUi()
        historyPanel.close()
        val draft = drafts[chat.id].orEmpty()
        if (binding.input.text?.toString() != draft) {
            binding.input.setText(draft)
            binding.input.setSelection(draft.length)
        }
        drawer.refresh()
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

    // ------------------------------------------------------------------ send

    private fun sendMessage(input: EditText) {
        val text = input.text?.toString()?.trim().orEmpty()
        if (busy) return
        if (text.isEmpty() && attachments.isEmpty) return
        syncChat()
        if (!canAskNow()) return
        if (profile?.usesAgent == true) AiClient.goalLimit(text)?.let {
            snack(getString(R.string.message_too_long, it), Snackbar.LENGTH_LONG)
            return
        }
        skipTypewriter()
        input.setText("")

        // your own message is always shown, also when you had scrolled up to read
        appendMessage(ChatMessage("user", text, attachments = attachments.take()), scrollToEnd = true)
        hapticTick()
        if (chat.title.isBlank()) {
            chat = ChatStore.autoTitle(chat)
            profile?.let { ChatStore.save(this, it.id, chat) }
            drawer.refresh()
            refreshTitle()
        }

        requestCompletion()
        AgentPermissions.askNotifications(this)
    }

    /** Checked before anything is changed; says what is in the way and offers the way out. */
    private fun canAskNow(): Boolean {
        if (profile != null && profile?.cloud != true && !AgentHolder.connectionState.value) {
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
            return false
        }
        aiConfigErrorOrNull()?.let {
            snack(it)
            return false
        }
        return true
    }

    /** Null when a completion request may go out, error text otherwise. */
    private fun aiConfigErrorOrNull(): String? {
        val active = profile ?: return getString(R.string.not_connected)
        if (active.cloud) return null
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
        val agent = AgentHolder.agent
        if (agent == null && !active.cloud) return
        val target = chat
        runRequest(active.id, target.id) { completion.ask(agent, active, target) }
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
            is Reply.Text -> deliver(profileId, chatId, ChatMessage("assistant", reply.content, tools = reply.tools), reveal = !reply.streamed)
            is Reply.Error -> deliver(profileId, chatId, ChatMessage("error", reply.message, details = reply.details))
            is Reply.Confirm -> approvals.showPending()
        }
    }

    /**
     * Appends a reply to the chat it belongs to. When the user switched chats
     * meanwhile it is saved into that chat instead of the one now open.
     */
    private fun deliver(profileId: String, chatId: String, message: ChatMessage, reveal: Boolean = true) {
        if (profile?.id == profileId && chat.id == chatId) {
            syncChat()
            if (chat.id != chatId) return // deleted meanwhile
            // a streamed reply replaces the live bubble with a taller one
            // (footer added); follow it or the buttons end up below the fold
            appendMessage(message, scrollToEnd = !reveal)
            // of a streamed one some words may still be on their way
            fadeIn(message, from = if (reveal) 0 else adapter.liveShown)
            return
        }
        ChatStore.append(this, profileId, chatId, message)
        drawer.refresh()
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

    private val smoothInput by lazy { SmoothText(binding.input) }

    /** Names the dictation whose words fade in. */
    private var dictated = Any()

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
        refreshTitle()
        updateWelcome()
        drawer.refresh()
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
        drawer.refresh()
    }

    /** A changed question gets a new answer; what followed the old one goes. */
    private fun editMessage(message: ChatMessage) {
        if (busy) {
            snack(R.string.home_busy)
            return
        }
        askText(
            R.string.edit_message,
            R.string.edit_message_hint,
            message.content,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
        ) { text ->
            if (text.isEmpty() || text == message.content || busy || !canAskNow()) return@askText
            syncChat()
            val idx = chat.messages.indexOfFirst { it.id == message.id }
            if (idx < 0) return@askText
            confirmDropping(chat.messages.drop(idx + 1).any { it.role == "user" }) {
                speech.stop()
                // timestamp bump so DiffUtil's content check sees the change
                val edited = message.copy(content = text, timestamp = System.currentTimeMillis())
                updateMessages { it.take(idx) + edited }
                requestCompletion()
            }
        }
    }

    /** Asks first when [needed]: the messages below are about to be removed. */
    private fun confirmDropping(needed: Boolean, action: () -> Unit) {
        if (!needed) return action()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.drop_later_title)
            .setMessage(R.string.drop_later_message)
            .setPositiveButton(R.string.continue_button) { _, _ -> if (!busy) action() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun deleteMessage(message: ChatMessage) {
        speech.stop()
        syncChat()
        val chatId = chat.id
        val at = chat.messages.indexOfFirst { it.id == message.id }
        if (at < 0) return
        updateMessages { list -> list.filterNot { it.id == message.id } }
        Snackbar.make(binding.root, R.string.message_deleted, UNDO_MS)
            .setAnchorView(binding.composerCard)
            .setAction(R.string.undo) {
                if (chat.id != chatId) return@setAction
                syncChat()
                updateMessages { it.toMutableList().apply { add(at.coerceAtMost(size), message) } }
            }
            .show()
    }

    private fun showErrorDetails(message: ChatMessage) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.error_details)
            .setMessage(message.details)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.copy_message) { _, _ -> copyMessage(message.copy(content = message.details)) }
            .show()
    }

    /** Drops the reply and everything after it, then re-asks with the rest. */
    private fun regenerateAt(message: ChatMessage) {
        if (busy || message.role != "assistant" || !canAskNow()) return
        syncChat()
        val idx = chat.messages.indexOfFirst { it.id == message.id }
        if (idx < 0) return
        confirmDropping(idx < chat.messages.lastIndex) {
            speech.stop()
            updateMessages { it.take(idx) }
            requestCompletion()
        }
    }

    /** Error bubble Retry: drop the failed turn and ask again. */
    private fun retryAfterError(message: ChatMessage) {
        if (busy || message.role != "error" || !canAskNow()) return
        syncChat()
        val idx = chat.messages.indexOfFirst { it.id == message.id }
        if (idx < 0) return
        updateMessages { it.take(idx) }
        requestCompletion()
    }

    private fun fadeIn(message: ChatMessage, from: Int) {
        if (message.role != "assistant") return
        if (!AppPrefs.typewriterEnabled(this)) return
        adapter.startTyping(message, from)
    }

    private fun skipTypewriter() {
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
        val connecting = linkStatus() is HostStatus.Connecting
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

    /** Once per frame: sending empties the field a moment before the wait begins, and the mic would flash. */
    private fun updateComposerButtons() {
        binding.composerAction.removeCallbacks(renderComposer)
        binding.composerAction.post(renderComposer)
    }

    private val renderComposer = Runnable {
        val action = when {
            dictation.phase == DictationController.Phase.RECOGNIZING -> ComposerAction.RECOGNIZING
            dictation.inProgress || AgentHolder.micStreaming.value -> ComposerAction.RECORDING
            busy -> ComposerAction.STOP
            binding.input.text?.isNotBlank() == true || !attachments.isEmpty -> ComposerAction.SEND
            else -> ComposerAction.MIC
        }
        action.render(binding.composerAction)
    }

    // ----------------------------------------------------- model switcher

    /**
     * Where messages go: the first entry is the host agent plugin (tools,
     * planning); the rest are bare ai-plugin models.
     */
    private fun showModelPicker() {
        val active = profile ?: return
        if (active.cloud) {
            // one model there; the other choices are the computers
            drawer.showHostSwitcher()
            return
        }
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

    private fun showMessageMenu(message: ChatMessage, bubble: View) {
        BubbleMotion.lift(bubble)
        val mine = message.role == "user"
        val sheet = ActionSheet(this, subtitle = Speakable.of(message.content.take(300)).replace('\n', ' '))
            .onClosed { BubbleMotion.drop(bubble) }
            .quick(R.drawable.ic_copy, R.string.action_copy) { copyMessage(message) }
            .quick(R.drawable.ic_volume, R.string.action_speak) { speech.toggle(message) }
            .quick(R.drawable.ic_share, R.string.action_share) { shareMessage(message) }
            .row(R.drawable.ic_select_text, R.string.action_select_text) { selectText(message) }
        if (mine) {
            sheet.row(R.drawable.ic_edit, R.string.edit_message) { editMessage(message) }
        } else {
            sheet.row(R.drawable.ic_refresh, R.string.regenerate_reply) { regenerateAt(message) }
                .row(R.drawable.ic_fork, R.string.message_fork) { forkBranchAt(message) }
        }
        sheet.danger(R.drawable.ic_delete, R.string.delete_message) { deleteMessage(message) }.show()
    }

    private fun shareMessage(message: ChatMessage) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, message.content)
        startActivity(Intent.createChooser(send, null))
    }

    private fun selectText(message: ChatMessage) {
        val text = SelectableTextBinding.inflate(layoutInflater)
        text.selectable.text = if (message.role == "user") message.content else PlainText.of(message.content)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.action_select_text)
            .setView(text.root)
            .setPositiveButton(R.string.action_copy_all) { _, _ -> copyMessage(message.copy(content = text.selectable.text.toString())) }
            .setNegativeButton(R.string.cancel, null)
            .show()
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

    /** Conversation mode: the reply was read aloud — listen again. */
    private fun listenAgain() {
        if (!AppPrefs.convMode(this)) return
        val idle = !busy &&
            (AgentHolder.agent != null || profile?.cloud == true) &&
            !dictation.inProgress &&
            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
            !AgentHolder.micStreaming.value
        if (idle && AppLock.unlocked && (!historyPanel.isOpen || historyPanel.isSideBySide)) toggleDictation()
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
        private const val UNDO_MS = 8_000
        /**
         * The way to this screen. There is one of it: a second copy would hold
         * its own, older version of the same chat.
         */
        fun open(context: Context): Intent = Intent(context, ChatActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)

        private const val STATE_PENDING_AUTO_ACTION = "state_pending_auto_action"
        private const val STATE_HISTORY_VISIBLE = "state_history_visible"
        private const val STATE_DRAFT = "state_draft"
        private const val STATE_CHAT_ID = "state_chat_id"
        private const val STATE_SEARCH = "state_search"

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
        const val AUTO_TYPE = "type"

        /** Per-chat drafts kept in memory; oldest evicted beyond this. */
        private const val DRAFT_CACHE_LIMIT = 50

        /** Scale pulse on the bubble a search result points at. */
        private const val PULSE_SCALE = 1.04f
    }
}
