package dev.vynkor.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DictationControllerTest {
    @Test
    fun cancellingPreparationNeverStartsMicrophone() = runBlocking {
        val modelLoaded = CompletableDeferred<Boolean>()
        val fixture = Fixture(this, prepareModel = { modelLoaded.await() })
        fixture.controller.start()
        yield()

        fixture.controller.cancel()
        modelLoaded.complete(true)
        yield()

        assertEquals(DictationController.Phase.IDLE, fixture.controller.phase)
        assertFalse(fixture.opened)
    }

    @Test
    fun decliningTheModelReturnsToIdleWithoutAComplaint() = runBlocking {
        val fixture = Fixture(this, prepareModel = { throw DictationDeclined() })
        fixture.controller.start()
        yield()

        assertEquals(DictationController.Phase.IDLE, fixture.controller.phase)
        assertFalse(fixture.opened)
        assertTrue(fixture.issues.isEmpty())
    }

    @Test
    fun leavingComposerFinalizesIntoEditableDraft() = runBlocking {
        val fixture = Fixture(this)
        fixture.controller.start()
        yield()

        fixture.controller.leaveComposer()
        withTimeout(1000) {
            while (fixture.controller.phase == DictationController.Phase.RECOGNIZING) yield()
        }

        assertTrue(fixture.stopped)
        assertEquals("Draft dictated text", fixture.editor)
        assertEquals(DictationController.Phase.READY, fixture.controller.phase)
        fixture.controller.onDraftChanged("")
        assertEquals(DictationController.Phase.IDLE, fixture.controller.phase)
    }

    @Test
    fun switchingChatsDiscardsFinalResultFromPreviousDraft() {
        lateinit var fixture: Fixture
        val decoderStarted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        runBlocking {
            fixture = Fixture(this, decodeFinal = {
                decoderStarted.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                "stale transcription"
            })
            fixture.controller.start()
            yield()
            fixture.controller.stop()
            try {
                withTimeout(3000) { decoderStarted.await() }
                fixture.controller.cancel()
                fixture.editor = "Another chat"
            } finally {
                release.countDown()
            }
        }
        assertEquals("Another chat", fixture.editor)
        assertEquals(DictationController.Phase.IDLE, fixture.controller.phase)
    }

    // the source has already said why; "no speech" on top would hide it
    @Test
    fun failedRecognitionKeepsDraftAndStaysQuiet() = runBlocking {
        val fixture = Fixture(this, decodeFinal = { null })
        fixture.controller.start()
        yield()
        fixture.controller.stop()
        withTimeout(1000) {
            while (fixture.controller.phase == DictationController.Phase.RECOGNIZING) yield()
        }
        assertEquals("Draft", fixture.editor)
        assertEquals(DictationController.Phase.IDLE, fixture.controller.phase)
        assertTrue(fixture.issues.isEmpty())
    }

    private class Fixture(
        scope: CoroutineScope,
        prepareModel: suspend () -> Boolean = { true },
        decodeFinal: () -> String? = { "dictated text" },
    ) {
        var editor = "Draft"
        var opened = false
        var stopped = false
        val issues = mutableListOf<DictationController.Issue>()
        val controller = DictationController(
            scope = scope,
            source = object : DictationSource {
                override suspend fun prepare() = prepareModel()

                override fun open(onFailure: () -> Unit): DictationRecording {
                    opened = true
                    return object : DictationRecording {
                        override fun stopCapture() {
                            stopped = true
                        }

                        override fun partial() = ""
                        override fun finish() = decodeFinal()
                    }
                }
            },
            readDraft = { editor },
            readCursor = { editor.length },
            writeDraft = { editor = it.text },
            onPhase = {},
            onIssue = { issues += it },
            decoder = Dispatchers.IO,
        )
    }
}
