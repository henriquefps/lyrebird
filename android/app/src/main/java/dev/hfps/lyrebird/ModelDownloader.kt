package dev.hfps.lyrebird

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Downloads and extracts an ASR model (see [ModelCatalog]), converted to
 * ONNX by the sherpa-onnx project, into the app's files dir on first use —
 * same "download once, reuse forever" shape as quill/magpie's model
 * handling, just a different runtime (sherpa-onnx / ONNX Runtime instead
 * of FluidAudio / Core ML, since Core ML doesn't exist on Android).
 * Hundreds of MB each, so this only ever happens once per model and only
 * via an explicit user action, never silently. Every model lives under its
 * own `models/<model.id>/` subtree so two models' downloads/extractions
 * can never collide, even transiently.
 */
object ModelDownloader {
    /** Written into a model dir only after extraction is verified complete
     * — its presence is what "downloaded" actually means, not just seeing
     * a same-named file (which a truncated/interrupted extraction can also
     * leave behind). */
    private const val COMPLETE_MARKER = ".complete"

    private fun modelsRoot(context: Context): File = File(context.filesDir, "models").apply { mkdirs() }
    private fun modelRoot(context: Context, model: ModelInfo): File =
        File(modelsRoot(context), model.id).apply { mkdirs() }
    private fun stagingRoot(context: Context, model: ModelInfo): File =
        File(context.filesDir, "models-staging-${model.id}")

    /**
     * Locates the extracted model directory by searching for
     * [ModelInfo.encoderFile] under that model's root, rather than
     * assuming a specific nested path — robust to however the upstream
     * archive happens to be laid out. A hit without the completion marker
     * means a previous download was interrupted mid-extraction; that's not
     * a valid model (loading it crashes the ONNX Runtime natively), so
     * it's wiped on sight rather than reported as downloaded.
     */
    fun resolvedModelDir(context: Context, model: ModelInfo): File? {
        val hit = modelRoot(context, model).walkTopDown().firstOrNull { it.name == model.encoderFile }?.parentFile
            ?: return null
        if (!File(hit, COMPLETE_MARKER).isFile) {
            hit.deleteRecursively()
            return null
        }
        // A file gone missing since (native code would crash on it): not downloaded, so Transcription offers the
        // download again, which replaces this dir.
        if (model.requiredFiles.any { File(hit, it).length() == 0L }) return null
        return hit
    }

    fun isDownloaded(context: Context, model: ModelInfo): Boolean = resolvedModelDir(context, model) != null

    /**
     * Older downloads of Parakeet have no `bpe.vocab`, which hotwords need. Fetches just that file (117 KB, not the
     * whole model) into [dir], keeping it only if its SHA-256 matches. False when offline or on any mismatch.
     */
    fun fetchBpeVocab(model: ModelInfo, dir: File): Boolean {
        val url = model.bpeVocabUrl ?: return false
        val target = File(dir, BPE_VOCAB)
        val part = File(dir, "$BPE_VOCAB.part")
        return runCatching {
            val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val bytes = response.body!!.bytes()
                val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                if (sha != model.bpeVocabSha256) throw IOException("bpe.vocab checksum mismatch")
                part.writeBytes(bytes)
                if (!part.renameTo(target)) throw IOException("could not save bpe.vocab")
            }
            true
        }.getOrElse {
            part.delete()
            false
        }
    }

    /**
     * Deletes what older builds left under `models/` and nothing reads any more: every entry that is not a catalog
     * model's own `models/<id>/` root (an old layout kept a second full copy of Parakeet, ~640 MB, directly there).
     */
    fun pruneStale(context: Context) {
        val ids = ModelCatalog.ALL.map { it.id }.toSet()
        modelsRoot(context).listFiles()?.filter { it.name !in ids }?.forEach { it.deleteRecursively() }
    }

    const val BPE_VOCAB = "bpe.vocab"

    /** `onProgress` receives 0f..1f for the download; extraction of an
     * int8 model is fast enough not to need its own progress.
     *
     * Extraction lands in a staging dir first and is only moved into the
     * real model dir after every required file is confirmed present and
     * non-empty — an interrupted run (killed process, disk full, truncated
     * download) then just leaves stale staging content to be discarded,
     * never a half-written model that [resolvedModelDir] would trust. */
    suspend fun download(context: Context, model: ModelInfo, onProgress: (Float) -> Unit, onExtracting: () -> Unit = {}) {
        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .build()
        val request = Request.Builder().url(model.url).build()
        val archiveFile = File(context.cacheDir, "${model.id}.tar.bz2")
        val staging = stagingRoot(context, model)

        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("download failed: HTTP ${response.code}")
                val body = response.body ?: throw IOException("empty response body")
                val total = body.contentLength()
                var read = 0L

                body.byteStream().use { input ->
                    FileOutputStream(archiveFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n == -1) break
                            output.write(buffer, 0, n)
                            read += n
                            if (total > 0) onProgress(read.toFloat() / total)
                        }
                    }
                }
                if (total > 0 && read != total) {
                    throw IOException("download incomplete: got $read of $total bytes")
                }
            }

            onExtracting()
            staging.deleteRecursively()
            staging.mkdirs()
            extract(archiveFile, staging)

            val extracted = staging.walkTopDown().firstOrNull { it.name == model.encoderFile }?.parentFile
                ?: throw IOException("extraction completed but ${model.encoderFile} wasn't found afterward")
            for (name in model.requiredFiles) {
                val f = File(extracted, name)
                if (!f.isFile || f.length() == 0L) throw IOException("extracted model file missing or empty: $name")
            }
            File(extracted, COMPLETE_MARKER).createNewFile()

            val finalDir = File(modelRoot(context, model), extracted.name)
            finalDir.deleteRecursively()
            if (!extracted.renameTo(finalDir)) {
                extracted.copyRecursively(finalDir, overwrite = true)
            }
        } finally {
            archiveFile.delete()
            staging.deleteRecursively()
        }

        if (resolvedModelDir(context, model) == null) {
            throw IOException("model install failed")
        }
    }

    private fun extract(archive: File, destRoot: File) {
        BZip2CompressorInputStream(archive.inputStream().buffered()).use { bz2 ->
            TarArchiveInputStream(bz2).use { tar ->
                var entry = tar.nextEntry
                while (entry != null) {
                    val outFile = File(destRoot, entry.name)
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out -> tar.copyTo(out) }
                    }
                    entry = tar.nextEntry
                }
            }
        }
    }
}
