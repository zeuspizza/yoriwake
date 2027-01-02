package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `yoriwakeRelated`: [QueryFunctionalTest]'s answer on the console, and the one command that runs it. */
class RelatedFunctionalTest : FunctionalTestSupport() {

    private fun sample(dir: File, vararg extra: Pair<String, String>) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName, *extra)
        committed(dir)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
    }

    private fun related(dir: File, vararg options: String): List<String> =
        runner(dir, "-q", "yoriwakeRelated", *options).build().output.lines().filter { it.startsWith("[yoriwake]") }

    /** The arguments of the one command [lines] name. */
    private fun command(lines: List<String>): List<String> =
        lines.single { it.startsWith("[yoriwake] run: ") }.removePrefix("[yoriwake] run: ./gradlew ").split(" ")

    private fun written(dir: File) = File(dir, ".gradle/yoriwake").walkTopDown().filter { it.name == "query.json" }.toList()

    @Test
    fun `it lists what the query answers against HEAD, writes nothing, and its command runs just that`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        changeBeta(dir)
        File(dir, "src/test/java/dev/sample/ZetaTest.java")
            .writeText("package dev.sample;\nclass ZetaTest { @org.junit.jupiter.api.Test void passes() {} }\n")
        git(dir, "add", ".")

        val lines = related(dir)
        // A stored entry answers as the first did.
        assertEquals(lines, related(dir))

        assertEquals("[yoriwake] :test: 1 of 2 known tests related", lines.first())
        assertEquals(listedClasses(queryAnswer(dir, "-Pyoriwake.base=HEAD")), setOf("dev.sample.BetaTest"))
        assertContains(lines[1], "[yoriwake]     dev.sample.BetaTest: 1 (")
        assertTrue(lines.any { "may run more: " in it && it.endsWith(": dev.sample.ZetaTest") }, "$lines")
        assertEquals(listOf(":test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD"), command(lines))
        assertEquals(emptyList(), written(dir))

        runner(dir, *command(lines).toTypedArray()).build()
        assertEquals(setOf("dev.sample.BetaTest", "dev.sample.ZetaTest"), ranTests(dir))
    }

    @Test
    fun `a commit no recording has seen is in the list, and a base that is given is the one compared with`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        changeBeta(dir)
        commit(dir, "never tested")

        assertTrue(related(dir).any { "dev.sample.BetaTest" in it })
        assertContains(command(related(dir, "-Pyoriwake.base=HEAD~1")), "-Pyoriwake.base='HEAD~1'")
    }

    @Test
    fun `one command runs the tasks of every project, those without the plugin too, and leaves out the one no test of which is reached`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        val plain = minimalBuild.lines().filterNot { "yoriwake" in it || "jacoco" in it }.joinToString("\n")
        fun of(name: String, vararg files: Pair<String, String>) = files.map { (path, text) -> "$name/$path" to text }.toTypedArray()
        build(
            dir, "build.gradle.kts" to "",
            *of("a", "build.gradle.kts" to minimalBuild, oneClass, oneTest), *of("b", "build.gradle.kts" to minimalBuild, secondClass, secondTest),
            *of("plain", "build.gradle.kts" to plain, oneClass, oneTest), *of("c", "build.gradle.kts" to minimalBuild, secondClass, secondTest),
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"a\", \"b\", \"c\", \"plain\")\n")
        committed(dir)
        runner(dir, "test").build()
        changeBeta(File(dir, "b"))
        File(dir, "c/build.gradle.kts").appendText("\n// edited\ntasks.test { environment(\"TOUCHED\", \"1\"); ignoreFailures = true }\n")

        val lines = related(dir)

        assertContains(lines, "[yoriwake] :a:test: 0 of 1 known tests related")
        assertTrue(lines.any { it.startsWith("[yoriwake] :c:test: every test runs: ") }, "$lines")
        assertEquals(listOf(":b:test", ":c:test", ":plain:test"), command(lines).filter { it.startsWith(":") })
        assertContains(lines, "[yoriwake] :c:test: a failing test does not fail this build")
        assertContains(lines, "[yoriwake] :plain:test: every test runs: yoriwake does not watch it")
        assertEquals(1, lines.count { it.startsWith("[yoriwake] run: ") })
        assertEquals(lines.last(), lines.single { it.startsWith("[yoriwake] run: ") })
    }

    @Test
    fun `a task left out of the build runs in full, and an included build's is named from the build that was started`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        changeBeta(dir)
        val out = related(dir, "-x", "yoriwakeRelatedTest")
        assertContains(out, "[yoriwake] :test: every test runs: this build made no answer for it")
        assertContains(command(out), ":test")

        val outer = File(root, "outer").apply { mkdirs() }
        File(outer, "settings.gradle.kts").writeText("rootProject.name = \"outer\"\nincludeBuild(\"../project\")\n")
        val lines = runner(outer, "-q", ":project:yoriwakeRelated").build().output.lines().filter { it.startsWith("[yoriwake]") }
        assertContains(command(lines), ":project:test")
    }

    @Test
    fun `a list that reaches no test names no command, and a query beside it still writes its answer`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        File(dir, "src/main/java/dev/sample/Unused.java").writeText("package dev.sample;\nclass Unused {}\n")

        val lines = runner(dir, "yoriwakeRelated", "yoriwakeQuery").build().output.lines()

        assertContains(lines, "[yoriwake] :test: 0 of 2 known tests related")
        assertContains(lines, "[yoriwake] no test to run")
        assertFalse(lines.any { it.startsWith("[yoriwake] run: ") }, "$lines")
        assertEquals(1, written(dir).size)
    }
}
