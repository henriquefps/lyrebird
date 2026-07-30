package dev.hfps.lyrebird

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class HistoryEntry(val text: String, val timestampMs: Long)

/**
 * Flat JSON-file-backed list of past transcriptions — same lightweight
 * approach as magpie's Prefs/Protocol (org.json, no database), since this
 * is just a scrollback list, not something that needs querying.
 */
object HistoryStore {
    private const val MAX_ENTRIES = 200
    private const val FILE_NAME = "history.json"

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    fun add(context: Context, text: String) {
        if (text.isBlank()) return
        val entries = getAll(context).toMutableList()
        entries.add(0, HistoryEntry(text, System.currentTimeMillis()))
        save(context, entries.take(MAX_ENTRIES))
    }

    fun getAll(context: Context): List<HistoryEntry> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return try {
            val array = JSONArray(f.readText())
            (0 until array.length()).map { i ->
                val obj = array.getJSONObject(i)
                HistoryEntry(obj.getString("text"), obj.getLong("timestampMs"))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun clear(context: Context) {
        file(context).delete()
    }

    private fun save(context: Context, entries: List<HistoryEntry>) {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject().apply {
                    put("text", entry.text)
                    put("timestampMs", entry.timestampMs)
                }
            )
        }
        file(context).writeText(array.toString())
    }
}
