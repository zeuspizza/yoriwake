package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.QueryInputs
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `query.json` and what feeds it. The answer's one unforgivable shape is one narrower than the run:
 * a full run read as no tests, an input dropped, or a pin tag the scan did not look for.
 */
class QueryReportTest {

    @TempDir
    lateinit var dir: File

    private fun answer(fullRun: Boolean, tests: List<QueryAnswer.Test> = emptyList(), unresolved: List<String> = emptyList(), limit: Int? = null) =
        QueryReport.Answer(
            task = ":test", pluginVersion = "1.0.0", runCommand = "./gradlew :test -Pyoriwake.select",
            fullRun = fullRun, inputs = QueryReport.Inputs(unresolved = unresolved), tests = tests, limit = limit,
        )

    @Test
    fun `a full run carries no list at all, so nothing can read it as no tests`() {
        val json = answer(fullRun = true).toJson()

        assertContains(json, "\"run\": \"everything\"")
        assertFalse("\"tests\"" in json, json)
        assertContains(json, "\"complete\": true")
    }

    @Test
    fun `a narrowed answer with nothing to add is complete`() {
        val json = answer(fullRun = false).toJson()

        assertContains(json, "\"run\": \"selected\"")
        assertContains(json, "\"tests\": []")
        assertContains(json, "\"complete\": true")
    }

    @Test
    fun `an unresolved class leaves even a full run open`() {
        val json = answer(fullRun = true, unresolved = listOf("a.Nope")).toJson()

        assertContains(json, "\"complete\": false")
        assertContains(json, "a.Nope")
    }

    @Test
    fun `a cut list says so and still counts every test`() {
        val tests = (1..3).map { QueryAnswer.Test("[engine:e]/[class:a.T]/[method:m$it()]", "a.T", Verdict.REACHES_CHANGE, "reaches-change") }

        val json = answer(fullRun = false, tests = tests, limit = 2).toJson()

        assertContains(json, "\"selected\": 3")
        assertContains(json, "\"truncated\": true")
        assertEquals(2, Regex("\"id\"").findAll(json).count())
        assertContains(json, "\"complete\": false")
    }

    @Test
    fun `classes resolve to their sources in any project, and an unknown one is named`() {
        File(dir, "lib/src/main/java/a").mkdirs()
        File(dir, "lib/src/main/java/a/Foo.java").writeText("")
        File(dir, "app/src/main/kotlin/a").mkdirs()
        File(dir, "app/src/main/kotlin/a/Bar.kt").writeText("")

        val resolved = QueryInputs.resolve(
            dir, listOf("lib/src/main/java", "app/src/main/kotlin"), listOf("README.md"),
            listOf("a.Foo\$Inner", "a.BarKt", "a.Nope"), null, ChangeDetection.Runner { null },
        )

        assertEquals(listOf("README.md", "lib/src/main/java/a/Foo.java", "app/src/main/kotlin/a/Bar.kt"), resolved.paths)
        assertEquals(listOf("a.Nope"), resolved.inputs.unresolved)
    }

    @Test
    fun `a patch adds both sides of a rename and of a plain diff`() {
        val patch = """
            diff --git a/src/Old.java b/src/New.java
            similarity index 90%
            rename from src/Old.java
            rename to src/New.java
            --- a/src/Old.java
            +++ b/src/New.java
            diff --git a/docs/a b.md b/docs/a b.md
            --- /dev/null
            +++ b/docs/a b.md
        """.trimIndent()

        assertEquals(listOf("src/Old.java", "src/New.java", "docs/a b.md"), QueryInputs.patchPaths(patch))
    }

    @Test
    fun `the tag scan finds a tag in a jar and ignores the agent's own`() {
        val jar = File(dir, "tags.jar")
        JarOutputStream(jar.outputStream()).use {
            it.putNextEntry(JarEntry("a/Base.class"))
            it.write("....yoriwake-always-run....".toByteArray())
        }
        val agent = File(dir, "agent.jar").apply { jar.copyTo(this) }

        assertEquals(listOf("yoriwake-always-run"), QueryScan.tags(listOf(jar), { false }).found)
        assertTrue(QueryScan.tags(listOf(agent), { it == agent }).found.isEmpty())
        assertNotNull(QueryScan.tags(listOf(jar), { false }, budget = 0).incomplete)
        assertNull(QueryScan.tags(listOf(jar), { false }).incomplete)
    }

    @Test
    fun `test classes leave out anonymous classes`() {
        val out = File(dir, "classes").apply { mkdirs() }
        listOf("a/FooTest.class", "a/FooTest\$1.class", "a/FooTest\$Nested.class").forEach {
            File(out, it).apply { parentFile.mkdirs() }.writeBytes(ByteArray(0))
        }

        assertEquals(listOf("a.FooTest", "a.FooTest\$Nested"), QueryScan.testClasses(listOf(out)))
    }
}
