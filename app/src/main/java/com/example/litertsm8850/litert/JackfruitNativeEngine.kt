package com.example.litertsm8850.litert

import timber.log.Timber
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bigger Jackfruit native C engine (JNI).
 *
 * M1/M2 stage: hardware probe + single-kernel bench only.
 * Full model decode is intentionally not wired — prove placement before scaling.
 */
class JackfruitNativeEngine : InferenceEngine {

    override val id: String = InferenceEngine.ID_JACKFRUIT_C
    override val displayName: String = "Jackfruit C"

    private var modelPath: String? = null
    private var loaded = false
    private var resolvedLabel: String = "none"
    private var maxTokens: Int = 2048

    override fun contextTokenBounds(): IntRange = 64..32768

    override fun capabilities(): EngineCapabilities = EngineCapabilities(
        supportsStreaming = false,
        supportsMultimodal = false,
        supportsNpu = false, // never claim NPU without verified probe/placement
        supportsGpu = false,
        notes = "M1 hw_probe + M2 kernel_bench only; full decode not wired"
    )

    override suspend fun load(modelPath: String, backendLabel: String?, maxNumTokens: Int) {
        ensureNativeLoaded()
        maxTokens = maxNumTokens.coerceIn(contextTokenBounds())
        val file = File(modelPath)
        // Allow missing file for probe-only sessions when path is blank sentinel.
        if (modelPath.isNotBlank() && !file.isFile) {
            throw IllegalArgumentException("Model not found: $modelPath")
        }
        this.modelPath = modelPath.takeIf { it.isNotBlank() }
        loaded = true
        // Backend label is informational until QNN placement is proven.
        resolvedLabel = when (backendLabel?.trim()?.uppercase()) {
            "NPU" -> "JACKFRUIT_CPU" // refuse silent NPU claim
            "GPU" -> "JACKFRUIT_CPU"
            "CPU" -> "JACKFRUIT_CPU"
            else -> "JACKFRUIT_CPU"
        }
        Timber.i(
            "Jackfruit C loaded path=%s maxTokens=%d (full decode not wired)",
            this.modelPath ?: "(none)",
            maxTokens
        )
    }

    override fun resolvedBackendLabel(): String = resolvedLabel

    override suspend fun stream(
        prompt: String,
        imagePath: String?,
        cancelFlag: AtomicBoolean,
        onChunk: (String) -> Unit
    ): StreamResult {
        if (!loaded) return StreamResult(ok = false, error = "No Jackfruit engine session")
        return StreamResult(
            ok = false,
            error = "Jackfruit full model decode not wired yet — use M1 HW probe / M2 kernel bench"
        )
    }

    override suspend fun resetConversation() {
        // No KV session until full decode lands.
    }

    override fun cancelProcess() {
        // no-op at M1/M2
    }

    override fun close() {
        loaded = false
        modelPath = null
        resolvedLabel = "none"
    }

    companion object {
        @Volatile private var nativeReady = false
        private val lock = Any()

        fun ensureNativeLoaded() {
            if (nativeReady) return
            synchronized(lock) {
                if (nativeReady) return
                try {
                    System.loadLibrary("jackfruit")
                    nativeReady = true
                    Timber.i("libjackfruit.so loaded")
                } catch (t: Throwable) {
                    Timber.e(t, "Failed to load libjackfruit.so")
                    throw t
                }
            }
        }

        /** M1 — structured JSON of userspace library + ISA availability. */
        @JvmStatic
        external fun nativeHwProbe(): String

        /**
         * M2 — int8 GEMV kernel bench vs scalar reference.
         * @return JSON with correctness, latency, GOPS, rss delta fields.
         */
        @JvmStatic
        external fun nativeKernelBench(rows: Int, cols: Int, repetitions: Int, warmup: Int): String
    }
}
