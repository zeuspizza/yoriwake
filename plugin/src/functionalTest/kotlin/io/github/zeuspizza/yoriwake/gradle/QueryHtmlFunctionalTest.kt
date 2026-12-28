package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `yoriwakeQuery --html`: the page a person opens, held against the answer an agent reads. */
class QueryHtmlFunctionalTest : FunctionalTestSupport() {

    private val twoTasks = minimalBuild + """

        tasks.register<Test>("integrationTest") {
            testClassesDirs = sourceSets.test.get().output.classesDirs
            classpath = sourceSets.test.get().runtimeClasspath
            useJUnitPlatform()
        }
    """.trimIndent()

    private fun sample(dir: File, build: String = minimalBuild, vararg extra: Pair<String, String>) {
        build(dir, "build.gradle.kts" to build, oneClass, oneTest, secondClass, secondTest, classOrderByName, *extra)
        committed(dir)
        runner(dir, "test").build()
    }

    private fun page(dir: File, vararg options: String): String {
        val output = runner(dir, "yoriwakeQuery", "--html", *options).build().output
        assertContains(output, "[yoriwake] :: the answers as a page: file:")
        return pageFile(dir).readText()
    }

    private fun pageFile(dir: File) = File(dir, "build/reports/yoriwake/query/index.html")

    /** The file for each path of the map's directory but the query's own, by its bytes. */
    private fun mapFiles(dir: File): Map<String, Int> {
        val home = File(dir, ".gradle/yoriwake")
        return home.walkTopDown().filter { it.isFile && it.name != "query.json" }.associate { it.relativeTo(home).path to it.readBytes().contentHashCode() }
    }

    private fun head(dir: File): String =
        ProcessBuilder("git", "rev-parse", "HEAD").directory(dir).start().let { it.inputStream.bufferedReader().readText().trim() }

    /** The section of [task], from its name to the end of it. */
    private fun section(html: String, task: String) =
        html.split("<section ").drop(1).single { "<p class=\"task\"><code>$task</code></p>" in it }.substringBefore("</section>")

    @Test
    fun `a narrowed run's page names the changed class, its tests and the commits, and leaves the map as it was`(@TempDir dir: File) {
        sample(dir)
        changeBeta(dir)
        val before = mapFiles(dir)

        val html = page(dir)

        assertEquals(before, mapFiles(dir), "the page changed the map's directory")
        val section = section(html, ":test")
        assertContains(section, "Narrowed: 1 of 2 known tests")
        assertContains(section, "<code>dev.sample.Beta</code><br><small>src/main/java/dev/sample/Beta.java</small>")
        assertContains(section, "<code>reached</code>")
        assertContains(section, "[class:dev.sample.BetaTest]")
        assertFalse("AlphaTest" in html, html)
        assertContains(section, "<dt>Map recorded at</dt><dd><code>${head(dir)}</code>")
        assertContains(html, "<code>HEAD</code> at <code>${head(dir)}</code>")
    }

    @Test
    fun `a full run's page lists no test and names the file that forces, and one task's answer is not another's`(@TempDir dir: File) {
        sample(dir, twoTasks, "src/main/resources/app.properties" to "a=1\n")
        changeBeta(dir)
        File(dir, "src/main/resources/app.properties").writeText("a=2\n")

        val html = page(dir)

        val section = section(html, ":test")
        assertContains(section, "Full run: every test runs")
        assertContains(section, "Changed files coverage cannot see: 1</h3>\n<ul><li><code>src/main/resources/app.properties</code>")
        assertContains(section, "<code>dev.sample.Beta</code>")
        assertContains(section, "<code>runs-everything</code>")
        assertFalse("Selected tests" in html, html)
        // Never recorded, so it has no map to narrow by.
        assertContains(section(html, ":integrationTest"), "Full run: every test runs")
    }

    @Test
    fun `a class that forces the full run is named as its reason, and a base by name with its commit`(@TempDir dir: File) {
        fun limits(value: Int) = "package dev.sample;\npublic class Limits { public static final int MOST = $value; }\n"
        sample(dir, minimalBuild, "src/main/java/dev/sample/Limits.java" to limits(1))
        File(dir, "src/main/java/dev/sample/Limits.java").writeText(limits(2))

        val section = section(page(dir, "-Pyoriwake.base=HEAD"), ":test")

        assertContains(section, "Full run: every test runs")
        assertContains(section, "<code>runs-everything</code>: every test runs; this class is a reason, as ")
        assertContains(section, head(dir))
    }

    @Test
    fun `a class whose lines alone moved says so, a test class too`(@TempDir dir: File) {
        sample(dir)
        listOf("main/java/dev/sample/Beta.java", "test/java/dev/sample/BetaTest.java").forEach { name ->
            File(dir, "src/$name").let { it.writeText("// a line above\n" + it.readText()) }
        }

        val section = section(page(dir, "-Pyoriwake.narrowLineOnlyChanges", "--variants=default"), ":test")

        assertContains(section, "BetaTest.java</small></td><td><code>line-only</code>")
        assertContains(section, "Beta.java</small></td><td><code>line-only</code>")
        assertFalse("own-test-class" in section, section)
        assertContains(section, "are decided in <code>query.json</code> alone")
    }

    @Test
    fun `an inline function's file says that its callers stand in for it`(@TempDir dir: File) {
        multiplatform(dir)
        runner(dir, "jvmTest").build()
        File(dir, "src/commonMain/kotlin/dev/common/Inlines.kt").writeText("package dev.common\ninline fun quad(n: Int) = n + n + n + n")

        val html = page(dir)

        val section = section(html, ":jvmTest")
        assertContains(section, "src/commonMain/kotlin/dev/common/Inlines.kt</small></td><td><code>inlined</code>")
        assertContains(section, "<code>dev.jvm.JvmOnly</code><br><small>not edited itself: its compiled code changed</small></td><td><code>reached</code>")
        assertContains(section, "B3QuadTest")
        assertContains(html, "starts no JVM tests, so yoriwake has no part in it")
    }

    @Test
    fun `a test task yoriwake does not watch is named on the page`(@TempDir dir: File) {
        sample(dir, minimalBuild + "\ngradle.projectsEvaluated { tasks.register<Test>(\"late\") {} }\n")

        assertContains(page(dir), "<code>:late</code> not watched by yoriwake: every test runs")
    }

    @Test
    fun `a build edit the run refuses over is the reason, and no class is counted`(@TempDir dir: File) {
        sample(dir)
        changeBeta(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { environment(\"TOUCHED\", \"1\") }\n")

        val section = section(page(dir), ":test")

        assertContains(section, "Full run: every test runs")
        assertContains(section, "<dt>Why</dt><dd>build.gradle.kts changed")
        assertContains(section, "Not worked out")
        assertFalse("Selected tests" in section, section)
    }

    @Test
    fun `a declined task, one left out of the build and one not asked about are each on the page`(@TempDir dir: File) {
        val declining = twoTasks + "\nif (hasProperty(\"dropAgent\")) gradle.taskGraph.whenReady { tasks.withType<Test>().forEach { t -> t.classpath = t.classpath.filter { it.name != \"yoriwake-agent.jar\" } } }\n"
        sample(dir, declining)
        changeBeta(dir)

        val declined = section(page(dir, "-PdropAgent"), ":test")
        assertContains(declined, "Declined: every test runs")
        assertContains(declined, "the agent is not on the test runtime classpath")

        val excluded = section(page(dir, "-x", "yoriwakeQueryTest"), ":test")
        assertContains(excluded, "Not answered: take it that every test runs")

        val html = page(dir, "--test-task=test")
        assertContains(section(html, ":test"), "Narrowed: ")
        assertContains(html, "<code>:integrationTest</code> not asked about")
    }

    @Test
    fun `without the option no page is written, and with a directory it is written there alone`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        changeBeta(dir)
        val out = File(root, "query")

        runner(dir, "yoriwakeQuery", "--output-dir=${out.absolutePath}").build()
        assertTrue(out.list()!!.none { it.endsWith(".html") }, out.list()!!.joinToString())
        assertFalse(pageFile(dir).exists())
        val plain = out.listFiles()!!.associate { it.name to it.readText() }

        val stored = runner(dir, "yoriwakeQuery", "--html", "--output-dir=${out.absolutePath}")
        stored.build()
        assertContains(out.listFiles()!!.single { it.name.startsWith("project-") && it.name.endsWith(".html") }.readText(), "Narrowed: 1 of 2 known tests")
        assertEquals(plain, out.listFiles()!!.filterNot { it.name.endsWith(".html") }.associate { it.name to it.readText() }, "the page changed an answer")
        assertFalse(pageFile(dir).exists())

        assertContains(stored.build().output, "Reusing configuration cache")
    }

    @Test
    fun `a class no test ran, a changed test class and a file asked about each say so`(@TempDir dir: File) {
        sample(dir, minimalBuild, "src/main/java/dev/sample/Lonely.java" to "package dev.sample;\npublic class Lonely { public int one() { return 1; } }\n")
        File(dir, "src/main/java/dev/sample/Lonely.java").writeText("package dev.sample;\npublic class Lonely { public int one() { return 2 - 1; } }\n")
        val untested = section(page(dir), ":test")
        assertContains(untested, "Narrowed: 0 of 2 known tests")
        assertContains(untested, "<code>untested</code>")

        File(dir, "src/test/java/dev/sample/BetaTest.java").appendText("\n// touched\n")
        val own = section(page(dir, "--file=src/main/java/dev/sample/Alpha.java"), ":test")
        assertContains(own, "<code>dev.sample.BetaTest</code><br><small>src/test/java/dev/sample/BetaTest.java</small></td><td><code>own-test-class</code>")
        assertContains(own, "Asked about, beside the pending change")
        assertContains(own, "Not edited yet, so judged on the bytes they have now")
    }
}
