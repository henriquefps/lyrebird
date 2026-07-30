package dev.hfps.lyrebird

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Downloads and extracts the Parakeet TDT v3 (int8) model, converted to
 * ONNX by the sherpa-onnx project, into the app's files dir on first use —
 * same "download once, reuse forever" shape as quill/magpie's model
 * handling, just a different runtime (sherpa-onnx / ONNX Runtime instead
 * of FluidAudio / Core ML, since Core ML doesn't exist on Android). ~640MB,
 * so this only ever happens once and only via an explicit user action,
 * never silently.
 */
object ModelDownloader {
    private const val MODEL_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2"

    private fun modelsRoot(context: Context): File = File(context.filesDir, "models").apply { mkdirs() }

    /**
     * Locates the extracted model directory by searching for
     * encoder.int8.onnx under the models root, rather than assuming a
     * specific nested path — robust to however the upstream archive
     * happens to be laid out.
     */
    fun resolvedModelDir(context: Context): File? =
        modelsRoot(context).walkTopDown().firstOrNull { it.name == "encoder.int8.onnx" }?.parentFile

    fun isDownloaded(context: Context): Boolean = resolvedModelDir(context) != null

    /** `onProgress` receives 0f..1f for the download; extraction of a
     * ~640MB int8 model is fast enough not to need its own progress. */
    suspend fun download(context: Context, onProgress: (Float) -> Unit) {
        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .build()
        val request = Request.Builder().url(MODEL_URL).build()
        val archiveFile = File(context.cacheDir, "parakeet-v3.tar.bz2")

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
        }

        extract(archiveFile, modelsRoot(context))
        archiveFile.delete()

        if (resolvedModelDir(context) == null) {
            throw IOException("extraction completed but encoder.int8.onnx wasn't found afterward")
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
