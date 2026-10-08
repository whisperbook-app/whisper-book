# Voice config in Narration Setup, voice pace vs playback speed, and punctuation pauses

Status: draft for review (2026-10-08)
Base branch: `feat/ux-voice-config` @ `6c558e7` (main + story preview)
Sub-project 1 of 4 in the "smoother UX" effort. The others are: character editing in Story Preview,
a single listening screen with word highlighting, and chapter select, edit and export after the first pass.

## Goal

The user can set every option that changes the generated audio **in the flow where they generate it**.
They no longer leave the flow (background → Settings → back). Three changes make this possible:

1. Voice pace, phrasing and punctuation pauses become **per-book** settings. They are edited in Narration
   Setup and in a sheet on Story Preview, and they can be changed until **Generate voices** is pressed.
2. **Speaking speed** is split into **voice pace**, which is baked into the audio, and **playback speed**,
   which is the player-only time-stretch. Today the same value does both jobs, so 1.2× sounds like about 1.44×.
3. A new **comma/clause pause** and **sentence pause**. The defaults depend on the language and are
   editable in Settings → Advanced, and each book can override them.

Fixing the phrase splitter for Arabic punctuation is part of this work.

## Current behaviour (facts this design relies on)

- `AppSettings.speakingSpeed` is used in two ways:
  - it is baked into new voice assignments (`PreparationWorker` ASSIGNING_VOICES, ~line 1167),
    voice regeneration (`WhisperbookViewModel`, ~line 1021) and previews (~lines 832, 860);
  - it is also sent to the player through `playbackGateway.setSpeed`.
- `AppSettings.narrationChunkChars` (80/160/240) is global and is read in three places that must agree:
  the worker (`PreparationWorker`, ~line 844), the playback queue (`LocalPlaybackQueueSource`, ~line 158)
  and read-along chunking (`WhisperbookUiState`, ~lines 758–776).
- Language (`narration_language_code`) and narrator (`preferred_narrator_voice_id`) are already stored on `books`.
- Every synthesis goes through `LocalTtsEngine.synthesize(SynthesisRequest)`. Each chunk is
  **one model call**, and nothing inserts or trims silence. Pauses are whatever the model produces.
- `NarrationPhraseSplitter` recognises `. ! ? …` and `, ; :`, but **not** Arabic `، ؛ ؟`.
- On this base, no audio exists until Story Preview's **Generate voices** sets `storyReviewConfirmed`.
- Room schema version is 8.

## 1. Data model

### Domain

```kotlin
data class PauseProfile(val clauseMs: Int, val sentenceMs: Int)

data class NarrationProfile(
    val languageCode: String,
    val narratorVoiceId: String?,
    val voicePace: Float,          // one of VOICE_PACES
    val phrasingChars: Int,        // one of NarrationTextChunker.CONFIGURABLE_SIZES
    val pauses: PauseProfile?,     // null = Automatic (model decides; no phrase splitting)
)
```

- `VOICE_PACES = listOf(0.8f, 0.9f, 1.0f, 1.1f, 1.2f)`. Text-to-speech pace outside this range sounds
  artificial, and playback speed covers the rest.
- Pause ranges: clause 0–600 ms, sentence 150–1200 ms, both in 50 ms steps. Values are clamped when read.
- `Book` exposes `narrationProfile`. The mapper builds it from the columns below.

### Room (8 → 9), `books` table

| Column | Type | Default for existing rows |
|---|---|---|
| `voice_pace` | `REAL NOT NULL` | `1.0` |
| `phrasing_chars` | `INTEGER NOT NULL` | `160` |
| `clause_pause_ms` | `INTEGER` (nullable) | `NULL` |
| `sentence_pause_ms` | `INTEGER` (nullable) | `NULL` |

- Both pause columns null means Automatic. If only one is null, treat it as Automatic as well, and log a
  diagnostics warning.
- Existing books get Automatic pauses, which is exactly how their audio was produced. Their cache keys and
  audio stay valid, and nothing regenerates.
- Their existing voice assignments keep their own `speed`. `voice_pace` only matters when new
  assignments are created.
- Export `schemas/…/9.json` and add `MIGRATION_8_9` next to `MIGRATION_7_8` in `WhisperBookDatabase`.

### Settings (DataStore)

| Before | After |
|---|---|
| `speakingSpeed` | `defaultVoicePace` (seeds new books) **and** `playbackSpeed` (player only) |
| `narrationChunkChars` | `defaultPhrasingChars` |
| — | `pauseDefaults: Map<String, PauseProfile?>`, keyed by language code (`null` = Automatic) |

Migration in `DataStoreSettingsRepository`:

- The old `speaking_speed` value becomes `defaultVoicePace`, snapped to the nearest `VOICE_PACES` value.
- `playbackSpeed` starts at 1.0.
- The old `narration_chunk_chars` value becomes `defaultPhrasingChars`.
- Old keys are removed after they're read.

Built-in pause defaults are `NarrationLanguage.defaultPauses`. They are starting values to tune by ear.

| Language | Clause (`, ; :` `، ؛`) | Sentence (`. ! ? …` `؟`) |
|---|---|---|
| English (`en`) | 200 ms | 450 ms |
| French (`fr`) | 250 ms | 500 ms |
| Arabic (`ar`) | 250 ms | 550 ms |

### Seeding and locking

- **Import**: the new book copies `defaultVoicePace` and `defaultPhrasingChars`. Its pauses come from
  `pauseDefaults[language]`, falling back to the built-in default for that language.
- **Changing the language in Narration Setup**: if the book's current pauses equal the *previous*
  language's defaults, re-seed them from the new language. Otherwise the user changed them, so keep them.
  This rule avoids storing a separate "overridden" flag.
- **Editable** while `storyReviewConfirmed == false`. After that, `voicePace`, `phrasingChars` and the
  pauses are read-only. Repository writes reject changes with `IllegalStateException("Voice settings are
  fixed once voices are generated")`, and the ViewModel shows that message.

## 2. Generation pipeline

### `PhrasePauseTtsEngine` (new, `engine/tts/`)

`PhrasePauseTtsEngine(delegate: LocalTtsEngine) : LocalTtsEngine`, installed once in
`WhisperbookAppContainer` around the existing process-scoped engine. The worker, the playback queue and
the preview player all receive it, so none of them needs its own change.

`SynthesisRequest` gains `pauses: PauseProfile? = null`.

- `pauses == null`: the request is passed to the delegate unchanged, so the output is byte-identical to today.
- Otherwise, for one chunk's **cleaned spoken text**:
  1. **Boundaries**: call the new `NarrationPhraseSplitter.pauseBoundaries(text): List<PauseBoundary>`
     (`position`, `kind = CLAUSE | SENTENCE`). It reuses `scanBoundaries`, so abbreviations, French
     spaced punctuation and the "« Viens ! » dit-il" rule behave exactly as they do for chunking.
     Spaces and dashes are not pause boundaries. When `clauseMs == 0`, clause boundaries are ignored
     and only sentence boundaries split the text. This avoids model calls that would add no pause.
  2. **Merge tiny phrases**: a phrase with fewer than 3 words or fewer than 12 characters joins the next
     phrase, and that boundary gets no inserted pause. A trailing tiny phrase joins the previous one.
  3. **Synthesize** each phrase with the delegate, in order, with the same voice, pace and language. Phrases
     run sequentially inside the `GenerationGate` slot that the chunk already holds. If any phrase fails,
     the chunk fails as it does today.
  4. **Trim** the leading and trailing silence on each phrase. A phrase's audio starts at the first and
     ends at the last 10 ms window whose RMS is above −45 dBFS, keeping 20 ms of margin on each side. A
     phrase that is entirely silent (for example "…") is dropped, and no pause is added for it.
  5. **Insert silence** between phrases: `round(clauseMs / pace)` or `round(sentenceMs / pace)` ms of zero
     PCM16 samples, at the delegate's sample rate.
  6. **Pad the end of the chunk**. The model's own trailing silence has been trimmed, so append the pause
     for the chunk's final punctuation: the sentence pause after `. ! ? … ؟` (closing quotes allowed), the
     clause pause after `, ; : ، ؛`, and nothing otherwise. This keeps the gaps between chunks and between
     passages from shrinking.
- It returns **one** `SynthesisResult` per chunk. The WAV writer, segment store, cache and playback are
  unchanged.
- `SynthesisResult` gains `phraseTimings: List<PhraseTiming>`, where
  `PhraseTiming(charStart, charEnd, startMs, endMs)` uses offsets into the spoken text. It is filled
  when pauses are on and empty when they are off. **It is not stored in this sub-project.** Sub-project 3
  (word highlighting) will store it.

### Splitter fix

- Add `،` and `؛` to `CLAUSE_PUNCTUATION` and `؟` to `TERMINATORS`.
- This also improves Arabic chunking in Automatic mode.
- Arabic chunk boundaries can shift for books that are re-chunked, which is expected and acceptable:
  read-along and audio both use the same chunker.

### Cache key

`AudioCacheKey` includes `clauseMs` and `sentenceMs` **only when `pauses != null`**, so existing keys stay
byte-identical. Changing a pause value can never reuse stale audio.

### Profile flow (nothing that ends up in the audio reads `AppSettings` any more)

| Consumer | Before | After |
|---|---|---|
| New voice assignment speed (worker, ASSIGNING_VOICES) | `settings.speakingSpeed` | `book.narrationProfile.voicePace` |
| Synthesis plan (worker and queue source) | `settings.narrationChunkChars`, `assignment.speed`, `languageCode` | `profile.phrasingChars`, `assignment.speed`, `profile.languageCode`, `profile.pauses` |
| Read-along chunking (`WhisperbookUiState`) | `settings.narrationChunkChars` | `book.phrasingChars` |
| Voice regeneration | `settings.speakingSpeed` | `book.voicePace` |
| Voice previews | `settings.speakingSpeed`, no pauses | the book's current profile (pace and pauses) |
| Player | `settings.speakingSpeed` | `settings.playbackSpeed` |

- `NarrationSynthesisPlanner.plan(passageId, text, voice, profile, speed, modelVersion, sampleRate)`
  takes the profile instead of loose `maxChars` and `languageCode` arguments. `speed` stays explicit
  because it comes from the per-character assignment.
- Remove `setNarrationChunkSize`'s queue invalidation for the selected book. Phrasing is per-book and
  locked after generation, so no audio already in the queue can become stale.

### Diagnostics

The narration timing events gain `pauseMode` (`automatic` | `explicit`) and `phraseCount` per chunk.
These are used to measure the slowdown on a real device. The expected range is 1.3–1.8× synthesis time
when pauses are explicit.

## 3. UI

### `VoiceConfigPanel` (new, `ui/screens/VoiceConfigPanel.kt`)

It is stateless: `VoiceConfigPanel(profile, languageDefaults, locked, onNarrator, onPace, onPhrasing,
onPauses, onTest)`. It is built from `ParchmentPanel`, `GoldenSettingsRow`, `StorySlider` and
`PapercraftButton`.

```
┌ Voice ─────────────────────────────────────┐
│ Narrator        Clara              Chosen ›│  existing VoicePickerSheet
│ Voice pace      ◀  1.0×  ▶                 │  stepper over VOICE_PACES
│ Phrasing        Short · Natural · Long     │  3-way segmented choice
│ ▸ Advanced: pauses     French defaults     │  collapsed by default
│   Comma pause     ──●──────  250 ms        │
│   Sentence pause  ────●────  500 ms        │
│   [ Automatic (model) ]  [ Reset ]         │
│ [ Test Clara ]                             │
└────────────────────────────────────────────┘
```

- The summary on the "Advanced" row is "<Language> defaults", "Custom" or "Automatic".
- **Test** plays a short sentence for the language that contains both a comma and a full stop, so the
  pauses can be heard. It uses the book's saved profile.
- Changes are written straight to the book. Sliders save on `onValueChangeFinished`, the stepper and
  segmented control on each tap. There is no draft state for pace, phrasing or pauses. Narrator and
  language keep their existing draft-until-confirm behaviour in Narration Setup.
- **Locked**: every row is read-only and shows "Set when voices were generated".

### Placement

- **Narration Setup**: the panel goes under Language and replaces the current Narrator panel together with
  its Test button.
- **Story Preview**: a summary line sits above **Generate voices**, for example `Clara · 1.0× · Natural ·
  French pauses   Edit`. **Edit** opens `VoiceConfigSheet`, a `ModalBottomSheet` like `VoicePickerSheet`,
  that hosts the same panel. Language is shown read-only in the sheet, because attribution already ran in
  that language.
- **Book Details**: the locked panel is shown read-only after generation.

### Settings restructure

- **Listening**: Playback speed (0.75 / 1.0 / 1.25 / 1.5 / 1.75 / 2.0), Sleep timer, Keep screen awake.
- **New books**: Default voice pace and Default phrasing, with the helper text "Applies to books you
  import from now on."
- **Advanced → Pauses**: one expandable row per language (English, Français, العربية). Each row has the two
  sliders, Automatic, and Reset to language default. Arabic labels use right-to-left layout inside their
  own row only.
- The old "Speaking speed" row is removed. The Now Playing speed control cycles `playbackSpeed` only.

### Accessibility

- Sliders announce their value, for example "Comma pause, 250 milliseconds".
- The stepper buttons are at least 48 dp and announce "Voice pace 1.1 times".
- The segmented phrasing control exposes `Role.RadioButton`.
- Locked rows are disabled, and their state description gives the reason.

### Navigation

No new destinations. The changes are one sheet and new sections on existing screens.

## 4. Testing and rollout

TDD where practical. JVM tests go in `app/src/test`, extending these files:

- `NarrationPhraseSplitterTest`: Arabic `، ؛ ؟` boundaries, and `pauseBoundaries` kinds for EN, FR
  (spaced `?`, « Viens ! » dit-il) and AR. Abbreviations are not sentence boundaries.
- `PhrasePauseTtsEngineTest` (new), using a fake delegate that returns tones with known leading and
  trailing silence:
  - passes the request through unchanged when pauses are off;
  - inserts the exact silence lengths, scaled by pace;
  - merges tiny phrases;
  - trims leading and trailing silence and keeps the 20 ms margins;
  - drops a phrase that is entirely silent;
  - pads the chunk end according to its final punctuation;
  - returns `phraseTimings` that are monotonic and cover the text;
  - fails the chunk when one phrase fails.
- `AudioCacheKeyTest`: an existing key (pauses null) is byte-identical, and different pause values give
  different keys.
- `NarrationSynthesisPlannerTest`: the planner uses `profile.phrasingChars` and pauses.
- `SettingsPreferencesCodecTest`: the speaking-speed migration snaps to `VOICE_PACES`, playback speed
  starts at 1.0, chunk chars are migrated, and pause defaults round-trip including null.
- `WhisperbookViewModelTest`:
  - player speed changes only `playbackSpeed`;
  - a language change re-seeds pauses only when they are still the previous defaults;
  - edits are rejected after `storyReviewConfirmed`;
  - voice regeneration uses `book.voicePace`.
- Worker tests: new assignments use `book.voicePace`, and the plan uses the book's phrasing and pauses.
- `WhisperbookAppStateTest`: read-along chunking follows `book.phrasingChars`.

Android tests:

- `WhisperBookDatabaseMigrationAndroidTest`: 8 → 9. Existing rows get pace 1.0, phrasing 160 and null
  pauses.
- `VoiceConfigPanelTest` (new Compose test): rows render, Advanced expands, the locked state is read-only,
  and the callbacks fire.
- `StoryPreviewScreenTest`: the summary line and Edit opens the sheet.

Connected tests run only if `adb devices` lists an arm64 device. Otherwise they are compiled but not run,
and the hand-back says so.

Quality gate:

```bash
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew :app:compileDebugAndroidTestKotlin
```

Manual check on a device:

1. Generate one chapter in each language with explicit pauses and one with Automatic.
2. Listen at the comma and sentence boundaries.
3. Read `phraseCount` and the synthesis time in the diagnostics log.
4. Adjust the default values in `NarrationLanguage` if they sound wrong.

Docs to update:

- `docs/architecture/README.md`: the profile flow and the pause stage.
- `design-system/IMPLEMENTATION_MAP.md`: `VoiceConfigPanel` and the sheet.
- README: the user-facing settings.

## Non-goals

- A separate paragraph pause. Passage boundaries use the sentence or clause padding described above.
- Per-character pace or pauses.
- Changing pace, phrasing or pauses after voices are generated. A follow-up could route this through
  whole-book voice regeneration.
- Storing `phraseTimings`. That belongs to sub-project 3.
- The narration-plugins work parked on `feat/narration-plugins`. It will need rebasing onto this branch,
  because both touch `AudioCacheKey`, `PreparationWorker` and `NarrationSetupScreen`.
