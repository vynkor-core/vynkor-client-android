package dev.vynkor.agent.agent

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** CD-01: trading a single-use ticket for a per-device credential. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TicketExchangeTest {

    private var server: HttpServer? = null

    @After
    fun stop() {
        server?.stop(0)
    }

    private fun serve(status: Int, body: String, seen: StringBuilder = StringBuilder()): Int {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/devices/consume") { ex ->
            seen.append(ex.requestMethod).append(' ')
            seen.append(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        s.start()
        server = s
        return s.address.port
    }

    @Test
    fun `consume url follows the ws url scheme and authority`() {
        assertEquals(
            "http://100.72.18.61:18888/devices/consume",
            TicketExchange.consumeUrl("ws://100.72.18.61:18888/ws"),
        )
        assertEquals("https://h:7431/devices/consume", TicketExchange.consumeUrl("wss://h:7431/ws"))
        val route = "/r/${"a".repeat(64)}"
        assertEquals(
            "https://relay.example$route/devices/consume",
            TicketExchange.consumeUrl("wss://relay.example$route/ws"),
        )
    }

    @Test
    fun `invalid relay routes never fall back to direct ticket exchange`() {
        val route = "/r/${"a".repeat(64)}/ws"
        for (url in listOf("ws://example.org$route", "wss://example.org/r/bad/ws",
            "wss://example.org$route?x=1", "wss://user@example.org$route")) {
            assertTrue(runCatching { TicketExchange.consumeUrl(url) }.isFailure)
        }
    }

    @Test
    fun `consume posts the ticket and returns the issued profile`() {
        val seen = StringBuilder()
        val port = serve(
            200,
            """{"v":2,"name":"Pixel","host_url":"ws://127.0.0.1:1/ws","device_id":"pixel-1",
               "jwt_token":"jwt","device_secret":"sec"}""",
            seen,
        )
        val p = TicketExchange.consume(PairingPayload.Result.Ticket("ws://127.0.0.1:$port/ws", "tk-9", ""))
        assertEquals("pixel-1", p.deviceId)
        assertEquals("sec", p.deviceSecret)
        assertEquals("POST {\"ticket\":\"tk-9\"}", seen.toString())
    }

    @Test
    fun `a spent ticket surfaces the host error`() {
        val port = serve(410, """{"code":410,"message":"ticket expired","retryable":false}""")
        try {
            TicketExchange.consume(PairingPayload.Result.Ticket("ws://127.0.0.1:$port/ws", "old", ""))
            fail("expected failure")
        } catch (e: TicketExchange.ExchangeException) {
            assertTrue(e.message!!, e.message!!.contains("ticket expired"))
        }
    }

    @Test
    fun `a renewable session stays bound to the original host and device`() {
        val profile = HostProfile(hostUrl = "wss://cloud.vynkor.win/ws", deviceId = "pixel", deviceSecret = "secret")
        val reply = JSONObject().put("device_id", "pixel").put("jwt_token", "access")
            .put("refresh_token", "a".repeat(64)).put("expires_in", 900).put("host_url", "wss://other/ws")
        val before = System.currentTimeMillis()
        val fresh = TicketExchange.session(profile, reply)
        assertEquals(profile.hostUrl, fresh.hostUrl)
        assertEquals(profile.deviceSecret, fresh.deviceSecret)
        assertTrue(fresh.renewAtMs in (before + 720000)..(System.currentTimeMillis() + 720000))
        assertEquals(fresh, HostProfile.fromJson(fresh.toJson()))
        // an old key is renewed before it is shown to the host, a good one is not
        assertFalse(fresh.needsRenewal(before))
        assertTrue(fresh.needsRenewal(fresh.renewAtMs))
        assertFalse("nothing to renew with", fresh.copy(refreshToken = "").needsRenewal(fresh.renewAtMs))
        assertTrue(runCatching { TicketExchange.session(profile, reply.put("device_id", "other")) }.isFailure)
        assertTrue(runCatching { TicketExchange.renew(fresh.copy(hostUrl = "ws://localhost/ws")) }.isFailure)
    }
}
