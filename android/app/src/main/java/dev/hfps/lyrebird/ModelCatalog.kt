package dev.hfps.lyrebird

enum class ModelType { NEMO_TRANSDUCER, WHISPER }

/**
 * One downloadable ASR model. [encoderFile] doubles as the anchor file
 * name [ModelDownloader] searches for to locate an extracted model dir —
 * always present for every model type, unlike [joinerFile].
 */
data class ModelInfo(
    val id: String,
    val displayName: String,
    /** What it covers (languages), shown under the name. */
    val description: Int,
    val url: String,
    val type: ModelType,
    val encoderFile: String,
    val decoderFile: String,
    val joinerFile: String? = null,
    val tokensFile: String = "tokens.txt",
    val approxSizeMb: Int,
    val whisperLanguage: String? = null,
) {
    val requiredFiles: List<String> get() = listOfNotNull(encoderFile, decoderFile, joinerFile, tokensFile)
}

object ModelCatalog {
    val PARAKEET_V3 = ModelInfo(
        id = "parakeet-v3",
        displayName = "Parakeet TDT v3",
        description = R.string.model_parakeet_description,
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2",
        type = ModelType.NEMO_TRANSDUCER,
        encoderFile = "encoder.int8.onnx",
        decoderFile = "decoder.int8.onnx",
        joinerFile = "joiner.int8.onnx",
        tokensFile = "tokens.txt",
        approxSizeMb = 640,
    )

    val WHISPER_TURBO_KO = ModelInfo(
        id = "whisper-turbo-ko",
        displayName = "Whisper Turbo",
        description = R.string.model_whisper_ko_description,
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-turbo.tar.bz2",
        type = ModelType.WHISPER,
        encoderFile = "turbo-encoder.int8.onnx",
        decoderFile = "turbo-decoder.int8.onnx",
        tokensFile = "turbo-tokens.txt",
        approxSizeMb = 538,
        whisperLanguage = "ko",
    )

    val ALL = listOf(PARAKEET_V3, WHISPER_TURBO_KO)
    val DEFAULT = PARAKEET_V3

    fun byId(id: String): ModelInfo? = ALL.firstOrNull { it.id == id }
}
