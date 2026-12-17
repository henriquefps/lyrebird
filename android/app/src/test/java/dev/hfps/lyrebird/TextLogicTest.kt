package dev.hfps.lyrebird

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class TextLogicTest {

    private val rules = listOf(
        Replacement("sql", "SKU"),
        Replacement("lily beard", "lyrebird"),
        Replacement("pending", "never", learned = true, seen = 1),
        Replacement("twice", "2x", learned = true, seen = 2),
    )

    @Test fun replacementsAreWholeWordAnyCaseAndKeepLines() {
        assertEquals(
            "Check the SKU and SKU, not SQLite.\nOpen lyrebird now",
            applyReplacements("Check the sql and SQL, not SQLite.\nOpen Lily  Beard now", rules),
        )
    }

    @Test fun learnedRulesApplyOnlyOnceActive() {
        assertEquals("pending 2x", applyReplacements("pending twice", rules))
        assertEquals("never", applyReplacements("pending", listOf(rules[2].copy(confirmed = true))))
    }

    @Test fun oneRuleNeverRewritesAnother() {
        assertEquals("b c", applyReplacements("a b", listOf(Replacement("a", "b"), Replacement("b", "c"))))
    }

    @Test fun correctionsAreWordSubstitutions() {
        assertEquals(listOf("SQL" to "SKU"), correctionsBetween("Update the SQL list.", "Update the SKU list."))
        assertEquals(listOf("Lily Beard" to "lyrebird"), correctionsBetween("open Lily Beard today", "open lyrebird today"))
        assertEquals(listOf("sku" to "SKU"), correctionsBetween("the sku", "the SKU"))
    }

    @Test fun notCorrections() {
        assertEquals(emptyList<Pair<String, String>>(), correctionsBetween("hello world", "hello world, how are you"))
        assertEquals(emptyList<Pair<String, String>>(), correctionsBetween("hello world", "Hello world."))
        assertEquals(emptyList<Pair<String, String>>(), correctionsBetween("hello big world", "hello world"))
        assertEquals(emptyList<Pair<String, String>>(), correctionsBetween("a b c d e", "x y z w v"))
    }

    @Test fun fixingTheLastWordAndTypingOn() {
        assertEquals(listOf("SQL" to "SKU"), correctionsBetween("check the SQL", "check the SKU and send it"))
    }

    @Test fun newLineGoesBetweenPhrases() {
        val phrases = listOf(0L to "one", 16000L to "two", 32000L to "three")
        assertEquals("one two three", joinWithBreaks(phrases, emptyList()))
        assertEquals("one\ntwo three", joinWithBreaks(phrases, listOf(9000L)))
        assertEquals("one\ntwo three", joinWithBreaks(phrases, listOf(16000L)))
        assertEquals("one two three\n", joinWithBreaks(phrases, listOf(40000L)))
        assertEquals("one\n\ntwo three", joinWithBreaks(phrases, listOf(5000L, 6000L)))
        assertEquals("\none two three", joinWithBreaks(phrases.map { (s, t) -> s + 100 to t }, listOf(50L)))
    }

    @Test fun liveBreaksLandOnSpaces() {
        assertEquals("hello world\nhow are you", breakAtChars("hello world how are you", listOf(11)))
        assertEquals("hello world\nhow are you", breakAtChars("hello world how are you", listOf(9)))
        assertEquals("hello\n", breakAtChars("hello", listOf(5)))
        assertEquals("a\n\nb", breakAtChars("a b", listOf(1, 1)))
    }

    @Test fun resamplerKeepsLengthAndTone() {
        val inRate = 48000
        val seconds = 2
        val tone = FloatArray(inRate * seconds) { sin(2 * PI * 440 * it / inRate).toFloat() * 0.5f }
        val r = Resampler(inRate)
        tone.toList().chunked(1234).forEach { r.push(it.toFloatArray()) }
        val out = r.finish()
        assertTrue("length ${out.size}", abs(out.size - 16000 * seconds) <= 2)
        // Same 440 Hz sine at 16 kHz (the box filter barely touches it).
        val mid = 8000
        for (i in mid until mid + 100) {
            val expected = sin(2 * PI * 440 * i / 16000).toFloat() * 0.5f
            assertEquals(expected, out[i], 0.03f)
        }
    }

    @Test fun resamplerUpsamples() {
        val r = Resampler(8000)
        r.push(FloatArray(8000) { 0.25f })
        val out = r.finish()
        assertTrue(abs(out.size - 16000) <= 2)
        assertTrue(out.all { abs(it - 0.25f) < 1e-4 })
    }

    @Test fun spacesLikeATypist() {
        assertEquals(" hello", spaceAround('d', null, "hello"))
        assertEquals("hello ", spaceAround(' ', 'w', "hello"))
        assertEquals("hello", spaceAround(null, '.', "hello"))
        assertEquals("\nhello", spaceAround('d', null, "\nhello"))
    }

    @Test fun keyboardWatchLearnsAnEditAcrossPhrases() {
        val w = EditWatch()
        // "Note: |" then two phrases at the same spot, then the user fixes "sql" to "SKU".
        assertEquals(emptyList<Pair<String, String>>(), w.inserted("f", "Note: end", 6, 6, "Check the sql ", 0))
        assertEquals(emptyList<Pair<String, String>>(), w.inserted("f", "Note: Check the sql end", 20, 20, "list ", 1000))
        w.read("f", "Note: Check the SKU list end", 2000)
        assertEquals(listOf("sql" to "SKU"), w.finish())
    }

    @Test fun keyboardWatchIgnoresChangesAroundTheSpanAndOtherFields() {
        val w = EditWatch()
        w.inserted("f", "A: .", 3, 3, "the sql", 0)
        w.read("f", "B: the SKU.", 1000) // the text before the span changed: not a reading of it
        assertEquals(emptyList<Pair<String, String>>(), w.finish())
        val v = EditWatch()
        v.inserted("f", "", 0, 0, "the sql", 0)
        v.read("f", "the SKU", 1000)
        assertEquals(listOf("sql" to "SKU"), v.read("g", "", 2000)) // another field ends the watch
        val late = EditWatch()
        late.inserted("f", "", 0, 0, "the sql", 0)
        assertEquals(emptyList<Pair<String, String>>(), late.read("f", "the SKU", EditWatch.MAX_MS + 1)) // too late
    }

    @Test fun keyboardWatchForgetsAnUndonePhrase() {
        val w = EditWatch()
        w.inserted("f", "", 0, 0, "one", 0)
        w.inserted("f", "one", 3, 3, " two", 10)
        w.undone("f", " two")
        w.read("f", "won", 20)
        assertEquals(listOf("one" to "won"), w.finish())
    }
}
