package com.whisperbook.app.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.whisperbook.app.BuildConfig
import com.whisperbook.app.domain.model.AppSettings
import com.whisperbook.app.domain.model.PauseProfile
import com.whisperbook.app.integration.WhisperbookUiSnapshot
import com.whisperbook.app.integration.flux.WhisperbookAction
import com.whisperbook.app.ui.screens.SettingsScreen
import com.whisperbook.app.ui.screens.WhisperbookUiActions
import com.whisperbook.app.ui.screens.VoiceCastScreen
import com.whisperbook.app.ui.screens.WhisperbookAppState
import com.whisperbook.app.ui.theme.WhisperbookTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LanguagePackSettingsAndroidTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun frenchAndArabicAreBookScopedAndFrenchCanBeAddedForTheCurrentBook() {
        val appState = WhisperbookAppState()
        composeRule.setContent {
            WhisperbookTheme {
                VoiceCastScreen(
                    contentPadding = PaddingValues(),
                    appState = appState,
                    onBack = {},
                    onApply = {},
                )
            }
        }

        composeRule.onNodeWithTag("book-language-settings").assertIsDisplayed()
        composeRule.onNodeWithText("This choice applies only to The Moonlit Wood.").assertIsDisplayed()
        composeRule.onNodeWithText("English · English").assertIsDisplayed()
        composeRule.onNodeWithText("French · Français").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Arabic · العربية").assertIsDisplayed()

        composeRule.runOnIdle {
            assertEquals("fr", appState.narrationLanguageCode)
            assertTrue("fr" in appState.installedLanguagePackCodes)
            assertTrue("ar" !in appState.installedLanguagePackCodes)
        }
    }

    @Test
    fun globalSettingsDoNotOfferNarratorOrLanguageDefaults() {
        val appState = WhisperbookAppState()
        composeRule.setContent {
            WhisperbookTheme {
                SettingsScreen(
                    contentPadding = PaddingValues(),
                    appState = appState,
                )
            }
        }

        composeRule.onNodeWithText("Playback & preparation").assertDoesNotExist()
        composeRule.onNodeWithText("Default phrasing").assertExists().performClick()
        composeRule.onNodeWithText("Default narrator").assertDoesNotExist()
        // Language is per book: the only "French · Français" text in global Settings is the pause-defaults row.
        composeRule.onAllNodesWithText("French · Français").assertCountEquals(1)
        composeRule.onNode(hasText("French · Français") and hasTestTag("pause-defaults-fr")).assertExists()
        composeRule.onNodeWithText("Language packs").assertDoesNotExist()
        composeRule.onNodeWithText("Beta diagnostics").assertExists()
        composeRule.onNodeWithText("Share diagnostic log").assertExists()
        composeRule.onNodeWithText("Commit ID").assertExists()
        composeRule.onNodeWithText(BuildConfig.GIT_COMMIT).assertExists()
        composeRule.runOnIdle { assertEquals(240, appState.defaultPhrasingChars) }
    }

    @Test
    fun settingsShowListeningNewBooksAndAdvancedPauses() {
        val appState = WhisperbookAppState()
        composeRule.setContent {
            WhisperbookTheme {
                SettingsScreen(contentPadding = PaddingValues(), appState = appState)
            }
        }
        composeRule.onNodeWithText("Playback speed").assertExists()
        composeRule.onNodeWithText("Speaking speed").assertDoesNotExist()
        composeRule.onNodeWithText("Default voice pace").assertExists()
        composeRule.onNodeWithText("Applies to books you import from now on.").assertExists()
        composeRule.onNodeWithTag("pause-defaults-fr").performScrollTo().performClick()
        composeRule.onNodeWithTag("pause-defaults-fr-clause").assertExists()
        composeRule.onNodeWithTag("pause-defaults-fr-sentence").assertExists()
    }

    /** Applies settings actions back into the app state the way the production view model does. */
    private fun settingsState(initial: AppSettings): WhisperbookAppState {
        var settings = initial
        lateinit var state: WhisperbookAppState
        val actions = object : WhisperbookUiActions {
            override fun dispatch(action: WhisperbookAction) {
                settings = when (action) {
                    is WhisperbookAction.SetDefaultVoicePace -> settings.copy(defaultVoicePace = action.pace)
                    is WhisperbookAction.SetDefaultPhrasing -> settings.copy(defaultPhrasingChars = action.chars)
                    is WhisperbookAction.SetPauseDefault ->
                        settings.copy(pauseDefaults = settings.pauseDefaults + (action.languageCode to action.pauses))
                    else -> return
                }
                state.synchronize(WhisperbookUiSnapshot(settings = settings))
            }
        }
        state = WhisperbookAppState(actions)
        state.synchronize(WhisperbookUiSnapshot(settings = settings))
        return state
    }

    private fun showSettings(state: WhisperbookAppState) = composeRule.setContent {
        WhisperbookTheme { SettingsScreen(contentPadding = PaddingValues(), appState = state) }
    }

    private fun rowShows(code: String, text: String) = composeRule
        .onNodeWithTag("pause-defaults-$code", useUnmergedTree = true)
        .assert(hasAnyDescendant(hasText(text)) or hasText(text))

    @Test
    fun automaticAndResetUpdateTheFrenchPauseDefault() {
        val state = settingsState(AppSettings(pauseDefaults = mapOf("fr" to PauseProfile(300, 600))))
        showSettings(state)
        composeRule.onNodeWithTag("pause-defaults-fr").performScrollTo().performClick()
        rowShows("fr", "300 / 600 ms")

        composeRule.onNodeWithText("Automatic (model)").performScrollTo().performClick()
        composeRule.runOnIdle {
            assertTrue("fr" in state.pauseDefaults)
            assertEquals(null, state.pauseDefaults["fr"])
        }
        rowShows("fr", "Automatic")

        composeRule.onNodeWithText("Reset to language default").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(PauseProfile(250, 500), state.pauseDefaults["fr"]) }
        rowShows("fr", "250 / 500 ms")
    }

    @Test
    fun arabicRowRendersAndExpandsToSliders() {
        val state = settingsState(AppSettings())
        showSettings(state)
        composeRule.onNodeWithTag("pause-defaults-ar").performScrollTo().assertExists().performClick()
        composeRule.onNodeWithTag("pause-defaults-ar-clause").performScrollTo().assertExists()
        composeRule.onNodeWithTag("pause-defaults-ar-sentence").assertExists()
    }

    @Test
    fun defaultPhrasingCyclesAndWraps() {
        val state = settingsState(AppSettings(defaultPhrasingChars = 80))
        showSettings(state)
        for (expected in listOf(160, 240, 80)) {
            composeRule.onNodeWithText("Default phrasing").performScrollTo().performClick()
            composeRule.runOnIdle { assertEquals(expected, state.defaultPhrasingChars) }
        }
    }

    @Test
    fun defaultVoicePaceWrapsFromFastestToSlowest() {
        val state = settingsState(AppSettings(defaultVoicePace = 1.2f))
        showSettings(state)
        composeRule.onNodeWithText("Default voice pace").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(0.8f, state.defaultVoicePace, 0.001f) }
    }
}
