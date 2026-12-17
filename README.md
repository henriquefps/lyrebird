# lyrebird

Dictation for Android that works in any app, next to the keyboard you already use. Two ways to dictate, side by
side: a small mic that appears just above your keyboard, and a voice keyboard you switch to and back. Tap, speak,
and the text goes where your cursor is. Named for the bird famous for repeating what it hears.

- **Tap to talk, pause to insert.** Tap to start. Each pause puts what you said at the cursor and the mic keeps
  listening, so you can stop to think. It stops when you tap it again, the keyboard closes or the screen turns off.
  Drag the mic to move it; long-press it for the menu.
- **Only while you type.** The mic shows only while the soft keyboard is on screen, so it is never in the way
  of a video or a game, and cannot be pressed by accident.
- **Live caption with buttons.** While you speak, a caption above the mic shows the phrase not inserted yet and a
  level meter that moves with your voice (flat in silence), with **New line** (a line break at the cursor now,
  after what you said so far) and **Cancel** (drop it and stop).
- **Undo.** After each phrase or line break goes in, Undo shows next to the mic for 5 seconds (and stays in the
  mic's menu while that field has focus). It is greyed out while a phrase is still on its way, and removes exactly
  the last insertion, or says it cannot (the field changed) and leaves the field alone.
- **A dictionary that learns.** Replacements ("heard → write", whole words, any case) apply to every engine, live
  caption included, and your words (names, acronyms, jargon) go to Gemini as vocabulary and to Parakeet as
  hotwords. When you correct dictated words, lyrebird asks once whether to always replace them; the same fix made
  twice applies by itself.
- **A voice keyboard too.** Switch to the lyrebird keyboard with the keyboard button under any keyboard (on
  Samsung, "Keyboard button on navigation bar") or Gboard's long press on space (when Gboard has two or more
  languages). The phrase being heard shows inside the field as you speak and is committed at each pause, with the
  same level meter; keys for New line, Undo, space, backspace and back to your keyboard. Stopping the mic keeps
  the panel open; only the keyboard key goes back. Password fields get a notice instead of the mic. Gboard's own mic key always opens Google voice
  typing; it cannot hand off to another voice keyboard.
- **Transcribe shared audio.** Share a voice note (WhatsApp's Opus), m4a, mp3 or wav to lyrebird: it is
  transcribed on the phone, split at pauses, with Copy and Share, and kept in history. Several files go in order.
- **Your colours.** The mic, caption and cards take any of the five hfps palettes, three sizes, either side.
- **Never loses text.** Every phrase is saved to history before it is inserted. If a field does not take the
  text, a card keeps it on screen with Copy and Insert again. Recordings are kept for 7 days.
- **Inserts, never replaces.** The text is pasted at the field's own cursor, so what the field already had stays.

## Engines

| | Offline (default) | Gemini |
| --- | --- | --- |
| Where | On the phone, [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) | Gemini API, with your own key |
| Model | Parakeet TDT v3 int8 (Portuguese, English and 23 other European languages, mixed); Whisper Turbo for Korean | `gemini-transcribe-live-1` (word by word, about US$0.38/h) or `gemini-transcribe-1` (phrase by phrase, about US$0.19/h) |
| Live caption | Phrase by phrase: each phrase is transcribed as soon as you pause | Word by word with Transcribe Live 1 |
| Your words | Hotwords (modified beam search, about 9 % slower than greedy) | Custom vocabulary (up to 1,000 terms) |
| Extras | Free, private, no internet after the one-time download (about 640 MB) | Smart transcription (filler words and false starts removed) |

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
5. For the voice keyboard, open **lyrebird keyboard**, turn it on in the system list (only the microphone
   permission is needed for it), and switch to it from your keyboard.

## Privacy

- Offline: audio and text stay on the phone.
- Gemini: audio goes to the Gemini API under your key (batch requests are sent with `store: false`).
- History and recordings live in the app's private storage. Recordings are deleted after 7 days; Clear history
  deletes everything.
- The accessibility service listens only to window changes (to know when the keyboard is open) and acts only when
  you dictate: it pastes the text into the focused field, and reads that one field for up to a minute and a half
  after the dictation ends, to undo it and to learn your corrections. Nothing it reads leaves the phone.
- The keyboard reads the field it is typing in (through the input connection, like any keyboard) only to undo
  its last phrase and to learn your corrections to it; nothing it reads leaves the phone or is kept.
- Shared audio is copied to the app's cache only while it is transcribed.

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
