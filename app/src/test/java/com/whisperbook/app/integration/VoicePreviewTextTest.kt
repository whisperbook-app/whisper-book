package com.whisperbook.app.integration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePreviewTextTest {
    @Test
    fun everyPreviewHasAThreeWordClauseAndTwoSentences() {
        for (language in listOf("en", "fr", "ar")) {
            for (name in listOf("Narrator", "Alice")) {
                val text = voicePreviewText(name, language)
                // Tiny clauses merge into the next one, so the phrase that ends at the last comma must be audible.
                val firstClause = text.substringBeforeLast(',').substringBeforeLast('،')
                assertTrue("$language/$name clause: $text", firstClause.trim().split(Regex("\\s+")).size >= 3)
                assertTrue("$language/$name clause chars: $text", firstClause.length >= 12)
                assertTrue("$language/$name has comma", text.contains(',') || text.contains('،'))
                val sentences = text.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
                assertEquals("$language/$name sentences: $text", 2, sentences.size)
            }
        }
    }
}
