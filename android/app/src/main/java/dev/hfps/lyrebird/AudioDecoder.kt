package dev.hfps.lyrebird

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder

/**
 * Any audio file Android can decode (Opus in .ogg/.opus as WhatsApp sends voice notes, m4a/AAC, mp3, wav) to
 * mono floats at [TranscriptionEngine.SAMPLE_RATE], what the engines take.
 */
object AudioDecoder {
    // shortcut: the whole decoded audio is held in memory (16 kHz floats, ~230 MB per hour); fine for voice notes
    // and recordings of a few hours at most, stream it if longer files matter.
    fun decode(file: File): FloatArray {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("no audio track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                return drain(extractor, codec, format)
            } finally {
                runCatching { codec.stop() }
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun drain(extractor: MediaExtractor, codec: MediaCodec, input: MediaFormat): FloatArray {
        var rate = input.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = input.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var float = false
        var resampler = Resampler(rate)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        while (true) {
            // Feed every free input buffer and drain every ready output; wait only when neither moved.
            var moved = false
            while (!inputDone) {
                val i = codec.dequeueInputBuffer(0)
                if (i < 0) break
                val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                if (n < 0) {
                    codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                    extractor.advance()
                }
                moved = true
            }
            val o = codec.dequeueOutputBuffer(info, if (moved) 0 else TIMEOUT_US)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = codec.outputFormat
                rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                    f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                if (resampler.inRate != rate) resampler = resampler.restart(rate)
            } else if (o >= 0) {
                val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val mono: FloatArray
                if (float) {
                    val fb = buf.asFloatBuffer()
                    mono = FloatArray(fb.remaining() / channels) { f -> var sum = 0f; repeat(channels) { c -> sum += fb.get(f * channels + c) }; sum / channels }
                } else {
                    val sb = buf.asShortBuffer()
                    mono = FloatArray(sb.remaining() / channels) { f -> var sum = 0f; repeat(channels) { c -> sum += sb.get(f * channels + c) }; sum / channels / 32768f }
                }
                resampler.push(mono)
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
        return resampler.finish()
    }

    private const val TIMEOUT_US = 10_000L
}

/**
 * Streaming conversion to [TranscriptionEngine.SAMPLE_RATE]: each output sample is the average of the input
 * samples it covers (a box low-pass, enough against aliasing for speech) at that position; upsampling is linear.
 */
class Resampler(val inRate: Int) {
    private val step = inRate.toDouble() / TranscriptionEngine.SAMPLE_RATE
    private val half = maxOf(step / 2, 0.5)
    private val out = ArrayList<FloatArray>()
    private var pending = FloatArray(0)
    private var pendingStart = 0L // absolute index of pending[0]
    private var next = 0.0 // absolute input position of the next output sample

    /** Same output so far, new input rate from here on (a decoder that only says its rate after starting). */
    fun restart(rate: Int) = Resampler(rate).also { it.out.addAll(out) }

    fun push(samples: FloatArray) {
        pending = pending + samples
        emit(final = false)
    }

    fun finish(): FloatArray {
        emit(final = true)
        val all = FloatArray(out.sumOf { it.size })
        var i = 0
        out.forEach { it.copyInto(all, i); i += it.size }
        return all
    }

    private fun emit(final: Boolean) {
        val end = pendingStart + pending.size
        val chunk = FloatArray(((end - next) / step).toInt().coerceAtLeast(0) + 2)
        var n = 0
        while (n < chunk.size && next < end && (final || next + half + 1 < end)) {
            chunk[n++] = sampleAt(next)
            next += step
        }
        out.add(chunk.copyOf(n))
        // Keep what the next window still needs.
        val keepFrom = (kotlin.math.floor(next - half).toLong() - 1).coerceIn(pendingStart, end)
        pending = pending.copyOfRange((keepFrom - pendingStart).toInt(), pending.size)
        pendingStart = keepFrom
    }

    private fun sampleAt(pos: Double): Float {
        fun at(i: Long) = pending[(i.coerceIn(pendingStart, pendingStart + pending.size - 1) - pendingStart).toInt()]
        if (step <= 1.0) { // upsampling: linear between neighbours
            val i = kotlin.math.floor(pos).toLong()
            val t = (pos - i).toFloat()
            return at(i) * (1 - t) + at(i + 1) * t
        }
        val from = kotlin.math.ceil(pos - half).toLong()
        val to = kotlin.math.floor(pos + half).toLong()
        var sum = 0f
        for (i in from..to) sum += at(i)
        return sum / (to - from + 1)
    }
}
