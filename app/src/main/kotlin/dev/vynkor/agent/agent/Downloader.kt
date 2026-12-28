package dev.vynkor.agent.agent

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A file whose exact content is known before it is downloaded. */
internal data class RemoteFile(val url: String, val size: Long, val sha256: String)

internal class NoSpaceException(val needed: Long) : IOException("not enough space: $needed bytes needed")

/**
 * Downloads big files over connections that break: what has arrived is kept
 * and continued, and the target appears only once its size and SHA-256 match.
 */
internal object Downloader {
    private const val ATTEMPTS = 6
    private const val SPARE_BYTES = 32L * 1024 * 1024

    fun partOf(target: File) = File(target.path + ".part")

    suspend fun fetch(
        file: RemoteFile,
        target: File,
        retryDelayMs: Long = 1_000,
        onProgress: (Long) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        target.parentFile?.mkdirs()
        val part = partOf(target)
        var failures = 0
        while (true) {
            if (part.length() > file.size) part.delete()
            val before = part.length()
            val missing = file.size - before
            if (missing > 0 && (part.parentFile?.usableSpace ?: 0) < missing + SPARE_BYTES) throw NoSpaceException(missing + SPARE_BYTES)
            try {
                if (missing > 0) append(file, part, onProgress)
                if (part.length() == file.size) {
                    if (sha256(part) == file.sha256) break
                    // resuming cannot repair wrong bytes
                    part.delete()
                    throw IOException("checksum mismatch")
                }
                throw IOException("connection closed early")
            } catch (e: IOException) {
                // an attempt that moved forward is not a failure of the connection as a whole
                failures = if (part.length() > before) 1 else failures + 1
                if (failures >= ATTEMPTS) throw e
                delay(retryDelayMs * failures)
            }
        }
        target.delete()
        if (!part.renameTo(target)) throw IOException("cannot move the finished file")
    }

    /** A small text file; throws [IOException], also when it is longer than [limit] bytes. */
    fun text(url: String, limit: Int): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("User-Agent", "VynkorOrb")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            conn.inputStream.use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > limit) throw IOException("answer too long")
                }
            }
            return out.toString("UTF-8")
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun append(file: RemoteFile, part: File, onProgress: (Long) -> Unit) {
        val conn = URL(file.url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.useCaches = false
            conn.setRequestProperty("User-Agent", "VynkorOrb")
            // sizes and offsets are those of the file itself
            conn.setRequestProperty("Accept-Encoding", "identity")
            val from = part.length()
            if (from > 0) conn.setRequestProperty("Range", "bytes=$from-")
            val resumed = when (val code = conn.responseCode) {
                HttpURLConnection.HTTP_OK -> false
                HttpURLConnection.HTTP_PARTIAL ->
                    conn.getHeaderField("Content-Range").orEmpty().startsWith("bytes $from-") ||
                        throw IOException("unexpected range")
                else -> throw IOException("HTTP $code")
            }
            conn.inputStream.use { input ->
                FileOutputStream(part, resumed).use { copy(input, it, if (resumed) from else 0, file.size, onProgress) }
            }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun copy(input: InputStream, out: FileOutputStream, from: Long, limit: Long, onProgress: (Long) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        var done = from
        while (true) {
            coroutineContext.ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            if (done + read > limit) throw IOException("more data than expected")
            out.write(buffer, 0, read)
            done += read
            onProgress(done)
        }
        out.fd.sync()
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
