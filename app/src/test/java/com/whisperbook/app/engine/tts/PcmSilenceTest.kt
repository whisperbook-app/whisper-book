package com.whisperbook.app.engine.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PcmSilenceTest {
    private val rate = 1_000 // 1 sample per ms keeps arithmetic readable

    @Test
    fun `audible range keeps a 20 ms margin around the loud windows`() {
        val pcm = ShortArray(300) { i -> if (i in 100 until 200) 8_000 else 0 }
        assertEquals(80 until 220, PcmSilence.audibleRange(pcm, rate))
    }

    @Test
    fun `margins are clamped to the buffer`() {
        val pcm = ShortArray(50) { 8_000 }
        assertEquals(0 until 50, PcmSilence.audibleRange(pcm, rate))
    }

    @Test
    fun `all silent audio has no audible range`() {
        assertNull(PcmSilence.audibleRange(ShortArray(400) { 20 }, rate))
    }

    @Test
    fun `zeros has the exact sample count`() {
        assertEquals(240, PcmSilence.zeros(10, 24_000).size)
    }
}
