package com.example.litertsm8850.litert

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Documents the stress-loop abort contract that runStressTest relies on:
 * streamPromptUnlocked returns false → loop breaks and does not fire remaining turns.
 */
class StressLoopContractTest {

    @Test
    fun abortOnFirstFailure_skipsRemainingTurns() {
        val results = mutableListOf<Int>()
        val outcomes = listOf(true, false, true) // turn 2 fails
        var aborted = false
        for (i in outcomes.indices) {
            val ok = outcomes[i]
            if (ok) results += i + 1 else {
                aborted = true
                break
            }
        }
        assertThat(aborted).isTrue()
        assertThat(results).containsExactly(1)
    }

    @Test
    fun allSuccess_noAbort() {
        val outcomes = listOf(true, true, true)
        var aborted = false
        var completed = 0
        for (ok in outcomes) {
            if (!ok) {
                aborted = true
                break
            }
            completed++
        }
        assertThat(aborted).isFalse()
        assertThat(completed).isEqualTo(3)
    }

    @Test
    fun cancelRequested_breaksBeforeNextTurn() {
        var cancel = false
        val ran = mutableListOf<Int>()
        for (i in 0 until 5) {
            if (cancel) break
            ran += i
            if (i == 1) cancel = true // simulate cancel after turn 2 started
        }
        // After cancel flag, next iteration breaks — ran has 0,1 only if we check at top.
        // With check at top of next loop: ran = 0,1 and then break before 2.
        val ranTopCheck = mutableListOf<Int>()
        cancel = false
        for (i in 0 until 5) {
            if (cancel) break
            ranTopCheck += i
            if (i == 1) cancel = true
        }
        assertThat(ranTopCheck).containsExactly(0, 1)
    }
}
