# Voice Config, Pace/Playback Split and Pauses: Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make voice pace, phrasing and punctuation pauses per-book settings that can be edited inside the generation flow, and split "speaking speed" into voice pace (baked into the audio) and playback speed (player only).

**Architecture:**
- A `NarrationProfile` value object is built from new `books` columns and becomes the only input for synthesis, chunking and previews.
- A decorator `PhrasePauseTtsEngine` wraps the shared TTS engine. It splits each chunk at punctuation, synthesizes the phrases, trims their silence, inserts the configured pauses, and returns one WAV per chunk, so storage and playback don't change.
- A shared `VoiceConfigPanel` composable is shown in Narration Setup, in a Story Preview sheet and, read-only, in Book Details.

**Tech Stack:** Kotlin, Jetpack Compose (Material 3), Room (schema 8 → 9), DataStore Preferences, Media3, WorkManager, JUnit4. Compose UI tests run under androidTest.

**Spec:** `docs/superpowers/specs/2026-10-08-voice-config-and-pauses-design.md`. Read it before starting any task.

## Global Constraints

- Base branch is `feat/ux-voice-config`. Every task branches from it and merges back into it.
- `VOICE_PACES = listOf(0.8f, 0.9f, 1.0f, 1.1f, 1.2f)`.
- `PLAYBACK_SPEEDS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)`.
- Clause pause range is 0–600 ms and sentence pause range is 150–1200 ms, both in 50 ms steps. Values are clamped when read.
- Built-in pause defaults: en 200/450, fr 250/500, ar 250/550 (all on the 50 ms grid, so normalization never alters a default) (clause/sentence, in ms).
- Phrasing sizes are `NarrationTextChunker.CONFIGURABLE_SIZES` (80/160/240), and the default is 160.
- `pauses == null` means Automatic. In that case synthesis output **and cache keys** must stay byte-identical to today's.
- Lock message (exact text): `Voice settings are fixed once voices are generated`.
- Locked-row label (exact text): `Set when voices were generated`.
- New-books helper text (exact text): `Applies to books you import from now on.`
- Touch targets are at least 48 dp, and every slider has a spoken `stateDescription`.
- Commits follow the repo style `add [scope]: …` / `update [scope]: …` and end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Unit-test command: `./gradlew :app:testDebugUnitTest --tests '<FQN>'`.
- Quality gate, which must pass at the end of every wave: `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:compileDebugAndroidTestKotlin`.

## Review Focus

1. **Upgrading an existing install.** A book that was mid-generation before the upgrade must keep playing its cached audio: its pauses are null, so its cache keys must not change. Task 3 pins this with a golden key, and Task 4 with the migration test.
2. **A user who had speaking speed 1.2× before.** Afterwards, `defaultVoicePace` is 1.2, `playbackSpeed` is 1.0, and nothing plays at about 1.44×. Pinned in Task 1 by the codec migration test.
3. **Arabic and French punctuation at phrase edges.** For example `؟` followed by a closing quote, `« Viens ! » dit-il`, and `Mr.`. None of these may produce a pause in the wrong place. Pinned in Task 2.
4. **Phrases the engine can't voice.** A phrase like `…` or one made only of punctuation comes back silent. It must not crash or add a double pause. Pinned in Task 5 with the all-silent phrase test.
5. **Editing after Generate.** A stale UI, or a second tap after confirming, tries to change pace. The write must be rejected with the lock message and the book left unchanged. Pinned in Task 4 (DAO guard) and Task 7 (ViewModel).

## Execution waves (tasks within a wave touch separate files and can run in parallel)

| Wave | Tasks | Depends on |
|---|---|---|
| A | 1 (settings and domain types), 2 (splitter), 3 (request/result and cache key) | — |
| B | 4 (Room and repository), 5 (PhrasePauseTtsEngine) | A |
| C | 6 (profile flow through planner, worker, queue and read-along) | B |
| D | 7 (ViewModel and app-state actions) | C |
| E | 8 (VoiceConfigPanel, Setup, Story Preview, Book Details), 9 (Settings screen) | D |
| F | 10 (docs and final gate) | E |

Each parallel task runs in its own git worktree. Merge back into `feat/ux-voice-config` after review, then run the quality gate before starting the next wave.

---

### Task 1: Domain types, `AppSettings` split, settings codec migration

**Files:**
- Create: `app/src/main/java/com/whisperbook/app/domain/model/NarrationProfile.kt`
- Modify: `app/src/main/java/com/whisperbook/app/domain/model/Models.kt`. Add `defaultPauses` to the `NarrationLanguage` enum (~lines 257–273) and change the `AppSettings` fields (~lines 244–254).
- Modify: `app/src/main/java/com/whisperbook/app/data/repository/DataStoreSettingsRepository.kt` (`SettingsPreferencesCodec`)
- Modify (mechanical renames so that everything compiles):
  - `engine/preparation/PreparationRuntime.kt`: rename the `speakingSpeed` field to `defaultVoicePace`.
  - `engine/preparation/PreparationWorker.kt`: `settings.speakingSpeed` → `settings.defaultVoicePace`, `settings.narrationChunkChars` → `settings.defaultPhrasingChars`.
  - `integration/LocalPlaybackQueueSource.kt`: `settings.narrationChunkChars` → `settings.defaultPhrasingChars`.
  - `integration/WhisperbookViewModel.kt`: previews and regeneration use `settings.defaultVoicePace`. `cycleSpeed` and `setSpeakingSpeed` become playback-only (see Step 6). `cycleNarrationChunkSize` and `setNarrationChunkSize` write `defaultPhrasingChars`.
  - `ui/screens/WhisperbookUiState.kt`: `snapshot.settings.speakingSpeed` → `snapshot.settings.playbackSpeed`, `narrationChunkChars` → `defaultPhrasingChars`.
  - `ui/screens/SettingsScreen.kt`: same renames; the visible UI doesn't change yet.
  - The tests that reference the old names, so they compile: `WhisperbookViewModelTest`, `WhisperbookAppStateTest`, `PreparationStageRunnerAndroidTest`, `LocalPlaybackQueueSourceAndroidTest`, `LanguagePackSettingsAndroidTest`, `WhisperbookNavigationTest`.
- Test: `app/src/test/java/com/whisperbook/app/data/repository/SettingsPreferencesCodecTest.kt`
- Test (new): `app/src/test/java/com/whisperbook/app/domain/model/NarrationProfileTest.kt`

**Interfaces:**
- Produces:
  - `PauseProfile(clauseMs: Int, sentenceMs: Int)` with `fun normalized(): PauseProfile` and `companion { CLAUSE_RANGE = 0..600; SENTENCE_RANGE = 150..1200; STEP_MS = 50 }`
  - `NarrationProfile(languageCode, narratorVoiceId: String?, voicePace: Float, phrasingChars: Int, pauses: PauseProfile?)`
  - `VoicePace.VALUES`, `VoicePace.snap(value: Float): Float`
  - `PlaybackSpeed.VALUES`, `PlaybackSpeed.normalize(value: Float): Float`
  - `NarrationLanguage.defaultPauses: PauseProfile`
  - `AppSettings.defaultVoicePace`, `playbackSpeed`, `defaultPhrasingChars`, `pauseDefaults: Map<String, PauseProfile?>`, `fun pausesFor(languageCode: String): PauseProfile?`

- [ ] **Step 1: Write the failing domain test**

```kotlin
package com.whisperbook.app.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NarrationProfileTest {
    @Test
    fun `language defaults match the spec`() {
        assertEquals(PauseProfile(200, 450), NarrationLanguage.ENGLISH.defaultPauses)
        assertEquals(PauseProfile(250, 500), NarrationLanguage.FRENCH.defaultPauses)
        assertEquals(PauseProfile(250, 550), NarrationLanguage.ARABIC.defaultPauses)
    }

    @Test
    fun `pause profiles clamp and snap to 50 ms steps`() {
        assertEquals(PauseProfile(600, 150), PauseProfile(9_000, 10).normalized())
        assertEquals(PauseProfile(200, 500), PauseProfile(224, 476).normalized())
        assertEquals(PauseProfile(0, 1200), PauseProfile(-5, 5_000).normalized())
    }

    @Test
    fun `voice pace snaps to the nearest allowed value`() {
        assertEquals(1.2f, VoicePace.snap(1.25f))
        assertEquals(0.8f, VoicePace.snap(0.5f))
        assertEquals(1.0f, VoicePace.snap(Float.NaN))
        assertEquals(1.1f, VoicePace.snap(1.08f))
    }

    @Test
    fun `settings resolve pauses per language with built-in fallback and automatic`() {
        val settings = AppSettings(pauseDefaults = mapOf("fr" to PauseProfile(300, 600), "ar" to null))
        assertEquals(PauseProfile(300, 600), settings.pausesFor("fr"))
        assertNull(settings.pausesFor("ar"))
        assertEquals(NarrationLanguage.ENGLISH.defaultPauses, settings.pausesFor("en"))
    }
}
```

- [ ] **Step 2: Run it and confirm it fails**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.domain.model.NarrationProfileTest'`
Expected: compilation FAILS (`PauseProfile` unresolved).

- [ ] **Step 3: Create `NarrationProfile.kt`**

```kotlin
package com.whisperbook.app.domain.model

import kotlin.math.abs
import kotlin.math.roundToInt

/** Silence inserted after clause and sentence punctuation, before dividing by voice pace. */
data class PauseProfile(val clauseMs: Int, val sentenceMs: Int) {
    fun normalized(): PauseProfile = PauseProfile(
        clauseMs = snap(clauseMs, CLAUSE_RANGE),
        sentenceMs = snap(sentenceMs, SENTENCE_RANGE),
    )

    companion object {
        val CLAUSE_RANGE = 0..600
        val SENTENCE_RANGE = 150..1200
        const val STEP_MS = 50

        private fun snap(value: Int, range: IntRange): Int =
            ((value.coerceIn(range).toFloat() / STEP_MS).roundToInt() * STEP_MS).coerceIn(range)
    }
}

/** Everything that changes a book's generated waveform or its chunk boundaries. */
data class NarrationProfile(
    val languageCode: String,
    val narratorVoiceId: String?,
    val voicePace: Float,
    val phrasingChars: Int,
    /** Null means Automatic: the model decides pauses and chunks are synthesized in one call. */
    val pauses: PauseProfile?,
)

object VoicePace {
    val VALUES = listOf(0.8f, 0.9f, 1.0f, 1.1f, 1.2f)
    const val DEFAULT = 1.0f

    fun snap(value: Float): Float =
        if (!value.isFinite()) DEFAULT else VALUES.minBy { abs(it - value) }
}

object PlaybackSpeed {
    val VALUES = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
    const val DEFAULT = 1.0f

    fun normalize(value: Float): Float = if (value.isFinite()) value.coerceIn(0.5f, 2f) else DEFAULT
}
```

- [ ] **Step 4: Update `Models.kt`**

In `NarrationLanguage`, add the constructor parameter `val defaultPauses: PauseProfile` and set the entries to:

```kotlin
ENGLISH("en", "English", "English", PauseProfile(200, 450)),
FRENCH("fr", "French", "Français", PauseProfile(250, 500)),
ARABIC("ar", "Arabic", "العربية", PauseProfile(250, 550)),
```

Replace the `narrationChunkChars` and `speakingSpeed` fields of `AppSettings` with:

```kotlin
    val defaultPhrasingChars: Int = NarrationTextChunker.TARGET_CHARS,
    /** Seeds new books; baked into audio through voice assignments. */
    val defaultVoicePace: Float = VoicePace.DEFAULT,
    /** Player time-stretch only; never affects generated audio. */
    val playbackSpeed: Float = PlaybackSpeed.DEFAULT,
    /** Missing key = built-in language default; null value = Automatic (model pauses). */
    val pauseDefaults: Map<String, PauseProfile?> =
        NarrationLanguage.entries.associate { it.code to it.defaultPauses },
```

Add this member to `AppSettings`:

```kotlin
    fun pausesFor(languageCode: String): PauseProfile? =
        if (pauseDefaults.containsKey(languageCode)) {
            pauseDefaults[languageCode]?.normalized()
        } else {
            NarrationLanguage.fromCode(languageCode)?.defaultPauses
        }
```

- [ ] **Step 5: Run the domain test and confirm it passes**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.domain.model.NarrationProfileTest'`
Expected: the test itself PASSES. If other files fail to compile, continue with Step 6.

- [ ] **Step 6: Mechanical call-site renames**

Apply the renames listed under **Files**. The ViewModel playback-speed functions become:

```kotlin
    fun cycleSpeed() {
        val current = uiState.value.settings.playbackSpeed
        val speeds = PlaybackSpeed.VALUES
        val index = speeds.indexOfFirst { kotlin.math.abs(it - current) < 0.01f }.coerceAtLeast(0)
        setPlaybackSpeed(speeds[(index + 1) % speeds.size])
    }

    fun setPlaybackSpeed(speed: Float) = launchOperation {
        val normalized = PlaybackSpeed.normalize(speed)
        services.settingsRepository.update { it.copy(playbackSpeed = normalized) }
        services.playbackGateway.setSpeed(normalized)
        null
    }
```

Rename every caller of `setSpeakingSpeed` to `setPlaybackSpeed`. To list them, run
`grep -rn "speakingSpeed\|narrationChunkChars\|setSpeakingSpeed" app/src`. When it prints nothing, the renames are done.

- [ ] **Step 7: Write the failing codec tests** (add them to `SettingsPreferencesCodecTest`, and update the existing round-trip test to the new field names)

```kotlin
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
```

Imports to add: `floatPreferencesKey`, `intPreferencesKey`, `org.junit.Assert.assertNull`, `com.whisperbook.app.domain.model.PauseProfile`.

- [ ] **Step 8: Run them and confirm they fail**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.data.repository.SettingsPreferencesCodecTest'`
Expected: FAIL. `defaultVoicePace` is 1.0 instead of 1.2, and the legacy keys are still present.

- [ ] **Step 9: Implement the codec**

In `SettingsPreferencesCodec`, keep the legacy keys `speakingSpeed` and `narrationChunkChars` for reading only, and add:

```kotlin
    private val defaultVoicePace = floatPreferencesKey("default_voice_pace")
    private val playbackSpeed = floatPreferencesKey("playback_speed")
    private val defaultPhrasingChars = intPreferencesKey("default_phrasing_chars")
    private fun pauseAutomaticKey(code: String) = booleanPreferencesKey("pause_automatic_$code")
    private fun clausePauseKey(code: String) = intPreferencesKey("pause_clause_ms_$code")
    private fun sentencePauseKey(code: String) = intPreferencesKey("pause_sentence_ms_$code")
```

In `decode`, replace the two old fields with:

```kotlin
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
                    PauseProfile(
                        clauseMs = preferences[clausePauseKey(code)] ?: language.defaultPauses.clauseMs,
                        sentenceMs = preferences[sentencePauseKey(code)] ?: language.defaultPauses.sentenceMs,
                    ).normalized()
                }
            },
```

In `write`, replace the two old lines with:

```kotlin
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
                val normalized = pauses.normalized()
                preferences[clausePauseKey(code)] = normalized.clauseMs
                preferences[sentencePauseKey(code)] = normalized.sentenceMs
            }
        }
```

Delete `normalizeSpeakingSpeed`, `MIN_SPEAKING_SPEED` and `MAX_SPEAKING_SPEED`. Update the existing tests `unsafe settings are normalized before persistence` and `non finite speaking speed falls back to the domain default` to use `playbackSpeed` (9f → 2f, NaN → 1f).

- [ ] **Step 10: Run the codec and domain tests, then the full unit suite**

Run: `./gradlew :app:testDebugUnitTest`
Expected: PASS.

- [ ] **Step 11: Commit**

```bash
git add -A app/src
git commit -m "add [settings]: split speaking speed into voice pace and playback speed, add pause defaults

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 2: Phrase splitter: Arabic punctuation, `pauseBoundaries`, `trailingPauseKind`

**Files:**
- Modify: `app/src/main/java/com/whisperbook/app/domain/NarrationPhraseSplitter.kt`
- Test: `app/src/test/java/com/whisperbook/app/domain/NarrationPhraseSplitterTest.kt`

**Interfaces:**
- Produces:
  - `enum class PauseKind { CLAUSE, SENTENCE }`
  - `data class PauseBoundary(val position: Int, val kind: PauseKind)`. `position` is the exclusive end of the punctuation run, including closers.
  - `NarrationPhraseSplitter.pauseBoundaries(text: String): List<PauseBoundary>`. Only punctuation-origin boundaries are returned, and only those strictly inside the text (`position < text.trimEnd().length`).
  - `NarrationPhraseSplitter.trailingPauseKind(text: String): PauseKind?`

- [ ] **Step 1: Write the failing tests**

```kotlin
    @Test
    fun `arabic comma semicolon and question mark are boundaries`() {
        val source = "قال الرجل، ثم صمت؛ هل تأتي؟ نعم سآتي."
        val kinds = NarrationPhraseSplitter.pauseBoundaries(source).map { source.substring(0, it.position).last() to it.kind }
        assertEquals(
            listOf('،' to PauseKind.CLAUSE, '؛' to PauseKind.CLAUSE, '؟' to PauseKind.SENTENCE),
            kinds,
        )
    }

    @Test
    fun `pause boundaries ignore abbreviations spaces and dashes`() {
        val source = "Mr. Smith arrived — slowly, then he left. Dr. Jones stayed"
        val boundaries = NarrationPhraseSplitter.pauseBoundaries(source)
        assertEquals(
            listOf(PauseKind.CLAUSE, PauseKind.SENTENCE),
            boundaries.map { it.kind },
        )
        assertEquals("Mr. Smith arrived — slowly,", source.substring(0, boundaries[0].position))
    }

    @Test
    fun `french exclamation inside guillemets followed by lowercase is a clause`() {
        val source = "« Viens ! » dit-il. Elle hésita."
        val boundaries = NarrationPhraseSplitter.pauseBoundaries(source)
        assertEquals(listOf(PauseKind.CLAUSE, PauseKind.SENTENCE), boundaries.map { it.kind })
        assertEquals("« Viens ! »", source.substring(0, boundaries[0].position))
    }

    @Test
    fun `the final punctuation is not an inner boundary but sets the trailing kind`() {
        assertEquals(emptyList<PauseBoundary>(), NarrationPhraseSplitter.pauseBoundaries("Hello there."))
        assertEquals(PauseKind.SENTENCE, NarrationPhraseSplitter.trailingPauseKind("Hello there.”"))
        assertEquals(PauseKind.SENTENCE, NarrationPhraseSplitter.trailingPauseKind("هل تأتي؟"))
        assertEquals(PauseKind.CLAUSE, NarrationPhraseSplitter.trailingPauseKind("and then,"))
        assertEquals(null, NarrationPhraseSplitter.trailingPauseKind("and then"))
    }
```

- [ ] **Step 2: Run them and confirm they fail**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.domain.NarrationPhraseSplitterTest'`
Expected: compilation FAILS (`PauseKind` unresolved).

- [ ] **Step 3: Implement**

At the top level of the file, add:

```kotlin
enum class PauseKind { CLAUSE, SENTENCE }

data class PauseBoundary(val position: Int, val kind: PauseKind)
```

Change the punctuation sets:

```kotlin
    private val TERMINATORS = setOf('.', '!', '?', '…', '؟')
    private val CLAUSE_PUNCTUATION = setOf(',', ';', ':', '،', '؛')
```

Change `Boundary` to `private data class Boundary(val position: Int, val strength: Int, val fromPunctuation: Boolean = false)`. In `scanBoundaries`, construct the punctuation branch with `Boundary(end, if (isSentence) SENTENCE else CLAUSE, fromPunctuation = true)`.

Add these public functions to `NarrationPhraseSplitter`:

```kotlin
    /** Punctuation pauses strictly inside [text]; spaces, dashes and the final mark are excluded. */
    fun pauseBoundaries(text: String): List<PauseBoundary> {
        val contentEnd = text.trimEnd().length
        return scanBoundaries(text)
            .filter { it.fromPunctuation && it.position < contentEnd }
            .map { PauseBoundary(it.position, if (it.strength == SENTENCE) PauseKind.SENTENCE else PauseKind.CLAUSE) }
    }

    /** Kind of the punctuation that ends [text], ignoring closing quotes and brackets. */
    fun trailingPauseKind(text: String): PauseKind? {
        var index = text.trimEnd().length - 1
        while (index >= 0 && (text[index] in CLOSERS || text[index] in INLINE_SPACES)) index -= 1
        val last = text.getOrNull(index) ?: return null
        return when (last) {
            in TERMINATORS -> PauseKind.SENTENCE
            in CLAUSE_PUNCTUATION -> PauseKind.CLAUSE
            else -> null
        }
    }
```

- [ ] **Step 4: Run the splitter tests and the chunker tests**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.domain.*'`
Expected: PASS, including all existing EN/FR cases.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/whisperbook/app/domain/NarrationPhraseSplitter.kt app/src/test/java/com/whisperbook/app/domain/NarrationPhraseSplitterTest.kt
git commit -m "add [preprocessing]: arabic punctuation and pause boundaries in the phrase splitter

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 3: `SynthesisRequest.pauses`, `SynthesisResult.phraseTimings`, cache key

**Files:**
- Modify: `app/src/main/java/com/whisperbook/app/domain/Ports.kt` (~lines 47–59)
- Modify: `app/src/main/java/com/whisperbook/app/engine/audio/AudioCacheKey.kt`
- Test: `app/src/test/java/com/whisperbook/app/engine/audio/AudioCacheKeyTest.kt`

> Task 1 creates `PauseProfile`. If this task runs in parallel with Task 1, create a temporary
> copy of `PauseProfile` exactly as shown in Task 1, Step 3, in the same file
> (`domain/model/NarrationProfile.kt`). Git merges the identical additions, or the merger keeps Task 1's file.

**Interfaces:**
- Produces:
  - `SynthesisRequest(..., pauses: PauseProfile? = null)`
  - `PhraseTiming(charStart: Int, charEnd: Int, startMs: Long, endMs: Long)` in `Ports.kt`
  - `SynthesisResult(pcm16, sampleRate, durationMs, phraseTimings: List<PhraseTiming> = emptyList())`
  - `AudioCacheKey.create(..., languageCode = "en", pauses: PauseProfile? = null)`

- [ ] **Step 1: Write the failing tests**

```kotlin
    @Test
    fun `automatic pauses keep the existing golden key`() {
        val request = SynthesisRequest(text = "Once upon a time…", voice = voice, speed = 0.9f, cacheKey = "unused", pauses = null)
        assertEquals(
            "18b5416e4242dba1b31fd662fd20b7f5982bc99dbb4d201fabb5295e47477428",
            AudioCacheKey.fromRequest(request, modelVersion = "kitten-0.8-int8", sampleRate = 24_000),
        )
    }

    @Test
    fun `explicit pauses participate in the key`() {
        fun key(pauses: PauseProfile?) =
            AudioCacheKey.create("hello", "bella", 0, "v1", 1f, 24_000, "en", pauses)
        val automatic = key(null)
        assertNotEquals(automatic, key(PauseProfile(200, 450)))
        assertNotEquals(key(PauseProfile(200, 450)), key(PauseProfile(250, 450)))
        assertNotEquals(key(PauseProfile(200, 450)), key(PauseProfile(200, 500)))
        assertEquals(key(PauseProfile(200, 450)), key(PauseProfile(200, 450)))
    }
```

- [ ] **Step 2: Run them and confirm they fail**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.engine.audio.AudioCacheKeyTest'`
Expected: compilation FAILS (no `pauses` parameter).

- [ ] **Step 3: Implement**

In `Ports.kt`:

```kotlin
data class SynthesisRequest(
    val text: String,
    val voice: VoiceDescriptor,
    val speed: Float,
    val cacheKey: String,
    val languageCode: String = "en",
    /** Null = Automatic: the engine synthesizes the text in one call with model-chosen pauses. */
    val pauses: PauseProfile? = null,
)

/** Where one phrase of [SynthesisRequest.text] sits in the returned audio (pauses excluded). */
data class PhraseTiming(val charStart: Int, val charEnd: Int, val startMs: Long, val endMs: Long)

data class SynthesisResult(
    val pcm16: ShortArray,
    val sampleRate: Int,
    val durationMs: Long,
    val phraseTimings: List<PhraseTiming> = emptyList(),
)
```

In `AudioCacheKey.create`, add the parameter `pauses: PauseProfile? = null`. After the language line, add:

```kotlin
        // Automatic pauses keep pre-pause keys byte-identical so existing audio stays valid.
        if (pauses != null) digest.updateField("pauses:${pauses.clauseMs}:${pauses.sentenceMs}")
```

In `fromRequest`, pass `pauses = request.pauses`. In `forPassage`'s inner `create` call, pass `pauses = request.pauses`.

- [ ] **Step 4: Run the audio and engine unit tests**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.engine.*'`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/whisperbook/app/domain/Ports.kt app/src/main/java/com/whisperbook/app/engine/audio/AudioCacheKey.kt app/src/test/java/com/whisperbook/app/engine/audio/AudioCacheKeyTest.kt
git commit -m "add [audio]: pause profile in synthesis requests and cache keys

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 4: Room 8 → 9, `Book` voice settings, repository writes with the lock, import seeding

**Files:**
- Modify: `app/src/main/java/com/whisperbook/app/data/local/db/Entities.kt` (`BookEntity`, ~lines 15–52)
- Modify: `app/src/main/java/com/whisperbook/app/data/local/db/WhisperBookDatabase.kt`. Set the version to 9, add `MIGRATION_8_9`, and register it in `create`.
- Modify: `app/src/main/java/com/whisperbook/app/data/local/db/Mappers.kt` (`toDomain` and `toEntity`, ~lines 22–71), and add `BookEntity.toNarrationProfile()`.
- Modify: `app/src/main/java/com/whisperbook/app/data/local/db/Daos.kt` (`BookDao`, near `confirmStoryReview`)
- Modify: `app/src/main/java/com/whisperbook/app/domain/model/Models.kt` (`Book`)
- Modify: `app/src/main/java/com/whisperbook/app/domain/Ports.kt` (`LibraryRepository`)
- Modify: `app/src/main/java/com/whisperbook/app/data/repository/RoomLibraryRepository.kt` (`importBook` ~line 71, plus the new method)
- Modify: `app/src/main/java/com/whisperbook/app/integration/WhisperbookViewModel.kt:472`. `importBook` passes the defaults from settings.
- Create: `app/schemas/com.whisperbook.app.data.local.db.WhisperBookDatabase/9.json`. Room generates it at build time, so commit the generated file.
- Test: `app/src/androidTest/java/com/whisperbook/app/data/local/db/WhisperBookDatabaseMigrationAndroidTest.kt`
- Test (new, JVM): `app/src/test/java/com/whisperbook/app/data/local/db/BookVoiceSettingsMapperTest.kt`

**Interfaces:**
- Consumes: `PauseProfile`, `NarrationProfile`, `VoicePace` and `AppSettings.pausesFor` (Task 1).
- Produces:
  - `Book.voicePace: Float = 1f`, `Book.phrasingChars: Int = 160`, `Book.pauses: PauseProfile? = null`, `val Book.narrationProfile: NarrationProfile`
  - `BookEntity.toNarrationProfile(): NarrationProfile`
  - `data class BookVoiceDefaults(val voicePace: Float = 1f, val phrasingChars: Int = 160, val pauses: PauseProfile? = null)` in `domain/model/NarrationProfile.kt`
  - `LibraryRepository.importBook(uri, narrationLanguageCode = "en", voiceDefaults: BookVoiceDefaults = BookVoiceDefaults())`
  - `LibraryRepository.updateBookVoiceSettings(bookId: String, voicePace: Float, phrasingChars: Int, pauses: PauseProfile?)`. It throws `IllegalStateException("Voice settings are fixed once voices are generated")` when `storyReviewConfirmed` is true.
  - `BookDao.updateVoiceSettings(bookId, voicePace, phrasingChars, clausePauseMs: Int?, sentencePauseMs: Int?): Int`

- [ ] **Step 1: Write the failing mapper test**

```kotlin
package com.whisperbook.app.data.local.db

import com.whisperbook.app.domain.model.PauseProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookVoiceSettingsMapperTest {
    private fun entity(clause: Int?, sentence: Int?) = BookEntity(
        id = "b", title = "T", author = null, format = "EPUB", sourceUri = null, privateSourcePath = null,
        sourceSha256 = null, coverPath = null, currentChapterId = null, currentPassageId = null,
        progressFraction = 0f, lastOpenedAtEpochMs = 0L, narrationLanguageCode = "fr",
        preferredNarratorVoiceId = "v", voicePace = 1.1f, phrasingChars = 240,
        clausePauseMs = clause, sentencePauseMs = sentence,
    )

    @Test
    fun `explicit pauses map to a profile`() {
        val profile = entity(250, 500).toNarrationProfile()
        assertEquals(PauseProfile(250, 500), profile.pauses)
        assertEquals(1.1f, profile.voicePace)
        assertEquals(240, profile.phrasingChars)
        assertEquals("fr", profile.languageCode)
    }

    @Test
    fun `a half-null pair is treated as automatic`() {
        assertNull(entity(250, null).toNarrationProfile().pauses)
        assertNull(entity(null, null).toNarrationProfile().pauses)
    }
}
```

- [ ] **Step 2: Run it and confirm it fails**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.data.local.db.BookVoiceSettingsMapperTest'`
Expected: compilation FAILS.

- [ ] **Step 3: Entity, migration and mapper**

Add to `BookEntity`, after `storyReviewConfirmed`:

```kotlin
    @ColumnInfo(name = "voice_pace", defaultValue = "1.0")
    val voicePace: Float = 1f,
    @ColumnInfo(name = "phrasing_chars", defaultValue = "160")
    val phrasingChars: Int = 160,
    @ColumnInfo(name = "clause_pause_ms", defaultValue = "NULL")
    val clausePauseMs: Int? = null,
    @ColumnInfo(name = "sentence_pause_ms", defaultValue = "NULL")
    val sentencePauseMs: Int? = null,
```

Add to `WhisperBookDatabase`. Set `version = 9`, add `MIGRATION_8_9` to `addMigrations(...)`, and add:

```kotlin
        val MIGRATION_8_9: Migration = object : Migration(8, 9) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // Existing books keep Automatic pauses (NULL): their audio and cache keys stay valid.
                database.execSQL("ALTER TABLE `books` ADD COLUMN `voice_pace` REAL NOT NULL DEFAULT 1.0")
                database.execSQL("ALTER TABLE `books` ADD COLUMN `phrasing_chars` INTEGER NOT NULL DEFAULT 160")
                database.execSQL("ALTER TABLE `books` ADD COLUMN `clause_pause_ms` INTEGER DEFAULT NULL")
                database.execSQL("ALTER TABLE `books` ADD COLUMN `sentence_pause_ms` INTEGER DEFAULT NULL")
            }
        }
```

Add to `Book` in `Models.kt`, after `storyReviewConfirmed`:

```kotlin
    val voicePace: Float = VoicePace.DEFAULT,
    val phrasingChars: Int = NarrationTextChunker.TARGET_CHARS,
    /** Null = Automatic pauses. */
    val pauses: PauseProfile? = null,
) {
    val narrationProfile: NarrationProfile
        get() = NarrationProfile(narrationLanguageCode, preferredNarratorVoiceId, voicePace, phrasingChars, pauses)
}
```

In `NarrationProfile.kt`, add:

```kotlin
data class BookVoiceDefaults(
    val voicePace: Float = VoicePace.DEFAULT,
    val phrasingChars: Int = 160,
    val pauses: PauseProfile? = null,
)

/** Clause and sentence columns are stored as a pair; anything but two values means Automatic. */
fun pausesFromColumns(clauseMs: Int?, sentenceMs: Int?): PauseProfile? =
    if (clauseMs != null && sentenceMs != null) PauseProfile(clauseMs, sentenceMs).normalized() else null
```

In `Mappers.kt`, `toDomain()` adds:
- `voicePace = VoicePace.snap(book.voicePace)`
- `phrasingChars = NarrationTextChunker.normalizeMaxChars(book.phrasingChars)`
- `pauses = pausesFromColumns(book.clausePauseMs, book.sentencePauseMs)`

`toEntity()` adds `voicePace = voicePace`, `phrasingChars = phrasingChars`, `clausePauseMs = pauses?.clauseMs`, `sentencePauseMs = pauses?.sentenceMs`. Also add:

```kotlin
fun BookEntity.toNarrationProfile(): NarrationProfile = NarrationProfile(
    languageCode = narrationLanguageCode,
    narratorVoiceId = preferredNarratorVoiceId,
    voicePace = VoicePace.snap(voicePace),
    phrasingChars = NarrationTextChunker.normalizeMaxChars(phrasingChars),
    pauses = pausesFromColumns(clausePauseMs, sentencePauseMs),
)
```

- [ ] **Step 4: Run the mapper test and confirm it passes**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.data.local.db.BookVoiceSettingsMapperTest'`
Expected: PASS.

- [ ] **Step 5: DAO, repository and import seeding**

Add to `BookDao`:

```kotlin
    @Query(
        """
        UPDATE books
        SET voice_pace = :voicePace,
            phrasing_chars = :phrasingChars,
            clause_pause_ms = :clausePauseMs,
            sentence_pause_ms = :sentencePauseMs
        WHERE id = :bookId AND story_review_confirmed = 0
        """,
    )
    suspend fun updateVoiceSettings(
        bookId: String,
        voicePace: Float,
        phrasingChars: Int,
        clausePauseMs: Int?,
        sentencePauseMs: Int?,
    ): Int
```

Add to `LibraryRepository` in `Ports.kt`. Change the `importBook` signature to add `voiceDefaults: BookVoiceDefaults = BookVoiceDefaults()`, and add:

```kotlin
    /** Fails with "Voice settings are fixed once voices are generated" after the story review. */
    suspend fun updateBookVoiceSettings(bookId: String, voicePace: Float, phrasingChars: Int, pauses: PauseProfile?)
```

Add to `RoomLibraryRepository`:

```kotlin
    override suspend fun updateBookVoiceSettings(
        bookId: String,
        voicePace: Float,
        phrasingChars: Int,
        pauses: PauseProfile?,
    ) {
        require(bookId.isNotBlank()) { "Book id must not be blank" }
        val normalized = pauses?.normalized()
        check(
            database.bookDao().updateVoiceSettings(
                bookId = bookId,
                voicePace = VoicePace.snap(voicePace),
                phrasingChars = NarrationTextChunker.normalizeMaxChars(phrasingChars),
                clausePauseMs = normalized?.clauseMs,
                sentencePauseMs = normalized?.sentenceMs,
            ) == 1,
        ) { "Voice settings are fixed once voices are generated" }
    }
```

In `importBook`, add the parameter and set these fields on the inserted `BookEntity`:
- `voicePace = VoicePace.snap(voiceDefaults.voicePace)`
- `phrasingChars = NarrationTextChunker.normalizeMaxChars(voiceDefaults.phrasingChars)`
- `clausePauseMs = voiceDefaults.pauses?.normalized()?.clauseMs`
- `sentencePauseMs = voiceDefaults.pauses?.normalized()?.sentenceMs`

Fix every other `LibraryRepository` implementation (fakes in tests and in `DemoLibrarySeeder` if it implements it). Find them with `grep -rn ": LibraryRepository" app/src`. A fake stores the values on its in-memory `Book`, and throws the same `IllegalStateException` when `storyReviewConfirmed` is true.

In `WhisperbookViewModel.importBook` (~line 472), pass:

```kotlin
            voiceDefaults = uiState.value.settings.let { settings ->
                BookVoiceDefaults(
                    voicePace = settings.defaultVoicePace,
                    phrasingChars = settings.defaultPhrasingChars,
                    pauses = settings.pausesFor(<the language code already passed to importBook>),
                )
            },
```

- [ ] **Step 6: Add the migration test** (follow the existing `MIGRATION_7_8` test in `WhisperBookDatabaseMigrationAndroidTest`, using the same helper and the same insert-at-version pattern)

```kotlin
    @Test
    fun migration8To9KeepsExistingBooksOnAutomaticPauses() {
        helper.createDatabase(TEST_DB, 8).use { db ->
            insertVersion8Book(db, id = "old") // copy the column list from the 7→8 test's insert, plus story_review_confirmed
        }
        helper.runMigrationsAndValidate(TEST_DB, 9, true, WhisperBookDatabase.MIGRATION_8_9).use { db ->
            db.query("SELECT voice_pace, phrasing_chars, clause_pause_ms, sentence_pause_ms FROM books WHERE id = 'old'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1.0f, c.getFloat(0))
                assertEquals(160, c.getInt(1))
                assertTrue(c.isNull(2))
                assertTrue(c.isNull(3))
            }
        }
    }
```

If the existing test file uses differently named helpers, follow its names. The assertions above are the requirement.

- [ ] **Step 7: Add a lock test to the repository tests**

Find the JVM or Robolectric test for `RoomLibraryRepository` with `grep -rln "RoomLibraryRepository" app/src/test app/src/androidTest`. Add the test where `confirmStoryReview` is already tested:

```kotlin
    @Test
    fun voiceSettingsAreRejectedAfterStoryReview() = runTest {
        val bookId = importTestBook()
        repository.updateBookVoiceSettings(bookId, 1.1f, 240, PauseProfile(300, 600))
        assertEquals(1.1f, repository.observeBook(bookId).first()!!.voicePace)
        forceStage(bookId, PreparationStage.AWAITING_STORY_REVIEW) // existing helper in that test
        repository.confirmStoryReview(bookId)

        val error = runCatching { repository.updateBookVoiceSettings(bookId, 0.8f, 80, null) }.exceptionOrNull()

        assertEquals("Voice settings are fixed once voices are generated", error?.message)
        assertEquals(1.1f, repository.observeBook(bookId).first()!!.voicePace)
    }
```

- [ ] **Step 8: Build (this generates `9.json`) and run the tests**

Run: `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:compileDebugAndroidTestKotlin`
Expected: PASS, and `app/schemas/.../9.json` exists. If `adb devices` lists a device, also run `./gradlew :app:connectedDebugAndroidTest --tests '*WhisperBookDatabaseMigrationAndroidTest*'`.

- [ ] **Step 9: Commit**

```bash
git add -A app/src app/schemas
git commit -m "add [library]: per-book voice pace, phrasing and pauses (schema 9)

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 5: `PhrasePauseTtsEngine`

**Files:**
- Create: `app/src/main/java/com/whisperbook/app/engine/tts/PhrasePauseTtsEngine.kt`
- Create: `app/src/main/java/com/whisperbook/app/engine/tts/PcmSilence.kt`
- Modify: `app/src/main/java/com/whisperbook/app/integration/WhisperbookAppContainer.kt:73-103`. Wrap `sharedTtsEngine` for the preview player and the two `ttsEngineFactory` sites, and keep `sharedTtsEngine.shutdown()` as it is.
- Modify: `app/src/main/java/com/whisperbook/app/engine/preparation/PreparationRuntime.kt:87` → `LocalTtsEngineFactory { PhrasePauseTtsEngine(SherpaKittenTtsEngine(context)) }`
- Test (new): `app/src/test/java/com/whisperbook/app/engine/tts/PhrasePauseTtsEngineTest.kt`
- Test (new): `app/src/test/java/com/whisperbook/app/engine/tts/PcmSilenceTest.kt`

**Interfaces:**
- Consumes: `PauseKind`, `PauseBoundary`, `NarrationPhraseSplitter.pauseBoundaries`/`trailingPauseKind` (Task 2), and `SynthesisRequest.pauses`, `SynthesisResult.phraseTimings`, `PhraseTiming` (Task 3).
- Produces:
  - `class PhrasePauseTtsEngine(delegate: LocalTtsEngine) : LocalTtsEngine`
  - `internal object PcmSilence { fun audibleRange(pcm: ShortArray, sampleRate: Int): IntRange?; fun zeros(ms: Long, sampleRate: Int): ShortArray }`
  - `internal fun planPhrases(text: String, pauses: PauseProfile): List<PlannedPhrase>` where `PlannedPhrase(charStart: Int, charEnd: Int, pauseAfter: PauseKind?)`

- [ ] **Step 1: Write the failing `PcmSilenceTest`**

```kotlin
package com.whisperbook.app.engine.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PcmSilenceTest {
    private val rate = 1_000 // 1 sample per ms keeps arithmetic readable

    @Test
    fun `audible range keeps a 20 ms margin around the loud windows`() {
        val pcm = ShortArray(300) { i -> if (i in 100 until 200) 8_000 else 0 }
        assertEquals(80 until 220, PcmSilence.audibleRange(pcm, rate))
    }

    @Test
    fun `margins are clamped to the buffer`() {
        val pcm = ShortArray(50) { 8_000 }
        assertEquals(0 until 50, PcmSilence.audibleRange(pcm, rate))
    }

    @Test
    fun `all silent audio has no audible range`() {
        assertNull(PcmSilence.audibleRange(ShortArray(400) { 20 }, rate))
    }

    @Test
    fun `zeros has the exact sample count`() {
        assertEquals(240, PcmSilence.zeros(10, 24_000).size)
    }
}
```

The threshold is −45 dBFS RMS: `32767 * 10^(-45/20) ≈ 184`. An amplitude of 20 is below it, and 8 000 is above it.

- [ ] **Step 2: Run it and confirm it fails, then implement `PcmSilence.kt`**

```kotlin
package com.whisperbook.app.engine.tts

import kotlin.math.sqrt

internal object PcmSilence {
    private const val WINDOW_MS = 10
    private const val MARGIN_MS = 20
    /** -45 dBFS of full-scale PCM16. */
    private const val THRESHOLD_RMS = 184.0

    fun audibleRange(pcm: ShortArray, sampleRate: Int): IntRange? {
        if (pcm.isEmpty()) return null
        val window = (sampleRate * WINDOW_MS / 1_000).coerceAtLeast(1)
        var first = -1
        var lastEnd = -1
        var start = 0
        while (start < pcm.size) {
            val end = minOf(start + window, pcm.size)
            var sum = 0.0
            for (i in start until end) sum += pcm[i].toDouble() * pcm[i]
            if (sqrt(sum / (end - start)) > THRESHOLD_RMS) {
                if (first < 0) first = start
                lastEnd = end
            }
            start = end
        }
        if (first < 0) return null
        val margin = sampleRate * MARGIN_MS / 1_000
        return (first - margin).coerceAtLeast(0) until (lastEnd + margin).coerceAtMost(pcm.size)
    }

    fun zeros(ms: Long, sampleRate: Int): ShortArray = ShortArray((ms * sampleRate / 1_000).toInt().coerceAtLeast(0))
}
```

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.engine.tts.PcmSilenceTest'`
Expected: PASS.

- [ ] **Step 3: Write the failing `PhrasePauseTtsEngineTest`**

The fake delegate returns, for every call, 30 ms of silence, then `text.length` ms of tone, then 30 ms of silence, at a 1 000 Hz sample rate, and records the texts it received.

```kotlin
package com.whisperbook.app.engine.tts

import com.whisperbook.app.domain.LocalTtsEngine
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.SynthesisResult
import com.whisperbook.app.domain.model.PauseProfile
import com.whisperbook.app.domain.model.VoiceDescriptor
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PhrasePauseTtsEngineTest {
    private class FakeEngine(private val silentTexts: Set<String> = emptySet(), private val failOn: String? = null) : LocalTtsEngine {
        val calls = mutableListOf<String>()
        var passthroughResult: SynthesisResult? = null
        override suspend fun warmUp() = Result.success(Unit)
        override suspend fun voices() = emptyList<VoiceDescriptor>()
        override fun close() = Unit
        override suspend fun synthesize(request: SynthesisRequest): Result<SynthesisResult> {
            calls += request.text
            if (request.text == failOn) return Result.failure(IllegalStateException("boom"))
            val tone = if (request.text in silentTexts) 0 else request.text.length
            val pcm = ShortArray(30) + ShortArray(tone) { 8_000 } + ShortArray(30)
            return Result.success(SynthesisResult(pcm, 1_000, pcm.size.toLong()).also { passthroughResult = it })
        }
    }

    private val voice = VoiceDescriptor(id = "v", displayName = "V", speakerIndex = 0)
    /** Trimmed length of a fake phrase: 20 ms margins + tone rounded up to the 10 ms RMS window. */
    private fun voiced(text: String) = 40 + ((text.length + 9) / 10) * 10
    private fun request(text: String, pauses: PauseProfile?, speed: Float = 1f) =
        SynthesisRequest(text = text, voice = voice, speed = speed, cacheKey = "k", pauses = pauses)

    @Test
    fun `automatic pauses pass the request straight through`() = runTest {
        val fake = FakeEngine()
        val result = PhrasePauseTtsEngine(fake).synthesize(request("Hello there, my friend.", null)).getOrThrow()
        assertEquals(listOf("Hello there, my friend."), fake.calls)
        assertSame(fake.passthroughResult, result)
    }

    @Test
    fun `inserts clause and sentence silence scaled by pace and pads the chunk end`() = runTest {
        val fake = FakeEngine()
        val text = "The night was cold, and the wind howled. She waited by the door."
        val result = PhrasePauseTtsEngine(fake)
            .synthesize(request(text, PauseProfile(clauseMs = 200, sentenceMs = 400), speed = 2f))
            .getOrThrow()

        assertEquals(
            listOf("The night was cold,", "and the wind howled.", "She waited by the door."),
            fake.calls,
        )
        // each phrase: 20 ms margin + tone rounded up to the 10 ms window + 20 ms margin;
        // pauses: 100 (clause/2) + 200 (sentence/2); end pad 200
        val expected = fake.calls.sumOf { voiced(it) } + 100 + 200 + 200
        assertEquals(expected, result.pcm16.size)
        assertEquals(expected.toLong(), result.durationMs)
    }

    @Test
    fun `tiny phrases merge with the next phrase`() = runTest {
        val fake = FakeEngine()
        PhrasePauseTtsEngine(fake).synthesize(request("Yes, he said it again and again.", PauseProfile(200, 400))).getOrThrow()
        assertEquals(listOf("Yes, he said it again and again."), fake.calls)
    }

    @Test
    fun `zero clause pause splits only at sentences`() = runTest {
        val fake = FakeEngine()
        PhrasePauseTtsEngine(fake).synthesize(
            request("The night was cold, and the wind howled. She waited by the door.", PauseProfile(0, 400)),
        ).getOrThrow()
        assertEquals(listOf("The night was cold, and the wind howled.", "She waited by the door."), fake.calls)
    }

    @Test
    fun `an all-silent phrase is dropped with no extra pause`() = runTest {
        val fake = FakeEngine(silentTexts = setOf("……… ……… ………."))
        val text = "The night was very cold indeed. ……… ……… ………. She waited by the door."
        val result = PhrasePauseTtsEngine(fake).synthesize(request(text, PauseProfile(200, 400))).getOrThrow()
        assertEquals(listOf("The night was very cold indeed.", "……… ……… ……….", "She waited by the door."), fake.calls)
        val voicedCalls = fake.calls.filter { it != "……… ……… ………." }
        assertEquals(voicedCalls.sumOf { voiced(it) } + 400 + 400, result.pcm16.size)
    }

    @Test
    fun `phrase timings are monotonic and point into the text`() = runTest {
        val text = "The night was cold, and the wind howled. She waited by the door."
        val result = PhrasePauseTtsEngine(FakeEngine()).synthesize(request(text, PauseProfile(200, 400))).getOrThrow()
        assertEquals(3, result.phraseTimings.size)
        result.phraseTimings.zipWithNext().forEach { (a, b) ->
            assertTrue(a.endMs <= b.startMs)
            assertTrue(a.charEnd <= b.charStart)
        }
        assertEquals("She waited by the door.", text.substring(result.phraseTimings[2].charStart, result.phraseTimings[2].charEnd))
    }

    @Test
    fun `a failing phrase fails the chunk`() = runTest {
        val fake = FakeEngine(failOn = "and the wind howled.")
        val result = PhrasePauseTtsEngine(fake)
            .synthesize(request("The night was cold, and the wind howled. She waited by the door.", PauseProfile(200, 400)))
        assertTrue(result.isFailure)
    }
}
```

- [ ] **Step 4: Run it and confirm it fails**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.engine.tts.PhrasePauseTtsEngineTest'`
Expected: compilation FAILS (`PhrasePauseTtsEngine` unresolved).

- [ ] **Step 5: Implement `PhrasePauseTtsEngine.kt`**

```kotlin
package com.whisperbook.app.engine.tts

import com.whisperbook.app.diagnostics.BetaDiagnostics
import com.whisperbook.app.domain.LocalTtsEngine
import com.whisperbook.app.domain.NarrationPhraseSplitter
import com.whisperbook.app.domain.PauseKind
import com.whisperbook.app.domain.PhraseTiming
import com.whisperbook.app.domain.SynthesisRequest
import com.whisperbook.app.domain.SynthesisResult
import com.whisperbook.app.domain.model.PauseProfile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToLong

internal data class PlannedPhrase(val charStart: Int, val charEnd: Int, val pauseAfter: PauseKind?)

private const val MIN_PHRASE_WORDS = 3
private const val MIN_PHRASE_CHARS = 12

/** Cuts [text] at punctuation pauses, merging phrases too short to keep natural intonation. */
internal fun planPhrases(text: String, pauses: PauseProfile): List<PlannedPhrase> {
    val boundaries = NarrationPhraseSplitter.pauseBoundaries(text)
        .filter { it.kind == PauseKind.SENTENCE || pauses.clauseMs > 0 }
    val raw = mutableListOf<PlannedPhrase>()
    var start = 0
    boundaries.forEach { boundary ->
        raw += PlannedPhrase(start, boundary.position, boundary.kind)
        start = boundary.position
    }
    raw += PlannedPhrase(start, text.length, null)

    fun PlannedPhrase.slice() = text.substring(charStart, charEnd).trim()
    fun PlannedPhrase.isTiny() = slice().let { it.length < MIN_PHRASE_CHARS || it.split(Regex("\\s+")).size < MIN_PHRASE_WORDS }

    val merged = mutableListOf<PlannedPhrase>()
    var pending: PlannedPhrase? = null
    raw.forEach { phrase ->
        val current = pending?.let { PlannedPhrase(it.charStart, phrase.charEnd, phrase.pauseAfter) } ?: phrase
        pending = if (current.isTiny() && current.pauseAfter != null) current else null
        if (pending == null) merged += current
    }
    pending?.let { merged += it }
    if (merged.size > 1 && merged.last().isTiny()) {
        val tail = merged.removeAt(merged.lastIndex)
        val previous = merged.removeAt(merged.lastIndex)
        merged += PlannedPhrase(previous.charStart, tail.charEnd, tail.pauseAfter)
    }
    return merged.filter { it.slice().isNotEmpty() }
}

/**
 * Inserts listener-chosen pauses at punctuation by synthesizing each phrase separately.
 * Automatic requests ([SynthesisRequest.pauses] == null) are passed through untouched.
 */
class PhrasePauseTtsEngine(private val delegate: LocalTtsEngine) : LocalTtsEngine {
    override suspend fun warmUp() = delegate.warmUp()
    override suspend fun voices() = delegate.voices()
    override fun close() = delegate.close()

    override suspend fun synthesize(request: SynthesisRequest): Result<SynthesisResult> {
        val pauses = request.pauses?.normalized() ?: return delegate.synthesize(request)
        return try {
            Result.success(synthesizeWithPauses(request, pauses))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    private suspend fun synthesizeWithPauses(request: SynthesisRequest, pauses: PauseProfile): SynthesisResult {
        val phrases = planPhrases(request.text, pauses)
        var sampleRate = -1
        val parts = mutableListOf<ShortArray>()
        val timings = mutableListOf<PhraseTiming>()
        var samples = 0L
        fun pauseMs(kind: PauseKind?): Long = when (kind) {
            PauseKind.CLAUSE -> pauses.clauseMs
            PauseKind.SENTENCE -> pauses.sentenceMs
            null -> 0
        }.let { (it / request.speed).roundToLong() }

        phrases.forEachIndexed { index, phrase ->
            val text = request.text.substring(phrase.charStart, phrase.charEnd).trim()
            val result = delegate.synthesize(request.copy(text = text, pauses = null)).getOrThrow()
            if (sampleRate < 0) sampleRate = result.sampleRate
            check(result.sampleRate == sampleRate) { "Phrase sample rates differ" }
            val range = PcmSilence.audibleRange(result.pcm16, sampleRate) ?: return@forEachIndexed
            val voiced = result.pcm16.copyOfRange(range.first, range.last + 1)
            val startMs = samples * 1_000 / sampleRate
            parts += voiced
            samples += voiced.size
            val trimmedStart = phrase.charStart + request.text.substring(phrase.charStart, phrase.charEnd).indexOf(text)
            timings += PhraseTiming(trimmedStart, trimmedStart + text.length, startMs, samples * 1_000 / sampleRate)
            val after = if (index == phrases.lastIndex) {
                NarrationPhraseSplitter.trailingPauseKind(request.text)
            } else {
                phrase.pauseAfter
            }
            val silence = PcmSilence.zeros(pauseMs(after), sampleRate)
            parts += silence
            samples += silence.size
        }
        check(sampleRate > 0) { "No phrase produced audio" }
        val pcm = ShortArray(samples.toInt())
        var offset = 0
        parts.forEach { part -> part.copyInto(pcm, offset); offset += part.size }
        BetaDiagnostics.performance(
            "phrase_pause_chunk",
            mapOf("pause_mode" to "explicit", "phrase_count" to phrases.size, "audio_ms" to samples * 1_000 / sampleRate),
        )
        return SynthesisResult(pcm, sampleRate, samples * 1_000 / sampleRate, timings)
    }
}
```

> With a 1 000 Hz test rate, ms and samples are identical, which keeps the test arithmetic exact.
> **Note on the all-silent test:** the silent phrase is dropped by `return@forEachIndexed` before any
> pause is appended, so no pause is added for it. The phrase before it still gets its own pause.
> `BetaDiagnostics.performance(name, Map<String, Any>)` already exists. If its signature differs,
> adapt the call and keep the three keys. If `BetaDiagnostics` can't run in JVM tests (Android
> `Log`), wrap the call in `runCatching { }`.

- [ ] **Step 6: Run the tests and fix any arithmetic mismatch**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.engine.tts.*'`
Expected: PASS. If an expected length is off by the merge rule, change the **implementation** so it follows the spec rule (fewer than 3 words or fewer than 12 characters joins the next phrase). Don't loosen the test.

- [ ] **Step 7: Wire the engine in**

In `WhisperbookAppContainer`, after `sharedTtsEngine`:

```kotlin
    /** Every synthesis path sees the same pause behaviour; shutdown still targets the shared engine. */
    private val narrationTtsEngine = PhrasePauseTtsEngine(sharedTtsEngine)
```

Replace `ttsEngine = sharedTtsEngine` (preview player) and `LocalTtsEngineFactory { sharedTtsEngine }` / `{ sharedTtsEngine }` with `narrationTtsEngine`. In `PreparationRuntime.kt:87`, use `LocalTtsEngineFactory { PhrasePauseTtsEngine(SherpaKittenTtsEngine(context)) }`.

Also run `grep -rn "ProcessScopedLocalTtsEngine\|SherpaKittenTtsEngine(" app/src/main` and confirm that every production engine construction is either wrapped or is the shutdown target.

- [ ] **Step 8: Run all unit tests and build**

Run: `./gradlew :app:testDebugUnitTest :app:assembleDebug`
Expected: PASS.

- [ ] **Step 9: Commit**

```bash
git add -A app/src
git commit -m "add [tts]: phrase-level synthesis with listener-chosen punctuation pauses

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 6: The profile flows through the planner, worker, playback queue and read-along

**Files:**
- Modify: `app/src/main/java/com/whisperbook/app/engine/audio/NarrationSynthesisPlanner.kt`
- Modify: `app/src/main/java/com/whisperbook/app/engine/preparation/PreparationWorker.kt`:
  - ASSIGNING_VOICES speed, ~line 1167
  - the opening-chunk `maxChars`, ~line 844
  - `synthesisTasks`, ~lines 1176–1220
- Modify: `app/src/main/java/com/whisperbook/app/integration/LocalPlaybackQueueSource.kt:150-160`
- Modify: `app/src/main/java/com/whisperbook/app/ui/screens/WhisperbookUiState.kt:626-776` (chunk-size sync and projections)
- Modify: `app/src/main/java/com/whisperbook/app/integration/WhisperbookViewModel.kt`:
  - regeneration speed, ~line 1021
  - `setNarrationChunkSize` (remove the queue invalidation)
- Test: `app/src/test/java/com/whisperbook/app/engine/audio/NarrationSynthesisPlannerTest.kt`
- Test: the worker JVM tests (`grep -rln "ASSIGNING_VOICES" app/src/test`) and `WhisperbookAppStateTest`

**Interfaces:**
- Consumes: `NarrationProfile`, `Book.narrationProfile`, `BookEntity.toNarrationProfile()` (Tasks 1 and 4), and `SynthesisRequest.pauses` (Task 3).
- Produces: `NarrationSynthesisPlanner.plan(passageId, text, voice, speed, profile: NarrationProfile, modelVersion, sampleRate): List<NarrationSynthesisUnit>`

- [ ] **Step 1: Write the failing planner test**

```kotlin
    @Test
    fun `plan uses the profile phrasing language and pauses`() {
        val profile = NarrationProfile("fr", "v", voicePace = 1.1f, phrasingChars = 80, pauses = PauseProfile(250, 500))
        val text = List(6) { "Une phrase assez longue pour forcer un découpage, numéro $it." }.joinToString(" ")

        val units = NarrationSynthesisPlanner.plan(
            passageId = "p", text = text, voice = voice, speed = 1.1f,
            profile = profile, modelVersion = "m", sampleRate = 24_000,
        )

        assertTrue(units.size > 1)
        assertTrue(units.all { it.request.pauses == PauseProfile(250, 500) && it.request.languageCode == "fr" && it.request.speed == 1.1f })
        val automatic = NarrationSynthesisPlanner.plan("p", text, voice, 1.1f, profile.copy(pauses = null), "m", 24_000)
        assertNotEquals(units.first().request.cacheKey, automatic.first().request.cacheKey)
    }
```

Update the existing tests in that file to the new signature. Build a profile with `NarrationProfile("en", null, 1f, <their maxChars or 160>, null)`.

- [ ] **Step 2: Run it and confirm it fails**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.engine.audio.NarrationSynthesisPlannerTest'`
Expected: compilation FAILS.

- [ ] **Step 3: Implement the planner**

```kotlin
    fun plan(
        passageId: String,
        text: String,
        voice: VoiceDescriptor,
        speed: Float,
        profile: NarrationProfile,
        modelVersion: String,
        sampleRate: Int,
    ): List<NarrationSynthesisUnit> = NarrationTextChunker.chunks(passageId, text, profile.phrasingChars).map { chunk ->
        // The chunk text stays untouched for read-along; only the spoken copy is cleaned.
        val provisional = SynthesisRequest(
            text = SpokenTextCleaner.clean(chunk.text),
            voice = voice,
            speed = speed,
            cacheKey = "pending",
            languageCode = profile.languageCode,
            pauses = profile.pauses,
        )
        NarrationSynthesisUnit(
            passageId = chunk.id,
            request = provisional.copy(
                cacheKey = AudioCacheKey.forPassage(chunk.id, provisional, modelVersion, sampleRate),
            ),
        )
    }
```

- [ ] **Step 4: Update the call sites**

- **Worker `synthesisTasks`**: replace the `languageCode` and `maxChars` parameters with `profile: NarrationProfile`. Check `voice.supportsLanguage(profile.languageCode)` and call `plan(..., speed = assignment.speed, profile = profile, ...)`. At the opening-chunk call site (~line 839), pass `profile = requireBook(bookId).toNarrationProfile()` and drop `settings.narrationChunkChars`.
- **Worker ASSIGNING_VOICES (~line 1167)**: `speed = existing?.speed ?: requireBook(bookId).toNarrationProfile().voicePace`. Read the profile once before the loop.
- **`LocalPlaybackQueueSource` (~line 150)**: `plan(..., speed = resolvedVoice.assignment.speed, profile = book.narrationProfile, ...)`. Remove `settingsFlow.first()` if it's now unused there.
- **`WhisperbookUiState`**: replace every `snapshot.settings.defaultPhrasingChars` used for chunking or sync (the `synchronizedPassageChunkChars`/`synchronizedStoryChunkChars` comparisons and the three `maxChars =` arguments) with `snapshot.selectedBook?.phrasingChars ?: NarrationTextChunker.TARGET_CHARS`.
- **ViewModel regeneration (~line 1021)**: `val speed = book.voicePace`.
- **ViewModel `setNarrationChunkSize`**: keep it as "set the default phrasing". It writes `defaultPhrasingChars` only, and the `pause()`/`invalidateQueuedChapters` block is deleted.

- [ ] **Step 5: Add worker and app-state tests**

In the worker JVM test that covers ASSIGNING_VOICES:

```kotlin
    @Test
    fun `new voice assignments use the book voice pace not the settings default`() = runTest {
        // Arrange with the existing fixture: a book at ASSIGNING_VOICES with voice_pace = 1.2 and settings.defaultVoicePace = 0.8
        // Act: run the ASSIGNING_VOICES stage
        // Assert:
        assertTrue(database.voiceAssignmentDao().getForBook(bookId).all { it.speed == 1.2f })
    }
```

Use the fixture builders that already exist in that test file. The assertion is the requirement. In `WhisperbookAppStateTest`, add a test showing that a book with `phrasingChars = 80` produces more playback passages than the same book with 240.

- [ ] **Step 6: Run the tests and build**

Run: `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:compileDebugAndroidTestKotlin`
Expected: PASS. Fix the androidTest call sites of `plan(...)` and `synthesisTasks` that the compile step flags.

- [ ] **Step 7: Commit**

```bash
git add -A app/src
git commit -m "update [narration]: synthesis, queue and read-along read the book's narration profile

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 7: ViewModel and app-state actions (voice settings, language re-seed, defaults, previews)

**Files:**
- Modify: `app/src/main/java/com/whisperbook/app/integration/flux/WhisperbookAction.kt`
- Modify: `app/src/main/java/com/whisperbook/app/integration/WhisperbookViewModel.kt` (the dispatch `when` ~line 384 onward; previews ~lines 820–870)
- Modify: `app/src/main/java/com/whisperbook/app/ui/screens/WhisperbookUiState.kt`:
  - `WhisperbookUiActions`, ~lines 34–96
  - `chooseNarrationSetupLanguage`, ~line 818
  - new state fields
- Modify: `app/src/main/java/com/whisperbook/app/domain/Ports.kt` (`VoicePreviewPlayer.play`) and `engine/audio/LocalVoicePreviewPlayer.kt`
- Test: `app/src/test/java/com/whisperbook/app/integration/WhisperbookViewModelTest.kt`, `app/src/test/java/com/whisperbook/app/ui/screens/WhisperbookAppStateTest.kt`

**Interfaces:**
- Consumes: `LibraryRepository.updateBookVoiceSettings`, `Book.voicePace/phrasingChars/pauses`, `AppSettings.pausesFor`, `VoicePace`, `PlaybackSpeed`.
- Produces (used by Tasks 8 and 9):
  - Flux actions:
    - `SetBookVoicePace(pace: Float)`
    - `SetBookPhrasing(chars: Int)`
    - `SetBookPauses(pauses: PauseProfile?)`
    - `ResetBookPauses`
    - `ReseedBookPausesForLanguage(previousCode: String, nextCode: String)`
    - `SetDefaultVoicePace(pace: Float)`
    - `SetDefaultPhrasing(chars: Int)`
    - `SetPauseDefault(languageCode: String, pauses: PauseProfile?)`
    - `SetPlaybackSpeed(speed: Float)`
  - `WhisperbookUiActions` methods with the same names in lowerCamelCase.
  - `WhisperbookAppState` read-only state:
    - `bookVoicePace: Float`
    - `bookPhrasingChars: Int`
    - `bookPauses: PauseProfile?`
    - `bookVoiceSettingsLocked: Boolean` (= `selectedBook?.storyReviewConfirmed == true`)
    - `bookPauseDefaults: PauseProfile?` (= `settings.pausesFor(narrationSetupLanguageCode)`)
    - `defaultVoicePace`, `defaultPhrasingChars`, `playbackSpeed`, `pauseDefaults: Map<String, PauseProfile?>`
  - `VoicePreviewPlayer.play(text, voice, speed, languageCode = "en", pauses: PauseProfile? = null)`

- [ ] **Step 1: Write the failing ViewModel tests** (follow the fixture style already used in `WhisperbookViewModelTest`, using its fake services and its `advanceUntilIdle()` usage)

```kotlin
    @Test
    fun `player speed changes playback speed only`() = runTest {
        val vm = viewModelWithBook(storyReviewConfirmed = true)
        vm.cycleSpeed(); advanceUntilIdle()
        assertEquals(1.25f, fakeSettings.current.playbackSpeed)
        assertEquals(1.0f, fakeSettings.current.defaultVoicePace)
        assertEquals(1.25f, fakeGateway.lastSpeed)
    }

    @Test
    fun `voice settings write through before the story review`() = runTest {
        val vm = viewModelWithBook(storyReviewConfirmed = false)
        vm.setBookVoicePace(1.1f); vm.setBookPhrasing(240); vm.setBookPauses(PauseProfile(300, 600)); advanceUntilIdle()
        val book = fakeLibrary.book(BOOK_ID)
        assertEquals(1.1f, book.voicePace); assertEquals(240, book.phrasingChars); assertEquals(PauseProfile(300, 600), book.pauses)
    }

    @Test
    fun `voice settings are rejected after the story review`() = runTest {
        val vm = viewModelWithBook(storyReviewConfirmed = true, voicePace = 1.0f)
        vm.setBookVoicePace(1.2f); advanceUntilIdle()
        assertEquals(1.0f, fakeLibrary.book(BOOK_ID).voicePace)
        assertEquals("Voice settings are fixed once voices are generated", vm.uiState.value.importError ?: vm.uiState.value.statusMessage)
    }

    @Test
    fun `language change reseeds pauses only when they are still the previous defaults`() = runTest {
        val vm = viewModelWithBook(storyReviewConfirmed = false, pauses = PauseProfile(200, 450))
        vm.reseedBookPausesForLanguage("en", "fr"); advanceUntilIdle()
        assertEquals(PauseProfile(250, 500), fakeLibrary.book(BOOK_ID).pauses)

        vm.setBookPauses(PauseProfile(350, 700)); advanceUntilIdle()
        vm.reseedBookPausesForLanguage("fr", "ar"); advanceUntilIdle()
        assertEquals(PauseProfile(350, 700), fakeLibrary.book(BOOK_ID).pauses)
    }

    @Test
    fun `previews use the book pace and pauses`() = runTest {
        val vm = viewModelWithBook(storyReviewConfirmed = false, voicePace = 0.9f, pauses = PauseProfile(250, 500))
        vm.previewNarrationSetupVoice(VOICE_ID, "en"); advanceUntilIdle()
        assertEquals(0.9f, fakePreviewPlayer.lastSpeed)
        assertEquals(PauseProfile(250, 500), fakePreviewPlayer.lastPauses)
    }
```

If a helper (`viewModelWithBook`, `fakeLibrary.book`, `fakePreviewPlayer.lastPauses`) doesn't exist, add it to the test file's existing fakes. Which field surfaces the error message (`importError` or `statusMessage`) depends on how `launchOperation` reports failures; read `launchOperation` and assert on the field it actually uses.

- [ ] **Step 2: Run them and confirm they fail**

Run: `./gradlew :app:testDebugUnitTest --tests 'com.whisperbook.app.integration.WhisperbookViewModelTest'`
Expected: compilation FAILS.

- [ ] **Step 3: Implement the ViewModel**

Add the flux actions to `WhisperbookAction.kt` as `data class` / `data object` entries next to `CycleSpeed`, and dispatch each one in the ViewModel's `when`. Add the ViewModel functions:

```kotlin
    private fun updateSelectedBookVoiceSettings(
        transform: (Book) -> Triple<Float, Int, PauseProfile?>,
    ) = launchOperation("Saving voice settings", "book_voice_settings") {
        val bookId = currentStoreState.selectedBookId ?: error("Open a book first")
        val book = books.value.firstOrNull { it.id == bookId } ?: error("Open a book first")
        check(!book.storyReviewConfirmed) { "Voice settings are fixed once voices are generated" }
        val (pace, phrasing, pauses) = transform(book)
        services.libraryRepository.updateBookVoiceSettings(bookId, pace, phrasing, pauses)
        null
    }

    fun setBookVoicePace(pace: Float) = updateSelectedBookVoiceSettings { Triple(pace, it.phrasingChars, it.pauses) }
    fun setBookPhrasing(chars: Int) = updateSelectedBookVoiceSettings { Triple(it.voicePace, chars, it.pauses) }
    fun setBookPauses(pauses: PauseProfile?) = updateSelectedBookVoiceSettings { Triple(it.voicePace, it.phrasingChars, pauses) }
    fun resetBookPauses(languageCode: String) = updateSelectedBookVoiceSettings {
        Triple(it.voicePace, it.phrasingChars, uiState.value.settings.pausesFor(languageCode))
    }
    fun reseedBookPausesForLanguage(previousCode: String, nextCode: String) = updateSelectedBookVoiceSettings { book ->
        val settings = uiState.value.settings
        val pauses = if (book.pauses == settings.pausesFor(previousCode)) settings.pausesFor(nextCode) else book.pauses
        Triple(book.voicePace, book.phrasingChars, pauses)
    }

    fun setDefaultVoicePace(pace: Float) = launchOperation {
        services.settingsRepository.update { it.copy(defaultVoicePace = VoicePace.snap(pace)) }; null
    }
    fun setDefaultPhrasing(chars: Int) = launchOperation {
        services.settingsRepository.update { it.copy(defaultPhrasingChars = NarrationTextChunker.normalizeMaxChars(chars)) }; null
    }
    fun setPauseDefault(languageCode: String, pauses: PauseProfile?) = launchOperation {
        services.settingsRepository.update { it.copy(pauseDefaults = it.pauseDefaults + (languageCode to pauses?.normalized())) }; null
    }
```

`setDefaultPhrasing` replaces the old `setNarrationChunkSize`/`cycleNarrationChunkSize`. Remove those functions together with the `CycleNarrationChunkSize` action, and update their callers. `setPlaybackSpeed` already exists from Task 1.

**Previews**: in both `previewVoice` overloads (~lines 820–870), use the selected book's `voicePace` (falling back to `settings.defaultVoicePace` when no book is open) and its `pauses`, and pass `pauses` to `voicePreviewPlayer.play`. In `LocalVoicePreviewPlayer.play`, add `pauses: PauseProfile? = null`, read the preview cache only when `pauses == null`, and set `pauses = pauses` on the `SynthesisRequest`. Update the `VoicePreviewPlayer` interface and every fake (`grep -rn ": VoicePreviewPlayer" app/src`).

- [ ] **Step 4: Implement the app state**

In `WhisperbookUiActions`, add a default method per action (`fun setBookVoicePace(pace: Float) = dispatch(WhisperbookAction.SetBookVoicePace(pace))`, and so on). In `WhisperbookAppState`:
- Add `var` state for each read-only field listed above. Set them in the same snapshot-sync function where `narrationSetupLanguageCode = selectedBook.narrationLanguageCode` is set (~line 512) and where the settings fields are set (~line 687).
- Add forwarding functions (`fun setBookVoicePace(pace: Float) { productionActions?.setBookVoicePace(pace) }`, and so on).
- Change `chooseNarrationSetupLanguage` (~line 818) to:

```kotlin
    fun chooseNarrationSetupLanguage(languageCode: String) {
        val previous = narrationSetupLanguageCode
        narrationSetupLanguageCode = languageCode
        // existing narrator-reset logic stays here unchanged
        if (previous != languageCode) productionActions?.reseedBookPausesForLanguage(previous, languageCode)
    }
```

Add a `WhisperbookAppStateTest` case: after a snapshot with a book that has `storyReviewConfirmed = true`, `bookVoiceSettingsLocked` is true; with `false`, it is false.

- [ ] **Step 5: Run the tests**

Run: `./gradlew :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add -A app/src
git commit -m "add [integration]: per-book voice settings actions, pause re-seed and profile-aware previews

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 8: `VoiceConfigPanel`, Narration Setup, Story Preview sheet, Book Details

**Files:**
- Create: `app/src/main/java/com/whisperbook/app/ui/screens/VoiceConfigPanel.kt`, which contains `VoiceConfigPanel`, `VoiceConfigSheet` and `voiceConfigSummary()`.
- Modify: `app/src/main/java/com/whisperbook/app/ui/screens/NarrationSetupScreen.kt`. Replace the Narrator panel (~lines 116–148) with `VoiceConfigPanel`.
- Modify: `app/src/main/java/com/whisperbook/app/ui/screens/StoryPreviewScreen.kt`. Add the summary row and sheet above `generate-voices` (~line 155), and add the new parameters.
- Modify: the `StoryPreviewScreen` call site in `ui/navigation/WhisperbookNavHost.kt`, which passes the new parameters from `appState`.
- Modify: `app/src/main/java/com/whisperbook/app/ui/screens/BookDetailsScreen.kt`. Add a locked `VoiceConfigPanel` when `appState.bookVoiceSettingsLocked`.
- Test (new): `app/src/androidTest/java/com/whisperbook/app/ui/VoiceConfigPanelTest.kt`
- Test: `app/src/androidTest/java/com/whisperbook/app/ui/StoryPreviewScreenTest.kt`
- Test (new, JVM): `app/src/test/java/com/whisperbook/app/ui/screens/VoiceConfigSummaryTest.kt`

**Interfaces:**
- Consumes: the `WhisperbookAppState` fields and functions from Task 7, `VoicePace.VALUES`, `PauseProfile` ranges, and the existing `VoicePickerSheet`, `GoldenSettingsRow`, `ParchmentPanel`, `StorySlider`, `PapercraftButton`, `SectionHeading`, `CompactDivider`.
- Produces:

```kotlin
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
)

internal fun voiceConfigSummary(narratorName: String, voicePace: Float, phrasingChars: Int, pauses: PauseProfile?, languageDefaults: PauseProfile?, languageName: String): String
// e.g. "Clara · 1.0× · Natural · French pauses" | "… · Custom pauses" | "… · Automatic pauses"
```

- [ ] **Step 1: Write the failing summary test**

```kotlin
class VoiceConfigSummaryTest {
    @Test
    fun `summary names pace phrasing and pause source`() {
        val fr = PauseProfile(250, 500)
        assertEquals("Clara · 1.0× · Natural · French pauses", voiceConfigSummary("Clara", 1.0f, 160, fr, fr, "French"))
        assertEquals("Clara · 1.2× · Long · Custom pauses", voiceConfigSummary("Clara", 1.2f, 240, PauseProfile(300, 600), fr, "French"))
        assertEquals("Clara · 0.8× · Short · Automatic pauses", voiceConfigSummary("Clara", 0.8f, 80, null, fr, "French"))
    }
}
```

Run: `./gradlew :app:testDebugUnitTest --tests '*VoiceConfigSummaryTest'`. It should FAIL. Then implement:

```kotlin
internal fun phrasingLabel(chars: Int): String = when {
    chars < 160 -> "Short"
    chars == 160 -> "Natural"
    else -> "Long"
}

internal fun voiceConfigSummary(
    narratorName: String, voicePace: Float, phrasingChars: Int,
    pauses: PauseProfile?, languageDefaults: PauseProfile?, languageName: String,
): String {
    val pauseLabel = when {
        pauses == null -> "Automatic pauses"
        pauses == languageDefaults -> "$languageName pauses"
        else -> "Custom pauses"
    }
    return "$narratorName · ${"%.1f".format(Locale.ROOT, voicePace)}× · ${phrasingLabel(phrasingChars)} · $pauseLabel"
}
```

Move `narrationPacingLabel` from `SettingsScreen.kt` to this `phrasingLabel`, and update its caller. Run the test again; it should PASS.

- [ ] **Step 2: Write the failing Compose test** (follow `StoryPreviewScreenTest`'s `createComposeRule` and theme-wrapping setup)

```kotlin
@RunWith(AndroidJUnit4::class)
class VoiceConfigPanelTest {
    @get:Rule val compose = createComposeRule()

    private fun setPanel(locked: Boolean, pauses: PauseProfile? = PauseProfile(200, 450), onPace: (Float) -> Unit = {}, onPauses: (PauseProfile?) -> Unit = {}) {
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
    }
}
```

- [ ] **Step 3: Implement `VoiceConfigPanel` and `VoiceConfigSheet`**

Layout, from top to bottom, inside `ParchmentPanel(modifier.testTag("voice-config-panel"))` with `SectionHeading("Voice")`:
1. **Narrator**: `GoldenSettingsRow(title = narratorName ?: "Narrator", value = "Chosen", icon = Icons.Outlined.Mic, installed = true, onClick = if (locked) null else onChooseNarrator)`.
2. **Voice pace**: a `Row` with the label "Voice pace" and the value `"%.1f×"`. When not locked, add two 48 dp `IconButton`s (`Icons.Outlined.Remove` with contentDescription "Slower voice pace", and `Icons.Outlined.Add` with "Faster voice pace"). They move to the previous or next `VoicePace.VALUES` entry and are disabled at the ends. Row semantics: `stateDescription = "Voice pace ${pace} times"`.
3. **Phrasing**: three selectable chips (Short / Natural / Long → 80 / 160 / 240). Each has `Modifier.selectable(selected, role = Role.RadioButton, enabled = !locked)`, and the row is wrapped in `Modifier.selectableGroup()`.
4. **Advanced row** (`testTag("voice-config-advanced")`): the title is "Advanced: pauses" and the value is "$languageName defaults" / "Custom" / "Automatic". Tapping toggles `rememberSaveable { expanded }`. When expanded and `pauses != null`:
   - `StorySlider` (`testTag("pause-clause-slider")`): `valueRange = 0f..600f`, `steps = 11`, `valueDescription = { "Comma pause, ${it.roundToInt()} milliseconds" }`. On `onValueChangeFinished`, call `onPauses(PauseProfile(clause, sentence).normalized())`. Keep the slider's local value in `remember(pauses) { mutableFloatStateOf(...) }`.
   - `StorySlider` (`testTag("pause-sentence-slider")`): `valueRange = 150f..1200f`, `steps = 20`, described as "Sentence pause, … milliseconds".
   - `PapercraftButton("Automatic (model)", testTag("pause-automatic")) { onPauses(null) }` and `PapercraftButton("Reset") { onResetPauses() }`.

   When expanded and `pauses == null`, show the text "The voice model decides pauses." and the button `PapercraftButton("Use $languageName defaults") { onPauses(languageDefaults) }`. Hide this whole block when locked.
5. **Test**: `PapercraftButton("Test ${narratorName}", variant = Parchment)` when `onTest != null && !locked`.
6. When locked, show under the heading `Text("Set when voices were generated", color = inkMuted)`, and give every interactive row `onClick = null`.

`StorySlider` doesn't take a `steps` argument. Add `steps: Int = 0` to `StorySlider` (in `ui/components/StorySlider.kt`) and pass it through to `Slider`.

`VoiceConfigSheet(onDismiss, content: @Composable () -> Unit)` is a `ModalBottomSheet` styled like `VoicePickerSheet` (copy its container colours and drag handle), and it hosts the panel.

- [ ] **Step 4: Wire it into the screens**

- **NarrationSetupScreen**: replace the `selectedVoice?.let { … }` narrator panel with:

```kotlin
        VoiceConfigPanel(
            narratorName = selectedVoice?.displayName,
            voicePace = appState.bookVoicePace,
            phrasingChars = appState.bookPhrasingChars,
            pauses = appState.bookPauses,
            languageDefaults = appState.bookPauseDefaults,
            languageName = NarrationLanguage.fromCode(appState.narrationSetupLanguageCode)?.displayName ?: "English",
            locked = !canEdit,
            onChooseNarrator = { choosingNarrator = true },
            onPace = appState::setBookVoicePace,
            onPhrasing = appState::setBookPhrasing,
            onPauses = appState::setBookPauses,
            onResetPauses = { appState.resetBookPauses(appState.narrationSetupLanguageCode) },
            onTest = selectedVoice?.let { voice -> { appState.previewNarrationSetupVoice(voice.id) } }
                ?.takeIf { bookReady && !appState.isBusy },
            modifier = Modifier.fillMaxWidth().testTag("narration-narrator-choice"),
        )
```

  Keeping the `narration-narrator-choice` tag keeps the existing tests valid.

- **StoryPreviewScreen**: add these parameters: `voiceSummary: String`, `voiceConfigLocked: Boolean`, and `voiceConfig: @Composable () -> Unit`. The last one is the panel, already bound by the caller, so the screen stays stateless. Above the Generate button, add a `Row(Modifier.testTag("voice-config-summary"))` that shows `voiceSummary` and an `Edit` `TextButton` (48 dp, contentDescription "Edit voice settings"). Edit sets `rememberSaveable { editingVoice = true }`, which shows `VoiceConfigSheet(onDismiss = { editingVoice = false }) { voiceConfig() }`. In the sheet, the language appears read-only as a single `GoldenSettingsRow(title = "Language", value = languageName)` placed by the caller above the panel.
- **NavHost**: build `voiceSummary` with `voiceConfigSummary(...)` from `appState`, and pass a `voiceConfig` lambda that renders the same `VoiceConfigPanel` binding as Narration Setup (`locked = appState.bookVoiceSettingsLocked`).
- **BookDetailsScreen**: when `appState.bookVoiceSettingsLocked`, render `VoiceConfigPanel(locked = true, onChooseNarrator = null, onTest = null, …no-op lambdas…)` below the existing book info.

- [ ] **Step 5: Extend `StoryPreviewScreenTest`**

```kotlin
    @Test fun editOpensTheVoiceSheet() {
        setScreen(voiceSummary = "Clara · 1.0× · Natural · English pauses")
        compose.onNodeWithText("Clara · 1.0× · Natural · English pauses").assertExists()
        compose.onNodeWithContentDescription("Edit voice settings").performClick()
        compose.onNodeWithTag("voice-config-panel").assertExists()
    }
```

Extend the file's existing `setScreen` helper with the new parameters and defaults.

- [ ] **Step 6: Run the tests and build**

Run: `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:compileDebugAndroidTestKotlin`
Expected: PASS. If `adb devices` shows an arm64 device, run `./gradlew :app:connectedDebugAndroidTest --tests '*VoiceConfigPanelTest*' --tests '*StoryPreviewScreenTest*' --tests '*NarrationSetup*'`. Otherwise, record that they were compiled but not run.

- [ ] **Step 7: Commit**

```bash
git add -A app/src
git commit -m "add [setup]: voice config panel in narration setup, story preview and book details

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 9: Settings screen restructure

**Files:**
- Modify: `app/src/main/java/com/whisperbook/app/ui/screens/SettingsScreen.kt`
- Test: `app/src/androidTest/java/com/whisperbook/app/ui/LanguagePackSettingsAndroidTest.kt` (update it), and new cases in the same file or in a new `SettingsScreenTest.kt` next to it.

**Interfaces:**
- Consumes (Task 7): `appState.playbackSpeed`, `defaultVoicePace`, `defaultPhrasingChars`, `pauseDefaults`, `cycleSpeed()`, `setDefaultVoicePace`, `setDefaultPhrasing`, `setPauseDefault`. Also `phrasingLabel` (Task 8). If Task 8 hasn't merged yet, define `phrasingLabel` here identically, and the merge keeps one copy.

- [ ] **Step 1: Write the failing Compose test**

```kotlin
    @Test fun settingsShowListeningNewBooksAndAdvancedPauses() {
        setSettings() // existing helper pattern in this file
        compose.onNodeWithText("Playback speed").assertExists()
        compose.onNodeWithText("Speaking speed").assertDoesNotExist()
        compose.onNodeWithText("Default voice pace").assertExists()
        compose.onNodeWithText("Applies to books you import from now on.").assertExists()
        compose.onNodeWithTag("pause-defaults-fr").performScrollTo().performClick()
        compose.onNodeWithTag("pause-defaults-fr-clause").assertExists()
    }
```

- [ ] **Step 2: Implement**

Sections, in order:
1. **Listening**: `GoldenSettingsRow("Playback speed", value = "${appState.playbackSpeed}×", icon = Icons.Outlined.Speed, onClick = appState::cycleSpeed)`, then the existing Sleep timer and Keep screen awake rows, which move into this section.
2. **New books**:
   - `GoldenSettingsRow("Default voice pace", value = "%.1f×", icon = Icons.Outlined.RecordVoiceOver, onClick = { cycle VoicePace.VALUES → appState.setDefaultVoicePace(next) })`
   - `GoldenSettingsRow("Default phrasing", value = phrasingLabel(appState.defaultPhrasingChars), icon = Icons.Outlined.Tune, onClick = { cycle CONFIGURABLE_SIZES → appState.setDefaultPhrasing(next) })`
   - the existing paragraph help text
   - `Text("Applies to books you import from now on.")`
3. **Storage**: unchanged.
4. **Advanced → Pauses**: `GoldenSettingsSection("Advanced: pauses")`. Add one expandable `GoldenSettingsRow` per `NarrationLanguage` (`testTag("pause-defaults-${code}")`, title `"${displayName} · ${nativeName}"`, value "Automatic" or "200 / 450 ms"). When expanded:
   - two `StorySlider`s with the ranges and descriptions from Task 8 (`testTag("pause-defaults-${code}-clause")` and `-sentence`), which call `appState.setPauseDefault(code, PauseProfile(...).normalized())` on `onValueChangeFinished`;
   - an `Automatic (model)` button that calls `setPauseDefault(code, null)`;
   - `Reset to language default`, which calls `setPauseDefault(code, language.defaultPauses)`.

   Wrap the Arabic row's content in `CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl)` only when `code == "ar"`.
5. **Accessibility** and **Beta diagnostics**: unchanged.

Remove the old "Playback & preparation" section.

- [ ] **Step 3: Run the tests and build**

Run: `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:compileDebugAndroidTestKotlin`
Expected: PASS. Run the connected test if a device is present; otherwise record that it was compiled only.

- [ ] **Step 4: Commit**

```bash
git add -A app/src
git commit -m "update [settings]: playback speed, new-book defaults and per-language pause defaults

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

---

### Task 10: Docs and final gate

**Files:**
- Modify: `docs/architecture/README.md`. Describe the runtime flow: `NarrationProfile` → planner → `PhrasePauseTtsEngine` → segment store.
- Modify: `design-system/IMPLEMENTATION_MAP.md`. Add `VoiceConfigPanel` and `VoiceConfigSheet` to Narration Setup, Story Preview and Book Details, and add the Settings sections.
- Modify: `README.md`. User-facing: voice pace vs playback speed, phrasing, and pauses with their per-language defaults.

- [ ] **Step 1: Update the three docs** with the facts from the spec's sections 1–3. Don't regenerate `.drawio`/`.svg` diagrams; list them as follow-ups in the hand-back.
- [ ] **Step 2: Run the full gate**

Run: `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:compileDebugAndroidTestKotlin`
Expected: BUILD SUCCESSFUL. Also run `grep -rn "speakingSpeed\|narrationChunkChars" app/src`; it should print nothing.

- [ ] **Step 3: Commit**

```bash
git add README.md docs/architecture/README.md design-system/IMPLEMENTATION_MAP.md
git commit -m "update [docs]: voice config, pace/playback split and pauses

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
```

- [ ] **Step 4: Manual device check** (record the results in the hand-back; this is not an automated gate)
  1. For each of EN, FR and AR, import a short book, keep the default pauses, and generate chapter 1. Then generate one chapter with Automatic.
  2. Listen at the comma and sentence boundaries.
  3. In the shared diagnostic log, compare `phrase_pause_chunk` `phrase_count` and the synthesis elapsed time against Automatic. The expected slowdown is 1.3–1.8×.
  4. If any language's defaults sound wrong, adjust `NarrationLanguage` and the spec table together.
