package com.whisperbook.app.engine.tts

import com.whisperbook.app.domain.LocalTtsEngine
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.SynthesisResult
import com.whisperbook.app.domain.model.PauseProfile
import com.whisperbook.app.domain.model.VoiceDescriptor
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PhrasePauseTtsEngineTest {
    private class FakeEngine(private val silentTexts: Set<String> = emptySet(), private val failOn: String? = null) : LocalTtsEngine {
        val calls = mutableListOf<String>()
        val requests = mutableListOf<SynthesisRequest>()
        var passthroughResult: SynthesisResult? = null
        override suspend fun warmUp() = Result.success(Unit)
        override suspend fun voices() = emptyList<VoiceDescriptor>()
        override fun close() = Unit
        override suspend fun synthesize(request: SynthesisRequest): Result<SynthesisResult> {
            calls += request.text
            requests += request
            if (request.text == failOn) return Result.failure(IllegalStateException("boom"))
            val tone = if (request.text in silentTexts) 0 else request.text.length
            val pcm = ShortArray(30) + ShortArray(tone) { 8_000 } + ShortArray(30)
            return Result.success(SynthesisResult(pcm, 1_000, pcm.size.toLong()).also { passthroughResult = it })
        }
    }

    private val voice = VoiceDescriptor(id = "v", displayName = "V", speakerIndex = 0)
    /** Trimmed length of a fake phrase: 20 ms margins + tone rounded up to the 10 ms RMS window. */
    private fun voiced(text: String) = 40 + ((text.length + 9) / 10) * 10
    private fun request(text: String, pauses: PauseProfile?, speed: Float = 1f) =
        SynthesisRequest(text = text, voice = voice, speed = speed, cacheKey = "k", pauses = pauses)

    @Test
    fun `automatic pauses pass the request straight through`() = runTest {
        val fake = FakeEngine()
        val result = PhrasePauseTtsEngine(fake).synthesize(request("Hello there, my friend.", null)).getOrThrow()
        assertEquals(listOf("Hello there, my friend."), fake.calls)
        assertSame(fake.passthroughResult, result)
    }

    @Test
    fun `inserts clause and sentence silence scaled by pace and pads the chunk end`() = runTest {
        val fake = FakeEngine()
        val text = "The night was cold, and the wind howled. She waited by the door."
        val result = PhrasePauseTtsEngine(fake)
            .synthesize(request(text, PauseProfile(clauseMs = 200, sentenceMs = 400), speed = 2f))
            .getOrThrow()

        assertEquals(
            listOf("The night was cold,", "and the wind howled.", "She waited by the door."),
            fake.calls,
        )
        // each phrase: 20 ms margin + tone rounded up to the 10 ms window + 20 ms margin;
        // pauses: 100 (clause/2) + 200 (sentence/2); end pad 200
        val expected = fake.calls.sumOf { voiced(it) } + 100 + 200 + 200
        assertEquals(expected, result.pcm16.size)
        assertEquals(expected.toLong(), result.durationMs)
    }

    @Test
    fun `tiny phrases merge with the next phrase`() = runTest {
        val fake = FakeEngine()
        PhrasePauseTtsEngine(fake).synthesize(request("Yes, he said it again and again.", PauseProfile(200, 400))).getOrThrow()
        assertEquals(listOf("Yes, he said it again and again."), fake.calls)
    }

    @Test
    fun `zero clause pause splits only at sentences`() = runTest {
        val fake = FakeEngine()
        PhrasePauseTtsEngine(fake).synthesize(
            request("The night was cold, and the wind howled. She waited by the door.", PauseProfile(0, 400)),
        ).getOrThrow()
        assertEquals(listOf("The night was cold, and the wind howled.", "She waited by the door."), fake.calls)
    }

    @Test
    fun `an all-silent phrase is dropped with no extra pause`() = runTest {
        val fake = FakeEngine(silentTexts = setOf("……… ……… ………."))
        val text = "The night was very cold indeed. ……… ……… ………. She waited by the door."
        val result = PhrasePauseTtsEngine(fake).synthesize(request(text, PauseProfile(200, 400))).getOrThrow()
        assertEquals(listOf("The night was very cold indeed.", "……… ……… ……….", "She waited by the door."), fake.calls)
        val voicedCalls = fake.calls.filter { it != "……… ……… ………." }
        assertEquals(voicedCalls.sumOf { voiced(it) } + 400 + 400, result.pcm16.size)
    }

    @Test
    fun `phrase timings are monotonic and point into the text`() = runTest {
        val text = "The night was cold, and the wind howled. She waited by the door."
        val result = PhrasePauseTtsEngine(FakeEngine()).synthesize(request(text, PauseProfile(200, 400))).getOrThrow()
        assertEquals(3, result.phraseTimings.size)
        result.phraseTimings.zipWithNext().forEach { (a, b) ->
            assertTrue(a.endMs <= b.startMs)
            assertTrue(a.charEnd <= b.charStart)
        }
        assertEquals("She waited by the door.", text.substring(result.phraseTimings[2].charStart, result.phraseTimings[2].charEnd))
    }

    @Test
    fun `a failing phrase fails the chunk`() = runTest {
        val fake = FakeEngine(failOn = "and the wind howled.")
        val result = PhrasePauseTtsEngine(fake)
            .synthesize(request("The night was cold, and the wind howled. She waited by the door.", PauseProfile(200, 400)))
        assertTrue(result.isFailure)
    }

    @Test
    fun `a chunk where every phrase is silent falls back to the automatic result`() = runTest {
        val fake = FakeEngine(silentTexts = setOf("* * *"))
        val result = PhrasePauseTtsEngine(fake).synthesize(request("* * *", PauseProfile(200, 400))).getOrThrow()
        val automatic = FakeEngine(silentTexts = setOf("* * *"))
            .synthesize(request("* * *", null)).getOrThrow()
        assertEquals(automatic.pcm16.size, result.pcm16.size)
        assertEquals(automatic.durationMs, result.durationMs)
        assertEquals(listOf("* * *", "* * *"), fake.calls)
        assertTrue(fake.requests.all { it.pauses == null })
    }

    @Test
    fun `a trailing tiny phrase merges into the previous one`() = runTest {
        val fake = FakeEngine()
        PhrasePauseTtsEngine(fake)
            .synthesize(request("The night was cold and dark. He left.", PauseProfile(200, 400))).getOrThrow()
        assertEquals(listOf("The night was cold and dark. He left."), fake.calls)
    }

    @Test
    fun `a clause ending pads the chunk and an unpunctuated ending does not`() = runTest {
        val clause = PhrasePauseTtsEngine(FakeEngine())
            .synthesize(request("The night was cold and dark,", PauseProfile(200, 400))).getOrThrow()
        val plain = PhrasePauseTtsEngine(FakeEngine())
            .synthesize(request("The night was cold and dark", PauseProfile(200, 400))).getOrThrow()
        assertEquals(200, clause.pcm16.size - plain.pcm16.size)
        assertEquals(voiced("The night was cold and dark"), plain.pcm16.size)
    }

    @Test
    fun `the delegate always receives automatic pauses`() = runTest {
        val fake = FakeEngine()
        PhrasePauseTtsEngine(fake)
            .synthesize(request("The night was cold, and the wind howled. She waited by the door.", PauseProfile(200, 400)))
            .getOrThrow()
        assertTrue(fake.requests.isNotEmpty())
        assertTrue(fake.requests.all { it.pauses == null })
    }
}
