package com.whisperbook.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.whisperbook.app.domain.model.PauseProfile
import com.whisperbook.app.domain.model.VoicePace
import com.whisperbook.app.ui.components.PapercraftButton
import com.whisperbook.app.ui.components.PapercraftButtonVariant
import com.whisperbook.app.ui.components.ParchmentPanel
import com.whisperbook.app.ui.components.StorySlider
import com.whisperbook.app.ui.components.paperSelectable
import com.whisperbook.app.ui.theme.WhisperbookTheme
import java.util.Locale
import kotlin.math.roundToInt

internal const val LOCKED_REASON = "Set when voices were generated"

private val PHRASING_CHOICES = listOf("Short" to 80, "Natural" to 160, "Long" to 240)

internal fun phrasingLabel(chars: Int): String = when {
    chars < 160 -> "Short"
    chars == 160 -> "Natural"
    else -> "Long"
}

internal fun voiceConfigSummary(
    narratorName: String,
    voicePace: Float,
    phrasingChars: Int,
    pauses: PauseProfile?,
    languageDefaults: PauseProfile?,
    languageName: String,
): String {
    val pauseLabel = when {
        pauses == null -> "Automatic pauses"
        pauses == languageDefaults -> "$languageName pauses"
        else -> "Custom pauses"
    }
    return "$narratorName · ${"%.1f".format(Locale.ROOT, voicePace)}× · ${phrasingLabel(phrasingChars)} · $pauseLabel"
}

@Composable
internal fun VoiceConfigPanel(
    narratorName: String?,
    voicePace: Float,
    phrasingChars: Int,
    pauses: PauseProfile?,
    languageDefaults: PauseProfile?,
    languageName: String,
    locked: Boolean,
    onChooseNarrator: (() -> Unit)?,
    onPace: (Float) -> Unit,
    onPhrasing: (Int) -> Unit,
    onPauses: (PauseProfile?) -> Unit,
    onResetPauses: () -> Unit,
    onTest: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** False while something else is busy: controls stay visible but cannot be used. */
    enabled: Boolean = true,
) {
    val colors = WhisperbookTheme.colors
    val interactive = enabled && !locked
    var expanded by rememberSaveable { mutableStateOf(false) }
    fun lockedSemantics(value: String? = null): Modifier = if (locked) {
        Modifier.semantics(mergeDescendants = true) {
            disabled()
            stateDescription = listOfNotNull(value, LOCKED_REASON).joinToString(". ")
        }
    } else {
        Modifier
    }

    ParchmentPanel(
        modifier = modifier.testTag("voice-config-panel"),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
    ) {
        SectionHeading("Voice")
        if (locked) {
            Text(
                text = LOCKED_REASON,
                color = colors.inkMuted,
                style = WhisperbookTheme.typography.label,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
            )
        }
        GoldenSettingsRow(
            title = narratorName ?: "Narrator",
            value = "Chosen",
            icon = Icons.Outlined.Mic,
            installed = true,
            onClick = if (interactive) onChooseNarrator else null,
            modifier = lockedSemantics("Chosen").testTag("voice-config-narrator"),
        )
        CompactDivider()

        // Voice pace
        val paceIndex = VoicePace.VALUES.indexOfFirst { it == VoicePace.snap(voicePace) }.coerceAtLeast(0)
        val paceText = "%.1f".format(Locale.ROOT, voicePace)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = WhisperbookTheme.components.minimumTouchTarget)
                .then(lockedSemantics("Voice pace $paceText times"))
                .then(
                    if (locked) {
                        Modifier
                    } else {
                        Modifier.semantics(mergeDescendants = true) { stateDescription = "Voice pace $paceText times" }
                    },
                )
                .padding(horizontal = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Voice pace",
                color = colors.ink,
                style = WhisperbookTheme.typography.body,
                modifier = Modifier.weight(1f),
            )
            if (!locked) {
                IconButton(
                    onClick = { onPace(VoicePace.VALUES[paceIndex - 1]) },
                    enabled = enabled && paceIndex > 0,
                    modifier = Modifier.size(WhisperbookTheme.components.minimumTouchTarget),
                ) {
                    Icon(Icons.Outlined.Remove, contentDescription = "Slower voice pace", tint = colors.action)
                }
            }
            Text(
                text = "$paceText×",
                color = colors.ink,
                style = WhisperbookTheme.typography.label,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
            if (!locked) {
                IconButton(
                    onClick = { onPace(VoicePace.VALUES[paceIndex + 1]) },
                    enabled = enabled && paceIndex < VoicePace.VALUES.lastIndex,
                    modifier = Modifier.size(WhisperbookTheme.components.minimumTouchTarget),
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = "Faster voice pace", tint = colors.action)
                }
            }
        }
        CompactDivider()

        // Phrasing
        Text(
            text = "Phrasing",
            color = colors.ink,
            style = WhisperbookTheme.typography.body,
            modifier = Modifier.padding(horizontal = 3.dp, vertical = 4.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth().selectableGroup().padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PHRASING_CHOICES.forEach { (label, chars) ->
                val selected = phrasingLabel(phrasingChars) == label
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = WhisperbookTheme.components.minimumTouchTarget)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (selected) colors.action.copy(alpha = .16f) else colors.paper)
                        .border(
                            BorderStroke(if (selected) 2.dp else 1.dp, if (selected) colors.action else colors.outline),
                            RoundedCornerShape(14.dp),
                        )
                        .paperSelectable(
                            selected = selected,
                            onClick = { onPhrasing(chars) },
                            enabled = interactive,
                            role = Role.RadioButton,
                        )
                        .then(lockedSemantics(if (selected) "Selected" else null))
                        .testTag("phrasing-$chars"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = colors.ink,
                        style = WhisperbookTheme.typography.label,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        CompactDivider()

        // Advanced: pauses
        GoldenSettingsRow(
            title = "Advanced: pauses",
            value = when {
                pauses == null -> "Automatic"
                pauses == languageDefaults -> "$languageName defaults"
                else -> "Custom"
            },
            onClick = if (interactive) ({ expanded = !expanded }) else null,
            modifier = lockedSemantics(
                when {
                    pauses == null -> "Automatic"
                    pauses == languageDefaults -> "$languageName defaults"
                    else -> "Custom"
                },
            ).testTag("voice-config-advanced"),
        )
        if (expanded && !locked) {
            if (pauses != null) {
                PauseSliderPair(pauses, onPauses, interactive, "pause-clause-slider", "pause-sentence-slider")
                PapercraftButton(
                    text = "Automatic (model)",
                    onClick = { onPauses(null) },
                    enabled = interactive,
                    variant = PapercraftButtonVariant.Parchment,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag("pause-automatic"),
                )
                PapercraftButton(
                    text = "Reset",
                    onClick = onResetPauses,
                    enabled = interactive,
                    variant = PapercraftButtonVariant.Parchment,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag("pause-reset"),
                )
            } else {
                Text(
                    text = "The voice model decides pauses.",
                    color = colors.inkMuted,
                    style = WhisperbookTheme.typography.body,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                )
                PapercraftButton(
                    text = "Use $languageName defaults",
                    onClick = { onPauses(languageDefaults) },
                    enabled = interactive && languageDefaults != null,
                    variant = PapercraftButtonVariant.Parchment,
                    modifier = Modifier.fillMaxWidth().testTag("pause-use-defaults"),
                )
            }
        }

        if (onTest != null && !locked) {
            PapercraftButton(
                text = "Test ${narratorName ?: "narrator"}",
                onClick = onTest,
                enabled = enabled,
                variant = PapercraftButtonVariant.Parchment,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp).testTag("test-setup-narrator"),
            )
        }
    }
}

@Composable
internal fun PauseSliderPair(
    pauses: PauseProfile,
    onPauses: (PauseProfile) -> Unit,
    enabled: Boolean,
    clauseTag: String,
    sentenceTag: String,
) {
    val colors = WhisperbookTheme.colors
    var clause by remember(pauses) { mutableFloatStateOf(pauses.clauseMs.toFloat()) }
    var sentence by remember(pauses) { mutableFloatStateOf(pauses.sentenceMs.toFloat()) }
    fun commit() = onPauses(PauseProfile(clause.roundToInt(), sentence.roundToInt()).normalized())

    Text(
        text = "Comma pause · ${clause.roundToInt()} ms",
        color = colors.ink,
        style = WhisperbookTheme.typography.label,
        modifier = Modifier.padding(horizontal = 3.dp, vertical = 2.dp),
    )
    StorySlider(
        value = clause,
        onValueChange = { clause = it },
        valueRange = PauseProfile.CLAUSE_RANGE.first.toFloat()..PauseProfile.CLAUSE_RANGE.last.toFloat(),
        steps = 11,
        enabled = enabled,
        valueDescription = { "Comma pause, ${it.roundToInt()} milliseconds" },
        onValueChangeFinished = ::commit,
        modifier = Modifier.fillMaxWidth().testTag(clauseTag),
    )
    Text(
        text = "Sentence pause · ${sentence.roundToInt()} ms",
        color = colors.ink,
        style = WhisperbookTheme.typography.label,
        modifier = Modifier.padding(horizontal = 3.dp, vertical = 2.dp),
    )
    StorySlider(
        value = sentence,
        onValueChange = { sentence = it },
        valueRange = PauseProfile.SENTENCE_RANGE.first.toFloat()..PauseProfile.SENTENCE_RANGE.last.toFloat(),
        steps = 20,
        enabled = enabled,
        valueDescription = { "Sentence pause, ${it.roundToInt()} milliseconds" },
        onValueChangeFinished = ::commit,
        modifier = Modifier.fillMaxWidth().testTag(sentenceTag),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoiceConfigSheet(
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = WhisperbookTheme.colors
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
        modifier = Modifier.testTag("voice-config-sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            content()
        }
    }
}
