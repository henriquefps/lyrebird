package dev.hfps.lyrebird

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * One dictation, from the tap that starts it to the tap that ends it. The mic stays on: each pause of [pauseMs]
 * after speech hands the text said since the last pause to [onPhrase] (inserted right away), and listening goes on.
 *
 * Silero VAD (on-device, sherpa-onnx) watches every chunk and cuts the speech into short phrases. With a [live]
 * Gemini session the audio streams to it and the caption comes back word by word; otherwise each phrase goes to
 * [engine] as soon as it ends (Parakeet is not a streaming model). [onCaption] shows what is said and not inserted
 * yet. [newLine] puts a line break between what was said before it and what comes after. Callbacks come on
 * background threads.
 */
class Dictation(
    context: Context,
    private val engine: TranscriptionEngine,
    useLive: Boolean,
    private val pauseMs: Int,
    private val onCaption: (String) -> Unit,
    private val onPhrase: (String) -> Unit,
    private val onError: (String) -> Unit = {},
) {
    private val vad = newVad(context)
    private val appContext = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor()
    private val lock = Any()

    // Said since the last insertion (guarded by lock).
    private val phrases = ArrayList<Pair<Long, String>>() // start sample, text
    private val breaks = ArrayList<Long>() // New line: sample position (phrases) or pending length (live)
    private val audio = ArrayList<FloatArray>() // for the batch fallback if the live session drops
    private var finals = "" // live: finalized text of the whole session
    private var interim = ""
    private var committed = 0 // live: how much of [finals] is inserted

    @Volatile private var samplesSeen = 0L
    private val recent = FloatArray(RECENT_SAMPLES) // the last seconds heard (ring, by sample position), for the pre-roll
    @Volatile var incomplete = false // a phrase could not be transcribed (the recording is kept in history)
        private set
    @Volatile private var liveDropped = false
    private var lastSpeechAt = 0L
    private var speechSincePhrase = false
    private val live = if (useLive) GeminiLiveSession(context) { f, i -> onLive(f, i) } else null

    /** Called with every chunk on the recorder thread; stop the recorder before [finish] or [cancel]. */
    fun onAudio(chunk: FloatArray) {
        live?.sendAudio(chunk)
        if (live != null) synchronized(lock) { audio.add(chunk) }
        synchronized(vad) {
            chunk.forEachIndexed { i, x -> recent[((samplesSeen + i) % RECENT_SAMPLES).toInt()] = x }
            vad.acceptWaveform(chunk)
            samplesSeen += chunk.size
            if (vad.isSpeechDetected()) {
                speechSincePhrase = true
                lastSpeechAt = samplesSeen
            }
            drainPhrases()
        }
        val quietMs = (samplesSeen - lastSpeechAt) * 1000 / TranscriptionEngine.SAMPLE_RATE
        if (speechSincePhrase && quietMs > pauseMs) {
            speechSincePhrase = false
            worker.execute { takePending().takeIf { it.isNotEmpty() }?.let(onPhrase) } // after the phrases queued before it
        }
    }

    /** A line break here: after the phrase already said (or being said), before the next one. */
    fun newLine() {
        synchronized(lock) { breaks.add(if (live != null) liveText().length.toLong() else samplesSeen) }
        onCaption(pending())
    }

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
            return takePending()
        } finally {
            vad.release()
        }
    }

    fun cancel() {
        live?.cancel()
        worker.shutdownNow()
        synchronized(vad) { vad.release() }
    }

    /** What is said and not inserted yet, line breaks included. */
    private fun pending(): String = synchronized(lock) {
        if (live != null) {
            breakAtChars(liveText(), breaks.map { it.toInt() })
        } else {
            joinWithBreaks(phrases, breaks)
        }
    }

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
            val t = if (session != null) breakAtChars(finals.drop(committed).trim(), breaks.map { it.toInt() }) else joinWithBreaks(phrases, breaks)
            committed = finals.length
            phrases.clear()
            breaks.clear()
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
            breaks.clear() // shortcut: a batch redo has no timing to place New line breaks; rare.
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
    }

    private fun drainPhrases() {
        while (!vad.empty()) {
            val segment = vad.front()
            vad.pop()
            if (live == null) {
                val start = segment.start.toLong()
                val from = maxOf(start - PRE_ROLL_SAMPLES, samplesSeen - RECENT_SAMPLES, 0L)
                val preRoll = FloatArray((start - from).toInt()) { recent[((from + it) % RECENT_SAMPLES).toInt()] }
                worker.execute { transcribePhrase(start, preRoll + segment.samples) }
            }
        }
    }

    private fun transcribePhrase(start: Long, samples: FloatArray) {
        // One retry (a network blip with Gemini); then the gap is reported and the recording stays in history.
        val text = runCatching { engine.transcribe(samples) }.recoverCatching { engine.transcribe(samples) }
            .getOrElse { e ->
                if (!incomplete) onError(e.message ?: e.javaClass.simpleName) // once per dictation, right away
                incomplete = true
                return
            }
        if (text.isBlank()) return
        synchronized(lock) { phrases.add(start to text) }
        onCaption(pending())
    }

    companion object {
        /** Silero VAD as dictation uses it: phrases end at a short pause and last at most [MAX_PHRASE_S]. */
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
        private const val RECENT_SAMPLES = TranscriptionEngine.SAMPLE_RATE * (MAX_PHRASE_S.toInt() + 2)
    }
}

/**
 * The phrases in order, separated by a space, or by a line break for each [breaks] position (a sample) that falls
 * after the start of the previous phrase and at or before the start of the next. Breaks before the first phrase
 * lead, breaks after the start of the last one trail.
 */
fun joinWithBreaks(phrases: List<Pair<Long, String>>, breaks: List<Long>): String {
    val sb = StringBuilder()
    var previousStart = Long.MIN_VALUE
    for ((start, text) in phrases) {
        val n = breaks.count { it > previousStart && it <= start }
        if (n > 0) sb.append("\n".repeat(n)) else if (sb.isNotEmpty()) sb.append(' ')
        sb.append(text)
        previousStart = start
    }
    sb.append("\n".repeat(breaks.count { it > previousStart }))
    return sb.toString()
}

/**
 * Line breaks in a live transcript at the caption length each was asked at, moved forward to the next space so a
 * word is never split (the transcript may have been rewritten since). Past the end = a trailing break.
 */
fun breakAtChars(text: String, positions: List<Int>): String {
    val sb = StringBuilder(text)
    for ((p, n) in positions.groupingBy { it }.eachCount().toSortedMap(reverseOrder())) {
        val breaks = "\n".repeat(n)
        if (p <= 0) {
            sb.insert(0, breaks)
            continue
        }
        val space = (p.coerceAtMost(sb.length) until sb.length).firstOrNull { sb[it] == ' ' }
        if (space == null) sb.append(breaks) else sb.replace(space, space + 1, breaks)
    }
    return sb.toString()
}

/** [text] with the space a typist would add between it and the characters [before] and [after] the cursor. */
fun spaceAround(before: Char?, after: Char?, text: String): String {
    val lead = if (before != null && !before.isWhitespace() && !text.startsWith("\n")) " " else ""
    val trail = if (after != null && !after.isWhitespace() && after !in ".,;:!?)" && !text.endsWith("\n")) " " else ""
    return lead + text + trail
}
