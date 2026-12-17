package dev.hfps.lyrebird

import android.content.Context
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One streaming dictation with `gemini-transcribe-live-1` over the Live API WebSocket: audio goes up in 100 ms
 * chunks, interim words come back while the user speaks ([onCaption], with the finalized text so far) and a
 * finalized transcript per turn.
 * [finish] ends the stream and returns the whole text; it throws if the session failed, and the caller then
 * falls back to batch transcription of the recording, so nothing is lost.
 */
class GeminiLiveSession(context: Context, private val onCaption: (finals: String, interim: String) -> Unit) {
    private val finals = StringBuilder()
    private var interim = ""
    private val pending = ArrayList<String>() // audio sent before the setup completed
    private var ready = false
    private var ended = false
    @Volatile private var failure: String? = null
    private val done = CountDownLatch(1)
    private val socket: WebSocket

    init {
        val transcription = JSONObject().put("languageCodes", JSONArray()).put("mode", "SMART")
        val vocabulary = Dictionary.words(context)
        if (vocabulary.isNotEmpty()) transcription.put("customVocabulary", JSONArray(vocabulary))
        val setup = JSONObject().put(
            "setup",
            JSONObject()
                .put("model", "models/${GeminiModelCatalog.LIVE}")
                .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("TEXT")))
                .put("inputAudioTranscription", transcription),
        )
        val request = Request.Builder().url(URL).addHeader("x-goog-api-key", EngineSettings.apiKey(context)).build()
        socket = GeminiCloudEngine.client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(setup.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) = handle(JSONObject(text))

                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = handle(JSONObject(bytes.utf8()))

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                    fail(t.message ?: "connection failed")

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
                    fail("closed: $code $reason")
            },
        )
    }

    fun sendAudio(chunk: FloatArray) {
        val message = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject().put("data", Base64.getEncoder().encodeToString(Wav.pcm16(chunk))).put("mimeType", "audio/pcm;rate=16000"),
            ),
        ).toString()
        synchronized(this) { if (ready) socket.send(message) else pending.add(message) }
    }

    /** Ends the audio stream, waits for the last finalized words and returns the transcript. */
    fun finish(): String {
        failure?.let { error(it) }
        val waitForFinal = synchronized(this) {
            if (!ready) error("live session never started")
            ended = true
            socket.send(END)
            interim.isNotBlank() // a turn is still open: its final text is on the way
        }
        if (waitForFinal && !done.await(FINAL_TIMEOUT_S, TimeUnit.SECONDS)) {
            // shortcut: no final in time, keep the interim words rather than drop them.
            synchronized(this) { append(interim) }
        }
        socket.close(1000, null)
        failure?.let { error(it) } // dropped mid-way: the caller redoes the whole recording in batch
        return synchronized(this) { finals.toString().trim() }
    }

    fun cancel() {
        socket.cancel()
    }

    /** The session dropped (the caller transcribes the audio in batch instead). */
    val failed: Boolean get() = failure != null

    private fun handle(m: JSONObject) {
        val caption = synchronized(this) {
            if (m.has("setupComplete")) {
                ready = true
                pending.forEach { socket.send(it) }
                pending.clear()
                return
            }
            val content = m.optJSONObject("serverContent") ?: return
            content.optJSONObject("interimInputTranscription")?.let { interim = it.optString("text") }
            content.optJSONObject("inputTranscription")?.let {
                append(it.optString("text"))
                interim = ""
                if (ended) done.countDown()
            }
            if (content.optBoolean("generationComplete") && ended) done.countDown()
            finals.toString().trim() to interim.trim()
        }
        onCaption(caption.first, caption.second)
    }

    /** Finals arrive per turn; in Smart mode they may instead be the whole session so far, which replaces. */
    private fun append(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (finals.isNotEmpty() && t.startsWith(finals.toString().trim())) finals.setLength(0)
        if (finals.isNotEmpty()) finals.append(' ')
        finals.append(t)
    }

    private fun fail(message: String) {
        if (!ended) failure = message
        done.countDown()
    }

    companion object {
        private const val URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val END = """{"realtimeInput":{"audioStreamEnd":true}}"""
        private const val FINAL_TIMEOUT_S = 6L
    }
}
