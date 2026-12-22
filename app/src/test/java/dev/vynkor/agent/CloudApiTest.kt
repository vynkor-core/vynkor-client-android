package dev.vynkor.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Bodies as vynkor-cloud `account.rs` writes them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudApiTest {

    @Test
    fun `account with a plan, a wallet and offers`() {
        val me = CloudMe.parse(
            JSONObject(
                """{"email":"a@b.c","name":null,"plan":"basic","plan_title":"Basic","active":true,"period_end":1790000000,
                "plan_credits":12000,"plan_credits_total":17500,"wallet_credits":300,"credits":12300,"answers_left":3075,
                "period_usage":{"calls":7,"input_tokens":1,"output_tokens":2,"credits":5500},"blocked":null,"payments_open":true,
                "plans":[{"id":"plus","title":"Plus","price_usd":12.0,"credits":42000,"answers":10500,"days":30}],
                "topups":[{"id":"small","title":"10 000 credits","price_usd":3.0,"credits":10000,"answers":2500}]}""",
            ),
        )
        assertEquals("", me.name)
        assertNull(me.blocked)
        assertEquals(12300, me.credits)
        assertEquals(5500, me.periodCredits)
        assertEquals(listOf("plan", "topup"), me.offers.map { it.kind })
        assertEquals(0, me.offers[1].days)
    }

    @Test
    fun `usage sums its days`() {
        val usage = CloudUsage.parse(
            JSONObject(
                """{"days":[{"day":1,"calls":2,"credits":30},{"day":2,"calls":0,"credits":0},{"day":3,"calls":1,"credits":5}],
                "total":{},"recent":[{"at":3,"device":"PC","input_tokens":10,"cached_tokens":0,"output_tokens":4,"credits":5}]}""",
            ),
        )
        assertEquals(3, usage.calls)
        assertEquals(35, usage.credits)
        assertEquals("PC", usage.recent.single().device)
    }

    @Test
    fun `an empty answer is an empty account, not a crash`() {
        assertTrue(CloudUsage.parse(JSONObject()).days.isEmpty())
        assertTrue(CloudDevice.parse(JSONObject()).isEmpty())
        assertTrue(CloudMe.parse(JSONObject()).offers.isEmpty())
    }
}
