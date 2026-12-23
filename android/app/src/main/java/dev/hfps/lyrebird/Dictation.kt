package dev.hfps.lyrebird

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/**
 * One dictation, from the tap that starts it to the tap that ends it. The mic stays on: each pause of [pauseMs]
 * after speech hands the text said since the last pause to [onPhrase] (inserted right away), and listening goes on.
 *
 * Silero VAD (on-device, sherpa-onnx) watches every chunk and cuts the speech into short phrases. With a [live]
 * Gemini session the audio streams to it and the caption comes back word by word; otherwise each phrase goes to
 * [engine] as soon as it ends (Parakeet is not a streaming model). [onCaption] shows what is said and not inserted
 * yet. [newLine] inserts what was said so far followed by a line break. [onPending] says whether something said is
 * still on its way to the field (Undo waits for it); [onLevel] gets the loudness of every chunk (RMS). Callbacks
 * come on background threads.
 */
class Dictation(
    context: Context,
    private val engine: TranscriptionEngine,
    useLive: Boolean,
    private val pauseMs: Int,
    private val onCaption: (String) -> Unit,
    private val onPhrase: (String) -> Unit,
    private val onError: (String) -> Unit = {},
    private val onPending: (Boolean) -> Unit = {},
    private val onLevel: (Float) -> Unit = {},
) {
    private val vad = newVad(context)
    private val appContext = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor()
    private val lock = Any()

    // Said since the last insertion (guarded by lock).
    private val phrases = ArrayList<String>()
    private val audio = ArrayList<FloatArray>() // for the batch fallback if the live session drops
    private var finals = "" // live: finalized text of the whole session
    private var interim = ""
    private var committed = 0 // live: how much of [finals] is inserted

    @Volatile private var samplesSeen = 0L
    private var recent = FloatArray(0) // the last second heard, for the pre-roll
    private var beforePhrase = FloatArray(0) // [recent] when the phrase being said was detected: a phrase has no length limit
    private var beforePhraseEnd = 0L // sample position where [beforePhrase] ends
    private var inPhrase = false
    @Volatile var incomplete = false // a phrase could not be transcribed (the recording is kept in history)
        private set
    @Volatile private var liveDropped = false
    private var lastSpeechAt = 0L
    private var speechSincePhrase = false
    private val transcribing = AtomicInteger() // phrases handed to the engine and not back yet
    @Volatile private var breakAfterSpeech = false // New line tapped while a phrase was still being said
    private val live = if (useLive) GeminiLiveSession(context) { f, i -> onLive(f, i) } else null

    /** Called with every chunk on the recorder thread; stop the recorder before [finish] or [cancel]. */
    fun onAudio(chunk: FloatArray) {
        onLevel(sqrt(chunk.sumOf { (it * it).toDouble() } / chunk.size).toFloat())
        live?.sendAudio(chunk)
        if (live != null) synchronized(lock) { audio.add(chunk) }
        synchronized(vad) {
            recent = (recent + chunk).let { it.copyOfRange(maxOf(0, it.size - RECENT_SAMPLES), it.size) }
            vad.acceptWaveform(chunk)
            samplesSeen += chunk.size
            val speaking = vad.isSpeechDetected()
            if (speaking && !inPhrase) {
                beforePhrase = recent
                beforePhraseEnd = samplesSeen
            }
            inPhrase = speaking
            if (speaking) {
                speechSincePhrase = true
                lastSpeechAt = samplesSeen
            }
            drainPhrases()
        }
        val quietMs = (samplesSeen - lastSpeechAt) * 1000 / TranscriptionEngine.SAMPLE_RATE
        if (speechSincePhrase && quietMs > pauseMs) {
            speechSincePhrase = false
            worker.execute { insertPending("") } // after the phrases queued before it
        }
    }

    /**
     * A line break at the cursor now, after what was said so far: the phrases being transcribed go in first. A
     * phrase still being said (the pause that closes it has not come yet) goes in before it too.
     */
    fun newLine() {
        val speaking = live == null && synchronized(vad) { vad.isSpeechDetected() }
        if (speaking) breakAfterSpeech = true else worker.execute { insertPending("\n") }
        pendingChanged()
    }

    /** Hands what was said (and [suffix]) to [onPhrase]; then whether anything is still pending. */
    private fun insertPending(suffix: String) {
        val text = takePending() + suffix
        if (text.isNotEmpty()) onPhrase(text)
        pendingChanged() // after the phrase, so Undo comes back once it has landed
    }

    private fun pendingChanged() = onPending(transcribing.get() > 0 || breakAfterSpeech || pending().isNotEmpty())

    /**
     * Ends the dictation and blocks until the text not inserted yet is ready (the last phrase, cut by the tap).
     * Returns "" when everything was already inserted.
     */
    fun finish(): String {
        try {
            synchronized(vad) {
                vad.flush()
                drainPhrases()
            }
            live?.let { session ->
                runCatching { session.finish() }.onSuccess { onLive(it, "") }.onFailure { liveDropped = true }
            }
            worker.shutdown()
            worker.awaitTermination(5, TimeUnit.MINUTES)
            return takePending() + if (breakAfterSpeech) "\n" else ""
        } finally {
            vad.release()
        }
    }

    fun cancel() {
        live?.cancel()
        worker.shutdownNow()
        synchronized(vad) { vad.release() }
    }

    /** What is said and not inserted yet. */
    private fun pending(): String = synchronized(lock) { if (live != null) liveText() else phrases.joinToString(" ") }

    private fun liveText() = (finals.drop(committed).trim() + " " + interim.trim()).trim()

    /** The pending text, now marked as inserted. Live: only finalized words (an open turn goes next time). */
    private fun takePending(): String {
        val session = live
        if (session != null) {
            // The turn just ended: give its final words a moment to arrive.
            var waited = 0
            while (waited < LIVE_FINAL_WAIT_MS && !session.failed && synchronized(lock) { interim.isNotBlank() }) {
                Thread.sleep(100)
                waited += 100
            }
            if (session.failed || liveDropped) return batchFallback()
        }
        val text = synchronized(lock) {
            val t = if (session != null) finals.drop(committed).trim() else phrases.joinToString(" ")
            committed = finals.length
            phrases.clear()
            audio.clear()
            t
        }
        onCaption(pending())
        return text
    }

    /** The live session dropped: what was said since the last insertion, transcribed in one go. */
    private fun batchFallback(): String {
        val samples = synchronized(lock) {
            val all = FloatArray(audio.sumOf { it.size })
            var i = 0
            audio.forEach { it.copyInto(all, i); i += it.size }
            audio.clear()
            all
        }
        if (samples.size < TranscriptionEngine.SAMPLE_RATE / 4) return ""
        return runCatching { GeminiCloudEngine(appContext).transcribe(samples) }.getOrElse { incomplete = true; "" }
    }

    private fun onLive(f: String, i: String) {
        synchronized(lock) {
            if (f.length < committed) committed = f.length // shortcut: Smart mode rewrote words already inserted; keep going from here
            finals = f
            interim = i
        }
        onCaption(pending())
        pendingChanged()
    }

    private fun drainPhrases() {
        while (!vad.empty()) {
            val segment = vad.front()
            vad.pop()
            if (live == null) {
                val start = (segment.start - (beforePhraseEnd - beforePhrase.size)).toInt().coerceIn(0, beforePhrase.size)
                val preRoll = beforePhrase.copyOfRange(maxOf(0, start - PRE_ROLL_SAMPLES), start)
                transcribing.incrementAndGet()
                worker.execute { transcribePhrase(preRoll + segment.samples) }
                pendingChanged()
            }
            // The phrase New line was waiting for has ended: the break goes in right after it.
            if (breakAfterSpeech) {
                breakAfterSpeech = false
                worker.execute { insertPending("\n") }
            }
        }
    }

    private fun transcribePhrase(samples: FloatArray) {
        // One retry (a network blip with Gemini); then the gap is reported and the recording stays in history.
        val text = runCatching { engine.transcribe(samples) }.recoverCatching { engine.transcribe(samples) }
            .getOrElse { e ->
                if (!incomplete) onError(e.message ?: e.javaClass.simpleName) // once per dictation, right away
                incomplete = true
                ""
            }
        if (text.isNotBlank()) synchronized(lock) { phrases.add(text) }
        transcribing.decrementAndGet()
        onCaption(pending())
        pendingChanged()
    }

    companion object {
        /**
         * Silero VAD as dictation uses it: phrases end at a short pause. Past [MAX_PHRASE_S] a much shorter one is
         * enough, but speech with no pause at all is never cut, so a phrase can be longer than that.
         */
        fun newVad(context: Context) = Vad(
            assetManager = context.assets,
            config = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = "silero_vad.onnx",
                    minSilenceDuration = PHRASE_PAUSE_S,
                    maxSpeechDuration = MAX_PHRASE_S,
                ),
                sampleRate = TranscriptionEngine.SAMPLE_RATE,
            ),
        )

        /** A pause this long closes a phrase (sent for transcription right away). */
        private const val PHRASE_PAUSE_S = 0.5f
        private const val MAX_PHRASE_S = 20f
        private const val LIVE_FINAL_WAIT_MS = 2000

        /**
         * Silero reports speech about 0.35 s after it starts when it follows a pause, which cut the first word of
         * every phrase after one ("Send it to the team" came out "to the team"). Phrases get this much audio before.
         */
        const val PRE_ROLL_SAMPLES = TranscriptionEngine.SAMPLE_RATE * 3 / 10
        private const val RECENT_SAMPLES = TranscriptionEngine.SAMPLE_RATE // Silero reports a start at most 0.5 s late
    }
}

/** [text] with the space a typist would add between it and the characters [before] and [after] the cursor. */
fun spaceAround(before: Char?, after: Char?, text: String): String {
    val lead = if (before != null && !before.isWhitespace() && !text.startsWith("\n")) " " else ""
    val trail = if (after != null && !after.isWhitespace() && after !in ".,;:!?)" && !text.endsWith("\n")) " " else ""
    return lead + text + trail
}
