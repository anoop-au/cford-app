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
    fun installedModels_listsOnlyLitertlm() {
        val r = repo()
        File(tmp.root, "models").mkdirs()
        File(tmp.root, "models/a.litertlm").writeText("x")
        File(tmp.root, "models/b.bin").writeText("y")
        File(tmp.root, "models/c.litertlm").writeText("z")
        val names = r.installedModels().map { it.name }
        assertThat(names).containsExactly("a.litertlm", "c.litertlm").inOrder()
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
}
