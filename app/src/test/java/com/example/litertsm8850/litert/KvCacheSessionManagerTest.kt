package com.example.litertsm8850.litert

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class KvCacheSessionManagerTest {
    @Test
    fun rotateAt_seventyFivePercentOfMax() {
        val kv = KvCacheSessionManager(maxTokens = 2048, rotateThresholdPct = 0.75f)
        assertThat(kv.rotateAt).isEqualTo(1536)
        assertThat(kv.onTokensUsed(1535)).isFalse()
        assertThat(kv.snapshot()).isEqualTo(1535)
        assertThat(kv.onTokensUsed(1)).isTrue()
        assertThat(kv.snapshot()).isEqualTo(1536)
    }

    @Test
    fun reset_clearsUsage() {
        val kv = KvCacheSessionManager(4096, 0.75f)
        kv.onTokensUsed(3000)
        kv.reset()
        assertThat(kv.snapshot()).isEqualTo(0)
        assertThat(kv.onTokensUsed(100)).isFalse()
        assertThat(kv.snapshot()).isEqualTo(100)
    }

    @Test
    fun defaultMax_is2048() {
        val kv = KvCacheSessionManager()
        assertThat(kv.max).isEqualTo(2048)
    }
}
