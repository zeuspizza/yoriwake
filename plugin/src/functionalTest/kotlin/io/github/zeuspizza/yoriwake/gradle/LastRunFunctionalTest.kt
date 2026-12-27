package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.report.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** `raw/last-run.json` on Gradle: what a run with failing tests leaves for a tool to read. */
class LastRunFunctionalTest : FunctionalTestSupport() {

    private val alphaTest = "[engine:junit-jupiter]/[class:dev.sample.AlphaTest]"
    private val betaTest = "[engine:junit-jupiter]/[class:dev.sample.BetaTest]"
    private val alphaFile = "src/main/java/dev/sample/Alpha.java"

    /** Armed by a file under `build/script`, which is no input of the task and no change of the project. */
    private val script = "src/test/java/dev/sample/Script.java" to """
        package dev.sample;
        import java.nio.file.Files;
        import java.nio.file.Path;
        final class Script {
            private Script() {}
            static boolean on(String name) { return Files.isRegularFile(Path.of(System.getProperty("script.dir"), name)); }
            static boolean once(String name) throws Exception { return Files.deleteIfExists(Path.of(System.getProperty("script.dir"), name)); }
        }
    """.trimIndent()

    private val alphaTests = "src/test/java/dev/sample/AlphaTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.*;
        import org.junit.jupiter.params.ParameterizedTest;
        import org.junit.jupiter.params.provider.ValueSource;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        @TestMethodOrder(MethodOrderer.MethodName.class)
        class AlphaTest {
            @BeforeAll static void setUp() { if (Script.on("setup")) throw new IllegalStateException("password hunter2"); }
            @Test void aDoubles() { assertEquals(2, new Alpha().twice(1), "password hunter2"); }
            @ParameterizedTest @ValueSource(ints = {5, 6}) void each(int n) { assertEquals(2 * n, new Alpha().twice(n)); }
            @Test void other() {
                assertEquals(3, new Beta().thrice(1));
                if (Script.on("halt")) Runtime.getRuntime().halt(1);
                if (Script.on("other")) throw new IllegalStateException("password hunter2");
            }
        }
    """.trimIndent()

    private val betaTests = "src/test/java/dev/sample/BetaTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class BetaTest {
            @Test void thrice() throws Exception {
                assertEquals(3, new Beta().thrice(1));
                if (Script.once("once")) throw new IllegalStateException("only the first time");
            }
        }
    """.trimIndent()

    private val scripted = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        tasks.test {
            useJUnitPlatform()
            systemProperty("script.dir", layout.buildDirectory.dir("script").get().asFile.absolutePath)
        }
        """.trimIndent(),
    )

    private fun recorded(dir: File, buildScript: String = scripted) {
        build(dir, "build.gradle.kts" to buildScript, oneClass, secondClass, script, alphaTests, betaTests, classOrderByName)
        committed(dir)
        runner(dir, "test").build()
    }

    private fun arm(dir: File, vararg names: String) {
        val scripts = File(dir, "build/script")
        scripts.deleteRecursively()
        scripts.mkdirs()
        names.forEach { File(scripts, it).writeText("") }
    }

    private fun alphaReturns(dir: File, body: String) =
        File(dir, alphaFile).writeText("package dev.sample;\npublic class Alpha { public int twice(int n) { return $body; } }\n")

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    private fun file(dir: File) = File(mapDir(dir), "raw/last-run.json")

    @Suppress("UNCHECKED_CAST")
    private fun lastRun(dir: File) = Json.parse(file(dir).readText()) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.failures() = get("failures") as List<Map<String, Any?>>

    private fun Map<String, Any?>.failure(id: String) = failures().single { it["id"] == id }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.incomplete() = (get("incomplete") as List<Map<String, Any?>>).map { it["kind"] }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.count(name: String) = (get("counts") as Map<String, Double>).getValue(name).toInt()

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.classes(field: String) = (get(field) as List<Map<String, String?>>).map { it["name"] to it["file"] }

    private val select = arrayOf("-Pyoriwake.select", "-Pyoriwake.base=HEAD")

    @Test
    fun `a selecting run links each failure, and the recording runs after it say how each ended before`(@TempDir dir: File) {
        recorded(dir)
        arm(dir, "other")
        alphaReturns(dir, "n == 5 ? 10 : 7")

        runner(dir, "test", *select).buildAndFail()

        val run = lastRun(dir)
        assertEquals(listOf(":test", "select", true, true, true), listOf("task", "kind", "map", "changeSet", "complete").map(run::get), run.toString())
        assertEquals(
            listOf("$alphaTest/[method:aDoubles()]", "$alphaTest/[method:other()]", "$alphaTest/[test-template:each(int)]/[test-template-invocation:#2]"),
            run.failures().map { it["id"] },
        )
        val doubles = run.failure("$alphaTest/[method:aDoubles()]")
        assertEquals(listOf("coverage", null, "SUCCESSFUL", true, "org.opentest4j.AssertionFailedError"), listOf("link", "linkUnjudged", "outcomeAtCapture", "inMap", "throwable").map(doubles::get))
        assertEquals(listOf("dev.sample.Alpha" to alphaFile), doubles.classes("changedClasses"))
        val other = run.failure("$alphaTest/[method:other()]")
        assertEquals(listOf("class", emptyList<Any>()), listOf("link", "changedClasses").map(other::get))
        assertEquals(listOf("dev.sample.Alpha" to alphaFile), other.classes("classChangedClasses"))
        // As the test JVM itself recorded them.
        val reached = File(mapDir(dir), "decisions.tsv").readLines().filter { it.startsWith("#>") }
            .associate { line -> Tsv.split(line.removePrefix("#>")).let { it[0] to it[1].split(',') } }
        assertEquals<List<String?>?>(reached["$alphaTest/[method:aDoubles()]"], doubles.classes("changedClasses").map { it.first })
        assertFalse("hunter" in file(dir).readText())
        val journals = File(mapDir(dir), "raw/outcomes").listFiles()!!.filter { it.name.endsWith(AgentContract.JOURNAL_SUFFIX) }
        assertTrue(journals.isNotEmpty())
        journals.forEach { assertFalse("hunter" in it.readText(), it.name) }

        // The same daemon, which still has the selecting run's change set.
        assertTrue(changeSetFile(mapDir(dir)).isFile)
        runner(dir, "test").buildAndFail()
        val first = lastRun(dir)
        assertEquals(listOf("record", false), listOf("kind", "changeSet").map(first::get))
        assertEquals(setOf("no-change-set" to "SUCCESSFUL"), first.failures().map { it["link"] to it["outcomeAtCapture"] }.toSet())
        runner(dir, "test").buildAndFail()
        val second = lastRun(dir)
        assertEquals(setOf<Any?>("FAILED"), second.failures().map { it["outcomeAtCapture"] }.toSet())
        assertNotEquals(first["mapDigest"], second["mapDigest"])
    }

    @Suppress("UNCHECKED_CAST")
    private fun status(dir: File) = lastRun(dir)["status"] as Map<String, Any?>

    @Test
    fun `a run says what kind it was and what it left out, and only a safe one passes`(@TempDir dir: File) {
        recorded(dir)
        assertEquals(listOf("full-run", true), listOf("kind", "taskPassed").map(status(dir)::get), status(dir).toString())

        // Alpha still doubles, so its tests run and pass.
        alphaReturns(dir, "n + n")
        val safe = runner(dir, "test", *select).build()
        val rows = File(mapDir(dir), "decisions.tsv").readLines()
        assertEquals(listOf("safe-selection", true), listOf("kind", "taskPassed").map(status(dir)::get), status(dir).toString())
        @Suppress("UNCHECKED_CAST")
        val notRun = status(dir)["notRun"] as Map<String, Any?>
        assertEquals(listOf<Any?>(rows.count { "\texcluded\t" in it }.toDouble(), 0.0), listOf("count", "notExecuted").map(notRun::get), status(dir).toString())
        assertContains(safe.output, "tests discovered:")
        assertFalse("Safe selection" in safe.output, "the tally says it")

        val optimistic = runner(dir, "test", *select, "-Pyoriwake.mode=optimistic", "--rerun").build()
        assertEquals(listOf("bypass", "optimistic", false), listOf("kind", "bypass", "taskPassed").map(status(dir)::get), status(dir).toString())
        assertContains(optimistic.output, "[yoriwake] :test: BYPASS (optimistic):")

        val named = runner(dir, "test", *select, "--tests", "*BetaTest").build()
        assertEquals(listOf("filtered", "--tests [*BetaTest]", false), listOf("kind", "filter", "taskPassed").map(status(dir)::get), status(dir).toString())
        assertContains(named.output, "This does not verify the change.")

        val recording = runner(dir, "test", "--tests", "*BetaTest", "--rerun").build()
        assertEquals("filtered", status(dir)["kind"])
        assertFalse("Filtered run" in recording.output, "nobody asked for less than what they named")

        // Named first by what keeps the map undated, `--fail-fast`, which leaves nothing out by itself.
        runner(dir, "test", "--fail-fast", "--rerun").build()
        assertEquals(listOf("full-run", true), listOf("kind", "taskPassed").map(status(dir)::get), status(dir).toString())
        runner(dir, "test", "--fail-fast", "--tests", "*BetaTest", "--rerun").build()
        assertEquals("filtered", status(dir)["kind"])

        runner(dir, "test", "--test-dry-run", "--rerun").build()
        assertEquals(listOf("filtered", false), listOf("kind", "taskPassed").map(status(dir)::get), status(dir).toString())

        // JUnit's own switch, which Gradle does not know of.
        File(dir, "build.gradle.kts").appendText("\ntasks.test { systemProperty(\"junit.platform.execution.dryRun.enabled\", \"true\") }\n")
        runner(dir, "test").build()
        assertEquals(listOf("filtered", false), listOf("kind", "taskPassed").map(status(dir)::get), status(dir).toString())
    }

    /** The task as its build defines it, though a test is left out on every run. */
    @Test
    fun `a filter the build script sets makes no filtered run, and failures the build ignores no passed one`(@TempDir dir: File) {
        recorded(dir, scripted.replace("useJUnitPlatform()", "useJUnitPlatform()\n    filter { excludeTestsMatching(\"*BetaTest\") }\n    ignoreFailures = true"))
        assertEquals(listOf("full-run", true), listOf("kind", "taskPassed").map(status(dir)::get), status(dir).toString())

        alphaReturns(dir, "7")
        runner(dir, "test", *select).build()
        assertEquals(listOf("safe-selection", false), listOf("kind", "taskPassed").map(status(dir)::get), status(dir).toString())
    }

    @Test
    fun `a class whose set-up fails is one container, linked by what its tests ran`(@TempDir dir: File) {
        recorded(dir)
        arm(dir, "setup")
        alphaReturns(dir, "n + n")
        File(dir, "notes.yml").writeText("a: 1\n")

        runner(dir, "test", *select).buildAndFail()

        val run = lastRun(dir)
        val failure = run.failures().single()
        assertEquals(listOf(alphaTest, "container", true, "coverage", "SUCCESSFUL"), listOf("id", "type", "inMap", "link", "outcomeAtCapture").map(failure::get))
        assertEquals(true, run["complete"], run["incomplete"].toString())
        assertEquals(listOf("notes.yml"), run["alsoChangedUnlinked"])

        // A selecting run that is refused as it starts leaves no change set, nor takes the last one's.
        runner(dir, "test", *select, "--tests", "dev.sample.AlphaTest").buildAndFail()
        assertEquals(listOf(false, "no-change-set"), listOf(lastRun(dir)["changeSet"], lastRun(dir).failures().single()["link"]))
        runner(dir, "test", "-Pyoriwake.observe", "-Pyoriwake.base=HEAD").buildAndFail()
        assertEquals(listOf("observe", true, alphaTest), listOf(lastRun(dir)["kind"], lastRun(dir)["changeSet"], lastRun(dir).failures().single()["id"]))
    }

    @Test
    fun `the test that halts its JVM is listed as not finished, and a run that stops early lists what stopped it`(@TempDir dir: File) {
        recorded(dir)
        arm(dir, "halt")
        alphaReturns(dir, "n + n")

        runner(dir, "test", *select).buildAndFail()

        val halted = lastRun(dir)
        assertEquals(listOf("jvm-did-not-finish"), halted.incomplete())
        val failure = halted.failures().single()
        assertEquals(listOf("$alphaTest/[method:other()]", "DID_NOT_FINISH", null, "class"), listOf("id", "outcome", "throwable", "link").map(failure::get))

        arm(dir, "other")
        runner(dir, "test", "--fail-fast").buildAndFail()
        val stopped = lastRun(dir)
        assertEquals(listOf("stopped-early"), stopped.incomplete())
        assertEquals(listOf("$alphaTest/[method:other()]"), stopped.failures().map { it["id"] })
    }

    /** Fails, and leaves the next JVM an option it does not know: it ends before any agent starts in it. */
    private fun lastJvm(name: String) = "src/test/java/dev/sample/$name.java" to """
        package dev.sample;
        import java.nio.file.Files;
        import java.nio.file.Path;
        class $name {
            @org.junit.jupiter.api.Test void fails() throws Exception {
                Files.writeString(Path.of(System.getProperty("vm.options")), "-XX:NoSuchOption=1\n");
                throw new IllegalStateException("a failure of its own");
            }
        }
    """.trimIndent()

    @Test
    fun `a test JVM that dies before the agent starts leaves no list complete, beside a failure of another`(@TempDir dir: File) {
        val options = File(dir, "build/vm.options")
        val script = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            """
            tasks.test {
                useJUnitPlatform()
                forkEvery = 1
                systemProperty("vm.options", "${options.invariantSeparatorsPath}")
                jvmArgs("-XX:VMOptionsFile=${options.invariantSeparatorsPath}")
            }
            """.trimIndent(),
        )
        build(dir, "build.gradle.kts" to script, oneClass, lastJvm("FirstTest"), lastJvm("SecondTest"))
        committed(dir)

        // Stored, then reused.
        repeat(2) {
            options.apply { parentFile.mkdirs() }.writeText("-Dfine=1\n")
            runner(dir, "test").buildAndFail()

            val run = lastRun(dir)
            assertEquals(1, run.failures().size, "two JVMs ran, so none died: $run")
            assertEquals(listOf("task-failed"), run.incomplete())
        }
    }

    private fun retrying(more: String) = scripted.replace(
        "id(\"io.github.zeuspizza.yoriwake\")",
        "id(\"org.gradle.test-retry\") version \"1.6.6\"\n    id(\"io.github.zeuspizza.yoriwake\")",
    ).replace("useJUnitPlatform()", "useJUnitPlatform()\n    retry { maxRetries.set(1)$more }")

    @Test
    fun `a test a retry passed says so`(@TempDir dir: File) {
        recorded(dir, retrying(""))
        arm(dir, "once")

        runner(dir, "cleanTest", "test").build()

        val run = lastRun(dir)
        assertEquals(listOf("$betaTest/[method:thrice()]" to true), run.failures().map { it["id"] to it["passedOnRetry"] })
        assertEquals(listOf(1, 0), listOf(run.count("passedOnRetry"), run.count("failed")))
        assertEquals(true, run["complete"], run["incomplete"].toString())

        // What the build retries is read as the configuration is stored, and holds for a reused one.
        arm(dir, "once")
        assertContains(runner(dir, "cleanTest", "test").build().output, "Reusing configuration cache")
        assertEquals(listOf<Any?>(true), lastRun(dir).failures().map { it["passedOnRetry"] })
    }

    @Test
    fun `a pass on retry that fails the build all the same is no pass`(@TempDir dir: File) {
        recorded(dir, retrying("; failOnPassedAfterRetry.set(true)"))
        arm(dir, "once")

        runner(dir, "cleanTest", "test").buildAndFail()

        val run = lastRun(dir)
        assertEquals(listOf("$betaTest/[method:thrice()]" to false), run.failures().map { it["id"] to it["passedOnRetry"] })
        assertEquals(listOf("task-failed"), run.incomplete())

        // Beside a failure of its own, it still fails the build.
        arm(dir, "once", "other")
        runner(dir, "cleanTest", "test").buildAndFail()
        assertEquals(setOf<Any?>(false), lastRun(dir).failures().map { it["passedOnRetry"] }.toSet())
        assertEquals(2, lastRun(dir).failures().size)
    }

    @Test
    fun `a passing run says so, and a build in which the task does not run leaves its file`(@TempDir dir: File) {
        recorded(dir)

        val run = lastRun(dir)
        assertEquals(listOf(true, emptyList<Any>(), "record"), listOf("complete", "failures", "kind").map(run::get), run["incomplete"].toString())
        assertEquals(listOf(5, 5, 0), listOf(run.count("executed"), run.count("passed"), run.count("failed")))
        assertEquals(false, run["map"], "the file is written before the map is")

        val before = file(dir).readText()
        runner(dir, "test").build()
        assertEquals(before, file(dir).readText())
    }

    @Test
    fun `a build below the repository's top names files from the top`(@TempDir top: File) {
        val dir = File(top, "app").apply { mkdirs() }
        build(dir, "build.gradle.kts" to scripted, oneClass, secondClass, script, alphaTests, betaTests, classOrderByName)
        ignoreBuildOutputs(dir)
        git(top, "init")
        File(top, "top.yml").writeText("a: 1\n")
        commit(top, "base")
        runner(dir, "test").build()
        alphaReturns(dir, "3")
        File(top, "top.yml").writeText("a: 2\n")

        runner(dir, "test", *select).buildAndFail()

        assertEquals(
            listOf("dev.sample.Alpha" to "app/$alphaFile"),
            lastRun(dir).failure("$alphaTest/[method:aDoubles()]").classes("changedClasses"),
        )
        assertEquals(listOf("top.yml"), lastRun(dir)["alsoChangedUnlinked"])
    }

    @Test
    fun `a run refused while its change set is made gives no link up for none`(@TempDir dir: File) {
        recorded(dir)
        arm(dir, "once")
        alphaReturns(dir, "7")
        check(File(mapDir(dir), "class-digests").delete()) { "the recording left no digest table" }

        runner(dir, "test", *select).buildAndFail()

        val run = lastRun(dir)
        val said = { id: String -> run.failure(id).let { it["link"] to it["linkUnjudged"] } }
        assertEquals("coverage" to "change-incomplete", said("$alphaTest/[method:aDoubles()]"))
        assertEquals("unknown" to "change-incomplete", said("$betaTest/[method:thrice()]"))
    }
}
