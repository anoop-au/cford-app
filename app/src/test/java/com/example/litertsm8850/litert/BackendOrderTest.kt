package com.example.litertsm8850.litert

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class BackendOrderTest {
    @Test
    fun auto_neverTriesNpu_onNonSm8850() {
        val order = BackendOrder.labels(
            BackendOrder.Option.AUTO,
            "/data/models/Qwen3.5-0.8B_mixed48_h1024.litertlm"
        )
        assertThat(order).doesNotContain("NPU")
        assertThat(order).containsExactly("GPU", "CPU").inOrder()
    }

    @Test
    fun auto_triesNpuFirst_onSm8850Filename() {
        val order = BackendOrder.labels(
            BackendOrder.Option.AUTO,
            "/data/models/FastVLM-0.5B.sm8850.litertlm"
        )
        assertThat(order).containsExactly("NPU", "GPU", "CPU").inOrder()
    }

    @Test
    fun auto_caseInsensitiveSm8850() {
        val order = BackendOrder.labels(
            BackendOrder.Option.AUTO,
            "gemma-4-E2B-it-v3_Qualcomm_SM8850.litertlm"
        )
        assertThat(order.first()).isEqualTo("NPU")
    }

    @Test
    fun explicitGpu_neverNpu() {
        assertThat(BackendOrder.labels(BackendOrder.Option.GPU, "x.sm8850.litertlm"))
            .containsExactly("GPU", "CPU").inOrder()
    }

    @Test
    fun parse_defaultsToAuto() {
        assertThat(BackendOrder.parse(null)).isEqualTo(BackendOrder.Option.AUTO)
        assertThat(BackendOrder.parse("gpu")).isEqualTo(BackendOrder.Option.GPU)
    }
}
