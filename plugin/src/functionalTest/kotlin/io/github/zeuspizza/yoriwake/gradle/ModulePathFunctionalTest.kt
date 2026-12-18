package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A test source set that declares a module of its own runs on the module path, which Gradle infers
 * from it: its tests start, are captured, and a selecting run narrows them.
 */
class ModulePathFunctionalTest : FunctionalTestSupport() {

    private fun test(name: String, call: String, value: Int) = "src/test/java/dev/sample/test/$name.java" to """
        package dev.sample.test;
        class $name {
            @org.junit.jupiter.api.Test void passes() { org.junit.jupiter.api.Assertions.assertEquals($value, new dev.sample.$call(1)); }
        }
    """.trimIndent()

    @Test
    fun `tests on the module path are captured and a selecting run narrows them`(@TempDir dir: File) {
        build(
            dir, "build.gradle.kts" to minimalBuild, oneClass, secondClass, classOrderByName,
            "src/main/java/module-info.java" to "module dev.sample { exports dev.sample; }",
            "src/test/java/module-info.java" to "open module dev.sample.test { requires dev.sample; requires org.junit.jupiter.api; }",
            test("AlphaTest", "Alpha().twice", 2), test("BetaTest", "Beta().thrice", 3),
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")

        val captured = runner(dir, "test").build().output
        assertContains(captured, "map updated:")
        assertEquals(setOf("dev.sample.test.AlphaTest", "dev.sample.test.BetaTest"), ranTests(dir), captured)

        changeBeta(dir)
        val selecting = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(setOf("dev.sample.test.BetaTest"), ranTests(dir), selecting)
    }
}
