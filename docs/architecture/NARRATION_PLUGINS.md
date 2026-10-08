# Narration engines and model packs

Whisperbook keeps Supertonic 3 bundled and ready offline. Users may explicitly download another
model, enable an installed Android speech engine, or configure OpenAI/Gemini with their own key.
No provider is contacted during startup, discovery, importing, or local narration. A model download
contacts the selected publisher, not a speech provider. Cloud narration starts only after the user
has enabled that provider and selected one of its voices for a preview or book/cast assignment.

## Concrete boundary

`NarrationPlugin` contract v1 supplies an engine descriptor, model/voice identities, languages,
availability, bounded synthesis and coroutine cancellation. `NarrationEngineRegistry` adapts this
to the existing `LocalTtsEngine` port, retained for source compatibility. The historical port name
does not imply that every implementation is local. The registry's `warmUp()` only resolves the
registry; adapters initialize on demand. All output is mono PCM16, normalized to 44,100 Hz, and
continues through the same WAV store, paragraph queue, Media3, read-along and MP3 export.

Adapters in this version:

| Adapter | Runtime / API | Concurrency | Source |
| --- | --- | --- | --- |
| Bundled Supertonic 3 | Existing ONNX Runtime Android 1.28.0 | Existing local priority gate | APK assets |
| Kitten packs | sherpa-onnx 1.13.4 with its own ORT C runtime 1.27.0, two CPU threads | One pack runtime at a time | Validated model data |
| Android speech | Explicit package constructor and verified current engine | One request per engine | Independently installed Android TTS service |
| OpenAI | `gpt-4o-mini-tts-2025-12-15`, `/v1/audio/speech` | Two requests per provider | Explicit BYOK HTTPS |
| Gemini | `gemini-3.1-flash-tts-preview`, stateless `/v1beta/interactions`, revision `2026-05-20` | Two requests per provider | Explicit BYOK HTTPS |

The adapter API exposes whether true streaming is implemented. Current cloud adapters return
bounded paragraph audio; they do not promise incremental streaming within a paragraph. Existing
progressive chapter playback still begins after the opening audio units. Gemini speaking rate is
an instruction, so it may be approximate; OpenAI supplies a numeric speed parameter. Model names
are explicit; a removed preview model fails visibly rather than switching to another model.

The retained sherpa AAR and ONNX Runtime Android AAR both have a `libonnxruntime.so`, but these
are **not interchangeable**: the Android Java runtime does not export sherpa's required C symbol.
The deterministic `prepareSpeechRuntimeAar` build task verifies the original AAR SHA-256, renames
sherpa's runtime SONAME and its native dependencies to `libwb_sherpa__.so` using an equal-length
substitution, and repacks it locally. No ELF offsets, code sections, or model files are rewritten.
The app retains its original ORT 1.28.0 engine unchanged. A runtime artifact update requires a
fresh checksum review and device tests of both engines in one app session.

Kitten loads in a private, non-exported `:pack_speech` service process. IPC carries short text and
metadata; large manifests and WAV results use private temporary files excluded from backups.
A 120-second request deadline, Binder death handling and unbinding on cancellation contain failed
or stuck native inference. The service process ends when unbound, so a model crash does not kill
the reader. One model stays loaded between requests. This is crash containment, not a separate
security principal: the service runs under the app UID. It does not execute downloaded programs.
The installation sample service is closed before staging is moved, which also resets eSpeak's
process-global resource paths. The main application graph does not initialize in this service.

### Installed Android engines fail closed

[Android's TTS constructor](https://developer.android.com/reference/android/speech/tts/TextToSpeech)
may silently fall back when the selected engine cannot initialize.
[AOSP's implementation](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/speech/tts/TextToSpeech.java)
uses a system-managed connection on modern versions; wrapping `Context.bindService` would not
prevent this reliably. Before returning voices, before sending text, and after receiving audio,
the adapter checks the actual current engine against the requested package using AOSP's
read-only `getCurrentEngine` method **only when the OS permits access**. There are no hidden-API
exemptions or access-control bypasses. If the getter is unavailable, returns null, or identifies
another package, the adapter refuses synthesis. The selected package must still expose an enabled
TTS service. A service replacement receives a new package-version identity.

This is an optional compatibility adapter, not a claim of universal third-party-engine support.
Only offline, installed voices are exposed; no fallback by speaker index is allowed. The publisher
of the selected engine receives text through Android IPC and controls its behavior. Whisperbook
cannot independently attest to a third-party engine's privacy claims. No custom service protocol,
APK marketplace, arbitrary native-plugin download, or executable pack installer is introduced.

## Model-pack format v1

Add from link accepts an **HTTPS JSON description**, not a raw checkpoint URL. The exact initial
example is [`kitten-nano-en.json`](../../app/src/main/assets/model-catalogue/kitten-nano-en.json).
It contains:

- `schemaVersion`, stable `id`, `name`, immutable `version`, `minAppVersionCode`;
- `engine` and exact `runtimeVersion` (currently `sherpa-kitten`, `sherpa-onnx-1.13.4`);
- native `sampleRate`, `languages`, and voice `id` / `name` / numeric `speaker`;
- `resources`: ONNX graph, voice styles, tokenizer tokens and phonemizer directory;
- every actual file's relative `path`, `bytes` and SHA-256;
- either an HTTPS URL per file, or an `archive` with HTTPS URL, byte count, SHA-256,
  `format` (`zip` or `tar.bz2`) and root directory;
- provenance URL and license summary. Publishers must preserve full notices in their files.

Only the implemented Kitten English / 24 kHz resource layout is accepted initially. New compatible
packs can be installed from a description without releasing the app. A new runtime family needs
an application adapter or a compatible independently installed engine; arbitrary checkpoints do
not become Android-compatible by adding metadata. The included catalogue is shipped as reviewed
JSON descriptions. Added descriptions extend the local library; there is no unreviewed remote
catalogue auto-refresh or silent model update.

Identity hashes the canonical description, including all file hashes. Changed bytes, voices,
resources or parameters receive a new identity even if the publisher reuses the same version name.
Updates coexist as separate versions until the user explicitly chooses their voices and removes
an old version. Existing assignments are never automatically moved to a new version.

### Installation and recovery

Downloads and staging live in `noBackupFilesDir/whisperbook/model-packs`. The installer:

1. Validates the schema, required resources, engine compatibility and HTTPS URLs. Descriptions
   are limited to 1 MiB and model data to 1 GiB per pack / 2 GiB for the library, plus free-space
   checks and a 16 MiB reserve. Archive/file/entry counts and expansion are bounded.
2. Saves the reviewed description and downloads into a private partial directory. A later Resume
   uses byte ranges where the server supports them. A server returning a full response restarts
   that file safely. Final size and hash validation detects changed or mixed downloads.
3. Verifies the archive hash, rejects traversal, links, special files, executable extensions,
   duplicate and undeclared entries, and checks every extracted file's size and hash.
4. Loads the adapter and synthesizes a fixed public test sentence. An unusable sample or native-process failure never publishes an
   installed model. Cancellation preserves partial downloads but removes disposable staging.
5. Atomically publishes the complete version only after verification. Process death leaves partial
   data available for manual Resume; no automatic background download is started on relaunch.

Removal waits for active use, releases its runtime and removes only that pack and its partial data.
A small description remains to resolve saved voice/cache identities. Saved audiobook audio is not
deleted. Restoration reuses the same voice identity. Previously cached audio plays without the
model, provider key, or a network connection. Missing audio fails with restoration/setup guidance.

Checksums establish file integrity, **not publisher trust**. Add from link clearly distinguishes
user-supplied packs from the reviewed catalogue. All runtime code comes from the app; packs never
register custom operators, load shared libraries, execute scripts or invoke package installers.

## Credentials, networking and cost behavior

Cloud keys are AES-GCM encrypted using an app-specific Android Keystore key and stored under
`noBackupFilesDir`. Android backup and transfer remain disabled. Keys never enter Room, DataStore,
Compose saved-state, diagnostics or a URL. Key entry uses a secure window and obscured text.
Requests go only to fixed provider HTTPS endpoints, with keys in authentication headers. Requests
are not logged; provider response bodies are not exposed in errors. Disabling a provider forgets
its key, cancels active requests and preserves generated audio.

The installer follows bounded HTTPS redirects. Provider POST redirects are refused. Cloud
requests use the same bounded narration units (at most 240 characters) as local generation, plus
response size/duration limits. No private books or real keys are used in automated cloud tests.

Only an explicit rejected 429 rate-limit response is retried, at most twice, honoring a bounded
Retry-After delay. Quota/billing, authentication, model-unavailable, ambiguous network and server
failures stop generation. WorkManager and Media3 prefetch do not silently reissue a failed paid
request. Errors are shown for the affected book, and the user can resume after resolving them.
Cancellation disconnects the HTTP request; a provider may still charge for work already accepted.
Cloud requests do not use the native inference lock; per-provider slots and cache-unit locks avoid
unnecessary serialization and duplicate concurrent requests for the same unit.

The library shows locally recorded attempted request/character counts and received audio duration,
not an invented currency estimate. These are not billing statements. Provider pricing links and
spending-limit guidance are supplied. Gemini requests set `store: false`; provider policies still
apply to submitted text. Official contracts verified on 2026-09-08:

- [OpenAI speech guide](https://developers.openai.com/api/docs/guides/text-to-speech)
- [OpenAI speech model](https://developers.openai.com/api/docs/models/gpt-4o-mini-tts)
- [Gemini speech guide](https://ai.google.dev/gemini-api/docs/speech-generation)
- [Gemini interactions contract](https://ai.google.dev/api/interactions-api)

## Persistence and cache migration

There is no destructive Room migration. Existing bundled `voiceId`, `modelVersion`, English cache
schema and language suffix behavior are retained exactly. Additional IDs include provider or
engine, model/version and immutable pack fingerprint (or Android package version). The waveform
key also includes text, speaker index, speaking speed, language and normalized sample rate.
Additional-model previews include sample text and language. Unavailable descriptors remain
resolvable for offline playback. Voice changes retain the existing bounded undo mechanism.
Automatic casting stays within the explicitly chosen narrator's model/provider; cycling voices
never selects a cloud provider implicitly.

See [model provenance and license boundaries](../licenses/DOWNLOADABLE_MODELS.md) and the
[validation record](../NARRATION_VALIDATION.md) for evidence and remaining limits.
