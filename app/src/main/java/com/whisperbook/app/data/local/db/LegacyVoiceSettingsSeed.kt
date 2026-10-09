package com.whisperbook.app.data.local.db

import com.whisperbook.app.domain.model.AppSettings
import com.whisperbook.app.domain.NarrationTextChunker
import com.whisperbook.app.domain.model.VoicePace

/** Phrasing and pace that pre-upgrade books inherit once, taken from the decoded app settings. */
data class LegacyVoiceSettingsSeed(val phrasingChars: Int, val voicePace: Float)

fun AppSettings.toLegacyVoiceSettingsSeed(): LegacyVoiceSettingsSeed = LegacyVoiceSettingsSeed(
    phrasingChars = NarrationTextChunker.normalizeMaxChars(defaultPhrasingChars),
    voicePace = VoicePace.snap(defaultVoicePace),
)

suspend fun BookDao.seedLegacyVoiceSettings(settings: AppSettings): Int {
    val seed = settings.toLegacyVoiceSettingsSeed()
    return seedLegacyVoiceSettings(seed.phrasingChars, seed.voicePace)
}
