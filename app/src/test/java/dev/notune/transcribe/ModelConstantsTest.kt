package dev.notune.transcribe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The in-app download checks the same model file the build bundles (app/build.gradle.kts). */
class ModelConstantsTest {

    private fun gradle(): String {
        val f = listOf(File("build.gradle.kts"), File("app/build.gradle.kts")).first { it.exists() && it.readText().contains("modelPackFiles") }
        return f.readText()
    }

    @Test
    fun recommendedModelMatchesTheBuild() {
        assertEquals("parakeet-ultra-Q4_K_M.gguf", ModelStore.RECOMMENDED_FILE)
        assertEquals(486280096L, ModelStore.RECOMMENDED_BYTES)
        assertEquals("c69b7a5f9071a7afd8a1818ef7ae542c386c4b01ed0cac380c19a99947646bf9", ModelStore.RECOMMENDED_SHA256)

        val text = gradle()
        val m = Regex("ModelFile\\(\\s*\"([^\"]+)\"\\s*,\\s*\"([0-9a-f]{64})\"\\s*\\)").find(text)
        assertNotNull("modelPackFiles entry not found", m)
        assertEquals(ModelStore.RECOMMENDED_FILE, m!!.groupValues[1])
        assertEquals(ModelStore.RECOMMENDED_SHA256, m.groupValues[2])

        val repo = Regex("val huggingFaceRepo = \"([^\"]+)\"").find(text)!!.groupValues[1]
        assertEquals("$repo/${ModelStore.RECOMMENDED_FILE}", ModelStore.RECOMMENDED_URL)
        assertTrue(ModelStore.RECOMMENDED_URL.startsWith("https://"))
    }
}
