# Narration plugin validation — 2026-09-08

Scope: Whisperbook 0.7.0 (version code 8), branch `feat/narration-plugins`. This record covers local
implementation and validation, not publication or commercial licensing clearance.

## Completed checks

- **259 JVM tests, zero failures.** Includes strict model descriptions, interrupted installation,
  cancellation, resume after installer restart, hash failures, unsafe archive paths, storage limits,
  removal without audiobook deletion, legacy cache identity, engine routing, cloud cancellation,
  bounded rate-limit retries, sanitized provider errors and request/response contracts.
- **42 selected Android tests, zero failures**, API 36 arm64 emulator (`Wisper_API_36`). Covers the
  speech library, key/voice consent UI, preparation stages, progressive queue generation, per-book
  cast/language isolation, chapter continuation, preview reuse, MP3 export, database migrations,
  repository changes, language settings and explicit voice-change scopes.
- **Lint: zero errors, 31 warnings.** The model installer intentionally uses conservative free-space
  checks; lint suggests counting reclaimable cache via StorageManager. Other warnings are retained
  project/library warnings. One pre-existing API-27 navigation-bar theme attribute was removed
  from the API-26 base theme. Lint's Kotlin analyzer failed under simultaneous build analysis;
  running lint separately with one worker succeeded without suppressing checks.
- **Debug and minified release APKs build.** The minified APK also completed a real Kitten
  installation sample through its normal UI. Production signing is not changed.
- **Catalogue integrity:** the actual 63,815,222-byte upstream archive and all 360 regular files
  match the checked-in SHA-256 manifest; installed resources total 78,049,671 bytes. The eight
  speaker indices were checked against the upstream converter and voice-alias configuration.
- **Visual inspection:** model library and provider sections on the emulator. Providers default
  off, source/license and model size are visible, and cloud setup requires a key plus explicit
  sharing/cost consent. Consent tests use fake credentials and never enable a live provider.

## Import identity and cache preservation

`ModelPackInstallerTest.differentContentCannotReuseSameNamedModelVoiceIdentity` installs two
manifests with identical engine, model ID and version strings but different ONNX bytes and hashes.
Both immutable installations remain intact, with distinct full-fingerprint voice IDs and distinct
passage cache keys. Canonical JSON formatting changes alone retain identity. The separate corrupt
file test proves that bytes which do not match the declared hash never reach the native runtime.
The fingerprint is derived from the full description, including every file hash, and installation
verifies those hashes before making a voice available.

## Real added-model pipeline

A debug regression run removed and reinstalled Kitten Nano through the production library,
then generated the fixed public sentence “A little voice can tell a wonderful story.” with all
eight voices. Approximate emulator observations (not phone performance estimates):

| Voice | Generation time | Audio duration |
| --- | ---: | ---: |
| Jasper, first use | 4,066 ms | 3,245 ms |
| Bella | 1,517 ms | 4,274 ms |
| Bruno | 1,024 ms | 2,964 ms |
| Luna | 1,272 ms | 3,269 ms |
| Hugo | 1,029 ms | 2,802 ms |
| Rosie | 1,186 ms | 3,570 ms |
| Leo | 1,178 ms | 3,909 ms |
| Kiki | 690 ms | 3,166 ms |

All outputs were non-silent mono PCM16 at 44,100 Hz after normalization. A two-character synthetic
book emitted progressive ready segments, preserved its two chosen voices, reached Media3's ended
state, replayed with synthesis deliberately unavailable, and exported a 63,730-byte MP3 using the
cached WAV files. Bundled Supertonic synthesis also succeeded in the same app session. A final run against the
completed debug build again passed all 42 selected tests in 64.709 seconds.

An intentionally invalid ONNX model exercised native-process death: the request failed while the
reader process and voice catalogue remained alive. This deliberate failure is expected in that
test's native crash log; it is not evidence of a clean invalid-model native runtime. Kitten uses a
private secondary process with bounded IPC, death handling and cancellation. It is crash
containment under the app UID, not a security sandbox for hostile native exploits.

`missingSelectedAndroidEngineCannotUseTheSystemDefault` also passed. The selected Android service
must be verifiable before any synthesis; an unavailable OS identity getter fails closed. Universal
compatibility with third-party speech engines has not been established.

## Release runtime smoke

**Passed through the normal app UI**, using a locally development-signed release APK with
`android:debuggable=false`, minification and resource shrinking enabled. The user-facing library
downloaded the Kitten pack, loaded its native runtime in `:pack_speech`, generated the fixed public
installation sentence, validated duration above 500 ms and non-silent PCM, and displayed
“Kitten Nano is ready.” The normal narrator picker then generated a fresh Kitten Jasper preview
from the installed directory and entered media playback. Both paths invoke the concrete JNI
cancellation callback after shrinking.
No extra keep rules were added to disable application optimization for the smoke test.

- APK package/version: `com.whisperbook.app`, 0.7.0 / 8.
- APK size: 274,775,671 bytes.
- SHA-256: `19bbca70ccded2b3a41f563c2eebde7f87aa62e9ba313ffcc4a459304b9d43b9`.
- The local Android development keystore was supplied through the existing environment-based
  signing options. No production keystore or signing setting was changed; nothing was published.

A separate experiment with minified instrumentation failed in the AndroidX test runner before
application code (`androidx.tracing.Trace` was removed). That is not counted as a successful
instrumentation run. The release evidence above comes from the actual application UI; the 42
instrumentation regression tests are the debug variant. Temporary test-variant/dependency changes
from that experiment were removed.

## Reproduction

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest :app:assembleRelease
./gradlew :app:lintDebug --no-parallel --max-workers=1
python3 scripts/audit_model_catalogue.py --archive /path/to/kitten-nano-en-v0_8-fp32.tar.bz2
```

Run `SpeechLibraryAndroidTest` on an arm64 emulator/device to exercise the real download/runtime.
The optional instrumentation argument `reinstall=true` removes only the test's downloaded Kitten
model and installs it again. It does not delete audiobook audio. The invalid-native-model test
uses a disposable staging directory; the credential test uses a visibly fake key and skips an
already configured provider. UI consent tests do not save a key or call speech services.

For the release UI smoke, supply the existing `WHISPERBOOK_KEYSTORE_*` /
`WHISPERBOOK_KEY_ALIAS` environment variables with a local **test** keystore and build
`:app:assembleRelease`. Install that APK, open Settings → Voice library, download Kitten and
wait for its ready state. That ready state is published only after actual native sample synthesis
and output validation. Production signing and shrinking settings remain unchanged.

## Limits

- OpenAI and Gemini were validated with injected transport responses and fake keys, not paid live
  requests. Real-key access, provider quotas, latency, pronunciation and API model availability
  still require an explicit user-run provider test. Failed/ambiguous paid requests are not silently
  retried by WorkManager or Media3 prefetch.
- There are no physical-phone, long-book endurance, battery or subjective listening-quality
  claims. Emulator timings include warm-up and host/build contention. The native callback fixture
  only proves callback compatibility and cancellation visibility, not a long-running phone test.
- HTTP download recovery is implemented with validated byte ranges. Interrupted-install recovery
  was exercised using deterministic injected downloads; the real upstream archive was downloaded
  successfully, but real-network loss at every byte offset has not been simulated.
- The eSpeak-bearing runtime has GPL obligations which conflict with the current first-party
  licensing for a combined redistribution. See [artifact/licensing review](licenses/DOWNLOADABLE_MODELS.md).
  A separate process alone does not settle those licensing obligations. No release was published.
