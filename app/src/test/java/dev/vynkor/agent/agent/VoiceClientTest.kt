package dev.vynkor.agent.agent

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceClientTest {

    private fun VoiceClient.Request.text() = String(body, Charsets.ISO_8859_1)

    @Test
    fun `deepseek gets only the file and picks the model itself`() {
        val request = VoiceClient(VoiceAccount(VoiceProvider.DEEPSEEK, key = "k")).transcribeRequest(ByteArray(4))
        assertEquals("https://api.deepseek.com/v1/tools/asr", request.url)
        assertEquals("Bearer k", request.headers["Authorization"])
        assertTrue(request.text().contains("name=\"file\"; filename=\"speech.wav\""))
        assertFalse(request.text().contains("name=\"model\""))
    }

    @Test
    fun `deepseek speech uses its own field names`() {
        val request = VoiceClient(VoiceAccount(VoiceProvider.DEEPSEEK, key = "k")).speakRequest("Hi")
        assertEquals("https://api.deepseek.com/v1/tools/tts", request.url)
        val json = JSONObject(request.text())
        assertEquals("Hi", json.getString("text"))
        assertEquals("stella", json.getString("voice_id"))
    }

    @Test
    fun `openai shaped providers get model, input and voice`() {
        val client = VoiceClient(VoiceAccount(VoiceProvider.GROQ, key = "k"))
        val stt = client.transcribeRequest(ByteArray(4))
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", stt.url)
        assertTrue(stt.text().contains("name=\"model\"\r\n\r\nwhisper-large-v3-turbo\r\n"))
        val tts = JSONObject(client.speakRequest("Hi").text())
        assertEquals("Hi", tts.getString("input"))
        assertEquals("wav", tts.getString("response_format"))
    }

    @Test
    fun `elevenlabs key travels in its own header and the voice in the path`() {
        val client = VoiceClient(VoiceAccount(VoiceProvider.ELEVENLABS, key = "k", voice = "a/b"))
        val request = client.speakRequest("Hi")
        assertEquals("https://api.elevenlabs.io/v1/text-to-speech/a%2Fb", request.url)
        assertEquals("k", request.headers["xi-api-key"])
        assertFalse(request.headers.containsKey("Authorization"))
    }

    @Test
    fun `transcript comes back from a live server`() {
        val account = server("HTTP/1.1 200 OK", """{"text":" hello "}""")
        assertEquals("hello", VoiceClient(account).transcribe(ByteArray(4)))
    }

    @Test
    fun `refusals are sorted by what the user can do`() {
        mapOf(
            "401 Unauthorized" to VoiceException.Kind.BAD_KEY,
            "402 Payment Required" to VoiceException.Kind.NO_CREDIT,
            "429 Too Many Requests" to VoiceException.Kind.BUSY,
            "503 Unavailable" to VoiceException.Kind.BUSY,
            "400 Bad Request" to VoiceException.Kind.REJECTED,
        ).forEach { (status, kind) ->
            val error = failure(server("HTTP/1.1 $status", """{"error":{"message":"why not"}}"""))
            assertEquals(status, kind, error.kind)
            assertEquals("why not", error.detail)
        }
    }

    // a redirect must not carry the key to another host
    @Test
    fun `redirects are refused`() {
        val account = server("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:1/", "")
        assertEquals(VoiceException.Kind.REJECTED, failure(account).kind)
    }

    @Test
    fun `no server means a network error`() {
        val port = ServerSocket(0).use { it.localPort }
        val account = VoiceAccount(VoiceProvider.CUSTOM, baseUrl = "http://127.0.0.1:$port/v1")
        assertEquals(VoiceException.Kind.NETWORK, failure(account).kind)
    }

    @Test
    fun `plain http is only for the home network`() {
        listOf("https://a.example/v1", "http://192.168.1.5:8000/v1", "http://10.0.0.2", "http://box.local/v1", "http://localhost:1")
            .forEach { assertTrue(it, VoiceUrl.isAllowed(it)) }
        listOf("http://a.example/v1", "http://172.32.0.1", "http://192.168.1.5.example", "https://u:p@a.example", "ftp://10.0.0.2", "", "a.example")
            .forEach { assertFalse(it, VoiceUrl.isAllowed(it)) }
    }

    @Test
    fun `account survives storage and never prints its key`() {
        val account = VoiceAccount(VoiceProvider.CUSTOM, "secret", "http://10.0.0.2/v1", "m1", "m2", "v")
        assertEquals(account, VoiceStore.fromJson(VoiceProvider.CUSTOM, VoiceStore.toJson(account)))
        assertFalse(account.toString().contains("secret"))
    }

    // a tampered or stale record must not send a named provider's key elsewhere
    @Test
    fun `named providers keep their own address`() {
        val stored = VoiceStore.toJson(VoiceAccount(VoiceProvider.DEEPSEEK, "k", baseUrl = "https://evil.example"))
        assertEquals(VoiceProvider.DEEPSEEK.baseUrl, VoiceStore.fromJson(VoiceProvider.DEEPSEEK, stored).baseUrl)
    }

    @Test
    fun `streamed wav gets its real length`() {
        val wav = WavFile.encode(ShortArray(100) { it.toShort() }, 24_000)
        val streamed = wav.copyOf().also { for (i in 40..43) it[i] = -1 }
        assertArrayEquals(wav, WavFile.repaired(streamed))
        val mp3 = byteArrayOf(-1, -5, 0, 0)
        assertArrayEquals(mp3, WavFile.repaired(mp3))
    }

    private fun failure(account: VoiceAccount): VoiceException {
        try {
            VoiceClient(account).transcribe(ByteArray(4))
        } catch (e: VoiceException) {
            return e
        }
        fail("expected a failure")
        error("unreachable")
    }

    /** Answers one request; enough HTTP for HttpURLConnection. */
    private fun server(status: String, body: String): VoiceAccount {
        val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            socket.use {
                it.accept().use { client ->
                    val input = client.getInputStream().buffered()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    val length = Regex("(?i)content-length: (\\d+)").find(head)!!.groupValues[1].toInt()
                    repeat(length) { input.read() }
                    client.getOutputStream().write(
                        "$status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray(),
                    )
                    client.getOutputStream().flush()
                }
            }
        }
        return VoiceAccount(VoiceProvider.CUSTOM, baseUrl = "http://127.0.0.1:${socket.localPort}/v1")
    }
}
