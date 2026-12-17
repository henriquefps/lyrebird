package dev.hfps.lyrebird

/**
 * The keyboard's learning ([LyrebirdIme]): what was dictated into a field, between which text, and how that span
 * last read with the text around it unchanged. Fed with the field's whole text (read through the InputConnection)
 * at each insertion and whenever the keyboard looks at the field again. When the watch ends (a dictation somewhere
 * else, another field, [MAX_MS] after the last phrase), the words changed in the span are the corrections
 * ([correctionsBetween]). Pure, so the JVM tests cover it.
 */
class EditWatch {
    private class Span(val field: String, val prefix: String, val suffix: String, var dictated: String, var edited: String, var at: Long)

    private var span: Span? = null

    /**
     * [pasted] replaced [selStart]..[selEnd] of [field], whose text was [before]. Phrase after phrase at the same
     * spot grows one span (so the next phrase is never taken for an edit); anything else starts a new one.
     * Returns the corrections of the watch this ended, if any.
     */
    fun inserted(field: String, before: String, selStart: Int, selEnd: Int, pasted: String, now: Long): List<Pair<String, String>> {
        val after = before.substring(0, selStart) + pasted + before.substring(selEnd)
        val s = span
        if (s != null && s.field == field && now - s.at <= MAX_MS && selStart == selEnd && around(s, before) &&
            selStart == before.length - s.suffix.length
        ) {
            s.dictated += pasted
            s.edited = after.substring(s.prefix.length, after.length - s.suffix.length)
            s.at = now
            return emptyList()
        }
        val ended = finish()
        span = Span(field, before.substring(0, selStart), before.substring(selEnd), pasted, pasted, now)
        return ended
    }

    /** [field] reads [text] now. Returns the corrections when this ends the watch (another field, or too late). */
    fun read(field: String, text: String, now: Long): List<Pair<String, String>> {
        val s = span ?: return emptyList()
        if (s.field != field || now - s.at > MAX_MS) return finish()
        if (around(s, text)) text.substring(s.prefix.length, text.length - s.suffix.length).takeIf { it.isNotBlank() }?.let { s.edited = it }
        return emptyList()
    }

    /** Undo took [pasted] (the last phrase) back out of [field]. */
    fun undone(field: String, pasted: String) {
        val s = span ?: return
        if (s.field != field || !s.dictated.endsWith(pasted)) return
        s.dictated = s.dictated.dropLast(pasted.length)
        if (s.edited.endsWith(pasted)) s.edited = s.edited.dropLast(pasted.length)
        if (s.dictated.isBlank()) span = null
    }

    /** The corrections so far, the watch going on. */
    fun corrections(): List<Pair<String, String>> = span?.let { correctionsBetween(it.dictated, it.edited) }.orEmpty()

    fun finish(): List<Pair<String, String>> = corrections().also { span = null }

    private fun around(s: Span, text: String) =
        text.length >= s.prefix.length + s.suffix.length && text.startsWith(s.prefix) && text.endsWith(s.suffix)

    companion object {
        const val MAX_MS = 90_000L
    }
}
