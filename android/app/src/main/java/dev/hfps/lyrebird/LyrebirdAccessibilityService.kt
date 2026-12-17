package dev.hfps.lyrebird

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Two jobs: tell [OverlayService] when the soft keyboard is on screen (the bubble only shows then), and insert
 * dictated text into the focused field of the app in front.
 *
 * Insertion pastes at the field's own cursor ([AccessibilityNodeInfo.ACTION_PASTE]), so the field keeps what it
 * already had even when it does not report its text to accessibility (WebViews, Flutter, some chat apps).
 * `ACTION_SET_TEXT` replaces the whole field, so it is only a fallback for fields that expose their real text
 * and cursor, and it is checked and undone if the old text did not survive.
 */
class LyrebirdAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val recheck = Runnable { checkKeyboard() }

    /** Top of the keyboard in screen pixels, or null while no keyboard is shown. */
    var keyboardTop: Int? = null
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        checkKeyboard()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        checkKeyboard()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        keyboardListener?.invoke(null)
        super.onDestroy()
    }

    private fun checkKeyboard() {
        val ime = runCatching { windows }.getOrNull()?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val top = ime?.let { w -> Rect().also { w.getBoundsInScreen(it) }.top }
        if (top != keyboardTop) {
            if (keyboardTop == null) rootInActiveWindow // wakes a WebView's accessibility tree before it is needed
            keyboardTop = top
            keyboardListener?.invoke(top)
            // The keyboard slides in: its bounds keep moving after the window event, with no further event.
            handler.removeCallbacks(recheck)
            handler.postDelayed(recheck, 300)
        }
    }

    /**
     * Inserts [text] at the cursor of the focused editable field and reports through [onResult] whether it
     * landed (asynchronously: a paste is checked a moment later).
     */
    fun insertText(text: String, attempt: Int = 0, onResult: (Boolean) -> Unit) {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
        if (node == null) {
            // A WebView reports only itself until its accessibility tree is built: give it a moment.
            if (attempt >= 5) onResult(false) else handler.postDelayed({ insertText(text, attempt + 1, onResult) }, 300)
            return
        }
        node.refresh()
        val clip = ClipData.newPlainText("lyrebird", spaced(node, text))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // The text is already on screen in the field; skip the system's "copied" preview over the keyboard.
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_REMOTE_DEVICE, true) }
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        // Apps (Chrome, WebViews) learn about a new clip asynchronously: a paste right away can paste nothing.
        handler.postDelayed({ paste(node, text, retry = true, onResult) }, 250)
    }

    private fun paste(node: AccessibilityNodeInfo, text: String, retry: Boolean, onResult: (Boolean) -> Unit) {
        node.refresh()
        val before = node.text?.toString()
        if (!node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return onResult(setTextSafely(node, text))
        if (node.isPassword) return onResult(true) // masked text cannot be checked
        // Some fields paste asynchronously: look twice before calling it a failure.
        handler.postDelayed({
            node.refresh()
            when {
                landed(node, text) -> onResult(true)
                // Untouched: the app still had the old clip. Safe to paste once more, nothing was inserted.
                retry && node.text?.toString() == before -> paste(node, text, retry = false, onResult)
                else -> handler.postDelayed({ onResult(landed(node, text)) }, 700)
            }
        }, 400)
    }

    /** A field that reports no text at all cannot be checked; the text is still on the clipboard and in history. */
    /** Adds the space a typist would: between the word before the cursor and the dictation, and after it. */
    private fun spaced(node: AccessibilityNodeInfo, text: String): String {
        val existing = fieldText(node)
        val start = node.textSelectionStart.takeIf { it in 0..existing.length } ?: return text
        val end = node.textSelectionEnd.takeIf { it in start..existing.length } ?: start
        val before = existing.getOrNull(start - 1)
        val after = existing.getOrNull(end)
        val lead = if (before != null && !before.isWhitespace()) " " else ""
        val trail = if (after != null && !after.isWhitespace() && after !in ".,;:!?)") " " else ""
        return lead + text + trail
    }

    private fun landed(node: AccessibilityNodeInfo, text: String): Boolean {
        node.refresh()
        val now = node.text?.toString() ?: return true
        return squash(now).contains(squash(text).take(24))
    }

    /** SET_TEXT only where the field shows its real text and cursor; undone if the old text did not survive. */
    private fun setTextSafely(node: AccessibilityNodeInfo, text: String): Boolean {
        val existing = fieldText(node)
        val start = node.textSelectionStart
        if (start < 0 || start > existing.length) return false
        val end = node.textSelectionEnd.takeIf { it in start..existing.length } ?: start
        val combined = existing.substring(0, start) + text + existing.substring(end)
        if (!setText(node, combined)) return false
        node.refresh()
        val after = squash(fieldText(node))
        if (after.contains(squash(existing.substring(0, start))) && after.contains(squash(existing.substring(end))) &&
            after.contains(squash(text).take(24))
        ) {
            return true
        }
        setText(node, existing)
        return false
    }

    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean =
        node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) },
        )

    /** The field's real content: "" when it shows its hint, or a placeholder drawn as text (no cursor, e.g. WhatsApp). */
    private fun fieldText(node: AccessibilityNodeInfo): String {
        val raw = node.text?.toString() ?: return ""
        val hint = node.hintText?.toString()
        val isHint = node.isShowingHintText || (hint != null && raw == hint)
        return if (isHint || node.textSelectionStart !in 0..raw.length) "" else raw
    }

    companion object {
        var instance: LyrebirdAccessibilityService? = null
            private set

        /** Called on the main thread with the keyboard's top (screen pixels) or null when it hides. */
        var keyboardListener: ((Int?) -> Unit)? = null

        /** Lowercase, no whitespace: apps re-flow spaces and capitalisation when text is pasted. */
        fun squash(s: String) = s.filterNot { it.isWhitespace() }.lowercase()
    }
}
