package com.example.litertsm8850.data

import android.content.ContentResolver
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Minimal stub ContentResolver — never invoked by listing/delete helpers under test. */
private class StubContentResolver : ContentResolver(null)

class ModelRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun repo(): ModelRepository = ModelRepository(StubContentResolver(), tmp.root)

    @Test
    fun installedModels_listsLitertlmGgufAndBin() {
        val r = repo()
        File(tmp.root, "models").mkdirs()
        File(tmp.root, "models/a.litertlm").writeText("x")
        File(tmp.root, "models/b.bin").writeText("y")
        File(tmp.root, "models/c.gguf").writeText("z")
        File(tmp.root, "models/skip.txt").writeText("nope")
        // .part must never appear as an installed model
        File(tmp.root, "models/d.litertlm.part").writeText("partial")
        val names = r.installedModels().map { it.name }
        assertThat(names).containsExactly("a.litertlm", "b.bin", "c.gguf").inOrder()
    }

    @Test
    fun isModelFileName_recognizesFormats() {
        assertThat(ModelRepository.isModelFileName("m.litertlm")).isTrue()
        assertThat(ModelRepository.isModelFileName("m.gguf")).isTrue()
        assertThat(ModelRepository.isModelFileName("m.bin")).isTrue()
        assertThat(ModelRepository.isModelFileName("m.ctx")).isTrue()
        assertThat(ModelRepository.isModelFileName("m.litertlm.part")).isFalse()
        assertThat(ModelRepository.isModelFileName("notes.txt")).isFalse()
    }

    @Test
    fun delete_removesFileAndPart() {
        val r = repo()
        val models = File(tmp.root, "models").apply { mkdirs() }
        val f = File(models, "x.litertlm").apply { writeText("model") }
        File(models, "x.litertlm.part").writeText("partial")
        assertThat(r.delete(f)).isTrue()
        assertThat(f.exists()).isFalse()
        assertThat(File(models, "x.litertlm.part").exists()).isFalse()
    }

    @Test
    fun resolveModelPath_underModelsDir() {
        val r = repo()
        val p = r.resolveModelPath("foo.litertlm")
        assertThat(p.parentFile!!.name).isEqualTo("models")
        assertThat(p.name).isEqualTo("foo.litertlm")
    }

    @Test
    fun partialFile_namedWithPartSuffix() {
        val r = repo()
        val p = r.partialFile("gemma.litertlm")
        assertThat(p.name).isEqualTo("gemma.litertlm.part")
        assertThat(p.parentFile!!.name).isEqualTo("models")
    }

    @Test
    fun deletePartial_removesOnlyPart() {
        val r = repo()
        val models = File(tmp.root, "models").apply { mkdirs() }
        val full = File(models, "x.litertlm").apply { writeText("full") }
        val part = File(models, "x.litertlm.part").apply { writeText("partial") }
        assertThat(r.deletePartial("x.litertlm")).isTrue()
        assertThat(part.exists()).isFalse()
        assertThat(full.exists()).isTrue()
    }
}
