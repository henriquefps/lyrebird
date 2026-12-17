package dev.hfps.lyrebird

import java.io.ByteArrayOutputStream

/** 16-bit PCM mono WAV at [TranscriptionEngine.SAMPLE_RATE], the format [AudioRecorder] captures. */
object Wav {
    fun encode(samples: FloatArray): ByteArray {
        val pcm = pcm16(samples)
        val out = ByteArrayOutputStream(44 + pcm.size)
        fun str(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun int(v: Int) = repeat(4) { out.write((v shr (8 * it)) and 0xFF) }
        fun short(v: Int) = repeat(2) { out.write((v shr (8 * it)) and 0xFF) }
        str("RIFF"); int(36 + pcm.size); str("WAVE")
        str("fmt "); int(16); short(1); short(1)
        int(TranscriptionEngine.SAMPLE_RATE); int(TranscriptionEngine.SAMPLE_RATE * 2); short(2); short(16)
        str("data"); int(pcm.size)
        out.write(pcm)
        return out.toByteArray()
    }

    /** Little-endian PCM16, what both WAV and the Live API's `audio/pcm` take. */
    fun pcm16(samples: FloatArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = (samples[i] * 32767f).toInt().coerceIn(-32768, 32767)
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return bytes
    }
}
