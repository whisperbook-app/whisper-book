package com.whisperbook.app.engine.tts

import com.whisperbook.app.diagnostics.BetaDiagnostics
import com.whisperbook.app.domain.LocalTtsEngine
import com.whisperbook.app.domain.NarrationPhraseSplitter
import com.whisperbook.app.domain.PauseKind
import com.whisperbook.app.domain.PhraseTiming
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.SynthesisResult
import com.whisperbook.app.domain.model.PauseProfile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToLong

internal data class PlannedPhrase(val charStart: Int, val charEnd: Int, val pauseAfter: PauseKind?)

private const val MIN_PHRASE_WORDS = 3
private const val MIN_PHRASE_CHARS = 12

/** Cuts [text] at punctuation pauses, merging phrases too short to keep natural intonation. */
internal fun planPhrases(text: String, pauses: PauseProfile): List<PlannedPhrase> {
    val boundaries = NarrationPhraseSplitter.pauseBoundaries(text)
        .filter { it.kind == PauseKind.SENTENCE || pauses.clauseMs > 0 }
    val raw = mutableListOf<PlannedPhrase>()
    var start = 0
    boundaries.forEach { boundary ->
        raw += PlannedPhrase(start, boundary.position, boundary.kind)
        start = boundary.position
    }
    raw += PlannedPhrase(start, text.length, null)

    fun PlannedPhrase.slice() = text.substring(charStart, charEnd).trim()
    fun PlannedPhrase.isTiny() = slice().let { it.length < MIN_PHRASE_CHARS || it.split(Regex("\\s+")).size < MIN_PHRASE_WORDS }

    val merged = mutableListOf<PlannedPhrase>()
    var pending: PlannedPhrase? = null
    raw.forEach { phrase ->
        val current = pending?.let { PlannedPhrase(it.charStart, phrase.charEnd, phrase.pauseAfter) } ?: phrase
        pending = if (current.isTiny() && current.pauseAfter != null) current else null
        if (pending == null) merged += current
    }
    pending?.let { merged += it }
    if (merged.size > 1 && merged.last().isTiny()) {
        val tail = merged.removeAt(merged.lastIndex)
        val previous = merged.removeAt(merged.lastIndex)
        merged += PlannedPhrase(previous.charStart, tail.charEnd, tail.pauseAfter)
    }
    return merged.filter { it.slice().isNotEmpty() }
}

/**
 * Inserts listener-chosen pauses at punctuation by synthesizing each phrase separately.
 * Automatic requests ([SynthesisRequest.pauses] == null) are passed through untouched.
 */
class PhrasePauseTtsEngine(private val delegate: LocalTtsEngine) : LocalTtsEngine {
    override suspend fun warmUp() = delegate.warmUp()
    override suspend fun voices() = delegate.voices()
    override fun close() = delegate.close()

    override suspend fun synthesize(request: SynthesisRequest): Result<SynthesisResult> {
        val startedNs = System.nanoTime()
        val pauses = request.pauses?.normalized() ?: return delegate.synthesize(request).also { result ->
            result.getOrNull()?.let { record("automatic", 1, startedNs, it.durationMs) }
        }
        return try {
            Result.success(synthesizeWithPauses(request, pauses, startedNs))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    private fun record(mode: String, phrases: Int, startedNs: Long, audioMs: Long) {
        BetaDiagnostics.recordPauseChunk(mode, phrases, (System.nanoTime() - startedNs) / 1_000_000L, audioMs)
    }

    private suspend fun synthesizeWithPauses(request: SynthesisRequest, pauses: PauseProfile, startedNs: Long): SynthesisResult {
        val phrases = planPhrases(request.text, pauses)
        var sampleRate = -1
        val parts = mutableListOf<ShortArray>()
        val timings = mutableListOf<PhraseTiming>()
        var samples = 0L
        fun pauseMs(kind: PauseKind?): Long = when (kind) {
            PauseKind.CLAUSE -> pauses.clauseMs
            PauseKind.SENTENCE -> pauses.sentenceMs
            null -> 0
        }.let { (it / request.speed).roundToLong() }

        phrases.forEachIndexed { index, phrase ->
            val text = request.text.substring(phrase.charStart, phrase.charEnd).trim()
            val result = delegate.synthesize(request.copy(text = text, pauses = null)).getOrThrow()
            if (sampleRate < 0) sampleRate = result.sampleRate
            check(result.sampleRate == sampleRate) { "Phrase sample rates differ" }
            val range = PcmSilence.audibleRange(result.pcm16, sampleRate) ?: return@forEachIndexed
            val voiced = result.pcm16.copyOfRange(range.first, range.last + 1)
            val startMs = samples * 1_000 / sampleRate
            parts += voiced
            samples += voiced.size
            val trimmedStart = phrase.charStart + request.text.substring(phrase.charStart, phrase.charEnd).indexOf(text)
            timings += PhraseTiming(trimmedStart, trimmedStart + text.length, startMs, samples * 1_000 / sampleRate)
            val after = if (index == phrases.lastIndex) {
                NarrationPhraseSplitter.trailingPauseKind(request.text)
            } else {
                phrase.pauseAfter
            }
            val silence = PcmSilence.zeros(pauseMs(after), sampleRate)
            parts += silence
            samples += silence.size
        }
        if (sampleRate < 0 || parts.isEmpty()) {
            // Nothing audible (for example "* * *"): let the engine speak the chunk its own way.
            val fallback = delegate.synthesize(request.copy(pauses = null)).getOrThrow()
            record("automatic", 1, startedNs, fallback.durationMs)
            return fallback
        }
        val pcm = ShortArray(samples.toInt())
        var offset = 0
        parts.forEach { part -> part.copyInto(pcm, offset); offset += part.size }
        val audioMs = samples * 1_000 / sampleRate
        record("explicit", phrases.size, startedNs, audioMs)
        return SynthesisResult(pcm, sampleRate, audioMs, timings)
    }
}
