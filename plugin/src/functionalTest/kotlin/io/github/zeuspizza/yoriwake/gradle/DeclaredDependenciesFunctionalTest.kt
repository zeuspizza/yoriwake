package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Declared dependencies: paths a test or a task depends on in ways coverage cannot see. A changed
 * path a declaration matches runs its declarers, whatever selection would otherwise have dropped.
 */
class DeclaredDependenciesFunctionalTest : FunctionalTestSupport() {

    /** BetaTest declares it depends on what is under `docker/`, which no class names. */
    private val declaringSecondTest = "src/test/java/dev/sample/BetaTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Tag;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        @Tag("yoriwake-depends-on:/docker/**")
        class BetaTest {
            @Test void passes() { assertEquals(3, new Beta().thrice(1)); }
        }
    """.trimIndent()

    private val ignoringDocker = """yoriwake { pathIgnore.add("docker/**") }"""


    private fun app(dir: File) = File(dir, "app")

    /**
     * Captures `:app`, then changes [fixture], which the build ignores: without a declaration the
     * change runs nothing, as for a file no test reads.
     */
    private fun fixtureChangedAfterCapture(
        dir: File,
        appBuild: String,
        vararg sources: Pair<String, String>,
        fixture: String = "docker/fixture.json",
    ) {
        build(
            dir, "build.gradle.kts" to "", fixture to "{\"rows\": 1}\n",
            "app/build.gradle.kts" to appBuild + System.lineSeparator() + ignoringDocker,
            *arrayOf(oneClass, oneTest, secondClass, *sources).map { (path, content) -> "app/$path" to content }
                .toTypedArray(),
        )
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(\"app\")\n")
        committed(dir)
        runner(dir, ":app:test").build()
        File(app(dir), "build/test-results").deleteRecursively()
        File(dir, fixture).writeText("{\"rows\": 2}\n")
    }

    private fun rowReason(dir: File, test: String): String {
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        return File(mapDir, AgentContract.DECISIONS_FILE).readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .single { test in it }.split("\t")[2]
    }

    @Test
    fun `a changed path no class names selects the test that declares it`(@TempDir dir: File) {
        fixtureChangedAfterCapture(dir, minimalBuild, declaringSecondTest)

        val output = runner(dir, ":app:test", "-Pyoriwake.select").build().output

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(app(dir)), output)
        assertEquals("DECLARES_CHANGED_PATH", rowReason(dir, "BetaTest"))
    }

    @Test
    fun `a test that declares a dependency runs when a file with a comma in its name changes`(@TempDir dir: File) {
        val declaringJson = declaringSecondTest.first to declaringSecondTest.second.replace("/docker/**", "/docker/*.json")
        fixtureChangedAfterCapture(dir, minimalBuild, declaringJson, fixture = "docker/users,v2.json")

        val output = runner(dir, ":app:test", "-Pyoriwake.select").build().output

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(app(dir)), output)
        assertEquals("DECLARES_CHANGED_PATH", rowReason(dir, "BetaTest"))
    }

    @Test
    fun `without the declaration, the same change runs neither test`(@TempDir dir: File) {
        fixtureChangedAfterCapture(dir, minimalBuild, secondTest)

        runner(dir, ":app:test", "-Pyoriwake.select").build()

        assertEquals(emptySet(), ranTests(app(dir)))
    }

    @Test
    fun `a path the build declares for a task runs that task in full`(@TempDir dir: File) {
        val declaring = minimalBuild + System.lineSeparator() + """yoriwake { dependsOn("test", "/docker/**") }"""
        fixtureChangedAfterCapture(dir, declaring, secondTest)

        val output = runner(dir, ":app:test", "-Pyoriwake.select").build().output

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(app(dir)), output)
        assertEquals("declared-path-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE])
        assertContains(output, "docker/fixture.json changed, which dependsOn declares")
    }

    @Test
    fun `a changed path a dependsOn entry scopes to named tests selects only those tests`(@TempDir dir: File) {
        val declaring = minimalBuild + System.lineSeparator() + """yoriwake { dependsOn("test", "/docker/**", "*.BetaTest") }"""
        fixtureChangedAfterCapture(dir, declaring, secondTest)

        val output = runner(dir, ":app:test", "-Pyoriwake.select").build().output

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(app(dir)), output)
        assertEquals("DECLARES_CHANGED_PATH", rowReason(dir, "BetaTest"))
        assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertFalse("matched NO test" in output, output)
    }

    @Test
    fun `a second edit of a path a scoped dependsOn entry matches runs its tests again`(@TempDir dir: File) {
        val declaring = minimalBuild + System.lineSeparator() + """yoriwake { dependsOn("test", "/other/**", "*.BetaTest") }"""
        fixtureChangedAfterCapture(dir, declaring, secondTest, fixture = "other/fixture.json")
        fun select() = runner(dir, ":app:test", "-Pyoriwake.select").build()
            .task(":app:test")!!.outcome

        assertEquals(org.gradle.testkit.runner.TaskOutcome.SUCCESS, select())
        File(dir, "other/fixture.json").writeText("{\"rows\": 3}\n")
        assertEquals(org.gradle.testkit.runner.TaskOutcome.SUCCESS, select())
    }

    @Test
    fun `a dependsOn entry scoped to tests matches a changed path with a comma in its name`(@TempDir dir: File) {
        val declaring = minimalBuild + System.lineSeparator() + """yoriwake { dependsOn("test", "/docker/*.json", "dev.sample.BetaTest") }"""
        fixtureChangedAfterCapture(dir, declaring, secondTest, fixture = "docker/users,v2.json")

        val output = runner(dir, ":app:test", "-Pyoriwake.select").build().output

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(app(dir)), output)
    }

    @Test
    fun `yoriwakeExplain does not run the task in full for an entry scoped to tests`(@TempDir dir: File) {
        val declaring = minimalBuild + System.lineSeparator() + """yoriwake { dependsOn("test", "/docker/**", "dev.sample.BetaTest") }"""
        fixtureChangedAfterCapture(dir, declaring, secondTest)

        val output = runner(dir, ":app:yoriwakeExplainTest").build().output

        assertFalse("would run everything" in output, output)
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        assertFalse("declared-path-changed" in File(mapDir, "explain.json").readText(), output)
    }

    @Test
    fun `a scoped test pattern that names no test is reported once, across forks`(@TempDir dir: File) {
        val declaring = minimalBuild + System.lineSeparator() +
            """tasks.test { maxParallelForks = 2 }""" + System.lineSeparator() +
            """yoriwake { dependsOn("test", "/docker/**", "dev.sample.AlphaTest", "dev.sample.BetaTest", "dev.sample.Typoo") }"""
        fixtureChangedAfterCapture(dir, declaring, secondTest)

        val output = runner(dir, ":app:test", "-Pyoriwake.select").build().output

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(app(dir)), output)
        val warnings = output.lines().filter { "matched NO test" in it && "dependsOn test pattern" in it }
        assertEquals(1, warnings.size, output)
        assertContains(warnings.single(), "'dev.sample.Typoo'")
    }

    @Test
    fun `yoriwakeExplain names a path the build declares for a task, as the run does`(@TempDir dir: File) {
        val declaring = minimalBuild + System.lineSeparator() + """yoriwake { dependsOn("test", "/docker/**") }"""
        fixtureChangedAfterCapture(dir, declaring, secondTest)

        val output = runner(dir, ":app:yoriwakeExplainTest").build().output
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

        assertContains(output, ":app:test would run everything: docker/fixture.json changed, which dependsOn declares")
        assertContains(File(mapDir, "explain.json").readText(), """"refusalKind": "declared-path-changed"""")
    }

    @Test
    fun `a declaration that matches no file is reported by the run and by explain, and selects nothing`(@TempDir dir: File) {
        val declaring = minimalBuild + System.lineSeparator() + """
            yoriwake {
                dependsOn("test", "/docker/compose.yml")
                dependsOn("test", "/docker/fixture.json")
            }
        """.trimIndent()
        // Both test classes carry a tag naming `migrations`, where the directory is `migration`.
        fun tagged(source: Pair<String, String>) =
            source.first to source.second.replace("\nclass ", "\n@org.junit.jupiter.api.Tag(\"yoriwake-depends-on:/db/migrations/**\")\nclass ")
        build(
            dir, "build.gradle.kts" to "", "docker/fixture.json" to "{}\n", "docker/compose.yaml" to "services: {}\n",
            "db/migration/V1.sql" to "select 1;\n",
            "app/build.gradle.kts" to declaring,
            *arrayOf(oneClass, tagged(oneTest), secondClass, tagged(secondTest)).map { (path, content) -> "app/$path" to content }
                .toTypedArray(),
        )
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(\"app\")\n")
        committed(dir)
        runner(dir, ":app:test").build()
        File(app(dir), "build/test-results").deleteRecursively()
        File(app(dir), "src/main/java/dev/sample/Alpha.java").writeText(
            "package dev.sample;\npublic class Alpha { public int twice(int n) { return n + n; } }\n"
        )

        val output = runner(dir, ":app:test", "-Pyoriwake.select").build().output

        // The declarations force nothing: the run still narrows to what the change reaches.
        assertContains(output, ":app:test: narrowing")
        assertContains(output, "[yoriwake] :app:test: dependsOn entry '/docker/compose.yml' matches no file")
        assertContains(output, "tag 'yoriwake-depends-on:/db/migrations/**' on dev.sample.AlphaTest (2 test classes) matches no file")
        assertEquals(2, Regex("matches no file").findAll(output).count(), output)

        val explained = runner(dir, ":app:yoriwakeExplainTest").build().output
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

        assertContains(explained, "dependsOn entry '/docker/compose.yml' matches no file")
        assertContains(explained, "(2 test classes), as of the last test run, matches no file")
        val json = File(mapDir, "explain.json").readText()
        assertContains(json, """{ "kind": "dependsOn", "glob": "/docker/compose.yml" }""")
        assertContains(json, """{ "kind": "tag", "glob": "/db/migrations/**", "testClass": "dev.sample.AlphaTest", "testClasses": 2 }""")
    }

    @Test
    fun `a declaration that matches every path fails the build naming it`(@TempDir dir: File) {
        val everything = minimalBuild + System.lineSeparator() + """yoriwake { dependsOn("test", "**") }"""
        build(dir, "build.gradle.kts" to everything, oneClass, oneTest)

        val output = runner(dir, "test").buildAndFail().output

        assertContains(output, "dependsOn holds 'test=**', which has a glob that matches every path")
    }
}
