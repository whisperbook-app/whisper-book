package com.whisperbook.app.ui.screens

import com.whisperbook.app.domain.model.PauseProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceConfigSummaryTest {
    @Test
    fun `summary names pace phrasing and pause source`() {
        val fr = PauseProfile(250, 500)
        assertEquals("Clara · 1.0× · Natural · French pauses", voiceConfigSummary("Clara", 1.0f, 160, fr, fr, "French"))
        assertEquals("Clara · 1.2× · Long · Custom pauses", voiceConfigSummary("Clara", 1.2f, 240, PauseProfile(300, 600), fr, "French"))
        assertEquals("Clara · 0.8× · Short · Automatic pauses", voiceConfigSummary("Clara", 0.8f, 80, null, fr, "French"))
    }
}
