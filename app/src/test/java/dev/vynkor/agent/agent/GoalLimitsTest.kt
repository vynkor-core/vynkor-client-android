package dev.vynkor.agent.agent

import dev.vynkor.agent.agent.AiClient.bytes
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The agent plugin counts bytes: goal 4000, context 8000. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GoalLimitsTest {
    @Test
    fun `a long russian request is sent whole`() {
        val ask = "я".repeat(3900) + "конец"
        val (goal, context) = AiClient.fitGoal(ask, "старое ".repeat(2000))
        assertTrue(goal.bytes() <= 4000)
        assertTrue(context!!.bytes() <= 8000)
        assertTrue(context.endsWith(ask))
        assertNull(AiClient.goalLimit(ask))
    }

    @Test
    fun `a russian history fits into the context`() {
        val (goal, context) = AiClient.fitGoal("привет", "ж".repeat(6000))
        assertEquals("привет", goal)
        assertEquals("ж".repeat(4000), context)
    }

    @Test
    fun `characters are not cut in half`() {
        with(AiClient) {
            assertEquals("ab😀", "ab😀cd".takeBytes(6))
            assertEquals("ab", "ab😀cd".takeBytes(5))
            assertEquals("cd", "ab😀cd".takeLastBytes(4))
        }
        assertEquals(3950, AiClient.goalLimit("ы".repeat(5000)))
    }

    @Test
    fun `arguments come from the step the goal is halted at`() {
        fun goal(last: String) = JSONObject("""{"steps":[
            {"kind":"halt_confirm","detail":{"tool":"email_send","params":{"to":"old"}}},{"kind":"tool_ok"},$last]}""")
        val halted = goal("""{"kind":"halt_confirm","detail":{"tool":"email_send","params":{"to":"new"}}}""")
        assertEquals("new", JSONObject(AiClient.pendingParams(halted, "email_send")!!).getString("to"))
        assertNull(AiClient.pendingParams(halted, "fs_delete"))
        assertNull(AiClient.pendingParams(goal("""{"kind":"model"}"""), "email_send"))
    }
}
