package dev.hfps.lyrebird

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.log10

/**
 * The dictation both ways of dictating share: the floating mic ([OverlayService]) and the keyboard ([LyrebirdIme]).
 * One engine (the offline model is in memory once for both), one recording at a time, the same dictionary and
 * history. The UI that starts a dictation is its [Client]: it shows what is being said and puts each phrase in the
 * field. Main thread only; [init] before anything else.
 *
 * A dictation ends on [stop] (the last phrase goes in), [cancel] (it is dropped) or the screen turning off.
 */
@SuppressLint("StaticFieldLeak") // holds the application context only
object DictationCore {

    interface Client {
        /** What is said and not inserted yet, dictionary applied. */
        fun onCaption(text: String)

        /** A phrase (dictionary applied, already in history) to put at the cursor now. */
        fun onInsert(text: String)

        /** The dictation is over: everything said was handed to [onInsert], or dropped by [cancel]. */
        fun onEnded()
    }

    enum class State { IDLE, RECORDING, FINISHING }

    var state = State.IDLE
        private set

    /** The UI the current dictation belongs to (null when idle). */
    var client: Client? = null
        private set

    /** Called on the main thread whenever [state] or the engine's readiness changes (the mic's look). */
    val listeners = LinkedHashSet<() -> Unit>()

    val engineReady: Boolean get() = engine.isReady

    /** Something said is still on its way to the field (being transcribed, captioned or finishing): Undo waits. */
    var pending by mutableStateOf(false)
        private set

    /** The last [LEVEL_BARS] input levels (0 silence to 1 loud), newest last, while recording. */
    var levels by mutableStateOf(emptyList<Float>())
        private set

    private lateinit var app: Context
    private lateinit var recorder: AudioRecorder
    private lateinit var engine: TranscriptionEngine
    private val handler = Handler(Looper.getMainLooper())
    private var dictation: Dictation? = null
    private var session: Long? = null // this dictation's history entry, once something was inserted
    private val sessionText = StringBuilder()
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = stop()
    }
    private val unload = Runnable { if (state == State.IDLE) releaseInBackground(engine) }

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        recorder = AudioRecorder(app)
        engine = createEngine()
    }

    // MARK: - Engine

    private fun createEngine(): TranscriptionEngine =
        if (EngineSettings.mode(app) == EngineMode.CLOUD) GeminiCloudEngine(app) else LocalTranscriptionEngine.shared(app)

    /** Picks up an engine switch made in the app since the last dictation. */
    private fun ensureEngineMatchesSettings() {
        if ((engine is GeminiCloudEngine) != (EngineSettings.mode(app) == EngineMode.CLOUD)) {
            releaseInBackground(engine)
            engine = createEngine()
        }
    }

    /** Release waits for a load or a phrase in progress, so it never runs on the main thread. */
    private fun releaseInBackground(e: TranscriptionEngine) = Thread {
        e.release()
        handler.post(::notifyListeners)
    }.start()

    /** A keyboard opened: load the offline model now so the first phrase does not wait for it. */
    fun preload() {
        ensureEngineMatchesSettings()
        scheduleUnload()
        if (engine.isReady || engine !is LocalTranscriptionEngine) return notifyListeners()
        val e = engine
        Thread {
            runCatching { e.load() }
            handler.post(::notifyListeners)
        }.start()
    }

    /** Releases the offline model [UNLOAD_AFTER_MS] from now unless something uses it before. */
    fun scheduleUnload() {
        handler.removeCallbacks(unload)
        handler.postDelayed(unload, UNLOAD_AFTER_MS)
    }

    /** Releases the offline model now (the Memory screen, the floating mic turned off), unless dictating. */
    fun releaseNow() = unload.run()

    // MARK: - Dictation

    /** Starts listening for [client]. False (with a toast saying why) when it cannot. */
    fun start(client: Client): Boolean {
        if (state != State.IDLE) return false.also { toast(R.string.toast_busy) }
        if (!recorder.hasPermission) return false.also { toast(R.string.toast_no_mic) }
        ensureEngineMatchesSettings()
        if (engine is GeminiCloudEngine && !engine.isReady) return false.also { toast(R.string.error_no_api_key) }
        handler.removeCallbacks(unload)

        lateinit var d: Dictation
        d = Dictation(
            context = app,
            engine = engine,
            useLive = engine is GeminiCloudEngine && EngineSettings.model(app) == GeminiModelCatalog.LIVE,
            pauseMs = BubbleSettings.silenceMs(app),
            onCaption = { text ->
                val shown = Dictionary.apply(app, text)
                handler.post { if (dictation === d) client.onCaption(shown) }
            },
            onPhrase = { text -> handler.post { if (dictation === d) commit(text) } },
            // Said at once (the dictation goes on); at the end a toast says the recording is in history.
            onError = { message -> handler.post { Toast.makeText(app, message, Toast.LENGTH_LONG).show() } },
            onPending = { p -> handler.post { if (dictation === d) updatePending(p) } },
            onLevel = { rms -> handler.post { if (dictation === d) levels = (levels + level(rms)).takeLast(LEVEL_BARS) } },
        )
        if (!recorder.start { d.onAudio(it) }) {
            d.cancel()
            return false.also { toast(R.string.toast_mic_failed) }
        }
        dictation = d
        this.client = client
        session = null
        sessionText.setLength(0)
        levels = List(LEVEL_BARS) { 0f }
        pending = false
        state = State.RECORDING
        app.registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        notifyListeners()
        if (engine is LocalTranscriptionEngine && !engine.isReady) preload()
        return true
    }

    /** A line break at the cursor now, after what was said so far ([Dictation.newLine]). */
    fun newLine() {
        dictation?.newLine()
    }

    /**
     * A phrase said before a pause (or the last one, at the end): saved to this dictation's history entry first,
     * then handed to the client to insert.
     */
    private fun commit(raw: String) {
        val text = Dictionary.apply(app, raw)
        if (text.isBlank() && !text.contains('\n')) return
        if (sessionText.isNotEmpty() && !sessionText.endsWith("\n") && !text.startsWith("\n")) sessionText.append(' ')
        sessionText.append(text)
        runCatching {
            val id = session
            if (id == null) session = HistoryStore.add(app, sessionText.toString(), null).timestampMs
            else HistoryStore.updateText(app, id, sessionText.toString())
        }
        client?.onInsert(text)
    }

    /** Ends the dictation: the last phrase goes in, the recording to history. */
    fun stop() {
        val d = dictation ?: return
        if (state != State.RECORDING) return
        state = State.FINISHING
        levels = emptyList()
        pending = true
        notifyListeners()
        val samples = recorder.stop()
        Thread {
            val result = runCatching { d.finish() }
            handler.post {
                result.getOrNull()?.let(::commit)
                // The recording goes with the entry, so a dictation that failed or came out wrong can be redone.
                val id = session ?: if (samples.size > TranscriptionEngine.SAMPLE_RATE / 2 && (result.isFailure || d.incomplete)) {
                    runCatching { HistoryStore.add(app, "", null).timestampMs }.getOrNull()
                } else {
                    null
                }
                id?.let { Thread { runCatching { HistoryStore.attachAudio(app, it, samples) } }.start() }
                when {
                    result.isFailure -> toast(app.getString(R.string.toast_transcription_failed, result.exceptionOrNull()?.message ?: ""))
                    d.incomplete -> toast(R.string.toast_incomplete)
                    session == null -> toast(R.string.toast_nothing_heard)
                }
                end()
            }
        }.start()
    }

    /** Drops what was said and not inserted yet, and stops listening. Phrases already inserted stay. */
    fun cancel() {
        val d = dictation ?: return
        if (state != State.RECORDING) return
        val samples = recorder.stop()
        d.cancel()
        levels = emptyList()
        session?.let { id -> Thread { runCatching { HistoryStore.attachAudio(app, id, samples) } }.start() }
        toast(R.string.toast_discarded)
        end()
    }

    private fun end() {
        runCatching { app.unregisterReceiver(screenOff) }
        val c = client
        dictation = null
        client = null
        state = State.IDLE
        pending = false
        scheduleUnload()
        c?.onEnded()
        notifyListeners()
    }

    // MARK: - Learning

    /**
     * Words the user fixed right after a dictation: each is counted; one that now applies by itself is announced.
     * Returns the first one to ask about ("Always replace X with Y?"), if any.
     */
    fun learn(pairs: List<Pair<String, String>>): Replacement? {
        var ask: Replacement? = null
        for ((heard, write) in pairs) {
            val entry = Dictionary.learn(app, heard, write)
            when {
                entry.active && entry.seen == Replacement.LEARN_AFTER && !entry.confirmed ->
                    toast(app.getString(R.string.toast_learned, entry.heard, entry.write))
                !entry.active && ask == null -> ask = entry
            }
        }
        return ask
    }

    /** "Always" on the learn prompt. */
    fun confirm(entry: Pair<String, String>) {
        Dictionary.confirm(app, entry.first)
        toast(app.getString(R.string.toast_learned, entry.first, entry.second))
    }

    private fun updatePending(p: Boolean) {
        val now = p || state == State.FINISHING
        if (pending == now) return
        pending = now
        notifyListeners()
    }

    /** RMS to 0..1 on a log scale: -55 dBFS (room noise) is flat, -15 dBFS (close speech) full. */
    private fun level(rms: Float) = ((20 * log10(rms.coerceAtLeast(1e-6f)) + 55f) / 40f).coerceIn(0f, 1f)

    private fun notifyListeners() = listeners.toList().forEach { it() }

    fun toast(res: Int) = toast(app.getString(res))

    fun toast(message: String) = Toast.makeText(app, message, Toast.LENGTH_SHORT).show()

    /** Release the offline model this long after the last dictation or after the keyboard closes. */
    const val UNLOAD_AFTER_MS = 2 * 60 * 1000L
    const val LEVEL_BARS = 24
}
