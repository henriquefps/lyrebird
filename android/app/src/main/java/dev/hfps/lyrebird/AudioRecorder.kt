package dev.hfps.lyrebird

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream

/**
 * Records mono 16kHz PCM16 while held, matching TranscriptionEngine's
 * expected input. Simple push-to-talk lifecycle: `start()` begins capture
 * on a background thread, `stop()` winds it down and returns everything
 * captured as normalized Float samples.
 */
class AudioRecorder(private val context: Context) {
    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null
    private val buffer = ByteArrayOutputStream()

    @Volatile private var recording = false

    val hasPermission: Boolean
        get() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun start() {
        if (!hasPermission || recording) return
        synchronized(buffer) { buffer.reset() }

        val minBufSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufSize <= 0) return

        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBufSize * 2,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return
        }

        audioRecord = record
        recording = true
        record.startRecording()

        recordingThread = Thread {
            val chunk = ByteArray(minBufSize)
            while (recording) {
                val n = record.read(chunk, 0, chunk.size)
                if (n > 0) {
                    synchronized(buffer) { buffer.write(chunk, 0, n) }
                }
            }
        }.apply { start() }
    }

    /** Stops capture and returns everything recorded as normalized Float32
     * samples (-1f..1f). Safe to call even if `start()` never succeeded
     * (e.g. missing permission) — just returns an empty array. */
    fun stop(): FloatArray {
        recording = false
        recordingThread?.join(500)
        recordingThread = null

        audioRecord?.let {
            runCatching { it.stop() }
            it.release()
        }
        audioRecord = null

        val bytes = synchronized(buffer) { buffer.toByteArray() }
        return pcm16ToFloat(bytes)
    }

    private fun pcm16ToFloat(bytes: ByteArray): FloatArray {
        val samples = FloatArray(bytes.size / 2)
        for (i in samples.indices) {
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            samples[i] = sample / 32768f
        }
        return samples
    }

    companion object {
        const val SAMPLE_RATE = 16000
    }
}
