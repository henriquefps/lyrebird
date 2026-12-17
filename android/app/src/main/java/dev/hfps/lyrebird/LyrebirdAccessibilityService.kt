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
import android.os.SystemClock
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
 *
 * After an insertion it remembers where the text went ([Insertion]), so it can be undone exactly, and reads that
 * one field for a short while ([correctionsListener]) to learn the user's corrections.
 */
class LyrebirdAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val recheck = Runnable { checkKeyboard() }

    /**
     * The last dictation inserted: the field, the text as pasted (with its spaces) and where it starts. [exact]: the
     * field read exactly its old text plus the dictation, so it reports all of its text.
     */
    private class Insertion(val node: AccessibilityNodeInfo, val text: String, val start: Int, val exact: Boolean)

    /**
     * What is watched for corrections: dictated text inserted in one go, or phrase after phrase at the same spot
     * ([dictated], as pasted), between [prefix] and [suffix] (the field's text around it). [edited] is that span
     * as the field last showed it with the text around it unchanged.
     */
    private class Watch(val node: AccessibilityNodeInfo, val prefix: String, val suffix: String, var dictated: String) {
        var edited: String? = null
        var seen = ""
        var startedAt = 0L
        var changedAt = 0L
        var unfocusedSince = 0L
    }

    private var last: Insertion? = null
    private var watch: Watch? = null
    private val tick = Runnable { pollWatch() }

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

    /** Called by lyrebird's own screens when they come to the front or leave it. */
    fun refreshKeyboard() = checkKeyboard()

    private fun checkKeyboard() {
        val ime = runCatching { windows }.getOrNull()?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        // Not over lyrebird's own screens: there the mic would cover the sheets' buttons.
        val top = ime?.takeIf { !appInFront }?.let { w -> Rect().also { w.getBoundsInScreen(it) }.top }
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
        handler.removeCallbacks(tick) // our own paste is not the user's edit
        last = null
        val pasted = spaced(node, text)
        val before = fieldText(node)
        val cursor = node.textSelectionStart.takeIf { it in 0..before.length && node.textSelectionEnd == it }
        val clip = ClipData.newPlainText("lyrebird", pasted)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // The text is already on screen in the field; skip the system's "copied" preview over the keyboard.
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_REMOTE_DEVICE, true) }
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        // Apps (Chrome, WebViews) learn about a new clip asynchronously: a paste right away can paste nothing.
        handler.postDelayed({
            paste(node, text, retry = true) { ok ->
                if (ok) last = locate(node, pasted, before, cursor)
                last.let { if (it != null) track(it, before, cursor) else resumeWatch() }
                onResult(ok)
            }
        }, 250)
    }

    /**
     * Where [pasted] landed: at the old cursor when the field reads exactly old text + dictation, else at the
     * unique place the field has it. Null when it cannot be told (the field rewrote it, or it appears twice),
     * and then there is no undo.
     */
    private fun locate(node: AccessibilityNodeInfo, pasted: String, before: String, cursor: Int?): Insertion? {
        node.refresh()
        val now = node.text?.toString() ?: return null
        if (node.isPassword) return null
        val exact = cursor != null && now == before.substring(0, cursor) + pasted + before.substring(cursor)
        val start = if (exact) cursor!! else uniqueIndex(now, pasted) ?: return null
        return Insertion(node, pasted, start, exact)
    }

    /** True when the last dictation can still be undone: its field has focus and still holds that text. */
    fun canUndo(): Boolean {
        val ins = last ?: return false
        if (findFocus(AccessibilityNodeInfo.FOCUS_INPUT) != ins.node || !ins.node.refresh()) return false
        return rangeOf(ins) != null
    }

    /**
     * Removes exactly the last dictation from its field: selects that range, checks the selection took, and cuts
     * it. Reports false, leaving the field as it was, when that cannot be done safely (other field focused, the
     * text was edited, the field ignores the selection).
     */
    fun undoLast(onResult: (Boolean) -> Unit) {
        val ins = last
        if (ins == null || !canUndo()) return onResult(false)
        val range = rangeOf(ins) ?: return onResult(false)
        handler.removeCallbacks(tick)
        val done = { ok: Boolean ->
            if (ok) {
                last = null
                // The undone phrase is no longer part of what is watched.
                watch?.let { w -> if (w.node == ins.node && w.dictated.endsWith(ins.text)) w.dictated = w.dictated.dropLast(ins.text.length) }
                if (watch?.dictated?.isBlank() == true) watch = null
                watch?.seen = fieldText(ins.node)
            }
            resumeWatch()
            onResult(ok)
        }
        val now = ins.node.text.toString()
        val expected = now.removeRange(range)
        val cursorBack = { select(ins.node, range.last + 1, range.last + 1) } // leave the cursor where it was
        if (!select(ins.node, range.first, range.last + 1)) return done(false)
        handler.postDelayed({
            ins.node.refresh()
            if (ins.node.textSelectionStart != range.first || ins.node.textSelectionEnd != range.last + 1 || ins.node.text?.toString() != now) {
                cursorBack()
                return@postDelayed done(false)
            }
            val cut = ins.node.performAction(AccessibilityNodeInfo.ACTION_CUT)
            handler.postDelayed({
                ins.node.refresh()
                val after = ins.node.text?.toString()
                when {
                    after == expected -> done(true)
                    // Chrome and WebViews take the selection but ignore CUT. Where the field showed exactly its old
                    // text plus the dictation (so it reports all of its text), setting the expected text is safe.
                    after == now && ins.exact -> {
                        val ok = setText(ins.node, expected) && ins.node.refresh() && ins.node.text?.toString() == expected
                        if (ok) select(ins.node, range.first, range.first) else cursorBack()
                        done(ok)
                    }
                    else -> {
                        if (!cut) cursorBack()
                        done(false)
                    }
                }
            }, 300)
        }, 150)
    }

    /** The dictation's range in the field now: where it was put, or its only occurrence if text moved it. */
    private fun rangeOf(ins: Insertion): IntRange? {
        val now = ins.node.text?.toString() ?: return null
        val start = if (now.startsWith(ins.text, ins.start)) ins.start else uniqueIndex(now, ins.text) ?: return null
        return start until start + ins.text.length
    }

    private fun select(node: AccessibilityNodeInfo, start: Int, end: Int) = node.performAction(
        AccessibilityNodeInfo.ACTION_SET_SELECTION,
        Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        },
    )

    /**
     * Starts watching [ins] for corrections, or grows the current watch when [ins] went right after it in the same
     * field (the next phrase of a dictation): then the field before the paste was the watched span with the cursor
     * at its end. Anything else ends the current watch first (its corrections are reported).
     */
    private fun track(ins: Insertion, before: String, cursor: Int?) {
        val now = SystemClock.uptimeMillis()
        val w = watch
        val after = fieldText(ins.node)
        val contiguous = w != null && w.node == ins.node && cursor != null && cursor == ins.start &&
            before.length >= w.prefix.length + w.suffix.length && before.startsWith(w.prefix) && before.endsWith(w.suffix) &&
            cursor == before.length - w.suffix.length
        if (contiguous) {
            w!!.dictated += ins.text
        } else {
            finishWatch()
            if (after.length < ins.start + ins.text.length) return
            watch = Watch(ins.node, after.substring(0, ins.start), after.substring(ins.start + ins.text.length), ins.text)
        }
        watch!!.apply {
            seen = after
            edited = after.substring(prefix.length, after.length - suffix.length)
            startedAt = now
            changedAt = now
        }
        resumeWatch()
    }

    private fun resumeWatch() {
        handler.removeCallbacks(tick)
        if (watch != null) handler.postDelayed(tick, WATCH_POLL_MS)
    }

    /**
     * The dictation ended: the user may now read and correct it, so the watch's clock starts over. While a
     * dictation is going on ([dictating]) the watch never times out.
     */
    fun dictationEnded() {
        val now = SystemClock.uptimeMillis()
        watch?.apply { startedAt = now; changedAt = now }
    }

    /**
     * Reads the watched field every [WATCH_POLL_MS] until it loses focus, [WATCH_QUIET_MS] pass with no change or
     * [WATCH_MAX_MS] since the last dictation into it ended. The text around the dictated span must stay as it was; the
     * last reading where it did is the one compared, so sending the message (which empties the field) is fine.
     */
    private fun pollWatch() {
        val w = watch ?: return
        val now = SystemClock.uptimeMillis()
        val focused = w.node.refresh() && findFocus(AccessibilityNodeInfo.FOCUS_INPUT) == w.node
        val text = if (focused) fieldText(w.node) else null // "" while the field shows its hint
        if (text != null && text != w.seen) {
            w.seen = text
            w.changedAt = now
            if (text.length >= w.prefix.length + w.suffix.length && text.startsWith(w.prefix) && text.endsWith(w.suffix)) {
                text.substring(w.prefix.length, text.length - w.suffix.length).takeIf { it.isNotBlank() }?.let { w.edited = it }
            }
        }
        // Focus blinks away for a moment when the keyboard re-lays out; only a lasting loss ends the watch.
        if (focused) w.unfocusedSince = 0L else if (w.unfocusedSince == 0L) w.unfocusedSince = now
        val gone = w.unfocusedSince != 0L && now - w.unfocusedSince > WATCH_UNFOCUSED_MS
        if (!gone && (dictating || now - w.changedAt < WATCH_QUIET_MS && now - w.startedAt < WATCH_MAX_MS)) {
            handler.postDelayed(tick, WATCH_POLL_MS)
        } else {
            finishWatch()
        }
    }

    /** Ends the watch and reports the words the user corrected in the span ([correctionsBetween]), if any. */
    private fun finishWatch() {
        handler.removeCallbacks(tick)
        val w = watch ?: return
        watch = null
        val corrections = w.edited?.let { correctionsBetween(w.dictated, it) }.orEmpty()
        if (corrections.isNotEmpty()) correctionsListener?.invoke(corrections)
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

    /** Adds the space a typist would: between the word before the cursor and the dictation, and after it. */
    private fun spaced(node: AccessibilityNodeInfo, text: String): String {
        val existing = fieldText(node)
        val start = node.textSelectionStart.takeIf { it in 0..existing.length } ?: return text
        val end = node.textSelectionEnd.takeIf { it in start..existing.length } ?: start
        val before = existing.getOrNull(start - 1)
        val after = existing.getOrNull(end)
        val lead = if (before != null && !before.isWhitespace() && !text.startsWith("\n")) " " else ""
        val trail = if (after != null && !after.isWhitespace() && after !in ".,;:!?)" && !text.endsWith("\n")) " " else ""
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

        /** One of lyrebird's own screens is in front (the mic is not shown over them). */
        @Volatile var appInFront = false

        /** A dictation is listening (set by [OverlayService]); its field's watch waits for it to end. */
        @Volatile var dictating = false

        /** Called on the main thread with "heard → write" pairs the user corrected right after a dictation. */
        var correctionsListener: ((List<Pair<String, String>>) -> Unit)? = null

        /** Lowercase, no whitespace: apps re-flow spaces and capitalisation when text is pasted. */
        fun squash(s: String) = s.filterNot { it.isWhitespace() }.lowercase()

        /** Index of [part] in [text] if it occurs exactly once. */
        fun uniqueIndex(text: String, part: String): Int? {
            val i = text.indexOf(part)
            return if (i >= 0 && text.indexOf(part, i + 1) < 0) i else null
        }

        private const val WATCH_POLL_MS = 700L
        private const val WATCH_QUIET_MS = 20_000L
        private const val WATCH_MAX_MS = 90_000L
        private const val WATCH_UNFOCUSED_MS = 3_000L
    }
}
