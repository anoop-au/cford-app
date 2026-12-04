package com.example.litertsm8850.litert

import android.content.Context
import android.os.Bundle
import com.example.litertsm8850.ipc.AiServiceContract
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.measureTimeMillis

private const val MAX_TOKENS = 2048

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
    private var currentModelPath: String? = null

    var telemetryCallback: ((Bundle) -> Unit)? = null

    suspend fun loadModel(modelPath: String, requestedBackend: String?, statusCallback: (Bundle) -> Unit) =
        mutex.withLock {
            teardownUnlocked()
            statusCallback(status("Loading ${modelPath.substringAfterLast('/')}..."))
            val backendOrder = backendOrder(requestedBackend)
            var lastError: Throwable? = null
            val coldLoadMs = measureTimeMillis {
                for (backend in backendOrder) {
                    try {
                        statusCallback(status("Initializing ${backend.name} backend..."))
                        val config = EngineConfig(
                            modelPath = modelPath,
                            backend = backend,
                            visionBackend = backend,
                            audioBackend = backend,
                            maxNumTokens = MAX_TOKENS,
                            cacheDir = context.cacheDir.absolutePath
                        )
                        val candidate = Engine(config)
                        candidate.initialize()
                        engine = candidate
                        resolvedBackend = backend
                        conversation = candidate.createConversation()
                        currentModelPath = modelPath
                        break
                    } catch (t: Throwable) {
                        lastError = t
                        Timber.e(t, "Engine init failed for backend %s", backend)
                        runCatching { engine?.close() }
                        engine = null
                        conversation = null
                    }
                }
            }
            if (engine == null) {
                val msg = lastError?.message ?: "unknown error"
                statusCallback(status("Model load failed: $msg"))
                broadcastError(msg)
                return@withLock
            }
            kv.reset()
            statusCallback(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Model loaded")
                putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackend?.name ?: "unknown")
                putLong(AiServiceContract.KEY_COLD_LOAD_MS, coldLoadMs)
            })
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
            withContext(dispatcher) {
                conv.sendMessageAsync(prompt, object : MessageCallback {
                    override fun onMessage(message: Message) {
                        if (firstTokenMs < 0) firstTokenMs = (System.nanoTime() - startedAt) / 1_000_000
                        chunks++
                        val text = runCatching { message.toString() }.getOrDefault("")
                        statusCallback(Bundle().apply {
                            putString(AiServiceContract.KEY_STATUS, "Generating...")
                            putString(AiServiceContract.KEY_STREAM_TEXT, text)
                        })
                        if (cancelRequested.get()) runCatching { conv.cancelProcess() }
                    }

                    override fun onDone() {
                        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                        val registerBefore = kv.snapshot()
                        val rotate = kv.onTokensUsed(estimateTokens(prompt))
                        statusCallback(Bundle().apply {
                            putString(AiServiceContract.KEY_STATUS, "Idle")
                            putString(AiServiceContract.KEY_STREAM_FINAL, "done")
                            putLong(AiServiceContract.KEY_TTFT_MS, firstTokenMs.coerceAtLeast(0))
                            putLong(AiServiceContract.KEY_COLD_LOAD_MS, elapsedMs)
                            putInt(AiServiceContract.KEY_KV_TOKENS, registerBefore)
                            putInt(AiServiceContract.KEY_DECODE_TOKS_PER_SEC, chunks)
                        })
                        if (rotate) {
                            Timber.i("KV rotation threshold hit; conversation recycled")
                            statusCallback(status("Context window nearing limit - session recycled"))
                        }
                    }

                    override fun onError(error: Throwable) {
                        broadcastError(error.message ?: error.toString())
                    }
                })
            }
        } catch (t: Throwable) {
            Timber.e(t, "streamPrompt failed")
            broadcastError(t.message ?: t.toString())
        }
    }

    suspend fun resetKvCache(statusCallback: (Bundle) -> Unit) = mutex.withLock {
        kv.reset()
        val e = engine
        conversation?.close()
        conversation = e?.createConversation()
        statusCallback(status("Session reset"))
    }

    suspend fun runStressTest(turns: Int, statusCallback: (Bundle) -> Unit) {
        repeat(turns) { i ->
            streamPrompt("Stress turn ${i + 1}: reply with one short sentence.", statusCallback)
        }
        statusCallback(status("Stress test complete: $turns turns"))
    }

    suspend fun cancelStreaming() {
        cancelRequested.set(true)
        runCatching { conversation?.cancelProcess() }
    }

    fun snapshotTelemetry(): Bundle = Bundle().apply {
        putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackend?.name ?: "none")
        putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
        putString(AiServiceContract.KEY_TELEMETRY_JSON, "{\"kv\":${kv.snapshot()},\"max\":${kv.max}}")
    }

    fun close() {
        runCatching {
            streamingJob?.cancel()
            conversation?.close()
            engine?.close()
        }
        engine = null
        conversation = null
        engineThread.shutdown()
    }

    private fun teardownUnlocked() {
        runCatching {
            conversation?.close()
            engine?.close()
        }
        conversation = null
        engine = null
        resolvedBackend = null
    }

    private fun backendOrder(requested: String?): List<Backend> {
    val all: List<Backend> = listOf(
    Backend.NPU(context.applicationInfo.nativeLibraryDir),
    Backend.GPU(),
    Backend.CPU()
    )
    val wanted = requested?.trim()?.uppercase()?.let { name ->
    all.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }
    return if (wanted != null) listOf(wanted) + all.filter { it !== wanted } else all
    }

    private fun estimateTokens(text: String): Int = (text.length / 4).coerceAtLeast(1)

    private fun status(text: String) = Bundle().apply {
        putString(AiServiceContract.KEY_STATUS, text)
    }

    private fun broadcastError(message: String) {
        val cb = telemetryCallback ?: return
        cb(Bundle().apply {
            putString(AiServiceContract.KEY_STATUS, "Error")
            putString(AiServiceContract.KEY_ERROR, message)
        })
    }
}
