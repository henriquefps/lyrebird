# Architecture

What talks to what. See the [top-level README](../README.md) for what the app does and
[android/README.md](README.md) for building it.

## Components

| File | Responsibility |
|---|---|
| `MainActivity.kt`, `Screens.kt` | The app: home (floating mic switch, permissions, settings list) and one screen per setting (transcription, Gemini key, mic and silence, appearance, dictionary, memory, history). hfps grouped pages from `:core:designsystem`. |
| `DictationCore.kt` | The dictation both ways share: one engine (the offline model is loaded once, preloaded when either keyboard opens and released 2 minutes after), one recording at a time, the dictionary applied, every phrase saved to history before its UI inserts it, the recording attached at the end, screen-off stop, learning counts. The UI that started a dictation is its `Client`. |
| `OverlayService.kt` | Foreground service (type `microphone`) that owns the overlays: the bubble, the live caption, Undo, the learn prompt, the fallback card and the long-press menu. Shows the bubble only while a keyboard other than lyrebird's is open (not over lyrebird's own screens); inserts phrase by phrase, one at a time, through the accessibility service. |
| `LyrebirdIme.kt`, `KeyboardPanel.kt` | The voice keyboard (`InputMethodService`, `imeSubtypeMode="voice"`, `res/xml/method.xml`): composing text while a phrase is heard, `commitText` at each pause, Undo by `deleteSurroundingText` when the text before the cursor is still the phrase (disabled while a phrase is pending), New line committed at once, backspace with repeat, space, back to the previous keyboard. The panel is Compose, in the overlays' palette. |
| `EditWatch.kt` | The keyboard's learning: the dictated span and the text around it, read through the input connection at each insertion and whenever the keyboard looks at the field again; `correctionsBetween` when it ends. |
| `Overlays.kt` | The Compose overlays (bubble disc, caption, Undo, learn prompt, fallback card, menu) in the palette chosen for them, and the lifecycle owner a `ComposeView` needs outside an Activity. |
| `LyrebirdAccessibilityService.kt` | Reports where the keyboard is (`TYPE_INPUT_METHOD` window) and inserts text: clipboard + `ACTION_PASTE` at the field's cursor, `ACTION_SET_TEXT` only as a checked fallback. Remembers the last insertion to undo it exactly, and watches its field for corrections. |
| `Dictionary.kt` | Replacements and the user's words (JSON file), `applyReplacements` and `correctionsBetween` (the word diff that learns). |
| `ShareActivity.kt`, `SharedAudio.kt`, `AudioDecoder.kt` | "Transcribe" in the share sheet: copies, decodes (MediaCodec) to 16 kHz mono, splits at pauses (VAD), transcribes in order, saves to history. |
| `AudioRecorder.kt` | Mono 16 kHz PCM in 100 ms chunks, handed to the dictation as they arrive. |
| `Dictation.kt` | One dictation: Silero VAD on every chunk (phrase splitting, and a pause of the set length hands the text said so far over for insertion), phrases to the engine or audio to the live session. New line hands over what was said so far plus `\n` once the phrases being transcribed (or still being said) are back; it reports whether anything is pending (Undo waits) and each chunk's RMS (the level meter). |
| `TranscriptionEngine.kt` | The engine interface: `LocalTranscriptionEngine` (sherpa-onnx offline recognizer, one shared instance, Parakeet with hotwords) and `GeminiCloudEngine` (`gemini-transcribe-1`). |
| `GeminiLiveSession.kt` | One streaming session with `gemini-transcribe-live-1` over the Live API WebSocket. |
| `HistoryStore.kt`, `Wav.kt` | History as a JSON file, each entry with its WAV recording (kept 7 days). |
| `EngineSettings.kt`, `BubbleSettings.kt`, `SelectedModel.kt` | Settings in SharedPreferences (the overlays' palette, size, side and opacity in `BubbleSettings`); the Gemini key encrypted with an Android Keystore AES key. |
| `EngineStats.kt` | Measured model memory, load time and transcription time for the Memory screen. |
| `ModelCatalog.kt`, `ModelDownloader.kt`, `ModelDownloadService.kt` | The offline models and their one-time download. |

## Dictation flow

```mermaid
sequenceDiagram
    participant U as User
    participant AS as AccessibilityService
    participant OS as OverlayService + DictationCore
    participant D as Dictation
    participant E as Engine / Live session
    participant H as HistoryStore

    AS->>OS: keyboard open (top y)
    OS->>OS: show bubble above it, preload offline model
    U->>OS: tap bubble
    OS->>D: start (recorder streams 100 ms chunks)
    loop every chunk
        D->>D: Silero VAD
        D->>E: phrase at each short pause (offline, Transcribe 1) or audio (Live)
        E-->>OS: caption text (dictionary applied)
        opt a pause of the set length after speech
            D-->>OS: text said since the last insertion
            OS->>H: save (this dictation's entry)
            OS->>AS: insertText (queued, one at a time), then Undo for 5 s
        end
    end
    U->>OS: tap again (or keyboard closes, screen off)
    OS->>D: finish: the last phrase
    OS->>H: recording attached to the entry
    AS-->>OS: corrections made in the dictated span (word diff) → ask once, or apply after two
```

## The keyboard

- Insertion goes through the `InputConnection`, so it needs no clipboard or accessibility. The caption is the
  composing text (with the spaces it will have); at the pause it is cleared and the phrase committed in one batch
  edit, with `spaceAround` deciding the spaces from the characters around the cursor (the same rule as the bubble).
- Each phrase is pushed on an Undo stack kept by the process (switching keyboards unbinds the service, and coming
  back to the field should still undo). Undo removes the last one only if `getTextBeforeCursor` is exactly it.
- A dictation belongs to the editor it started in (a counter bumped on every non-restart `onStartInput`): a phrase
  that arrives after focus moved, or after the keyboard was switched away, goes to the clipboard with a toast
  instead of into another field. Undo and learning key the field by package, id, name, input type and hint, and
  check the text anyway.
- Learning reads the whole field (text before + selection + after, up to 10,000 characters each side) at each
  insertion and on `onUpdateSelection`. Edits made with the other keyboard are seen when the user switches back
  to lyrebird in the same field within 90 s; the prompt shows in the panel then. Fields with
  `IME_FLAG_NO_PERSONALIZED_LEARNING` are not learned from.
- The current input method may record audio while it is shown (Android's audio policy treats it like the app in
  front), so the keyboard needs no foreground service of its own.

## Insertion (floating mic)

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

## Undo and learning

- Each insertion records the field, the text as pasted (spaces included) and where it starts. Undo selects exactly
  that range, checks the selection took and the text is unchanged, then cuts it. Chrome and WebViews take the
  selection but ignore `ACTION_CUT`; for a field that read exactly "old text + dictation" right after the paste
  (so it reports all of its text), the expected text is set instead and checked. Anything else: a toast, and the
  field is left alone.
- The same field is read every 0.7 s while the dictation goes on and until 20 s pass without change (90 s at most)
  after it ends. Phrases pasted right after each other grow one watched span, so the next phrase is never taken
  for an edit. The last reading where the text around the span was unchanged is diffed word by word against what
  was dictated (`correctionsBetween`): substitutions of up to three words become "heard → write" candidates.
- A candidate seen once asks "Always replace X with Y?"; seen twice it applies by itself. Manual entries apply at
  once.

## Touch gestures

`OverlayService.handleTouch`: a tap starts or stops; moving past 10 dp drags (on release it snaps to the nearest
edge and remembers the side and the height above the keyboard); holding 500 ms without moving opens the menu.
