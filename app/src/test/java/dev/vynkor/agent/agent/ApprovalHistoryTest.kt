package dev.vynkor.agent.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApprovalHistoryTest {
    @Test fun decisionsStayBoundToTheMatchingTool() {
        val task = JSONObject("""{"status":"needs_confirmation","pending_tool":"write","steps":[
            {"kind":"halt_confirm","detail":{"tool":"mail","params":"secret"}},
            {"kind":"declined","detail":{"tool":"mail"}},
            {"kind":"halt_confirm","detail":{"tool":"read"}},
            {"kind":"tool_ok","detail":{"tool":"other"}},
            {"kind":"halt_confirm","detail":{"tool":"write"}}
        ]}""")
        val history = AiClient.decisions(task)
        assertEquals(listOf(AiClient.Decision.PENDING, AiClient.Decision.UNKNOWN, AiClient.Decision.DECLINED), history.map { it.decision })
        assertFalse(history.toString().contains("secret"))
    }
}
