package dev.hfps.lyrebird

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File

/**
 * Owns the sherpa-onnx OfflineRecognizer instance (Parakeet TDT v3, int8).
 * Loaded lazily so app/service startup isn't blocked on reading ~640MB of
 * ONNX weights; stays resident afterward for the process lifetime, same
 * "load once, transcribe repeatedly" shape as quill/parrot's engines.
 */
class TranscriptionEngine(private val context: Context) {
    private var recognizer: OfflineRecognizer? = null

    val isReady: Boolean get() = recognizer != null

    fun load() {
        if (recognizer != null) return
        val modelDir = ModelDownloader.resolvedModelDir(context)
            ?: error("model not downloaded")

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = File(modelDir, "encoder.int8.onnx").absolutePath,
                    decoder = File(modelDir, "decoder.int8.onnx").absolutePath,
                    joiner = File(modelDir, "joiner.int8.onnx").absolutePath,
                ),
                tokens = File(modelDir, "tokens.txt").absolutePath,
                modelType = "nemo_transducer",
                numThreads = 2,
                provider = "cpu",
            ),
            decodingMethod = "greedy_search",
        )
        recognizer = OfflineRecognizer(assetManager = null, config = config)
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
    }

    companion object {
        const val SAMPLE_RATE = 16000
    }
}
