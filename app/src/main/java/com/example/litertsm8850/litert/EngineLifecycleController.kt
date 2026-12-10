package com.example.litertsm8850.litert

import android.content.Context
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import com.example.litertsm8850.ipc.AiServiceContract
import kotlinx.coroutines.CancellationException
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

/**
 * Orchestrates engine lifecycle on EngineSingleThread.
 * LiteRT / Jackfruit specifics live behind [InferenceEngine].
 */
class EngineLifecycleController(
    private val context: Context,
    private val maxTokens: Int = DEFAULT_MAX_TOKENS
) {
    private val engineThread = Executors.newSingleThreadExecutor { r ->
        Thread(r, "EngineSingleThread").apply { isDaemon = true }
    }
    val dispatcher = engineThread.asCoroutineDispatcher()
    private val controllerJob = SupervisorJob()
    private val scope = CoroutineScope(controllerJob + dispatcher)

    private val mutex = Mutex()
    private val cancelRequested = AtomicBoolean(false)
    private var kv = KvCacheSessionManager(maxTokens, 0.75f)
    private var engine: InferenceEngine? = null
    private var engineKind: String = EngineKind.LITERT
    private var resolvedBackendLabel: String = "none"
    private var currentModelPath: String? = null
    private var lastColdLoadMs: Long = -1L
    private var lastTtftMs: Long = -1L
    private var lastDecodeMs: Long = -1L
    private var lastDecodeChunks: Int = 0
    private var lastDecodeTps: Float = 0f
    private var lastPrefillTps: Float = 0f
    private var lastPromptTokens: Int = 0
    private var lastGeneratedTokens: Int = 0
    private var lastElapsedMs: Long = -1L
    private var peakVmRssMb: Long = 0L
    private var peakNativeHeapMb: Long = 0L
    private var configuredMaxTokens: Int = maxTokens
    private var preRunBatteryTempC: Float = -1f
    private var postRunBatteryTempC: Float = -1f
    private var preRunThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE
    private var postRunThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE
    private var lastThrottled: Boolean = false

    var telemetryCallback: ((Bundle) -> Unit)? = null

    suspend fun loadModel(
        modelPath: String,
        requestedBackend: String?,
        statusCallback: (Bundle) -> Unit,
        maxNumTokens: Int = configuredMaxTokens,
        engineId: String? = EngineKind.LITERT
    ) = withContext(dispatcher) {
        mutex.withLock {
            teardownUnlocked()
            engineKind = EngineKind.parse(engineId)
            val candidate: InferenceEngine = when (engineKind) {
                EngineKind.JACKFRUIT_C -> JackfruitNativeEngine()
                else -> LiteRtEngineAdapter(context)
            }
            val bounds = candidate.contextTokenBounds()
            configuredMaxTokens = maxNumTokens.coerceIn(bounds.first, bounds.last)
            kv = KvCacheSessionManager(configuredMaxTokens, 0.75f)
            val file = File(modelPath)
            statusCallback(status("Loading ${file.name} via ${candidate.displayName}..."))
            try {
                val coldLoadMs = measureTimeMillis {
                    statusCallback(status("Initializing ${candidate.displayName}..."))
                    candidate.load(modelPath, requestedBackend, configuredMaxTokens)
                }
                engine = candidate
                resolvedBackendLabel = candidate.resolvedBackendLabel()
                currentModelPath = file.absolutePath
                lastColdLoadMs = coldLoadMs
                kv.reset()
                peakVmRssMb = 0L
                peakNativeHeapMb = 0L
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Model loaded")
                    putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
                    putString(AiServiceContract.KEY_ENGINE, engineKind)
                    putLong(AiServiceContract.KEY_COLD_LOAD_MS, coldLoadMs)
                    putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
                    putInt(AiServiceContract.KEY_MAX_TOKENS, configuredMaxTokens)
                })
                reportTelemetry()
            } catch (t: Throwable) {
                Timber.e(t, "Model load failed engine=%s", engineKind)
                runCatching { candidate.close() }
                engine = null
                resolvedBackendLabel = "none"
                val msg = t.message ?: "unknown error"
                statusCallback(status("Model load failed: $msg"))
                broadcastError(msg)
            }
        }
    }

    /**
     * @return true on successful completion, false on error / cancel / missing model.
     */
    suspend fun streamPrompt(
        prompt: String,
        statusCallback: (Bundle) -> Unit,
        imagePath: String? = null
    ): Boolean = withContext(dispatcher) {
        mutex.withLock {
            streamPromptUnlocked(
                prompt = prompt,
                statusCallback = statusCallback,
                stressTurn = -1,
                stressTotal = -1,
                imagePath = imagePath
            )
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
        var aborted = false
        for (i in 0 until n) {
            if (cancelRequested.get() || !currentCoroutineContext().isActive) {
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Stress cancelled at turn ${i + 1}/$n")
                    putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
                    putInt(AiServiceContract.KEY_STRESS_TURN, i)
                    putInt(AiServiceContract.KEY_STRESS_TOTAL, n)
                })
                aborted = true
                break
            }
            if (!keepKv && i > 0) {
                mutex.withLock { recycleConversationUnlocked() }
            }
            val base = promptTemplate?.takeIf { it.isNotBlank() }
                ?: "Stress turn ${i + 1}: reply with one short sentence."
            val prompt = if (promptTemplate.isNullOrBlank()) base else "$base\n[turn ${i + 1}/$n]"
            val ok = mutex.withLock {
                streamPromptUnlocked(
                    prompt = prompt,
                    statusCallback = statusCallback,
                    stressTurn = i + 1,
                    stressTotal = n,
                    imagePath = null
                )
            }
            if (!ok) {
                aborted = true
                break
            }
        }
        if (!aborted) {
            statusCallback(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Stress test complete: $n turns")
                putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
                putInt(AiServiceContract.KEY_STRESS_TURN, n)
                putInt(AiServiceContract.KEY_STRESS_TOTAL, n)
            })
        }
        reportTelemetry()
    }

    /** M1 — SM8850 userspace library + ISA probe inside :ai. */
    suspend fun runHwProbe(statusCallback: (Bundle) -> Unit) = withContext(dispatcher) {
        mutex.withLock {
            statusCallback(status("Running M1 hardware probe..."))
            try {
                JackfruitNativeEngine.ensureNativeLoaded()
                val json = JackfruitNativeEngine.nativeHwProbe()
                appendBenchmarkJsonl(
                    mapOf(
                        "type" to "m1_hw_probe",
                        "engine" to EngineKind.JACKFRUIT_C,
                        "payload" to json
                    )
                )
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "HW probe complete")
                    putString(AiServiceContract.KEY_PROBE_JSON, json)
                    putString(AiServiceContract.KEY_ENGINE, EngineKind.JACKFRUIT_C)
                })
            } catch (t: Throwable) {
                Timber.e(t, "HW probe failed")
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Error")
                    putString(AiServiceContract.KEY_ERROR, t.message ?: t.toString())
                })
            }
        }
    }

    /** M2 — int8 GEMV kernel correctness + latency inside :ai. */
    suspend fun runKernelBench(
        rows: Int,
        cols: Int,
        repetitions: Int,
        warmup: Int,
        statusCallback: (Bundle) -> Unit
    ) = withContext(dispatcher) {
        mutex.withLock {
            val battBefore = readBatteryTempC()
            val thermalBefore = readThermalStatus()
            val rssBefore = readVmRssMb()
            statusCallback(status("Running M2 kernel bench..."))
            try {
                JackfruitNativeEngine.ensureNativeLoaded()
                val json = JackfruitNativeEngine.nativeKernelBench(rows, cols, repetitions, warmup)
                val battAfter = readBatteryTempC()
                val thermalAfter = readThermalStatus()
                val rssAfter = readVmRssMb()
                val throttled = thermalAfter >= PowerManager.THERMAL_STATUS_MODERATE
                appendBenchmarkJsonl(
                    mapOf(
                        "type" to "m2_kernel_bench",
                        "engine" to EngineKind.JACKFRUIT_C,
                        "rows" to rows,
                        "cols" to cols,
                        "repetitions" to repetitions,
                        "warmup" to warmup,
                        "battery_temp_c_before" to battBefore,
                        "battery_temp_c_after" to battAfter,
                        "thermal_before" to thermalBefore,
                        "thermal_after" to thermalAfter,
                        "throttled" to throttled,
                        "vm_rss_mb_before" to rssBefore,
                        "vm_rss_mb_after" to rssAfter,
                        "payload" to json
                    )
                )
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Kernel bench complete")
                    putString(AiServiceContract.KEY_PROBE_JSON, json)
                    putString(AiServiceContract.KEY_ENGINE, EngineKind.JACKFRUIT_C)
                    putFloat(AiServiceContract.KEY_BATTERY_TEMP_C_BEFORE, battBefore)
                    putFloat(AiServiceContract.KEY_BATTERY_TEMP_C_AFTER, battAfter)
                    putInt(AiServiceContract.KEY_THERMAL_STATUS, thermalAfter)
                    putBoolean(AiServiceContract.KEY_THROTTLED, throttled)
                    putLong(AiServiceContract.KEY_VM_RSS_MB, rssAfter)
                })
                reportTelemetry()
            } catch (t: Throwable) {
                Timber.e(t, "Kernel bench failed")
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Error")
                    putString(AiServiceContract.KEY_ERROR, t.message ?: t.toString())
                })
            }
        }
    }

    suspend fun cancelStreaming() = withContext(dispatcher) {
        cancelRequested.set(true)
        engine?.cancelProcess()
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
            putString(AiServiceContract.KEY_ENGINE, engineKind)
            putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
            putInt(AiServiceContract.KEY_MAX_TOKENS, configuredMaxTokens)
            putLong(AiServiceContract.KEY_COLD_LOAD_MS, lastColdLoadMs)
            putLong(AiServiceContract.KEY_TTFT_MS, lastTtftMs)
            putLong(AiServiceContract.KEY_ELAPSED_MS, lastElapsedMs)
            putLong(AiServiceContract.KEY_DECODE_MS, lastDecodeMs)
            putInt(AiServiceContract.KEY_DECODE_CHUNKS, lastDecodeChunks)
            putFloat(AiServiceContract.KEY_DECODE_TOKS_PER_SEC, lastDecodeTps)
            putFloat(AiServiceContract.KEY_PREFILL_TOKS_PER_SEC, lastPrefillTps)
            putInt(AiServiceContract.KEY_PROMPT_TOKENS, lastPromptTokens)
            putInt(AiServiceContract.KEY_GENERATED_TOKENS, lastGeneratedTokens)
            putLong(AiServiceContract.KEY_VM_RSS_MB, rss)
            putLong(AiServiceContract.KEY_NATIVE_HEAP_MB, native)
            putLong(AiServiceContract.KEY_PEAK_VM_RSS_MB, peakVmRssMb)
            putLong(AiServiceContract.KEY_PEAK_NATIVE_HEAP_MB, peakNativeHeapMb)
            putInt(AiServiceContract.KEY_THERMAL_STATUS, thermal)
            putFloat(AiServiceContract.KEY_BATTERY_TEMP_C, battTemp)
            putFloat(AiServiceContract.KEY_BATTERY_TEMP_C_BEFORE, preRunBatteryTempC)
            putFloat(AiServiceContract.KEY_BATTERY_TEMP_C_AFTER, postRunBatteryTempC)
            putBoolean(AiServiceContract.KEY_THROTTLED, lastThrottled)
            putString(
                AiServiceContract.KEY_TELEMETRY_JSON,
                "{\"kv\":${kv.snapshot()},\"max\":$configuredMaxTokens," +
                    "\"backend\":\"$resolvedBackendLabel\",\"engine\":\"$engineKind\"," +
                    "\"decode_tps\":$lastDecodeTps,\"prefill_tps\":$lastPrefillTps," +
                    "\"prompt_tokens\":$lastPromptTokens,\"generated_tokens\":$lastGeneratedTokens," +
                    "\"thermal\":$thermal,\"throttled\":$lastThrottled}"
            )
        }
    }

    /**
     * Cancel active work, wait up to [timeoutMs] for the engine mutex, then close
     * safely. Does NOT shut down the dispatcher (caller may kill process).
     */
    suspend fun closeGracefully(timeoutMs: Long = 1_500L) {
        cancelRequested.set(true)
        engine?.cancelProcess()
        val acquired = withTimeoutOrNull(timeoutMs) {
            mutex.withLock {
                teardownUnlocked()
                true
            }
        } == true
        if (!acquired) {
            Timber.w(
                "closeGracefully timed out waiting for mutex; skipping forced teardown " +
                    "(process kill will reclaim native state)"
            )
            resolvedBackendLabel = "none"
        } else {
            resolvedBackendLabel = "none"
        }
        controllerJob.cancel()
    }

    fun close() {
        cancelRequested.set(true)
        engine?.cancelProcess()
        runCatching { engine?.close() }
        engine = null
        resolvedBackendLabel = "none"
        controllerJob.cancel()
        runCatching { engineThread.shutdownNow() }
    }

    private suspend fun streamPromptUnlocked(
        prompt: String,
        statusCallback: (Bundle) -> Unit,
        stressTurn: Int,
        stressTotal: Int,
        imagePath: String? = null
    ): Boolean {
        val eng = engine
        if (eng == null) {
            statusCallback(status("No model loaded"))
            if (stressTurn > 0) {
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Error")
                    putString(AiServiceContract.KEY_ERROR, "No model loaded")
                    putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
                    putInt(AiServiceContract.KEY_STRESS_TURN, stressTurn)
                    putInt(AiServiceContract.KEY_STRESS_TOTAL, stressTotal)
                })
            }
            return false
        }
        cancelRequested.set(false)
        preRunBatteryTempC = readBatteryTempC()
        preRunThermalStatus = readThermalStatus()
        statusCallback(status("Generating...").also {
            if (stressTurn > 0) {
                it.putInt(AiServiceContract.KEY_STRESS_TURN, stressTurn)
                it.putInt(AiServiceContract.KEY_STRESS_TOTAL, stressTotal)
            }
        })
        return try {
            val result = eng.stream(prompt, imagePath, cancelRequested) { text ->
                if (!scope.isActive || cancelRequested.get()) {
                    eng.cancelProcess()
                    throw CancellationException("stream cancelled")
                }
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Generating...")
                    putString(AiServiceContract.KEY_STREAM_TEXT, text)
                    putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
                    putString(AiServiceContract.KEY_ENGINE, engineKind)
                    if (stressTurn > 0) {
                        putInt(AiServiceContract.KEY_STRESS_TURN, stressTurn)
                        putInt(AiServiceContract.KEY_STRESS_TOTAL, stressTotal)
                    }
                })
            }
            postRunBatteryTempC = readBatteryTempC()
            postRunThermalStatus = readThermalStatus()
            lastThrottled = postRunThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE

            if (result.cancelled) {
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Cancelled")
                    putString(AiServiceContract.KEY_STREAM_FINAL, "cancelled")
                    putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
                    if (stressTurn > 0) {
                        putInt(AiServiceContract.KEY_STRESS_TURN, stressTurn)
                        putInt(AiServiceContract.KEY_STRESS_TOTAL, stressTotal)
                    }
                })
                return false
            }
            if (!result.ok) {
                val err = result.error ?: "stream failed"
                broadcastError(err)
                statusCallback(Bundle().apply {
                    putString(AiServiceContract.KEY_STATUS, "Error")
                    putString(AiServiceContract.KEY_ERROR, err)
                    putString(AiServiceContract.KEY_STREAM_FINAL, "error")
                    putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
                    if (stressTurn > 0) {
                        putInt(AiServiceContract.KEY_STRESS_TURN, stressTurn)
                        putInt(AiServiceContract.KEY_STRESS_TOTAL, stressTotal)
                    }
                })
                return false
            }

            lastTtftMs = result.ttftMs
            lastDecodeMs = result.decodeMs
            lastDecodeChunks = result.chunks
            lastElapsedMs = result.elapsedMs
            lastPromptTokens = result.promptTokens
            lastGeneratedTokens = result.generatedTokens
            lastDecodeTps = if (result.decodeMs > 0 && result.generatedTokens > 0) {
                result.generatedTokens * 1000f / result.decodeMs
            } else {
                0f
            }
            // prefill_tps = prompt_tokens / ttft_s
            lastPrefillTps = if (result.ttftMs > 0 && result.promptTokens > 0) {
                result.promptTokens * 1000f / result.ttftMs
            } else {
                0f
            }

            val registerBefore = kv.snapshot()
            val rotate = kv.onTokensUsed(result.promptTokens + result.generatedTokens.coerceAtLeast(1))
            statusCallback(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Idle")
                putString(AiServiceContract.KEY_STREAM_FINAL, "done")
                putLong(AiServiceContract.KEY_TTFT_MS, lastTtftMs)
                putLong(AiServiceContract.KEY_ELAPSED_MS, lastElapsedMs)
                putLong(AiServiceContract.KEY_DECODE_MS, lastDecodeMs)
                putInt(AiServiceContract.KEY_DECODE_CHUNKS, lastDecodeChunks)
                putFloat(AiServiceContract.KEY_DECODE_TOKS_PER_SEC, lastDecodeTps)
                putFloat(AiServiceContract.KEY_PREFILL_TOKS_PER_SEC, lastPrefillTps)
                putInt(AiServiceContract.KEY_PROMPT_TOKENS, lastPromptTokens)
                putInt(AiServiceContract.KEY_GENERATED_TOKENS, lastGeneratedTokens)
                putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
                putInt(AiServiceContract.KEY_MAX_TOKENS, configuredMaxTokens)
                putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
                putString(AiServiceContract.KEY_ENGINE, engineKind)
                putFloat(AiServiceContract.KEY_BATTERY_TEMP_C_BEFORE, preRunBatteryTempC)
                putFloat(AiServiceContract.KEY_BATTERY_TEMP_C_AFTER, postRunBatteryTempC)
                putInt(AiServiceContract.KEY_THERMAL_STATUS, postRunThermalStatus)
                putBoolean(AiServiceContract.KEY_THROTTLED, lastThrottled)
                putLong(AiServiceContract.KEY_PEAK_VM_RSS_MB, peakVmRssMb.coerceAtLeast(readVmRssMb()))
                putLong(AiServiceContract.KEY_PEAK_NATIVE_HEAP_MB, peakNativeHeapMb)
                if (stressTurn > 0) {
                    putInt(AiServiceContract.KEY_STRESS_TURN, stressTurn)
                    putInt(AiServiceContract.KEY_STRESS_TOTAL, stressTotal)
                    putBoolean(AiServiceContract.KEY_STRESS_FINAL, false)
                } else {
                    putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
                }
            })
            appendBenchmarkJsonl(
                mapOf(
                    "type" to "inference",
                    "engine" to engineKind,
                    "backend" to resolvedBackendLabel,
                    "model" to (currentModelPath?.substringAfterLast('/') ?: ""),
                    "prompt_tokens" to lastPromptTokens,
                    "generated_tokens" to lastGeneratedTokens,
                    "ttft_ms" to lastTtftMs,
                    "decode_ms" to lastDecodeMs,
                    "prefill_tps" to lastPrefillTps,
                    "decode_tps" to lastDecodeTps,
                    "peak_vm_rss_mb" to peakVmRssMb,
                    "peak_native_heap_mb" to peakNativeHeapMb,
                    "battery_temp_c_before" to preRunBatteryTempC,
                    "battery_temp_c_after" to postRunBatteryTempC,
                    "thermal_status" to postRunThermalStatus,
                    "throttled" to lastThrottled
                )
            )
            if (rotate) {
                Timber.i("KV rotation threshold hit (was %d); conversation recycled", registerBefore)
                recycleConversationUnlocked()
                statusCallback(status("Context window nearing limit - session recycled"))
            }
            reportTelemetry()
            true
        } catch (ce: CancellationException) {
            if (!cancelRequested.get()) throw ce
            Timber.i("streamPrompt cancelled by user")
            statusCallback(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Cancelled")
                putString(AiServiceContract.KEY_STREAM_FINAL, "cancelled")
                putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
                if (stressTurn > 0) {
                    putInt(AiServiceContract.KEY_STRESS_TURN, stressTurn)
                    putInt(AiServiceContract.KEY_STRESS_TOTAL, stressTotal)
                }
            })
            false
        } catch (t: Throwable) {
            Timber.e(t, "streamPrompt failed")
            broadcastError(t.message ?: t.toString())
            statusCallback(Bundle().apply {
                putString(AiServiceContract.KEY_STATUS, "Error")
                putString(AiServiceContract.KEY_ERROR, t.message ?: t.toString())
                putString(AiServiceContract.KEY_STREAM_FINAL, "error")
                putBoolean(AiServiceContract.KEY_STRESS_FINAL, true)
                if (stressTurn > 0) {
                    putInt(AiServiceContract.KEY_STRESS_TURN, stressTurn)
                    putInt(AiServiceContract.KEY_STRESS_TOTAL, stressTotal)
                }
            })
            false
        }
    }

    private suspend fun recycleConversationUnlocked() {
        kv.reset()
        engine?.resetConversation()
    }

    private fun teardownUnlocked() {
        runCatching { engine?.close() }
        engine = null
        resolvedBackendLabel = "none"
        currentModelPath = null
    }

    private fun status(text: String) = Bundle().apply {
        putString(AiServiceContract.KEY_STATUS, text)
        putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
        putString(AiServiceContract.KEY_ENGINE, engineKind)
        putInt(AiServiceContract.KEY_KV_TOKENS, kv.snapshot())
        putInt(AiServiceContract.KEY_MAX_TOKENS, configuredMaxTokens)
    }

    private fun broadcastError(message: String) {
        val cb = telemetryCallback ?: return
        cb(Bundle().apply {
            putString(AiServiceContract.KEY_STATUS, "Error")
            putString(AiServiceContract.KEY_ERROR, message)
            putString(AiServiceContract.KEY_BACKEND_RESOLVED, resolvedBackendLabel)
            putString(AiServiceContract.KEY_ENGINE, engineKind)
        })
    }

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

    fun readThermalStatus(): Int = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.currentThermalStatus
    }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)

    fun readBatteryTempC(): Float = runCatching {
        // Sticky BATTERY_CHANGED (API 33+ needs explicit export flag).
        val filter = android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
        val intent = if (android.os.Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(null, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(null, filter)
        }
        val tenths = intent?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        if (tenths >= 0) return@runCatching tenths / 10f

        // Sysfs fallbacks common on Samsung / Qualcomm devices (value in 0.1°C).
        val paths = listOf(
            "/sys/class/power_supply/battery/temp",
            "/sys/class/power_supply/Battery/temp",
            "/sys/devices/virtual/thermal/thermal_zone0/temp"
        )
        for (p in paths) {
            val raw = java.io.File(p).takeIf { it.canRead() }?.readText()?.trim() ?: continue
            val v = raw.toLongOrNull() ?: continue
            // battery/temp is usually tenths °C; thermal_zone* often millidegrees.
            return@runCatching when {
                v > 1000 -> v / 1000f
                else -> v / 10f
            }
        }
        -1f
    }.getOrDefault(-1f)

    /** Append one JSON object line under filesDir/benchmarks/. */
    private fun appendBenchmarkJsonl(fields: Map<String, Any?>) {
        runCatching {
            val dir = File(context.filesDir, "benchmarks").apply { mkdirs() }
            val day = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
                .format(java.util.Date())
            val file = File(dir, "bench-$day.jsonl")
            val ts = System.currentTimeMillis()
            val sb = StringBuilder()
            sb.append("{\"ts\":").append(ts)
            fields.forEach { (k, v) ->
                sb.append(",\"").append(k).append("\":")
                when (v) {
                    null -> sb.append("null")
                    is Number, is Boolean -> sb.append(v)
                    else -> {
                        val s = v.toString()
                        // If value looks like JSON object/array, embed raw; else quote.
                        if (s.startsWith("{") || s.startsWith("[")) {
                            sb.append(s)
                        } else {
                            sb.append('"')
                                .append(s.replace("\\", "\\\\").replace("\"", "\\\""))
                                .append('"')
                        }
                    }
                }
            }
            sb.append("}\n")
            file.appendText(sb.toString())
        }.onFailure { Timber.w(it, "Failed to write benchmark JSONL") }
    }

    companion object {
        const val DEFAULT_MAX_TOKENS = 2048
    }
}
