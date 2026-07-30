package dev.hfps.lyrebird

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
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

    private var isRecording = false
    private var isDragging = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var downParamX = 0
    private var downParamY = 0

    override fun onCreate() {
        super.onCreate()
        audioRecorder = AudioRecorder(this)
        engine = TranscriptionEngine(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        addBubble()

        // Off the main thread — reading ~640MB of ONNX weights can take a
        // moment. The bubble is already up and draggable while this runs;
        // recording just fails gracefully (see stopRecordingAndTranscribe)
        // if you dictate before it finishes.
        Thread {
            val result = runCatching { engine.load() }
            if (result.isFailure) {
                mainHandler.post {
                    showToast("Model isn't ready — re-download it in the lyrebird app")
                    stopSelf()
                }
            }
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        removeBubble()
        engine.release()
        super.onDestroy()
    }

    // MARK: - Bubble

    private fun addBubble() {
        val size = dp(56)
        bubble = FrameLayout(this).apply {
            background = pillDrawable(COLOR_IDLE)
            addView(
                TextView(this@OverlayService).apply {
                    text = "🎙"
                    textSize = 22f
                    gravity = Gravity.CENTER
                },
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
            )
        }

        params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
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

    /** Drag-vs-hold-to-record, same disambiguation "chat head"-style
     * floating bubbles use: recording starts immediately on touch-down;
     * if the finger moves past a small threshold before release, that's
     * treated as a drag instead (recording is cancelled, not transcribed)
     * and subsequent moves reposition the bubble. */
    private fun handleTouch(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                downParamX = params.x
                downParamY = params.y
                isDragging = false
                startRecording()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!isDragging && (abs(dx) > dp(12) || abs(dy) > dp(12))) {
                    isDragging = true
                    cancelRecording()
                }
                if (isDragging) {
                    params.x = downParamX + dx.roundToInt()
                    params.y = downParamY + dy.roundToInt()
                    runCatching { windowManager.updateViewLayout(bubble, params) }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!isDragging) {
                    stopRecordingAndTranscribe()
                }
                isDragging = false
                return true
            }
        }
        return false
    }

    // MARK: - Recording

    private fun startRecording() {
        if (!audioRecorder.hasPermission) {
            showToast("Microphone permission not granted — open lyrebird to fix it")
            return
        }
        isRecording = true
        setBubbleColor(COLOR_RECORDING)
        audioRecorder.start()
    }

    private fun cancelRecording() {
        if (!isRecording) return
        isRecording = false
        audioRecorder.stop()  // discard result — this was a drag, not a dictation
        setBubbleColor(COLOR_IDLE)
    }

    private fun stopRecordingAndTranscribe() {
        if (!isRecording) return
        isRecording = false
        setBubbleColor(COLOR_TRANSCRIBING)
        val samples = audioRecorder.stop()

        Thread {
            try {
                check(engine.isReady) { "model still loading — try again in a moment" }
                val text = engine.transcribe(samples)
                mainHandler.post {
                    setBubbleColor(COLOR_IDLE)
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
                    setBubbleColor(COLOR_IDLE)
                    showToast("Transcription failed: ${e.message}")
                }
            }
        }.start()
    }

    private fun setBubbleColor(color: Int) {
        (bubble.background as? GradientDrawable)?.setColor(color)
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
        private const val COLOR_RECORDING = 0xFFD9534F.toInt()
        private const val COLOR_TRANSCRIBING = 0xFFE8A33D.toInt()
    }
}
