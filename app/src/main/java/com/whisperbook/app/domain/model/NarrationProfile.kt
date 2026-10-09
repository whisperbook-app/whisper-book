package com.whisperbook.app.domain.model

import com.whisperbook.app.diagnostics.BetaDiagnostics
import kotlin.math.abs
import kotlin.math.roundToInt

/** Silence inserted after clause and sentence punctuation, before dividing by voice pace. */
data class PauseProfile(val clauseMs: Int, val sentenceMs: Int) {
    fun normalized(): PauseProfile = PauseProfile(
        clauseMs = snap(clauseMs, CLAUSE_RANGE),
        sentenceMs = snap(sentenceMs, SENTENCE_RANGE),
    )

    companion object {
        val CLAUSE_RANGE = 0..600
        val SENTENCE_RANGE = 150..1200
        const val STEP_MS = 50

        private fun snap(value: Int, range: IntRange): Int =
            ((value.coerceIn(range).toFloat() / STEP_MS).roundToInt() * STEP_MS).coerceIn(range)
    }
}

/** Everything that changes a book's generated waveform or its chunk boundaries. */
data class NarrationProfile(
    val languageCode: String,
    val narratorVoiceId: String?,
    val voicePace: Float,
    val phrasingChars: Int,
    /** Null means Automatic: the model decides pauses and chunks are synthesized in one call. */
    val pauses: PauseProfile?,
)

data class BookVoiceDefaults(
    val voicePace: Float = VoicePace.DEFAULT,
    val phrasingChars: Int = 160,
    val pauses: PauseProfile? = null,
)

/** Clause and sentence columns are stored as a pair; anything but two values means Automatic. */
fun pausesFromColumns(clauseMs: Int?, sentenceMs: Int?): PauseProfile? {
    if ((clauseMs == null) != (sentenceMs == null)) {
        BetaDiagnostics.warn(
            "pause_columns_half_null",
            mapOf("clause_null" to (clauseMs == null), "sentence_null" to (sentenceMs == null)),
        )
    }
    return if (clauseMs != null && sentenceMs != null) PauseProfile(clauseMs, sentenceMs).normalized() else null
}

object VoicePace {
    val VALUES = listOf(0.8f, 0.9f, 1.0f, 1.1f, 1.2f)
    const val DEFAULT = 1.0f

    fun snap(value: Float): Float =
        if (!value.isFinite()) DEFAULT else VALUES.minBy { abs(it - value) }
}

object PlaybackSpeed {
    val VALUES = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
    const val DEFAULT = 1.0f

    fun normalize(value: Float): Float = if (value.isFinite()) value.coerceIn(0.5f, 2f) else DEFAULT
}
