package dev.hfps.lyrebird

import android.content.Context

/** The bubble's look and behaviour: resting opacity, when silence ends a dictation, and where it sits. */
object BubbleSettings {
    private const val PREFS_NAME = "lyrebird"
    private const val KEY_IDLE_OPACITY = "bubble_idle_opacity"
    private const val KEY_UNLOADED_OPACITY = "bubble_unloaded_opacity"
    private const val KEY_SILENCE_MS = "bubble_silence_ms"
    private const val KEY_RIGHT = "bubble_right"
    private const val KEY_ABOVE_KEYBOARD = "bubble_above_keyboard_px"

    const val DEFAULT_IDLE_OPACITY = 0.9f
    const val DEFAULT_UNLOADED_OPACITY = 0.6f
    val OPACITY_RANGE = 0.1f..1f
    const val DEFAULT_SILENCE_MS = 2000
    const val MIN_SILENCE_MS = 1000
    const val MAX_SILENCE_MS = 6000

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun idleOpacity(context: Context): Float = prefs(context).getFloat(KEY_IDLE_OPACITY, DEFAULT_IDLE_OPACITY)
    fun setIdleOpacity(context: Context, value: Float) =
        prefs(context).edit().putFloat(KEY_IDLE_OPACITY, value.coerceIn(OPACITY_RANGE)).apply()

    fun unloadedOpacity(context: Context): Float = prefs(context).getFloat(KEY_UNLOADED_OPACITY, DEFAULT_UNLOADED_OPACITY)
    fun setUnloadedOpacity(context: Context, value: Float) =
        prefs(context).edit().putFloat(KEY_UNLOADED_OPACITY, value.coerceIn(OPACITY_RANGE)).apply()

    /** How long a pause after speech ends the dictation by itself. */
    fun silenceMs(context: Context): Int = prefs(context).getInt(KEY_SILENCE_MS, DEFAULT_SILENCE_MS)
    fun setSilenceMs(context: Context, value: Int) =
        prefs(context).edit().putInt(KEY_SILENCE_MS, value.coerceIn(MIN_SILENCE_MS, MAX_SILENCE_MS)).apply()

    /** Which screen edge the bubble sits on, and how far above the keyboard (px), as the user last dropped it. */
    fun onRight(context: Context): Boolean = prefs(context).getBoolean(KEY_RIGHT, true)
    fun aboveKeyboardPx(context: Context, default: Int): Int = prefs(context).getInt(KEY_ABOVE_KEYBOARD, default)
    fun setPosition(context: Context, right: Boolean, aboveKeyboardPx: Int) =
        prefs(context).edit().putBoolean(KEY_RIGHT, right).putInt(KEY_ABOVE_KEYBOARD, aboveKeyboardPx).apply()
}
