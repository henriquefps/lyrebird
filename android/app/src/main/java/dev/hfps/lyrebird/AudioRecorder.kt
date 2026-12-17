package dev.hfps.lyrebird

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.io.File

/**
 * Records mono 16 kHz PCM16. `start(onChunk)` captures on a background thread and hands every 100 ms chunk
 * (normalized floats) to [onChunk] on that thread, for the live caption and silence detection; `stop()` returns
 * the whole recording.
 */
class AudioRecorder(private val context: Context) {
    private var audioRecord: AudioRecord? = null
    private var recordingThread: Thread? = null
    private val chunks = ArrayList<FloatArray>()

    @Volatile private var recording = false

    val hasPermission: Boolean
        get() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** False if the microphone could not be opened. */
    fun start(onChunk: (FloatArray) -> Unit): Boolean {
        if (!hasPermission || recording) return false
        synchronized(chunks) { chunks.clear() }
        testInput()?.let { return startFake(it, onChunk) }

        val minBufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBufSize <= 0) return false
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBufSize * 2, CHUNK_SAMPLES * 4),
            )
        } catch (e: SecurityException) {
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        audioRecord = record
        recording = true
        record.startRecording()

        recordingThread = Thread {
            val buf = ShortArray(CHUNK_SAMPLES)
            while (recording) {
                val n = record.read(buf, 0, buf.size)
                if (n <= 0) continue
                val chunk = FloatArray(n) { buf[it] / 32768f }
                synchronized(chunks) { chunks.add(chunk) }
                onChunk(chunk)
            }
        }.apply { start() }
        return true
    }

    /**
     * Emulators have no usable microphone: a debuggable build plays `files/test-input.wav` (16 kHz mono PCM16,
     * pushed with `adb shell run-as`) in real time instead, then silence. Absent on any real install.
     */
    private fun testInput(): ByteArray? {
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        return File(context.filesDir, "test-input.wav").takeIf { it.isFile }?.readBytes()
    }

    private fun startFake(wav: ByteArray, onChunk: (FloatArray) -> Unit): Boolean {
        recording = true
        recordingThread = Thread {
            var offset = 44
            while (recording) {
                val n = minOf(CHUNK_SAMPLES, maxOf(0, (wav.size - offset) / 2))
                val chunk = FloatArray(CHUNK_SAMPLES) { i ->
                    if (i < n) ((wav[offset + 2 * i + 1].toInt() shl 8) or (wav[offset + 2 * i].toInt() and 0xFF)) / 32768f else 0f
                }
                offset += n * 2
                synchronized(chunks) { chunks.add(chunk) }
                onChunk(chunk)
                Thread.sleep(100)
            }
        }.apply { start() }
        return true
    }

    /** Stops capture and returns everything recorded. Safe to call when `start()` failed (empty array). */
    fun stop(): FloatArray {
        recording = false
        recordingThread?.join(1000)
        recordingThread = null
        audioRecord?.let {
            runCatching { it.stop() }
            it.release()
        }
        audioRecord = null
        return synchronized(chunks) {
            val out = FloatArray(chunks.sumOf { it.size })
            var i = 0
            chunks.forEach { c -> c.copyInto(out, i); i += c.size }
            chunks.clear()
            out
        }
    }

    companion object {
        const val SAMPLE_RATE = TranscriptionEngine.SAMPLE_RATE
        const val CHUNK_SAMPLES = SAMPLE_RATE / 10
    }
}
