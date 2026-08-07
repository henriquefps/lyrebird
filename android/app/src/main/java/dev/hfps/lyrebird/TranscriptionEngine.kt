package dev.hfps.lyrebird

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File

/**
 * Owns the sherpa-onnx OfflineRecognizer instance for whichever model is
 * currently selected (see [SelectedModel]). Loaded lazily so app/service
 * startup isn't blocked on reading hundreds of MB of ONNX weights; stays
 * resident afterward for the process lifetime, same "load once,
 * transcribe repeatedly" shape as quill/parrot's engines.
 */
class TranscriptionEngine(private val context: Context) {
    private var recognizer: OfflineRecognizer? = null
    private var loadedModelId: String? = null

    /** False both when nothing is loaded and when the loaded model no
     * longer matches the current selection — the latter is what makes
     * switching models transparent: callers already reload whenever this
     * goes false (same path idle-unload uses), so a selection change made
     * elsewhere is picked up on the very next recording. */
    val isReady: Boolean get() = recognizer != null && loadedModelId == SelectedModel.get(context).id

    fun load() {
        val selected = SelectedModel.get(context)
        if (recognizer != null && loadedModelId == selected.id) return
        recognizer?.release()
        recognizer = null

        val modelDir = ModelDownloader.resolvedModelDir(context, selected)
            ?: error("model not downloaded")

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
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search",
        )
        recognizer = OfflineRecognizer(assetManager = null, config = config)
        loadedModelId = selected.id
    }

    /** samples: mono PCM normalized to -1f..1f, at SAMPLE_RATE. */
    fun transcribe(samples: FloatArray): String {
        val r = recognizer ?: error("engine not loaded")
        val stream = r.createStream()
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            r.decode(stream)
            return r.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    fun release() {
        recognizer?.release()
        recognizer = null
        loadedModelId = null
    }

    companion object {
        const val SAMPLE_RATE = 16000
    }
}
