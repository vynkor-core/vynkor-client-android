package dev.vynkor.agent.agent

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Reads text aloud with a provider's voice. The next piece is fetched while
 * the current one plays, so long answers start early and run without gaps.
 * Everything but the network runs on [scope]'s main thread.
 */
internal class ProviderSpeaker(
    context: Context,
    private val scope: CoroutineScope,
    private val account: VoiceAccount,
    private val onDone: () -> Unit,
    private val onError: (VoiceException) -> Unit,
) {
    private val folder = File(context.applicationContext.cacheDir, "voice")
    private var job: Job? = null

    fun speak(text: String) {
        stop()
        val parts = VoiceSplit.text(text, account.provider.maxSpeechChars)
        job = scope.launch {
            try {
                playAll(parts)
                onDone()
            } catch (e: VoiceException) {
                onError(e)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun playAll(parts: List<String>) = coroutineScope {
        val client = VoiceClient(account)
        // the failure is thrown where it is awaited, not into the scope
        fun fetch(index: Int): Deferred<Result<File>>? = parts.getOrNull(index)?.let { part ->
            async(Dispatchers.IO) { runCatching { store(client.speak(part)) } }
        }
        var next = fetch(0)
        var index = 0
        while (next != null) {
            val file = next.await().getOrThrow()
            next = fetch(++index)
            try {
                play(file)
            } finally {
                file.delete()
            }
        }
    }

    private fun store(audio: ByteArray): File {
        folder.mkdirs()
        // leftovers of a reading that was stopped mid-download
        val old = System.currentTimeMillis() - STALE_MS
        folder.listFiles()?.filter { it.lastModified() < old }?.forEach { it.delete() }
        return File.createTempFile("tts", ".${account.provider.audioFormat}", folder).apply { writeBytes(audio) }
    }

    private suspend fun play(file: File) {
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            withContext(Dispatchers.IO) {
                try {
                    player.setDataSource(file.absolutePath)
                    player.prepare()
                } catch (e: java.io.IOException) {
                    throw VoiceException(VoiceException.Kind.REJECTED, "unplayable audio", e)
                }
            }
            val finished = suspendCancellableCoroutine { continuation ->
                player.setOnCompletionListener { if (continuation.isActive) continuation.resume(true) }
                player.setOnErrorListener { _, _, _ ->
                    if (continuation.isActive) continuation.resume(false)
                    true
                }
                player.start()
            }
            if (!finished) throw VoiceException(VoiceException.Kind.REJECTED, "unplayable audio")
        } finally {
            player.release()
        }
    }

    private companion object {
        const val STALE_MS = 60 * 60_000L
    }
}
