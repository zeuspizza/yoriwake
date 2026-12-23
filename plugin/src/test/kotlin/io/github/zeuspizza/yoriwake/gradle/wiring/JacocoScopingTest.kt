package io.github.zeuspizza.yoriwake.gradle.wiring

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

class JacocoScopingTest {

    private fun source(root: File, dir: String, name: String): File = File(root, dir).also {
        it.mkdirs()
        File(it, "Thing.java").writeText("package $name;\nclass Thing { }\n")
    }

    @Test
    fun `sources in a build directory leave the configured scope alone, others stay in it`(@TempDir root: File) {
        val own = source(root, "src/main/java", "com.acme")
        val generated = source(root, "build/gen", "org.gen")
        val beside = source(root, "build-tools/java", "org.tools")
        val dirs = listOf(own, generated, beside)
        val build = listOf(File(root, "build"))

        assertEquals(setOf("com.acme", "org.tools"), JacocoScoping.deriveRoots(dirs, dirs.toSet(), build))
        // A module whose compiled classes nothing adds later, such as an Android one.
        assertEquals(setOf("com.acme", "org.gen", "org.tools"), JacocoScoping.deriveRoots(dirs, emptySet(), build))
    }

    @Test
    fun `a build whose only sources are generated keeps them in its scope`(@TempDir root: File) {
        val generated = source(root, "build/gen", "org.gen")

        assertEquals(
            setOf("org.gen"),
            JacocoScoping.deriveRoots(listOf(File(root, "src/main/java"), generated), setOf(generated), listOf(File(root, "build"))),
        )
    }
}
