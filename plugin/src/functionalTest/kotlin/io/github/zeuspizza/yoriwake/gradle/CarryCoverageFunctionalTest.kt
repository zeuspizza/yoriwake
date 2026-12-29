package io.github.zeuspizza.yoriwake.gradle

import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** `carryCoverage`: a narrowed run's JaCoCo report holds what the left-out tests covered, and never more than a full run's. */
class CarryCoverageFunctionalTest : FunctionalTestSupport() {

    private val build = minimalBuild + "\n" + """
        yoriwake { carryCoverage = true }
        tasks.jacocoTestReport { reports { xml.required.set(true) } }
    """.trimIndent()

    private val gate = "\ntasks.jacocoTestCoverageVerification { violationRules { rule { limit { minimum = \"0.6\".toBigDecimal() } } } }"
    private val gateReads = "\ntasks.jacocoTestCoverageVerification { executionData(fileTree(layout.buildDirectory.dir(\"yoriwake/test\")) { include(\"*.exec\") }) }"

    /** Gamma reaches one method of Shared before the change and the other after it: only what the left-out tests ran of Shared may count. */
    private val sources = arrayOf(
        oneClass, secondClass,
        "src/main/java/dev/sample/Shared.java" to """
            package dev.sample;
            public class Shared {
                public static int common() { return 1; }
                public static int before() { return 2; }
                public static int after() { return 2; }
                public static int never() { return 4; }
            }
        """.trimIndent(),
        gamma("before"),
        testClass("AlphaTest", "assertEquals(2, new Alpha().twice(Shared.common()));", "assertEquals(4, new Alpha().twice(2));"),
        "src/test/java/dev/sample/BetaTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.BeforeAll;
            import org.junit.jupiter.params.ParameterizedTest;
            import org.junit.jupiter.params.provider.ValueSource;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class BetaTest {
                @BeforeAll static void setUp() { Setup.ready(); }
                @ParameterizedTest @ValueSource(ints = {1, 2}) void thrice(int n) { assertEquals(3 * n, new Beta().thrice(n)); }
            }
        """.trimIndent(),
        "src/main/java/dev/sample/Setup.java" to """
            package dev.sample;
            public class Setup { public static void ready() { } }
        """.trimIndent(),
        testClass("GammaTest", "assertEquals(2, new Gamma().value());"),
        classOrderByName,
    )

    @Test
    fun `a narrowed run's report is a full run's, and says which part was carried`(@TempDir dir: File) {
        recorded(dir)
        val capture = head(dir)
        gamma("after").let { File(dir, it.first).writeText(it.second) }

        val narrowed = runner(dir, "test", "jacocoTestReport", "-Pyoriwake.select").build()

        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir))
        assertContains(narrowed.output, "carried.exec holds what 3 left-out tests covered of 4 classes when the map was recorded at ${capture.take(12)}")
        assertEquals(setOf("dev/sample/Gamma", "dev/sample/Shared"), classesHitIn(mainClasses, ran(dir)), "what ran is a file of its own")
        assertFalse(hostFile(dir).exists(), "nothing at JaCoCo's own place passes for the suite's")
        assertEquals(setOf("yoriwake-carried-${capture.take(12)}"), executionData(carried(dir)).second.infos.map { it.id }.toSet())
        assertContains(xml(dir).readText(), "<sessioninfo id=\"yoriwake-carried-${capture.take(12)}\"")
        assertContains(File(dir, "build/yoriwake/test/carried.tsv").readText(), "[test-template:thrice(int)]/[test-template-invocation:#2]\tcarried")
        val report = counters(dir)

        // The same commit with every test run, and no carrying.
        runner(dir, "test", "jacocoTestReport", "-Pyoriwake.disabled", "--rerun-tasks").build()
        assertEquals(counters(dir), report)
        assertContains(report, "name=\"before\" desc=\"()I\" line=\"4\"><counter type=\"INSTRUCTION\" missed=\"2\" covered=\"0\"")
    }

    @Test
    fun `a verification reads the carried part only when it is told to, and is skipped otherwise`(@TempDir dir: File) {
        recorded(dir, build + gate)
        change(dir)
        val narrowed = runner(dir, "test", "jacocoTestCoverageVerification", "-Pyoriwake.select").build()
        assertEquals(TaskOutcome.SKIPPED, narrowed.task(":jacocoTestCoverageVerification")?.outcome)

        val told = temp(dir, "told")
        recorded(told, build + gate + gateReads)
        change(told)
        val verified = runner(told, "test", "jacocoTestCoverageVerification", "-Pyoriwake.select").build()
        assertEquals(setOf("dev.sample.GammaTest"), ranTests(told))
        assertEquals(TaskOutcome.SUCCESS, verified.task(":jacocoTestCoverageVerification")?.outcome)
    }

    @Test
    fun `over a map recorded without the setting a narrowed run leaves no file, and says why`(@TempDir dir: File) {
        recorded(dir, args = arrayOf("-Pyoriwake.carryCoverage=false"))
        change(dir)

        val narrowed = runner(dir, "test", "jacocoTestReport", "-Pyoriwake.select").build()

        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir))
        assertContains(narrowed.output, "carried no coverage (no-recorded-coverage)")
        assertFalse(hostFile(dir).exists())
        assertFalse(carried(dir).exists())
        assertEquals(TaskOutcome.SKIPPED, narrowed.task(":jacocoTestReport")?.outcome)
    }

    @Test
    fun `the build cache and an up-to-date check keep the carried part with the run's own, and a full run drops it`(@TempDir dir: File) {
        recorded(dir)
        change(dir)
        val select = arrayOf("test", "jacocoTestReport", "-Pyoriwake.select", "--build-cache")
        runner(dir, *select).build()
        val report = counters(dir)
        assertEquals(TaskOutcome.UP_TO_DATE, runner(dir, *select).build().task(":test")?.outcome)
        assertTrue(carried(dir).isFile)

        assertTrue(File(dir, "build").deleteRecursively())
        assertEquals(TaskOutcome.FROM_CACHE, runner(dir, *select).build().task(":test")?.outcome)
        assertEquals(report, counters(dir))

        runner(dir, "test", "jacocoTestReport", "--build-cache").build()
        assertFalse(carried(dir).exists(), "a run of every test carries nothing")
    }

    @Test
    fun `a run without the setting removes what an earlier one carried, its tests restored from the cache or not`(@TempDir dir: File) {
        recorded(dir)
        change(dir)
        val off = arrayOf("test", "-Pyoriwake.carryCoverage=false", "--build-cache")
        runner(dir, *off).build()
        runner(dir, "test", "--build-cache").build()
        // A map at the earlier commit again, so that the run narrows.
        File(dir, "src/main/java/dev/sample/Gamma.java").appendText("// again\n")
        runner(dir, "test", "-Pyoriwake.select").build()
        assertTrue(carried(dir).isFile)
        change(dir)

        val restored = runner(dir, *off).build()

        assertEquals(TaskOutcome.FROM_CACHE, restored.task(":test")?.outcome)
        assertFalse(carried(dir).exists())
    }

    @Test
    fun `a run with yoriwake off removes what an earlier one carried, so no gate passes on it`(@TempDir dir: File) {
        recorded(dir, build + gate + gateReads)
        change(dir)
        runner(dir, "test", "-Pyoriwake.select").build()
        assertTrue(carried(dir).isFile && ran(dir).isFile)
        listOf("AlphaTest", "BetaTest").forEach { File(dir, "src/test/java/dev/sample/$it.java").delete() }

        val off = runner(dir, "test", "jacocoTestCoverageVerification", "-Pyoriwake.disabled").buildAndFail()

        assertContains(off.output, "Rule violated")
        assertFalse(carried(dir).exists() || ran(dir).exists())
    }

    @Test
    fun `the build's own action after the tests finds no file of part of the suite`(@TempDir dir: File) {
        recorded(dir, build + "\ntasks.test { val own = layout.buildDirectory.file(\"jacoco/test.exec\").get().asFile; doLast { println(\"own file: \" + own.isFile) } }")
        change(dir)
        val narrowed = runner(dir, "test", "-Pyoriwake.select").build()
        assertContains(narrowed.output, "own file: false")
        assertTrue(ran(dir).isFile && carried(dir).isFile)
    }

    @Test
    fun `a file the build's own action chose holds no part of the suite either`(@TempDir dir: File) {
        val late = File(dir, "build/jacoco/late.exec")
        recorded(dir, build + "\ntasks.test { val jacoco = extensions.getByType<JacocoTaskExtension>(); val late = layout.buildDirectory.file(\"jacoco/late.exec\").get().asFile; doFirst { jacoco.setDestinationFile(late) } }")
        change(dir)
        runner(dir, "test", "-Pyoriwake.select").build()
        assertFalse(late.exists() || hostFile(dir).exists())
        assertTrue(ran(dir).isFile && carried(dir).isFile)
    }

    @Test
    fun `a failing selected test still leaves the whole report`(@TempDir dir: File) {
        recorded(dir, build + "\ntasks.test { finalizedBy(tasks.jacocoTestReport) }")
        gamma("never").let { File(dir, it.first).writeText(it.second) }

        val failed = runner(dir, "test", "-Pyoriwake.select").buildAndFail()

        assertEquals(TaskOutcome.SUCCESS, failed.task(":jacocoTestReport")?.outcome)
        assertTrue(carried(dir).isFile)
        assertContains(counters(dir), "<class name=\"dev/sample/Alpha\"")
        assertEquals(setOf("dev/sample/Alpha", "dev/sample/Beta", "dev/sample/Setup", "dev/sample/Shared"), classesHitIn(mainClasses, carried(dir)))
    }

    @Test
    fun `named tests, an optimistic run and a complement carry nothing and leave no file`(@TempDir dir: File) {
        recorded(dir)
        change(dir)
        runner(dir, "test", "-Pyoriwake.select", "--tests", "*GammaTest").build()
        assertFalse(hostFile(dir).exists() || ran(dir).exists() || carried(dir).exists())

        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.mode=optimistic").build()
        assertFalse(File(dir, "build/tmp/test/ran.exec").exists(), "no agent ran")
        assertFalse(hostFile(dir).exists() || ran(dir).exists() || carried(dir).exists())
        commit(dir, "change gamma")

        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
        assertTrue(ran(dir).exists() && carried(dir).exists())
        runner(dir, "test", "-Pyoriwake.complement").build()
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
        assertFalse(hostFile(dir).exists() || ran(dir).exists() || carried(dir).exists())
    }

    @Test
    fun `a selecting run that runs every test without recording leaves its whole file where it always is`(@TempDir dir: File) {
        recorded(dir)
        File(dir, "build").deleteRecursively()
        // A path no rule places runs every test, and no recording would learn anything of it.
        File(dir, "data").apply { mkdirs() }.resolve("rates.txt").writeText("1\n")

        val everything = runner(dir, "test", "jacocoTestReport", "-Pyoriwake.select").build()

        assertContains(everything.output, "running everything, with nothing to record, so the map is left alone. JaCoCo's agent stays on")
        assertEquals(mainClasses, classesHitIn(mainClasses, hostFile(dir)))
        assertFalse(ran(dir).exists() || carried(dir).exists())
        assertEquals(TaskOutcome.SUCCESS, everything.task(":jacocoTestReport")?.outcome)
    }

    @Test
    fun `the setting changes no decision of a narrowed run`(@TempDir dir: File) {
        recorded(dir)
        change(dir)
        runner(dir, "test", "-Pyoriwake.select").build()
        val carrying = decisionReasons(dir)

        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.carryCoverage=false").build()

        assertEquals(carrying, decisionReasons(dir))
        assertFalse(hostFile(dir).exists() || ran(dir).exists() || carried(dir).exists())
    }

    @Test
    fun `under another JaCoCo nothing is carried`(@TempDir dir: File) {
        recorded(dir, build + "\nif (!hasProperty(\"other\")) jacoco.toolVersion = \"0.8.13\" else jacoco.toolVersion = \"0.8.12\"")
        change(dir)

        val narrowed = runner(dir, "test", "jacocoTestReport", "-Pyoriwake.select", "-Pother").build()

        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir), narrowed.output)
        assertContains(narrowed.output, "carried no coverage (jacoco-version-changed)")
        assertFalse(hostFile(dir).exists() || carried(dir).exists())
    }

    @Test
    fun `a class JaCoCo leaves out now is not carried, and a map recorded in isolation is not either`(@TempDir dir: File) {
        val excluding = "\ntasks.test { extensions.configure<JacocoTaskExtension> { if (project.hasProperty(\"less\")) excludes = listOf(\"dev.sample.Alpha\") } }"
        recorded(dir, build + excluding)
        change(dir)
        val less = runner(dir, "test", "jacocoTestReport", "-Pyoriwake.select", "-Pless").build()
        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir), less.output)
        assertContains(File(dir, "build/yoriwake/test/carried.tsv").readText(), "class\tdev.sample.Alpha\tleft-out\tnot-instrumented\t2")
        assertFalse("dev/sample/Alpha" in classesHitIn(mainClasses, carried(dir)))

        val alone = temp(dir, "alone")
        recorded(alone, args = arrayOf("-Pyoriwake.isolatedCapture"))
        change(alone)
        val narrowed = runner(alone, "test", "-Pyoriwake.select").build()
        assertContains(narrowed.output, "carried no coverage (recorded-in-isolation)")
        assertFalse(hostFile(alone).exists() || carried(alone).exists())
    }

    @Test
    fun `a build file edit that reaches no test narrows with the setting as without it`(@TempDir dir: File) {
        recorded(dir)
        File(dir, "build.gradle.kts").appendText("\n// a comment\n")
        change(dir)

        val narrowed = runner(dir, "test", "-Pyoriwake.select").build()

        assertEquals(setOf("dev.sample.GammaTest"), ranTests(dir), narrowed.output)
        assertTrue(carried(dir).isFile)
    }

    private val mainClasses = listOf("Alpha", "Beta", "Gamma", "Setup", "Shared").map { "dev/sample/$it" }.toSet()

    private fun carried(dir: File) = File(dir, "build/yoriwake/test/carried.exec")

    private fun ran(dir: File) = File(dir, "build/yoriwake/test/ran.exec")

    private fun temp(dir: File, name: String) = File(dir.parentFile, "${dir.name}-$name").apply { deleteRecursively(); mkdirs() }

    private fun recorded(dir: File, script: String = build, args: Array<String> = emptyArray()) {
        build(dir, "build.gradle.kts" to script, *sources)
        committed(dir)
        runner(dir, "test", *args).build()
    }

    private fun change(dir: File) = gamma("after").let { File(dir, it.first).writeText(it.second) }

    private fun gamma(calls: String) = "src/main/java/dev/sample/Gamma.java" to """
        package dev.sample;
        public class Gamma { public int value() { return Shared.$calls(); } }
    """.trimIndent()

    private fun testClass(name: String, vararg bodies: String) = "src/test/java/dev/sample/$name.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class $name {
        ${bodies.mapIndexed { i, body -> "    @Test void case$i() { $body }" }.joinToString("\n")}
        }
    """.trimIndent()

    private fun head(dir: File) = ProcessBuilder("git", "rev-parse", "HEAD").directory(dir).start().inputStream.bufferedReader().readText().trim()

    private fun xml(dir: File) = File(dir, "build/reports/jacoco/test/jacocoTestReport.xml")

    /** The XML report without its session list. */
    private fun counters(dir: File) = xml(dir).readText().replace(Regex("<sessioninfo[^>]*/>"), "")
}
