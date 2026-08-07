# Architecture

Component responsibilities and the runtime flows that connect them. See the
[top-level README](../README.md) for *why* each piece exists and
[android/README.md](README.md) for build/setup/stack — this doc is just the
"what talks to what."

## Components

| File | Responsibility |
|---|---|
| `MainActivity.kt` | Onboarding screen (Compose): permission checks, model download UI, history list. Starts/stops `OverlayService`. |
| `OverlayService.kt` | Foreground service owning the floating bubble: the touch-gesture state machine, recording lifecycle, idle model unload. |
| `AudioRecorder.kt` | Push-to-talk mic capture (`AudioRecord`, mono 16kHz PCM16 → normalized `FloatArray`). |
| `TranscriptionEngine.kt` | Owns the sherpa-onnx `OfflineRecognizer` (Parakeet TDT v3, int8). Lazy-loaded, resident until released. |
| `ModelDownloader.kt` | One-time download + extraction of the ~640MB model into the app's files dir. |
| `LyrebirdAccessibilityService.kt` | Inserts text into whatever field is focused in the foreground app, via `ACTION_SET_TEXT`. Exposes itself as a singleton (`instance`) so `OverlayService` can reach it. |
| `HistoryStore.kt` | Flat JSON file of past transcriptions (`org.json`, no database). |

## Dictation flow

```mermaid
sequenceDiagram
    participant U as User
    participant OS as OverlayService
    participant AR as AudioRecorder
    participant TE as TranscriptionEngine
    participant AS as LyrebirdAccessibilityService
    participant HS as HistoryStore

    U->>OS: hold bubble (150ms)
    OS->>AR: start()
    Note over AR: captures PCM16 on a<br/>background thread
    U->>OS: release
    OS->>AR: stop() → FloatArray samples
    OS->>TE: transcribe(samples)  [background thread]
    TE-->>OS: text
    OS->>HS: add(text)
    OS->>AS: insertText(text)
    AS-->>OS: inserted? (true/false)
    alt not inserted
        OS->>U: toast "Couldn't insert…"
    end
```

`TranscriptionEngine.transcribe` and `AudioRecorder` capture both run off the
main thread; `OverlayService` posts back to `mainHandler` to touch the
bubble UI. If the model isn't loaded yet (`engine.isReady == false`),
transcription fails fast with a caught exception rather than blocking.

## Touch gesture state machine

`OverlayService.handleTouch` — one `View.OnTouchListener` driving five
states:

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> PENDING: ACTION_DOWN
    PENDING --> DRAGGING: move > 8dp before 150ms
    PENDING --> RECORDING: held still 150ms
    PENDING --> IDLE: ACTION_UP (tap) → submenu
    DRAGGING --> IDLE: ACTION_UP → snap to edge
    RECORDING --> CANCELLED: slide > 100dp sideways
    RECORDING --> IDLE: ACTION_UP → transcribe
    CANCELLED --> IDLE: recording discarded
```

## Model lifecycle

`TranscriptionEngine` is loaded async on `OverlayService.onCreate` and again
after every idle unload. `IDLE_UNLOAD_MS` (10 min since the last
recording) releases the ONNX session to free RAM; the bubble's resting
color (`COLOR_IDLE` vs `COLOR_UNLOADED`) reflects `engine.isReady` live.
Loading is idempotent (`load()` no-ops if already loaded), so a recording
that starts while a reload is in flight just waits for the existing load
rather than double-loading.

## Text insertion edge case

`LyrebirdAccessibilityService.insertText` treats a focused node's `.text`
as a placeholder — and inserts at the start instead of appending to it —
when either `isShowingHintText`/`hintText` says so, **or** the node reports
no valid cursor selection despite non-empty text (some apps, e.g.
WhatsApp's composer, draw a custom placeholder as literal text without
using Android's hint mechanism at all; a field with real typed content
always has a valid selection, one without one doesn't).
