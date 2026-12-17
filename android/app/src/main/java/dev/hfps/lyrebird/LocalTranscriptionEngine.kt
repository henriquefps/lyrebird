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
 * when the keyboard opens and releases it after a couple of idle minutes. Every method is synchronized: a
 * preload, a phrase being transcribed and an idle unload can come from different threads.
 */
class LocalTranscriptionEngine(private val context: Context) : TranscriptionEngine {
    @Volatile private var recognizer: OfflineRecognizer? = null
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

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = TranscriptionEngine.SAMPLE_RATE, featureDim = 80),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search",
        )
        val heapBefore = Debug.getNativeHeapAllocatedSize()
        val t0 = SystemClock.elapsedRealtime()
        recognizer = OfflineRecognizer(assetManager = null, config = config)
        loadedModelId = selected.id
        EngineStats.modelLoaded = true
        EngineStats.recordLoad(context, Debug.getNativeHeapAllocatedSize() - heapBefore, SystemClock.elapsedRealtime() - t0)
    }

    @Synchronized
    override fun transcribe(samples: FloatArray): String {
        load()
        val r = recognizer ?: error("engine not loaded")
        val t0 = SystemClock.elapsedRealtime()
        val stream = r.createStream()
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
}
