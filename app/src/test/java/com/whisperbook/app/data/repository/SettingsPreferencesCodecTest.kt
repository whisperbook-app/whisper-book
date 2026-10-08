package com.whisperbook.app.data.repository

import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.whisperbook.app.domain.model.AppSettings
import com.whisperbook.app.domain.model.NarrationLanguage
import com.whisperbook.app.domain.model.PauseProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsPreferencesCodecTest {
    @Test
    fun `empty preferences decode to domain defaults`() {
        assertEquals(AppSettings(), SettingsPreferencesCodec.decode(mutablePreferencesOf()))
    }

    @Test
    fun `settings survive a preferences round trip`() {
        val expected = AppSettings(
            onboardingComplete = true,
            installedLanguagePackCodes = setOf("en", "fr", "ar"),
            defaultPhrasingChars = 240,
            defaultVoicePace = 1.2f,
            playbackSpeed = 1.5f,
            sleepTimerMinutes = 45,
            keepScreenAwake = true,
            largerText = true,
            autoScroll = false,
            audioCacheLimitBytes = 512L * 1024L * 1024L,
        )
        val preferences = mutablePreferencesOf()

        SettingsPreferencesCodec.write(preferences, expected)

        assertEquals(expected, SettingsPreferencesCodec.decode(preferences))
    }

    @Test
    fun `unsafe settings are normalized before persistence`() {
        val preferences = mutablePreferencesOf()
        SettingsPreferencesCodec.write(
            preferences,
            AppSettings(
                defaultPhrasingChars = 999,
                playbackSpeed = 9f,
                sleepTimerMinutes = -4,
                audioCacheLimitBytes = 1L,
            ),
        )

        val decoded = SettingsPreferencesCodec.decode(preferences)

        assertEquals(160, decoded.defaultPhrasingChars)
        assertEquals(2f, decoded.playbackSpeed)
        assertEquals(0, decoded.sleepTimerMinutes)
        assertEquals(64L * 1024L * 1024L, decoded.audioCacheLimitBytes)
    }

    @Test
    fun `non finite playback speed falls back to the domain default`() {
        val preferences = mutablePreferencesOf()
        SettingsPreferencesCodec.write(preferences, AppSettings(playbackSpeed = Float.NaN))

        assertEquals(1f, SettingsPreferencesCodec.decode(preferences).playbackSpeed)
    }

    @Test
    fun `language packs keep English installed and reject unsupported packs`() {
        val preferences = mutablePreferencesOf()
        SettingsPreferencesCodec.write(
            preferences,
            AppSettings(
                installedLanguagePackCodes = setOf("ar", "unsupported"),
            ),
        )

        val decoded = SettingsPreferencesCodec.decode(preferences)

        assertEquals(setOf("en", "ar"), decoded.installedLanguagePackCodes)
    }

    @Test
    fun `legacy global language is read only for the per-book migration`() {
        val preferences = mutablePreferencesOf(
            stringPreferencesKey("narration_language_code") to "fr",
        )

        assertEquals("fr", SettingsPreferencesCodec.decodeLegacyNarrationLanguageCode(preferences))
        assertEquals(AppSettings(), SettingsPreferencesCodec.decode(preferences))
    }

    @Test
    fun `legacy speaking speed becomes snapped default voice pace and playback resets`() {
        val preferences = mutablePreferencesOf(
            floatPreferencesKey("speaking_speed") to 1.25f,
            intPreferencesKey("narration_chunk_chars") to 240,
        )

        val decoded = SettingsPreferencesCodec.decode(preferences)

        assertEquals(1.2f, decoded.defaultVoicePace)
        assertEquals(1.0f, decoded.playbackSpeed)
        assertEquals(240, decoded.defaultPhrasingChars)
    }

    @Test
    fun `writing removes legacy keys`() {
        val preferences = mutablePreferencesOf(floatPreferencesKey("speaking_speed") to 1.5f)
        SettingsPreferencesCodec.write(preferences, SettingsPreferencesCodec.decode(preferences))
        assertNull(preferences[floatPreferencesKey("speaking_speed")])
        assertNull(preferences[intPreferencesKey("narration_chunk_chars")])
    }

    @Test
    fun `pause defaults round trip including automatic`() {
        val expected = AppSettings(
            pauseDefaults = mapOf("en" to PauseProfile(250, 500), "fr" to null, "ar" to PauseProfile(0, 1200)),
        )
        val preferences = mutablePreferencesOf()
        SettingsPreferencesCodec.write(preferences, expected)
        assertEquals(expected.pauseDefaults, SettingsPreferencesCodec.decode(preferences).pauseDefaults)
    }

    @Test
    fun `missing pause keys decode to built-in language defaults`() {
        val decoded = SettingsPreferencesCodec.decode(mutablePreferencesOf())
        assertEquals(PauseProfile(250, 500), decoded.pauseDefaults["fr"])
    }

    @Test
    fun `built-in pause defaults survive a write and decode round trip unchanged`() {
        val preferences = mutablePreferencesOf()
        SettingsPreferencesCodec.write(preferences, AppSettings())
        val decoded = SettingsPreferencesCodec.decode(preferences)
        NarrationLanguage.entries.forEach { language ->
            assertEquals(language.defaultPauses, decoded.pauseDefaults[language.code])
        }
    }
}
