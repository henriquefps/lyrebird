package dev.hfps.lyrebird

import android.content.Context
import dev.hfps.lyrebird.designsystem.theme.HfpsPalette

/**
 * The overlays' look (palette, bubble size, resting opacity) and behaviour: when silence ends a dictation, and
 * where the bubble sits. The app itself stays violet; the palette is only for the bubble, caption and cards.
 */
object BubbleSettings {
    private const val PREFS_NAME = "lyrebird"
    private const val KEY_IDLE_OPACITY = "bubble_idle_opacity"
    private const val KEY_UNLOADED_OPACITY = "bubble_unloaded_opacity"
    private const val KEY_SILENCE_MS = "bubble_silence_ms"
    private const val KEY_RIGHT = "bubble_right"
    private const val KEY_ABOVE_KEYBOARD = "bubble_above_keyboard_px"
    private const val KEY_PALETTE = "overlay_palette"
    private const val KEY_SIZE_DP = "bubble_size_dp"
    private const val KEY_KEYBOARD_RETURNS = "keyboard_returns"

    /** Bubble diameters offered (small, medium, large), in dp. */
    val SIZES_DP = listOf(44, 52, 60)
    const val DEFAULT_SIZE_DP = 52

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
    fun setRight(context: Context, right: Boolean) = prefs(context).edit().putBoolean(KEY_RIGHT, right).apply()

    fun palette(context: Context): HfpsPalette = HfpsPalette.fromId(prefs(context).getString(KEY_PALETTE, null))
    fun setPalette(context: Context, palette: HfpsPalette) = prefs(context).edit().putString(KEY_PALETTE, palette.id).apply()

    fun sizeDp(context: Context): Int = prefs(context).getInt(KEY_SIZE_DP, DEFAULT_SIZE_DP).takeIf { it in SIZES_DP } ?: DEFAULT_SIZE_DP
    fun setSizeDp(context: Context, dp: Int) = prefs(context).edit().putInt(KEY_SIZE_DP, dp).apply()

    /** The lyrebird keyboard switches back to the previous keyboard when a dictation is stopped. */
    fun keyboardReturns(context: Context): Boolean = prefs(context).getBoolean(KEY_KEYBOARD_RETURNS, true)
    fun setKeyboardReturns(context: Context, value: Boolean) = prefs(context).edit().putBoolean(KEY_KEYBOARD_RETURNS, value).apply()
}
