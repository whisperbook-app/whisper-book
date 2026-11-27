# Whisperbook

An offline-first Android reader that turns a local EPUB or PDF into a chapter-based, multi-voice audiobook without sending the book off the device.

**Android 8.0+ · arm64 · no `INTERNET` permission · no account · no cloud upload.** Source version: see `gradle.properties`. APKs: [latest release](https://github.com/chakib-belgaid/whisper-book/releases/latest).

<p align="center">
  <img src="./assets/readme/screenshots/library.webp" width="30%" alt="Library with continue listening and local books">
  <img src="./assets/readme/screenshots/read-along.webp" width="30%" alt="Read-along view with speaker-labelled passages">
  <img src="./assets/readme/screenshots/now-playing.webp" width="30%" alt="Now playing with speaker, seek, speed and sleep timer">
</p>

## How a book becomes audio

Each stage is persisted in `preparation_jobs`, so a worker resumes from its checkpoint. Stages marked "gate" wait for the listener.

```mermaid
flowchart LR
  copy["COPY_AND_VALIDATE"] --> read["READING_CHAPTERS"]
  read --> sel["AWAITING_CHAPTER_SELECTION (gate)"]
  sel --> setup["AWAITING_NARRATION_SETUP (gate)"]
  setup --> find["FINDING_CHARACTERS"]
  find --> review["AWAITING_STORY_REVIEW (gate)"]
  review --> assign["ASSIGNING_VOICES"]
  assign --> audio["PREPARING_AUDIO"] --> ready["READY"]
```

Speech uses Supertonic 3 on ONNX Runtime: NNAPI on API 29+ with automatic CPU retry, CPU on older releases. The opening chapter plays first; later chapters are generated sequentially.

## Architecture

One Android module with package boundaries. `WhisperbookAppContainer` is the composition root; details in the [architecture guide](docs/architecture/README.md).

```mermaid
flowchart TD
  ui["Compose UI"] -->|"typed WhisperbookAction"| vm["WhisperbookViewModel (effect dispatcher)"]
  vm --> ports["domain ports"]
  ports --> impl["data / preparation / audio / playback"] --> platform["Android platform"]
  vm --> reducer["WhisperbookMutation -> pure reducer -> FluxStore"]
  reducer --> snap["repository flows + immutable UI snapshot"]
  impl --> snap
  snap --> ui
```

## Build, install, test

Requires JDK 17, Android SDK 36 and an arm64 device or emulator on API 26+. The TTS model is bundled; no first-launch download.

| Task | Command |
|---|---|
| Build debug APK | `./gradlew :app:assembleDebug` |
| Install | `adb install -r app/build/outputs/apk/debug/app-debug.apk` |
| Local quality gate | `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease` |
| Connected tests | `./gradlew connectedDebugAndroidTest` |
| Print version | `./gradlew -q :app:printVersionName` |

Signed release builds read four `WHISPERBOOK_KEY*` environment variables; see the journal for details.

## Documents

- [Product contract](PRODUCT.md) · [Design system](DESIGN.md) · [Beta diagnostics](docs/BETA_DIAGNOSTICS.md)
- [Privacy](PRIVACY.md) · [TTS artifacts](docs/licenses/TTS_ARTIFACTS.md) · [Third-party notices](THIRD_PARTY_NOTICES.md)

## License

[PolyForm Noncommercial License 1.0.0](LICENSE), with the notice in [NOTICE](NOTICE). Commercial use by anyone other than the copyright holder needs a separate license. Third-party runtimes, models, fonts and libraries keep their own terms ([docs/licenses](docs/licenses), [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)).

History and detailed notes: [docs/journal.md](docs/journal.md)
