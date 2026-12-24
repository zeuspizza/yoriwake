package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.report.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `raw/last-run.json` of runs on plain JUnit 4 and TestNG: the failures that `useJUnit()` and `useTestNG()` tasks leave. */
class PlainRunnerLastRunFunctionalTest : FunctionalTestSupport() {

    enum class Runner(val engine: String, val use: String, val dependency: String, val imports: String, val skip: String, val classAnnotation: String = "") {
        JUNIT4(
            "junit4", "useJUnit()", "junit:junit:4.13.2", "import org.junit.*; import static org.junit.Assert.assertEquals;",
            "Assume.assumeTrue(false);", "@FixMethodOrder(org.junit.runners.MethodSorters.NAME_ASCENDING)",
        ),
        TESTNG(
            "testng", "useTestNG()", "org.testng:testng:7.10.2", "import org.testng.annotations.*; import static org.testng.Assert.assertEquals;",
            "throw new org.testng.SkipException(\"no\");",
        );

        fun id(type: String, method: String? = null) = "[engine:$engine]/[class:dev.sample.$type]" + method?.let { "/[method:$it]" }.orEmpty()
    }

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

    private fun recorded(dir: File, runner: Runner, retry: String? = null, more: String = "", skips: Boolean = true, extension: String = "") {
        val plugin = if (retry == null) "" else "id(\"org.gradle.test-retry\") version \"1.6.6\""
        build(
            dir,
            "build.gradle.kts" to """
                plugins {
                    java
                    jacoco
                    $plugin
                    id("io.github.zeuspizza.yoriwake")
                }
                repositories { mavenCentral() }
                dependencies { testImplementation("${runner.dependency}") }
                tasks.test {
                    ${runner.use}
                    systemProperty("script.dir", layout.buildDirectory.dir("script").get().asFile.absolutePath)
                    ${retry?.let { "retry { $it }" }.orEmpty()}
                    $more
                }
                $extension
            """.trimIndent(),
            oneClass, betaClass, script,
            "src/test/java/dev/sample/AlphaTest.java" to """
                package dev.sample;
                ${runner.imports}
                ${runner.classAnnotation}
                public class AlphaTest {
                    @BeforeClass public static void setUp() throws Exception {
                        if (Script.on("setup") || Script.once("setupOnce")) throw new IllegalStateException("password hunter2");
                    }
                    @Test public void aDoubles() { assertEquals(new Alpha().twice(1), 2); }
                    ${if (skips) "@Test public void bSkips() { if (true) { ${runner.skip} } }" else ""}
                }
            """.trimIndent(),
            "src/test/java/dev/sample/BetaTest.java" to """
                package dev.sample;
                ${runner.imports}
                public class BetaTest {
                    @Test public void thrice() throws Exception {
                        assertEquals(new Beta().thrice(1), 3);
                        if (Script.on("halt")) Runtime.getRuntime().halt(1);
                        if (Script.once("once")) throw new IllegalStateException("password hunter2");
                    }
                }
            """.trimIndent(),
            *(if (runner == Runner.TESTNG) arrayOf(rows) else emptyArray()),
        )
        committed(dir)
        // What the settings would change is said of a plain runner's first recording too.
        runner(dir, "test").build().output.let { assertTrue("First recording done: " in it, it) }
    }

    private val rows = "src/test/java/dev/sample/RowsTest.java" to """
        package dev.sample;
        import org.testng.annotations.*;
        public class RowsTest {
            public static class Again implements org.testng.IRetryAnalyzer {
                private int left = 1;
                @Override public boolean retry(org.testng.ITestResult result) { return left-- > 0; }
            }
            @DataProvider public Object[][] rows() { return new Object[][] {{1}, {2}}; }
            @Test(dataProvider = "rows") public void row(int n) { if (n == 1 && Script.on("row")) throw new IllegalStateException("no"); }
            @Test(retryAnalyzer = Again.class) public void again() throws Exception { if (Script.once("again")) throw new IllegalStateException("no"); }
        }
    """.trimIndent()

    private fun arm(dir: File, vararg names: String) {
        val scripts = File(dir, "build/script")
        scripts.deleteRecursively()
        scripts.mkdirs()
        names.forEach { File(scripts, it).writeText("") }
    }

    private fun alphaReturns(dir: File, body: String) = File(dir, "src/main/java/dev/sample/Alpha.java")
        .writeText("package dev.sample;\npublic class Alpha { public int twice(int n) { return $body; } }\n")

    private fun file(dir: File) = File(File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory), "raw/last-run.json")

    @Suppress("UNCHECKED_CAST")
    private fun lastRun(dir: File) = Json.parse(file(dir).readText()) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.failures() = get("failures") as List<Map<String, Any?>>

    private fun Map<String, Any?>.marks() = failures().associate { it["id"] to it["passedOnRetry"] }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.incomplete() = (get("incomplete") as List<Map<String, Any?>>).map { it["kind"] }

    private val select = arrayOf("-Pyoriwake.select", "-Pyoriwake.base=HEAD")

    @ParameterizedTest(name = "{0}")
    @EnumSource(Runner::class)
    fun `a failing test, a failing set-up and a halted test are linked to the change`(on: Runner, @TempDir dir: File) {
        recorded(dir, on)
        assertEquals(listOf(true, emptyList<Any>()), listOf("complete", "failures").map(lastRun(dir)::get), file(dir).readText())
        alphaReturns(dir, "3")

        runner(dir, "test", *select).buildAndFail()

        val run = lastRun(dir)
        assertEquals(listOf("select", true, true), listOf("kind", "changeSet", "complete").map(run::get), run.toString())
        val failure = run.failures().single()
        assertEquals(
            listOf(on.id("AlphaTest", "aDoubles"), "test", "FAILED", true, "SUCCESSFUL", "coverage", null, "java.lang.AssertionError"),
            listOf("id", "type", "outcome", "inMap", "outcomeAtCapture", "link", "linkUnjudged", "throwable").map(failure::get),
        )
        assertEquals(listOf(mapOf("name" to "dev.sample.Alpha", "file" to "src/main/java/dev/sample/Alpha.java")), failure["changedClasses"])

        alphaReturns(dir, "n + n")
        arm(dir, "setup")
        runner(dir, "test", *select).buildAndFail()
        val setUp = lastRun(dir)
        assertEquals(
            listOf(listOf(on.id("AlphaTest"), "container", "coverage", "SUCCESSFUL")),
            setUp.failures().map { listOf(it["id"], it["type"], it["link"], it["outcomeAtCapture"]) },
        )
        assertEquals(emptyList<Any?>(), setUp.incomplete())
        assertEquals(false, "hunter" in file(dir).readText())

        arm(dir, "halt")
        runner(dir, "test", *select).buildAndFail()
        val halted = lastRun(dir)
        assertEquals(listOf(on.id("BetaTest", "thrice") to "DID_NOT_FINISH"), halted.failures().map { it["id"] to it["outcome"] })
        assertEquals(listOf("jvm-did-not-finish"), halted.incomplete())
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Runner::class)
    fun `a test the build declares to depend on a changed file is linked by it`(on: Runner, @TempDir dir: File) {
        recorded(dir, on, more = "forkEvery = 1", extension = "yoriwake { dependsOn(\"test\", \"db/**\", \"dev.sample.BetaTest\") }")
        arm(dir, "setup", "once")
        alphaReturns(dir, "n + n")
        File(dir, "db").mkdirs()
        File(dir, "db/one.sql").writeText("select 1;\n")

        runner(dir, "test", *select).buildAndFail()

        assertEquals(
            mapOf<Any?, Any?>(on.id("AlphaTest") to ("coverage" to null), on.id("BetaTest", "thrice") to ("declares" to null)),
            lastRun(dir).failures().associate { it["id"] to (it["link"] to it["linkUnjudged"]) },
        )
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Runner::class)
    fun `a test and a class that a retry round passed say so`(on: Runner, @TempDir dir: File) {
        recorded(dir, on, retry = "maxRetries.set(1); maxFailures.set(10)")
        arm(dir, "once", "setupOnce")

        runner(dir, "cleanTest", "test").build()

        assertEquals(mapOf<Any?, Any?>(on.id("AlphaTest") to true, on.id("BetaTest", "thrice") to true), lastRun(dir).marks())
        assertEquals(emptyList<Any?>(), lastRun(dir).incomplete())
    }

    @Test
    fun `a build whose retry leaves tests out marks no pass`(@TempDir dir: File) {
        recorded(dir, Runner.JUNIT4, retry = "maxRetries.set(1); filter { excludeClasses.add(\"dev.sample.NoneTest\") }")
        arm(dir, "once")

        runner(dir, "cleanTest", "test").build()

        assertEquals(mapOf<Any?, Any?>(Runner.JUNIT4.id("BetaTest", "thrice") to false), lastRun(dir).marks())
    }

    @Test
    fun `a TestNG row that fails is no retry of the next one, and an attempt TestNG runs again is`(@TempDir dir: File) {
        val on = Runner.TESTNG
        recorded(dir, on, retry = "maxRetries.set(1)")
        arm(dir, "row", "again")

        runner(dir, "cleanTest", "test").buildAndFail()

        assertEquals(mapOf<Any?, Any?>(on.id("RowsTest", "row") to false, on.id("RowsTest", "again") to true), lastRun(dir).marks())
        assertEquals(emptyList<Any?>(), lastRun(dir).incomplete())
    }

    @Test
    fun `a test JVM whose every class was left out misses nothing`(@TempDir dir: File) {
        // A test that was skipped is not known to pass, and always runs.
        recorded(dir, Runner.JUNIT4, more = "forkEvery = 1", skips = false)
        File(dir, "src/main/java/dev/sample/Beta.java").writeText("package dev.sample;\npublic class Beta { public int thrice(int n) { return 4; } }\n")

        val output = runner(dir, "test", *select, "-Pyoriwake.narrowPlainRunners").buildAndFail().output

        val run = lastRun(dir)
        assertEquals(listOf(Runner.JUNIT4.id("BetaTest", "thrice") to "coverage"), run.failures().map { it["id"] to it["link"] }, output)
        assertEquals(true, run["complete"], run["incomplete"].toString())
        @Suppress("UNCHECKED_CAST")
        assertEquals(1.0, (run["counts"] as Map<String, Any?>)["executed"], "AlphaTest was to be left out: $output")
    }
}
