package dev.vynkor.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DictationDraftTest {
    @Test
    fun keepsTextOnBothSidesOfCursor() {
        val draft = DictationDraft("one three", 4)
        val partial = draft.update("one three", "two")
        assertEquals(DictationDraft.Update("one two three", 7), partial)
        assertEquals(DictationDraft.Update("one two and a half three", 18),
            draft.update(partial!!.text, "two and a half"))
    }

    @Test
    fun finalTranscriptDoesNotOverwriteManualEdit() {
        val draft = DictationDraft("", 0)
        assertEquals("hello", draft.update("", "hello")?.text)
        assertNull(draft.update("hello!", "hello world"))
        assertNull(draft.update("hello", "hello world again"))
    }
}
