# Architecture

What talks to what. See the [top-level README](../README.md) for what the app does and
[android/README.md](README.md) for building it.

## Components

| File | Responsibility |
|---|---|
| `MainActivity.kt`, `Screens.kt` | The app: home (floating mic switch, permissions, settings list) and one screen per setting (transcription, Gemini key, vocabulary, mic and silence, memory, history). hfps grouped pages from `:core:designsystem`. |
| `OverlayService.kt` | Foreground service (type `microphone`) that owns the overlays: the bubble, the live caption, the fallback card and the long-press menu. Shows the bubble only while the keyboard is open; loads and releases the offline model. |
| `Overlays.kt` | The Compose overlays (caption, fallback card, menu) and the lifecycle owner a `ComposeView` needs outside an Activity. |
| `LyrebirdAccessibilityService.kt` | Reports where the keyboard is (`TYPE_INPUT_METHOD` window) and inserts text: clipboard + `ACTION_PASTE` at the field's cursor, `ACTION_SET_TEXT` only as a checked fallback. |
| `AudioRecorder.kt` | Mono 16 kHz PCM in 100 ms chunks, handed to the dictation as they arrive. |
| `Dictation.kt` | One dictation: Silero VAD on every chunk (auto-stop and phrase splitting), phrases to the engine or audio to the live session, the final text. |
| `TranscriptionEngine.kt` | The engine interface: `LocalTranscriptionEngine` (sherpa-onnx offline recognizer) and `GeminiCloudEngine` (`gemini-transcribe-1`). |
| `GeminiLiveSession.kt` | One streaming session with `gemini-transcribe-live-1` over the Live API WebSocket. |
| `HistoryStore.kt`, `Wav.kt` | History as a JSON file, each entry with its WAV recording (kept 7 days). |
| `EngineSettings.kt`, `BubbleSettings.kt`, `SelectedModel.kt` | Settings in SharedPreferences; the Gemini key encrypted with an Android Keystore AES key. |
| `EngineStats.kt` | Measured model memory, load time and transcription time for the Memory screen. |
| `ModelCatalog.kt`, `ModelDownloader.kt`, `ModelDownloadService.kt` | The offline models and their one-time download. |

## Dictation flow

```mermaid
sequenceDiagram
    participant U as User
    participant AS as AccessibilityService
    participant OS as OverlayService
    participant D as Dictation
    participant E as Engine / Live session
    participant H as HistoryStore

    AS->>OS: keyboard open (top y)
    OS->>OS: show bubble above it, preload offline model
    U->>OS: tap bubble
    OS->>D: start (recorder streams 100 ms chunks)
    loop every chunk
        D->>D: Silero VAD
        D->>E: phrase at each pause (offline, Transcribe 1) or audio (Live)
        E-->>OS: caption text
    end
    D-->>OS: silence after speech (or tap) = stop
    OS->>D: finish(whole recording)
    D-->>OS: final text (redone in batch if a phrase or the live session failed)
    OS->>H: save text + recording
    OS->>AS: insertText
    alt not inserted
        OS->>U: fallback card (Copy, Insert again)
    end
```

## Insertion

`ACTION_SET_TEXT` replaces the whole field, and many fields (WebViews, Flutter, Compose, chat apps) report their
text partially or not at all, so building "old text + dictation" from `node.text` lost what was there. lyrebird
puts the text on the clipboard and sends `ACTION_PASTE` to the focused field, which inserts at its own cursor.
Details that matter:

- The paste is sent 250 ms after the clip is set: Chrome and WebViews learn about a new clip asynchronously and a
  paste right away pastes nothing. If the field is unchanged afterwards, it pastes once more (safe: nothing was
  inserted).
- A WebView exposes its fields to accessibility only once its tree is built; the service touches the tree when the
  keyboard opens and retries finding the focused field for 1.5 s.
- A space is added before or after the dictation when the cursor touches a word.
- `ACTION_SET_TEXT` is used only when paste is refused and the field reports a real cursor, and it is undone if the
  old text did not survive.
- Whatever happens, the text was saved to history first; a failure shows the fallback card.

## Model lifecycle

The offline model (~680 MB in memory for Parakeet) loads on a background thread when the keyboard opens and is
released `UNLOAD_AFTER_MS` (2 minutes) after the last dictation or after the keyboard closes. A dictation started
while it loads records anyway: phrases wait for the load. `LocalTranscriptionEngine` methods are synchronized; its
`isReady` is not, so the main thread never waits on a load.

## Touch gestures

`OverlayService.handleTouch`: a tap starts or stops; moving past 10 dp drags (on release it snaps to the nearest
edge and remembers the side and the height above the keyboard); holding 500 ms without moving opens the menu.
