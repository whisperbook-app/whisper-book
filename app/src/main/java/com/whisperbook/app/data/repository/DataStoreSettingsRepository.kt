package com.whisperbook.app.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.whisperbook.app.domain.SettingsRepository
import com.whisperbook.app.domain.NarrationTextChunker
import com.whisperbook.app.domain.model.AppSettings
import com.whisperbook.app.domain.model.NarrationLanguage
import com.whisperbook.app.domain.model.PauseProfile
import com.whisperbook.app.domain.model.PlaybackSpeed
import com.whisperbook.app.domain.model.VoicePace
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

class DataStoreSettingsRepository(
    private val dataStore: DataStore<Preferences>,
) : SettingsRepository {
    override val settings: Flow<AppSettings> = dataStore.data
        .catch { error ->
            if (error is IOException) {
                emit(emptyPreferences())
            } else {
                throw error
            }
        }
        .map(SettingsPreferencesCodec::decode)

    /** One-time compatibility input for books created before language belonged to each book. */
    val legacyNarrationLanguageCode: Flow<String> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map(SettingsPreferencesCodec::decodeLegacyNarrationLanguageCode)

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        dataStore.updateData { current ->
            current.toMutablePreferences().also { mutable ->
                SettingsPreferencesCodec.write(mutable, transform(SettingsPreferencesCodec.decode(current)))
            }.toPreferences()
        }
    }
}

internal object SettingsPreferencesCodec {
    private val onboardingComplete = booleanPreferencesKey("onboarding_complete")
    private val narrationLanguageCode = stringPreferencesKey("narration_language_code")
    private val installedLanguagePackCodes = stringSetPreferencesKey("installed_language_pack_codes")
    private val narrationChunkChars = intPreferencesKey("narration_chunk_chars")
    private val speakingSpeed = floatPreferencesKey("speaking_speed")
    private val defaultVoicePace = floatPreferencesKey("default_voice_pace")
    private val playbackSpeed = floatPreferencesKey("playback_speed")
    private val defaultPhrasingChars = intPreferencesKey("default_phrasing_chars")
    private fun pauseAutomaticKey(code: String) = booleanPreferencesKey("pause_automatic_$code")
    private fun clausePauseKey(code: String) = intPreferencesKey("pause_clause_ms_$code")
    private fun sentencePauseKey(code: String) = intPreferencesKey("pause_sentence_ms_$code")
    private val sleepTimerMinutes = intPreferencesKey("sleep_timer_minutes")
    private val keepScreenAwake = booleanPreferencesKey("keep_screen_awake")
    private val largerText = booleanPreferencesKey("larger_text")
    private val autoScroll = booleanPreferencesKey("auto_scroll")
    private val audioCacheLimitBytes = longPreferencesKey("audio_cache_limit_bytes")

    fun decode(preferences: Preferences): AppSettings {
        val defaults = AppSettings()
        val installedPacks = normalizeInstalledPacks(
            preferences[installedLanguagePackCodes] ?: defaults.installedLanguagePackCodes,
        )
        return AppSettings(
            onboardingComplete = preferences[onboardingComplete] ?: defaults.onboardingComplete,
            installedLanguagePackCodes = installedPacks,
            defaultPhrasingChars = NarrationTextChunker.normalizeMaxChars(
                preferences[defaultPhrasingChars] ?: preferences[narrationChunkChars] ?: defaults.defaultPhrasingChars,
            ),
            defaultVoicePace = VoicePace.snap(
                preferences[defaultVoicePace] ?: preferences[speakingSpeed] ?: defaults.defaultVoicePace,
            ),
            playbackSpeed = PlaybackSpeed.normalize(preferences[playbackSpeed] ?: defaults.playbackSpeed),
            pauseDefaults = NarrationLanguage.entries.associate { language ->
                val code = language.code
                code to if (preferences[pauseAutomaticKey(code)] == true) {
                    null
                } else {
                    canonicalPauses(
                        language,
                        PauseProfile(
                            clauseMs = preferences[clausePauseKey(code)] ?: language.defaultPauses.clauseMs,
                            sentenceMs = preferences[sentencePauseKey(code)] ?: language.defaultPauses.sentenceMs,
                        ),
                    )
                }
            },
            sleepTimerMinutes = (preferences[sleepTimerMinutes] ?: defaults.sleepTimerMinutes)
                .coerceIn(MIN_SLEEP_TIMER_MINUTES, MAX_SLEEP_TIMER_MINUTES),
            keepScreenAwake = preferences[keepScreenAwake] ?: defaults.keepScreenAwake,
            largerText = preferences[largerText] ?: defaults.largerText,
            autoScroll = preferences[autoScroll] ?: defaults.autoScroll,
            audioCacheLimitBytes = (preferences[audioCacheLimitBytes] ?: defaults.audioCacheLimitBytes)
                .coerceAtLeast(MIN_AUDIO_CACHE_BYTES),
        )
    }

    fun write(preferences: MutablePreferences, settings: AppSettings) {
        preferences[onboardingComplete] = settings.onboardingComplete
        val installedPacks = normalizeInstalledPacks(settings.installedLanguagePackCodes)
        preferences[installedLanguagePackCodes] = installedPacks
        preferences.remove(narrationChunkChars)
        preferences.remove(speakingSpeed)
        preferences[defaultPhrasingChars] = NarrationTextChunker.normalizeMaxChars(settings.defaultPhrasingChars)
        preferences[defaultVoicePace] = VoicePace.snap(settings.defaultVoicePace)
        preferences[playbackSpeed] = PlaybackSpeed.normalize(settings.playbackSpeed)
        NarrationLanguage.entries.forEach { language ->
            val code = language.code
            val pauses = if (settings.pauseDefaults.containsKey(code)) settings.pauseDefaults[code] else language.defaultPauses
            preferences[pauseAutomaticKey(code)] = pauses == null
            if (pauses != null) {
                val normalized = canonicalPauses(language, pauses)
                preferences[clausePauseKey(code)] = normalized.clauseMs
                preferences[sentencePauseKey(code)] = normalized.sentenceMs
            }
        }
        preferences[sleepTimerMinutes] = settings.sleepTimerMinutes
            .coerceIn(MIN_SLEEP_TIMER_MINUTES, MAX_SLEEP_TIMER_MINUTES)
        preferences[keepScreenAwake] = settings.keepScreenAwake
        preferences[largerText] = settings.largerText
        preferences[autoScroll] = settings.autoScroll
        preferences[audioCacheLimitBytes] = settings.audioCacheLimitBytes.coerceAtLeast(MIN_AUDIO_CACHE_BYTES)
    }

    fun decodeLegacyNarrationLanguageCode(preferences: Preferences): String =
        preferences[narrationLanguageCode]
            ?.takeIf { it in NarrationLanguage.supportedCodes }
            ?: NarrationLanguage.ENGLISH.code

    private const val MIN_SLEEP_TIMER_MINUTES = 0
    private const val MAX_SLEEP_TIMER_MINUTES = 24 * 60
    private const val MIN_AUDIO_CACHE_BYTES = 64L * 1024L * 1024L

    /** Built-in language defaults are kept exactly; user-chosen values snap to the 50 ms grid. */
    private fun canonicalPauses(language: NarrationLanguage, pauses: PauseProfile): PauseProfile =
        if (pauses == language.defaultPauses) pauses else pauses.normalized()

    private fun normalizeInstalledPacks(codes: Set<String>): Set<String> = codes
        .filterTo(linkedSetOf()) { it in NarrationLanguage.supportedCodes }
        .apply { add(NarrationLanguage.ENGLISH.code) }
}
