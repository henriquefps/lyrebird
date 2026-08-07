package dev.hfps.lyrebird

import android.content.Context

/**
 * Which [ModelCatalog] entry is active — read by [TranscriptionEngine].load()
 * and written from MainActivity's model list.
 */
object SelectedModel {
    private const val PREFS_NAME = "lyrebird"
    private const val KEY_MODEL_ID = "selected_model_id"

    fun get(context: Context): ModelInfo {
        val id = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_MODEL_ID, null)
        return ModelCatalog.byId(id ?: "") ?: ModelCatalog.DEFAULT
    }

    fun set(context: Context, model: ModelInfo) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODEL_ID, model.id)
            .apply()
    }
}
