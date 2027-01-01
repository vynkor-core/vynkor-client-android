package dev.vynkor.agent.agent

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-scoped runner for chat AI requests.
 *
 * Requests used to run in the chat activity's lifecycleScope: rotating the
 * phone (or a theme/language switch) mid-request cancelled the coroutine and
 * the host's reply was silently dropped. Here the request outlives the
 * activity. Its reply goes to the attached [Listener] that shows the chat;
 * with none (activity being recreated, or closed) it is written straight into the chat
 * so the next screen that opens it sees the answer.
 *
 * One request at a time, like the composer UI. All state is touched on the
 * main thread only.
 */
object ChatRequests {

    /** What one host round-trip produced. */
    sealed interface Reply {
        /**
         * [streamed]: already shown live via [partial] — no typewriter.
         * [tools]: what was called for the answer.
         */
        data class Text(
            val content: String,
            val streamed: Boolean = false,
            val tools: List<UsedTool> = emptyList(),
        ) : Reply
        /** [params]: the tool's arguments as JSON; null when the host did not tell them. */
        data class Confirm(
            val goalId: String,
            val tool: String,
            val approvalStep: Int? = null,
            val params: String? = null,
        ) : Reply
        /** [details]: the raw error behind a readable [message]. */
        data class Error(val message: String, val details: String = "") : Reply
    }

    data class InFlight(val profileId: String, val chatId: String)

    /** Text streamed so far for the in-flight request (CD-03). */
    data class Partial(val profileId: String, val chatId: String, val text: String)

    /** Agent tool confirmation waiting for the user's allow/deny. */
    data class PendingConfirm(val profileId: String, val chatId: String, val confirm: Reply.Confirm)

    fun interface Listener {
        /**
         * Called on the main thread. True: this screen shows the chat and
         * persists the reply; false: not its chat, ask the next one.
         */
        fun onReply(profileId: String, chatId: String, reply: Reply): Boolean
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _inFlight = MutableStateFlow<InFlight?>(null)
    val inFlight: StateFlow<InFlight?> = _inFlight.asStateFlow()

    /**
     * Live text of a streaming reply. Lives here, not in the activity, so a
     * rotation mid-answer redraws the bubble instead of losing it.
     */
    private val _partial = MutableStateFlow<Partial?>(null)
    val partial: StateFlow<Partial?> = _partial.asStateFlow()

    /** Ends the host-side generation of the running stream, if any. */
    @Volatile
    private var cancelHook: (() -> Unit)? = null

    /**
     * Kept until [takeConfirm] — a confirm dialog dismissed by rotation is
     * shown again by the recreated activity instead of stalling the goal.
     */
    var pendingConfirm: PendingConfirm? = null
        private set

    /** Open screens, the latest first: Home and a chat can both be alive. */
    private val listeners = ArrayDeque<Listener>()

    /** Bumped per request and on abort: stale replies are dropped. */
    private var seq = 0

    fun attach(l: Listener) {
        listeners.remove(l)
        listeners.addFirst(l)
    }

    fun detach(l: Listener) {
        listeners.remove(l)
    }

    /** Starts [call] off the main thread; false while another request runs. */
    fun start(
        context: Context,
        profileId: String,
        chatId: String,
        errorFallback: String,
        call: () -> Reply,
    ): Boolean {
        if (_inFlight.value != null) return false
        val app = context.applicationContext
        val mySeq = ++seq
        _inFlight.value = InFlight(profileId, chatId)
        scope.launch {
            val reply = withContext(Dispatchers.IO) {
                runCatching(call).getOrElse { e -> Reply.Error(e.message ?: errorFallback) }
            }
            if (mySeq != seq) return@launch // aborted: UI already reset
            cancelHook = null
            _partial.value = null
            _inFlight.value = null
            deliver(app, profileId, chatId, reply)
        }
        return true
    }

    /**
     * Composer Stop: unlocks the UI and drops the reply when it arrives. A
     * streaming request (CD-03) is also stopped host-side via its cancel
     * hook; a plain one still completes there.
     */
    fun abort(): Boolean {
        if (_inFlight.value == null) return false
        seq++
        cancelHook?.invoke()
        cancelHook = null
        _partial.value = null
        _inFlight.value = null
        return true
    }

    /** Called from the request thread once a stream can be stopped. */
    fun setCancelHook(hook: () -> Unit) {
        cancelHook = hook
    }

    /** Called from the request thread per streamed delta. */
    fun appendPartial(profileId: String, chatId: String, delta: String) {
        // a delta drained after Stop must not resurrect the cleared bubble
        if (_inFlight.value != InFlight(profileId, chatId)) return
        _partial.update { p ->
            if (p?.profileId == profileId && p.chatId == chatId) p.copy(text = p.text + delta)
            else Partial(profileId, chatId, delta)
        }
    }

    /** Claims the pending confirmation once the user has answered it. */
    fun takeConfirm(goalId: String, approvalStep: Int? = null): PendingConfirm? =
        pendingConfirm?.takeIf { it.confirm.goalId == goalId && it.confirm.approvalStep == approvalStep }?.also { pendingConfirm = null }

    private fun deliver(app: Context, profileId: String, chatId: String, reply: Reply) {
        if (reply is Reply.Error) EventLog.push("ai", "completion failed: ${reply.details.ifEmpty { reply.message }}")
        if (reply is Reply.Confirm) pendingConfirm = PendingConfirm(profileId, chatId, reply)
        val taken = listeners.toList().any { it.onReply(profileId, chatId, reply) }
        if (!taken) keep(app, profileId, chatId, reply)
        val away = ChatAlerts.inBackground()
        when (reply) {
            is Reply.Text -> if (away) ChatAlerts.answered(app, profileId, chatId, reply.content)
            is Reply.Error -> if (away) ChatAlerts.answered(app, profileId, chatId, reply.message)
            is Reply.Confirm -> if (away || !taken) ChatAlerts.approvalNeeded(app, chatId)
        }
    }

    /** No screen shows the chat: the reply goes straight into it. */
    private fun keep(app: Context, profileId: String, chatId: String, reply: Reply) {
        val message = when (reply) {
            is Reply.Text -> ChatMessage("assistant", reply.content, tools = reply.tools)
            is Reply.Error -> ChatMessage("error", reply.message, details = reply.details)
            is Reply.Confirm -> return // parked in pendingConfirm
        }
        ChatStore.append(app, profileId, chatId, message)
    }
}
