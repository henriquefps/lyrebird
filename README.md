# lyrebird

A minimal, fully local Android dictation bubble. Hold the floating mic
anywhere — any app, any keyboard — speak, release; the transcribed text
gets typed into whatever field is focused. Named for the bird famous for
reproducing sounds it hears with uncanny accuracy.

Sibling of [quill](../quill), [parrot](../parrot), and [magpie](../magpie):
same "small, local, no cloud" ethos, this time for Android. Parrot's
question — "can this exist on Android too?" — is what this answers.

## How it works

- **A floating bubble, not a keyboard.** `SYSTEM_ALERT_WINDOW` draws a
  small draggable button on top of every app. Your regular keyboard (Gboard,
  SwiftKey, whatever) stays exactly as it is — the bubble is an addition,
  not a replacement. Hold it to record, release to transcribe and insert;
  drag it to reposition (the two gestures are disambiguated by movement
  threshold, same trick chat-head-style overlays use).
- **Text insertion via Accessibility, on purpose.** Getting transcribed
  text into the focused field of *another* app needs
  `AccessibilityNodeInfo.ACTION_SET_TEXT` — that's the actual, documented
  purpose of Android's accessibility API, not a workaround. (Contrast with
  magpie's background-clipboard-read attempts, which relied on an
  undocumented exemption that turned out not to work — this is different:
  a first-class, designed-for-this feature.)
- **Parakeet TDT v3, on-device, via sherpa-onnx.** The same model
  quill/parrot/magpie use on the Mac, but Core ML (FluidAudio) doesn't
  exist on Android, so there's a different runtime underneath: sherpa-onnx
  (ONNX Runtime). There's no Maven Central artifact for it — integration is
  vendored prebuilt `.so` files (`app/src/main/jniLibs/arm64-v8a/`) plus
  the project's thin Kotlin JNI wrapper, copied in as source under
  `com.k2fsa.sherpa.onnx` (that package name is load-bearing: JNI native
  method resolution is name-based, so it can't be renamed without
  recompiling the `.so`). The ~640MB int8 model itself downloads on first
  use, same pattern as quill/magpie's Parakeet — see `ModelDownloader.kt`.
- **English + 24 other European languages; not Korean.** Same limitation
  discussed for magpie — Parakeet v3's vocabulary is Latin/Cyrillic script
  only. If Korean (or another non-covered language) becomes a requirement
  here, the plan is the same fallback considered for magpie: Whisper,
  which has real Android dictation precedent
  ([whisperIME](https://github.com/woheller69/whisperIME)).
- **History, locally.** Every transcription is appended to a flat
  JSON file (`HistoryStore.kt`) — no database, it's just a scrollback list.
  Visible from the main app; tap an entry to copy it back to the clipboard.

## Setup

1. Open `android/` in Android Studio (or build from the command line — see
   [android/README.md](android/README.md)) and install onto your phone.
2. Open the app and grant, in order: microphone, "draw over other apps",
   and accessibility (the app links straight to each Settings screen).
3. Download the model (~640MB, Wi-Fi recommended) — one button, one time.
4. Tap **Start floating mic**. The bubble appears; hold it anywhere to
   dictate.

## Repo layout

```text
lyrebird/
└── android/   Kotlin/Gradle — the whole app (no separate host/client split; unlike magpie, everything lives on the phone)
```

## License

GPLv3 — see [LICENSE](LICENSE).
