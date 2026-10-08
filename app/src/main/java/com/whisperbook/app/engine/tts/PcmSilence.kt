package com.whisperbook.app.engine.tts

import kotlin.math.sqrt

internal object PcmSilence {
    private const val WINDOW_MS = 10
    private const val MARGIN_MS = 20
    /** -45 dBFS of full-scale PCM16. */
    private const val THRESHOLD_RMS = 184.0

    fun audibleRange(pcm: ShortArray, sampleRate: Int): IntRange? {
        if (pcm.isEmpty()) return null
        val window = (sampleRate * WINDOW_MS / 1_000).coerceAtLeast(1)
        var first = -1
        var lastEnd = -1
        var start = 0
        while (start < pcm.size) {
            val end = minOf(start + window, pcm.size)
            var sum = 0.0
            for (i in start until end) sum += pcm[i].toDouble() * pcm[i]
            if (sqrt(sum / (end - start)) > THRESHOLD_RMS) {
                if (first < 0) first = start
                lastEnd = end
            }
            start = end
        }
        if (first < 0) return null
        val margin = sampleRate * MARGIN_MS / 1_000
        return (first - margin).coerceAtLeast(0) until (lastEnd + margin).coerceAtMost(pcm.size)
    }

    fun zeros(ms: Long, sampleRate: Int): ShortArray = ShortArray((ms * sampleRate / 1_000).toInt().coerceAtLeast(0))
}
