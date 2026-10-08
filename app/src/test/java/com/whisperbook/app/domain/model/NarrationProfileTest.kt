package com.whisperbook.app.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NarrationProfileTest {
    @Test
    fun `language defaults match the spec`() {
        assertEquals(PauseProfile(200, 450), NarrationLanguage.ENGLISH.defaultPauses)
        assertEquals(PauseProfile(250, 500), NarrationLanguage.FRENCH.defaultPauses)
        assertEquals(PauseProfile(250, 550), NarrationLanguage.ARABIC.defaultPauses)
    }

    @Test
    fun `pause profiles clamp and snap to 50 ms steps`() {
        assertEquals(PauseProfile(600, 150), PauseProfile(9_000, 10).normalized())
        assertEquals(PauseProfile(200, 500), PauseProfile(224, 476).normalized())
        assertEquals(PauseProfile(0, 1200), PauseProfile(-5, 5_000).normalized())
    }

    @Test
    fun `voice pace snaps to the nearest allowed value`() {
        assertEquals(1.2f, VoicePace.snap(1.25f))
        assertEquals(0.8f, VoicePace.snap(0.5f))
        assertEquals(1.0f, VoicePace.snap(Float.NaN))
        assertEquals(1.1f, VoicePace.snap(1.08f))
    }

    @Test
    fun `settings resolve pauses per language with built-in fallback and automatic`() {
        val settings = AppSettings(pauseDefaults = mapOf("fr" to PauseProfile(300, 600), "ar" to null))
        assertEquals(PauseProfile(300, 600), settings.pausesFor("fr"))
        assertNull(settings.pausesFor("ar"))
        assertEquals(NarrationLanguage.ENGLISH.defaultPauses, settings.pausesFor("en"))
    }
}
