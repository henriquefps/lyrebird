package dev.hfps.lyrebird

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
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
import android.widget.ImageView
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.hfps.lyrebird.designsystem.theme.HfpsTokens
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The floating mic. It shows only while the soft keyboard is on screen (reported by
 * [LyrebirdAccessibilityService]) and sits just above it. Tap to start, tap again to stop; a pause also stops it
 * ([Dictation]). Drag to move (it snaps to the nearest edge), long-press for the menu. While recording, a live
 * caption shows what has been understood; if the text cannot be inserted, a card keeps it on screen.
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

    private lateinit var bubble: FrameLayout
    private lateinit var bubbleIcon: ImageView
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private var bubbleShown = false

    private var captionText by mutableStateOf("")
    private var finishing by mutableStateOf(false)
    private var captionView: View? = null
    private var cardText by mutableStateOf("")
    private var cardView: View? = null
    private var menuView: View? = null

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
        onKeyboard(LyrebirdAccessibilityService.instance?.keyboardTop)
        Thread { HistoryStore.pruneAudio(this) }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELEASE && state == State.IDLE) unloadRunnable.run()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        LyrebirdAccessibilityService.keyboardListener = null
        mainHandler.removeCallbacksAndMessages(null)
        if (state == State.RECORDING) {
            audioRecorder.stop()
            dictation?.cancel()
        }
        listOfNotNull(captionView, cardView, menuView).forEach { runCatching { windowManager.removeView(it) } }
        if (bubbleShown) runCatching { windowManager.removeView(bubble) }
        owner.destroy()
        releaseInBackground(engine)
        super.onDestroy()
    }

    private fun createEngine(): TranscriptionEngine =
        if (EngineSettings.mode(this) == EngineMode.CLOUD) GeminiCloudEngine(this) else LocalTranscriptionEngine(this)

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
        if (top != null) {
            positionBubble()
            preload()
        } else {
            dismissMenu()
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
        bubbleIcon = ImageView(this)
        bubble = FrameLayout(this).apply {
            val circle = FrameLayout(this@OverlayService).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL }
                elevation = dp(2).toFloat()
                addView(bubbleIcon, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            }
            addView(circle, FrameLayout.LayoutParams(dp(BUBBLE_DP), dp(BUBBLE_DP), Gravity.CENTER))
            contentDescription = getString(R.string.bubble_description)
            setOnClickListener { onTap() } // also what TalkBack's double-tap does
            setOnTouchListener { _, e -> handleTouch(e) }
        }
        bubbleParams = overlayParams(dp(WINDOW_DP), dp(WINDOW_DP), touchable = true)
        refreshBubble()
    }

    private fun positionBubble() {
        val top = keyboardTop ?: return
        val width = resources.displayMetrics.widthPixels
        val size = dp(WINDOW_DP)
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

    /** Idle: a card-coloured disc, mic in violet when ready (muted while the model is not loaded). Busy: violet. */
    private fun refreshBubble() {
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val primary = (if (dark) HfpsTokens.Dark.primary else HfpsTokens.Light.primary).toArgb()
        val onPrimary = (if (dark) HfpsTokens.Dark.primaryForeground else HfpsTokens.Light.primaryForeground).toArgb()
        val card = (if (dark) HfpsTokens.Dark.card else HfpsTokens.Light.card).toArgb()
        val muted = (if (dark) HfpsTokens.Dark.mutedForeground else HfpsTokens.Light.mutedForeground).toArgb()
        val border = (if (dark) HfpsTokens.Dark.border else HfpsTokens.Light.border).toArgb()
        val circle = bubble.getChildAt(0)
        val disc = circle.background as GradientDrawable
        val ready = engine.isReady
        when (state) {
            State.IDLE -> {
                disc.setColor(card)
                disc.setStroke(dp(1), border)
                bubbleIcon.setImageResource(R.drawable.ic_bubble_mic)
                bubbleIcon.setColorFilter(if (ready) primary else muted)
                bubble.alpha = if (ready) BubbleSettings.idleOpacity(this) else BubbleSettings.unloadedOpacity(this)
            }
            State.RECORDING, State.FINISHING -> {
                disc.setColor(primary)
                disc.setStroke(0, 0)
                bubbleIcon.setImageResource(if (state == State.RECORDING) R.drawable.ic_bubble_stop else R.drawable.ic_bubble_busy)
                bubbleIcon.setColorFilter(onPrimary)
                bubble.alpha = 1f
            }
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
        val size = dp(WINDOW_DP)
        val right = bubbleParams.x + size / 2 > width / 2
        val above = ((keyboardTop ?: resources.displayMetrics.heightPixels) - bubbleParams.y - size).coerceAtLeast(0)
        BubbleSettings.setPosition(this, right, above)
        positionBubble()
    }

    private fun onTap() {
        when (state) {
            State.IDLE -> startDictation()
            State.RECORDING -> stopDictation()
            State.FINISHING -> {}
        }
    }

    // MARK: - Dictation

    private fun startDictation() {
        if (!audioRecorder.hasPermission) return toast(R.string.toast_no_mic)
        dismissCard()
        dismissMenu()
        ensureEngineMatchesSettings()
        if (engine is GeminiCloudEngine && !engine.isReady) return toast(R.string.error_no_api_key)
        mainHandler.removeCallbacks(unloadRunnable)

        val live = if (engine is GeminiCloudEngine && EngineSettings.model(this) == GeminiModelCatalog.LIVE) {
            GeminiLiveSession(this) { text -> mainHandler.post { captionText = text } }
        } else {
            null
        }
        lateinit var d: Dictation
        d = Dictation(
            context = this,
            engine = engine,
            live = live,
            silenceMs = BubbleSettings.silenceMs(this),
            onCaption = { text -> mainHandler.post { captionText = text } },
            onAutoStop = { mainHandler.post { if (dictation === d && state == State.RECORDING) stopDictation() } },
        )
        if (!audioRecorder.start { d.onAudio(it) }) {
            d.cancel()
            return toast(R.string.toast_mic_failed)
        }
        dictation = d
        state = State.RECORDING
        captionText = ""
        finishing = false
        showCaption()
        refreshBubble()
        if (engine is LocalTranscriptionEngine && !engine.isReady) preload()
    }

    private fun stopDictation() {
        val d = dictation ?: return
        state = State.FINISHING
        finishing = true
        refreshBubble()
        val samples = audioRecorder.stop()
        Thread {
            val result = runCatching { d.finish(samples) }
            val text = result.getOrNull().orEmpty()
            // Saved before any insertion attempt; a failed transcription keeps its audio so it can be redone.
            if (text.isNotBlank() || (result.isFailure && samples.size > TranscriptionEngine.SAMPLE_RATE / 2)) {
                runCatching { HistoryStore.add(this, text, samples) }
            }
            mainHandler.post {
                dictation = null
                state = State.IDLE
                finishing = false
                hideCaption()
                refreshBubble()
                scheduleUnload()
                if (keyboardTop == null) hideBubble()
                when {
                    result.isFailure -> toast(getString(R.string.toast_transcription_failed, result.exceptionOrNull()?.message ?: ""))
                    text.isBlank() -> toast(R.string.toast_nothing_heard)
                    else -> insert(text)
                }
            }
        }.start()
    }

    private fun insert(text: String) {
        val service = LyrebirdAccessibilityService.instance ?: return showCard(text)
        service.insertText(text) { ok -> if (!ok) showCard(text) }
    }

    // MARK: - Caption, card, menu

    /** Sits just above the bubble and grows upward with the text. (Touchable: Android caps pass-through overlays at 80 % opacity.) */
    private fun showCaption() {
        if (captionView != null || !bubbleShown) return
        val params = overlayParams(resources.displayMetrics.widthPixels - dp(24), WindowManager.LayoutParams.WRAP_CONTENT, touchable = true)
            .apply { x = dp(12) }
        captionView = overlayView(this, owner) { LiveCaption(captionText, finishing) }.apply {
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val y = (bubbleParams.y - v.height).coerceAtLeast(0)
                if (params.y != y) {
                    params.y = y
                    runCatching { windowManager.updateViewLayout(v, params) }
                }
            }
        }.also { windowManager.addView(it, params) }
    }

    private fun hideCaption() {
        captionView?.let { runCatching { windowManager.removeView(it) } }
        captionView = null
    }

    private fun showCard(text: String) {
        cardText = text
        if (cardView != null) return
        val params = overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT, touchable = true)
            .apply { y = dp(40) }
        cardView = overlayView(this, owner) {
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
        val width = dp(MENU_DP)
        val params = overlayParams(width, WindowManager.LayoutParams.WRAP_CONTENT, touchable = true).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            x = if (BubbleSettings.onRight(this@OverlayService)) resources.displayMetrics.widthPixels - width - dp(EDGE_DP) else dp(EDGE_DP)
            y = (bubbleParams.y - dp(MENU_HEIGHT_DP)).coerceAtLeast(0)
        }
        menuView = overlayView(this, owner) {
            BubbleMenu(
                onHistory = { dismissMenu(); openApp(MainActivity.SCREEN_HISTORY) },
                onSettings = { dismissMenu(); openApp(null) },
                onTurnOff = { dismissMenu(); stopSelf() },
            )
        }.apply {
            setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) dismissMenu()
                false
            }
        }.also { windowManager.addView(it, params) }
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

        private const val CHANNEL_ID = "lyrebird-overlay"
        private const val NOTIFICATION_ID = 1
        private const val BUBBLE_DP = 52
        private const val WINDOW_DP = 60
        private const val EDGE_DP = 8
        private const val MENU_DP = 260
        private const val MENU_HEIGHT_DP = 180
        private const val TAP_SLOP_DP = 10
        private const val LONG_PRESS_MS = 500L

        /** Release the offline model this long after the last dictation or after the keyboard closes. */
        const val UNLOAD_AFTER_MS = 2 * 60 * 1000L
    }
}
