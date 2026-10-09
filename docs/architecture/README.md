# Whisperbook architecture

Whisperbook is an offline-first Android application organized as a single Gradle module with explicit package boundaries. The architecture optimizes for three product invariants:

1. A selected book and every derived artifact remain on the device.
2. Playback can start after the opening audio is ready, without waiting for the whole book.
3. Background work, process recreation, and chapter transitions do not lose durable progress.

## System view

![Whisperbook system architecture](diagrams/system-architecture.svg)

Editable diagrams.net source: [system-architecture.drawio](diagrams/system-architecture.drawio).

## Package responsibilities

| Package | Responsibility | Primary entry points |
| --- | --- | --- |
| `ui` | Compose screens, navigation, design tokens, accessibility semantics, and user-facing state | `WhisperbookApp`, `WhisperbookNavHost`, `WhisperbookAppState` |
| `integration` | UI orchestration and process-level dependency composition | `WhisperbookViewModel`, `WhisperbookAppContainer`, `WhisperbookServices` |
| `integration.flux` | Typed user actions, immutable transient app state, synchronous store, and pure reducer mutations | `WhisperbookAction`, `FluxStore`, `WhisperbookFluxState` |
| `domain` | Stable data models and ports used across storage, preparation, and playback | `Models.kt`, `Ports.kt` |
| `engine.document` | SAF import, byte-signature validation, EPUB parsing, PDF extraction, and offline OCR | `SafBookImporter`, `OfflinePublicationExtractor`, `AndroidPdfOcrHook` |
| `engine.attribution` | Dialogue scanning, speaker attribution, alias handling, first-person narration detection, and confidence-bearing character profiles | `DialogueScanner`, `HeuristicSpeakerAttributor`, `CharacterProfileInferencer` |
| `engine.metadata` | Atomic, versioned, app-private character discovery mirror with per-chapter contributions | `AppPrivateCharacterMetadataCatalog` |
| `engine.preparation` | Durable, staged background preparation and chapter prefetch | `ProductionPreparationCoordinator`, `PreparationWorker`, `SequentialChapterAudioPreparer` |
| `engine.tts` | Embedded model validation, local speech generation, and punctuation pauses | `SherpaKittenTtsEngine`, `PhrasePauseTtsEngine`, `PcmSilence`, `SupertonicAssets` |
| `engine.audio` | WAV persistence, cache keys, on-demand generation, and voice previews | `AppPrivateAudioSegmentStore`, `LocalAudioGenerationCoordinator`, `LocalVoicePreviewPlayer` |
| `data` | Room/DataStore persistence and repository implementations | `WhisperBookDatabase`, `RoomLibraryRepository`, `DataStoreSettingsRepository` |
| `playback` | Media3 service/session, queue construction, checkpoints, and sleep timer | `WhisperPlaybackService`, `ControllerBackedPlaybackGateway`, `PlaybackRuntime` |

`SherpaKittenTtsEngine` is a historical internal class name; the implementation and bundled assets use Supertonic 3.

## Dependency direction

The project does not enforce these boundaries with separate Gradle modules, so they are architectural rules rather than compiler-enforced rules:

```text
Compose UI
    ↓ typed WhisperbookAction
ViewModel effect dispatcher
    ├──→ domain ports → data, preparation, audio, and playback → Android platform
    └──→ WhisperbookMutation → pure reducer → FluxStore
                                                ↓
                     repository flows + immutable UI snapshot → Compose UI
```

- UI code should consume screen state and actions rather than open databases, files, or media sessions directly.
- Domain models should not depend on Compose, Room entities, WorkManager, or Media3 types.
- The app container is the composition root. Avoid constructing alternate process-scoped dependency graphs in screens or workers.
- Background workers resolve installed `PreparationDependencies` and persist checkpoints after each durable stage.
- Playback reads prepared segments through `PlaybackQueueSource`; it should not know how a publication was parsed or attributed.

## Flux application state

The presentation/application boundary uses a Flux-style unidirectional data flow:

1. Compose screens call `WhisperbookUiActions`, whose default wrappers create a typed `WhisperbookAction`.
2. `WhisperbookViewModel.dispatch()` is the effect boundary. It validates the intent and invokes domain ports; reducers never perform I/O or launch coroutines.
3. Synchronous results and asynchronous effect outcomes are expressed as `WhisperbookMutation` values.
4. `whisperbookReducer` produces a new immutable `WhisperbookFluxState`; `FluxStore` is the only owner of transient selection, loading, operation, scheduling-error, and refresh state.
5. Repository, DataStore, WorkManager, and Media3 flows remain durable sources of truth. The ViewModel combines those flows with the Flux store to expose one immutable `WhisperbookUiSnapshot` back to Compose.

Compatibility methods on `WhisperbookViewModel` remain available to focused orchestration tests, but production UI events enter through the typed dispatcher. New UI behavior should add an action and route side effects through the ViewModel instead of introducing another mutable state holder.

## Runtime flow

![Whisperbook offline processing pipeline](diagrams/offline-pipeline.svg)

Editable diagrams.net source: [offline-pipeline.drawio](diagrams/offline-pipeline.drawio).

### Import and preparation

1. `SafBookImporter` reads the user-selected URI, validates the actual file signature, hashes the content, and creates an app-private copy.
2. `RoomLibraryRepository` persists the book record and prevents duplicate sources from becoming separate library entries.
3. `OfflinePublicationExtractor` parses EPUB/PDF structure on CPU. `AndroidPdfOcrHook` recognizes pages without a usable text layer through ML Kit, whose runtime owns hardware-delegate selection.
4. The preparation worker normalizes passages and detects chapter boundaries. After the chapter plan and narration setup are confirmed, it attributes speakers for every selected chapter in listening order, then stops at the story review. Once the listener confirms the Story Preview, it casts voices and synthesizes one chapter at a time, opening chapter first. Chapters added to the plan after the review are attributed lazily during audio preparation and do not reopen the review.
5. Each committed chapter updates an atomic `characters.json` mirror with stable IDs, aliases, profiles, fingerprints, and idempotent per-chapter counts. Room remains the source of truth for playback and user voice choices.
6. Supertonic synthesis generates PCM on one low-priority inference lane. API 29+ requests ONNX Runtime's NNAPI provider first; unsupported partitions and failed accelerated sessions fall back to the ONNX Runtime CPU provider. A representative NNAPI utterance above the guarded real-time-factor limit moves later work to CPU for that process, because partial offload can be slower than optimized CPU. Older releases select CPU immediately.
7. `AppPrivateAudioSegmentStore` validates and atomically commits WAV files. Opening microsegments become playable first; remaining passages are generated sequentially rather than competing for compute in parallel.

### Preparation stages and gates

Stages are persisted by name in `preparation_jobs`, so each worker can resume from its checkpoint:

`COPY_AND_VALIDATE` → `READING_CHAPTERS` → **`AWAITING_CHAPTER_SELECTION`** → **`AWAITING_NARRATION_SETUP`** → `FINDING_CHARACTERS` → **`AWAITING_STORY_REVIEW`** → `ASSIGNING_VOICES` → `PREPARING_AUDIO` → `READY` (or `FAILED`).

The bold stages are durable user gates (`job.chapterPlanConfirmed`, `book.narrationSetupConfirmed`, `book.storyReviewConfirmed`). Reaching a gate is a successful worker stop, and every narration worker rechecks the gates, so a stale or retried WorkManager request never casts or synthesizes past an unconfirmed review. Speaker corrections made during the review are attribution-only edits; no voice or audio exists yet.

### Narration profile and pauses

Everything that changes a book's generated waveform or chunk boundaries lives on the book, not in `AppSettings`. `Book.narrationProfile` is a `NarrationProfile(languageCode, narratorVoiceId, voicePace, phrasingChars, pauses: PauseProfile?)` built by the mapper from the `books` columns `voice_pace`, `phrasing_chars`, `clause_pause_ms` and `sentence_pause_ms` (Room schema 9; `MIGRATION_8_9`). Existing rows migrate to pace 1.0, phrasing 160 and null pauses, which is how their audio was produced, so nothing regenerates.

- `voicePace` is one of `VoicePace.VALUES` (0.8 to 1.2) and is baked into new voice assignments (`assignment.speed`). Playback speed is a separate player-only setting (`PlaybackSpeed.VALUES`, 0.75 to 2.0) stored in DataStore and sent to `playbackGateway.setSpeed`; it never reaches synthesis.
- `pauses == null` means Automatic: the model decides, and the chunk is synthesized in one call. If only one pause column is set, `pausesFromColumns` also reads it as Automatic. `PauseProfile.normalized()` clamps clause pauses to 0-600 ms and sentence pauses to 150-1200 ms on a 50 ms grid.
- Built-in defaults come from `NarrationLanguage.defaultPauses`: English 200/450 ms, French 250/500 ms, Arabic 250/550 ms (clause/sentence). DataStore keeps per-language overrides in `AppSettings.pauseDefaults`. A new book copies `defaultVoicePace`, `defaultPhrasingChars` and the language's pauses at import. Changing the language in Narration Setup re-seeds pauses only when they still equal the previous language's defaults.
- Voice pace, phrasing and pauses are editable only while `book.storyReviewConfirmed` is false. After **Generate voices**, `RoomLibraryRepository` and the ViewModel reject changes with `Voice settings are fixed once voices are generated`, and the UI shows the panel read-only.

### Synthesis path with pauses

`Book.narrationProfile` → `NarrationSynthesisPlanner.plan(passageId, text, voice, speed, profile, modelVersion, sampleRate)` → `PhrasePauseTtsEngine` → `AppPrivateAudioSegmentStore`.

1. The planner chunks the passage with `profile.phrasingChars`, cleans the spoken copy, and builds one `SynthesisRequest` per chunk carrying `languageCode` and `pauses`. `speed` stays explicit because it comes from the per-character assignment. The worker and `LocalPlaybackQueueSource` both call it, so they agree on chunk boundaries and cache keys.
2. `PhrasePauseTtsEngine` wraps the process-scoped engine once in `WhisperbookAppContainer`; the worker, playback queue and preview player all receive the wrapper. With `pauses == null` the request goes to the delegate unchanged.
3. With explicit pauses, `NarrationPhraseSplitter.pauseBoundaries` cuts the chunk at clause and sentence punctuation (Latin and Arabic `، ؛ ؟`; abbreviations and French spaced punctuation behave as in chunking). Clause boundaries are ignored when `clauseMs == 0`, and phrases under 3 words or 12 characters merge into a neighbour.
4. Each phrase is synthesized sequentially by the delegate inside the generation slot the chunk already holds; one failed phrase fails the chunk. `PcmSilence.audibleRange` trims leading and trailing silence (10 ms windows, -45 dBFS, 20 ms margin), and fully silent phrases are dropped.
5. The engine inserts `round(pauseMs / pace)` ms of zero PCM16 between phrases, and pads the chunk end according to its final punctuation, so gaps between chunks do not shrink.
6. It returns one `SynthesisResult` per chunk (with `phraseTimings`, not yet stored), so the WAV writer, segment store, cache and playback are unchanged.

Explicit pauses cost one model call per phrase. To measure the slowdown on a device, `BetaDiagnostics.recordPauseChunk` keeps batched counters per `pause_mode` (`automatic` and `explicit`): chunks, phrases, elapsed ms and audio ms. They are flushed as `phrase_pause_batch` events alongside the synthesis summary. A chunk whose phrases all come back silent falls back to one Automatic synthesis.

### Playback and read-along

1. `ControllerBackedPlaybackGateway` connects the application layer to the Media3 session service.
2. `LocalPlaybackQueueSource` resolves cached segments and may coordinate missing local audio generation.
3. `WhisperPlaybackService` owns the player and foreground media session.
4. Media transitions update `PlaybackRuntime`; the installed checkpoint sink writes passage and chapter progress to Room.
5. UI state combines library data, current queue state, and checkpoints to highlight the active passage and continue across chapters.

## Persistence boundaries

| Store | Contents | Lifecycle |
| --- | --- | --- |
| Room | Books, chapters, passages, characters, voice assignments, audio metadata, preparation jobs, checkpoints | App-private; schema history is committed under `app/schemas/` |
| Character metadata JSON | Derived per-chapter discovery contributions and cumulative character profiles | `filesDir/publications/metadata/<sha256(bookId)>/characters.json`; atomic and deleted with the book |
| DataStore | Playback speed, sleep timer, new-book defaults (voice pace, phrasing), and per-language pause defaults | App-private; legacy `speaking_speed` and `narration_chunk_chars` are migrated on read |
| Imported source files | Private copies of user-selected EPUB/PDF files | Deleted with the library entry or app data; the external original is untouched |
| Audio cache | Synthesized segments and retained voice-change rollback audio | App-private, validated, bounded, and cleaned according to retention rules |
| Voice preview cache | Short generated samples for the embedded voice picker | App-private and invalidated by model version/sample-rate changes |

## Privacy and trust boundary

The Android manifest explicitly removes `INTERNET` and `ACCESS_NETWORK_STATE`, including declarations that could arrive through transitive manifests. Cleartext traffic is disabled, backup and device transfer are disabled, services are not exported, and selected documents are copied into private app storage.

Build tooling is outside this runtime boundary: Gradle may access configured artifact repositories while resolving dependencies. The installed app itself has no networking permission.

See [PRIVACY.md](../../PRIVACY.md) for the user-facing privacy contract.

## Concurrency and failure handling

- Speech inference is intentionally serialized to protect Compose and audio I/O responsiveness, including when an unsupported NNAPI partition or session falls back to CPU.
- Diagnostics report `nnapi`, `cpu`, `structural_cpu`, or `mlkit_ocr` without claiming which vendor GPU, DSP, or NPU an Android driver selected.
- WorkManager provides durable background execution, retry behavior, and foreground-service integration for preparation.
- Preparation stage progress is persisted, so work can resume after process recreation instead of starting from zero.
- WAV output uses temporary files plus validation and atomic promotion to avoid exposing partial audio.
- Cache keys include content, voice, speed, and model version so incompatible audio is regenerated. `AudioCacheKey` adds the clause and sentence values only when `pauses != null`, so Automatic keys stay byte-identical to pre-pause keys and a changed pause value never reuses stale audio.
- Chapter selection and queue handoff follow a latest-request-wins contract to prevent stale asynchronous queues replacing a newer choice.

## Safe change guide

| Change | Start here | Verify with |
| --- | --- | --- |
| Add a screen or route | `ui/navigation`, `ui/screens`, `WhisperbookUiState` | Navigation and Compose semantics tests |
| Change stored book data | `data/local/db`, mappers, repository | Room schema export, migration test, repository tests |
| Add a preparation stage | `PreparationWorker`, `ProductionPreparationCoordinator` | Stage-resume, retry, and notification tests |
| Change voice behavior | `engine/tts`, `engine/audio`, voice assignments | Model asset, PCM/WAV, preview, cache-key, and regeneration tests |
| Change pauses, pace, or phrasing | `NarrationProfile`, `PhrasePauseTtsEngine`, `NarrationSynthesisPlanner`, `NarrationLanguage.defaultPauses` | Phrase splitter, pause engine, cache-key, planner, migration, and settings codec tests |
| Change playback sequencing | `integration/LocalPlaybackQueueSource`, `playback` | Queue, chapter continuation, checkpoint, audio-focus tests |
| Change import support | `engine/document`, repository | Signature, parser, OCR, encrypted/corrupt input tests |

## Diagram maintenance

The `.drawio` files are uncompressed diagrams.net XML and are the editable sources. Open them in [diagrams.net](https://app.diagrams.net/), keep existing cell IDs where practical, and export the matching SVG next to the source. README embeds point to the SVG exports so diagrams render directly on GitHub.

Whenever a boundary, dependency, or pipeline stage changes, update both the XML source and exported SVG in the same change.
