package dev.hfps.lyrebird

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.k2fsa.sherpa.onnx.SpeechSegment
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** One audio shared to the app and where its transcription is. */
data class SharedItem(
    val id: Long,
    val name: String,
    val status: Status = Status.WAITING,
    val part: Int = 0,
    val parts: Int = 0,
    val text: String = "",
    val error: String? = null,
) {
    enum class Status { WAITING, DECODING, TRANSCRIBING, DONE, FAILED }
}

/**
 * Transcribes audio shared to the app, one file at a time in the order shared, in the process (not tied to the
 * screen, which only shows [items]). Each file is copied to the cache right away (the share's read permission
 * ends with the screen), decoded to 16 kHz mono, cut at pauses with the same VAD as dictation, transcribed by the
 * selected engine part by part, run through the [Dictionary] and saved to history marked as shared.
 */
object SharedAudio {
    private val copier = Executors.newSingleThreadExecutor()
    private val worker = Executors.newSingleThreadExecutor()
    private val _items = MutableStateFlow<List<SharedItem>>(emptyList())
    val items: StateFlow<List<SharedItem>> = _items
    private var nextId = 0L

    fun add(context: Context, uris: List<Uri>) {
        val app = context.applicationContext
        val added = uris.map { uri -> uri to SharedItem(nextId++, displayName(app, uri)) }
        _items.update { it + added.map { (_, item) -> item } }
        copier.execute {
            for ((uri, item) in added) {
                val file = File(app.cacheDir, "shared-${item.id}")
                val copied = runCatching {
                    app.contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
                }
                worker.execute {
                    if (copied.isSuccess) transcribe(app, item.id, file) else fail(item.id, copied.exceptionOrNull())
                    file.delete()
                }
            }
        }
    }

    /** Drops finished items from the list (the screen was closed); their text is in history. */
    fun clearFinished() = _items.update { list -> list.filter { it.status != SharedItem.Status.DONE && it.status != SharedItem.Status.FAILED } }

    private fun transcribe(context: Context, id: Long, file: File) {
        set(id) { it.copy(status = SharedItem.Status.DECODING) }
        val result = runCatching {
            val samples = AudioDecoder.decode(file)
            val engine: TranscriptionEngine =
                if (EngineSettings.mode(context) == EngineMode.CLOUD) GeminiCloudEngine(context) else LocalTranscriptionEngine.shared(context)
            engine.load()
            val parts = splitAtPauses(context, samples)
            set(id) { it.copy(status = SharedItem.Status.TRANSCRIBING, parts = parts.size) }
            val texts = parts.mapIndexed { i, part ->
                set(id) { it.copy(part = i + 1) }
                engine.transcribe(part)
            }
            val text = Dictionary.apply(context, texts.filter { it.isNotBlank() }.joinToString(" "))
            HistoryStore.add(context, text, samples, shared = true)
            text
        }
        result.onSuccess { text -> set(id) { it.copy(status = SharedItem.Status.DONE, text = text) } }
            .onFailure { fail(id, it) }
        // The overlay keeps the model while the keyboard is open; otherwise do not hold ~680 MB for nothing.
        val more = _items.value.any { it.status == SharedItem.Status.WAITING }
        if (!more && !OverlayService.keyboardOpen && !LyrebirdIme.shown) LocalTranscriptionEngine.shared(context).release()
    }

    /** Speech only, cut at pauses (parts of at most 20 s), as dictation does phrase by phrase. */
    private fun splitAtPauses(context: Context, samples: FloatArray): List<FloatArray> {
        val vad = Dictation.newVad(context)
        val parts = ArrayList<FloatArray>()
        try {
            var i = 0
            while (i < samples.size) {
                val end = minOf(i + AudioRecorder.CHUNK_SAMPLES, samples.size)
                vad.acceptWaveform(samples.copyOfRange(i, end))
                while (!vad.empty()) { parts.add(withPreRoll(samples, vad.front())); vad.pop() }
                i = end
            }
            vad.flush()
            while (!vad.empty()) { parts.add(withPreRoll(samples, vad.front())); vad.pop() }
        } finally {
            vad.release()
        }
        return parts
    }

    /** The part with [Dictation.PRE_ROLL_SAMPLES] of the audio before it, where its first word starts. */
    private fun withPreRoll(samples: FloatArray, segment: SpeechSegment): FloatArray =
        samples.copyOfRange(maxOf(0, segment.start - Dictation.PRE_ROLL_SAMPLES), segment.start) + segment.samples

    private fun fail(id: Long, e: Throwable?) =
        set(id) { it.copy(status = SharedItem.Status.FAILED, error = e?.message ?: e?.javaClass?.simpleName) }

    private fun set(id: Long, change: (SharedItem) -> SharedItem) =
        _items.update { list -> list.map { if (it.id == id) change(it) else it } }

    private fun displayName(context: Context, uri: Uri): String =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "audio"
}
