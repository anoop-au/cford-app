package com.example.litertsm8850.data

import android.content.ContentResolver
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import okio.buffer
import okio.sink
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class ModelPreset(
    val name: String,
    val description: String,
    val url: String,
    val fileName: String,
    val approximateBytes: Long
)

val MODEL_PRESETS = listOf(
    ModelPreset(
        name = "Qwen3.5-0.8B",
        description = "Ungated GPU/CPU preset (~464 MB)",
        url = "https://huggingface.co/litert-community/Qwen3.5-0.8B/resolve/main/Qwen3.5-0.8B_mixed48_h1024.litertlm",
        fileName = "Qwen3.5-0.8B_mixed48_h1024.litertlm",
        approximateBytes = 486_539_264L
    ),
    ModelPreset(
        name = "FastVLM-0.5B SM8850",
        description = "Ungated NPU preset (~400 MB)",
        url = "https://huggingface.co/litert-community/FastVLM-0.5B/resolve/main/FastVLM-0.5B.sm8850.litertlm",
        fileName = "FastVLM-0.5B.sm8850.litertlm",
        approximateBytes = 419_430_400L
    ),
    ModelPreset(
        name = "Gemma-4-E2B SM8850",
        description = "Flagship NPU preset (~2.31 GB)",
        url = "https://huggingface.co/Fertroll10/gemma-4-E2B-it-litert-lm-npu/resolve/main/gemma-4-E2B-it-v3_Qualcomm_SM8850.litertlm",
        fileName = "gemma-4-E2B-it-v3_Qualcomm_SM8850.litertlm",
        approximateBytes = 2_480_000_000L
    )
)

/**
 * Result of a download attempt. [supportsResume] is false when the server ignored Range
 * and returned 200 — UI should label the control "Cancel" instead of "Pause".
 */
data class DownloadResult(
    val file: File,
    val supportsResume: Boolean
)

class ModelRepository(private val contentResolver: ContentResolver, filesDir: File) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private val modelsDir = File(filesDir, "models").apply { mkdirs() }

    fun resolveModelPath(fileName: String) = File(modelsDir, fileName)

    /**
     * Installed weight/context files for dual-engine bench:
     * LiteRT-LM (`.litertlm`), GGUF/bin for Jackfruit C, optional QNN context bins.
     */
    fun installedModels(): List<File> =
        modelsDir.listFiles { f ->
            f.isFile && !f.name.endsWith(".part") && isModelFileName(f.name)
        }?.sortedBy { it.name } ?: emptyList()

    companion object {
        private val MODEL_SUFFIXES = listOf(
            ".litertlm",
            ".gguf",
            ".bin",
            ".ctx",
            ".serialized.bin",
            ".raw"
        )

        fun isModelFileName(name: String): Boolean {
            val lower = name.lowercase()
            if (lower.endsWith(".part")) return false
            return MODEL_SUFFIXES.any { lower.endsWith(it) }
        }
    }

    fun availableBytes(): Long = StatFs(modelsDir.absolutePath).availableBytes

    fun partialFile(fileName: String) = File(modelsDir, "$fileName.part")

    fun delete(file: File): Boolean {
        val part = File(file.parentFile, file.name + ".part")
        part.delete()
        return file.delete()
    }

    fun deletePartial(fileName: String): Boolean = partialFile(fileName).delete()

    /**
     * Download with throttled progress, HTTP Range resume when a `.part` exists, and
     * free-space check. Progress fires at most every 200 ms or 0.5% delta, plus 1.0f at end.
     *
     * [onSupportsResume] is invoked as soon as response headers arrive (before the body
     * read loop) so the UI can switch Pause ↔ Cancel without waiting for completion.
     */
    suspend fun download(
        preset: ModelPreset,
        onProgress: (Float) -> Unit,
        onSupportsResume: (Boolean) -> Unit = {}
    ): DownloadResult = withContext(Dispatchers.IO) {
        val target = resolveModelPath(preset.fileName)
        val temp = partialFile(preset.fileName)
        val existing = if (temp.exists()) temp.length() else 0L

        val requestBuilder = Request.Builder().url(preset.url)
        if (existing > 0L) {
            requestBuilder.header("Range", "bytes=$existing-")
        }
        val response = client.newCall(requestBuilder.build()).execute()
        response.use { resp ->
            if (!resp.isSuccessful && resp.code != 206) {
                throw IllegalStateException("HTTP ${resp.code} for ${preset.url}")
            }
            val body = resp.body ?: throw IllegalStateException("Empty response body")
            // 206 = Range honored; 200 with existing part means server ignored Range.
            val supportsResume = when {
                resp.code == 206 -> true
                existing > 0L && resp.code == 200 -> false
                else -> true // fresh download; Pause still meaningful if we keep .part
            }
            onSupportsResume(supportsResume)

            val contentLen = body.contentLength()
            val total = when {
                resp.code == 206 && contentLen > 0 -> existing + contentLen
                contentLen > 0 -> contentLen
                else -> preset.approximateBytes
            }

            // Full restart if server ignored Range
            if (existing > 0L && resp.code != 206) {
                temp.delete()
            }
            val startAt = if (resp.code == 206) existing else 0L
            if (availableBytes() < (total - startAt) * 1.15) {
                throw IllegalStateException(
                    "Not enough free space: need ${(total - startAt) / 1_000_000} MB, have ${availableBytes() / 1_000_000} MB"
                )
            }

            var written = startAt
            var lastEmitMs = 0L
            var lastEmitPct = -1f
            fun emit(force: Boolean = false) {
                val pct = (written.toFloat() / total.coerceAtLeast(1L)).coerceIn(0f, 1f)
                val now = System.currentTimeMillis()
                if (force ||
                    now - lastEmitMs >= 200L ||
                    pct - lastEmitPct >= 0.005f
                ) {
                    lastEmitMs = now
                    lastEmitPct = pct
                    onProgress(pct)
                }
            }

            val sink = if (resp.code == 206 && startAt > 0L) {
                temp.sink(append = true).buffer()
            } else {
                temp.sink(append = false).buffer()
            }
            sink.use { buffered ->
                val source = body.source()
                val buffer = Buffer()
                while (true) {
                    coroutineContext.ensureActive()
                    val read = source.read(buffer, 64 * 1024)
                    if (read == -1L) break
                    buffered.write(buffer, read)
                    written += read
                    emit()
                }
                buffered.flush()
            }
            onProgress(1.0f)

            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            DownloadResult(target, supportsResume)
        }
    }

    /**
     * Import via `.part` temp then atomic rename so a failed/mid-stream copy never
     * leaves a truncated `.litertlm` that [installedModels] would treat as ready.
     */
    suspend fun importFromUri(uri: Uri, fileName: String): File = withContext(Dispatchers.IO) {
        val size = queryUriSize(uri)
        if (size > 0L && availableBytes() < size * 1.15) {
            throw IllegalStateException(
                "Not enough free space: need ${size / 1_000_000} MB, have ${availableBytes() / 1_000_000} MB"
            )
        }
        val target = resolveModelPath(fileName)
        val part = partialFile(fileName)
        part.delete()
        try {
            val input = contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot open $uri")
            input.use { source ->
                part.outputStream().use { sink -> source.copyTo(sink) }
            }
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            target
        } catch (t: Throwable) {
            part.delete()
            target.takeIf { it.exists() && it.length() == 0L }?.delete()
            throw t
        }
    }

    private fun queryUriSize(uri: Uri): Long {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx)
            }
        }
        return runCatching {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        }.getOrDefault(-1L)
    }
}
