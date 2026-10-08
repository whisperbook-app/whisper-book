# Additional speech artifacts

Reviewed on 2026-09-08. Bundled Supertonic remains the offline default. Model weights below are
downloaded only on request and are not added to APK assets.

## Initial catalogue: Kitten Nano 0.8 FP32, English

- Upstream weights/config: <https://huggingface.co/KittenML/kitten-tts-nano-0.8-fp32>
- Runtime conversion: <https://github.com/k2-fsa/sherpa-onnx/tree/v1.13.4/scripts/kitten-tts/v0_8>
- Exact archive: <https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kitten-nano-en-v0_8-fp32.tar.bz2>
- Archive size: 63,815,222 bytes. Installed files: 78,049,671 bytes.
- FP32 ONNX weights: 56,768,002 bytes. Voice styles: 3,276,800 bytes. Native output: 24 kHz.
- All 360 regular-file hashes and the archive hash are pinned in the catalogue description.
  The manifest is authoritative for the exact list; the count is verified by the audit script.
- Voice order follows sherpa's converter: Jasper, Bella, Bruno, Luna, Hugo, Rosie, Leo, Kiki.
  These aliases are confirmed by the upstream model configuration.
- The archive includes the upstream Apache-2.0 model license. Its eSpeak NG phonemizer resources
  have separate GPL-3.0-or-later terms; the Apache notice must not be treated as covering eSpeak.
- FP32 was selected because upstream explicitly reports issues with the smaller Nano INT8 release.

## Runtime and distribution obligations

The pinned Android sherpa AAR is now used by the app. Original SHA-256:
`03f9c4df965f21c71269365a7951a7f23b5696fddd093fa318c80d65550ab780`.
It includes ONNX Runtime 1.27.0 and the eSpeak NG functionality needed for Kitten phonemization.
The build isolates its native runtime name; see the architecture guide for the deterministic
transformation. The original AAR is preserved unmodified in `app/libs`.

- sherpa-onnx code: Apache-2.0, source at <https://github.com/k2-fsa/sherpa-onnx/tree/v1.13.4>.
- ONNX Runtime: MIT; the existing direct Android 1.28.0 artifact remains separately included.
- eSpeak NG: GPL-3.0-or-later, <https://github.com/espeak-ng/espeak-ng> and the retained [COPYING notice](espeak-ng-COPYING).
- Apache Commons Compress 1.28.0: [Apache-2.0 license](commons-compress-1.28.0-LICENSE.txt) and [NOTICE](commons-compress-1.28.0-NOTICE.txt), <https://commons.apache.org/proper/commons-compress/>.

**Release limitation:** combining the eSpeak-bearing native runtime with the app raises GPL
redistribution obligations. Whisperbook's current first-party PolyForm Noncommercial terms do
not themselves grant recipients the rights required for a combined GPL distribution. This task
implements and validates the local feature; it does not publish a distributable release or
change the first-party license. Before distribution, the owner must resolve compatible licensing
for the combined app or replace/isolate the GPL runtime appropriately, and supply required notices
and corresponding source. Do not describe this implementation as commercially cleared.

## Research candidates, not catalogue entries

| Candidate | Why it is not offered yet |
| --- | --- |
| Kitten Nano INT8 / Micro / Mini | Each exact artifact needs its own runtime, voice and quality validation; Nano INT8 has reported issues |
| Kokoro 82M | Separate adapter, mobile conversion, voice resources and device measurements needed |
| Piper French | Voice-specific terms vary; the suggested French source carries AGPL and extra voice-use conditions |
| Pocket TTS | Separate runtime and exact conversion/license review required; prior isolated benchmarks do not certify a new pack |
| T5Gemma-TTS | Large desktop-oriented models and noncommercial weight/codec conditions; not a supported Android pack |

A user-supplied model description is not a claim that Whisperbook verified the publisher's license
or model quality. The installation screen shows its provenance and license declaration before
fetching weights, and runtime verification is limited to technical compatibility and a short sample.
