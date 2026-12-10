package com.example.litertsm8850.litert

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import kotlinx.coroutines.CancellationException
import timber.log.Timber
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.measureTimeMillis

/**
 * LiteRT-LM path — all com.google.ai.edge.litertlm.* usage lives here.
 * Baseline / fallback engine for the Bigger Jackfruit dual-engine testbed.
 */
class LiteRtEngineAdapter(
    private val context: Context
) : InferenceEngine {

    override val id: String = InferenceEngine.ID_LITERT
    override val displayName: String = "LiteRT-LM"

    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var resolvedLabel: String = "none"
    private var maxTokens: Int = EngineLifecycleController.DEFAULT_MAX_TOKENS

    override fun contextTokenBounds(): IntRange = 512..8192

    override fun capabilities(): EngineCapabilities = EngineCapabilities(
        supportsStreaming = true,
        supportsMultimodal = true,
        supportsNpu = true,
        supportsGpu = true,
        notes = "litertlm-android 0.20.0 baseline"
    )

    override suspend fun load(modelPath: String, backendLabel: String?, maxNumTokens: Int) {
        teardown()
        maxTokens = maxNumTokens.coerceIn(contextTokenBounds())
        val file = File(modelPath)
        if (!file.isFile) throw IllegalArgumentException("Model not found: $modelPath")

        val option = BackendOrder.parse(backendLabel)
        val backends = resolveBackends(option, modelPath)
        var lastError: Throwable? = null
        measureTimeMillis {
            for (backend in backends) {
                try {
                    val config = EngineConfig(
                        modelPath = file.absolutePath,
                        backend = backend,
                        maxNumTokens = maxTokens,
                        cacheDir = context.cacheDir.absolutePath
                    )
                    val newEngine = Engine(config).apply { initialize() }
                    engine = newEngine
                    resolvedLabel = backend.name
                    conversation = newEngine.createConversation(ConversationConfig())
                    lastError = null
                    break
                } catch (t: Throwable) {
                    lastError = t
                    Timber.e(t, "LiteRT init failed for backend %s", backend)
                    runCatching { engine?.close() }
                    engine = null
                    conversation = null
                    resolvedLabel = "none"
                }
            }
        }
        if (engine == null) {
            throw lastError ?: IllegalStateException("LiteRT engine init failed")
        }
    }

    override fun resolvedBackendLabel(): String = resolvedLabel

    override suspend fun stream(
        prompt: String,
        imagePath: String?,
        cancelFlag: AtomicBoolean,
        onChunk: (String) -> Unit
    ): StreamResult {
        val conv = conversation
            ?: return StreamResult(ok = false, error = "No model loaded")

        val startedAt = System.nanoTime()
        var firstTokenNs = -1L
        var chunks = 0
        return try {
            val message = buildUserMessage(prompt, imagePath)
            conv.sendMessageAsync(message).collect { chunk ->
                if (cancelFlag.get()) {
                    runCatching { conv.cancelProcess() }
                    throw CancellationException("stream cancelled")
                }
                if (firstTokenNs < 0) firstTokenNs = System.nanoTime()
                chunks++
                val text = runCatching { chunk.toString() }.getOrDefault("")
                if (text.isNotEmpty()) onChunk(text)
            }
            val endNs = System.nanoTime()
            val elapsedMs = (endNs - startedAt) / 1_000_000
            val ttftMs = if (firstTokenNs > 0) (firstTokenNs - startedAt) / 1_000_000 else -1L
            val decodeMs = if (firstTokenNs > 0) (endNs - firstTokenNs) / 1_000_000 else 0L
            val generated = chunks.coerceAtLeast(if (chunks > 0) 1 else 0)
            // Prefer chunk-based decode tok count (existing contract); prompt estimate separate.
            val decodeToks = (chunks - 1).coerceAtLeast(if (chunks > 0) 1 else 0)
            StreamResult(
                ok = true,
                chunks = chunks,
                ttftMs = ttftMs,
                decodeMs = decodeMs,
                elapsedMs = elapsedMs,
                promptTokens = estimateTokens(prompt),
                generatedTokens = decodeToks.coerceAtLeast(generated)
            )
        } catch (ce: CancellationException) {
            if (!cancelFlag.get()) throw ce
            StreamResult(ok = false, cancelled = true, chunks = chunks)
        } catch (t: Throwable) {
            Timber.e(t, "LiteRT stream failed")
            StreamResult(ok = false, error = t.message ?: t.toString(), chunks = chunks)
        }
    }

    override suspend fun resetConversation() {
        runCatching { conversation?.close() }
        conversation = engine?.createConversation(ConversationConfig())
    }

    override fun cancelProcess() {
        runCatching { conversation?.cancelProcess() }
    }

    override fun close() {
        teardown()
    }

    private fun teardown() {
        runCatching {
            conversation?.close()
            engine?.close()
        }
        conversation = null
        engine = null
        resolvedLabel = "none"
    }

    private fun buildUserMessage(prompt: String, imagePath: String?): Message {
        val path = imagePath?.takeIf { it.isNotBlank() && File(it).isFile }
        return if (path != null) {
            Message.of(Content.Text(prompt), Content.ImageFile(path))
        } else {
            Message.user(prompt)
        }
    }

    private fun resolveBackends(option: BackendOrder.Option, modelPath: String): List<Backend> {
        val nativeLibraryDir = context.applicationInfo.nativeLibraryDir
        val npu = Backend.NPU(nativeLibraryDir = nativeLibraryDir)
        val gpu = Backend.GPU()
        val cpu = Backend.CPU(numOfThreads = 4)
        return BackendOrder.labels(option, modelPath).map { label ->
            when (label) {
                "NPU" -> npu
                "GPU" -> gpu
                else -> cpu
            }
        }
    }

    private fun estimateTokens(text: String): Int = (text.length / 4).coerceAtLeast(1)
}
