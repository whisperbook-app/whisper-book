package com.whisperbook.app.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.whisperbook.app.domain.model.PauseProfile
import com.whisperbook.app.ui.screens.VoiceConfigPanel
import com.whisperbook.app.ui.theme.WhisperbookTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceConfigPanelTest {
    @get:Rule val compose = createComposeRule()

    private fun setPanel(
        locked: Boolean,
        pauses: PauseProfile? = PauseProfile(200, 450),
        onPace: (Float) -> Unit = {},
        onPauses: (PauseProfile?) -> Unit = {},
    ) {
        compose.setContent {
            WhisperbookTheme {
                VoiceConfigPanel(
                    narratorName = "Clara", voicePace = 1.0f, phrasingChars = 160, pauses = pauses,
                    languageDefaults = PauseProfile(200, 450), languageName = "English", locked = locked,
                    onChooseNarrator = {}, onPace = onPace, onPhrasing = {}, onPauses = onPauses,
                    onResetPauses = {}, onTest = {},
                )
            }
        }
    }

    @Test fun paceStepperRaisesPace() {
        var pace = 0f
        setPanel(locked = false, onPace = { pace = it })
        compose.onNodeWithContentDescription("Faster voice pace").performClick()
        assertEquals(1.1f, pace)
    }

    @Test fun advancedPausesExpandAndAutomaticClearsThem() {
        var pauses: PauseProfile? = PauseProfile(1, 1)
        setPanel(locked = false, onPauses = { pauses = it })
        compose.onNodeWithTag("voice-config-advanced").performClick()
        compose.onNodeWithTag("pause-clause-slider").assertExists()
        compose.onNodeWithTag("pause-automatic").performClick()
        assertNull(pauses)
    }

    @Test fun lockedPanelIsReadOnly() {
        setPanel(locked = true)
        compose.onAllNodesWithText("Set when voices were generated").onFirst().assertExists()
        compose.onNodeWithContentDescription("Faster voice pace").assertDoesNotExist()
        val reason = "Set when voices were generated"
        listOf("voice-config-narrator", "voice-config-advanced", "phrasing-160").forEach { tag ->
            compose.onNodeWithTag(tag).assertIsNotEnabled()
            val description = compose.onNodeWithTag(tag).fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription]
            assertTrue("$tag: $description", description.contains(reason))
        }
        val pace = compose.onNode(hasStateDescription("Voice pace 1.0 times. $reason"))
        pace.assertExists()
    }

    @Test fun busyPanelKeepsLabelsButDisablesControls() {
        compose.setContent {
            WhisperbookTheme {
                VoiceConfigPanel(
                    narratorName = "Clara", voicePace = 1.0f, phrasingChars = 160, pauses = null,
                    languageDefaults = null, languageName = "English", locked = false, enabled = false,
                    onChooseNarrator = {}, onPace = {}, onPhrasing = {}, onPauses = {},
                    onResetPauses = {}, onTest = {},
                )
            }
        }
        compose.onAllNodesWithText("Set when voices were generated").assertCountEquals(0)
        compose.onNodeWithText("Test Clara").assertExists().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Faster voice pace").assertIsNotEnabled()
    }
}
