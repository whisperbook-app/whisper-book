package com.whisperbook.app.engine.audio

import com.whisperbook.app.domain.NarrationTextChunker
import com.whisperbook.app.domain.SpokenTextCleaner
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.model.NarrationProfile
import com.whisperbook.app.domain.model.VoiceDescriptor

/** One deterministic, cacheable synthesis unit shared by WorkManager and live playback. */
data class NarrationSynthesisUnit(
    val passageId: String,
    val request: SynthesisRequest,
)

object NarrationSynthesisPlanner {
    fun plan(
        passageId: String,
        text: String,
        voice: VoiceDescriptor,
        speed: Float,
        profile: NarrationProfile,
        modelVersion: String,
        sampleRate: Int,
    ): List<NarrationSynthesisUnit> = NarrationTextChunker.chunks(passageId, text, profile.phrasingChars).map { chunk ->
        // The chunk text stays untouched for read-along; only the spoken copy is cleaned.
        val provisional = SynthesisRequest(
            text = SpokenTextCleaner.clean(chunk.text),
            voice = voice,
            speed = speed,
            cacheKey = "pending",
            languageCode = profile.languageCode,
            pauses = profile.pauses,
        )
        NarrationSynthesisUnit(
            passageId = chunk.id,
            request = provisional.copy(
                cacheKey = AudioCacheKey.forPassage(
                    passageId = chunk.id,
                    request = provisional,
                    modelVersion = modelVersion,
                    sampleRate = sampleRate,
                ),
            ),
        )
    }
}
