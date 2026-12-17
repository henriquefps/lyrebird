package dev.hfps.lyrebird

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File

/**
 * Owns the sherpa-onnx OfflineRecognizer for the selected model ([SelectedModel]). [OverlayService] loads it
 * when the keyboard opens and releases it after a couple of idle minutes; shared audio uses the same instance
 * ([shared]), so the model is never in memory twice. Every method is synchronized: a preload, a phrase being
 * transcribed and an idle unload can come from different threads.
 *
 * Parakeet decodes with modified beam search so the dictionary's words can be passed as hotwords (contextual
 * biasing, per stream). Measured with sherpa-onnx 1.13.4 on test speech: jargon recognised 6/17 -> 10/17, plain
 * sentences unchanged, about 9 % more decoding time. Whisper has no hotwords and stays on greedy search.
 */
class LocalTranscriptionEngine private constructor(private val context: Context) : TranscriptionEngine {
    @Volatile private var recognizer: OfflineRecognizer? = null
    private var hotwords = false
    @Volatile private var loadedModelId: String? = null

    /** False when nothing is loaded or the loaded model is no longer the selected one. Never blocks on a load. */
    override val isReady: Boolean
        get() = recognizer != null && loadedModelId == SelectedModel.get(context).id

    @Synchronized
    override fun load() {
        val selected = SelectedModel.get(context)
        if (recognizer != null && loadedModelId == selected.id) return
        release()

        val modelDir = ModelDownloader.resolvedModelDir(context, selected)
            ?: error(context.getString(R.string.error_model_not_downloaded))

        val modelConfig = when (selected.type) {
            ModelType.NEMO_TRANSDUCER -> OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = File(modelDir, selected.encoderFile).absolutePath,
                    decoder = File(modelDir, selected.decoderFile).absolutePath,
                    joiner = File(modelDir, selected.joinerFile!!).absolutePath,
                ),
                tokens = File(modelDir, selected.tokensFile).absolutePath,
                modelType = "nemo_transducer",
                numThreads = 2,
                provider = "cpu",
                modelingUnit = "bpe",
                bpeVocab = File(modelDir, BPE_VOCAB).takeIf { it.isFile }?.absolutePath.orEmpty(),
            )
            ModelType.WHISPER -> OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = File(modelDir, selected.encoderFile).absolutePath,
                    decoder = File(modelDir, selected.decoderFile).absolutePath,
                    language = selected.whisperLanguage ?: "en",
                ),
                tokens = File(modelDir, selected.tokensFile).absolutePath,
                modelType = "whisper",
                numThreads = 2,
                provider = "cpu",
            )
        }

        // Hotwords need beam search and the model's BPE vocabulary (greedy search with them crashes).
        val beam = modelConfig.bpeVocab.isNotEmpty()
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = TranscriptionEngine.SAMPLE_RATE, featureDim = 80),
            modelConfig = modelConfig,
            decodingMethod = if (beam) "modified_beam_search" else "greedy_search",
        )
        val heapBefore = Debug.getNativeHeapAllocatedSize()
        val t0 = SystemClock.elapsedRealtime()
        recognizer = OfflineRecognizer(assetManager = null, config = config)
        hotwords = beam
        loadedModelId = selected.id
        EngineStats.modelLoaded = true
        EngineStats.recordLoad(context, Debug.getNativeHeapAllocatedSize() - heapBefore, SystemClock.elapsedRealtime() - t0)
    }

    @Synchronized
    override fun transcribe(samples: FloatArray): String {
        load()
        val r = recognizer ?: error("engine not loaded")
        val t0 = SystemClock.elapsedRealtime()
        // "/" separates hotwords in sherpa-onnx's per-stream list.
        val words = if (hotwords) Dictionary.words(context).filterNot { '/' in it } else emptyList()
        val stream = if (words.isEmpty()) r.createStream() else r.createStream(words.joinToString("/"))
        try {
            stream.acceptWaveform(samples, TranscriptionEngine.SAMPLE_RATE)
            r.decode(stream)
            return r.getResult(stream).text.trim()
        } finally {
            stream.release()
            EngineStats.recordTranscription(context, SystemClock.elapsedRealtime() - t0, samples.size)
        }
    }

    @Synchronized
    override fun release() {
        recognizer?.release()
        recognizer = null
        loadedModelId = null
        EngineStats.modelLoaded = false
    }

    companion object {
        private const val BPE_VOCAB = "bpe.vocab"

        @Volatile private var instance: LocalTranscriptionEngine? = null

        fun shared(context: Context): LocalTranscriptionEngine =
            instance ?: synchronized(this) { instance ?: LocalTranscriptionEngine(context.applicationContext).also { instance = it } }
    }
}
