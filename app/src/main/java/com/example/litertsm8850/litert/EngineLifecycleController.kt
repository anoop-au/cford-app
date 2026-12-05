package com.example.litertsm8850.litert

import android.content.Context
import android.os.Bundle
import android.os.Debug
import com.example.litertsm8850.ipc.AiServiceContract
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.measureTimeMillis

private const val MAX_TOKENS = 2048

enum class BackendOption {
    AUTO, NPU, GPU, CPU
}

class EngineLifecycleController(private val context: Context) {
    private val engineThread = Executors.newSingleThreadExecutor { r ->
        Thread(r, "EngineSingleThread").apply { isDaemon = true }
    }
    private val dispatcher = engineThread.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val mutex = Mutex()
    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var streamingJob: Job? = null
    private val cancelRequested = AtomicBoolean(false)
    private val kv = KvCacheSessionManager(MAX_TOKENS, 0.75f)
    private var resolvedBackend: Backend? = null
    private var resolvedBackendLabel: String = "none"
    private var currentModelPath: String? = null
    private var lastColdLoadMs: Long = -1L
    private var lastTtftMs: Long = -1L
    private var lastDecodeChunks: Int = 0

    var telemetryCallback: ((Bundle) -> Unit)? = null

    suspend fun loadModel(modelPath: String, requestedBackend: String?, statusCallback: (Bundle) -> Unit) =
        mutex.withLock {
            teardownUnlocked()
            val file = File(modelPath)
            statusCallback(status("Loading ${file.name}..."))
            val option = parseBackendOption(requestedBackend)
            val backendOrder = backendOrder(option, modelPath)
            var lastError: Throwable? = null
            val coldLoadMs = measureTimeMillis {
                for (backend in backendOrder) {
                    try {
                        statusCallback(status("Initializing ${backend.name} backend..."))
                        val config = EngineConfig(
                            modelPath = file.absolutePath,
                            backend = backend,
                            maxNumTokens = MAX_TOKENS,
                            cacheDir = context.cacheDir.absolutePath
                        )
                        val newEngine = Engine(config).apply { initialize() }
                        engine = newEngine
                        resolvedBackend = backend
                        resolvedBackendLabel = backend.name
                        conversation = newEngine.createConversation(ConversationConfig())
                        currentModelPath = file.absolutePath
                        lastError = null
                        break
                    } catch (t: Throwable) {
                        lastError = t
                        Timber.e(t, "Engine init failed for backend %s", backend)
                        runCatching { engine?.close() }
                        engine = null
                        conversation = null
                        resolvedBackend = null
                        resolvedBackendLabel = "none"
                    }
                }
            }
            if (engine == null) {
                val msg = lastError?.message ?: "unknown error"
                statusCallback(status("Model load failed: $msg"))
                broadcastError(msg)
                return@withLock
            }
            lastColdLoadMs = coldLoadMs
            kv.reset()
            statusCallback(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Model loaded")
                putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
                putLong(AiServiceContract.KEY_COLD_LOAD_MS, coldLoadMs)
                putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
            })
            reportTelemetry()
        }

    suspend fun streamPrompt(prompt: String, statusCallback: (Bundle) -> Unit) = mutex.withLock {
        val conv = conversation
        if (conv == null) {
            statusCallback(status("No model loaded"))
            return@withLock
        }
        cancelRequested.set(false)
        val startedAt = System.nanoTime()
        var firstTokenMs = -1L
        var chunks = 0
        statusCallback(status("Generating..."))
        try {
            conv.sendMessageAsync(Message.of(prompt)).collect { chunk ->
                if (!scope.isActive) return@collect
                if (firstTokenMs < 0) firstTokenMs = (System.nanoTime() - startedAt) / 1_000_000
                chunks++
                val text = runCatching { chunk.toString() }.getOrDefault("")
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Generating...")
                    putString(AiServiceContract.KEY_STREAM_TEXT, text)
                    putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
                })
                if (cancelRequested.get()) {
                    runCatching { conv.cancelProcess() }
                }
            }
            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            lastTtftMs = firstTokenMs.coerceAtLeast(0)
            lastDecodeChunks = chunks
            val registerBefore = kv.snapshot()
            val rotate = kv.onTokensUsed(estimateTokens(prompt) + chunks)
            statusCallback(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Idle")
                putString(AiServiceContract.KEY_STREAM_FINAL, "done")
                putLong(AiServiceContract.KEY_TTFT_MS, lastTtftMs)
                putLong(AiServiceContract.KEY_COLD_LOAD_MS, elapsedMs)
                putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
                putInt(AiServiceContract.KEY_DECODE_TOKS_PER_SEC, chunks)
                putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
            })
            if (rotate) {
                Timber.i("KV rotation threshold hit (was %d); conversation recycled", registerBefore)
                recycleConversationUnlocked()
                statusCallback(status("Context window nearing limit - session recycled"))
            }
            reportTelemetry()
        } catch (t: Throwable) {
            Timber.e(t, "streamPrompt failed")
            broadcastError(t.message ?: t.toString())
            statusCallback(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Error")
                putString(AiServiceContract.KEY_ERROR, t.message ?: t.toString())
                putString(AiServiceContract.KEY_STREAM_FINAL, "error")
            })
        }
    }

    suspend fun resetKvCache(statusCallback: (Bundle) -> Unit) = mutex.withLock {
        recycleConversationUnlocked()
        statusCallback(status("Session reset"))
        reportTelemetry()
    }

    suspend fun runStressTest(turns: Int, statusCallback: (Bundle) -> Unit) {
        repeat(turns) { i ->
            streamPrompt("Stress turn ${i + 1}: reply with one short sentence.", statusCallback)
        }
        statusCallback(status("Stress test complete: $turns turns"))
        reportTelemetry()
    }

    suspend fun cancelStreaming() {
        cancelRequested.set(true)
        runCatching { conversation?.cancelProcess() }
    }

    fun reportTelemetry() {
        val cb = telemetryCallback ?: return
        cb(snapshotTelemetry())
    }

    fun snapshotTelemetry(): Bundle = Bundle().apply {
        putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
        putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
        putLong(AiServiceContract.KEY_COLD_LOAD_MS, lastColdLoadMs)
        putLong(AiServiceContract.KEY_TTFT_MS, lastTtftMs)
        putInt(AiServiceContract.KEY_DECODE_TOKS_PER_SEC, lastDecodeChunks)
        putLong(AiServiceContract.KEY_VM_RSS_MB, readVmRssMb())
        putLong(AiServiceContract.KEY_NATIVE_HEAP_MB, Debug.getNativeHeapAllocatedSize() / (1024L * 1024L))
        putString(
            AiServiceContract.KEY_TELEMETRY_JSON,
            "{\"kv\":${kv.snapshot()},\"max\":${kv.max},\"backend\":\"$resolvedBackendLabel\"}"
        )
    }

    fun close() {
        runCatching {
            streamingJob?.cancel()
            conversation?.close()
            engine?.close()
        }
        engine = null
        conversation = null
        resolvedBackend = null
        resolvedBackendLabel = "none"
        engineThread.shutdown()
    }

    private fun recycleConversationUnlocked() {
        kv.reset()
        runCatching { conversation?.close() }
        conversation = engine?.createConversation(ConversationConfig())
    }

    private fun teardownUnlocked() {
        runCatching {
            conversation?.close()
            engine?.close()
        }
        conversation = null
        engine = null
        resolvedBackend = null
        resolvedBackendLabel = "none"
        currentModelPath = null
    }

    private fun parseBackendOption(requested: String?): BackendOption {
        val raw = requested?.trim()?.uppercase().orEmpty()
        return when (raw) {
            "NPU" -> BackendOption.NPU
            "GPU" -> BackendOption.GPU
            "CPU" -> BackendOption.CPU
            "AUTO", "" -> BackendOption.AUTO
            else -> BackendOption.AUTO
        }
    }

    private fun backendOrder(option: BackendOption, modelPath: String): List<Backend> {
        val nativeLibraryDir = context.applicationInfo.nativeLibraryDir
        val npu = Backend.NPU(nativeLibraryDir = nativeLibraryDir)
        val gpu = Backend.GPU()
        val cpu = Backend.CPU(numOfThreads = 4)
        // AUTO must NEVER try NPU on non-SM8850 packs — NPU init hangs/locks on
        // generic GPU models like Qwen3.5-0.8B.
        val isSm8850 = File(modelPath).name.contains("sm8850", ignoreCase = true)
        return when (option) {
            BackendOption.NPU -> listOf(npu, gpu, cpu)
            BackendOption.GPU -> listOf(gpu, cpu)
            BackendOption.CPU -> listOf(cpu)
            BackendOption.AUTO -> if (isSm8850) {
                listOf(npu, gpu, cpu)
            } else {
                listOf(gpu, cpu)
            }
        }
    }

    private fun estimateTokens(text: String): Int = (text.length / 4).coerceAtLeast(1)

    private fun status(text: String) = Bundle().apply {
        putString(AiServiceContract.KEY_STATUS, text)
        putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
        putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
    }

    private fun broadcastError(message: String) {
        val cb = telemetryCallback ?: return
        cb(Bundle().apply {
            putString(AiServiceContract.KEY_STATUS, "Error")
            putString(AiServiceContract.KEY_ERROR, message)
            putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
        })
    }

    private fun readVmRssMb(): Long {
        return runCatching {
            val status = File("/proc/self/status").readText()
            val line = status.lineSequence().firstOrNull { it.startsWith("VmRSS:") } ?: return 0L
            val kb = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: return 0L
            kb / 1024L
        }.getOrDefault(0L)
    }
}
