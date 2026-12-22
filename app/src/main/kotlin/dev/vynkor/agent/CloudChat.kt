package dev.vynkor.agent

import android.content.Context
import dev.vynkor.agent.agent.AgentService
import dev.vynkor.agent.agent.AiException
import dev.vynkor.agent.agent.AiReply
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.agent.HostStatus
import dev.vynkor.agent.agent.ProfileStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.net.URL
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

/**
 * Vynkor AI answering straight from vynkor-cloud, no computer involved. It is
 * kept as one more profile next to the computers, so chats, projects and
 * backups work the same; what differs is that there is nothing to connect to.
 */
internal object CloudChat {
    private const val MODEL = "vynkor-ai"
    private const val CONNECT_MS = 10_000

    /** Longest silence before giving up; the first words can take a while. */
    private const val IDLE_MS = 90_000

    /** Puts Vynkor AI on the list once the phone is signed in. Never steals the place of a chosen computer. */
    fun enroll(context: Context) {
        if (ProfileStore.get(context, HostProfile.CLOUD_ID) != null || CloudApi(context).token == null) return
        ProfileStore.save(
            context,
            HostProfile(
                id = HostProfile.CLOUD_ID,
                name = context.getString(R.string.cloud_ai_name),
                chatTarget = HostProfile.CHAT_TARGET_AI,
                aiModel = MODEL,
            ),
        )
    }

    /** Signing out takes it off the list; its chats stay on the phone for the next sign-in. */
    fun leave(context: Context) {
        val wasActive = ProfileStore.active(context)?.cloud == true
        ProfileStore.delete(context, HostProfile.CLOUD_ID)
        if (wasActive) AgentService.restartIfRunning(context)
    }

    fun choose(context: Context) {
        enroll(context)
        ProfileStore.setActive(context, HostProfile.CLOUD_ID)
        AgentService.restartIfRunning(context)
    }

    /** Blocking: one streamed answer. A stopped or cut-off one returns what arrived. */
    fun ask(
        context: Context,
        messages: List<Pair<String, String>>,
        background: String?,
        onDelta: (String) -> Unit,
        onCancelable: ((() -> Unit)) -> Unit,
    ): AiReply {
        val token = CloudApi(context).token ?: throw AiException(context.getString(R.string.cloud_chat_signed_out))
        val conn = URL("${CloudApi.ORIGIN}/v1/chat/completions").openConnection() as HttpsURLConnection
        // closing a TLS socket writes to it, which the UI thread may not do
        onCancelable { thread(name = "cloud-chat-stop") { conn.disconnect() } }
        val text = StringBuilder()
        try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = CONNECT_MS
            conn.readTimeout = IDLE_MS
            conn.doOutput = true
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "text/event-stream")
            conn.outputStream.use { it.write(body(messages, background).toString().toByteArray()) }
            val code = conn.responseCode
            if (code != 200) {
                val error = runCatching { conn.errorStream.bufferedReader().use { it.readText() } }.getOrDefault("")
                throw AiException(refusal(context, code, error))
            }
            return conn.inputStream.bufferedReader().use { reader ->
                read(reader) {
                    text.append(it)
                    onDelta(it)
                }
            }.also { if (it.content.isBlank()) throw AiException(context.getString(R.string.cloud_chat_empty)) }
        } catch (_: IOException) {
            if (text.isBlank()) throw AiException(context.getString(R.string.cloud_chat_offline))
            return AiReply("$text\n\n_${context.getString(R.string.cloud_chat_cut)}_", "cut", 0, 0)
        } finally {
            conn.disconnect()
        }
    }

    internal fun body(messages: List<Pair<String, String>>, background: String?): JSONObject {
        val list = JSONArray().put(message("system", listOfNotNull(preface(), background).joinToString("\n\n")))
        messages.forEach { (role, content) -> list.put(message(role, content)) }
        return JSONObject().put("model", MODEL).put("stream", true).put("messages", list)
    }

    /** Without it the model promises to look into a calendar or files it cannot reach. */
    private fun preface(): String {
        val now = DateFormat.getDateTimeInstance(DateFormat.FULL, DateFormat.SHORT, Locale.ENGLISH).format(Date())
        return "You are talking to the user in the Vynkor Orb phone app. Now: $now (${TimeZone.getDefault().id}). " +
            "In this chat you have no tools and no access to the user's computer, phone, files, mail, calendar or " +
            "the internet. When a request needs them, say so and suggest connecting a computer with Vynkor in the app. " +
            "Answers may be read aloud: keep them short unless asked for more."
    }

    private fun message(role: String, content: String) = JSONObject().put("role", role).put("content", content)

    /** OpenAI-style SSE until `[DONE]` or the end of the stream. */
    internal fun read(reader: BufferedReader, onDelta: (String) -> Unit): AiReply {
        val text = StringBuilder()
        var reason = ""
        var usage: JSONObject? = null
        while (true) {
            val line = reader.readLine() ?: break
            if (!line.startsWith("data:")) continue
            val data = line.substring(5).trim()
            if (data == "[DONE]") break
            val chunk = runCatching { JSONObject(data) }.getOrNull() ?: continue
            chunk.optJSONObject("error")?.let { throw AiException(it.optString("message")) }
            chunk.optJSONObject("usage")?.let { usage = it }
            val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: continue
            if (!choice.isNull("finish_reason")) reason = choice.optString("finish_reason")
            val delta = choice.optJSONObject("delta") ?: continue
            val piece = if (delta.isNull("content")) "" else delta.optString("content")
            if (piece.isNotEmpty()) {
                text.append(piece)
                onDelta(piece)
            }
        }
        return AiReply(
            text.toString(), reason,
            usage?.optLong("prompt_tokens") ?: 0, usage?.optLong("completion_tokens") ?: 0,
        )
    }

    /** What to do about it, in the app's language; anything unknown in the server's own words. */
    internal fun refusal(context: Context, code: Int, body: String): String {
        val error = runCatching { JSONObject(body).getJSONObject("error") }.getOrNull()
        val said = error?.optString("message").orEmpty()
        return when {
            code == 401 -> context.getString(R.string.cloud_chat_signed_out)
            // the same code covers a blocked account, where topping up is no help
            error?.optString("code") == "insufficient_quota" && !said.contains("blocked") ->
                context.getString(R.string.cloud_chat_no_credits)
            error?.optString("code") == "daily_limit" -> context.getString(R.string.cloud_chat_daily_limit)
            error?.optString("code") == "rate_limited" -> context.getString(R.string.cloud_chat_too_often)
            code >= 500 || said.isBlank() -> context.getString(R.string.cloud_chat_offline)
            else -> said
        }
    }
}

/** Vynkor AI needs no connection of ours, so it always counts as reachable. */
internal fun HostProfile?.link(status: HostStatus): HostStatus =
    if (this?.cloud == true) HostStatus.Connected else status
