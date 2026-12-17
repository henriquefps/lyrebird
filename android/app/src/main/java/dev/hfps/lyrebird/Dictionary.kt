package dev.hfps.lyrebird

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * "Heard → write": a word or phrase the engine gets wrong and what to write instead. Whole words, any case.
 * A learned one ([learned]) applies only once confirmed or seen [LEARN_AFTER] times; one-off edits never do.
 */
data class Replacement(
    val heard: String,
    val write: String,
    val learned: Boolean = false,
    val seen: Int = 0,
    val confirmed: Boolean = false,
) {
    val active: Boolean get() = !learned || confirmed || seen >= LEARN_AFTER

    companion object {
        const val LEARN_AFTER = 2
    }
}

data class DictionaryData(val replacements: List<Replacement> = emptyList(), val words: List<String> = emptyList())

/**
 * One dictionary for every engine: replacements applied to whatever an engine returns (live caption included),
 * and the user's words (names, acronyms, jargon), which go to Gemini's custom vocabulary and to Parakeet as
 * hotwords. A JSON file, cached in memory (read on every caption).
 */
object Dictionary {
    private const val FILE_NAME = "dictionary.json"
    const val MAX_WORDS = 1000

    @Volatile private var cached: DictionaryData? = null

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    @Synchronized
    fun get(context: Context): DictionaryData {
        cached?.let { return it }
        val f = file(context)
        val data = if (f.exists()) {
            runCatching { parse(f.readText()) }.getOrDefault(DictionaryData())
        } else {
            DictionaryData(words = EngineSettings.legacyVocabulary(context)) // the old Gemini vocabulary moves here
        }
        cached = data
        return data
    }

    @Synchronized
    fun save(context: Context, data: DictionaryData) {
        val clean = data.copy(words = cleanWords(data.words))
        file(context).writeText(serialize(clean))
        cached = clean
    }

    fun words(context: Context): List<String> = get(context).words

    fun apply(context: Context, text: String): String = applyReplacements(text, get(context).replacements)

    /**
     * Counts a correction the user made right after a dictation. Returns the entry as it is now: seen once =
     * ask the user; seen [Replacement.LEARN_AFTER] times = applies from now on.
     */
    @Synchronized
    fun learn(context: Context, heard: String, write: String): Replacement {
        val data = get(context)
        val existing = data.replacements.firstOrNull { sameKey(it.heard, heard) }
        val updated = when {
            existing == null -> Replacement(heard, write, learned = true, seen = 1)
            existing.write == write -> existing.copy(seen = existing.seen + 1)
            // Same words, another fix: start counting the new one (a manual entry is never overwritten).
            existing.learned && !existing.confirmed -> existing.copy(write = write, seen = 1)
            else -> return existing
        }
        save(context, data.copy(replacements = data.replacements.filterNot { it === existing } + updated))
        return updated
    }

    @Synchronized
    fun confirm(context: Context, heard: String) {
        val data = get(context)
        save(context, data.copy(replacements = data.replacements.map { if (sameKey(it.heard, heard)) it.copy(confirmed = true) else it }))
    }

    private fun parse(json: String): DictionaryData {
        val o = JSONObject(json)
        val r = o.optJSONArray("replacements") ?: JSONArray()
        val w = o.optJSONArray("words") ?: JSONArray()
        return DictionaryData(
            replacements = (0 until r.length()).map { i ->
                val e = r.getJSONObject(i)
                Replacement(e.getString("heard"), e.getString("write"), e.optBoolean("learned"), e.optInt("seen"), e.optBoolean("confirmed"))
            },
            words = (0 until w.length()).map { w.getString(it) },
        )
    }

    private fun serialize(d: DictionaryData): String = JSONObject()
        .put(
            "replacements",
            JSONArray().apply {
                d.replacements.forEach {
                    put(JSONObject().put("heard", it.heard).put("write", it.write).put("learned", it.learned).put("seen", it.seen).put("confirmed", it.confirmed))
                }
            },
        )
        .put("words", JSONArray(d.words))
        .toString()
}

fun cleanWords(words: List<String>): List<String> =
    words.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase() }.take(Dictionary.MAX_WORDS)

private fun normalizeKey(s: String) = s.trim().split(Regex("\\s+")).joinToString(" ").lowercase()

fun sameKey(a: String, b: String) = normalizeKey(a) == normalizeKey(b)

/**
 * Replaces every active "heard" (whole words, any case, any run of spaces between its words) in one pass, longest
 * first, so one rule's output is never rewritten by another. Line breaks are kept: a phrase never spans lines.
 */
fun applyReplacements(text: String, rules: List<Replacement>): String {
    val active = rules.filter { it.active && it.heard.isNotBlank() }.sortedByDescending { it.heard.trim().length }
    if (active.isEmpty() || text.isEmpty()) return text
    val byKey = active.associateBy { normalizeKey(it.heard) }
    val alternatives = active.joinToString("|") { r ->
        r.heard.trim().split(Regex("\\s+")).joinToString("[ \\t]+") { Regex.escape(it) }
    }
    val regex = Regex("(?<![\\p{L}\\p{N}])(?:$alternatives)(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
    return regex.replace(text) { m -> byKey[normalizeKey(m.value)]?.write ?: m.value }
}

/**
 * What the user changed in a dictation: word-level diff of [dictated] against [edited] (the same span of the field
 * afterwards), as "heard → write" pairs of at most [MAX_RULE_WORDS] words each. Pure insertions, deletions,
 * punctuation and capitalising the first letter are not corrections. When the change reaches the end of both
 * (the user fixed the last words and went on typing), only as many words as were dictated are kept.
 */
fun correctionsBetween(dictated: String, edited: String): List<Pair<String, String>> {
    val a = dictated.split(Regex("\\s+")).filter { it.isNotEmpty() }
    val b = edited.split(Regex("\\s+")).filter { it.isNotEmpty() }
    val ka = a.map(::bareWord)
    val kb = b.map(::bareWord)
    // Longest common subsequence on the words without punctuation (case kept: "sku" → "SKU" is a correction).
    val lcs = Array(a.size + 1) { IntArray(b.size + 1) }
    for (i in a.indices.reversed()) for (j in b.indices.reversed()) {
        lcs[i][j] = if (ka[i] == kb[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
    }
    val out = ArrayList<Pair<String, String>>()
    var i = 0
    var j = 0
    while (i < a.size || j < b.size) {
        if (i < a.size && j < b.size && ka[i] == kb[j]) {
            i++; j++
            continue
        }
        val si = i
        val sj = j
        while ((i < a.size || j < b.size) && !(i < a.size && j < b.size && ka[i] == kb[j])) {
            if (j >= b.size || (i < a.size && lcs[i + 1][j] >= lcs[i][j + 1])) i++ else j++
        }
        var heard = a.subList(si, i)
        var write = b.subList(sj, j)
        if (i == a.size && j == b.size && write.size > heard.size) write = write.take(heard.size)
        if (heard.isEmpty() || write.isEmpty() || heard.size > MAX_RULE_WORDS || write.size > MAX_RULE_WORDS) continue
        val h = heard.joinToString(" ").trim { !it.isLetterOrDigit() }
        val w = write.joinToString(" ").trim { !it.isLetterOrDigit() }
        if (h.isEmpty() || w.isEmpty() || h == w) continue
        if (h.length == w.length && h.drop(1) == w.drop(1) && h[0].equals(w[0], ignoreCase = true)) continue // capitalisation
        out.add(h to w)
    }
    return out
}

private const val MAX_RULE_WORDS = 3

private fun bareWord(w: String) = w.trim { !it.isLetterOrDigit() }
