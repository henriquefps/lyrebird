package dev.hfps.lyrebird

import android.content.Context

/**
 * Resting opacity for the floating bubble — separate levels for "loaded and
 * ready" vs "model unloaded to save memory/battery", so the bubble can sit
 * mostly out of the way without also hiding whether it's actually ready to
 * record right now. The bubble is always fully opaque while recording or
 * transcribing (see [OverlayService.setBubbleColor]) — those states need to
 * stay visible regardless of this setting.
 */
object BubbleSettings {
    private const val PREFS_NAME = "lyrebird"
    private const val KEY_IDLE_OPACITY = "bubble_idle_opacity"
    private const val KEY_UNLOADED_OPACITY = "bubble_unloaded_opacity"

    const val DEFAULT_IDLE_OPACITY = 0.9f
    const val DEFAULT_UNLOADED_OPACITY = 0.45f
    val OPACITY_RANGE = 0.1f..1f

    fun idleOpacity(context: Context): Float =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_IDLE_OPACITY, DEFAULT_IDLE_OPACITY)

    fun setIdleOpacity(context: Context, value: Float) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_IDLE_OPACITY, value.coerceIn(OPACITY_RANGE))
            .apply()
    }

    fun unloadedOpacity(context: Context): Float =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getFloat(KEY_UNLOADED_OPACITY, DEFAULT_UNLOADED_OPACITY)

    fun setUnloadedOpacity(context: Context, value: Float) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_UNLOADED_OPACITY, value.coerceIn(OPACITY_RANGE))
            .apply()
    }
}
