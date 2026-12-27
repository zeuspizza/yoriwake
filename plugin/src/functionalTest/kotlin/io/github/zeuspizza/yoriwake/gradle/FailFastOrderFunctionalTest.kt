package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * `failFastOrder`: a selecting run starts with the tests that reach the change, runs the same ones,
 * and never records in that order.
 *
 * `Calc` changes. The slow and the fast test reach it, the window one only runs in the JVM after it.
 * By name, as Gradle scans them, the fast one is last.
 */
class FailFastOrderFunctionalTest : FunctionalTestSupport() {

    private val select = arrayOf("test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
    private val flag = "-Pyoriwake.failFastOrder"
    private val suiteOrder = listOf("ASlowTest", "MWindowTest", "ZFastTest")
    private val fastestFirst = listOf("ZFastTest", "ASlowTest", "MWindowTest")

    private val logged = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        "tasks.test { useJUnitPlatform(); testLogging { events(\"started\") } }",
    )

    private fun test(name: String, body: String, annotation: String = "") =
        "src/test/java/dev/sample/$name.java" to """
            package dev.sample;
            import org.junit.jupiter.api.*;
            import static org.junit.jupiter.api.Assertions.*;
            $annotation
            class $name { $body }
        """.trimIndent()

    private val sources = arrayOf(
        "src/main/java/dev/sample/Calc.java" to "package dev.sample; public class Calc { public int one() { return 1; } }",
        "src/main/java/dev/sample/Other.java" to "package dev.sample; public class Other { public int one() { return 1; } }",
        test("MWindowTest", "@Test void other() { assertEquals(1, new Other().one()); }"),
        test("ZFastTest", "@Test void fast() { assertEquals(1, new Calc().one()); }"),
        test("ASlowTest", "@Test void slow() throws Exception { Thread.sleep(400); assertEquals(1, new Calc().one()); }"),
    )

    private fun recorded(dir: File, script: String = logged, vararg extra: Pair<String, String>): String {
        build(dir, "build.gradle.kts" to script, *sources, *extra)
        committed(dir)
        return runner(dir, "test").build().output
    }

    private fun changeCalc(dir: File, body: String = "return 2 - 1;") {
        val calc = File(dir, "src/main/java/dev/sample/Calc.java")
        calc.writeText(calc.readText().replace(Regex("return [^;]+;"), body))
    }

    /** The test classes in the order they started, of those named. */
    private fun started(output: String, among: List<String> = fastestFirst): List<String> =
        output.lines().filter { it.trimEnd().endsWith("STARTED") }
            .map { it.substringBefore(" > ").substringBefore(" STARTED").trim().substringAfterLast('.') }
            .distinct().filter(among::contains)

    /** The nested classes of [type] in the order their tests started. */
    private fun nestedOf(output: String, type: String): List<String> = output.lines()
        .filter { it.trimEnd().endsWith("STARTED") && Regex("\\b$type\\b").containsMatchIn(it) }
        .mapNotNull { Regex("ASlow|ZFast").find(it)?.value }.distinct()

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    private fun positions(dir: File) =
        File(mapDir(dir), AgentContract.POSITIONS_FILE).readLines().map { it.split('\t') }.sortedBy { it[1].toInt() }.map { it[2] }

    @Test
    fun `the tests that reach the change run first, and the same ones run with the same verdicts`(@TempDir dir: File) {
        assertEquals(suiteOrder, started(recorded(dir)))
        changeCalc(dir)
        val plain = runner(dir, *select, "--rerun").build().output
        val decided = decisionReasons(dir)

        val output = runner(dir, *select, flag, "--rerun").build().output

        assertEquals(suiteOrder, started(plain), plain)
        assertEquals(fastestFirst, started(output), output)
        assertEquals(decided, decisionReasons(dir))
        assertContains(output, ":test fail-fast order: the JUnit Jupiter tests that reach the change ran first")
        assertEquals("fail-fast", decisionNotes(dir)["order"])
        assertFalse("fail-fast order" in plain, plain)
    }

    @Test
    fun `methods and nested classes are ordered too, and a class that orders itself is left alone`(@TempDir dir: File) {
        val methods = """
            @Test void a_other() { assertEquals(1, new Other().one()); }
            @Test void slow() throws Exception { Thread.sleep(300); assertEquals(1, new Calc().one()); }
            @Test void z_fast() { assertEquals(1, new Calc().one()); }
        """.trimIndent()
        val nests = """
            @Nested class ASlow { @Test void slow() throws Exception { Thread.sleep(300); assertEquals(1, new Calc().one()); } }
            @Nested class ZFast { @Test void fast() { assertEquals(1, new Calc().one()); } }
        """.trimIndent()
        recorded(
            dir, logged,
            test("MethodsTest", methods),
            test("OwnOrderTest", methods.replace("@Test void z_fast", "@Order(3) @Test void z_fast").replace("@Test void slow", "@Order(1) @Test void slow")
                .replace("@Test void a_other", "@Order(2) @Test void a_other"), "@TestMethodOrder(MethodOrderer.OrderAnnotation.class)"),
            test("NestsTest", nests),
            test("OwnNestsTest", nests, "@TestClassOrder(ClassOrderer.ClassName.class)"),
        )
        changeCalc(dir)

        val output = runner(dir, *select, flag).build().output

        // The nested classes start after the class's own methods, whatever their order.
        assertEquals(listOf("ZFast", "ASlow"), nestedOf(output, "NestsTest"), output)
        assertEquals(listOf("ASlow", "ZFast"), nestedOf(output, "OwnNestsTest"), output)
        fun methodsOf(type: String) = output.lines().filter { it.startsWith("$type > ") && it.endsWith("STARTED") }
            .map { it.substringAfter(" > ").substringBefore("(") }
        assertEquals(listOf("z_fast", "slow"), methodsOf("MethodsTest").filter { it != "a_other" }, output)
        assertEquals(listOf("slow", "a_other", "z_fast").filter(methodsOf("OwnOrderTest")::contains), methodsOf("OwnOrderTest"), output)
    }

    @Test
    fun `a run that records keeps the suite's order, asked to select or not`(@TempDir dir: File) {
        recorded(dir)
        val suite = positions(dir)

        val recording = runner(dir, "test", flag, "--rerun").build().output
        assertEquals(suite, positions(dir), recording)

        // A changed test resource runs every test, and that run records.
        File(dir, "src/test/resources").mkdirs()
        File(dir, "src/test/resources/data.txt").writeText("x")
        changeCalc(dir)
        val full = runner(dir, *select, flag).build().output

        assertEquals(suite, positions(dir), full)
        assertContains(full, "fail-fast order off: ")
        assertEquals("off:recording", decisionNotes(dir)["order"])
    }

    @Test
    fun `an order the build names wins, on the task, in the suite's file, or by naming this one while recording`(@TempDir root: File) {
        val byName = "org.junit.jupiter.api.ClassOrderer\\\$ClassName"
        val key = "junit.jupiter.testclass.order.default"
        fun set(value: String) = logged + "\ntasks.test { systemProperty(\"$key\", \"$value\") }\n"

        val task = File(root, "task").apply { mkdirs() }
        recorded(task, set(byName))
        changeCalc(task)
        val onTask = runner(task, *select, flag).build().output
        assertEquals(suiteOrder, started(onTask), onTask)
        assertContains(onTask, "fail-fast order off: the build or the suite sets")

        // At this severity Jupiter fails the run over an @Order that no orderer of its own reads.
        val file = File(root, "file").apply { mkdirs() }
        recorded(
            file, logged.replace("junit-bom:5.11.4", "junit-bom:5.14.5"),
            "src/test/resources/junit-platform.properties" to
                "$key=${byName.replace("\\", "")}\n${key.replace("class", "method")}=org.junit.jupiter.api.MethodOrderer\$OrderAnnotation\n" +
                "junit.platform.discovery.issue.severity.critical=INFO\n",
            test("OrderedTest", "@Order(1) @Test void one() { assertEquals(1, new Calc().one()); }"),
        )
        changeCalc(file)
        val inFile = runner(file, *select, flag).build().output
        assertEquals(suiteOrder, started(inFile), inFile)
        assertContains(inFile, "fail-fast order off: the build or the suite sets")

        val ours = File(root, "ours").apply { mkdirs() }
        recorded(ours)
        val suite = positions(ours)
        File(ours, "build.gradle.kts").writeText(set("io.github.zeuspizza.yoriwake.agent.order.FailFastClassOrderer"))
        val recording = runner(ours, "test", flag).build().output
        assertEquals(suite, positions(ours), recording)
    }

    @Test
    fun `the classes a Platform suite selects are ordered in it`(@TempDir dir: File) {
        val script = logged.replace(
            "testRuntimeOnly(", "testImplementation(\"org.junit.platform:junit-platform-suite\")\n    testRuntimeOnly(",
        ) + "\ntasks.test { include(\"**/AllSuite.class\") }\n"
        val suite = "src/test/java/dev/sample/AllSuite.java" to """
            package dev.sample;
            @org.junit.platform.suite.api.Suite
            @org.junit.platform.suite.api.SelectClasses({ASlowTest.class, ZFastTest.class})
            class AllSuite { }
        """.trimIndent()
        recorded(dir, script, suite)
        changeCalc(dir)

        val output = runner(dir, *select, flag).build().output

        val ran = output.lines().filter { it.trimEnd().endsWith("STARTED") }.mapNotNull { Regex("slow|fast").find(it)?.value }
        assertEquals(listOf("fast", "slow"), ran, output)
    }

    @Test
    fun `a build that turns it off is not overridden by the flag`(@TempDir dir: File) {
        recorded(dir, logged + "\nyoriwake { failFastOrder = false }\n")
        changeCalc(dir)

        val output = runner(dir, *select, flag, "--rerun").build().output

        assertEquals(suiteOrder, started(output), output)
        assertFalse("fail-fast order" in output, output)
    }

    @Test
    fun `with fail-fast the run stops at the failure before the rest runs`(@TempDir dir: File) {
        recorded(dir)
        changeCalc(dir, "return 7;")

        val output = runner(dir, *select, flag, "--fail-fast").buildAndFail().output

        // Gradle stops the test JVM a moment later, so the next test may have started.
        assertEquals("ZFastTest", started(output).first(), output)
        assertFalse("MWindowTest" in started(output), output)
    }

    @Test
    fun `a launcher a test starts keeps its own order`(@TempDir dir: File) {
        val inner = """
            @Test void runs() {
                new Calc().one();
                java.util.List<String> seen = new java.util.ArrayList<>();
                org.junit.platform.launcher.core.LauncherFactory.create().execute(
                    org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder.request().selectors(
                        org.junit.platform.engine.discovery.DiscoverySelectors.selectClass(ASlowTest.class),
                        org.junit.platform.engine.discovery.DiscoverySelectors.selectClass(ZFastTest.class)).build(),
                    new org.junit.platform.launcher.TestExecutionListener() {
                        public void executionStarted(org.junit.platform.launcher.TestIdentifier id) { if (id.isTest()) seen.add(id.getDisplayName()); }
                    });
                assertEquals(java.util.List.of("slow()", "fast()"), seen);
            }
        """.trimIndent()
        val script = logged.replace("testRuntimeOnly(\"org.junit.platform", "testImplementation(\"org.junit.platform")
        recorded(dir, script, test("StartsLauncherTest", inner))
        changeCalc(dir)

        val output = runner(dir, *select, flag).build().output

        assertContains(output, "fail-fast order: the JUnit Jupiter tests that reach the change ran first")
        assertEquals(setOf("StartsLauncherTest"), started(output, listOf("StartsLauncherTest")).toSet(), output)
    }
}
