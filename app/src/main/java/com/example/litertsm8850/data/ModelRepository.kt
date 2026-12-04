package com.example.litertsm8850.data

import android.content.ContentResolver
import android.net.Uri
import android.os.StatFs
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

class ModelRepository(private val contentResolver: ContentResolver, filesDir: File) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val modelsDir = File(filesDir, "models").apply { mkdirs() }

    fun resolveModelPath(fileName: String) = File(modelsDir, fileName)

    fun installedModels(): List<File> =
        modelsDir.listFiles { f -> f.isFile && f.name.endsWith(".litertlm") }?.sortedBy { it.name } ?: emptyList()

    fun availableBytes(): Long = StatFs(modelsDir.absolutePath).availableBytes

    suspend fun download(
        preset: ModelPreset,
        onProgress: (Float) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val target = resolveModelPath(preset.fileName)
        val request = Request.Builder().url(preset.url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code} for ${preset.url}")
            val body = response.body ?: throw IllegalStateException("Empty response body")
            val total = if (body.contentLength() > 0) body.contentLength() else preset.approximateBytes
            if (availableBytes() < total * 1.15) {
                throw IllegalStateException(
                    "Not enough free space: need ${total / 1_000_000} MB, have ${availableBytes() / 1_000_000} MB"
                )
            }
            val temp = File(modelsDir, preset.fileName + ".part")
            var written = 0L
            temp.sink().buffer().use { sink ->
                val source = body.source()
                val buffer = Buffer()
                while (true) {
                    coroutineContext.ensureActive()
                    val read = source.read(buffer, 64 * 1024)
                    if (read == -1L) break
                    sink.write(buffer, read)
                    written += read
                    onProgress((written.toFloat() / total).coerceIn(0f, 1f))
                }
                sink.flush()
            }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        }
        target
    }

    suspend fun importFromUri(uri: Uri, fileName: String): File = withContext(Dispatchers.IO) {
        val target = resolveModelPath(fileName)
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open $uri")
        input.use { source ->
            target.outputStream().use { sink -> source.copyTo(sink) }
        }
        target
    }

    fun delete(file: File): Boolean = file.delete()
}
