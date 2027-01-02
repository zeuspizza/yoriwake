package io.github.zeuspizza.yoriwake.gradle

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Element

/** `reportDeselected`: a narrowed run's JUnit XML lists the left-out tests as skipped, under the names a full run gives them. */
class ReportDeselectedFunctionalTest : FunctionalTestSupport() {

    /** A test JVM per class, so that a class is left out whatever ran before it. */
    private val base = "$minimalBuild\ntasks.test { forkEvery = 1 }"

    private val on = "\nyoriwake { reportDeselected = true }"

    /** One engine each that Gradle is known to name, so a Gradle that names one otherwise fails here. */
    private val engines = base.replace("java\n", "groovy\n") + on + "\n" + """
        dependencies {
            testImplementation("junit:junit:4.13.2")
            testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
            testImplementation("org.testng:testng:7.10.2")
            testRuntimeOnly("org.junit.support:testng-engine:1.1.0")
            testImplementation("org.apache.groovy:groovy:4.0.22")
            testImplementation("org.spockframework:spock-core:2.3-groovy-4.0")
            testImplementation("com.tngtech.archunit:archunit-junit5:1.4.0")
        }
    """.trimIndent()

    private val gammaTest = "src/test/java/dev/sample/GammaTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.*;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        @TestMethodOrder(MethodOrderer.MethodName.class)
        class GammaTest {
            @Test void value() { System.out.println("]]> <testcase name=\"left()\">"); assertEquals(1, new Gamma().value()); }
            @Test void alone() { assertEquals(4, new Alpha().twice(2)); }
        }
    """.trimIndent()

    private val jupiter = "src/test/java/dev/sample/ShownTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.*;
        import org.junit.jupiter.params.ParameterizedTest;
        import org.junit.jupiter.params.provider.ValueSource;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        @DisplayName("A shown class")
        class ShownTest {
            @Test void plain() { assertEquals(4, new Alpha().twice(2)); }
            @Test @DisplayName("shown <as> \"this\" é") void named() { }
            @Test void takes(TestInfo info) { }
            @ParameterizedTest @ValueSource(ints = {1, 2}) void each(int n) { }
            @Nested class Under { @Test void within() { } @Nested @DisplayName("deep one") class Deep { @Test void deeper() { } } }
        }
    """.trimIndent()

    private val sources = arrayOf(
        oneClass, gamma(1), gammaTest, jupiter,
        "src/test/java/dev/sample/OldTest.java" to """
            package dev.sample;
            import org.junit.Test;
            public class OldTest { @Test public void old() { } public static class In { @Test public void held() { } } }
        """.trimIndent(),
        "src/test/java/dev/sample/NgTest.java" to """
            package dev.sample;
            import org.testng.annotations.Test;
            public class NgTest { @Test public void ng() { } }
        """.trimIndent(),
        "src/test/java/dev/sample/RulesTest.java" to """
            package dev.sample;
            import com.tngtech.archunit.junit.*;
            import com.tngtech.archunit.lang.ArchRule;
            import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
            @AnalyzeClasses(packagesOf = ClassReader.class, importOptions = RulesTest.None.class)
            public class RulesTest {
                public static class None implements com.tngtech.archunit.core.importer.ImportOption {
                    public boolean includes(com.tngtech.archunit.core.importer.Location location) { return false; }
                }
                @ArchTest static final ArchRule a_rule = classes().should().bePublic().allowEmptyShould(true);
            }
            class ClassReader { }
        """.trimIndent(),
        "src/test/groovy/dev/sample/FeatureSpec.groovy" to """
            package dev.sample
            class FeatureSpec extends spock.lang.Specification { def "a feature runs"() { expect: true } }
        """.trimIndent(),
    )

    @Test
    fun `a narrowed run's report holds every test of a full run's, under the same names`(@TempDir dir: File) {
        recorded(dir, engines)
        val full = cases(dir)
        change(dir)

        val narrowed = runner(dir, "test", "-Pyoriwake.select", "--configuration-cache").build()

        assertEquals(setOf("dev.sample.GammaTest"), ran(dir))
        val (each, others) = full.keys.partition { it.name.matches(Regex("""\[\d] \d""")) }
        assertEquals(2, each.size, "$full")
        assertEquals(others.toSet(), cases(dir).keys)
        assertEquals(others.size - 1, cases(dir).values.count { it == "not selected: SKIPPED" })
        assertContains(
            narrowed.output,
            "added ${others.size - 1} left-out tests to the JUnit XML report as skipped; not added: 1 named only as it runs, such as a parameterized test",
        )
        // The class that ran one of its two tests: what Gradle wrote is as it was.
        val gamma = report(dir, "dev.sample.GammaTest").readText()
        assertContains(gamma, "<testsuite name=\"dev.sample.GammaTest\" tests=\"2\" skipped=\"1\" failures=\"0\"")
        assertContains(gamma, "<system-out><![CDATA[]]]]><![CDATA[> <testcase name=\"left()\">")
        assertContains(report(dir, "dev.sample.ShownTest").readText(), "<property name=\"yoriwake.deselected\" value=\"true\"/>")

        // The next run of every test holds what ran alone.
        runner(dir, "test", "-Pyoriwake.disabled", "--rerun-tasks").build()
        assertEquals(full, cases(dir))
    }

    @Test
    fun `a failing run reports the left-out tests too, and the next one starts anew`(@TempDir dir: File) {
        // Outside the build directory: inside it, Gradle empties a report's directory before each run itself.
        recorded(dir, base + on + "\ntasks.test { reports.junitXml.outputLocation = layout.projectDirectory.dir(\".gradle/out\") }")
        val added = File(dir, ".gradle/out/TEST-dev.sample.ShownTest.xml")
        change(dir, 2)

        val failed = runner(dir, "test", "-Pyoriwake.select").buildAndFail()

        assertContains(failed.output, "added 6 left-out tests to the JUnit XML report as skipped")
        assertEquals("failure", cases(dir, "../.gradle/out").entries.single { it.key.name == "value()" }.value)
        assertTrue(added.isFile)

        // Gradle knows nothing of a report added after the task failed, and yoriwake may be off by the next run.
        change(dir, 1)
        runner(dir, "test", "-Pyoriwake.disabled", "--tests", "*GammaTest").build()
        assertFalse(added.exists())
        change(dir, 2)
        runner(dir, "test", "-Pyoriwake.select").buildAndFail()
        change(dir, 1)
        val off = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.reportDeselected=false", "--tests", "*GammaTest").build()
        assertEquals(TaskOutcome.SUCCESS, off.task(":test")?.outcome)
        assertEquals(setOf("dev.sample.GammaTest"), cases(dir, "../.gradle/out").keys.map { it.className }.toSet())
    }

    @Test
    fun `the build cache and an up-to-date check keep the added tests, and a moved report is followed`(@TempDir dir: File) {
        recorded(dir, base + on + "\ntasks.test { reports.junitXml.outputLocation = layout.buildDirectory.dir(\"elsewhere\") }")
        change(dir)
        val select = arrayOf("test", "-Pyoriwake.select", "--build-cache")
        runner(dir, *select).build()
        val added = cases(dir, "elsewhere")
        assertEquals(6, added.values.count { it == "not selected: SKIPPED" }, "$added")

        assertEquals(TaskOutcome.UP_TO_DATE, runner(dir, *select).build().task(":test")?.outcome)
        assertTrue(File(dir, "build").deleteRecursively())
        assertEquals(TaskOutcome.FROM_CACHE, runner(dir, *select).build().task(":test")?.outcome)
        assertEquals(added, cases(dir, "elsewhere"))
    }

    @Test
    fun `without the setting, or with the report switched off, nothing is added`(@TempDir dir: File) {
        recorded(dir, base + "\nif (hasProperty(\"noXml\")) tasks.test { reports.junitXml.required = false }")
        change(dir)

        val without = runner(dir, "test", "-Pyoriwake.select").build()
        assertFalse("JUnit XML" in without.output, without.output)
        assertEquals(setOf("value()"), cases(dir).keys.map { it.name }.toSet())
        assertFalse("#~" in decisions(dir))

        val off = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.reportDeselected", "-PnoXml", "--info").build()
        assertContains(off.output, "its JUnit XML report is switched off")
        assertEquals(setOf("value()"), cases(dir).keys.map { it.name }.toSet(), "what the run before wrote is as it was")
    }

    @Test
    fun `a run that observes selection, and a complement run, add nothing`(@TempDir dir: File) {
        recorded(dir)
        change(dir)
        runner(dir, "test", "-Pyoriwake.observe").build()
        assertFalse(cases(dir).values.any { it.startsWith("not selected") })

        recorded(temp(dir))
        change(temp(dir))
        commit(temp(dir), "change gamma")
        runner(temp(dir), "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
        assertTrue(cases(temp(dir)).values.any { it.startsWith("not selected") })
        val output = runner(temp(dir), "test", "-Pyoriwake.complement").build().output
        assertContains(output, "left out as already run")
        assertFalse("JUnit XML" in output, output)
        assertFalse(cases(temp(dir)).values.any { it.startsWith("not selected") }, output)
    }

    private fun temp(dir: File) = File(dir.parentFile, "${dir.name}-complement").apply { mkdirs() }

    @Test
    fun `plain JUnit 4 classes are reported, and the flag changes no decision`(@TempDir dir: File) {
        val plain = base.replace("useJUnitPlatform()", "useJUnit()") +
            "\ndependencies { testImplementation(\"junit:junit:4.13.2\") }\nyoriwake { narrowPlainRunners = true }"
        fun test(name: String, body: String) = "src/test/java/dev/sample/$name.java" to
            "package dev.sample;\npublic class $name { @org.junit.Test public void case0() { $body } }"
        build(dir, "build.gradle.kts" to plain, oneClass, gamma(1), test("GammaTest", "new Gamma().value();"), test("AlphaTest", "new Alpha().twice(2);"))
        committed(dir)
        runner(dir, "test").build()
        val full = cases(dir)
        change(dir)

        runner(dir, "test", "-Pyoriwake.select").build()
        val rows = decisions(dir).lines().filter { it.isNotEmpty() && !it.startsWith("#") }
        assertEquals(setOf("dev.sample.GammaTest"), cases(dir).keys.map { it.className }.toSet())
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.reportDeselected").build()

        assertEquals(rows, decisions(dir).lines().filter { it.isNotEmpty() && !it.startsWith("#") })
        assertEquals(full.keys, cases(dir).keys)
        assertEquals("not selected: SKIPPED", cases(dir).entries.single { it.key.className == "dev.sample.AlphaTest" }.value)
    }

    private fun recorded(dir: File, script: String = base + on) {
        val jupiterAlone = arrayOf(oneClass, gamma(1), gammaTest, jupiter)
        build(dir, "build.gradle.kts" to script, *if (script == engines) sources else jupiterAlone)
        committed(dir)
        runner(dir, "test").build()
    }

    private fun gamma(value: Int, note: String = "") = "src/main/java/dev/sample/Gamma.java" to
        "package dev.sample;\npublic class Gamma { public int value() { int of = $value; return of; }$note }\n"

    private fun change(dir: File, value: Int = 1) =
        gamma(value, " public int more() { return $value; }").let { File(dir, it.first).writeText(it.second) }

    private fun decisions(dir: File) = File(dir, ".gradle/yoriwake").walkTopDown().single { it.name == "decisions.tsv" }.readText()

    private fun report(dir: File, name: String) = File(dir, "build/test-results/test/TEST-$name.xml")

    private data class Case(val suite: String, val className: String, val name: String)

    /** Every test of the report, with how it ended: `passed`, `failure` or the message of its `skipped`. */
    private fun cases(dir: File, at: String = "test-results/test"): Map<Case, String> {
        val found = mutableMapOf<Case, String>()
        File(dir, "build/$at").listFiles { file -> file.extension == "xml" }.orEmpty().forEach { file ->
            val suite = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
            val tests = suite.getElementsByTagName("testcase")
            assertEquals(suite.getAttribute("tests").toInt(), tests.length, file.name)
            assertEquals(suite.getAttribute("skipped").toInt(), suite.getElementsByTagName("skipped").length, file.name)
            for (index in 0 until tests.length) {
                val test = tests.item(index) as Element
                val skipped = test.getElementsByTagName("skipped").item(0) as Element?
                val how = skipped?.getAttribute("message") ?: if (test.getElementsByTagName("failure").length > 0) "failure" else "passed"
                val twice = found.put(Case(suite.getAttribute("name"), test.getAttribute("classname"), test.getAttribute("name")), how)
                assertEquals(null, twice, "${test.getAttribute("name")} is in the report twice")
            }
        }
        return found
    }

    private fun ran(dir: File) = cases(dir).filterValues { it == "passed" }.keys.map { it.className }.toSet()
}
