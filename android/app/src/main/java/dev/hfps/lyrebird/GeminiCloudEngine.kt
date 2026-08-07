package dev.hfps.lyrebird

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Sends the recording to the Gemini API instead of transcribing on-device —
 * the "replicate Gemini for Mac's dictation" path. Needs network and the
 * user's own API key (set in MainActivity); in exchange it gets Gemini's
 * disfluency cleanup — filler words and false starts stripped, mid-sentence
 * self-corrections resolved, punctuation restored — the same kind of
 * cleanup Gboard's Rambler and the Gemini Mac app do.
 */
class GeminiCloudEngine(private val context: Context) : TranscriptionEngine {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    override val isReady: Boolean get() = EngineSettings.apiKey(context).isNotBlank()

    override fun load() {
        check(isReady) { "no Gemini API key set — add one in the lyrebird app" }
    }

    override fun transcribe(samples: FloatArray): String {
        val apiKey = EngineSettings.apiKey(context)
        check(apiKey.isNotBlank()) { "no Gemini API key set — add one in the lyrebird app" }

        val audioBase64 = Base64.getEncoder().encodeToString(encodeWav(samples))

        val requestJson = JSONObject().apply {
            put("model", EngineSettings.model(context))
            put(
                "input",
                JSONArray()
                    .put(JSONObject().put("type", "text").put("text", TRANSCRIBE_PROMPT))
                    .put(JSONObject().put("type", "audio").put("data", audioBase64).put("mime_type", "audio/wav")),
            )
        }

        val request = Request.Builder()
            .url(ENDPOINT)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Api-Revision", API_REVISION)
            .post(requestJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                error("Gemini API error ${response.code}: ${responseBody.take(200)}")
            }
            return extractText(responseBody).trim()
        }
    }

    override fun release() {}

    /** Walks the Interactions API's `steps` array for the model's text
     * output — there's no top-level "just give me the text" field. */
    private fun extractText(json: String): String {
        val steps = JSONObject(json).optJSONArray("steps") ?: return ""
        for (i in 0 until steps.length()) {
            val step = steps.getJSONObject(i)
            if (step.optString("type") != "model_output") continue
            val content = step.optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val part = content.getJSONObject(j)
                if (part.optString("type") == "text") return part.optString("text")
            }
        }
        return ""
    }

    /** Minimal 16-bit PCM mono WAV header around the raw samples — enough
     * for the Gemini API's audio/wav input, no audio library needed since
     * [AudioRecorder] already captures at this exact format. */
    private fun encodeWav(samples: FloatArray): ByteArray {
        val pcm = ByteArrayOutputStream(samples.size * 2)
        for (s in samples) {
            val clamped = (s * 32767f).toInt().coerceIn(-32768, 32767)
            pcm.write(clamped and 0xFF)
            pcm.write((clamped shr 8) and 0xFF)
        }
        val pcmBytes = pcm.toByteArray()
        val sampleRate = TranscriptionEngine.SAMPLE_RATE
        val byteRate = sampleRate * 2

        val out = ByteArrayOutputStream(44 + pcmBytes.size)
        fun writeStr(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun writeIntLE(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
        }
        fun writeShortLE(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
        }

        writeStr("RIFF"); writeIntLE(36 + pcmBytes.size); writeStr("WAVE")
        writeStr("fmt "); writeIntLE(16)
        writeShortLE(1) // PCM
        writeShortLE(1) // mono
        writeIntLE(sampleRate)
        writeIntLE(byteRate)
        writeShortLE(2) // block align
        writeShortLE(16) // bits per sample
        writeStr("data"); writeIntLE(pcmBytes.size)
        out.write(pcmBytes)
        return out.toByteArray()
    }

    companion object {
        private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/interactions"
        private const val API_REVISION = "2026-05-20"
        private const val TRANSCRIBE_PROMPT =
            "Transcribe this speech verbatim in its original language, but clean it up like a human editor: " +
                "remove filler words and hesitations (um, uh, tipo, né), drop false starts and resolve " +
                "mid-sentence self-corrections to keep only what the speaker meant, and fix punctuation and " +
                "capitalization. Do not add content that wasn't said. Reply with only the final text, no preamble."
    }
}
