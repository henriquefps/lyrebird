package dev.hfps.lyrebird

/**
 * Turns captured audio into text. Two implementations exist —
 * [LocalTranscriptionEngine] (on-device, sherpa-onnx, always available) and
 * [GeminiCloudEngine] (Gemini API, needs network + an API key) — the active
 * one is chosen by [EngineSettings]. [OverlayService] only ever talks to
 * this interface, never to a concrete engine.
 */
interface TranscriptionEngine {
    /** False when nothing is loaded/ready, or when what's loaded no longer
     * matches the current settings (model selection for local, API key for
     * cloud) — callers reload whenever this goes false. */
    val isReady: Boolean

    /** Prepares the engine to transcribe — for [LocalTranscriptionEngine]
     * this loads model weights off the main thread; for [GeminiCloudEngine]
     * it just validates an API key is present. */
    fun load()

    /** samples: mono PCM normalized to -1f..1f, at [SAMPLE_RATE]. */
    fun transcribe(samples: FloatArray): String

    fun release()

    companion object {
        const val SAMPLE_RATE = 16000
    }
}
