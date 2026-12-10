package dev.vynkor.agent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SttPcmTest {
    @Test
    fun ignoresNearSilenceAtTheEmulatorNoiseFloor() {
        val floor = FloatArray(16000) { if (it % 2 == 0) 8f / 32768f else -8f / 32768f }
        assertFalse(hasSignalAbovePcmFloor(floor))
        assertFalse(hasSignalAbovePcmFloor(floatArrayOf()))
    }

    @Test
    fun keepsQuietSpeechSamples() {
        assertTrue(hasSignalAbovePcmFloor(floatArrayOf(0f, -32f / 32768f, 0f)))
    }
}
