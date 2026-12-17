package dev.hfps.lyrebird

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One dictation, or one audio shared to the app ([shared]). [text] is empty when transcription failed (the audio
 * is kept so it can be redone).
 */
data class HistoryEntry(val text: String, val timestampMs: Long, val audio: String? = null, val shared: Boolean = false)

/**
 * Flat JSON file of past dictations (org.json, no database: it is a scrollback list). Each entry may point to
 * its recording in [audioDir], kept for [AUDIO_KEEP_MS] so a dictation can be redone with Gemini.
 */
object HistoryStore {
    private const val MAX_ENTRIES = 200
    private const val FILE_NAME = "history.json"
    private const val AUDIO_KEEP_MS = 7L * 24 * 60 * 60 * 1000

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)
    private fun audioDir(context: Context) = File(context.filesDir, "audio").apply { mkdirs() }

    fun audioFile(context: Context, entry: HistoryEntry): File? =
        entry.audio?.let { File(audioDir(context), it) }?.takeIf { it.isFile }

    /** Saves the recording and adds the entry, before anything tries to insert it. */
    @Synchronized
    fun add(context: Context, text: String, samples: FloatArray?, shared: Boolean = false): HistoryEntry {
        var now = System.currentTimeMillis()
        if (getAll(context).any { it.timestampMs == now }) now++ // the timestamp is the entry's id
        val audio = samples?.takeIf { it.isNotEmpty() }?.let { s ->
            "$now.wav".also { File(audioDir(context), it).writeBytes(Wav.encode(s)) }
        }
        val entry = HistoryEntry(text, now, audio, shared)
        save(context, (listOf(entry) + getAll(context)).take(MAX_ENTRIES))
        return entry
    }

    @Synchronized
    fun updateText(context: Context, timestampMs: Long, text: String) {
        save(context, getAll(context).map { if (it.timestampMs == timestampMs) it.copy(text = text) else it })
    }

    /** Saves the recording of an entry added before it was complete (a dictation inserted phrase by phrase). */
    @Synchronized
    fun attachAudio(context: Context, timestampMs: Long, samples: FloatArray) {
        if (samples.isEmpty()) return
        val name = "$timestampMs.wav"
        File(audioDir(context), name).writeBytes(Wav.encode(samples))
        save(context, getAll(context).map { if (it.timestampMs == timestampMs) it.copy(audio = name) else it })
    }

    @Synchronized
    fun getAll(context: Context): List<HistoryEntry> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return try {
            val array = JSONArray(f.readText())
            (0 until array.length()).map { i ->
                val obj = array.getJSONObject(i)
                HistoryEntry(obj.getString("text"), obj.getLong("timestampMs"), obj.optString("audio").ifEmpty { null }, obj.optBoolean("shared"))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun clear(context: Context) {
        file(context).delete()
        audioDir(context).deleteRecursively()
    }

    /** Deletes recordings older than a week. Their entries stay, without audio. */
    fun pruneAudio(context: Context) {
        val cutoff = System.currentTimeMillis() - AUDIO_KEEP_MS
        audioDir(context).listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
    }

    private fun save(context: Context, entries: List<HistoryEntry>) {
        val array = JSONArray()
        entries.forEach { e ->
            array.put(
                JSONObject().put("text", e.text).put("timestampMs", e.timestampMs).apply {
                    e.audio?.let { put("audio", it) }
                    if (e.shared) put("shared", true)
                },
            )
        }
        file(context).writeText(array.toString())
    }
}
