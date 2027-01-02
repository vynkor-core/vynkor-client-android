package dev.vynkor.agent

import android.content.Context
import dev.vynkor.agent.agent.AiClient
import dev.vynkor.agent.agent.AiContext
import dev.vynkor.agent.agent.AiException
import dev.vynkor.agent.agent.AiFailure
import dev.vynkor.agent.agent.AiModel
import dev.vynkor.agent.agent.AiReply
import dev.vynkor.agent.agent.Attachment
import dev.vynkor.agent.agent.AttachmentStore
import dev.vynkor.agent.agent.Chat
import dev.vynkor.agent.agent.ChatMessage
import dev.vynkor.agent.agent.ChatRequests
import dev.vynkor.agent.agent.ChatRequests.Reply
import dev.vynkor.agent.agent.GoalOutcome
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.agent.ModelImages
import dev.vynkor.agent.agent.ProjectFilesStore
import dev.vynkor.agent.agent.ProjectStore
import dev.vynkor.agent.agent.ToolLoop
import org.json.JSONObject

/** Turns a chat into a request to the host and its outcome into a [Reply]. Blocking: call off the main thread. */
internal class ChatCompletion(
    private val context: Context,
    private val hostModels: () -> List<AiModel>,
) {

    /** [agent] is the connection to the computer; Vynkor AI needs none. */
    fun ask(agent: Agent?, active: HostProfile, target: Chat): Reply = when {
        active.cloud -> askCloud(active, target)
        agent == null -> Reply.Error(context.getString(R.string.not_connected))
        active.usesAgent -> readable { askAgent(agent, active, target) }
        else -> readable { askModel(agent, active, target) }
    }

    /** Goes on with (or drops) the tool the agent asked about. */
    fun resume(agent: Agent, confirm: Reply.Confirm, approve: Boolean): Reply = readable {
        goalReply(agent, AiClient.goalResume(agent, confirm.goalId, approve, confirm.approvalStep))
    }

    /** The computer answers with raw provider errors; Vynkor AI has its own readable ones. */
    private fun readable(call: () -> Reply): Reply = try {
        call()
    } catch (e: AiException) {
        failure(e.message.orEmpty())
    }

    private fun failure(raw: String) = Reply.Error(context.getString(AiFailure.classify(raw).text), raw)

    private fun askCloud(active: HostProfile, target: Chat): Reply {
        val phone = PhoneTools.of(context)
        val loop = loop(active, target, phone, CloudChat::toolTurn)
        val messages = listOf(CloudChat.system(phone, buildContextBlock(active.id, target))) + history(target, pictures = false)
        val reply = loop.answer(messages) { all, onDelta, onCancelable ->
            CloudChat.ask(context, all, phone.forCloud(), onDelta, onCancelable)
        }
        return Reply.Text(whole(reply), streamed = true, tools = loop.tools)
    }

    /** Says so when the model ran into its length limit, or the end looks like a mistake. */
    private fun whole(reply: AiReply): String =
        if (reply.stopReason !in CUT) reply.content
        else "${reply.content}\n\n*${context.getString(R.string.answer_cut)}*"

    private fun loop(active: HostProfile, target: Chat, phone: PhoneTools, encode: (AiReply) -> JSONObject) =
        ToolLoop(phone::run, encode) { ChatRequests.appendPartial(active.id, target.id, it) }
            .also { ChatRequests.setCancelHook(it::stop) }

    // R-05: bounded history window. Only roles the API accepts — local
    // "error" bubbles used to be sent and made the provider reject the
    // whole request.
    private fun history(target: Chat, pictures: Boolean): List<JSONObject> {
        val turns = conversation(target).takeLast(HISTORY_WINDOW)
        // the latest ones only: a request has to fit into one frame
        val withPictures = if (pictures) turns.lastOrNull { m -> m.attachments.any { it.isImage } } else null
        return turns.map { turn ->
            val text = turn.content.ifBlank { ATTACHMENT_ONLY }
            val content = if (turn === withPictures) ModelImages.content(context, target.id, text, turn.attachments) else null
            if (content == null) CloudChat.message(turn.role, text)
            else JSONObject().put("role", turn.role).put("content", content)
        }
    }

    /** Model route: ai.chat_completion over the bounded history, with the phone's own tools. */
    private fun askModel(agent: Agent, active: HostProfile, target: Chat): Reply {
        val phone = PhoneTools.of(context)
        val loop = loop(active, target, phone, AiClient::toolTurn)
        val content = try {
            askModel(agent, active, target, loop, phone)
        } catch (e: AiException) {
            // some local models know no tools and refuse the whole request
            if (loop.started || e.message?.contains("tool", ignoreCase = true) != true) throw e
            askModel(agent, active, target, loop, null)
        }
        return Reply.Text(content, streamed = true, tools = loop.tools)
    }

    private fun askModel(agent: Agent, active: HostProfile, target: Chat, loop: ToolLoop, phone: PhoneTools?): String {
        val system = listOfNotNull(phone?.prompt() ?: PhoneTools.BRIEF, buildContextBlock(active.id, target))
        val messages = history(target, pictures = true).let {
            listOf(CloudChat.message("system", system.joinToString("\n\n"))) + it
        }
        val profile = active.copy(aiModel = active.hostModel(hostModels()))
        // CD-03: streamed — text shows up as it is generated, and Stop ends
        // the generation host-side instead of just hiding the reply
        return whole(
            loop.answer(messages) { all, onDelta, onCancelable ->
                AiClient.chatStream(agent, profile, all, phone?.forHostModel(), onDelta, onCancelable)
            },
        )
    }

    /** Agent route: the last user turn is the goal, the rest is context. */
    private fun askAgent(agent: Agent, active: HostProfile, target: Chat): Reply {
        val turns = conversation(target)
        val lastUser = turns.indexOfLast { it.role == "user" }
        val goal = turns.getOrNull(lastUser)?.content?.ifBlank { ATTACHMENT_ONLY } ?: return Reply.Error(context.getString(R.string.agent_goal_empty))
        val prior = turns.take(maxOf(lastUser, 0)).takeLast(HISTORY_WINDOW)
            .joinToString("\n") { "${if (it.role == "user") "User" else "Assistant"}: ${it.content}" }
        val background = listOfNotNull(
            buildContextBlock(active.id, target),
            prior.ifBlank { null }?.let { "Conversation so far:\n$it" },
        ).joinToString("\n\n").ifBlank { null }
        val phone = PhoneTools.of(context)
        return goalReply(agent, AiClient.goalStart(agent, active, goal, background, target.title, phone.forAgent(), phone.note()))
    }

    private fun goalReply(agent: Agent, outcome: GoalOutcome): Reply = when (outcome) {
        is GoalOutcome.Answer ->
            if (outcome.text.isBlank()) Reply.Error(context.getString(R.string.agent_goal_empty))
            else Reply.Text(outcome.text, tools = outcome.tools)
        is GoalOutcome.NeedsConfirmation -> Reply.Confirm(
            outcome.goalId, outcome.tool, outcome.approvalStep,
            AiClient.pendingParams(agent, outcome.goalId, outcome.tool),
        )
        is GoalOutcome.Declined ->
            Reply.Text(outcome.detail.ifBlank { context.getString(R.string.agent_goal_declined) })
        is GoalOutcome.Failed ->
            if (outcome.status == "max_steps_reached" && outcome.detail.isBlank()) {
                Reply.Error(context.getString(R.string.agent_goal_max_steps))
            } else if (outcome.status == "max_steps_reached") {
                Reply.Text(outcome.detail, tools = outcome.tools)
            } else {
                failure(outcome.detail.ifBlank { outcome.status })
            }
    }

    /** user/assistant turns only — local error bubbles never go to the host. */
    private fun conversation(target: Chat): List<ChatMessage> =
        target.messages.filter { it.role == "user" || it.role == "assistant" }

    /** System-role block: project name + project files + last user attachments. */
    private fun buildContextBlock(profileId: String, chat: Chat): String? {
        val projectId = chat.projectId.takeIf { it.isNotBlank() }
        val sources = mutableListOf<AiContext.Source>()
        sources += ProjectFilesStore.contextSources(context, profileId, projectId)
        chat.messages.lastOrNull { it.role == "user" && it.attachments.isNotEmpty() }
            ?.attachments
            ?.forEach { attachment ->
                sources += AiContext.Source(
                    name = attachment.name,
                    typeLabel = attachmentTypeLabel(attachment),
                    sizeLabel = attachment.humanSize(),
                    textContent = AttachmentStore.readTextForContext(context, chat.id, attachment),
                )
            }
        val projectName = projectId?.let { pid ->
            ProjectStore.list(context, profileId).firstOrNull { it.id == pid }?.name
        }
        return AiContext.buildBlock(projectName, sources)
    }

    private fun attachmentTypeLabel(attachment: Attachment): String = when {
        attachment.isImage -> "photo"
        attachment.isVideo -> "video"
        else -> "file"
    }

    private companion object {
        /** Stop reasons of an answer that ran out of room. */
        val CUT = setOf("max_tokens", "length")

        /** Stand-in text for a turn that carried only attachments. */
        const val ATTACHMENT_ONLY = "(see attached files)"

        /** History window sent to the host AI per message (R-05 payload budget). */
        const val HISTORY_WINDOW = 20
    }
}
