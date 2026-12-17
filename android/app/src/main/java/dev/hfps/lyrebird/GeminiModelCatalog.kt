package dev.hfps.lyrebird

/** The two Gemini speech models the app offers (both take custom vocabulary, neither takes a prompt). */
object GeminiModelCatalog {
    /** Streaming, word by word while you speak. About US$0.38 per hour of audio. */
    const val LIVE = "gemini-transcribe-live-1"

    /** Batch, sent phrase by phrase at each pause. About US$0.19 per hour of audio. */
    const val BATCH = "gemini-transcribe-1"

    const val DEFAULT = LIVE
    val ALL = listOf(LIVE, BATCH)
}
