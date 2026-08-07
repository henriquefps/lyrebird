package dev.hfps.lyrebird

import android.content.Context

enum class EngineMode { LOCAL, CLOUD }

/**
 * Which [TranscriptionEngine] backend is active, plus the API key
 * [GeminiCloudEngine] needs when [EngineMode.CLOUD] is selected. Same
 * SharedPreferences file as [SelectedModel] — this is just another
 * user-facing setting from the same screen.
 */
object EngineSettings {
    private const val PREFS_NAME = "lyrebird"
    private const val KEY_MODE = "engine_mode"
    private const val KEY_API_KEY = "gemini_api_key"
    private const val KEY_MODEL = "gemini_model"

    fun mode(context: Context): EngineMode {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_MODE, null)
        return runCatching { EngineMode.valueOf(raw ?: "") }.getOrDefault(EngineMode.LOCAL)
    }

    fun setMode(context: Context, mode: EngineMode) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode.name)
            .apply()
    }

    fun apiKey(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_API_KEY, null) ?: ""

    fun setApiKey(context: Context, key: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_API_KEY, key.trim())
            .apply()
    }

    /** Which Gemini model [GeminiCloudEngine] calls — a free-form string,
     * not restricted to [GeminiModelCatalog.PRESETS], so a newly released
     * model can be typed in without an app update. */
    fun model(context: Context): String {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_MODEL, null)
        return raw?.takeIf { it.isNotBlank() } ?: GeminiModelCatalog.DEFAULT
    }

    fun setModel(context: Context, model: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODEL, model.trim())
            .apply()
    }
}
