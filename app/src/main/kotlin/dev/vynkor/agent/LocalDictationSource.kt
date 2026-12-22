package dev.vynkor.agent

import dev.vynkor.agent.agent.SttEngine
import dev.vynkor.agent.agent.SttRecorder
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

internal class LocalDictationSource(
    private val engine: SttEngine,
    /** Every recorded chunk, on the recorder thread. */
    private val onChunk: (FloatArray) -> Unit = {},
) : DictationSource {
    override suspend fun prepare(): Boolean {
        if (engine.isReady()) return true
        return suspendCancellableCoroutine { continuation ->
            engine.ensureLoaded { continuation.resume(engine.isReady()) }
        }
    }

    override fun open(onFailure: () -> Unit): DictationRecording? {
        val session = engine.newSession() ?: return null
        val recorder = SttRecorder()
        if (!recorder.start(
                onChunk = {
                    engine.feed(session, it)
                    onChunk(it)
                },
                onFailure = onFailure,
            )
        ) {
            return null
        }
        return object : DictationRecording {
            override fun stopCapture() = recorder.stop()
            override fun partial() = engine.partial(session)
            override fun finish() = engine.finish(session)
        }
    }
}
