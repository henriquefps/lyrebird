package dev.hfps.lyrebird

import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.hfps.lyrebird.designsystem.theme.HfpsPalette

/**
 * lyrebird as a voice keyboard, next to the user's own: switched to from the system keyboard button or Gboard's
 * long press on space, and back with its keyboard key. Stopping the mic leaves the panel open, ready for the next one.
 *
 * The same dictation as the floating mic ([DictationCore]). What is being said shows inside the field as composing
 * text; each pause commits the phrase. Undo, New line, backspace and space act through the InputConnection, and
 * learning reads the field's text through it too ([EditWatch]). Password fields are never dictated into.
 */
class LyrebirdIme : InputMethodService() {

    private val owner = OverlayOwner()
    private val handler = Handler(Looper.getMainLooper())
    private val mine get() = DictationCore.client === client

    private var look by mutableStateOf(BubbleLook.UNLOADED)
    private var status by mutableStateOf(KeyboardStatus.READY)
    private var password by mutableStateOf(false)
    private var canUndo by mutableStateOf(false)
    private var learnPair by mutableStateOf<Pair<String, String>?>(null)
    private var palette by mutableStateOf(HfpsPalette.Violet)
    private var micDp by mutableIntStateOf(BubbleSettings.DEFAULT_SIZE_DP)

    private var input = 0 // counts the editors this keyboard was attached to (a restart in the same one does not count)
    private var dictationInput = -1
    private var caption = ""
    private var spaces: Pair<String, String>? = null // spaces around the composing text, chosen when it started (null: none shown)
    private var switchWhenDone = false
    private var learning = true // false in fields that ask for no personalised learning (incognito)

    private val onCoreChanged: () -> Unit = { refresh() }
    private val readSoon = Runnable { readField() }
    private val hideLearn = Runnable { learnPair = null }

    private val client = object : DictationCore.Client {
        override fun onCaption(text: String) {
            caption = text
            showComposing()
        }

        override fun onInsert(text: String) = insert(text)

        override fun onEnded() {
            caption = ""
            showComposing()
            if (switchWhenDone) switchBack()
            switchWhenDone = false
        }
    }

    override fun onCreate() {
        super.onCreate()
        DictationCore.init(this)
        DictationCore.listeners += onCoreChanged
    }

    override fun onDestroy() {
        DictationCore.listeners -= onCoreChanged
        if (mine) DictationCore.stop()
        handler.removeCallbacksAndMessages(null)
        shown = false
        owner.destroy()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        // Compose finds its lifecycle on the window's root view; an IME window has none of its own.
        window.window?.decorView?.let {
            it.setViewTreeLifecycleOwner(owner)
            it.setViewTreeSavedStateRegistryOwner(owner)
        }
        return overlayView(this, owner, { palette }) {
            KeyboardPanel(
                look = look,
                levels = DictationCore.levels,
                status = status,
                micSize = micDp,
                password = password,
                canUndo = canUndo,
                learn = learnPair,
                onMic = ::onMic,
                onUndo = ::undo,
                onNewLine = ::newLine,
                onBackspace = { sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL) },
                onSpace = { currentInputConnection?.commitText(" ", 1) },
                onSwitch = ::onSwitchKey,
                onAlways = { learnPair?.let(DictationCore::confirm); learnPair = null },
                onNotNow = { learnPair = null },
            )
        }
    }

    /** Always the compact panel, also in landscape: the text stays visible in the app's own field. */
    override fun onEvaluateFullscreenMode() = false

    /** Shown even with a hardware keyboard attached: there is nothing to type, it is the mic. */
    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return true
    }

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        if (!restarting) {
            input++
            if (mine) DictationCore.stop() // the field lost focus; the last phrase goes to history and the clipboard
        }
        // Views without an id share a fieldId; the rest tells them apart where it can (undo and learning also check the text).
        val key = "${attribute.packageName}:${attribute.fieldId}:${attribute.fieldName}:${attribute.inputType}:${attribute.hintText}"
        if (key != field) {
            report(watch.finish())
            undoStack.clear()
            field = key
        }
        learning = attribute.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING == 0
        password = isPassword(attribute.inputType)
        refresh()
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        shown = true
        LyrebirdAccessibilityService.instance?.refreshKeyboard() // the floating mic hides over this keyboard
        palette = BubbleSettings.palette(this)
        // Android draws its back and switcher buttons under the keyboard: dark ones on the light panel.
        window.window?.let {
            val light = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
            WindowCompat.getInsetsController(it, it.decorView).isAppearanceLightNavigationBars = light
        }
        micDp = BubbleSettings.sizeDp(this) + MIC_EXTRA_DP
        DictationCore.preload()
        // Back from the other keyboard: corrections made with it to the last dictation here are asked about now.
        readField()
        if (watch.corrections().isNotEmpty()) report(watch.finish())
        refresh()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        if (mine) DictationCore.stop() // switched away or hidden
        shown = false
        LyrebirdAccessibilityService.instance?.refreshKeyboard()
        DictationCore.scheduleUnload()
        super.onFinishInputView(finishingInput)
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        handler.removeCallbacks(readSoon)
        handler.postDelayed(readSoon, READ_DELAY_MS)
    }

    private fun refresh() {
        val state = DictationCore.state
        look = when {
            !mine -> if (DictationCore.engineReady) BubbleLook.READY else BubbleLook.UNLOADED
            state == DictationCore.State.RECORDING -> BubbleLook.RECORDING
            else -> BubbleLook.BUSY
        }
        status = when {
            password -> KeyboardStatus.PASSWORD
            mine && state == DictationCore.State.RECORDING -> KeyboardStatus.LISTENING
            state != DictationCore.State.IDLE -> KeyboardStatus.FINISHING
            else -> KeyboardStatus.READY
        }
        canUndo = undoStack.isNotEmpty() && !DictationCore.pending // a phrase on its way would land after the undo
    }

    // MARK: - Keys

    private fun onMic() {
        when {
            password -> {}
            DictationCore.state == DictationCore.State.IDLE -> {
                dictationInput = input
                caption = ""
                spaces = null
                learnPair = null
                DictationCore.start(client)
            }
            mine && DictationCore.state == DictationCore.State.RECORDING -> DictationCore.stop()
        }
    }

    /** A line break at the cursor now; while dictating, after what was said so far lands. Undo takes it back. */
    private fun newLine() {
        if (mine && DictationCore.state == DictationCore.State.RECORDING) return DictationCore.newLine()
        val ic = currentInputConnection ?: return
        ic.commitText("\n", 1)
        undoStack.add("\n")
        refresh()
    }

    /** Back to the previous keyboard; while dictating, once the last phrase is in. */
    private fun onSwitchKey() {
        if (mine) {
            switchWhenDone = true
            DictationCore.stop()
        } else {
            switchBack()
        }
    }

    /** To the keyboard used before this one, or the next one when there is no previous (set from Settings). */
    private fun switchBack() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            if (!switchToPreviousInputMethod()) switchToNextInputMethod(false)
        } else {
            val imm = getSystemService(InputMethodManager::class.java)
            val token = window.window?.attributes?.token
            @Suppress("DEPRECATION")
            if (!imm.switchToLastInputMethod(token)) imm.switchToNextInputMethod(token, false)
        }
    }

    // MARK: - Text

    /** The phrase being heard, in the field itself, with the spaces it will have when it goes in. */
    private fun showComposing() {
        val ic = currentInputConnection ?: return
        if (input != dictationInput) return
        // Nothing to show yet (or only a New line): Chromium commits a whitespace-only composition instead of replacing it.
        if (caption.isBlank()) {
            if (spaces != null) ic.setComposingText("", 1)
            spaces = null
            return
        }
        val (lead, trail) = spaces ?: run {
            val spaced = spaceAround(ic.getTextBeforeCursor(1, 0)?.lastOrNull(), ic.getTextAfterCursor(1, 0)?.firstOrNull(), "x")
            spaced.substringBefore('x') to spaced.substringAfter('x')
        }
        spaces = lead to trail
        ic.setComposingText(lead + caption + trail, 1)
    }

    /** Takes the phrase being heard out of the field (it comes back with the next caption or [showComposing]). */
    private fun clearComposing(ic: InputConnection) {
        if (spaces != null) ic.setComposingText("", 1)
        spaces = null
    }

    /** A phrase at the pause: replaces the composing text, with the spaces a typist would add. */
    private fun insert(text: String) {
        val ic = currentInputConnection
        if (ic == null || input != dictationInput || !shown) return notInserted(text)
        ic.beginBatchEdit()
        clearComposing(ic)
        val read = read(ic)
        val before = ic.getTextBeforeCursor(1, 0)?.lastOrNull()
        val after = ic.getTextAfterCursor(1, 0)?.firstOrNull()
        val pasted = spaceAround(before, after, text)
        ic.commitText(pasted, 1)
        ic.endBatchEdit()
        undoStack.add(pasted)
        if (read != null && learning) report(watch.inserted(field, read.text, read.selStart, read.selEnd, pasted, SystemClock.uptimeMillis()))
        showComposing() // what was said after this phrase, if anything
        refresh()
    }

    /** The field is gone (focus moved, keyboard switched): the phrase is in history; also put it on the clipboard. */
    private fun notInserted(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("lyrebird", text))
        DictationCore.toast(R.string.toast_keyboard_not_inserted)
    }

    /** Takes the last phrase back out, only if the text before the cursor is still exactly that phrase. */
    private fun undo() {
        val ic = currentInputConnection ?: return
        val last = undoStack.lastOrNull() ?: return
        ic.beginBatchEdit()
        clearComposing(ic) // the phrase being heard sits at the cursor; set aside for the check
        val ok = ic.getTextBeforeCursor(last.length, 0)?.toString() == last && ic.getSelectedText(0).isNullOrEmpty()
        if (ok) {
            ic.deleteSurroundingText(last.length, 0)
            undoStack.removeAt(undoStack.lastIndex)
            watch.undone(field, last)
        }
        ic.endBatchEdit()
        showComposing()
        if (!ok) DictationCore.toast(R.string.toast_undo_failed)
        refresh()
    }

    // MARK: - Learning

    private class FieldText(val text: String, val selStart: Int, val selEnd: Int)

    /** The field's whole text and selection, or null when it does not say or is too long to read. */
    private fun read(ic: InputConnection): FieldText? {
        val before = ic.getTextBeforeCursor(READ_MAX, 0) ?: return null
        val selected = ic.getSelectedText(0) ?: ""
        val after = ic.getTextAfterCursor(READ_MAX, 0) ?: return null
        // shortcut: fields over READ_MAX characters on either side of the cursor are not learned from.
        if (before.length >= READ_MAX || after.length >= READ_MAX) return null
        return FieldText("$before$selected$after", before.length, before.length + selected.length)
    }

    /** Looks at the field again (not while the phrase being heard is in it), for corrections to what was dictated. */
    private fun readField() {
        if (spaces != null || !learning || password) return
        val ic = currentInputConnection ?: return
        val r = read(ic) ?: return
        report(watch.read(field, r.text, SystemClock.uptimeMillis()))
    }

    private fun report(corrections: List<Pair<String, String>>) {
        if (corrections.isEmpty()) return
        val ask = DictationCore.learn(corrections) ?: return
        if (!shown) return
        learnPair = ask.heard to ask.write
        handler.removeCallbacks(hideLearn)
        handler.postDelayed(hideLearn, LEARN_SHOWN_MS)
    }

    companion object {
        /** The lyrebird keyboard is on screen (the floating mic stays hidden meanwhile). */
        @Volatile var shown = false
            private set

        // Kept by the process, not the service: switching keyboards unbinds the service, and coming back to the
        // same field should still undo and learn from what was dictated there.
        private var field = ""
        private val undoStack = ArrayList<String>()
        private val watch = EditWatch()

        private const val MIC_EXTRA_DP = 24
        private const val READ_MAX = 10_000
        private const val READ_DELAY_MS = 400L
        private const val LEARN_SHOWN_MS = 12_000L

        fun isPassword(inputType: Int): Boolean {
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            return when (inputType and InputType.TYPE_MASK_CLASS) {
                InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                else -> false
            }
        }
    }
}
