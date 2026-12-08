package com.example.litertsm8850.litert

import java.util.concurrent.atomic.AtomicInteger

/**
 * Tracks how many tokens a conversation has accumulated so the controller
 * can rotate the session before the KV cache overflows the context window.
 */
class KvCacheSessionManager(
    private val maxTokens: Int = 2048,
    private val rotateThresholdPct: Float = 0.75f
) {
    private val usedTokens = AtomicInteger(0)

    fun onTokensUsed(count: Int): Boolean {
        val total = usedTokens.addAndGet(count)
        return total >= (maxTokens * rotateThresholdPct).toInt()
    }

    fun reset(total: Int = 0) {
        usedTokens.set(total.coerceAtLeast(0))
    }

    fun snapshot(): Int = usedTokens.get()

    val max: Int get() = maxTokens

    val rotateAt: Int get() = (maxTokens * rotateThresholdPct).toInt()
}
