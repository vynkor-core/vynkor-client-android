package dev.vynkor.agent

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/** The user was asked for something recording needs and said no: nothing to report. */
internal class DictationDeclined : Exception()

internal interface DictationSource {
    /** False when recording cannot start; throws [DictationDeclined] when the user chose not to. */
    suspend fun prepare(): Boolean
    fun open(onFailure: () -> Unit): DictationRecording?
}

internal interface DictationRecording {
    fun stopCapture()

    /** Text so far; null when this source only recognizes finished recordings. */
    fun partial(): String?

    /** Final text; null when recognition failed and the source already told the user. */
    fun finish(): String?
}

/** Owns one dictation and its edit session. Commands and editor callbacks run on the UI scope. */
internal class DictationController(
    private val scope: CoroutineScope,
    private val source: DictationSource,
    private val readDraft: () -> String,
    private val readCursor: () -> Int,
    private val writeDraft: (DictationDraft.Update) -> Unit,
    private val onPhase: (Phase) -> Unit,
    private val onIssue: (Issue) -> Unit,
    private val decoder: CoroutineDispatcher = Dispatchers.IO,
) {
    enum class Phase { IDLE, PREPARING, LISTENING, RECOGNIZING, READY }
    enum class Issue { MODEL_UNAVAILABLE, MICROPHONE_FAILED, SESSION_LIMIT, NO_SPEECH }

    var phase = Phase.IDLE
        private set
    val inProgress: Boolean
        get() = phase == Phase.PREPARING || phase == Phase.LISTENING || phase == Phase.RECOGNIZING

    private var generation = 0
    private var draft: DictationDraft? = null
    private var recording: DictationRecording? = null
    private var prepareJob: Job? = null
    private var partialJob: Job? = null
    private var finishJob: Job? = null

    fun start() {
        if (inProgress) return
        val currentGeneration = ++generation
        changePhase(Phase.PREPARING)
        prepareJob = scope.launch {
            val ready = try {
                source.prepare()
            } catch (_: DictationDeclined) {
                if (currentGeneration == generation) changePhase(Phase.IDLE)
                return@launch
            }
            if (currentGeneration != generation) return@launch
            if (!ready) {
                changePhase(Phase.IDLE)
                onIssue(Issue.MODEL_UNAVAILABLE)
                return@launch
            }
            val capture = source.open {
                scope.launch {
                    if (generation == currentGeneration && phase == Phase.LISTENING) {
                        stop()
                        onIssue(Issue.MICROPHONE_FAILED)
                    }
                }
            }
            if (capture == null) {
                changePhase(Phase.IDLE)
                onIssue(Issue.MICROPHONE_FAILED)
                return@launch
            }
            recording = capture
            draft = DictationDraft(readDraft(), readCursor())
            changePhase(Phase.LISTENING)
            startPartials(capture)
        }
    }

    /** Finalize on leaving the composer. A model still loading can simply be cancelled. */
    fun leaveComposer() {
        when (phase) {
            Phase.LISTENING -> stop()
            Phase.PREPARING -> cancel()
            else -> Unit
        }
    }

    fun stop() {
        val capture = recording ?: return
        recording = null
        val partial = partialJob
        partial?.cancel()
        partialJob = null
        capture.stopCapture()
        val currentGeneration = generation
        changePhase(Phase.RECOGNIZING)
        finishJob = scope.launch {
            // A cancelled partial can still be inside the native decoder.
            partial?.join()
            val transcript = withContext(decoder) { capture.finish() }
            if (generation != currentGeneration) return@launch
            val applied = transcript != null && applyTranscript(transcript)
            draft = null
            changePhase(if (applied) Phase.READY else Phase.IDLE)
            if (transcript?.isBlank() == true) onIssue(Issue.NO_SPEECH)
        }
    }

    /** Invalidates results before changing chats or destroying the editor. */
    fun cancel() {
        generation++
        prepareJob?.cancel()
        partialJob?.cancel()
        finishJob?.cancel()
        prepareJob = null
        partialJob = null
        finishJob = null
        recording?.stopCapture()
        recording = null
        draft = null
        changePhase(Phase.IDLE)
    }

    fun onDraftChanged(text: CharSequence?) {
        if (phase == Phase.READY && text.isNullOrBlank()) changePhase(Phase.IDLE)
    }

    private fun startPartials(capture: DictationRecording) {
        val startedAt = TimeSource.Monotonic.markNow()
        partialJob = scope.launch {
            var shown: String? = null
            while (isActive) {
                delay(PARTIAL_EVERY_MS)
                if (startedAt.elapsedNow() >= 5.minutes) {
                    stop()
                    onIssue(Issue.SESSION_LIMIT)
                    break
                }
                val text = withContext(decoder) { capture.partial() } ?: continue
                if (text != shown) applyTranscript(text)
                shown = text
            }
        }
    }

    private fun applyTranscript(text: String): Boolean {
        val updated = draft?.update(readDraft(), text) ?: return false
        writeDraft(updated)
        return true
    }

    private fun changePhase(next: Phase) {
        if (phase == next) return
        phase = next
        onPhase(next)
    }

    private companion object {
        /** Short, so that words appear one by one; the recognizer spaces its own work. */
        const val PARTIAL_EVERY_MS = 150L
    }
}
