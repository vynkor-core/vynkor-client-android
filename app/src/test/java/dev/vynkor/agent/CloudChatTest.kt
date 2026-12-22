package dev.vynkor.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.vynkor.agent.agent.AiException
import dev.vynkor.agent.agent.HostProfile
import dev.vynkor.agent.agent.HostStatus
import dev.vynkor.agent.agent.ProfileStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudChatTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun sse(vararg data: String) = data.joinToString("") { "data: $it\n\n" }.reader().buffered()

    @Test
    fun `an answer is put together from the stream`() {
        val seen = mutableListOf<String>()
        val reply = CloudChat.read(
            (": keep-alive\n\n" + sse(
                """{"choices":[{"delta":{"role":"assistant","content":null},"finish_reason":null}]}""",
                """{"choices":[{"delta":{"reasoning_content":"hm"}}]}""",
                """{"choices":[{"delta":{"content":"При"}}]}""",
                """{"choices":[{"delta":{"content":"вет"},"finish_reason":"stop"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":3}}""",
                "[DONE]",
                """{"choices":[{"delta":{"content":"late"}}]}""",
            ).readText()).reader().buffered(),
            seen::add,
        )
        assertEquals(listOf("При", "вет"), seen)
        assertEquals("Привет", reply.content)
        assertEquals("stop", reply.stopReason)
        assertEquals(12L, reply.inputTokens)
        assertEquals(3L, reply.outputTokens)
    }

    @Test
    fun `an error in the middle of the stream is not an answer`() {
        assertThrows(AiException::class.java) { CloudChat.read(sse("""{"error":{"message":"overloaded"}}""")) {} }
    }

    @Test
    fun `there is one system message and the history follows it`() {
        val body = CloudChat.body(listOf("user" to "hi", "assistant" to "hello", "user" to "bye"), "Project: Garden")
        val messages = body.getJSONArray("messages")
        assertTrue(body.getBoolean("stream"))
        assertEquals(
            listOf("system", "user", "assistant", "user"),
            (0 until messages.length()).map { messages.getJSONObject(it).getString("role") },
        )
        assertTrue(messages.getJSONObject(0).getString("content").endsWith("Project: Garden"))
    }

    @Test
    fun `a refusal says what to do`() {
        fun error(code: String, message: String) =
            JSONObject().put("error", JSONObject().put("code", code).put("message", message)).toString()
        fun said(code: Int, body: String) = CloudChat.refusal(context, code, body)
        assertEquals(context.getString(R.string.cloud_chat_signed_out), said(401, ""))
        assertEquals(context.getString(R.string.cloud_chat_no_credits), said(402, error("insufficient_quota", "used up")))
        val blocked = "This Vynkor account is blocked. Write to support."
        assertEquals(blocked, said(402, error("insufficient_quota", blocked)))
        assertEquals("Too long.", said(400, error("bad_request", "Too long.")))
        assertEquals(context.getString(R.string.cloud_chat_offline), said(502, error("upstream_unavailable", "x")))
        assertEquals(context.getString(R.string.cloud_chat_offline), said(404, "<html>"))
    }

    @Test
    fun `vynkor ai is reachable without a connection, a computer is not`() {
        assertEquals(HostStatus.Connected, HostProfile(id = HostProfile.CLOUD_ID).link(HostStatus.Idle))
        assertEquals(HostStatus.Idle, HostProfile(id = "pc").link(HostStatus.Idle))
        assertEquals(HostStatus.Idle, null.link(HostStatus.Idle))
    }

    @Test
    fun `it is not offered before signing in`() {
        CloudChat.enroll(context)
        assertNull(ProfileStore.get(context, HostProfile.CLOUD_ID))
    }

    @Test
    fun `the state of the cloud server`() {
        fun state(json: String) = CloudServer.parse(JSONObject(json))
        assertEquals(CloudServer.NONE, CloudServer.parse(null))
        assertEquals(CloudServer.NONE, state("""{"included":null,"server":null}"""))
        assertEquals(CloudServer.INCLUDED, state("""{"included":{"id":"s"},"server":null}"""))
        assertEquals(CloudServer.STOPPED, state("""{"included":null,"server":{"state":"stopped"}}"""))
        assertEquals(CloudServer.RUNNING, state("""{"included":{"id":"s"},"server":{"state":"running"}}"""))
    }
}
