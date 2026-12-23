# lyrebird (Android)

See the [top-level README](../README.md) for what the app does and [ARCHITECTURE.md](ARCHITECTURE.md) for how.

## Build and install

Requires JDK 17 or newer and the Android SDK with platform 37.

```sh
cd android
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Permissions, in order

The voice keyboard needs only the microphone and to be turned on in the system's keyboard list. The floating mic
needs all three:

The home screen links to each Settings screen and re-checks every time you come back.

1. **Microphone**: a normal runtime permission, used only while the mic is recording.
2. **Display over other apps** (`SYSTEM_ALERT_WINDOW`): the bubble, the live caption, the fallback card.
3. **Accessibility**: to know when the keyboard is open and to paste the dictated text into the focused field.
   The service listens only to window changes.

## Models

- **Parakeet TDT v3, int8** (default), converted to ONNX by sherpa-onnx: Portuguese, English and 23 other
  European languages, including mixed in one dictation. About 640 MB, downloaded once into the app's files dir.
- **Whisper Turbo** for Korean.
- **Silero VAD** (`app/src/main/assets/silero_vad.onnx`, 630 KB, MIT): voice activity detection for inserting at pauses and
  phrase splitting, bundled.
- **Gemini**: `gemini-transcribe-live-1` and `gemini-transcribe-1`, with the user's own API key.

## Why vendored native libraries

sherpa-onnx has no Maven Central artifact. The supported integration is the prebuilt `.so` files of a release
(`app/src/main/jniLibs/arm64-v8a/`, v1.13.4, which include the VAD) plus the project's Kotlin JNI wrapper copied as
source under `com.k2fsa.sherpa.onnx`. That package name has to stay as shipped: JNI resolves native methods by
fully qualified name. Only `arm64-v8a` is vendored; x86_64 emulators run it through their ARM translation, slowly.

## Design

The UI follows the hfps kit (violet palette, Inter, Phosphor icons, grouped pages), in `:core:designsystem`. The
overlays (bubble, caption, cards) take any of the five hfps palettes, chosen in Appearance (`HfpsPalette`).
Tokens and icons are generated, never edited by hand:

```sh
scripts/theme/generate.sh            # the five palettes' tokens + HfpsPalettes.kt (+ window colours, violet)
python3 scripts/icons/generate_icons.py --names scripts/icons/icons.txt \
  --package dev.hfps.lyrebird.designsystem.icons \
  --out android/core/designsystem/src/main/kotlin/dev/hfps/lyrebird/designsystem/icons
```

(run from the repo root; add `--check` to verify instead of writing).

UI strings are in `values/strings.xml` and `values-pt-rBR/strings.xml`; the app follows the system language and
the system light or dark mode.

## Testing on an emulator

Emulators have no usable microphone. A debuggable build plays `files/test-input.wav` (16 kHz mono PCM16) instead
of the mic when that file exists:

```sh
adb push speech.wav /data/local/tmp/test-input.wav
adb shell "run-as dev.hfps.lyrebird sh -c 'cat /data/local/tmp/test-input.wav > files/test-input.wav'"
```

The dictation test runs the real VAD, so it needs a device. Use an emulator: Gradle uninstalls the app, and its data,
when it ends.

```sh
ANDROID_SERIAL=emulator-5554 ./gradlew :app:connectedDebugAndroidTest
```

## Gotchas

- **Foreground service type `microphone`.** Android 14+ requires it to record from a service, and the service must
  be started while the app is in front (the home screen's switch does that).
- **Overlays never take focus** (`FLAG_NOT_FOCUSABLE`), so the field below keeps its cursor and the keyboard stays.
- **Overlays that let touches through are capped at 80 % opacity** by Android, so the caption is touchable (it
  covers only itself).
- **Pasting shows the system's "pasted from your clipboard" notice** on Android 12+, and the dictated text stays
  on the clipboard.
- **The service gets no focus or text events** (privacy: only window changes), so its node cache can go stale. Avoid
  `rootInActiveWindow` and friends in hot paths: a cached tree makes `findFocus` return the wrong field.
- **Gboard drops its window for about a second after a paste** (the clipboard chip): a dictation ends on keyboard
  close only after 2.5 s, and the edit watch tolerates 3 s without focus.
- **Chrome and WebViews ignore `ACTION_CUT`** on a selection: undo there selects the dictation, checks it, and sets
  the exact expected text, only for fields that reported their whole text when the dictation went in.
- **Hotwords need the model's `bpe.vocab`.** Downloads from older versions lack it: the app fetches just that file
  (checked against its SHA-256) and runs without hotwords until it is there. With `modelingUnit = "bpe"` and no
  vocabulary, sherpa-onnx logs "Errors found in config!" and returns no recognizer instead of throwing, and the next
  call crashes natively, so `LocalTranscriptionEngine` checks the native handle and fails with a message.
- **Silero reports speech about 0.35 s late after a pause**, which cut the first word of every phrase after one.
  Phrases (and shared-audio parts) get 0.3 s of the audio before them (`Dictation.PRE_ROLL_SAMPLES`).
- **Chromium commits a whitespace-only composition** instead of replacing it: the keyboard shows no composing
  text until the caption has words (a New line pressed first waits in the caption).
- **Under the keyboard, Android draws its own back and switcher buttons** (gesture navigation included): the panel
  pads by `WindowInsets.systemBars`, not `navigationBars` (half the height), and sets light navigation bar
  appearance in light mode so the buttons stay visible.
- **Gboard's long press on space opens the keyboard list only with two or more Gboard languages**; with one it
  types spaces. The button under the keyboard always works.
- **`adb shell ime set` leaves no previous keyboard**: "back" falls back to the next one in the list.
- **`uiautomator dump` disturbs the service's view of focus and the keyboard** while it runs; read logs instead when
  testing undo and learning.
