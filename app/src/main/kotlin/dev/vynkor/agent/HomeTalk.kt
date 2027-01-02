package dev.vynkor.agent

import android.os.SystemClock
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dev.vynkor.agent.agent.AgentHolder
import dev.vynkor.agent.agent.AgentPermissions
import dev.vynkor.agent.agent.AiModel
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.Chat
import dev.vynkor.agent.agent.ChatAlerts
import dev.vynkor.agent.agent.ChatMessage
import dev.vynkor.agent.agent.ChatRequests
import dev.vynkor.agent.agent.ChatRequests.Reply
import dev.vynkor.agent.agent.ChatStore
import dev.vynkor.agent.agent.ProfileStore
import kotlinx.coroutines.launch

/**
 * A conversation held on Home itself: listen, send, show the answer, read it
 * aloud. It is an ordinary chat underneath, saved like any other.
 */
internal class HomeTalk(
    private val activity: AppCompatActivity,
    private val hostModels: () -> List<AiModel>,
    private val onChange: () -> Unit,
) {
    enum class Stage { IDLE, PREPARING, LISTENING, RECOGNIZING, THINKING, SPEAKING, ANSWERED }

    var stage = Stage.IDLE
        private set
    var question = ""
        private set
    var answer = ""
        private set
    var failed = false
        private set

    /** Something is on screen, or about to be. */
    val open: Boolean get() = stage != Stage.IDLE

    private var chat = Chat()
    private var profileId: String? = null

    /** The last question was spoken, so the answer is read aloud. */
    private var spoken = false
    private var marked = 0L

    private var meter = SpeechMeter()
    val loudness: Float get() = meter.level

    private val dictation = DictationController(
        scope = activity.lifecycleScope,
        source = activity.dictationSource(::onAudio),
        readDraft = { question },
        readCursor = { question.length },
        writeDraft = {
            question = it.text
            onChange()
        },
        onPhase = ::onPhase,
        onIssue = { issue ->
            activity.snack(
                when (issue) {
                    DictationController.Issue.MODEL_UNAVAILABLE -> R.string.stt_not_ready
                    DictationController.Issue.MICROPHONE_FAILED -> R.string.mic_start_failed
                    DictationController.Issue.SESSION_LIMIT -> R.string.mic_session_limit
                    DictationController.Issue.NO_SPEECH -> R.string.voice_no_speech
                },
            )
        },
    )

    private val speaker = SpeechPlayer(activity, onFinished = ::onSpoken, onFailed = ::settle)
    private val completion = ChatCompletion(activity, hostModels)
    private val approvals = AgentApprovals(activity, completion, { profileId }) { profile, chatId, call ->
        request(profile, chatId, call)
    }

    private val listener = ChatRequests.Listener { profile, chatId, reply ->
        val mine = profile == profileId && chatId == chat.id
        if (mine) onReply(reply)
        mine
    }

    init {
        ChatRequests.attach(listener)
        activity.lifecycleScope.launch {
            ChatRequests.partial.collect { partial ->
                if (partial == null || partial.chatId != chat.id || stage != Stage.THINKING) return@collect
                if (answer.isEmpty()) mark("first words of the answer")
                answer = partial.text
                if (spoken && resumed()) speaker.follow(partial.text)
                onChange()
            }
        }
    }

    /** What a tap on the orb means right now. */
    fun tap() {
        when (stage) {
            Stage.IDLE, Stage.ANSWERED -> listen()
            Stage.PREPARING -> dictation.cancel()
            Stage.LISTENING -> dictation.stop()
            Stage.RECOGNIZING -> Unit
            Stage.THINKING -> stopThinking()
            Stage.SPEAKING -> {
                speaker.stop()
                settle()
            }
        }
    }

    /** Needs RECORD_AUDIO; the screen asks for it first. */
    private fun listen() {
        if (!ready()) return
        meter = SpeechMeter()
        question = ""
        answer = ""
        failed = false
        dictation.start()
    }

    fun ask(text: String) {
        if (!ready()) return
        speaker.stop()
        spoken = false
        question = text
        send()
    }

    /** Null when a message can go out right now, else the reason. */
    private fun obstacle(): String? {
        val profile = ProfileStore.active(activity)
        return when {
            profile == null || !profile.cloud && (AgentHolder.agent == null || !AgentHolder.connectionState.value) ->
                activity.getString(R.string.home_not_connected)
            ChatRequests.inFlight.value != null -> activity.getString(R.string.home_busy)
            !profile.usesAgent && profile.aiAgent.isBlank() && profile.hostModel(hostModels()).isBlank() ->
                activity.getString(R.string.ai_not_configured)
            else -> null
        }
    }

    private fun ready(): Boolean {
        val reason = obstacle() ?: return true
        activity.snack(reason)
        return false
    }

    private fun send() {
        val profile = ProfileStore.active(activity)
        val agent = AgentHolder.agent
        val reason = obstacle()
        if (reason != null || profile == null) {
            // the words were already spoken: keep them on screen
            show(reason.orEmpty(), error = true)
            return
        }
        // the same chat may have grown, or been deleted, on the Chats screen
        chat = if (profile.id != profileId || chat.messages.isEmpty()) Chat()
        else ChatStore.load(activity, profile.id, chat.id) ?: Chat()
        profileId = profile.id
        chat = ChatStore.autoTitle(chat.with(ChatMessage("user", question)))
        ChatStore.save(activity, profile.id, chat)
        val target = chat
        request(profile.id, target.id) { completion.ask(agent, profile, target) }
        AgentPermissions.askNotifications(activity)
    }

    private fun request(profile: String, chatId: String, call: () -> Reply) {
        answer = ""
        failed = false
        if (spoken) speaker.expect()
        change(Stage.THINKING)
        if (!ChatRequests.start(activity, profile, chatId, activity.getString(R.string.ai_error), call)) {
            show(activity.getString(R.string.home_busy), error = true)
        }
    }

    private fun onReply(reply: Reply) {
        when (reply) {
            is Reply.Text -> {
                mark("whole answer")
                keep(ChatMessage("assistant", reply.content, tools = reply.tools))
                show(reply.content, error = false)
                if (!spoken || !resumed()) speaker.stop()
                else if (speaker.complete(reply.content)) change(Stage.SPEAKING)
            }
            is Reply.Error -> {
                speaker.stop()
                keep(ChatMessage("error", reply.message, details = reply.details))
                show(reply.message, error = true)
            }
            is Reply.Confirm -> {
                speaker.stop()
                if (resumed()) approvals.showPending() else ChatAlerts.approvalNeeded(activity, chat.id)
            }
        }
    }

    private fun stopThinking() {
        if (approvalWaiting()) {
            approvals.showPending()
            return
        }
        speaker.stop()
        ChatRequests.abort()
        if (answer.isNotBlank()) keep(ChatMessage("assistant", answer))
        settle()
    }

    private fun approvalWaiting() = ChatRequests.pendingConfirm?.chatId == chat.id

    private fun keep(message: ChatMessage) {
        val profile = profileId ?: return
        ChatStore.append(activity, profile, chat.id, message)?.let { chat = it }
    }

    private fun Chat.with(message: ChatMessage) =
        copy(messages = messages + message, updatedAt = System.currentTimeMillis())

    private fun onAudio(chunk: FloatArray) {
        val current = meter
        val verdict = current.add(chunk)
        if (verdict == SpeechMeter.Verdict.GOING) return
        activity.runOnUiThread {
            if (meter === current && stage == Stage.LISTENING) dictation.stop()
        }
    }

    /** Where the time goes between the last word of a question and the first of its answer. */
    private fun mark(what: String) {
        val now = SystemClock.elapsedRealtime()
        Log.i("HomeTalk", "$what after ${now - marked} ms")
        marked = now
    }

    private fun onPhase(phase: DictationController.Phase) {
        when (phase) {
            DictationController.Phase.PREPARING -> change(Stage.PREPARING)
            DictationController.Phase.LISTENING -> {
                change(Stage.LISTENING)
                speaker.warm()
            }
            DictationController.Phase.RECOGNIZING -> {
                mark("end of speech")
                change(Stage.RECOGNIZING)
            }
            DictationController.Phase.READY -> {
                mark("recognized")
                spoken = true
                send()
            }
            DictationController.Phase.IDLE -> if (stage in HEARING) {
                question = ""
                settle()
            }
        }
    }

    /** Hands-free mode: the answer was read, so it is the user's turn. */
    private fun onSpoken() {
        // the sound broke off while the answer is still being written
        if (stage == Stage.THINKING) return
        settle()
        if (AppPrefs.convMode(activity) && resumed() && AppLock.unlocked && obstacle() == null) listen()
    }

    private fun show(text: String, error: Boolean) {
        answer = text
        failed = error
        change(Stage.ANSWERED)
    }

    /** Rest: keep the last exchange on screen, or nothing if there was none. */
    private fun settle() {
        if (question.isBlank() && answer.isBlank()) restoreTexts()
        change(if (question.isBlank() && answer.isBlank()) Stage.IDLE else Stage.ANSWERED)
    }

    private fun restoreTexts() {
        question = chat.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
        val last = chat.messages.lastOrNull()?.takeIf { it.role != "user" }
        answer = last?.content.orEmpty()
        failed = last?.role == "error"
    }

    private fun change(next: Stage) {
        stage = next
        onChange()
    }

    private fun resumed() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    /** Chat to continue elsewhere; null when nothing was sent yet. */
    val savedChatId: String? get() = chat.id.takeIf { chat.messages.isNotEmpty() }

    /** Clears the screen. An answer still on its way lands in the saved chat. */
    fun close() {
        speaker.stop()
        // the stage goes first: cancelling must not bring the old texts back
        stage = Stage.IDLE
        dictation.cancel()
        chat = Chat()
        question = ""
        answer = ""
        failed = false
        onChange()
    }

    fun onResume() {
        ChatAlerts.seen(activity, chat.id)
        if (approvalWaiting()) approvals.showPending()
        // the answer came while the Chats screen was showing this chat
        if (stage == Stage.THINKING && ChatRequests.inFlight.value?.chatId != chat.id && !approvalWaiting()) {
            answer = ""
            restore(chat.id)
        }
    }

    /** Nobody is listened to, or read to, behind another screen. */
    fun onStop() {
        dictation.cancel()
        if (stage == Stage.SPEAKING) {
            speaker.stop()
            settle()
        } else {
            speaker.stop()
        }
    }

    /** The screen was rebuilt (rotation, theme) in the middle of a conversation. */
    fun restore(chatId: String) {
        val profile = ProfileStore.active(activity) ?: return
        chat = ChatStore.load(activity, profile.id, chatId) ?: return close()
        profileId = profile.id
        restoreTexts()
        val waiting = ChatRequests.inFlight.value?.chatId == chatId || approvalWaiting()
        if (waiting) answer = ChatRequests.partial.value?.takeIf { it.chatId == chatId }?.text.orEmpty()
        change(if (waiting) Stage.THINKING else Stage.ANSWERED)
    }

    fun destroy() {
        stage = Stage.IDLE
        ChatRequests.detach(listener)
        dictation.cancel()
        approvals.dismissPending()
        speaker.shutdown()
    }

    private companion object {
        val HEARING = setOf(Stage.PREPARING, Stage.LISTENING, Stage.RECOGNIZING)
    }
}
