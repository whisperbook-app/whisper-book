package com.whisperbook.app.ui.screens

import com.whisperbook.app.domain.NarrationTextChunker
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import com.whisperbook.app.domain.model.NarrationLanguage
import com.whisperbook.app.domain.model.PauseProfile
import com.whisperbook.app.domain.model.VoicePace
import com.whisperbook.app.ui.components.PapercraftButton
import com.whisperbook.app.ui.components.PapercraftButtonVariant
import com.whisperbook.app.ui.components.StorySlider
import java.util.Locale
import kotlin.math.roundToInt
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.whisperbook.app.diagnostics.BetaDiagnostics
import com.whisperbook.app.ui.theme.WhisperbookTheme

@Composable
fun SettingsScreen(
    contentPadding: PaddingValues,
    appState: WhisperbookAppState,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    LazyColumn(
        modifier = modifier.fillMaxSize().padding(contentPadding),
        contentPadding = PaddingValues(horizontal = 13.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        item {
            SettingsMoonHeader()
        }
        item {
            GoldenSettingsSection("Listening") {
                GoldenSettingsRow(
                    "Playback speed",
                    value = "${appState.playbackSpeed}×",
                    icon = Icons.Outlined.Speed,
                    onClick = appState::cycleSpeed,
                )
                CompactDivider()
                GoldenSettingsRow(
                    "Sleep timer",
                    value = if (appState.sleepMinutes == 0) "Off" else "${appState.sleepMinutes} min",
                    icon = Icons.Outlined.Bedtime,
                    onClick = appState::cycleSleepTimer,
                )
                CompactDivider()
                GoldenSettingsToggleRow("Keep screen awake", icon = Icons.Outlined.WbSunny, checked = appState.keepScreenAwake, onCheckedChange = appState::updateKeepScreenAwake)
            }
        }
        item {
            GoldenSettingsSection("New books") {
                GoldenSettingsRow(
                    "Default voice pace",
                    value = "%.1f×".format(Locale.ROOT, appState.defaultVoicePace),
                    icon = Icons.Outlined.RecordVoiceOver,
                    onClick = {
                        val paces = VoicePace.VALUES
                        val index = paces.indexOfFirst { it == VoicePace.snap(appState.defaultVoicePace) }.coerceAtLeast(0)
                        appState.setDefaultVoicePace(paces[(index + 1) % paces.size])
                    },
                )
                CompactDivider()
                GoldenSettingsRow(
                    "Default phrasing",
                    value = phrasingLabel(appState.defaultPhrasingChars),
                    icon = Icons.Outlined.Tune,
                    onClick = {
                        val sizes = NarrationTextChunker.CONFIGURABLE_SIZES
                        appState.setDefaultPhrasing(sizes.firstOrNull { it > appState.defaultPhrasingChars } ?: sizes.first())
                    },
                )
                Text(
                    "Paragraphs stay together when the local voice model allows it. Long paragraphs split at sentence boundaries.",
                    color = WhisperbookTheme.colors.ink.copy(alpha = 0.72f),
                    style = WhisperbookTheme.typography.body.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    modifier = Modifier.padding(horizontal = 3.dp, vertical = 4.dp),
                )
                Text(
                    "Applies to books you import from now on.",
                    color = WhisperbookTheme.colors.ink.copy(alpha = 0.72f),
                    style = WhisperbookTheme.typography.body.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    modifier = Modifier.padding(horizontal = 3.dp, vertical = 4.dp),
                )
            }
        }
        item {
            GoldenSettingsSection("Storage") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Books\nVoices",
                        color = WhisperbookTheme.colors.ink,
                        style = WhisperbookTheme.typography.body.copy(fontSize = 14.sp, lineHeight = 18.sp),
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "${formatStorageBytes(appState.localStorageBytes)} used",
                        color = WhisperbookTheme.colors.action,
                        style = WhisperbookTheme.typography.label.copy(fontSize = 13.sp, lineHeight = 16.sp),
                        textAlign = TextAlign.End,
                    )
                }
                Spacer(Modifier.height(4.dp))
                StorageMeter(
                    usedBytes = appState.localStorageBytes,
                    limitBytes = appState.storageLimitBytes,
                )
                Spacer(Modifier.height(3.dp))
            }
        }
        item {
            GoldenSettingsSection("Advanced: pauses") {
                NarrationLanguage.entries.forEachIndexed { index, language ->
                    if (index > 0) CompactDivider()
                    PauseDefaultsRow(
                        language = language,
                        hasEntry = appState.pauseDefaults.containsKey(language.code),
                        pauses = appState.pauseDefaults[language.code],
                        onChange = { appState.setPauseDefault(language.code, it) },
                    )
                }
            }
        }
        item {
            GoldenSettingsSection("Accessibility") {
                GoldenSettingsToggleRow(
                    "Larger text",
                    leadingText = "Aa",
                    checked = appState.largerText,
                    onCheckedChange = appState::updateLargerText,
                )
            }
        }
        item {
            GoldenSettingsSection("Beta diagnostics") {
                GoldenSettingsRow(
                    "Share diagnostic log",
                    value = "On-device only",
                    icon = Icons.Outlined.Share,
                    onClick = {
                        runCatching {
                            context.startActivity(BetaDiagnostics.createShareChooser(context))
                        }.onFailure {
                            Toast.makeText(context, "Could not prepare the diagnostic log", Toast.LENGTH_LONG).show()
                        }
                    },
                )
                CompactDivider()
                GoldenSettingsRow(
                    "App version",
                    value = BetaDiagnostics.versionLabel,
                    icon = Icons.Outlined.Info,
                )
                CompactDivider()
                GoldenSettingsRow("Commit ID", value = BetaDiagnostics.commitId)
                Text(
                    "Includes crashes, slow frames, playback, preparation, and narration timings. " +
                        "It never includes book text or audio; you choose when to share it." +
                        if (BetaDiagnostics.hasLocalChanges) " This build also has local changes." else "",
                    color = WhisperbookTheme.colors.ink.copy(alpha = 0.72f),
                    style = WhisperbookTheme.typography.body.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    modifier = Modifier.padding(horizontal = 3.dp, vertical = 4.dp),
                )
            }
        }
    }

}

internal fun formatStorageBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L).toDouble()
    val gib = 1024.0 * 1024.0 * 1024.0
    val mib = 1024.0 * 1024.0
    return if (safe >= gib) "%.1f GB".format(safe / gib) else "%.0f MB".format(safe / mib)
}

@Composable
private fun PauseDefaultsRow(
    language: NarrationLanguage,
    hasEntry: Boolean,
    pauses: PauseProfile?,
    onChange: (PauseProfile?) -> Unit,
) {
    val code = language.code
    // A language with no stored entry falls back to its built-in defaults.
    val effective = if (hasEntry) pauses else language.defaultPauses
    var expanded by rememberSaveable(code) { mutableStateOf(false) }
    val direction = if (code == "ar") LayoutDirection.Rtl else LocalLayoutDirection.current
    CompositionLocalProvider(LocalLayoutDirection provides direction) {
        Column(modifier = Modifier.fillMaxWidth()) {
            GoldenSettingsRow(
                title = "${language.displayName} · ${language.nativeName}",
                value = effective?.let { "${it.clauseMs} / ${it.sentenceMs} ms" } ?: "Automatic",
                onClick = { expanded = !expanded },
                modifier = Modifier
                    .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                    .testTag("pause-defaults-$code"),
            )
            if (expanded) {
                if (effective != null) {
                    PauseDefaultSliders(code, effective, onChange)
                } else {
                    Text(
                        "The voice model decides pauses.",
                        color = WhisperbookTheme.colors.ink.copy(alpha = 0.72f),
                        style = WhisperbookTheme.typography.body.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        modifier = Modifier.padding(horizontal = 3.dp, vertical = 4.dp),
                    )
                }
                PapercraftButton(
                    text = "Automatic (model)",
                    onClick = { onChange(null) },
                    variant = PapercraftButtonVariant.Parchment,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag("pause-defaults-$code-automatic"),
                )
                PapercraftButton(
                    text = "Reset to language default",
                    onClick = { onChange(language.defaultPauses) },
                    variant = PapercraftButtonVariant.Parchment,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp).testTag("pause-defaults-$code-reset"),
                )
            }
        }
    }
}

@Composable
private fun PauseDefaultSliders(code: String, pauses: PauseProfile, onChange: (PauseProfile?) -> Unit) {
    val ink = WhisperbookTheme.colors.ink
    var clause by remember(pauses) { mutableFloatStateOf(pauses.clauseMs.toFloat()) }
    var sentence by remember(pauses) { mutableFloatStateOf(pauses.sentenceMs.toFloat()) }
    fun commit() = onChange(PauseProfile(clause.roundToInt(), sentence.roundToInt()).normalized())

    Text(
        "Comma pause · ${clause.roundToInt()} ms",
        color = ink,
        style = WhisperbookTheme.typography.label,
        modifier = Modifier.padding(horizontal = 3.dp, vertical = 2.dp),
    )
    StorySlider(
        value = clause,
        onValueChange = { clause = it },
        valueRange = PauseProfile.CLAUSE_RANGE.first.toFloat()..PauseProfile.CLAUSE_RANGE.last.toFloat(),
        steps = 11,
        valueDescription = { "Comma pause, ${it.roundToInt()} milliseconds" },
        onValueChangeFinished = ::commit,
        modifier = Modifier.fillMaxWidth().testTag("pause-defaults-$code-clause"),
    )
    Text(
        "Sentence pause · ${sentence.roundToInt()} ms",
        color = ink,
        style = WhisperbookTheme.typography.label,
        modifier = Modifier.padding(horizontal = 3.dp, vertical = 2.dp),
    )
    StorySlider(
        value = sentence,
        onValueChange = { sentence = it },
        valueRange = PauseProfile.SENTENCE_RANGE.first.toFloat()..PauseProfile.SENTENCE_RANGE.last.toFloat(),
        steps = 20,
        valueDescription = { "Sentence pause, ${it.roundToInt()} milliseconds" },
        onValueChangeFinished = ::commit,
        modifier = Modifier.fillMaxWidth().testTag("pause-defaults-$code-sentence"),
    )
}
