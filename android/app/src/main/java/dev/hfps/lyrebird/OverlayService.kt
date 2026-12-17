package dev.hfps.lyrebird

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.hfps.lyrebird.designsystem.theme.HfpsPalette
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The floating mic. It shows only while the soft keyboard is on screen (reported by
 * [LyrebirdAccessibilityService]) and sits just above it. Tap to start listening; each pause inserts what was said
 * ([Dictation]) and the mic keeps listening until it is tapped again, the keyboard closes or the screen turns off.
 * Drag to move (it snaps to the nearest edge), long-press for the menu. While recording, a live caption shows what
 * has been understood and not inserted yet; after each insertion Undo shows for a few seconds; if the text cannot
 * be inserted, a card keeps it on screen.
 *
 * The offline model is loaded when the keyboard opens and released [UNLOAD_AFTER_MS] after the last use or after
 * the keyboard closes, so its ~640 MB are only held while you are typing.
 */
class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var audioRecorder: AudioRecorder
    private lateinit var engine: TranscriptionEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private val owner = OverlayOwner()

    private enum class State { IDLE, RECORDING, FINISHING }

    private var state = State.IDLE
    private var dictation: Dictation? = null
    private var keyboardTop: Int? = null

    private lateinit var bubble: View
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private var bubbleShown = false
    private var palette by mutableStateOf(HfpsPalette.Violet)
    private var bubbleSizeDp by mutableIntStateOf(BubbleSettings.DEFAULT_SIZE_DP)
    private var bubbleLook by mutableStateOf(BubbleLook.UNLOADED)
    private val windowDp get() = bubbleSizeDp + WINDOW_MARGIN_DP

    private var captionText by mutableStateOf("")
    private var finishing by mutableStateOf(false)
    private var captionView: View? = null
    private var cardText by mutableStateOf("")
    private var cardView: View? = null
    private var menuView: View? = null
    private var undoView: View? = null
    private var learnView: View? = null
    private var learnPair by mutableStateOf("" to "")
    private var session: Long? = null // this dictation's history entry, once something was inserted
    private val sessionText = StringBuilder()
    private val insertQueue = ArrayDeque<String>()
    private var inserting = false
    private val keyboardGone = Runnable { if (keyboardTop == null) stopDictation() }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = stopDictation()
    }
    private val hideUndo = Runnable { dismissUndo() }
    private val hideLearn = Runnable { dismissLearn() }

    private val unloadRunnable = Runnable {
        if (state == State.IDLE) releaseInBackground(engine) { refreshBubble() }
    }

    /** Release waits for a load or a phrase in progress, so it never runs on the main thread. */
    private fun releaseInBackground(e: TranscriptionEngine, then: () -> Unit = {}) = Thread {
        e.release()
        mainHandler.post(then)
    }.start()

    override fun onCreate() {
        super.onCreate()
        running = true
        audioRecorder = AudioRecorder(this)
        engine = createEngine()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
        )
        createBubble()
        LyrebirdAccessibilityService.keyboardListener = ::onKeyboard
        LyrebirdAccessibilityService.correctionsListener = ::onCorrections
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        onKeyboard(LyrebirdAccessibilityService.instance?.keyboardTop)
        Thread {
            HistoryStore.pruneAudio(this)
            ModelDownloader.pruneStale(this)
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELEASE && state == State.IDLE) unloadRunnable.run()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        keyboardOpen = false
        LyrebirdAccessibilityService.dictating = false
        LyrebirdAccessibilityService.keyboardListener = null
        LyrebirdAccessibilityService.correctionsListener = null
        runCatching { unregisterReceiver(screenOff) }
        mainHandler.removeCallbacksAndMessages(null)
        if (state == State.RECORDING) {
            audioRecorder.stop()
            dictation?.cancel()
        }
        listOfNotNull(captionView, cardView, menuView, undoView, learnView).forEach { runCatching { windowManager.removeView(it) } }
        if (bubbleShown) runCatching { windowManager.removeView(bubble) }
        owner.destroy()
        releaseInBackground(engine)
        super.onDestroy()
    }

    private fun createEngine(): TranscriptionEngine =
        if (EngineSettings.mode(this) == EngineMode.CLOUD) GeminiCloudEngine(this) else LocalTranscriptionEngine.shared(this)

    /** Picks up an engine switch made in the app since the last dictation. */
    private fun ensureEngineMatchesSettings() {
        if ((engine is GeminiCloudEngine) != (EngineSettings.mode(this) == EngineMode.CLOUD)) {
            releaseInBackground(engine)
            engine = createEngine()
        }
    }

    // MARK: - Keyboard and model lifecycle

    private fun onKeyboard(top: Int?) {
        keyboardTop = top
        keyboardOpen = top != null
        if (top != null) {
            mainHandler.removeCallbacks(keyboardGone)
            applyAppearance()
            positionBubble()
            preload()
        } else {
            // The keyboard closing ends a dictation. After a moment: Gboard drops its window for about a second after a
            // paste (the clipboard chip) and while apps switch fields.
            if (state == State.RECORDING) mainHandler.postDelayed(keyboardGone, KEYBOARD_GONE_MS)
            dismissMenu()
            dismissUndo()
            if (state == State.IDLE) hideBubble()
            scheduleUnload()
        }
    }

    private fun preload() {
        ensureEngineMatchesSettings()
        scheduleUnload()
        if (engine.isReady || engine !is LocalTranscriptionEngine) return refreshBubble()
        val e = engine
        Thread {
            runCatching { e.load() }
            mainHandler.post { refreshBubble() }
        }.start()
    }

    private fun scheduleUnload() {
        mainHandler.removeCallbacks(unloadRunnable)
        mainHandler.postDelayed(unloadRunnable, UNLOAD_AFTER_MS)
    }

    // MARK: - Bubble

    private fun createBubble() {
        applyAppearance()
        // The container takes every touch (tap, drag, long press); the Compose disc inside only draws.
        bubble = object : FrameLayout(this) {
            override fun onInterceptTouchEvent(ev: MotionEvent) = true
        }.apply {
            setViewTreeLifecycleOwner(owner) // Compose looks for these on the window's root view
            setViewTreeSavedStateRegistryOwner(owner)
            addView(
                overlayView(this@OverlayService, owner, { palette }) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { BubbleDisc(bubbleLook, bubbleSizeDp.dp) }
                },
            )
            contentDescription = getString(R.string.bubble_description)
            setOnClickListener { onTap() } // also what TalkBack's double-tap does
            setOnTouchListener { _, e -> handleTouch(e) }
        }
        bubbleParams = overlayParams(dp(windowDp), dp(windowDp), touchable = true)
        refreshBubble()
    }

    /** Picks up the palette and size chosen in the app (read each time the keyboard opens). */
    private fun applyAppearance() {
        palette = BubbleSettings.palette(this)
        bubbleSizeDp = BubbleSettings.sizeDp(this)
        if (::bubbleParams.isInitialized) {
            bubbleParams.width = dp(windowDp)
            bubbleParams.height = dp(windowDp)
        }
    }

    private fun positionBubble() {
        val top = keyboardTop ?: return
        val width = resources.displayMetrics.widthPixels
        val size = dp(windowDp)
        bubbleParams.x = if (BubbleSettings.onRight(this)) width - size - dp(EDGE_DP) else dp(EDGE_DP)
        bubbleParams.y = (top - size - BubbleSettings.aboveKeyboardPx(this, dp(8))).coerceAtLeast(dp(48))
        if (bubbleShown) {
            runCatching { windowManager.updateViewLayout(bubble, bubbleParams) }
        } else {
            runCatching { windowManager.addView(bubble, bubbleParams) }.onSuccess { bubbleShown = true }
        }
    }

    private fun hideBubble() {
        if (bubbleShown) runCatching { windowManager.removeView(bubble) }
        bubbleShown = false
    }

    /** The disc follows the state ([BubbleDisc]); at rest it takes the opacity set in the app. */
    private fun refreshBubble() {
        val ready = engine.isReady
        bubbleLook = when (state) {
            State.IDLE -> if (ready) BubbleLook.READY else BubbleLook.UNLOADED
            State.RECORDING -> BubbleLook.RECORDING
            State.FINISHING -> BubbleLook.BUSY
        }
        bubble.alpha = when {
            state != State.IDLE -> 1f
            ready -> BubbleSettings.idleOpacity(this)
            else -> BubbleSettings.unloadedOpacity(this)
        }
    }

    private enum class Touch { NONE, PENDING, DRAGGING, LONG }

    private var touch = Touch.NONE
    private var downRawX = 0f
    private var downRawY = 0f
    private var downX = 0
    private var downY = 0
    private val longPress = Runnable {
        if (touch == Touch.PENDING && state == State.IDLE) {
            touch = Touch.LONG
            bubble.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            showMenu()
        }
    }

    private fun handleTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                downX = bubbleParams.x
                downY = bubbleParams.y
                touch = Touch.PENDING
                mainHandler.postDelayed(longPress, LONG_PRESS_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (touch == Touch.PENDING && (abs(dx) > dp(TAP_SLOP_DP) || abs(dy) > dp(TAP_SLOP_DP))) {
                    mainHandler.removeCallbacks(longPress)
                    touch = Touch.DRAGGING
                }
                if (touch == Touch.DRAGGING) {
                    bubbleParams.x = downX + dx.roundToInt()
                    bubbleParams.y = downY + dy.roundToInt()
                    runCatching { windowManager.updateViewLayout(bubble, bubbleParams) }
                }
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPress)
                when (touch) {
                    Touch.PENDING -> bubble.performClick()
                    Touch.DRAGGING -> dropBubble()
                    else -> {}
                }
                touch = Touch.NONE
            }
            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPress)
                if (touch == Touch.DRAGGING) dropBubble()
                touch = Touch.NONE
            }
        }
        return true
    }

    /** Snaps to the nearer edge and remembers the side and the height above the keyboard. */
    private fun dropBubble() {
        val width = resources.displayMetrics.widthPixels
        val size = dp(windowDp)
        val right = bubbleParams.x + size / 2 > width / 2
        val above = ((keyboardTop ?: resources.displayMetrics.heightPixels) - bubbleParams.y - size).coerceAtLeast(0)
        BubbleSettings.setPosition(this, right, above)
        positionBubble()
    }

    private fun onTap() {
        when (state) {
            State.IDLE -> {
                dismissUndo()
                startDictation()
            }
            State.RECORDING -> stopDictation()
            State.FINISHING -> {}
        }
    }

    // MARK: - Dictation

    private fun startDictation() {
        if (!audioRecorder.hasPermission) return toast(R.string.toast_no_mic)
        dismissCard()
        dismissMenu()
        dismissLearn()
        ensureEngineMatchesSettings()
        if (engine is GeminiCloudEngine && !engine.isReady) return toast(R.string.error_no_api_key)
        mainHandler.removeCallbacks(unloadRunnable)

        lateinit var d: Dictation
        d = Dictation(
            context = this,
            engine = engine,
            useLive = engine is GeminiCloudEngine && EngineSettings.model(this) == GeminiModelCatalog.LIVE,
            pauseMs = BubbleSettings.silenceMs(this),
            onCaption = { text ->
                val shown = Dictionary.apply(this, text)
                mainHandler.post { if (dictation === d) captionText = shown }
            },
            onPhrase = { text -> mainHandler.post { if (dictation === d) commit(text) } },
            // Said at once (the dictation goes on); at the end a toast says the recording is in history.
            onError = { message -> mainHandler.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() } },
        )
        if (!audioRecorder.start { d.onAudio(it) }) {
            d.cancel()
            return toast(R.string.toast_mic_failed)
        }
        dictation = d
        session = null
        sessionText.setLength(0)
        state = State.RECORDING
        LyrebirdAccessibilityService.dictating = true
        captionText = ""
        finishing = false
        showCaption()
        refreshBubble()
        if (engine is LocalTranscriptionEngine && !engine.isReady) preload()
    }

    /**
     * A phrase said before a pause (or the last one, at the end): saved to this dictation's history entry first,
     * then inserted at the cursor of whatever field has focus now.
     */
    private fun commit(raw: String) {
        val text = Dictionary.apply(this, raw)
        if (text.isBlank() && !text.contains('\n')) return
        if (sessionText.isNotEmpty() && !sessionText.endsWith("\n") && !text.startsWith("\n")) sessionText.append(' ')
        sessionText.append(text)
        runCatching {
            val id = session
            if (id == null) session = HistoryStore.add(this, sessionText.toString(), null).timestampMs
            else HistoryStore.updateText(this, id, sessionText.toString())
        }
        enqueueInsert(text)
    }

    /** Ends the dictation (tap, keyboard closed, screen off): the last phrase goes in, the recording to history. */
    private fun stopDictation() {
        val d = dictation ?: return
        if (state != State.RECORDING) return
        state = State.FINISHING
        finishing = true
        refreshBubble()
        val samples = audioRecorder.stop()
        Thread {
            val result = runCatching { d.finish() }
            mainHandler.post {
                result.getOrNull()?.let(::commit)
                // The recording goes with the entry, so a dictation that failed or came out wrong can be redone.
                val id = session ?: if (samples.size > TranscriptionEngine.SAMPLE_RATE / 2 && (result.isFailure || d.incomplete)) {
                    runCatching { HistoryStore.add(this, "", null).timestampMs }.getOrNull()
                } else {
                    null
                }
                id?.let { Thread { runCatching { HistoryStore.attachAudio(this, it, samples) } }.start() }
                endWatchHold()
                dictation = null
                state = State.IDLE
                finishing = false
                hideCaption()
                refreshBubble()
                scheduleUnload()
                if (keyboardTop == null) hideBubble()
                when {
                    result.isFailure -> toast(getString(R.string.toast_transcription_failed, result.exceptionOrNull()?.message ?: ""))
                    d.incomplete -> toast(R.string.toast_incomplete)
                    session == null -> toast(R.string.toast_nothing_heard)
                }
            }
        }.start()
    }

    /** Drops what was said and not inserted yet, and stops listening. Phrases already inserted stay (Undo). */
    private fun cancelDictation() {
        val d = dictation ?: return
        if (state != State.RECORDING) return
        val samples = audioRecorder.stop()
        d.cancel()
        session?.let { id -> Thread { runCatching { HistoryStore.attachAudio(this, id, samples) } }.start() }
        endWatchHold()
        dictation = null
        state = State.IDLE
        hideCaption()
        refreshBubble()
        scheduleUnload()
        if (keyboardTop == null) hideBubble()
        toast(R.string.toast_discarded)
    }

    private fun endWatchHold() {
        LyrebirdAccessibilityService.dictating = false
        LyrebirdAccessibilityService.instance?.dictationEnded()
    }

    /** One insertion at a time: each pastes through the clipboard, so the next waits for the previous to land. */
    private fun enqueueInsert(text: String) {
        insertQueue.addLast(text)
        if (!inserting) insertNext()
    }

    private fun insertNext() {
        val text = insertQueue.removeFirstOrNull() ?: run { inserting = false; return }
        inserting = true
        val service = LyrebirdAccessibilityService.instance
        if (service == null) {
            showCard(text)
            return insertNext()
        }
        service.insertText(text) { ok ->
            if (!ok) showCard(text) else if (service.canUndo()) showUndo()
            insertNext()
        }
    }

    private fun undo() {
        dismissUndo()
        val service = LyrebirdAccessibilityService.instance ?: return toast(R.string.toast_undo_failed)
        service.undoLast { ok -> if (!ok) toast(R.string.toast_undo_failed) }
    }

    /** Words the user fixed right after a dictation: asked about the first time, applied after they repeat. */
    private fun onCorrections(pairs: List<Pair<String, String>>) {
        var ask: Replacement? = null
        for ((heard, write) in pairs) {
            val entry = Dictionary.learn(this, heard, write)
            when {
                entry.active && entry.seen == Replacement.LEARN_AFTER && !entry.confirmed ->
                    toast(getString(R.string.toast_learned, entry.heard, entry.write))
                !entry.active && ask == null -> ask = entry
            }
        }
        ask?.let { showLearn(it) }
    }

    // MARK: - Caption, card, menu

    /** Sits just above the bubble and grows upward with the text. (Touchable: Android caps pass-through overlays at 80 % opacity.) */
    private fun showCaption() {
        if (captionView != null || !bubbleShown) return
        val params = overlayParams(resources.displayMetrics.widthPixels - dp(24), WindowManager.LayoutParams.WRAP_CONTENT, touchable = true)
            .apply { x = dp(12) }
        captionView = overlayView(this, owner, { palette }) {
            LiveCaption(captionText, finishing, onNewLine = { dictation?.newLine() }, onCancel = ::cancelDictation)
        }.apply { aboveBubble(params) }.also { windowManager.addView(it, params) }
    }

    private fun hideCaption() {
        captionView?.let { runCatching { windowManager.removeView(it) } }
        captionView = null
    }

    private fun showCard(text: String) {
        if (cardView != null) {
            cardText = if (text.startsWith("\n")) cardText + text else "$cardText $text"
            return
        }
        cardText = text
        val params = overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT, touchable = true)
            .apply { y = dp(40) }
        cardView = overlayView(this, owner, { palette }) {
            Box(Modifier.padding(horizontal = 12.dp)) {
                FallbackCard(
                    text = cardText,
                    onCopy = {
                        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("lyrebird", cardText))
                        toast(R.string.toast_copied)
                        dismissCard()
                    },
                    onInsert = {
                        val service = LyrebirdAccessibilityService.instance
                        if (service == null) {
                            toast(R.string.toast_accessibility_off)
                        } else {
                            service.insertText(cardText) { ok -> if (ok) dismissCard() else toast(R.string.toast_tap_field_first) }
                        }
                    },
                    onDismiss = ::dismissCard,
                )
            }
        }.also { windowManager.addView(it, params) }
    }

    private fun dismissCard() {
        cardView?.let { runCatching { windowManager.removeView(it) } }
        cardView = null
    }

    private fun showMenu() {
        if (menuView != null) return
        dismissUndo()
        val width = dp(MENU_DP)
        val params = overlayParams(width, WindowManager.LayoutParams.WRAP_CONTENT, touchable = true).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            x = if (BubbleSettings.onRight(this@OverlayService)) resources.displayMetrics.widthPixels - width - dp(EDGE_DP) else dp(EDGE_DP)
            y = (bubbleParams.y - dp(MENU_HEIGHT_DP)).coerceAtLeast(0)
        }
        val canUndo = LyrebirdAccessibilityService.instance?.canUndo() == true
        menuView = overlayView(this, owner, { palette }) {
            BubbleMenu(
                onUndo = if (canUndo) { { dismissMenu(); undo() } } else null,
                onHistory = { dismissMenu(); openApp(MainActivity.SCREEN_HISTORY) },
                onSettings = { dismissMenu(); openApp(null) },
                onTurnOff = { dismissMenu(); stopSelf() },
            )
        }.apply {
            setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) dismissMenu()
                false
            }
            aboveBubble(params)
        }.also { windowManager.addView(it, params) }
    }

    /** Keeps an overlay's bottom on the bubble's top as its height changes. */
    private fun View.aboveBubble(params: WindowManager.LayoutParams) {
        addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val y = (bubbleParams.y - v.height).coerceAtLeast(0)
            if (params.y != y) {
                params.y = y
                runCatching { windowManager.updateViewLayout(v, params) }
            }
        }
    }

    /** "Undo" beside the bubble (on its inner side) for [UNDO_SHOWN_MS]. */
    private fun showUndo() {
        dismissUndo()
        if (!bubbleShown) return
        val right = BubbleSettings.onRight(this)
        val params = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, touchable = true)
        params.y = bubbleParams.y
        params.x = if (right) 0 else bubbleParams.x + dp(windowDp)
        undoView = overlayView(this, owner, { palette }) {
            Box(Modifier.padding(4.dp)) { UndoPill(::undo) }
        }.apply {
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val x = if (right) bubbleParams.x - v.width else params.x
                val y = bubbleParams.y + (dp(windowDp) - v.height) / 2
                if (params.x != x || params.y != y) {
                    params.x = x
                    params.y = y
                    runCatching { windowManager.updateViewLayout(v, params) }
                }
            }
        }.also { windowManager.addView(it, params) }
        mainHandler.postDelayed(hideUndo, UNDO_SHOWN_MS)
    }

    private fun dismissUndo() {
        mainHandler.removeCallbacks(hideUndo)
        undoView?.let { runCatching { windowManager.removeView(it) } }
        undoView = null
    }

    /** "Always replace X with Y?" above the bubble (or low on the screen if the keyboard has closed). */
    private fun showLearn(entry: Replacement) {
        dismissLearn()
        learnPair = entry.heard to entry.write
        val params = overlayParams(resources.displayMetrics.widthPixels - dp(24), WindowManager.LayoutParams.WRAP_CONTENT, touchable = true)
            .apply { x = dp(12) }
        learnView = overlayView(this, owner, { palette }) {
            LearnPrompt(
                learnPair.first,
                learnPair.second,
                onAlways = {
                    Dictionary.confirm(this, learnPair.first)
                    dismissLearn()
                    toast(getString(R.string.toast_learned, learnPair.first, learnPair.second))
                },
                onNotNow = ::dismissLearn,
            )
        }.apply {
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val bottom = if (bubbleShown) bubbleParams.y else resources.displayMetrics.heightPixels - dp(LEARN_BOTTOM_DP)
                val y = (bottom - v.height).coerceAtLeast(0)
                if (params.y != y) {
                    params.y = y
                    runCatching { windowManager.updateViewLayout(v, params) }
                }
            }
        }.also { windowManager.addView(it, params) }
        mainHandler.postDelayed(hideLearn, LEARN_SHOWN_MS)
    }

    private fun dismissLearn() {
        mainHandler.removeCallbacks(hideLearn)
        learnView?.let { runCatching { windowManager.removeView(it) } }
        learnView = null
    }

    private fun dismissMenu() {
        menuView?.let { runCatching { windowManager.removeView(it) } }
        menuView = null
    }

    private fun openApp(screen: String?) {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .apply { screen?.let { putExtra(MainActivity.EXTRA_SCREEN, it) } },
        )
    }

    /** Overlay windows never take focus (the keyboard and the field below keep it); positions are screen pixels. */
    private fun overlayParams(width: Int, height: Int, touchable: Boolean) = WindowManager.LayoutParams(
        width, height,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun toast(res: Int) = toast(getString(res))

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).roundToInt()

    // MARK: - Notification

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        /** Releases the offline model now (the Memory screen's button). */
        const val ACTION_RELEASE = "dev.hfps.lyrebird.RELEASE_MODEL"

        /** Whether the floating mic is on (this process). */
        @Volatile var running = false
            private set

        /** Whether the keyboard is open, i.e. the offline model may be needed for a dictation any moment. */
        @Volatile var keyboardOpen = false
            private set

        private const val CHANNEL_ID = "lyrebird-overlay"
        private const val NOTIFICATION_ID = 1
        private const val WINDOW_MARGIN_DP = 8 // around the disc, for its shadow
        private const val EDGE_DP = 8
        private const val MENU_DP = 260
        private const val MENU_HEIGHT_DP = 180
        private const val TAP_SLOP_DP = 10
        private const val LONG_PRESS_MS = 500L
        private const val UNDO_SHOWN_MS = 5000L
        private const val KEYBOARD_GONE_MS = 2500L
        private const val LEARN_SHOWN_MS = 12_000L
        private const val LEARN_BOTTOM_DP = 120

        /** Release the offline model this long after the last dictation or after the keyboard closes. */
        const val UNLOAD_AFTER_MS = 2 * 60 * 1000L
    }
}
