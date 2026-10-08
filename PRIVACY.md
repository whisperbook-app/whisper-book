# Whisperbook privacy

Whisperbook works offline with its included Supertonic 3 voices. Optional downloads and cloud
voices are available only through choices you make in Voice library and a book's narration setup.

- Imported books, extracted text, cast assignments, generated audio and playback checkpoints are
  stored privately on your device. Importing, parsing and OCR do not upload your book.
- Downloading a model contacts its publisher over HTTPS. The publisher receives normal connection
  information such as your IP address. No book text is included in a model download.
- Choosing OpenAI or Gemini narration sends the selected passages or preview sample to that
  provider with your API key. You must enable the provider and accept this before choosing its
  voices. Provider terms and privacy policies apply, and your account may be charged.
- Cloud narration has no silent fallback. A network, credential or quota error stops generation;
  completed audio remains available offline. Cancelling a request cannot reverse work the provider
  has already accepted or charges already incurred.
- Keys are encrypted with Android Keystore and kept in storage excluded from backups. Key fields
  are obscured, excluded from saved screen state and protected against screenshots. Keys are not
  included in diagnostics, model descriptions, book databases or request URLs. Disable & forget
  key removes the saved credential and cancels active requests for that provider.
- Gemini requests disable retrievable interaction storage with `store: false`; this does not
  replace the provider's data-use policies. OpenAI requests use its speech endpoint directly.
- Android speech engines receive text through Android's speech service. Whisperbook exposes only
  voices the engine marks as installed/offline, verifies the selected engine, and does not switch
  to another service if verification fails. The engine publisher controls its own implementation;
  use installed engines you trust.
- The APK includes INTERNET and ACCESS_NETWORK_STATE for these optional features. Cleartext HTTP
  remains disabled. Android backup and device-to-device transfer remain disabled for app data.
- Whisperbook has no developer-provided shared API key, account requirement, advertising SDK,
  analytics service, telemetry upload or automatic remote catalogue refresh.
- Local cloud activity counters contain only counts and received audio duration. They are not a
  bill or an exact price estimate. Check your provider account for pricing and spending limits.

The system document picker grants access only to selected files. Removing a downloaded model or
forgetting a cloud key preserves generated audiobook audio. Removing a book, clearing app data,
or uninstalling removes the applicable private files, not your original external document.
Password-protected or DRM-protected publications are not bypassed.

[OpenAI data controls](https://developers.openai.com/api/docs/guides/your-data) ·
[Gemini API terms](https://ai.google.dev/gemini-api/terms) ·
[Engine and model architecture](docs/architecture/NARRATION_PLUGINS.md)
