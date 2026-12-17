package dev.hfps.lyrebird

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Batch transcription with `gemini-transcribe-1` (Interactions API) in Smart mode: filler words and false starts
 * removed, spoken self-corrections resolved, punctuation restored. Language is detected per phrase, so mixed
 * Portuguese and English works without a hint. Used phrase by phrase while recording (when the Gemini model is
 * Transcribe 1), as the fallback when a live session fails, and for "Redo with Gemini" in history.
 */
class GeminiCloudEngine(private val context: Context) : TranscriptionEngine {

    override val isReady: Boolean get() = EngineSettings.apiKey(context).isNotBlank()

    override fun load() {
        check(isReady) { context.getString(R.string.error_no_api_key) }
    }

    override fun transcribe(samples: FloatArray): String = transcribeWav(Wav.encode(samples))

    fun transcribeWav(wav: ByteArray): String {
        val apiKey = EngineSettings.apiKey(context)
        check(apiKey.isNotBlank()) { context.getString(R.string.error_no_api_key) }

        val transcription = JSONObject().put("mode", "smart")
        val vocabulary = EngineSettings.vocabulary(context)
        if (vocabulary.isNotEmpty()) transcription.put("custom_vocabulary", JSONArray(vocabulary))
        val body = JSONObject()
            .put("model", GeminiModelCatalog.BATCH)
            .put("store", false) // dictations are private; nothing to continue from later
            .put(
                "input",
                JSONArray().put(
                    JSONObject().put("type", "audio").put("data", Base64.getEncoder().encodeToString(wav)).put("mime_type", "audio/wav"),
                ),
            )
            .put("generation_config", JSONObject().put("transcription_config", transcription))

        val request = Request.Builder()
            .url(ENDPOINT)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Api-Revision", API_REVISION)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("Gemini ${response.code}: ${responseBody.take(200)}")
            return extractText(responseBody).trim()
        }
    }

    override fun release() {}

    /** The text of the `model_output` step (the Interactions API has no top-level text field in REST). */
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

    companion object {
        private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/interactions"
        private const val API_REVISION = "2026-05-20"

        val client: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
