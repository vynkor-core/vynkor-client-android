package dev.vynkor.agent

import dev.vynkor.agent.PhoneTools.Need
import dev.vynkor.agent.agent.AiClient
import dev.vynkor.agent.agent.AiReply
import dev.vynkor.agent.agent.ToolCall
import dev.vynkor.agent.agent.ToolLoop
import dev.vynkor.agent.agent.UsedTool
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneToolsTest {
    private val ran = mutableListOf<String>()

    private fun phone(vararg missing: Need, answer: String = "{}") = PhoneTools({ it !in missing }) { ability, params ->
        ran += "$ability ${String(params)}"
        ActionReply(ActionReplyStatus.OK, answer.toByteArray(), "")
    }

    private fun verbs(phone: PhoneTools, name: String) =
        phone.tools.first { it.name == name }.parameters.getJSONObject("properties").getJSONObject("action").getJSONArray("enum").toString()

    @Test
    fun `everything allowed is offered in each of the three formats`() {
        val phone = phone()
        assertEquals(
            setOf(
                "flashlight", "calls", "sms", "contacts", "calendar", "launcher", "ringer", "dnd", "brightness",
                "clipboard", "battery", "geo", "wifi", "bluetooth", "device",
            ),
            phone.tools.map { it.name }.toSet(),
        )
        assertFalse(phone.note().contains("not allowed"))
        assertTrue(phone.note().startsWith(PhoneTools.BRIEF))
        listOf(phone.forAgent(), phone.forHostModel(), phone.forCloud()).forEach { assertEquals(15, it.length()) }
        // the limits of the agent plugin's goal_start.device_tools
        phone.tools.forEach {
            assertTrue(it.name, it.name.matches(Regex("[0-9a-z_]{1,32}")))
            assertTrue(it.name, it.description.toByteArray().size <= 1000)
            assertTrue(it.name, it.parameters.toString().toByteArray().size <= 4096)
        }
    }

    @Test
    fun `what is not allowed is not offered but named`() {
        val phone = phone(Need.SMS_SEND, Need.CONTACTS)
        assertEquals("""["inbox"]""", verbs(phone, "sms"))
        assertTrue(phone.tools.none { it.name == "contacts" })
        assertTrue(phone.note().contains("not allowed on the phone yet: sending SMS, contacts."))
        // nothing the model makes up gets through to a permission the user withheld
        assertTrue(phone.run(ToolCall("1", "sms", """{"action":"send","to":"+1","text":"x"}""")).startsWith("error: action"))
        assertTrue(phone.run(ToolCall("1", "contacts", "{}")).startsWith("error: there is no tool"))
        assertTrue(ran.isEmpty())
    }

    @Test
    fun `a phone without a radio or a flash does not ask for a permission`() {
        val phone = phone(Need.TELEPHONY, Need.CALL, Need.SMS_SEND, Need.FLASH)
        assertTrue(phone.tools.none { it.name in setOf("sms", "calls", "flashlight") })
        assertFalse(phone.note().contains("not allowed"))
    }

    @Test
    fun `every answer of a tool is text for the model`() {
        assertEquals("{}", phone().run(ToolCall("1", "battery", "")))
        assertTrue(phone().run(ToolCall("1", "battery", "[1")).startsWith("error: the arguments"))
        assertTrue(phone(answer = "x".repeat(50_000)).run(ToolCall("1", "battery", "{}")).length < 13_000)
        val refusing = PhoneTools({ true }) { _, _ -> ActionReply(ActionReplyStatus.ERROR, ByteArray(0), "declined on the device") }
        assertEquals("error: declined on the device", refusing.run(ToolCall("1", "calls", """{"action":"dial","number":"112"}""")))
    }

    private fun says(text: String, vararg calls: ToolCall) = AiReply(text, "", 0, 0, calls.toList())

    @Test
    fun `the loop runs the tool, returns its answer and joins the words`() {
        val seen = StringBuilder()
        val phone = phone(answer = """{"on":true}""")
        val loop = ToolLoop(phone::run, AiClient::toolTurn) { seen.append(it) }
        val asked = mutableListOf<List<JSONObject>>()
        val replies = ArrayDeque(
            listOf(says("On it.", ToolCall("c1", "flashlight", """{"action":"on"}""")), says("The light is on.")),
        )
        val reply = loop.answer(listOf(JSONObject().put("role", "user"))) { all, onDelta, _ ->
            asked += all.toList()
            replies.removeFirst().also { if (asked.size == 1) onDelta(it.content) }
        }
        assertEquals("On it.\n\nThe light is on.", reply.content)
        assertEquals(reply.content, seen.toString())
        assertEquals(listOf("""flashlight {"action":"on"}"""), ran)
        assertEquals(listOf(UsedTool("flashlight")), loop.tools)
        assertEquals(listOf("user", "assistant", "tool"), asked[1].map { it.getString("role") })
        assertEquals("c1", asked[1][2].getString("tool_call_id"))
        assertEquals("""{"on":true}""", asked[1][2].getString("content"))
        assertEquals("""{"action":"on"}""", asked[1][1].getJSONArray("tool_calls").getJSONObject(0).getString("arguments_json"))
    }

    @Test
    fun `a model that never stops calling is stopped`() {
        var asked = 0
        ToolLoop(phone()::run, AiClient::toolTurn) {}.answer(emptyList()) { _, _, _ ->
            asked++
            says("", ToolCall("c$asked", "battery", "{}"))
        }
        assertEquals(ToolLoop.MAX_ROUNDS, ran.size)
        assertEquals(ToolLoop.MAX_ROUNDS + 2, asked)
    }

    @Test
    fun `after Stop no tool is run`() {
        lateinit var loop: ToolLoop
        var cancelled = 0
        loop = ToolLoop(phone()::run, AiClient::toolTurn) {}
        loop.answer(emptyList()) { _, _, onCancelable ->
            onCancelable { cancelled++ }
            loop.stop()
            says("", ToolCall("1", "flashlight", """{"action":"on"}"""))
        }
        assertEquals(1, cancelled)
        assertTrue(ran.isEmpty())
    }

    @Test
    fun `the note fits the computer's limit with nothing allowed`() {
        val note = PhoneTools(has = { false }, screen = "Возможности телефона") { _, _ -> error("not called") }.note()
        assertTrue("${note.toByteArray().size}", note.toByteArray().size <= 1000)
    }
}
