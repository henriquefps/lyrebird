package dev.hfps.lyrebird

data class GeminiModelPreset(val id: String, val displayName: String)

/**
 * Curated shortlist for the model picker's dropdown — not exhaustive, since
 * the picker's text field is always freely editable too (see
 * [EngineSettings.model]), so a new model Google ships later just gets
 * typed in without an app update.
 */
object GeminiModelCatalog {
    const val DEFAULT = "gemini-3.5-flash-lite"

    val PRESETS = listOf(
        GeminiModelPreset("gemini-3.6-flash", "Gemini 3.6 Flash"),
        GeminiModelPreset("gemini-3.5-flash", "Gemini 3.5 Flash"),
        GeminiModelPreset("gemini-3.5-flash-lite", "Gemini 3.5 Flash-Lite"),
        GeminiModelPreset("gemini-3.1-flash-lite", "Gemini 3.1 Flash-Lite"),
        GeminiModelPreset("gemini-3-flash-preview", "Gemini 3 Flash (preview)"),
    )
}
