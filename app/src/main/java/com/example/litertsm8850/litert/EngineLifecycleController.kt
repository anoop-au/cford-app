package com.example.litertsm8850.litert

import android.content.Context
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import com.example.litertsm8850.ipc.AiServiceContract
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.measureTimeMillis

class EngineLifecycleController(
    private val context: Context,
    private val maxTokens: Int = DEFAULT_MAX_TOKENS
) {
    private val engineThread = Executors.newSingleThreadExecutor { r ->
        Thread(r, "EngineSingleThread").apply { isDaemon = true }
    }
    val dispatcher = engineThread.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val mutex = Mutex()
    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private val cancelRequested = AtomicBoolean(false)
    private var kv = KvCacheSessionManager(maxTokens, 0.75f)
    private var resolvedBackend: Backend? = null
    private var resolvedBackendLabel: String = "none"
    private var currentModelPath: String? = null
    private var lastColdLoadMs: Long = -1L
    private var lastTtftMs: Long = -1L
    private var lastDecodeMs: Long = -1L
    private var lastDecodeChunks: Int = 0
    private var lastDecodeTps: Float = 0f
    private var lastElapsedMs: Long = -1L
    private var peakVmRssMb: Long = 0L
    private var peakNativeHeapMb: Long = 0L
    private var configuredMaxTokens: Int = maxTokens

    var telemetryCallback: ((Bundle) -> Unit)? = null

    suspend fun loadModel(
        modelPath: String,
        requestedBackend: String?,
        statusCallback: (Bundle) -> Unit,
        maxNumTokens: Int = configuredMaxTokens
    ) = withContext(dispatcher) {
        mutex.withLock {
            teardownUnlocked()
            configuredMaxTokens = maxNumTokens.coerceIn(512, 8192)
            kv = KvCacheSessionManager(configuredMaxTokens, 0.75f)
            val file = File(modelPath)
            statusCallback(status("Loading ${file.name}..."))
            val option = BackendOrder.parse(requestedBackend)
            val backendOrder = resolveBackends(option, modelPath)
            var lastError: Throwable? = null
            val coldLoadMs = measureTimeMillis {
                for (backend in backendOrder) {
                    try {
                        statusCallback(status("Initializing ${backend.name} backend..."))
                        val config = EngineConfig(
                            modelPath = file.absolutePath,
                            backend = backend,
                            maxNumTokens = configuredMaxTokens,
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
            peakVmRssMb = 0L
            peakNativeHeapMb = 0L
            statusCallback(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Model loaded")
                putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
                putLong(AiServiceContract.KEY_COLD_LOAD_MS, coldLoadMs)
                putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
                putInt(AiServiceContract.KEY_MAX_TOKENS, configuredMaxTokens)
            })
            reportTelemetry()
        }
    }

    suspend fun streamPrompt(prompt: String, statusCallback: (Bundle) -> Unit) =
        withContext(dispatcher) {
            mutex.withLock {
                streamPromptUnlocked(prompt, statusCallback, stressTurn = -1, stressTotal = -1)
            }
        }

    suspend fun resetKvCache(statusCallback: (Bundle) -> Unit) = withContext(dispatcher) {
        mutex.withLock {
            recycleConversationUnlocked()
            statusCallback(status("Session reset"))
            reportTelemetry()
        }
    }

    suspend fun runStressTest(
        turns: Int,
        promptTemplate: String?,
        keepKv: Boolean,
        statusCallback: (Bundle) -> Unit
    ) = withContext(dispatcher) {
        cancelRequested.set(false)
        val n = turns.coerceIn(1, 500)
        for (i in 0 until n) {
            if (cancelRequested.get() || !currentCoroutineContext().isActive) {
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Stress cancelled at turn ${i + 1}/$n")
                    putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
                    putInt(AiServiceContract.KEY_STRESS_TURN, i)
                    putInt(AiServiceContract.KEY_STRESS_TOTAL, n)
                })
                return@withContext
            }
            if (!keepKv && i > 0) {
                mutex.withLock { recycleConversationUnlocked() }
            }
            val base = promptTemplate?.takeIf { it.isNotBlank() }
                ?: "Stress turn ${i + 1}: reply with one short sentence."
            val prompt = if (promptTemplate.isNullOrBlank()) base else "$base\n[turn ${i + 1}/$n]"
            mutex.withLock {
                streamPromptUnlocked(
                    prompt = prompt,
                    statusCallback = statusCallback,
                    stressTurn = i + 1,
                    stressTotal = n,
                    finalOfStress = i == n - 1
                )
            }
        }
        statusCallback(Bundle().apply {
            putString(AiServiceContract.KEY_STATUS, "Stress test complete: $n turns")
            putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
            putInt(AiServiceContract.KEY_STRESS_TURN, n)
            putInt(AiServiceContract.KEY_STRESS_TOTAL, n)
        })
        reportTelemetry()
    }

    suspend fun cancelStreaming() = withContext(dispatcher) {
        cancelRequested.set(true)
        runCatching { conversation?.cancelProcess() }
    }

    fun reportTelemetry() {
        val cb = telemetryCallback ?: return
        cb(snapshotTelemetry())
    }

    fun snapshotTelemetry(): Bundle {
        val rss = readVmRssMb()
        val native = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
        if (rss > peakVmRssMb) peakVmRssMb = rss
        if (native > peakNativeHeapMb) peakNativeHeapMb = native
        val thermal = readThermalStatus()
        val battTemp = readBatteryTempC()
        return Bundle().apply {
            putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
            putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
            putInt(AiServiceContract.KEY_MAX_TOKENS, configuredMaxTokens)
            putLong(AiServiceContract.KEY_COLD_LOAD_MS, lastColdLoadMs)
            putLong(AiServiceContract.KEY_TTFT_MS, lastTtftMs)
            putLong(AiServiceContract.KEY_ELAPSED_MS, lastElapsedMs)
            putLong(AiServiceContract.KEY_DECODE_MS, lastDecodeMs)
            putInt(AiServiceContract.KEY_DECODE_CHUNKS, lastDecodeChunks)
            putFloat(AiServiceContract.KEY_DECODE_TOKS_PER_SEC, lastDecodeTps)
            putLong(AiServiceContract.KEY_VM_RSS_MB, rss)
            putLong(AiServiceContract.KEY_NATIVE_HEAP_MB, native)
            putLong(AiServiceContract.KEY_PEAK_VM_RSS_MB, peakVmRssMb)
            putLong(AiServiceContract.KEY_PEAK_NATIVE_HEAP_MB, peakNativeHeapMb)
            putInt(AiServiceContract.KEY_THERMAL_STATUS, thermal)
            putFloat(AiServiceContract.KEY_BATTERY_TEMP_C, battTemp)
            putString(
                AiServiceContract.KEY_TELEMETRY_JSON,
                "{\"kv\":${kv.snapshot()},\"max\":$configuredMaxTokens,\"backend\":\"$resolvedBackendLabel\"," +
                    "\"decode_tps\":$lastDecodeTps,\"thermal\":$thermal}"
            )
        }
    }

    /**
     * Cancel active work, wait up to [timeoutMs] for the engine mutex, then close
     * conversation/engine safely. Does NOT shut down the dispatcher (caller may kill process).
     */
    suspend fun closeGracefully(timeoutMs: Long = 1_500L) {
        cancelRequested.set(true)
        runCatching { conversation?.cancelProcess() }
        val acquired = withTimeoutOrNull(timeoutMs) {
            mutex.withLock {
                teardownUnlocked()
                true
            }
        } == true
        if (!acquired) {
            Timber.w("closeGracefully timed out waiting for mutex; forcing teardown")
            teardownUnlocked()
        }
        resolvedBackend = null
        resolvedBackendLabel = "none"
    }

    fun close() {
        cancelRequested.set(true)
        runCatching { conversation?.cancelProcess() }
        runCatching {
            conversation?.close()
            engine?.close()
        }
        engine = null
        conversation = null
        resolvedBackend = null
        resolvedBackendLabel = "none"
        runCatching { engineThread.shutdownNow() }
    }

    private suspend fun streamPromptUnlocked(
        prompt: String,
        statusCallback: (Bundle) -> Unit,
        stressTurn: Int,
        stressTotal: Int,
        finalOfStress: Boolean = true
    ) {
        val conv = conversation
        if (conv == null) {
            statusCallback(status("No model loaded"))
            return
        }
        cancelRequested.set(false)
        val startedAt = System.nanoTime()
        var firstTokenNs = -1L
        var chunks = 0
        statusCallback(status("Generating...").also {
            if (stressTurn > 0) {
                it.putInt(AiServiceContract.KEY_STRESS_TURN, stressTurn)
                it.putInt(AiServiceContract.KEY_STRESS_TOTAL, stressTotal)
            }
        })
        try {
            conv.sendMessageAsync(Message.of(prompt)).collect { chunk ->
                if (!scope.isActive || cancelRequested.get()) {
                    runCatching { conv.cancelProcess() }
                    return@collect
                }
                if (firstTokenNs < 0) firstTokenNs = System.nanoTime()
                chunks++
                val text = runCatching { chunk.toString() }.getOrDefault("")
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Generating...")
                    putString(AiServiceContract.KEY_STREAM_TEXT, text)
                    putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
                    if (stressTurn > 0) {
                        putInt(AiServiceContract.KEY_STRESS_TURN, stressTurn)
                        putInt(AiServiceContract.KEY_STRESS_TOTAL, stressTotal)
                    }
                })
            }
            val endNs = System.nanoTime()
            val elapsedMs = (endNs - startedAt) / 1_000_000
            val ttftMs = if (firstTokenNs > 0) (firstTokenNs - startedAt) / 1_000_000 else -1L
            val decodeMs = if (firstTokenNs > 0) (endNs - firstTokenNs) / 1_000_000 else 0L
            // Decode tok/s from first→last token; single-chunk turns count as 1.
            val decodeToks = (chunks - 1).coerceAtLeast(if (chunks > 0) 1 else 0)
            val decodeTps = if (decodeMs > 0 && decodeToks > 0) {
                decodeToks * 1000f / decodeMs
            } else {
                0f
            }
            lastTtftMs = ttftMs
            lastDecodeMs = decodeMs
            lastDecodeChunks = chunks
            lastDecodeTps = decodeTps
            lastElapsedMs = elapsedMs
            val registerBefore = kv.snapshot()
            val rotate = kv.onTokensUsed(estimateTokens(prompt) + chunks.coerceAtLeast(1))
            statusCallback(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Idle")
                putString(AiServiceContract.KEY_STREAM_FINAL, if (cancelRequested.get()) "cancelled" else "done")
                putLong(AiServiceContract.KEY_TTFT_MS, lastTtftMs)
                putLong(AiServiceContract.KEY_ELAPSED_MS, elapsedMs)
                putLong(AiServiceContract.KEY_DECODE_MS, decodeMs)
                putInt(AiServiceContract.KEY_DECODE_CHUNKS, chunks)
                putFloat(AiServiceContract.KEY_DECODE_TOKS_PER_SEC, decodeTps)
                putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
                putInt(AiServiceContract.KEY_MAX_TOKENS, configuredMaxTokens)
                putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
                if (stressTurn > 0) {
                    putInt(AiServiceContract.KEY_STRESS_TURN, stressTurn)
                    putInt(AiServiceContract.KEY_STRESS_TOTAL, stressTotal)
                    // Only the last turn (or cancel path) sets STRESS_FINAL from runStressTest.
                    putBoolean(AiServiceContract.KEY_STRESS_FINAL, false)
                } else {
                    putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
                }
            })
            if (rotate) {
                Timber.i("KV rotation threshold hit (was %d); conversation recycled", registerBefore)
                recycleConversationUnlocked()
                statusCallback(status("Context window nearing limit - session recycled"))
            }
            reportTelemetry()
            // silence unused when stress intermediate
            if (finalOfStress && stressTurn > 0) {
                // final flag set by runStressTest wrapper
            }
        } catch (t: Throwable) {
            Timber.e(t, "streamPrompt failed")
            broadcastError(t.message ?: t.toString())
            statusCallback(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Error")
                putString(AiServiceContract.KEY_ERROR, t.message ?: t.toString())
                putString(AiServiceContract.KEY_STREAM_FINAL, "error")
                putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
            })
        }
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

    private fun status(text: String) = Bundle().apply {
        putString(AiServiceContract.KEY_STATUS, text)
        putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
        putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
        putInt(AiServiceContract.KEY_MAX_TOKENS, configuredMaxTokens)
    }

    private fun broadcastError(message: String) {
        val cb = telemetryCallback ?: return
        cb(Bundle().apply {
            putString(AiServiceContract.KEY_STATUS, "Error")
            putString(AiServiceContract.KEY_ERROR, message)
            putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
        })
    }

    /** Stop after VmRSS line — avoid full readText() of /proc/self/status. */
    fun readVmRssMb(): Long = runCatching {
        BufferedReader(FileReader("/proc/self/status")).use { br ->
            var line: String?
            while (br.readLine().also { line = it } != null) {
                val l = line ?: continue
                if (l.startsWith("VmRSS:")) {
                    val kb = l.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: return 0L
                    return kb / 1024L
                }
            }
        }
        0L
    }.getOrDefault(0L)

    private fun readThermalStatus(): Int = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.currentThermalStatus
    }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)

    private fun readBatteryTempC(): Float = runCatching {
        // BatteryManager EXTRA_TEMPERATURE is in tenths of a degree C via sticky broadcast;
        // fall back to thermal zone if unavailable.
        val intent = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val tenths = intent?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        if (tenths >= 0) tenths / 10f else -1f
    }.getOrDefault(-1f)

    companion object {
        const val DEFAULT_MAX_TOKENS = 2048
    }
}
