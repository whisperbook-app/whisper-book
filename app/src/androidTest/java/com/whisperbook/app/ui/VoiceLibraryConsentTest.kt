package com.whisperbook.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.whisperbook.app.WhisperbookApplication
import com.whisperbook.app.ui.screens.VoiceLibrarySheet
import com.whisperbook.app.ui.screens.VoiceOptionUi
import com.whisperbook.app.ui.screens.VoicePickerSheet
import com.whisperbook.app.ui.theme.WhisperbookTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceLibraryConsentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun keyAndExplicitConsentAreBothRequiredAndCancelDoesNotSave() {
        val library = (compose.activity.application as WhisperbookApplication).container.speechLibrary
        val before = library.state.value.providers.first { it.id == "openai" }.enabled
        compose.setContent { WhisperbookTheme { VoiceLibrarySheet(library) {} } }
        compose.onNodeWithTag("voice-library").performScrollToNode(hasTestTag("setup-openai"))
        compose.onNodeWithTag("setup-openai").performClick()
        compose.onNodeWithTag("enable-cloud").assertIsNotEnabled()
        compose.onNodeWithTag("cloud-api-key").performTextInput("fake-test-key-never-sent")
        compose.onNodeWithTag("enable-cloud").assertIsNotEnabled()
        compose.onNodeWithTag("cloud-consent").performClick()
        compose.onNodeWithTag("enable-cloud").assertIsEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(before, library.state.value.providers.first { it.id == "openai" }.enabled) }
    }
    @Test fun cloudSelectionAndPreviewWaitForExplicitConfirmation() {
        val voice = VoiceOptionUi(id = "test-cloud", displayName = "Test voice", portraitRes = com.whisperbook.app.R.drawable.portrait_narrator, sourceLabel = "Test provider · Cloud", requiresNetwork = true)
        var selected = 0
        var previewed = 0
        compose.setContent { WhisperbookTheme {
            VoicePickerSheet("Narrator", listOf(voice), "", {}, { previewed++ }, { selected++ })
        } }
        compose.onNodeWithTag("voice-option-test-cloud").performClick()
        compose.runOnIdle { assertEquals(0, selected) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(0, selected) }
        compose.onNodeWithTag("voice-preview-test-cloud").performClick()
        compose.runOnIdle { assertEquals(0, previewed) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(0, previewed) }
        compose.onNodeWithTag("voice-option-test-cloud").performClick()
        compose.onNodeWithText("Use cloud voice").performClick()
        compose.runOnIdle { assertEquals(1, selected); assertEquals(0, previewed) }
    }
}
