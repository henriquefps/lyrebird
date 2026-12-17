package dev.hfps.lyrebird

import android.content.Context

/** Real numbers for the Memory screen: what the offline model costs in RAM and time on this phone. */
data class EngineStatsSnapshot(
    val modelRamMb: Int,
    val loadMs: Long,
    val loadedAt: Long,
    val transcribeMs: Long,
    val audioMs: Long,
    val transcribedAt: Long,
)

object EngineStats {
    private const val PREFS = "lyrebird_stats"

    /** Whether the offline model is in memory right now (this process). */
    @Volatile var modelLoaded = false

    fun recordLoad(context: Context, ramBytes: Long, loadMs: Long) {
        prefs(context).edit()
            .putInt("ram_mb", (ramBytes / (1024 * 1024)).toInt())
            .putLong("load_ms", loadMs)
            .putLong("loaded_at", System.currentTimeMillis())
            .apply()
    }

    fun recordTranscription(context: Context, transcribeMs: Long, samples: Int) {
        prefs(context).edit()
            .putLong("transcribe_ms", transcribeMs)
            .putLong("audio_ms", samples * 1000L / TranscriptionEngine.SAMPLE_RATE)
            .putLong("transcribed_at", System.currentTimeMillis())
            .apply()
    }

    fun get(context: Context): EngineStatsSnapshot = prefs(context).let {
        EngineStatsSnapshot(
            modelRamMb = it.getInt("ram_mb", 0),
            loadMs = it.getLong("load_ms", 0),
            loadedAt = it.getLong("loaded_at", 0),
            transcribeMs = it.getLong("transcribe_ms", 0),
            audioMs = it.getLong("audio_ms", 0),
            transcribedAt = it.getLong("transcribed_at", 0),
        )
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
