package dev.hfps.lyrebird

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * One dictation, from the first audio chunk to the final text.
 *
 * Silero VAD (on-device, sherpa-onnx) watches every chunk: it ends the dictation after [silenceMs] of quiet
 * following speech (or [NO_SPEECH_MS] with no speech at all) through [onAutoStop], and it cuts the speech into
 * phrases at the pauses. With a [live] Gemini session the audio streams to it and the caption comes back word by
 * word; otherwise each phrase goes to [engine] as soon as it ends (Parakeet is not a streaming model) and the
 * caption grows phrase by phrase. Callbacks come on background threads.
 */
class Dictation(
    context: Context,
    private val engine: TranscriptionEngine,
    private val live: GeminiLiveSession?,
    private val silenceMs: Int,
    private val onCaption: (String) -> Unit,
    private val onAutoStop: () -> Unit,
) {
    private val vad = Vad(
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
    private val appContext = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor()
    private val phrases = ArrayList<String>()
    @Volatile private var phraseFailed = false
    private var samplesSeen = 0L
    private var lastSpeechAt = 0L
    private var heardSpeech = false
    private var autoStopped = false

    /** Called with every chunk on the recorder thread; stop the recorder before [finish] or [cancel]. */
    fun onAudio(chunk: FloatArray) {
        live?.sendAudio(chunk)
        synchronized(vad) {
            vad.acceptWaveform(chunk)
            samplesSeen += chunk.size
            if (vad.isSpeechDetected()) {
                heardSpeech = true
                lastSpeechAt = samplesSeen
            }
            drainPhrases()
        }
        val quietMs = (samplesSeen - lastSpeechAt) * 1000 / TranscriptionEngine.SAMPLE_RATE
        val done = if (heardSpeech) quietMs > silenceMs else samplesSeen * 1000 / TranscriptionEngine.SAMPLE_RATE > NO_SPEECH_MS
        if (done && !autoStopped) {
            autoStopped = true
            onAutoStop()
        }
    }

    /**
     * Blocks until the text is ready. [recording] is the whole audio: if the live session or a phrase failed, it
     * is transcribed again in one go, so a network hiccup costs time, not words.
     */
    fun finish(recording: FloatArray): String {
        try {
            synchronized(vad) {
                vad.flush()
                drainPhrases()
            }
            val session = live
            if (session != null) {
                return runCatching { session.finish() }.getOrElse { GeminiCloudEngine(appContext).transcribe(recording) }
            }
            worker.shutdown()
            worker.awaitTermination(5, TimeUnit.MINUTES)
            if (phraseFailed) return engine.transcribe(recording)
            return synchronized(phrases) { phrases.joinToString(" ") }
        } finally {
            vad.release()
        }
    }

    fun cancel() {
        live?.cancel()
        worker.shutdownNow()
        synchronized(vad) { vad.release() }
    }

    private fun drainPhrases() {
        while (!vad.empty()) {
            val phrase = vad.front().samples
            vad.pop()
            heardSpeech = true
            if (live == null) worker.execute { transcribePhrase(phrase) }
        }
    }

    private fun transcribePhrase(samples: FloatArray) {
        val text = try {
            engine.transcribe(samples)
        } catch (e: Exception) {
            phraseFailed = true
            return
        }
        if (text.isBlank()) return
        val caption = synchronized(phrases) {
            phrases.add(text)
            phrases.joinToString(" ")
        }
        onCaption(caption)
    }

    companion object {
        /** A pause this long closes a phrase (sent for transcription right away). */
        private const val PHRASE_PAUSE_S = 0.5f
        private const val MAX_PHRASE_S = 20f

        /** Nothing said this long after tapping: stop and insert nothing. */
        private const val NO_SPEECH_MS = 8000
    }
}
