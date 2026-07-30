# lyrebird (Android)

See the [top-level README](../README.md) for the overall architecture.

## Build & install

**Easiest:** open `android/` in Android Studio, plug in your phone (USB
debugging on), and hit Run.

**Command line** (requires the Android SDK, compileSdk 36, and JDK 17):

```sh
cd android
JAVA_HOME=$(/usr/libexec/java_home -v 17) ./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

(If `java_home` doesn't find a JDK 17, point `JAVA_HOME` directly at one —
e.g. `/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home` on an
Apple Silicon Mac with `brew install openjdk@17`.)

## Permissions, in order

The app links directly to the right Settings screen for each:

1. **Microphone** — a normal runtime permission.
2. **Draw over other apps** (`SYSTEM_ALERT_WINDOW`) — a "special access"
   permission; Android routes this to its own dedicated Settings screen,
   not the usual permission dialog.
3. **Accessibility** — also routed to its own Settings screen, with its
   own explicit warning about what accessibility services can do. lyrebird
   only uses it to call `ACTION_SET_TEXT` on the field you're dictating
   into; the description shown in that Settings screen says so.

All three are checked live in the app (re-checked whenever you come back
to it, e.g. after granting one in Settings and pressing back).

## Model

Parakeet TDT v3, int8-quantized, converted to ONNX by the
[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) project. Downloaded
once (~640MB) into the app's private files directory
(`ModelDownloader.kt`) — there's a button + progress bar in the app, no
silent background download. English + 24 other European languages;
Korean and other non-Latin/Cyrillic-script languages aren't covered — see
the top-level README for the reasoning and the fallback plan.

## Why vendored native libraries instead of a Gradle dependency

sherpa-onnx has no published Maven Central artifact. The supported
integration path is downloading prebuilt `.so` files from a GitHub release
and copying the project's Kotlin JNI wrapper in as source — which is what
`app/src/main/jniLibs/arm64-v8a/*.so` and
`app/src/main/java/com/k2fsa/sherpa/onnx/*.kt` are. That package name
(`com.k2fsa.sherpa.onnx`, not `dev.hfps.lyrebird`) has to stay exactly as
upstream ships it: JNI resolves native methods by fully-qualified name
baked into the compiled `.so`, so renaming the package would break
`System.loadLibrary("sherpa-onnx-jni")` without recompiling the native
library ourselves.

Only `arm64-v8a` is vendored (real phones; not the emulator ABIs) to keep
the APK size sane — see `abiFilters` in `app/build.gradle.kts`.

## Stack

- **Kotlin**, single-module Gradle project
- **sherpa-onnx** (ONNX Runtime under the hood) — on-device ASR, vendored
  as described above
- **Jetpack Compose** (Material 3) — the one screen (onboarding + history)
- **OkHttp** — model download only
- **Apache Commons Compress** — the model ships as `.tar.bz2`;
  `java.util.zip` has no bzip2 support, so this is what actually extracts
  it (pure Java, no native code of its own)
- **`AudioRecord`** — mono 16kHz PCM capture while the bubble is held
- **`AccessibilityService`** — text insertion into the focused field
- **org.json** — the history file; no database, it's a scrollback list

## Gotchas

- **Foreground service type is `microphone`.** Android 14+ enforces that
  a declared type match what the service actually does; recording without
  it (or without the `FOREGROUND_SERVICE_MICROPHONE` permission) will be
  refused at runtime.
- **The bubble uses `FLAG_NOT_FOCUSABLE`.** Without it, the overlay would
  steal input focus from whatever app is behind it the moment it's drawn,
  which would both look wrong and confuse the accessibility service's
  "what's focused" query.
- **The bubble is a four-gesture state machine** (`OverlayService.handleTouch`):
  a quick tap opens a submenu (history, stop); down-then-move-immediately
  drags (snaps to the nearest edge on release); down-then-hold-still for
  150ms starts recording, locked in place so small tremor doesn't cancel
  it; while recording, sliding sideways past 100dp cancels it, same as
  WhatsApp's voice-note gesture.
- **The model auto-unloads after 10 minutes idle** (`IDLE_UNLOAD_MS` in
  `OverlayService`) to free the RAM it holds while the bubble is up but
  not being used, and reloads on the next recording — the first dictation
  after a long idle period may briefly fail with "model still loading" if
  you speak before the reload finishes.
