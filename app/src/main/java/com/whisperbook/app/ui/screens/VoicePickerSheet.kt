package com.whisperbook.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.whisperbook.app.ui.theme.WhisperbookTheme
import com.whisperbook.app.ui.components.OrigamiSheet
import com.whisperbook.app.ui.components.PaperFold
import com.whisperbook.app.ui.components.paperSelectable

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoicePickerSheet(
    characterName: String,
    voices: List<VoiceOptionUi>,
    selectedVoiceId: String,
    onDismiss: () -> Unit,
    onPreviewVoice: (VoiceOptionUi) -> Unit,
    onVoiceSelected: (VoiceOptionUi) -> Unit,
    languageCode: String = "en",
) {
    val colors = WhisperbookTheme.colors
    var cloudChoice by remember { mutableStateOf<Pair<VoiceOptionUi, Boolean>?>(null) }
    var showingLibrary by remember { mutableStateOf(false) }
    val library = LocalSpeechLibrary.current
    if (showingLibrary && library != null) VoiceLibrarySheet(library) { showingLibrary = false }
    cloudChoice?.let { (voice, preview) ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { cloudChoice = null },
            title = { Text(if (preview) "Test ${voice.displayName}?" else "Use ${voice.displayName}?") },
            text = { Text("${voice.sourceLabel}. " + if (preview) "A short test sample may be sent to this provider and charged to your API account. Cached samples play offline." else "Missing narration for this selection will send book passages to this provider and may incur usage charges. Generated audio stays cached on this device.") },
            confirmButton = { TextButton(onClick = { cloudChoice = null; if (preview) onPreviewVoice(voice) else onVoiceSelected(voice) }) { Text(if (preview) "Test voice" else "Use cloud voice") } },
            dismissButton = { TextButton(onClick = { cloudChoice = null }) { Text("Cancel") } },
        )
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.paper,
        contentColor = colors.ink,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 10.dp, bottom = 5.dp)
                    .fillMaxWidth(.16f)
                    .height(4.dp)
                    .background(colors.ornament, RoundedCornerShape(50)),
            )
        },
        modifier = Modifier.testTag("voice-picker"),
    ) {
        OrigamiSheet(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Choose a voice for $characterName",
                    color = colors.ink,
                    style = WhisperbookTheme.typography.title,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                )
                Text(
                    text = "Choose a voice for this language. Cloud samples can incur provider charges.",
                    color = colors.inkMuted,
                    style = WhisperbookTheme.typography.label,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                )
                if (library != null) TextButton(onClick = { showingLibrary = true }) { Text("Open voice library") }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 500.dp),
                    contentPadding = PaddingValues(bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    items(voices.filter { it.available && languageCode in it.languages }, key = VoiceOptionUi::id) { voice ->
                        val selected = voice.id == selectedVoiceId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 58.dp)
                                .paperSelectable(
                                    selected = selected,
                                    role = Role.RadioButton,
                                    onClick = { if (voice.requiresNetwork) cloudChoice = voice to false else onVoiceSelected(voice) },
                                    fold = PaperFold.Card,
                                )
                                .background(
                                    color = if (selected) colors.paperHighlight else colors.paper,
                                    shape = RoundedCornerShape(10.dp),
                                )
                                .semantics {
                                    contentDescription = buildString {
                                        append(voice.displayName)
                                        append(" voice, ${voice.sourceLabel}")
                                        if (selected) append(", currently selected")
                                    }
                                }
                                .testTag("voice-option-${voice.id}")
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Image(
                                painter = painterResource(voice.portraitRes),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .padding(end = 10.dp)
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(10.dp)),
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = voice.displayName,
                                    color = colors.ink,
                                    style = WhisperbookTheme.typography.body,
                                )
                                Text(
                                    text = voice.sourceLabel,
                                    color = colors.inkMuted,
                                    style = WhisperbookTheme.typography.label,
                                )
                            }
                            TextButton(
                                onClick = { if (voice.requiresNetwork) cloudChoice = voice to true else onPreviewVoice(voice) },
                                modifier = Modifier
                                    .testTag("voice-preview-${voice.id}")
                                    .semantics {
                                        contentDescription =
                                            "Test ${voice.displayName} voice for $characterName"
                                    },
                            ) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                                Text("Test")
                            }
                            RadioButton(selected = selected, onClick = null)
                        }
                    }
                }
            }
        }
    }
}
