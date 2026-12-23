package io.github.zeuspizza.yoriwake.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The host's own JaCoCo execution file and the report built from it, with the plugin applied. */
class HostCoverageFunctionalTest : FunctionalTestSupport() {

    private val build = minimalBuild + "\n" + """
        tasks.jacocoTestReport { reports { xml.required.set(true) } }
    """.trimIndent()

    private val sources = arrayOf(
        oneClass, secondClass,
        "src/main/java/dev/sample/Gamma.java" to """
            package dev.sample;
            public class Gamma { public int square(int n) { return n * n; } }
        """.trimIndent(),
        testClass("AlphaTest", "assertEquals(2, new Alpha().twice(1));", "assertEquals(4, new Alpha().twice(2));"),
        testClass("BetaTest", "assertEquals(3, new Beta().thrice(1));", "assertEquals(6, new Beta().thrice(2));"),
        testClass("GammaTest", "assertEquals(1, new Gamma().square(1));", "assertEquals(4, new Gamma().square(2));"),
        classOrderByName,
    )

    private val mainClasses = setOf("dev/sample/Alpha", "dev/sample/Beta", "dev/sample/Gamma")

    @Test
    fun `a capture run leaves the host file holding what its tests ran`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to build, *sources)

        runner(dir, "test").build()

        assertEquals(mainClasses, mainClassesIn(*rawRecords(dir)))
        assertEquals(mainClasses, mainClassesIn(hostFile(dir)))
    }

    @Test
    fun `the report of a capture run equals the report of a run without the plugin`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to build, *sources)
        runner(dir, "test", "jacocoTestReport").build()
        val captured = report(dir)
        File(dir, "build").deleteRecursively()

        runner(dir, "test", "jacocoTestReport", "-Pyoriwake.disabled").build()

        assertTrue("<class name=\"dev/sample/Gamma\"" in captured, captured)
        assertEquals(report(dir), captured)
    }

    @Test
    fun `two forks leave a complete host file`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to build + "\ntasks.test { maxParallelForks = 2 }", *sources)

        runner(dir, "test").build()

        assertTrue(sessionsIn(hostFile(dir)) >= 2)
        assertEquals(mainClasses, mainClassesIn(hostFile(dir)))
    }

    @Test
    fun `a disabled run leaves the host file complete`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to build, *sources)

        runner(dir, "test", "-Pyoriwake.disabled").build()

        assertEquals(mainClasses, mainClassesIn(hostFile(dir)))
    }

    @Test
    fun `a narrowed run leaves no host file, so the report skips`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to build, *sources)
        committed(dir)
        runner(dir, "test").build()
        assertTrue(hostFile(dir).isFile)
        changeGamma(dir)

        val result = runner(dir, "test", "jacocoTestReport", "-Pyoriwake.select").build()

        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir))
        assertFalse(hostFile(dir).exists())
        assertEquals(TaskOutcome.SKIPPED, result.task(":jacocoTestReport")?.outcome)
    }

    @Test
    fun `a narrowed run with no task history still leaves no host file`(@TempDir dir: File) {
        // Gradle keeps execution history per Gradle version, so a new version or a cleared cache
        // loses it while the build's output registry stays.
        build(dir, "build.gradle.kts" to build, *sources)
        committed(dir)
        runner(dir, "test").build()
        changeGamma(dir)
        File(dir, ".gradle").listFiles()!!.filter { it.name.first().isDigit() }.forEach { it.deleteRecursively() }

        val result = runner(dir, "test", "jacocoTestReport", "-Pyoriwake.select").build()

        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir))
        assertFalse(hostFile(dir).exists())
        assertEquals(TaskOutcome.SKIPPED, result.task(":jacocoTestReport")?.outcome)
    }

    @Test
    fun `a run declined over in-JVM parallelism leaves no host file`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to build, *sources)
        runner(dir, "test").build()
        assertTrue(hostFile(dir).isFile)
        File(dir, "build.gradle.kts").writeText(
            build + "\ntasks.test { systemProperty(\"junit.jupiter.execution.parallel.enabled\", \"true\") }"
        )

        val result = runner(dir, "test", "jacocoTestReport").build()

        assertTrue("in-jvm-parallelism" in result.output)
        assertFalse(hostFile(dir).exists())
        assertEquals(TaskOutcome.SKIPPED, result.task(":jacocoTestReport")?.outcome)
    }

    /** Without the configuration cache Gradle's own cleanup reads the switch yoriwake turned off, and leaves the file. */
    @Test
    fun `a narrowed run nothing instruments deletes the execution file an earlier run left`(@TempDir dir: File) {
        val rule = "\ntasks.jacocoTestCoverageVerification { violationRules { rule { limit { minimum = \"0.1\".toBigDecimal() } } } }"
        build(dir, "build.gradle.kts" to build + rule, *sources)
        committed(dir)
        val reports = arrayOf("test", "jacocoTestReport", "jacocoTestCoverageVerification")
        uncached(dir, *reports).build()
        assertEquals(mainClasses, mainClassesIn(hostFile(dir)))
        changeGamma(dir)

        val narrowed = uncached(dir, *reports, "-Pyoriwake.select").build()

        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir))
        assertFalse(hostFile(dir).exists())
        assertEquals(TaskOutcome.SKIPPED, narrowed.task(":jacocoTestReport")?.outcome)
        assertEquals(TaskOutcome.SKIPPED, narrowed.task(":jacocoTestCoverageVerification")?.outcome)

        val recorded = uncached(dir, *reports).build()

        assertEquals(TaskOutcome.SUCCESS, recorded.task(":jacocoTestReport")?.outcome)
        assertEquals(mainClasses, mainClassesIn(hostFile(dir)))
    }

    @Test
    fun `a narrowed run leaves no execution file where the build moved it, nor in the build cache`(@TempDir dir: File) {
        val moved = File(dir, "build/coverage/unit.exec")
        build(
            dir,
            "build.gradle.kts" to build + "\ntasks.test { extensions.configure<JacocoTaskExtension> { " +
                "setDestinationFile(layout.buildDirectory.file(\"coverage/unit.exec\").map { it.asFile }) } }",
            *sources,
        )
        committed(dir)
        uncached(dir, "test", "--build-cache").build()
        assertEquals(mainClasses, mainClassesIn(moved))
        changeGamma(dir)

        uncached(dir, "test", "--build-cache", "-Pyoriwake.select").build()
        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir))
        assertFalse(moved.exists())

        assertTrue(File(dir, "build").deleteRecursively())
        val cached = uncached(dir, "test", "--build-cache", "-Pyoriwake.select").build()
        assertEquals(TaskOutcome.FROM_CACHE, cached.task(":test")?.outcome)
        assertFalse(moved.exists())
    }

    @Test
    fun `an observing run writes the execution file anew, and tests named under the select flag leave none`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to build, *sources)
        committed(dir)
        uncached(dir, "test").build()
        changeGamma(dir)

        uncached(dir, "test", "-Pyoriwake.observe").build()
        assertEquals(mainClasses, mainClassesIn(hostFile(dir)))

        uncached(dir, "test", "--tests", "*GammaTest", "-Pyoriwake.select").build()
        assertFalse(hostFile(dir).exists())

        uncached(dir, "test", "--tests", "*GammaTest").build()
        assertEquals(setOf("dev/sample/Gamma"), mainClassesIn(hostFile(dir)))
    }

    @Test
    fun `a build's own action still finds the execution file, and may move it`(@TempDir dir: File) {
        val action = """

            tasks.test {
                val coverage = extensions.getByType<JacocoTaskExtension>()
                val early = layout.buildDirectory.file("jacoco/test.exec").get().asFile
                val late = layout.buildDirectory.file("jacoco/late.exec").get().asFile
                doFirst {
                    if (early.isFile) early.copyTo(late, overwrite = true)
                    if (project.hasProperty("late")) coverage.setDestinationFile(late)
                }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to build + action, *sources)
        committed(dir)
        uncached(dir, "test").build()
        changeGamma(dir)

        uncached(dir, "test", "-Pyoriwake.select").build()

        assertFalse(hostFile(dir).exists())
        assertEquals(mainClasses, mainClassesIn(File(dir, "build/jacoco/late.exec")))

        uncached(dir, "test", "-Pyoriwake.select", "-Plate", "--rerun").build()

        assertFalse(File(dir, "build/jacoco/late.exec").exists())
    }

    @Test
    fun `an agent the build turned off for the run keeps the execution file`(@TempDir dir: File) {
        // Turned off as the task starts, ahead of yoriwake's own actions.
        val off = """

            gradle.taskGraph.whenReady {
                if (project.hasProperty("fast")) tasks.test { extensions.getByType<JacocoTaskExtension>().isEnabled = false }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to build + off, *sources)
        committed(dir)
        uncached(dir, "test").build()
        val recorded = hostFile(dir).readBytes()
        changeGamma(dir)

        uncached(dir, "test", "-Pyoriwake.select", "-Pfast").build()

        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir))
        assertTrue(recorded.contentEquals(hostFile(dir).readBytes()))
    }

    @Test
    fun `a complement run deletes the execution file an earlier run left`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to build, *sources)
        committed(dir)
        uncached(dir, "test").build()
        changeGamma(dir)
        commit(dir, "change gamma")
        uncached(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir))
        hostFile(dir).apply { parentFile.mkdirs() }.writeText("what a run between the two wrote")

        uncached(dir, "test", "-Pyoriwake.complement").build()

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
        assertFalse(hostFile(dir).exists())
    }

    @Test
    fun `a suite kept parallel deletes the execution file an earlier run left`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to build, *sources)
        committed(dir)
        uncached(dir, "test").build()
        assertTrue(hostFile(dir).isFile)
        val parallel = "\ntasks.test { systemProperty(\"junit.jupiter.execution.parallel.enabled\", \"true\") }"
        File(dir, "build.gradle.kts").appendText(parallel)

        val declined = uncached(dir, "test", "jacocoTestReport").build()

        assertTrue("in-jvm-parallelism" in declined.output)
        assertFalse(hostFile(dir).exists())
        assertEquals(TaskOutcome.SKIPPED, declined.task(":jacocoTestReport")?.outcome)

        // The same suite, recorded one test at a time (the flag is no input, so rerun), then selected with its own scheduling.
        val flag = "-Pyoriwake.recordSequentially"
        uncached(dir, "test", flag, "--rerun").build()
        assertEquals(mainClasses, mainClassesIn(hostFile(dir)))
        changeGamma(dir)
        // A path no rule places runs every test, so the run would record: only its parallel suite turns the agent off.
        File(dir, "data").apply { mkdirs() }.resolve("rates.txt").writeText("1\n")

        val kept = uncached(dir, "test", "jacocoTestReport", flag, "-Pyoriwake.select").build()

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest", "dev.sample.GammaTest"), ranTests(dir), kept.output)
        assertTrue("tests run in parallel as configured" in kept.output)
        assertFalse(hostFile(dir).exists())
        assertEquals(TaskOutcome.SKIPPED, kept.task(":jacocoTestReport")?.outcome)
    }

    @Test
    fun `a failing test restores the host file before the host's report reads it`(@TempDir dir: File) {
        build(
            dir,
            "build.gradle.kts" to build + "\ntasks.test { finalizedBy(tasks.jacocoTestReport) }",
            *sources,
            testClass("FailingTest", "assertEquals(1, 2);"),
        )

        val result = runner(dir, "test").buildAndFail()

        val order = result.tasks.map { it.path }
        assertTrue(order.indexOf(":yoriwakeDecodeTest") < order.indexOf(":jacocoTestReport"), "$order")
        assertEquals(TaskOutcome.SUCCESS, result.task(":jacocoTestReport")?.outcome)
        assertEquals(mainClasses, mainClassesIn(hostFile(dir)))
        assertEquals(mainClasses.map { it.substringAfterLast('/') }.toSet(), coveredInReport(dir))
    }

    @Test
    fun `a rerun is up to date and a cached run restores the host file`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to build, *sources)
        runner(dir, "test", "--build-cache").build()
        val stored = hostFile(dir).readBytes()

        assertEquals(TaskOutcome.UP_TO_DATE, runner(dir, "test", "--build-cache").build().task(":test")?.outcome)
        File(dir, "build").deleteRecursively()
        val cached = runner(dir, "test", "--build-cache").build()

        assertEquals(TaskOutcome.FROM_CACHE, cached.task(":test")?.outcome)
        assertTrue(stored.contentEquals(hostFile(dir).readBytes()))
        assertEquals(mainClasses, mainClassesIn(hostFile(dir)))
    }

    /** [runner] without the configuration cache. */
    private fun uncached(dir: File, vararg args: String) = runner(dir, *args).let { run ->
        run.withArguments(run.arguments.map { if (it == "--configuration-cache") "--no-configuration-cache" else it })
    }

    private fun testClass(name: String, vararg bodies: String) = "src/test/java/dev/sample/$name.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class $name {
        ${bodies.mapIndexed { i, body -> "    @Test void case$i() { $body }" }.joinToString("\n")}
        }
    """.trimIndent()

    /** Gamma's tests run last by name, so a change to it reaches no other test. */
    private fun changeGamma(dir: File) {
        File(dir, "src/main/java/dev/sample/Gamma.java").writeText(
            """
            package dev.sample;
            public class Gamma { public int square(int n) { return n * n + 0; } }
            """.trimIndent()
        )
    }

    /** The XML report without its session list, which names each JVM and when it ran. */
    private fun report(dir: File) =
        File(dir, "build/reports/jacoco/test/jacocoTestReport.xml").readText().replace(Regex("<sessioninfo[^>]*/>"), "")

    /** The simple names of the classes the XML report counts any covered line for. */
    private fun coveredInReport(dir: File): Set<String> =
        Regex("<class name=\"dev/sample/(\\w+)\"[^>]*>.*?</class>").findAll(report(dir))
            .filter { Regex("<counter type=\"LINE\" missed=\"\\d+\" covered=\"[1-9]").containsMatchIn(it.value) }
            .map { it.groupValues[1] }.toSet()

    /** Every per-test record the run wrote. */
    private fun rawRecords(dir: File): Array<File> {
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        return File(mapDir, "raw").walk().filter { it.name.endsWith(".exec") }.sorted().toList().toTypedArray()
    }

    /** The fixture's main classes with any probe hit, over every given file. */
    private fun mainClassesIn(vararg files: File): Set<String> = classesHitIn(mainClasses, *files)

    private fun sessionsIn(file: File): Int = executionData(file).second.infos.size
}
