package dev.vynkor.agent.agent

import dev.vynkor.agent.ActionReplyStatus
import dev.vynkor.agent.Agent
import org.json.JSONArray
import org.json.JSONObject

class AiException(message: String) : Exception(message)

data class AiReply(
    val content: String,
    val stopReason: String,
    val inputTokens: Long,
    val outputTokens: Long,
    /** Tools the model wants to run before it answers. */
    val toolCalls: List<ToolCall> = emptyList(),
)

data class AiModel(
    val id: String,
    val provider: String,
    val baseUrl: String,
    val apiKeyEnv: String,
    val isDefault: Boolean,
)

data class AiAgent(
    val id: String,
    val name: String,
    val modelId: String,
    val systemPrompt: String,
    val goal: String,
    val description: String,
    val isDefault: Boolean,
)

/** Terminal state of one host `agent` goal. */
sealed interface GoalOutcome {
    data class Answer(val text: String) : GoalOutcome
    /** The model picked a tool marked requires_confirmation; host waits for goal_resume. */
    data class NeedsConfirmation(val goalId: String, val tool: String, val approvalStep: Int? = null) : GoalOutcome
    data class Declined(val detail: String) : GoalOutcome
    data class Failed(val status: String, val detail: String) : GoalOutcome
}

/**
 * Thin wrapper over the host `ai` and `agent` plugins. The plugin keeps its own database
 * of declared + auto-discovered models and agent profiles (host-side), so
 * the app asks the host for the list (`list_models`/`list_agents`) instead
 * of carrying provider/base_url/api_key_env itself. `chat_completion` names
 * either an agent (`agent_id`) or a model id; the host resolves the
 * endpoint and the API key (which never travels).
 */
object AiClient {
    private const val TIMEOUT_MS = 30_000u

    /** Longest silence between stream frames before giving up (CD-03). */
    private const val STREAM_IDLE_MS = 60_000L

    /** A goal is a whole plan/act loop (several completions + tool calls). */
    private const val AGENT_TIMEOUT_MS = 300_000u
    private const val GOAL_MAX_CHARS = 4000
    private const val CONTEXT_MAX_CHARS = 12_000
    private const val TITLE_MAX_CHARS = 60
    private const val NOTE_MAX_CHARS = 1000

    /** The model's own turn with its tool calls, as `ai` wants it back. */
    internal fun toolTurn(reply: AiReply): JSONObject {
        val calls = JSONArray()
        reply.toolCalls.forEach {
            calls.put(JSONObject().put("id", it.id).put("name", it.name).put("arguments_json", it.arguments))
        }
        return JSONObject().put("role", "assistant").put("content", reply.content.ifBlank { null } ?: JSONObject.NULL)
            .put("tool_calls", calls)
    }

    /**
     * CD-03: the same completion, streamed. `onDelta` gets text as the model
     * produces it (on this IO thread); `onCancelable` receives a stop hook
     * that ends the host-side generation, after which this returns what
     * arrived so far with stopReason [ChatStream.STOPPED].
     */
    fun chatStream(
        agent: Agent,
        profile: HostProfile,
        messages: List<JSONObject>,
        tools: JSONArray?,
        onDelta: (String) -> Unit,
        onCancelable: ((() -> Unit)) -> Unit,
    ): AiReply {
        val stream = ChatStream(onDelta)
        val params = chatParams(profile, messages, tools)
        val id = agent.requestStream(
            "kernel",
            "chat_completion",
            params.toString().toByteArray(Charsets.UTF_8),
            TIMEOUT_MS,
            stream,
        )
        onCancelable {
            agent.cancelStream(id)
            stream.stop()
        }
        return try {
            stream.await(STREAM_IDLE_MS)
        } finally {
            // a no-op for a finished stream; closes the session an old,
            // non-streaming `ai` left open, or one we stopped waiting on
            agent.cancelStream(id)
        }
    }

    private fun chatParams(
        profile: HostProfile,
        messages: List<JSONObject>,
        tools: JSONArray?,
    ): JSONObject {
        return JSONObject().apply {
            if (profile.aiAgent.isNotBlank()) {
                put("agent_id", profile.aiAgent)
            } else {
                put("model", profile.aiModel)
            }
            put("messages", JSONArray(messages))
            if (tools != null && tools.length() > 0) put("tools", tools)
            put("max_tokens", 1024)
            put("timeout_ms", 30_000)
        }
    }

    // ------------------------------------------------------ agent plugin

    /**
     * Runs one goal on the host `agent` plugin (`goal_start`): the plugin
     * plans, calls tools through the kernel and answers. Synchronous on the
     * host side, so the timeout covers a whole multi-step loop.
     */
    fun goalStart(
        agent: Agent,
        profile: HostProfile,
        goal: String,
        context: String?,
        title: String,
        deviceTools: JSONArray,
        deviceNote: String,
    ): GoalOutcome {
        val params = JSONObject().apply {
            put("goal", goal.take(GOAL_MAX_CHARS).ifBlank { "(see context)" })
            if (!context.isNullOrBlank()) put("context", context.takeLast(CONTEXT_MAX_CHARS))
            if (title.isNotBlank()) put("title", title.take(TITLE_MAX_CHARS))
            if (profile.aiAgent.isNotBlank()) put("agent_id", profile.aiAgent)
            // an agent plugin before 0.1.10 ignores both
            put("device_tools", deviceTools)
            put("device_note", deviceNote.take(NOTE_MAX_CHARS))
        }
        return parseGoal(request(agent, "goal_start", params, AGENT_TIMEOUT_MS))
    }

    /** Answers a `needs_confirmation` halt: runs (or declines) the pending tool. */
    fun goalResume(agent: Agent, goalId: String, approve: Boolean, approvalStep: Int? = null): GoalOutcome {
        val params = JSONObject().put("id", goalId).put("approve", approve)
        approvalStep?.let { params.put("approval_step", it) }
        return parseGoal(request(agent, "goal_resume", params, AGENT_TIMEOUT_MS))
    }

    enum class Decision { ALLOWED, DECLINED, FAILED, PENDING, UNKNOWN }
    data class Approval(val tool: String, val decision: Decision, val updated: Long)
    data class ApprovalPage(val entries: List<Approval>, val partial: Boolean)

    /** Project only tool names and outcomes. Never copy arguments or chat text into history. */
    internal fun decisions(goal: JSONObject): List<Approval> = buildList {
        val steps = goal.optJSONArray("steps") ?: return@buildList
        for (i in steps.length() - 1 downTo 0) {
            val step = steps.optJSONObject(i) ?: continue
            if (step.optString("kind") != "halt_confirm") continue
            val tool = step.optJSONObject("detail")?.optString("tool")?.takeIf { it.isNotEmpty() } ?: continue
            val next = steps.optJSONObject(i + 1)
            val result = when {
                i == steps.length() - 1 && goal.optString("status") == "needs_confirmation" &&
                    goal.optString("pending_tool") == tool -> Decision.PENDING
                next?.optJSONObject("detail")?.optString("tool") != tool -> Decision.UNKNOWN
                else -> when (next.optString("kind")) {
                    "tool_ok" -> Decision.ALLOWED
                    "tool_error" -> Decision.FAILED
                    "declined" -> Decision.DECLINED
                    else -> Decision.UNKNOWN
                }
            }
            add(Approval(tool.filterNot(Char::isISOControl).take(80), result, goal.optLong("updated_at_ms")))
        }
    }

    fun recentApprovals(agent: Agent, active: () -> Boolean): ApprovalPage {
        val goals = request(agent, "goal_list", JSONObject().put("limit", 12), 6000u).getJSONArray("goals")
        val entries = mutableListOf<Approval>()
        val deadline = android.os.SystemClock.elapsedRealtime() + 12000
        var partial = false
        for (i in 0 until minOf(goals.length(), 12)) {
            if (!active() || android.os.SystemClock.elapsedRealtime() >= deadline) {
                partial = true
                break
            }
            val id = goals.optJSONObject(i)?.optString("id").orEmpty()
            val goal = if (id.isEmpty()) null else runCatching {
                request(agent, "goal_get", JSONObject().put("id", id), 3500u).optJSONObject("goal")
            }.getOrNull()
            if (goal == null || goal.optString("id") != id) partial = true else entries.addAll(decisions(goal))
        }
        return ApprovalPage(entries, partial)
    }

    internal fun parseGoal(o: JSONObject): GoalOutcome {
        val id = o.optString("id")
        val answer = o.optString("final_answer")
        return when (val status = o.optString("status")) {
            "completed" -> GoalOutcome.Answer(answer)
            "needs_confirmation" -> GoalOutcome.NeedsConfirmation(id, o.optString("pending_tool"), o.optInt("approval_step").takeIf { it > 0 })
            "declined" -> GoalOutcome.Declined(answer.ifBlank { o.optString("pending_tool") })
            "max_steps_reached" -> GoalOutcome.Failed(status, answer)
            else -> GoalOutcome.Failed(status, o.optString("error").ifBlank { answer })
        }
    }

    /** Models the host can complete with (declared + auto-discovered). */
    fun listModels(agent: Agent): List<AiModel> {
        val arr = requestArray(agent, "list_models")
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("id")
                if (id.isBlank()) continue
                add(
                    AiModel(
                        id = id,
                        provider = o.optString("provider"),
                        baseUrl = o.optString("base_url"),
                        apiKeyEnv = o.optString("api_key_env"),
                        isDefault = o.optBoolean("is_default"),
                    )
                )
            }
        }
    }

    /** Agent profiles defined on the host. */
    fun listAgents(agent: Agent): List<AiAgent> {
        val arr = requestArray(agent, "list_agents")
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(
                    AiAgent(
                        id = o.optString("id"),
                        name = o.optString("name").ifBlank { o.optString("id") },
                        modelId = o.optString("model_id"),
                        systemPrompt = o.optString("system_prompt"),
                        goal = o.optString("goal"),
                        description = o.optString("description"),
                        isDefault = o.optBoolean("is_default"),
                    )
                )
            }
        }
    }

    private fun requestArray(agent: Agent, action: String): JSONArray =
        JSONArray(requestRaw(agent, action, JSONObject()))

    private fun request(
        agent: Agent,
        action: String,
        params: JSONObject,
        timeoutMs: UInt = TIMEOUT_MS,
    ): JSONObject = JSONObject(requestRaw(agent, action, params, timeoutMs))

    private fun requestRaw(
        agent: Agent,
        action: String,
        params: JSONObject,
        timeoutMs: UInt = TIMEOUT_MS,
    ): String {
        val reply = agent.request(
            "kernel",
            action,
            params.toString().toByteArray(Charsets.UTF_8),
            timeoutMs,
        )
        if (reply.status != ActionReplyStatus.OK) {
            val detail = reply.error.ifBlank { reply.status.name }
            throw AiException(detail)
        }
        return String(reply.dataJson, Charsets.UTF_8)
    }
}