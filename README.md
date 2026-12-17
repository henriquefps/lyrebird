# lyrebird

Dictation for Android that works in any app, next to the keyboard you already use. When the keyboard opens, a
small mic appears just above it. Tap it, speak, and the text is pasted where your cursor is. Named for the bird
famous for repeating what it hears.

- **Tap to talk.** Tap to start, tap again to stop, or just pause: a short silence ends the dictation by itself
  (on-device voice activity detection). Drag the mic to move it; long-press it for the menu.
- **Only while you type.** The mic shows only while the soft keyboard is on screen, so it is never in the way
  of a video or a game, and cannot be pressed by accident.
- **Live caption.** While you speak, a caption above the mic shows what has been understood so far.
- **Never loses text.** Every dictation is saved to history before it is inserted. If a field does not take the
  text, a card keeps it on screen with Copy and Insert again. Recordings are kept for 7 days.
- **Inserts, never replaces.** The text is pasted at the field's own cursor, so what the field already had stays.

## Engines

| | Offline (default) | Gemini |
| --- | --- | --- |
| Where | On the phone, [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) | Gemini API, with your own key |
| Model | Parakeet TDT v3 int8 (Portuguese, English and 23 other European languages, mixed); Whisper Turbo for Korean | `gemini-transcribe-live-1` (word by word, about US$0.38/h) or `gemini-transcribe-1` (phrase by phrase, about US$0.19/h) |
| Live caption | Phrase by phrase: each phrase is transcribed as soon as you pause | Word by word with Transcribe Live 1 |
| Extras | Free, private, no internet after the one-time download (about 640 MB) | Smart transcription (filler words and false starts removed), custom vocabulary (up to 1,000 terms) |

Any dictation kept in history can be redone with Gemini (Transcribe 1) while its recording is still there.

The offline model is loaded when the keyboard opens and released two minutes after the last dictation or after
the keyboard closes. The app shows what it costs on your phone (memory, load time, transcription time).

## Setup

1. Build and install the app from `android/` (see [android/README.md](android/README.md)).
2. Open lyrebird and allow, in order: microphone, display over other apps, accessibility. Each row opens the
   right Settings screen.
3. In **Transcription**, download the offline model (once, Wi-Fi recommended) or choose Gemini and add your API
   key from [Google AI Studio](https://aistudio.google.com/apikey). The key is stored encrypted on the phone.
4. Turn on **Floating mic**. Open any app, tap a text field, and the mic appears above the keyboard.

## Privacy

- Offline: audio and text stay on the phone.
- Gemini: audio goes to the Gemini API under your key (batch requests are sent with `store: false`).
- History and recordings live in the app's private storage. Recordings are deleted after 7 days; Clear history
  deletes everything.
- The accessibility service listens only to window changes (to know when the keyboard is open) and acts only when
  you dictate: it pastes the text into the focused field.

## Repo layout

```text
lyrebird/
├── android/   Kotlin/Gradle: the app (:app) and its design system (:core:designsystem)
└── scripts/   generators for the design tokens (theme/) and the Phosphor icons (icons/)
```

## License

GPLv3, see [LICENSE](LICENSE). The vendored sherpa-onnx code, the Silero VAD model, Inter and Phosphor keep their
own licences (see `android/app/src/main/java/com/k2fsa/sherpa/onnx/NOTICE.md` and
`android/core/designsystem/Inter-OFL-LICENSE.txt`).
