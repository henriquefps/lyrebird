package dev.hfps.lyrebird

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Does one real thing: insert dictated text into whatever field is
 * currently focused, in whatever app is currently in front. That's the
 * actual, documented purpose of `AccessibilityNodeInfo.ACTION_SET_TEXT` —
 * unlike the clipboard-read exemption magpie tried and dropped, this is
 * squarely what accessibility services are designed for.
 */
class LyrebirdAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * Inserts text into the focused editable node, at the cursor (or
     * replacing the current selection) rather than clobbering the whole
     * field — so dictating mid-sentence doesn't erase what's already
     * typed. Returns false if there's no focused editable field to write
     * into, or the field rejects the action.
     */
    fun insertText(text: String): Boolean {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            if (!node.isEditable) return false
            // Nodes from findFocus() can be stale (e.g. right after the
            // field was tapped or cleared); refresh before reading state.
            node.refresh()
            // An empty field reports its hint ("Mensagem", "Pesquisar…") as
            // .text — that's what's visually shown and what accessibility
            // announces, but it isn't real content. isShowingHintText and
            // hintText are supposed to say so (API 26+), but some apps'
            // custom text fields (WhatsApp's composer, seen in practice)
            // draw their own placeholder as literal text without using
            // Android's hint mechanism at all — both signals miss it.
            //
            // The one thing those fields also fail to do is report a real
            // cursor position, since nothing has actually been typed into
            // them yet: non-empty text with no valid selection is exactly
            // the "this is decoration, not content" case, and unlike
            // hint-flag checks, that doesn't depend on the app telling us
            // the truth — only on it being unable to fake a cursor it
            // doesn't have.
            val rawText = node.text?.toString()
            val hint = node.hintText?.toString()
            val flaggedAsHint = node.isShowingHintText || (hint != null && rawText == hint)
            val hasValidSelection = node.textSelectionStart in 0..(rawText?.length ?: 0)
            val existing = when {
                flaggedAsHint -> ""
                rawText != null && !hasValidSelection -> ""
                else -> rawText ?: ""
            }
            val start = node.textSelectionStart.takeIf { it in 0..existing.length } ?: existing.length
            val end = node.textSelectionEnd.takeIf { it in start..existing.length } ?: start
            val newText = existing.substring(0, start) + text + existing.substring(end)

            val arguments = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
            }
            return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        } finally {
            node.recycle()
        }
    }

    companion object {
        var instance: LyrebirdAccessibilityService? = null
            private set
    }
}
