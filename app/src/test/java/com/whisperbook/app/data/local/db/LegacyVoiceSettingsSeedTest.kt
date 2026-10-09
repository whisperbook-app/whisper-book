package com.whisperbook.app.data.local.db

import com.whisperbook.app.domain.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class LegacyVoiceSettingsSeedTest {
    @Test
    fun seedTakesDecodedGlobalPhrasingAndPace() {
        val seed = AppSettings(defaultPhrasingChars = 240, defaultVoicePace = 1.2f).toLegacyVoiceSettingsSeed()
        assertEquals(240, seed.phrasingChars)
        assertEquals(1.2f, seed.voicePace, 0f)
    }

    @Test
    fun seedNormalizesOutOfRangeValues() {
        val seed = AppSettings(defaultPhrasingChars = 5000, defaultVoicePace = 1.19f).toLegacyVoiceSettingsSeed()
        assertEquals(com.whisperbook.app.domain.NarrationTextChunker.normalizeMaxChars(5000), seed.phrasingChars)
        assertEquals(1.2f, seed.voicePace, 0f)
    }
}
