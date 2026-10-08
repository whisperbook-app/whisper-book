package com.whisperbook.app.data.local.db

import com.whisperbook.app.domain.model.PauseProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookVoiceSettingsMapperTest {
    private fun entity(clause: Int?, sentence: Int?) = BookEntity(
        id = "b", title = "T", author = null, format = "EPUB", sourceUri = null, privateSourcePath = null,
        sourceSha256 = null, coverPath = null, currentChapterId = null, currentPassageId = null,
        progressFraction = 0f, lastOpenedAtEpochMs = 0L, narrationLanguageCode = "fr",
        preferredNarratorVoiceId = "v", voicePace = 1.1f, phrasingChars = 240,
        clausePauseMs = clause, sentencePauseMs = sentence,
    )

    @Test
    fun `explicit pauses map to a profile`() {
        val profile = entity(250, 500).toNarrationProfile()
        assertEquals(PauseProfile(250, 500), profile.pauses)
        assertEquals(1.1f, profile.voicePace)
        assertEquals(240, profile.phrasingChars)
        assertEquals("fr", profile.languageCode)
    }

    @Test
    fun `a half-null pair is treated as automatic`() {
        assertNull(entity(250, null).toNarrationProfile().pauses)
        assertNull(entity(null, null).toNarrationProfile().pauses)
    }
}
