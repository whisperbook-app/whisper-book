package com.whisperbook.app.engine.audio

import com.whisperbook.app.domain.NarrationTextChunker
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.model.NarrationProfile
import com.whisperbook.app.domain.model.PauseProfile
import com.whisperbook.app.domain.model.VoiceDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NarrationSynthesisPlannerTest {
    private val voice = VoiceDescriptor("voice-a", "Voice A", 2)

    @Test
    fun `long passage produces stable ordered unique synthesis units`() {
        val text = List(80) { index -> "Sentence $index ends cleanly." }.joinToString(" ")

        val first = plan(text)
        val second = plan(text)

        assertEquals(first, second)
        assertTrue(first.size > 1)
        assertTrue(first.all { it.request.text.length <= NarrationTextChunker.MAX_CHARS })
        assertEquals(text, first.joinToString(" ") { it.request.text })
        assertEquals(first.size, first.map { it.passageId }.distinct().size)
        assertEquals(first.size, first.map { it.request.cacheKey }.distinct().size)
    }

    @Test
    fun `short passage keeps the legacy passage cache identity`() {
        val text = "A short opening line."
        val unit = plan(text).single()
        val provisional = SynthesisRequest(text, voice, 1f, "pending")

        assertEquals("passage-1", unit.passageId)
        assertEquals(
            AudioCacheKey.forPassage("passage-1", provisional, MODEL_VERSION, SAMPLE_RATE),
            unit.request.cacheKey,
        )
    }

    @Test
    fun `selected language reaches synthesis and cache identity`() {
        val english = plan("Bonjour le monde.").single()
        val french = NarrationSynthesisPlanner.plan(
            passageId = "passage-1",
            text = "Bonjour le monde.",
            voice = voice,
            speed = 1f,
            profile = profile("fr", NarrationTextChunker.TARGET_CHARS),
            modelVersion = MODEL_VERSION,
            sampleRate = SAMPLE_RATE,
        ).single()

        assertEquals("fr", french.request.languageCode)
        assertTrue(english.request.cacheKey != french.request.cacheKey)
    }

    @Test
    fun `configured chunk target prefers complete sentences within the model limit`() {
        val text = List(40) { index -> "Sentence $index ends cleanly." }.joinToString(" ")

        val units = NarrationSynthesisPlanner.plan(
            passageId = "passage-1",
            text = text,
            voice = voice,
            speed = 1f,
            profile = profile("en", 80),
            modelVersion = MODEL_VERSION,
            sampleRate = SAMPLE_RATE,
        )

        assertTrue(units.size > 1)
        assertTrue(units.any { it.request.text.length > 80 })
        assertTrue(units.all { it.request.text.length <= NarrationTextChunker.MAX_CHARS })
        assertTrue(units.dropLast(1).all { it.request.text.endsWith('.') })
        assertEquals(text, units.joinToString(" ") { it.request.text })
    }

    @Test
    fun `plan uses the profile phrasing language and pauses`() {
        val profile = NarrationProfile("fr", "v", voicePace = 1.1f, phrasingChars = 80, pauses = PauseProfile(250, 500))
        val text = List(6) { "Une phrase assez longue pour forcer un découpage, numéro $it." }.joinToString(" ")

        val units = NarrationSynthesisPlanner.plan(
            passageId = "p", text = text, voice = voice, speed = 1.1f,
            profile = profile, modelVersion = "m", sampleRate = 24_000,
        )

        assertTrue(units.size > 1)
        assertTrue(units.all { it.request.pauses == PauseProfile(250, 500) && it.request.languageCode == "fr" && it.request.speed == 1.1f })
        val automatic = NarrationSynthesisPlanner.plan("p", text, voice, 1.1f, profile.copy(pauses = null), "m", 24_000)
        assertNotEquals(units.first().request.cacheKey, automatic.first().request.cacheKey)
    }

    private fun plan(text: String) = NarrationSynthesisPlanner.plan(
        passageId = "passage-1",
        text = text,
        voice = voice,
        speed = 1f,
        profile = profile("en", NarrationTextChunker.TARGET_CHARS),
        modelVersion = MODEL_VERSION,
        sampleRate = SAMPLE_RATE,
    )

    private fun profile(language: String, chars: Int) = NarrationProfile(language, null, 1f, chars, null)

    private companion object {
        const val MODEL_VERSION = "test-model-v1"
        const val SAMPLE_RATE = 24_000
    }
}
