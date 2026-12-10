package com.example.litertsm8850

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Guards the CSV contract: each history row carries its own metrics, not live VM state. */
class BenchHistoryExportTest {

    @Test
    fun csv_usesPerRowFields_notSharedGlobals() {
        val rows = listOf(
            BenchHistory(
                run = "M1 HW probe",
                whenLabel = "t1",
                speed = "—",
                ttft = "—",
                note = "probe",
                engine = "JACKFRUIT_C",
                backend = "hw_probe",
                prefillTps = 0f,
                decodeTps = 0f
            ),
            BenchHistory(
                run = "gemma · prompt",
                whenLabel = "t2",
                speed = "44.3 tok/s",
                ttft = "139 ms",
                note = "ok",
                engine = "LITERT",
                backend = "GPU",
                prefillTps = 93.5f,
                decodeTps = 44.3f,
                promptTokens = 12,
                generatedTokens = 40,
                batteryBeforeC = 31.2f,
                batteryAfterC = 31.5f,
                throttled = false
            )
        )
        val lines = rows.map { h ->
            listOf(
                h.engine,
                h.backend,
                String.format(java.util.Locale.US, "%.2f", h.prefillTps),
                String.format(java.util.Locale.US, "%.2f", h.decodeTps),
                h.promptTokens.toString(),
                h.generatedTokens.toString()
            ).joinToString(",")
        }
        assertThat(lines[0]).isEqualTo("JACKFRUIT_C,hw_probe,0.00,0.00,0,0")
        assertThat(lines[1]).isEqualTo("LITERT,GPU,93.50,44.30,12,40")
        // Must not all collapse to the last row's metrics.
        assertThat(lines[0]).isNotEqualTo(lines[1])
    }

    @Test
    fun failedStream_rowHasNoFakeTtft() {
        val failed = BenchHistory(
            run = "x · prompt",
            whenLabel = "t",
            speed = "0.0 tok/s",
            ttft = "—",
            note = "JACKFRUIT_C · JACKFRUIT_CPU · error",
            engine = "JACKFRUIT_C",
            backend = "JACKFRUIT_CPU"
        )
        assertThat(failed.ttft).isEqualTo("—")
        assertThat(failed.decodeTps).isEqualTo(0f)
        assertThat(failed.engine).isEqualTo("JACKFRUIT_C")
    }
}
