package com.example.litertsm8850.litert

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Pure helpers for prefill/decode telemetry used by exportBenchCsv / JSONL.
 * Mirrors EngineLifecycleController formulas without Android/JNI.
 */
object BenchMetrics {
    fun prefillTps(promptTokens: Int, ttftMs: Long): Float {
        if (ttftMs <= 0 || promptTokens <= 0) return 0f
        return promptTokens * 1000f / ttftMs
    }

    fun decodeTps(generatedTokens: Int, decodeMs: Long): Float {
        if (decodeMs <= 0 || generatedTokens <= 0) return 0f
        return generatedTokens * 1000f / decodeMs
    }

    fun throttled(thermalStatus: Int, moderate: Int = 2 /* THERMAL_STATUS_MODERATE */): Boolean =
        thermalStatus >= moderate

    fun clampContext(requested: Int, bounds: IntRange): Int =
        requested.coerceIn(bounds.first, bounds.last)
}

class BenchMetricsTest {
    @Test
    fun prefillTps_promptOverTtft() {
        // 128 tokens in 64 ms → 2000 tok/s
        assertThat(BenchMetrics.prefillTps(128, 64)).isWithin(0.01f).of(2000f)
    }

    @Test
    fun prefillTps_zeroOnBadInputs() {
        assertThat(BenchMetrics.prefillTps(0, 64)).isEqualTo(0f)
        assertThat(BenchMetrics.prefillTps(128, 0)).isEqualTo(0f)
        assertThat(BenchMetrics.prefillTps(128, -1)).isEqualTo(0f)
    }

    @Test
    fun decodeTps_generatedOverDecodeWindow() {
        assertThat(BenchMetrics.decodeTps(50, 1000)).isWithin(0.01f).of(50f)
    }

    @Test
    fun throttled_atModerateOrAbove() {
        assertThat(BenchMetrics.throttled(1)).isFalse()
        assertThat(BenchMetrics.throttled(2)).isTrue()
        assertThat(BenchMetrics.throttled(3)).isTrue()
    }

    @Test
    fun contextClamp_litertVsJackfruitBounds() {
        val litert = 512..8192
        val jackfruit = 64..32768
        assertThat(BenchMetrics.clampContext(100, litert)).isEqualTo(512)
        assertThat(BenchMetrics.clampContext(100, jackfruit)).isEqualTo(100)
        assertThat(BenchMetrics.clampContext(20000, litert)).isEqualTo(8192)
        assertThat(BenchMetrics.clampContext(20000, jackfruit)).isEqualTo(20000)
    }
}
