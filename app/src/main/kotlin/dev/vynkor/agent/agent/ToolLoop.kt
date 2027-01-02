package dev.vynkor.agent.agent

import org.json.JSONObject

/** One tool the model wants to run; [arguments] is the JSON text it wrote. */
data class ToolCall(val id: String, val name: String, val arguments: String)

/**
 * Asks the model, runs the tools it names and asks again with their results,
 * until it answers in words. The wire formats of Vynkor Cloud and the host's
 * `ai` differ, so the caller sends the request and encodes the model's turn.
 */
internal class ToolLoop(
    private val run: (ToolCall) -> String,
    private val encode: (AiReply) -> JSONObject,
    private val onDelta: (String) -> Unit,
) {
    fun interface Step {
        fun ask(messages: List<JSONObject>, onDelta: (String) -> Unit, onCancelable: (() -> Unit) -> Unit): AiReply
    }

    /** True once something was said or done: the request must not be repeated from the start. */
    var started = false
        private set

    private val called = mutableListOf<UsedTool>()

    /** What was run so far, in order. */
    val tools: List<UsedTool> get() = called.toList()

    @Volatile
    private var stopped = false

    @Volatile
    private var cancel: (() -> Unit)? = null

    /** Ends the running answer; no further tool is started. */
    fun stop() {
        stopped = true
        cancel?.invoke()
    }

    fun answer(messages: List<JSONObject>, step: Step): AiReply {
        val all = messages.toMutableList()
        val text = StringBuilder()
        var round = 0
        while (true) {
            var said = false
            val say = { piece: String ->
                // words before a tool call and after it are two paragraphs
                val gap = if (!said && text.isNotEmpty()) "\n\n" else ""
                said = true
                started = true
                text.append(gap).append(piece)
                onDelta(gap + piece)
            }
            val reply = step.ask(all, say) {
                cancel = it
                if (stopped) it()
            }
            // a host that does not stream answers in one piece
            if (!said && reply.content.isNotBlank()) say(reply.content)
            if (reply.toolCalls.isEmpty() || stopped || round > MAX_ROUNDS) {
                return reply.copy(content = text.toString(), toolCalls = emptyList())
            }
            started = true
            all += encode(reply)
            // the API wants an answer to every call, also to those that are not run
            for (call in reply.toolCalls) {
                val result = when {
                    stopped -> "error: the user stopped the answer"
                    round >= MAX_ROUNDS -> "error: too many calls in a row; answer the user now, without tools"
                    else -> run(call).also { called += UsedTool(call.name, ok = !it.startsWith("error: ")) }
                }
                all += JSONObject().put("role", "tool").put("tool_call_id", call.id).put("content", result)
            }
            if (stopped) return reply.copy(content = text.toString(), toolCalls = emptyList())
            round++
        }
    }

    companion object {
        const val MAX_ROUNDS = 8
    }
}
