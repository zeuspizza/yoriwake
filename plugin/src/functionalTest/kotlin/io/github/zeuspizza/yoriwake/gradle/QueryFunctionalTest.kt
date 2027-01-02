package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `yoriwakeQuery` answers which tests a selecting run would run, without running one. An answer that
 * names fewer tests than the run is the one failure an agent acting on it cannot notice, so each
 * test here holds the answer against the run itself, or against a shape that must not look narrow.
 */
class QueryFunctionalTest : FunctionalTestSupport() {

    private fun sample(dir: File, vararg extra: Pair<String, String>) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName, *extra)
        committed(dir)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
    }

    private fun query(dir: File, vararg options: String): String {
        val out = outside(dir)
        runner(dir, "yoriwakeQuery", "--output-dir=${out.absolutePath}", *options).build()
        return File(out, out.list()!!.single { it.startsWith("test-") && it.endsWith(".json") }).readText()
    }

    /** Outside the project: an untracked file in the tree is a change, and would force the next run. */
    private fun outside(dir: File): File = File(dir.parentFile, "query").apply { deleteRecursively() }

    private fun listedIds(json: String): Set<String> =
        Regex("\"id\": \"([^\"]+)\"").findAll(json).map { it.groupValues[1] }.toSet()

    private fun mapFiles(dir: File): Map<String, String> {
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        return mapDir.walkTopDown().filter(File::isFile)
            .associate { it.relativeTo(mapDir).path to it.readBytes().contentHashCode().toString() }
    }

    @Test
    fun `the answer lists what the selecting run then includes, and leaves the map as it was`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        changeBeta(dir)
        val before = mapFiles(dir)

        val json = query(dir)

        assertEquals(before, mapFiles(dir), "the query changed the map's directory")
        assertContains(json, "\"run\": \"selected\"")
        assertContains(json, "\"runCommand\": \"./gradlew :test -Pyoriwake.select\"")
        assertContains(json, "\"mutableClasses\": [\"dev.sample.Beta\"]")
        assertContains(json, "\"narrowings\": []")
        assertFalse("\"pluginVersion\": \"unknown\"" in json, "the answer names no plugin version for the MCP server to compare: $json")
        val listed = listedIds(json)
        assertTrue(listed.any { "BetaTest" in it }, json)
        assertFalse(listed.any { "AlphaTest" in it }, json)

        runner(dir, "test", "-Pyoriwake.select").build()
        val included = decisionReasons(dir).filterValues { it != "SKIPPED" && it != "LOOSENED" }
        assertEquals(included.keys, listed, "the query and the run disagree on what runs: ${decisionReasons(dir)}\n$json")
        included.forEach { (id, verdict) -> assertContains(json, "\"id\": \"$id\", \"className\": \"dev.sample.BetaTest\", \"verdict\": \"$verdict\"") }
    }

    @Test
    fun `a file asked about joins the change, and an unknown class leaves the answer open`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)

        val json = query(dir, "--file=src/main/java/dev/sample/Beta.java", "--class=dev.sample.Nope")

        assertTrue(listedIds(json).any { "BetaTest" in it }, json)
        assertContains(json, "\"unresolved\": [\"dev.sample.Nope\"]")
        assertContains(json, "\"complete\": false")
    }

    @Test
    fun `asking about one file keeps every pending change in the answer`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        // Committed and captured since the base, so only the base's diff names it, not the drift.
        // On Alpha, which AlphaTest loads first: BetaTest, run later in the same JVM, would share it.
        File(dir, "src/main/java/dev/sample/Alpha.java").writeText(
            "package dev.sample;\npublic class Alpha { public int twice(int n) { return n + n; } }\n"
        )
        commit(dir, "a change only AlphaTest reaches")
        runner(dir, "test").build()

        val json = query(dir, "--class=dev.sample.Beta", "-Pyoriwake.base=HEAD~1")

        val listed = listedIds(json)
        assertTrue(listed.any { "AlphaTest" in it } && listed.any { "BetaTest" in it }, json)
    }

    @Test
    fun `a test -Pyoriwake alwaysRun pins is in the answer and in every variant's, beside the build's own pins`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(
            dir, "build.gradle.kts" to minimalBuild + "\nyoriwake { alwaysRun.add(\"dev.sample.A0PinnedTest\") }\n",
            "src/test/java/dev/sample/A0PinnedTest.java" to
                "package dev.sample;\nclass A0PinnedTest { @org.junit.jupiter.api.Test void passes() {} }\n",
        )
        changeBeta(dir)

        val json = query(dir, "-Pyoriwake.alwaysRun=dev.sample.AlphaTest", "--variants=optimistic")

        val all = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest", "dev.sample.A0PinnedTest")
        assertEquals(all, listedClasses(json), json)
        assertEquals(all, listedClasses(json, "optimistic"), json)
        assertContains(json, "\"alwaysRunPatterns\": [\"dev.sample.A0PinnedTest\", \"dev.sample.AlphaTest\"]")
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.alwaysRun=dev.sample.AlphaTest").build()
        assertEquals(all, ranTests(dir))
    }

    @Test
    fun `a pin of the class that declares an inherited nested class is in the answer, as the run keeps its test`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        // Runs before BetaTest, so it shares no JVM window with the change. The id names the declaring class from 5.14.5 on.
        sample(
            dir, "build.gradle.kts" to minimalBuild.replace("junit-bom:5.11.4", "junit-bom:5.14.5") +
                "\nyoriwake { alwaysRun.add(\"dev.sample.A0Contract\") }\n",
            "src/test/java/dev/sample/A0Contract.java" to
                "package dev.sample;\nabstract class A0Contract { @org.junit.jupiter.api.Nested class Save { @org.junit.jupiter.api.Test void works() {} } }\n",
            "src/test/java/dev/sample/A0PgTest.java" to "package dev.sample;\nclass A0PgTest extends A0Contract {}\n",
        )
        changeBeta(dir)

        val listed = listedIds(query(dir))
        runner(dir, "test", "-Pyoriwake.select").build()

        val kept = decisionReasons(dir).filterValues { it != "SKIPPED" }
        assertEquals("ALWAYS_RUN", kept.entries.single { "A0PgTest" in it.key }.value, "$kept")
        assertEquals(kept.keys, listed)
    }

    @Test
    fun `a build script edit runs everything, and the answer has no list to read as none`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { environment(\"TOUCHED\", \"1\") }\n")

        val json = query(dir)

        assertContains(json, "\"fullRun\": true")
        assertContains(json, "\"run\": \"everything\"")
        assertContains(json, "build.gradle.kts")
        assertFalse("\"tests\"" in json, json)
    }

    @Test
    fun `in-JVM parallelism refuses as the run refuses`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { systemProperty(\"junit.jupiter.execution.parallel.enabled\", \"true\") }\n")
        commit(dir, "parallel")
        changeBeta(dir)

        val json = query(dir)

        assertContains(json, "\"refusalKind\": \"in-jvm-parallelism\"")
        assertContains(json, "\"run\": \"everything\"")
    }

    @Test
    fun `parallelism a test resource turns on refuses even on a clean build`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        File(dir, "src/test/resources").mkdirs()
        File(dir, "src/test/resources/junit-platform.properties").writeText("junit.jupiter.execution.parallel.enabled=true\n")
        commit(dir, "parallel")
        changeBeta(dir)
        // Gone until processTestResources runs, after the configuration cache stored its entry.
        File(dir, "build").deleteRecursively()

        val json = query(dir)

        assertContains(json, "\"refusalKind\": \"in-jvm-parallelism\"")
        assertContains(json, "\"run\": \"everything\"")
    }

    @Test
    fun `a file asked about before its edit is not narrowed as unchanged`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)

        val json = query(dir, "--file=src/main/java/dev/sample/Beta.java", "-Pyoriwake.narrowLineOnlyChanges")

        assertTrue(listedIds(json).any { "BetaTest" in it }, json)
        assertContains(json, "\"unedited\": [\"src/main/java/dev/sample/Beta.java\"]")
        assertContains(json, "\"complete\": false")
    }

    @Test
    fun `a new test class and a changed known one are named as what the run may add`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        File(dir, "src/test/java/dev/sample/ZetaTest.java").writeText(
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            class ZetaTest { @Test void runs() {} }
            """.trimIndent()
        )
        File(dir, "src/test/java/dev/sample/AlphaTest.java").appendText("\n// touched\n")

        val json = query(dir)

        assertContains(json, "\"notInMapClasses\": [\"dev.sample.ZetaTest\"]")
        assertContains(json, "\"changedTestClasses\": [\"dev.sample.AlphaTest\"]")
        assertContains(json, "\"complete\": false")
    }

    @Test
    fun `the project file names the build's projects and each answer`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        val out = outside(dir)

        runner(dir, "yoriwakeQuery", "--output-dir=${out.absolutePath}").build()

        val project = File(out, out.list()!!.single { it.startsWith("project-root-") }).readText()
        assertContains(project, "\"projects\": [\":\"]")
        assertTrue(Regex("\":test\": \"test-[0-9a-f]{8}\\.json\"").containsMatchIn(project), project)
    }

    @Test
    fun `a request file carries what the options carry`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)
        val out = outside(dir)
        val request = File(root, "request.properties").apply {
            writeText(
                java.util.Properties().apply {
                    setProperty("files", "src/main/java/dev/sample/Beta.java")
                    setProperty("classes", "dev.sample.Nope\ndev.sample.Gone")
                    setProperty("testTask", "test")
                    setProperty("outputDir", out.absolutePath)
                }.let { java.io.StringWriter().also { w -> it.store(w, null) }.toString() } + "#end\n"
            )
        }

        runner(dir, "yoriwakeQuery", "--request=${request.absolutePath}").build()

        val json = File(out, out.list()!!.single { it.startsWith("test-") && it.endsWith(".json") }).readText()
        assertTrue(listedIds(json).any { "BetaTest" in it }, json)
        assertContains(json, "\"unresolved\": [\"dev.sample.Nope\", \"dev.sample.Gone\"]")
    }

    @Test
    fun `a patch that cannot be read answers that every test runs`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        sample(dir)

        val json = query(dir, "--patch=${File(root, "missing.diff").absolutePath}")

        assertContains(json, "the query failed")
        assertContains(json, "\"run\": \"everything\"")
        assertFalse("\"tests\"" in json, json)
    }

    @Test
    fun `a test task without the agent answers that every test runs`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        val dropsTheAgent = minimalBuild + """

            gradle.taskGraph.whenReady {
                if (project.hasProperty("dropAgent")) {
                    tasks.withType<Test>().forEach { t -> t.classpath = t.classpath.filter { it.name != "yoriwake-agent.jar" } }
                }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to dropsTheAgent, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        committed(dir)
        runner(dir, "test").build()
        changeBeta(dir)

        val json = query(dir, "-PdropAgent")

        assertContains(json, "the agent is not on the test runtime classpath")
        assertContains(json, "\"selectable\": false")
        assertContains(json, "\"run\": \"everything\"")
    }

    @Test
    fun `the MCP setup extracts the server and prints how to start it`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)

        val output = runner(dir, "yoriwakeMcpSetup").build().output

        assertTrue(File(dir, ".gradle").walkTopDown().any { it.name == "yoriwake-mcp.jar" && it.parentFile.name == "yoriwake-mcp" }, output)
        assertContains(output, "\"args\": [\"-jar\", \"")
        assertContains(output, "\"serve\"]")
    }
}
