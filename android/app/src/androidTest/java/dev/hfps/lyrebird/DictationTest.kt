package dev.hfps.lyrebird

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** On a device (the VAD is native): `./gradlew :app:connectedDebugAndroidTest`. It uninstalls the app, so an emulator. */
class DictationTest {
    /** Talking for over 22 s with no pause crashed the app, and the whole dictation was lost. */
    @Test
    fun longSpeechWithoutAPauseReachesTheEngineWhole() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val wav = instrumentation.context.assets.open("speech-no-pauses.wav").use { it.readBytes() }
        val speech = FloatArray((wav.size - 44) / 2) { i ->
            ((wav[44 + 2 * i + 1].toInt() shl 8) or (wav[44 + 2 * i].toInt() and 0xFF)) / 32768f
        }
        val second = TranscriptionEngine.SAMPLE_RATE
        var said = FloatArray(second) + speech + FloatArray(second)
        val longStart = said.size
        while (said.size - longStart < 40 * second) said += speech
        val longEnd = said.size
        said += FloatArray(second)

        val heard = CopyOnWriteArrayList<FloatArray>()
        val engine = object : TranscriptionEngine {
            override val isReady = true
            override fun load() = Unit
            override fun transcribe(samples: FloatArray): String { heard.add(samples); return "phrase" }
            override fun release() = Unit
        }
        val dictation = Dictation(instrumentation.targetContext, engine, useLive = false, pauseMs = 60_000, onCaption = {}, onPhrase = {})
        for (i in said.indices step AudioRecorder.CHUNK_SAMPLES) {
            dictation.onAudio(said.copyOfRange(i, minOf(i + AudioRecorder.CHUNK_SAMPLES, said.size)))
        }

        assertEquals("phrase phrase", dictation.finish())
        val phrase = heard[1]
        val from = (longStart - second..longStart + second).firstOrNull { at ->
            at + phrase.size <= said.size && phrase.indices.all { phrase[it] == said[at + it] }
        }
        assertTrue("the phrase is not what was said, in one piece", from != null)
        assertTrue("the first word was cut", from!! <= longStart)
        assertTrue("the end was cut", from + phrase.size >= longEnd)
    }
}
