package com.example.litertsm8850.litert

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dual-engine abstraction for LiteRT-LM baseline and Bigger Jackfruit native C path.
 * Orchestration (mutex, dispatcher, KV, telemetry) stays in [EngineLifecycleController].
 */
interface InferenceEngine {
    val id: String
    val displayName: String

    /** Inclusive context window bounds this engine accepts for maxNumTokens. */
    fun contextTokenBounds(): IntRange

    fun capabilities(): EngineCapabilities

    /**
     * Load weights / prepare runtime. Must run on the engine single-thread dispatcher.
     * @throws Exception on hard failure after all backend attempts (LiteRT) or native error.
     */
    suspend fun load(modelPath: String, backendLabel: String?, maxNumTokens: Int)

    fun resolvedBackendLabel(): String

    /**
     * Stream a single prompt. [onChunk] may be called multiple times with partial text.
     * Implementations must honor [cancelFlag] and stop promptly.
     */
    suspend fun stream(
        prompt: String,
        imagePath: String?,
        cancelFlag: AtomicBoolean,
        onChunk: (String) -> Unit
    ): StreamResult

    /** Close conversation/session and open a fresh one (KV reset). */
    suspend fun resetConversation()

    /** Best-effort cancel of in-flight generation. */
    fun cancelProcess()

    /** Release all native/engine resources. */
    fun close()

    companion object {
        const val ID_LITERT = "LITERT"
        const val ID_JACKFRUIT_C = "JACKFRUIT_C"
    }
}

data class EngineCapabilities(
    val supportsStreaming: Boolean,
    val supportsMultimodal: Boolean,
    val supportsNpu: Boolean,
    val supportsGpu: Boolean,
    val notes: String = ""
)

data class StreamResult(
    val ok: Boolean,
    val cancelled: Boolean = false,
    val error: String? = null,
    val chunks: Int = 0,
    val ttftMs: Long = -1L,
    val decodeMs: Long = -1L,
    val elapsedMs: Long = -1L,
    val promptTokens: Int = 0,
    val generatedTokens: Int = 0
)

/** Engine selection wire values (AiServiceContract.KEY_ENGINE). */
object EngineKind {
    const val LITERT = InferenceEngine.ID_LITERT
    const val JACKFRUIT_C = InferenceEngine.ID_JACKFRUIT_C

    fun parse(raw: String?): String {
        val v = raw?.trim()?.uppercase().orEmpty()
        return when (v) {
            JACKFRUIT_C, "JACKFRUIT", "NATIVE", "C" -> JACKFRUIT_C
            LITERT, "LITERTLM", "LITERT-LM", "" -> LITERT
            else -> LITERT
        }
    }

    fun isJackfruit(raw: String?): Boolean = parse(raw) == JACKFRUIT_C
}
