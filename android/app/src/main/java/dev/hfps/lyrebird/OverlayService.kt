package dev.hfps.lyrebird

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Owns the floating mic bubble: a draggable, always-on-top button that
 * records while held and, on release, transcribes and inserts the text
 * into whatever field is currently focused (via
 * [LyrebirdAccessibilityService]). Runs as a foreground service (type
 * `microphone`) so Android doesn't kill it while it's not the active app —
 * the whole point is dictating into *other* apps.
 */
class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var bubble: View
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var audioRecorder: AudioRecorder
    private lateinit var engine: TranscriptionEngine
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun createEngine(): TranscriptionEngine =
        if (EngineSettings.mode(this) == EngineMode.CLOUD) GeminiCloudEngine(this) else LocalTranscriptionEngine(this)

    /** Mirrors [TranscriptionEngine.isReady]'s "reload whenever the current
     * selection no longer matches" contract, but for the engine choice
     * itself — switching Local/Cloud in the app is picked up the next time
     * a recording starts, without restarting the service. */
    private fun ensureEngineMatchesSettings() {
        val desiredCloud = EngineSettings.mode(this) == EngineMode.CLOUD
        if ((engine is GeminiCloudEngine) != desiredCloud) {
            engine.release()
            engine = createEngine()
        }
    }

    private enum class TouchState { IDLE, PENDING, DRAGGING, RECORDING, CANCELLED }

    private var touchState = TouchState.IDLE
    private var downRawX = 0f
    private var downRawY = 0f
    private var downParamX = 0
    private var downParamY = 0
    private val holdRunnable = Runnable {
        if (touchState == TouchState.PENDING) {
            touchState = TouchState.RECORDING
            startRecording()
        }
    }
    /** Shared by the idle timer and the manual "Pausar" submenu action —
     * both just mean "free the model now"; only what triggers it differs. */
    private fun unloadEngine() {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        engine.release()
        setBubbleColor(COLOR_UNLOADED)
    }
    private val idleUnloadRunnable = Runnable { unloadEngine() }

    override fun onCreate() {
        super.onCreate()
        audioRecorder = AudioRecorder(this)
        engine = createEngine()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        addBubble()
        loadEngineAsync()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        mainHandler.removeCallbacks(holdRunnable)
        mainHandler.removeCallbacks(idleUnloadRunnable)
        removeBubble()
        engine.release()
        super.onDestroy()
    }

    /** Off the main thread — reading the ONNX weights can take a moment.
     * Used both at startup and to reload after [idleUnloadRunnable] has
     * freed them; the bubble stays draggable/tappable throughout, and a
     * dictation attempted mid-load just fails gracefully (see
     * [stopRecordingAndTranscribe]'s isReady check) rather than blocking. */
    private fun loadEngineAsync() {
        Thread {
            val result = runCatching { engine.load() }
            if (result.isFailure) {
                mainHandler.post {
                    showToast(result.exceptionOrNull()?.message ?: "Engine isn't ready — check settings in the lyrebird app")
                    stopSelf()
                }
            } else {
                mainHandler.post {
                    setBubbleColor(COLOR_IDLE)
                    scheduleIdleUnload()
                }
            }
        }.start()
    }

    /** The bubble's resting color reflects whether the model is actually
     * in memory right now — grayed out (see [COLOR_UNLOADED]) after an
     * idle unload, back to normal once a recording reloads it. */
    private fun idleColor() = if (engine.isReady) COLOR_IDLE else COLOR_UNLOADED

    private fun scheduleIdleUnload() {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        mainHandler.postDelayed(idleUnloadRunnable, IDLE_UNLOAD_MS)
    }

    // MARK: - Bubble

    private fun addBubble() {
        val size = dp(56)
        bubble = FrameLayout(this).apply {
            background = pillDrawable(COLOR_UNLOADED)
            addView(
                ImageView(this@OverlayService).apply {
                    setImageResource(android.R.drawable.ic_btn_speak_now)
                    setColorFilter(Color.WHITE)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                },
                FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER),
            )
        }

        params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Same dp(24) margin snapToEdge() uses — this used to be a raw
            // 24px, which reads as a much thinner margin than post-drag on
            // any screen denser than 1x.
            x = dp(24)
            y = 300
        }

        bubble.setOnTouchListener { _, event -> handleTouch(event) }
        windowManager.addView(bubble, params)
    }

    private fun removeBubble() {
        if (::bubble.isInitialized) {
            runCatching { windowManager.removeView(bubble) }
        }
    }

    /**
     * Four gestures share one bubble, disambiguated the way chat-head-style
     * overlays and voice-message UIs do it:
     * - Quick tap (down, up again with no real movement) → the submenu.
     * - Down, then move right away → drag, to reposition the bubble.
     * - Down, held still for [HOLD_DELAY_MS] → recording starts, locked in
     *   place (no more accidental cancels from a twitchy finger once it's
     *   actually recording).
     * - While recording, slide sideways past [CANCEL_SLIDE_DP] → cancels,
     *   same as WhatsApp's voice-note slide-to-cancel.
     */
    private fun handleTouch(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                downParamX = params.x
                downParamY = params.y
                touchState = TouchState.PENDING
                mainHandler.postDelayed(holdRunnable, HOLD_DELAY_MS)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                when (touchState) {
                    TouchState.PENDING -> {
                        if (abs(dx) > dp(TAP_SLOP_DP) || abs(dy) > dp(TAP_SLOP_DP)) {
                            mainHandler.removeCallbacks(holdRunnable)
                            touchState = TouchState.DRAGGING
                            dragTo(dx, dy)
                        }
                    }
                    TouchState.DRAGGING -> dragTo(dx, dy)
                    TouchState.RECORDING -> {
                        if (abs(dx) > dp(CANCEL_SLIDE_DP)) {
                            touchState = TouchState.CANCELLED
                            cancelRecording()
                            showToast("Cancelado")
                        }
                    }
                    else -> {}
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                when (touchState) {
                    TouchState.PENDING -> {
                        mainHandler.removeCallbacks(holdRunnable)
                        showSubmenu()
                    }
                    TouchState.DRAGGING -> snapToEdge()
                    TouchState.RECORDING -> stopRecordingAndTranscribe()
                    else -> {}
                }
                touchState = TouchState.IDLE
                return true
            }
        }
        return false
    }

    private fun dragTo(dx: Float, dy: Float) {
        params.x = downParamX + dx.roundToInt()
        params.y = downParamY + dy.roundToInt()
        runCatching { windowManager.updateViewLayout(bubble, params) }
    }

    /** Snaps the bubble to whichever screen edge it's closer to on release
     * — chat-head-style, and directly addresses it being too easy to drop
     * the bubble in some awkward spot mid-screen. */
    private fun snapToEdge() {
        val metrics = resources.displayMetrics
        val size = params.width
        val center = params.x + size / 2
        params.x = if (center < metrics.widthPixels / 2) dp(24) else metrics.widthPixels - size - dp(24)
        params.y = params.y.coerceIn(0, metrics.heightPixels - size)
        runCatching { windowManager.updateViewLayout(bubble, params) }
    }

    // MARK: - Submenu

    private fun showSubmenu() {
        val themedContext = ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_Light)
        val popup = PopupMenu(themedContext, bubble)
        popup.menu.add(0, MENU_HISTORY, 0, "Abrir histórico")
        popup.menu.add(0, MENU_MODELS, 1, "Escolher modelo")
        popup.menu.add(0, MENU_PAUSE, 2, "Pausar")
        popup.menu.add(0, MENU_STOP, 3, "Parar atalho")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_HISTORY, MENU_MODELS -> {
                    startActivity(Intent(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }
                MENU_PAUSE -> {
                    pauseEngine()
                    true
                }
                MENU_STOP -> {
                    stopSelf()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    /** On-demand version of [idleUnloadRunnable] — same effect, triggered
     * from the submenu instead of the 10-minute timer. */
    private fun pauseEngine() {
        unloadEngine()
        showToast("Pausado — modelo liberado da memória")
    }

    // MARK: - Recording

    private fun startRecording() {
        if (!audioRecorder.hasPermission) {
            showToast("Microphone permission not granted — open lyrebird to fix it")
            touchState = TouchState.IDLE
            return
        }
        mainHandler.removeCallbacks(idleUnloadRunnable)
        ensureEngineMatchesSettings()
        if (!engine.isReady) loadEngineAsync()
        setBubbleColor(COLOR_RECORDING)
        audioRecorder.start()
    }

    private fun cancelRecording() {
        audioRecorder.stop()  // discard result — slid to cancel, not a dictation
        setBubbleColor(idleColor())
        scheduleIdleUnload()
    }

    private fun stopRecordingAndTranscribe() {
        setBubbleColor(COLOR_TRANSCRIBING)
        val samples = audioRecorder.stop()

        Thread {
            try {
                check(engine.isReady) { "model still loading — try again in a moment" }
                val text = engine.transcribe(samples)
                mainHandler.post {
                    setBubbleColor(idleColor())
                    scheduleIdleUnload()
                    if (text.isNotBlank()) {
                        HistoryStore.add(this@OverlayService, text)
                        val inserted = LyrebirdAccessibilityService.instance?.insertText(text) ?: false
                        if (!inserted) {
                            showToast("Couldn't insert — enable Accessibility for lyrebird, or no field is focused")
                        }
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    setBubbleColor(idleColor())
                    scheduleIdleUnload()
                    showToast("Transcription failed: ${e.message}")
                }
            }
        }.start()
    }

    /** Also sets the bubble's resting opacity from [BubbleSettings] —
     * IDLE/UNLOADED get whatever the user configured, RECORDING/
     * TRANSCRIBING always stay fully opaque since those need to be seen. */
    private fun setBubbleColor(color: Int) {
        (bubble.background as? GradientDrawable)?.setColor(color)
        bubble.alpha = when (color) {
            COLOR_IDLE -> BubbleSettings.idleOpacity(this)
            COLOR_UNLOADED -> BubbleSettings.unloadedOpacity(this)
            else -> 1f
        }
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun pillDrawable(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).roundToInt()

    // MARK: - Notification

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "lyrebird overlay", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("lyrebird")
            .setContentText("Floating mic is active — hold it anywhere to dictate")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "lyrebird-overlay"
        private const val NOTIFICATION_ID = 1
        private const val COLOR_IDLE = 0xFF6B4EA0.toInt()
        private const val COLOR_UNLOADED = 0xFFA8A8A8.toInt()
        private const val COLOR_RECORDING = 0xFFD9534F.toInt()
        private const val COLOR_TRANSCRIBING = 0xFFE8A33D.toInt()
        private const val MENU_HISTORY = 1
        private const val MENU_STOP = 2
        private const val MENU_MODELS = 3
        private const val MENU_PAUSE = 4

        /** How still you have to hold before it counts as "recording" and
         * not "about to drag" — short enough to feel immediate. */
        private const val HOLD_DELAY_MS = 150L

        /** Movement past this, before [HOLD_DELAY_MS] elapses, means drag
         * instead of hold. */
        private const val TAP_SLOP_DP = 8

        /** Horizontal slide past this, while recording, cancels it —
         * WhatsApp's voice-note gesture. */
        private const val CANCEL_SLIDE_DP = 100

        /** Free the ONNX session after this long unused; reloaded on
         * demand the next time recording starts. */
        private const val IDLE_UNLOAD_MS = 10 * 60 * 1000L
    }
}
