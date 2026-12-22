package dev.vynkor.agent.agent

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloaderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val content = ByteArray(300_000) { (it * 31 % 251).toByte() }
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val ranges = mutableListOf<String?>()

    @After
    fun stop() = server.close()

    /** Serves [body]; the first [breaks] answers stop in the middle of what they promised. */
    private fun serve(body: ByteArray = content, breaks: Int = 0, ranged: Boolean = true) {
        thread(isDaemon = true) {
            var left = breaks
            while (true) {
                val socket = try { server.accept() } catch (_: IOException) { return@thread }
                socket.use {
                    val lines = generateSequence(it.getInputStream().bufferedReader()::readLine).takeWhile(String::isNotEmpty).toList()
                    val range = lines.firstOrNull { l -> l.startsWith("Range:") }?.substringAfter("bytes=")
                    ranges += range
                    val from = if (ranged) range?.substringBefore('-')?.toInt() ?: 0 else 0
                    val part = body.copyOfRange(from, body.size)
                    val out = it.getOutputStream()
                    val status = if (from > 0) "206 Partial Content\r\nContent-Range: bytes $from-${body.size - 1}/${body.size}" else "200 OK"
                    out.write("HTTP/1.1 $status\r\nContent-Length: ${part.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(part, 0, if (left-- > 0) part.size / 2 else part.size)
                    out.flush()
                }
            }
        }
    }

    private fun remote(bytes: ByteArray = content) = RemoteFile(
        "http://127.0.0.1:${server.localPort}/file", bytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
    )

    private fun fetch(file: RemoteFile, target: File) = runBlocking { Downloader.fetch(file, target, retryDelayMs = 1) }

    @Test
    fun `a broken connection is continued, not started over`() {
        serve(breaks = 2)
        val target = File(folder.root, "sub/file")
        fetch(remote(), target)
        assertArrayEquals(content, target.readBytes())
        assertEquals(listOf(null, "150000-", "225000-"), ranges)
        assertFalse(Downloader.partOf(target).exists())
    }

    @Test
    fun `what an earlier run left is used`() {
        serve()
        val target = File(folder.root, "file")
        Downloader.partOf(target).writeBytes(content.copyOf(100_000))
        fetch(remote(), target)
        assertArrayEquals(content, target.readBytes())
        assertEquals(listOf("100000-"), ranges)
    }

    @Test
    fun `a server without ranges sends the whole file again`() {
        serve(ranged = false)
        val target = File(folder.root, "file")
        Downloader.partOf(target).writeBytes(content.copyOf(100_000))
        fetch(remote(), target)
        assertArrayEquals(content, target.readBytes())
    }

    @Test
    fun `damaged bytes kept from before are thrown away and downloaded again`() {
        serve()
        val target = File(folder.root, "file")
        Downloader.partOf(target).writeBytes(ByteArray(100_000))
        fetch(remote(), target)
        assertArrayEquals(content, target.readBytes())
        assertEquals(listOf("100000-", null), ranges)
    }

    @Test
    fun `a file with other content never appears`() {
        serve(body = content.copyOf().also { it[5] = 99 })
        val target = File(folder.root, "file")
        assertThrows(IOException::class.java) { fetch(remote(), target) }
        assertFalse(target.exists())
    }
}
