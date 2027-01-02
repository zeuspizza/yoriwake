package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A selecting run on Maven (`-Dyoriwake.select`) runs what a change reaches, and refuses where Gradle refuses. */
class SelectionFunctionalTest : SelectionFunctionalFixture() {

    private fun editCounter(project: File) {
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "an edit")
    }

    @Test
    fun `a build that names no goal records and selects as one asked for the POM's default goal`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "pom.xml").edit { it.replaceFirst("<build>", "<build>\n    <defaultGoal>clean verify</defaultGoal>") }
        git(project, "commit", "-q", "-am", "a default goal")
        FunctionalMaven.run(maven, project).succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }

        val selected = FunctionalMaven.run(maven, project, "-Dyoriwake.select").succeeded().output

        assertFalse("snapshot-absent" in selected, selected)
        assertContains(selected, "[yoriwake] app surefire:test (default-test) of 1 tests discovered: skipped=1")
    }

    @Test
    fun `a change to one class runs the tests that reach it`(@TempDir dir: File) {
        val project = captured(dir)
        // Greeter, which only the second test class loads: a class loaded earlier in the shared test
        // JVM would keep every test that ran after it.
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        val selecting = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selecting, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in selecting, output)
    }

    @Test
    fun `a red recording whose reports are an earlier run's gives the older map up before it is read`(@TempDir dir: File) {
        val project = captured(dir)
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Bye, \"") }

        val red = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-DdisableXmlReport=true", "-X").output

        assertContains(red, "BUILD FAILURE")
        assertContains(red, "so the older map is out of use until this one is written")
    }

    @Test
    fun `a test JVM that cannot start costs no map`(@TempDir dir: File) {
        val project = captured(dir)
        val version = File(File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }, "schema-version")
        assertTrue(version.isFile)

        val red = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Djvm=no-such-java").output

        assertContains(red, "BUILD FAILURE")
        assertContains(red, "is unchanged.", message = "the run was decoded")
        assertTrue(version.isFile, red)
    }

    @Test
    fun `the run after a recording that broke off while it wrote the map says so and runs every test`(@TempDir dir: File) {
        val project = captured(dir)
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        val inTheWay = File(map, "first-touch.tsv.tmp").apply { resolve("x").mkdirs() }
        assertContains(FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output, "so the next selecting run runs every test")
        inTheWay.deleteRecursively()
        editGreeter(project)

        val output = selecting(project)

        assertContains(output, "lib surefire:test (default-test): the last recording did not finish (java.io.FileNotFoundException")
        assertFalse("annotations" in output || "environment" in output, output)
        assertContains(output, "Running dev.demo.lib.CounterTest")
        assertContains(output, "Running dev.demo.lib.GreeterTest")
    }

    @Test
    fun `a recording run and a selecting run that leaves tests out print nothing into the result files`(@TempDir dir: File) {
        val project = captured(dir)

        val recorded = FunctionalMaven.printedByTests(project)
        assertTrue("dev.demo.lib.CounterTest" in recorded, "$recorded")
        assertEquals(emptyMap(), recorded.filterValues { it.isNotEmpty() })

        editGreeter(project)
        File(project, "lib/target/surefire-reports").deleteRecursively()
        val output = selecting(project)

        val selected = FunctionalMaven.printedByTests(File(project, "lib"))
        assertEquals(setOf("dev.demo.lib.GreeterTest"), selected.keys, output)
        assertEquals(emptyMap(), selected.filterValues { it.isNotEmpty() })
    }

    /** Changes Greeter and adds a test class with a `@TempDir` field and a constant declared [access]. */
    private fun addPeekTest(project: File, access: String) {
        File(project, "lib/src/test/java/dev/demo/lib/PeekTest.java").writeText(
            """
            package dev.demo.lib;
            import java.io.File;
            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.io.TempDir;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class PeekTest {
                $access static final int LENGTH = 10000;
                @TempDir File tempDir;
                @Test void greetsANumber() { assertEquals("Hello, 10000", new Greeter().greet("" + LENGTH)); }
            }
            """.trimIndent() + "\n",
        )
        git(project, "add", ".")
        editGreeter(project)
    }

    @Test
    fun `a new test class with a private constant beside a changed class still narrows`(@TempDir dir: File) {
        val project = captured(dir)
        addPeekTest(project, "private")

        val output = selecting(project)

        assertEquals(listOf("excluded", "SKIPPED"), counterDecision(project), output)
        assertContains(output, "Running dev.demo.lib.PeekTest")
        assertContains(output, "Running dev.demo.lib.GreeterTest")
        assertFalse("carries annotations the map did not record" in output, output)
    }

    @Test
    fun `a new test class with a public constant runs every test and says why it is not exempt`(@TempDir dir: File) {
        val project = captured(dir)
        addPeekTest(project, "public")

        val output = selecting(project)

        assertContains(output, "Running dev.demo.lib.CounterTest")
        assertContains(output, "the new-test exemption does not apply: dev.demo.lib.PeekTest cannot be recorded: it declares a compile-time constant")
    }

    @Test
    fun `a change inside a local class runs the tests that ran it, named by its binary name`(@TempDir dir: File) {
        val project = committed(dir)
        val greeter = File(project, "lib/src/main/java/dev/demo/lib/Greeter.java")
        greeter.writeText(
            """
            package dev.demo.lib;

            public class Greeter {
                public String greet(String name) {
                    class Salutation {
                        String of(String who) { return "Hello, " + who; }
                    }
                    return new Salutation().of(name);
                }
            }
            """.trimIndent() + "\n",
        )
        git(project, "commit", "-q", "-am", "a local class")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        greeter.edit { it.replace("\"Hello, \" + who", "\"Hello,\" + \" \" + who") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        val selecting = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selecting, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in selecting, output)
    }

    /** `lib`'s Surefire with [configuration], and a test class no `*erTest` pattern matches, committed and recorded. */
    private fun recordedWith(dir: File, configuration: String): Pair<File, String> {
        val project = committed(dir)
        intoPom(project, "lib", "<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration>$configuration</configuration></plugin></plugins></build>")
        File(project, "lib/src/test/java/dev/demo/lib/LooseTest.java").writeText(
            "package dev.demo.lib;\nclass LooseTest { @org.junit.jupiter.api.Test void loose() { new Greeter().greet(\"x\"); } }\n",
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "surefire")
        return project to FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output
    }

    @Test
    fun `an execution the POM pins to some tests records and selects among them, and names on the command line still decline`(@TempDir dir: File) {
        val (project, recorded) = recordedWith(dir, "<test>*erTest</test>")
        assertContains(recorded, "[yoriwake] lib surefire:test (default-test) map updated: ")
        editGreeter(project)

        val output = selecting(project)

        assertFalse("tests were named" in output, output)
        assertContains(output, "[yoriwake] lib surefire:test (default-test) of 2 tests discovered: ")
        assertContains(output, "Running dev.demo.lib.GreeterTest")
        assertFalse("Running dev.demo.lib.CounterTest" in output, output)
        assertFalse("Running dev.demo.lib.LooseTest" in output, output)

        val named = selecting(project, "-Dtest=CounterTest")
        assertContains(named, "tests were named with -Dtest=CounterTest")
    }

    @Test
    fun `a profile's test names tests for that build alone`(@TempDir dir: File) {
        val project = committed(dir)
        intoPom(
            project, "lib",
            "<profiles><profile><id>quick</id><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                "<configuration><test>CounterTest</test></configuration></plugin></plugins></build></profile></profiles>",
        )
        git(project, "commit", "-q", "-am", "a quick profile")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()

        val quick = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Pquick").succeeded().output

        assertContains(quick, "the run was filtered with <test>CounterTest</test>, which a profile or a property sets")
        assertContains(quick, "this run's coverage was not kept")
    }

    @Test
    fun `an execution the POM pins to one class may leave it out`(@TempDir dir: File) {
        val (project, _) = recordedWith(dir, "<test>CounterTest</test>")
        editGreeter(project)

        val output = selecting(project)

        assertContains(output, "[yoriwake] lib surefire:test (default-test) of 1 tests discovered: skipped=1")
        assertFalse("Running dev.demo.lib.CounterTest" in output, output)
    }

    @Test
    fun `a selecting run on several test JVMs prints one summary over all of them`(@TempDir dir: File) {
        val (project, _) = recordedWith(dir, "<forkCount>2</forkCount><reuseForks>false</reuseForks>")
        editGreeter(project)

        val output = selecting(project)

        val summary = output.lines().filter { "tests discovered" in it }
        assertEquals(1, summary.size, output)
        assertContains(summary.single(), "[yoriwake] lib surefire:test (default-test) of 3 tests discovered in 3 test JVMs: ")
        assertContains(summary.single(), "skipped=1")
        assertEquals(3, counterDecisionRows(project), output)
    }

    /** How many tests `lib`'s decision record holds. */
    private fun counterDecisionRows(project: File): Int {
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        return File(map, "decisions.tsv").readLines().count { it.isNotBlank() && !it.startsWith("#") }
    }

    @Test
    fun `an observing run runs every test and reports what selection would have done`(@TempDir dir: File) {
        val project = captured(dir)
        val unchanged = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.observe", "-Dyoriwake.base=HEAD").succeeded().output
        assertContains(unchanged, "[yoriwake] lib surefire:test (default-test) observed: every test ran, no test failed. Git shows no changed file since the last recording")
        assertFalse("running everything:" in unchanged, unchanged)
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.observe", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertContains(output, "Tests run: 2, Failures: 0")
        assertContains(output, "[yoriwake] lib surefire:test (default-test) observed: selection would have narrowed; no test failed; 0 would-be misses; 1 tests would have been skipped")
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        assertTrue(File(map, "observation.json").isFile, "no observation.json in $map")
    }

    @Test
    fun `a JUnit 3 suite none of whose tests is reached is left out and counted, one adapting a JUnit 4 class is not`(@TempDir dir: File) {
        val project = committed(dir)
        intoPom(
            project, "lib",
            "<dependencies><dependency><groupId>junit</groupId><artifactId>junit</artifactId><version>4.13.2</version>" +
                "<scope>test</scope></dependency><dependency><groupId>org.junit.vintage</groupId>" +
                "<artifactId>junit-vintage-engine</artifactId><scope>test</scope></dependency></dependencies>",
        )
        val tests = File(project, "lib/src/test/java/dev/demo/lib")
        File(tests, "ReachedCase.java").writeText(
            """
            package dev.demo.lib;
            public class ReachedCase extends junit.framework.TestCase {
                public void testTwice() { assertEquals(4, new Counter().twice(2)); }
            }
            """.trimIndent() + "\n",
        )
        // Its runner filters only the suite's top-level test, Sub, so testTwice goes with the whole class.
        File(tests, "NestedSuiteTest.java").writeText(
            """
            package dev.demo.lib;
            import junit.framework.TestSuite;
            public class NestedSuiteTest {
                public static junit.framework.Test suite() {
                    TestSuite sub = new TestSuite("Sub");
                    sub.addTestSuite(ReachedCase.class);
                    TestSuite top = new TestSuite("Top");
                    top.addTest(sub);
                    return top;
                }
            }
            """.trimIndent() + "\n",
        )
        File(tests, "Adapted.java").writeText(
            """
            package dev.demo.lib;
            public class Adapted {
                @org.junit.Test public void twice() { org.junit.Assert.assertEquals(4, new Counter().twice(2)); }
            }
            """.trimIndent() + "\n",
        )
        File(tests, "AdapterSuiteTest.java").writeText(
            """
            package dev.demo.lib;
            public class AdapterSuiteTest {
                public static junit.framework.Test suite() { return new junit.framework.JUnit4TestAdapter(Adapted.class); }
            }
            """.trimIndent() + "\n",
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "JUnit 3 suites")
        // A JVM per class, so the suite is not kept for running after the change in a shared JVM.
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.isolatedCapture").succeeded()
        editGreeter(project)

        val observed = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.observe", "-Dyoriwake.base=HEAD~1")
            .succeeded().output
        val suite = { name: String -> libDecisions(project).entries.single { "[runner:dev.demo.lib.$name]" in it.key }.value }
        // The suite's test and CounterTest's; the adapted class runs whole.
        assertContains(observed, "no test failed; 0 would-be misses; 2 tests would have been skipped")
        assertTrue(observed.lines().any { "Tests run: 1, Failures: 0" in it && ("NestedSuiteTest" in it || "ReachedCase" in it) }, observed)

        val selected = selecting(project)
        assertEquals(listOf("excluded", "SKIPPED"), suite("NestedSuiteTest"), selected)
        assertEquals(listOf("included", "CLASS_RUNS_WHOLE"), suite("AdapterSuiteTest"), selected)
        assertEquals(listOf("excluded", "SKIPPED"), counterDecision(project), selected)
        assertFalse(selected.lines().any { "Tests run:" in it && ("NestedSuiteTest" in it || "ReachedCase" in it) }, selected)
        assertTrue(selected.lines().any { "Tests run: 1, Failures: 0" in it && ("AdapterSuiteTest" in it || "Adapted" in it) }, selected)
    }

    @Test
    fun `a Platform Suite whose tests are all left out does not run, and the build passes`(@TempDir dir: File) {
        val project = committed(dir)
        intoPom(
            project, "lib",
            "<dependencies><dependency><groupId>org.junit.platform</groupId><artifactId>junit-platform-suite</artifactId>" +
                "<scope>test</scope></dependency></dependencies>",
        )
        val tests = File(project, "lib/src/test/java/dev/demo/lib")
        // Not named as a test, so only the suite runs it.
        File(tests, "Member.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            class Member {
                @Test void twice() { org.junit.jupiter.api.Assertions.assertEquals(4, new Counter().twice(2)); }
            }
            """.trimIndent() + "\n",
        )
        File(tests, "PlatformSuiteTest.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.platform.suite.api.*;
            @Suite @SelectClasses(Member.class)
            class PlatformSuiteTest {}
            """.trimIndent() + "\n",
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a Platform suite")
        // A JVM per class, so the suite is not kept for running after the change in a shared JVM.
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.isolatedCapture").succeeded()
        editGreeter(project)

        val selected = selecting(project)

        assertEquals(
            listOf("excluded", "SKIPPED"),
            libDecisions(project).entries.single { "[suite:dev.demo.lib.PlatformSuiteTest]" in it.key }.value, selected,
        )
        assertContains(selected, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.PlatformSuiteTest" in selected || "in dev.demo.lib.Member" in selected, selected)
    }

    @Test
    fun `a pin on a Platform Suite keeps every test under it, one on a member that member alone`(@TempDir dir: File) {
        val project = committed(dir)
        intoPom(
            project, "lib",
            "<dependencies><dependency><groupId>org.junit.platform</groupId><artifactId>junit-platform-suite</artifactId>" +
                "<scope>test</scope></dependency></dependencies>",
        )
        val tests = File(project, "lib/src/test/java/dev/demo/lib")
        fun member(name: String) = File(tests, "$name.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            class $name {
                @Test void twice() { org.junit.jupiter.api.Assertions.assertEquals(4, new Counter().twice(2)); }
            }
            """.trimIndent() + "\n",
        )
        fun suite(name: String, held: String, tag: String = "") = File(tests, "$name.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.jupiter.api.Tag;
            import org.junit.platform.suite.api.*;
            @Suite @SelectClasses({$held}) $tag
            class $name {}
            """.trimIndent() + "\n",
        )
        // Not named as tests, so only the suites run them.
        for (name in listOf("Member", "Deep", "Declared", "Named", "Scoped", "Alone", "Beside")) member(name)
        suite("Inner", "Deep.class")
        suite("TaggedSuiteTest", "Member.class, Inner.class", "@Tag(\"yoriwake-always-run\")")
        suite("DeclaringSuiteTest", "Declared.class", "@Tag(\"yoriwake-depends-on:src/main/java/dev/demo/lib/Greeter.java\")")
        suite("NamedSuiteTest", "Named.class")
        suite("ScopedSuiteTest", "Scoped.class")
        suite("PlainSuiteTest", "Alone.class, Beside.class")
        configured(
            project,
            "<alwaysRun><pattern>dev.demo.lib.NamedSuiteTest</pattern><pattern>dev.demo.lib.Alone</pattern></alwaysRun>" +
                "<dependsOn><entry>default-test=/lib/src/main/java/dev/demo/lib/Greeter.java{*ScopedSuiteTest}</entry></dependsOn>",
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "Platform suites")
        // A JVM per class, so no suite is kept for running after the change in a shared JVM.
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.isolatedCapture").succeeded()
        editGreeter(project)

        val selected = selecting(project)

        val reasons = libDecisions(project).filterKeys { "[suite:" in it && "[method:" in it }
            .entries.associate { (id, row) -> id.substringAfterLast("[class:dev.demo.lib.").substringBefore("]") to row[1] }
        assertEquals(
            mapOf(
                "Member" to "ALWAYS_RUN", "Deep" to "ALWAYS_RUN", "Named" to "ALWAYS_RUN", "Alone" to "ALWAYS_RUN",
                "Declared" to "DECLARES_CHANGED_PATH", "Scoped" to "DECLARES_CHANGED_PATH", "Beside" to "SKIPPED",
            ),
            reasons, selected,
        )
        assertFalse("matched NO test" in selected, selected)
    }

    @Test
    fun `an unnamed JUnit 3 suite inside a Platform Suite runs whole when the change reaches one of its tests`(@TempDir dir: File) {
        val project = committed(dir)
        intoPom(
            project, "lib",
            "<dependencies><dependency><groupId>junit</groupId><artifactId>junit</artifactId><version>4.13.2</version>" +
                "<scope>test</scope></dependency><dependency><groupId>org.junit.vintage</groupId>" +
                "<artifactId>junit-vintage-engine</artifactId><scope>test</scope></dependency><dependency>" +
                "<groupId>org.junit.platform</groupId><artifactId>junit-platform-suite</artifactId>" +
                "<scope>test</scope></dependency></dependencies>",
        )
        val tests = File(project, "lib/src/test/java/dev/demo/lib")
        // Neither is named as a test, so only the Platform suite runs them.
        File(tests, "GreetCase.java").writeText(
            """
            package dev.demo.lib;
            public class GreetCase extends junit.framework.TestCase {
                public void testGreets() { assertEquals("Hello, Ada", new Greeter().greet("Ada")); }
            }
            """.trimIndent() + "\n",
        )
        File(tests, "TwiceCase.java").writeText(
            """
            package dev.demo.lib;
            public class TwiceCase extends junit.framework.TestCase {
                public void testTwice() { assertEquals(4, new Counter().twice(2)); }
            }
            """.trimIndent() + "\n",
        )
        File(tests, "Unnamed.java").writeText(
            """
            package dev.demo.lib;
            import junit.framework.TestSuite;
            public class Unnamed {
                public static junit.framework.Test suite() {
                    TestSuite all = new TestSuite();
                    all.addTestSuite(TwiceCase.class);
                    all.addTestSuite(GreetCase.class);
                    return all;
                }
            }
            """.trimIndent() + "\n",
        )
        File(tests, "PlatformSuiteTest.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.platform.suite.api.*;
            @Suite @SelectClasses(Unnamed.class)
            public class PlatformSuiteTest {}
            """.trimIndent() + "\n",
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a Platform suite over a JUnit 3 suite")
        // A JVM per class. TwiceCase runs before Greeter is loaded, so only its suite keeps it.
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.isolatedCapture").succeeded()
        editGreeter(project)
        val reports = File(project, "lib/target/surefire-reports").also { it.deleteRecursively() }

        val selected = selecting(project)

        val rows = libDecisions(project).filterKeys { "[suite:dev.demo.lib.PlatformSuiteTest]" in it && "[test:" in it }
        assertEquals(listOf("included", "REACHES_CHANGE"), rows.entries.single { "testGreets" in it.key }.value, "$rows\n$selected")
        assertEquals(listOf("included", "CLASS_RUNS_WHOLE"), rows.entries.single { "testTwice" in it.key }.value, "$rows\n$selected")
        assertEquals(listOf("excluded", "SKIPPED"), counterDecision(project), selected)
        val cases = reports.listFiles { f: File -> f.name.endsWith(".xml") }.orEmpty()
            .joinToString("") { it.readText() }
        for (test in listOf("testGreets", "testTwice")) assertContains(cases, "name=\"$test\"", message = selected)
    }

    /**
     * The demo with commons-lang3 on `lib`'s test classpath at `${lang3.version}`, 3.17.0 unless set,
     * the property left out of the environment comparison; captured.
     */
    private fun capturedWithLang3(dir: File): File = committed(dir).also { project ->
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <properties><lang3.version>3.17.0</lang3.version></properties>\n" +
                    "  <dependencies><dependency><groupId>org.apache.commons</groupId><artifactId>commons-lang3</artifactId>" +
                    "<version>${'$'}{lang3.version}</version><scope>test</scope></dependency></dependencies>",
            )
        }
        git(project, "commit", "-q", "-am", "commons-lang3")
        // Surefire hands the test JVM the property too; left out, so the classpath answers.
        configured(project, "<systemPropertyIgnore><property>lang3.version</property></systemPropertyIgnore>")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")
    }

    @Test
    fun `a dependency a version property resolves to another version runs every test`(@TempDir dir: File) {
        val project = capturedWithLang3(dir)

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", "-Dlang3.version=3.16.0",
        ).succeeded().output

        assertContains(output, "dependencies on this task's classpath changed since the map was captured")
        assertContains(output, "commons-lang3")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `an unchanged classpath selects as before`(@TempDir dir: File) {
        val project = capturedWithLang3(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        val selecting = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selecting, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in selecting, output)
        assertFalse("dependencies on this task's classpath changed" in output, output)
    }

    /** A one-class library at [version], [value] its answer, installed into the shared local repository. */
    private fun installLibrary(dir: File, groupId: String, version: String, value: Int) {
        val library = File(dir, "library").apply { deleteRecursively() }
        File(library, "src/main/java/dev/library/Answer.java").apply { parentFile.mkdirs() }
            .writeText("package dev.library;\npublic class Answer { public static int value() { return $value; } }\n")
        File(library, "pom.xml").writeText(
            """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>$groupId</groupId>
              <artifactId>answer</artifactId>
              <version>$version</version>
              <properties><maven.compiler.release>17</maven.compiler.release></properties>
              <build><pluginManagement><plugins>
                <plugin><artifactId>maven-resources-plugin</artifactId><version>3.3.1</version></plugin>
                <plugin><artifactId>maven-compiler-plugin</artifactId><version>3.13.0</version></plugin>
                <plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version></plugin>
                <plugin><artifactId>maven-jar-plugin</artifactId><version>3.4.2</version></plugin>
                <plugin><artifactId>maven-install-plugin</artifactId><version>3.1.3</version></plugin>
              </plugins></pluginManagement></build>
            </project>
            """.trimIndent(),
        )
        FunctionalMaven.run(maven, library, "install").succeeded()
    }

    @Test
    fun `a SNAPSHOT dependency replaced in the repository runs every test`(@TempDir dir: File) {
        // Coordinates of this test's own, so no other test resolves the library it replaces.
        val groupId = "dev.replaced${System.nanoTime()}"
        try {
            installLibrary(dir, groupId, "1.0-SNAPSHOT", 1)
            val project = committed(File(dir, "project"))
            File(project, "lib/pom.xml").edit {
                it.replace(
                    "<artifactId>lib</artifactId>",
                    "<artifactId>lib</artifactId>\n  <dependencies><dependency><groupId>$groupId</groupId><artifactId>answer</artifactId>" +
                        "<version>1.0-SNAPSHOT</version><scope>test</scope></dependency></dependencies>",
                )
            }
            git(project, "commit", "-q", "-am", "a SNAPSHOT dependency")
            FunctionalMaven.run(maven, project, "verify").succeeded()
            editGreeter(project)
            installLibrary(dir, groupId, "1.0-SNAPSHOT", 2)

            val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
                .succeeded().output

            assertContains(output, "dependencies on this task's classpath changed since the map was captured")
            assertContains(output, "answer-1.0-SNAPSHOT.jar")
            assertContains(output, "Tests run: 2, Failures: 0")
        } finally {
            File(FunctionalMaven.localRepo, groupId.replace('.', '/')).deleteRecursively()
        }
    }

    /**
     * The demo with release 1.0 of a library of [groupId]'s on `lib`'s test classpath, captured, then
     * a Greeter edit committed and a selecting run that narrows and leaves its record.
     */
    private fun selectedWithRelease(dir: File, groupId: String): File {
        installLibrary(dir, groupId, "1.0", 1)
        return committed(File(dir, "project")).also { project ->
            File(project, "lib/pom.xml").edit {
                it.replace(
                    "<artifactId>lib</artifactId>",
                    "<artifactId>lib</artifactId>\n  <dependencies><dependency><groupId>$groupId</groupId><artifactId>answer</artifactId>" +
                        "<version>1.0</version><scope>test</scope></dependency></dependencies>",
                )
            }
            git(project, "commit", "-q", "-am", "a released dependency")
            FunctionalMaven.run(maven, project, "verify").succeeded()
            editGreeter(project)
            val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
                .succeeded().output
            assertFalse("in dev.demo.lib.CounterTest" in output, output)
        }
    }

    @Test
    fun `a release installed again at its version makes a complement run every test`(@TempDir dir: File) {
        val groupId = "dev.reinstalled${System.nanoTime()}"
        try {
            val project = selectedWithRelease(dir, groupId)
            installLibrary(dir, groupId, "1.0", 2)

            val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

            assertContains(output, "differs from this run in the test runtime classpath")
            assertContains(output, "Tests run: 2, Failures: 0")
        } finally {
            File(FunctionalMaven.localRepo, groupId.replace('.', '/')).deleteRecursively()
        }
    }

    @Test
    fun `a release copied over in the local repository, its tracking file untouched, makes a complement run every test`(@TempDir dir: File) {
        val groupId = "dev.copied${System.nanoTime()}"
        val other = "dev.other${System.nanoTime()}"
        try {
            val project = selectedWithRelease(dir, groupId)
            val jar = File(FunctionalMaven.localRepo, "${groupId.replace('.', '/')}/answer/1.0/answer-1.0.jar")
            val tracking = File(jar.parentFile, "_remote.repositories")
            val tracked = tracking.takeIf(File::isFile)?.readText()
            installLibrary(dir, other, "1.0", 2)
            File(FunctionalMaven.localRepo, "${other.replace('.', '/')}/answer/1.0/answer-1.0.jar").copyTo(jar, overwrite = true)

            val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

            assertEquals(tracked, tracking.takeIf(File::isFile)?.readText())
            assertContains(output, "differs from this run in the test runtime classpath")
            assertContains(output, "Tests run: 2, Failures: 0")
        } finally {
            File(FunctionalMaven.localRepo, groupId.replace('.', '/')).deleteRecursively()
            File(FunctionalMaven.localRepo, other.replace('.', '/')).deleteRecursively()
        }
    }

    @Test
    fun `a selecting run on a tree that is not clean leaves no record, so a complement runs every test`(@TempDir dir: File) {
        val project = captured(dir)
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD").succeeded()
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

        assertContains(output, "no selection.tsv for lib surefire:test (default-test)")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a change committed after the capture runs its tests though the base is newer`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        val selecting = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selecting, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in selecting, output)
    }

    @Test
    fun `a default base read before HEAD moved still selects in a later execution`(@TempDir dir: File) {
        // `app`, before it compiles, fast-forwards the checkout to the branch `later`: nothing while
        // that branch is where HEAD is, as at the capture.
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
            File(project, "app/pom.xml").edit {
                it.replace(
                    "</dependencies>",
                    "</dependencies>\n  <build><plugins><plugin>\n" +
                        "    <groupId>org.codehaus.mojo</groupId><artifactId>exec-maven-plugin</artifactId><version>3.5.0</version>\n" +
                        "    <executions><execution><id>move-head</id><phase>initialize</phase><goals><goal>exec</goal></goals>\n" +
                        "      <configuration><executable>git</executable><workingDirectory>\${project.basedir}</workingDirectory>\n" +
                        "        <arguments><argument>merge</argument><argument>--ff-only</argument><argument>later</argument></arguments>\n" +
                        "      </configuration></execution></executions>\n" +
                        "  </plugin></plugins></build>",
                )
            }
            File(project, ".gitignore").writeText("target/\n")
            git(project, "init", "-q")
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "demo")
            git(project, "branch", "-M", "main")
            git(project, "branch", "later")
        }
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app").succeeded()
        git(project, "checkout", "-q", "-b", "feature")
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")
        val feature = git(project, "rev-parse", "HEAD")
        git(project, "checkout", "-q", "-B", "later")
        File(project, "app/src/main/java/dev/demo/app/App.java").edit { it.replace("greet(\"app\")", "greet(\"a\" + \"pp\")") }
        git(project, "commit", "-q", "-am", "an edit made while the build runs")
        git(project, "checkout", "-q", "feature")

        // No base named: `lib`'s execution reads the default one, the merge base with `main`, with
        // HEAD still at the Greeter edit; `app`'s reuses it after HEAD moved.
        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", "-Dyoriwake.select").succeeded().output

        assertEquals(feature, git(project, "rev-parse", "HEAD~1"), output)
        val lib = selectingLine(output, "lib")
        val app = selectingLine(output, "app")
        assertContains(lib, "(merge base with main): 1 changed classes")
        // The same base, and the change set asked again: the edit HEAD moved to is in it.
        assertEquals(lib.substringBefore(": "), app.substringBefore(": "), output)
        assertContains(app, "(merge base with main): 2 changed classes")
        assertContains(output, "Running dev.demo.lib.GreeterTest")
        assertFalse("Running dev.demo.lib.CounterTest" in output, output)
        assertContains(output, "Running dev.demo.app.AppTest")
    }

    @Test
    fun `a selecting run that stops after a failure leaves no record, so a complement runs every test`(@TempDir dir: File) {
        // The environment comparison leaves the flag out, so the selecting run narrows.
        val project = captured(dir)
        editGreeter(project)
        val stopAfter = "-Dsurefire.skipAfterFailureCount=1"
        val selecting = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", stopAfter)
            .succeeded().output
        val selected = selecting.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selected, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in selected, selecting)

        // The stamps agree, so only the missing record can refuse.
        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", stopAfter).succeeded().output

        assertContains(output, "no selection.tsv for lib surefire:test (default-test) in this build's map directory")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a module whose every test is left out passes under failIfNoTests`(@TempDir dir: File) {
        // The same properties on every run: the test JVM's environment and the complement's stamp both compare them.
        val arguments = arrayOf("verify", "-pl", "lib,app", "-DfailIfNoTests=true")
        val project = committed(dir).also { FunctionalMaven.run(maven, it, *arguments).succeeded() }
        editGreeter(project)
        assertContains(
            FunctionalMaven.run(maven, project, *arguments, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output,
            "in dev.demo.app.AppTest",
        )

        // app's one test ran in the selecting run, so the complement leaves out every test app has.
        val output = FunctionalMaven.run(maven, project, *arguments, "-Dyoriwake.complement").succeeded().output

        assertContains(output, "in dev.demo.lib.CounterTest")
        assertFalse("in dev.demo.app.AppTest" in output, output)
    }

    @Test
    fun `a refused selection that finds no test fails under failIfNoTests, as the build does without it`(@TempDir dir: File) {
        val arguments = arrayOf("verify", "-pl", "lib", "-DfailIfNoTests=true")
        val project = committed(dir)
        fun assertFails(vararg run: String) {
            val result = FunctionalMaven.run(maven, project, *arguments, "-Dgroups=typo", *run)

            assertNotEquals(0, result.exitCode, result.output)
            assertContains(result.output, "No tests were executed!")
        }
        assertFails("-Dyoriwake.enabled=false")
        // With no map to select from.
        assertFails("-Dyoriwake.select", "-Dyoriwake.base=HEAD")

        FunctionalMaven.run(maven, project, *arguments).succeeded()
        editGreeter(project)
        // The tag is a property of the test JVM's, so the environment differs from the map's.
        assertFails("-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
    }

    /** The plugin's `<configuration>` in the root POM, given [xml]; committed. */
    private fun configured(project: File, xml: String) {
        File(project, "pom.xml").edit {
            it.replace("<extensions>true</extensions>\n      </plugin>", "<extensions>true</extensions>\n        <configuration>$xml</configuration>\n      </plugin>")
        }
        git(project, "commit", "-q", "-am", "configure yoriwake")
    }

    @Test
    fun `on a branch fullRunBranches lists a selecting run runs everything and records the map`(@TempDir dir: File) {
        val project = captured(dir)
        git(project, "branch", "-M", "main")
        configured(project, "<fullRunBranches><branch>main</branch></fullRunBranches>")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertContains(output, "on branch main, and fullRunBranches lists `main`, so selection is declined")
        // Maven's flag, as the run was asked with: `-P` selects a Maven profile.
        assertContains(output, "every test runs as on a run without -Dyoriwake.select.")
        assertFalse("-Pyoriwake" in output, output)
        assertContains(output, "Tests run: 2, Failures: 0")
        assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
    }

    @Test
    fun `more changed paths than largeChangeThreshold run everything`(@TempDir dir: File) {
        val project = captured(dir)
        configured(project, "<largeChangeThreshold>1</largeChangeThreshold>")
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "two edits")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertContains(output, "Analysing a change this size costs more than it saves")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a largeChangeThreshold below one fails the build`(@TempDir dir: File) {
        val project = committed(dir)
        configured(project, "<largeChangeThreshold>0</largeChangeThreshold>")

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib")

        assertContains(result.output, "largeChangeThreshold is 0; it counts changed paths, so it must be 1 or more")
        assertTrue(result.exitCode != 0, result.output)
    }

    @Test
    fun `a selecting run against a reactor module from a repository runs every test`(@TempDir dir: File) {
        val project = captured(dir)
        FunctionalMaven.run(maven, project, "install", "-pl", ":demo-maven,:lib", "-DskipTests").succeeded()

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "app", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        assertContains(output, "[yoriwake] app surefire:test (default-test) declined, reactor-module-from-repository: lib")
        assertFalse("app surefire:test (default-test) selecting against" in output, output)
    }

    @Test
    fun `a change in a module this execution cannot see selects nothing`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        // Neither depends on lib, and their classes hold `java`, `dev` and `demo`: single names of
        // the changed path, never a path to it.
        listOf("kotlin", "modp").forEach { module ->
            assertContains(selectingLine(output, module), "1 in modules that are not on this task's classpath", message = output)
        }
        assertFalse("Running dev.demo.kt.AreaTest" in output, output)
        assertFalse("Running dev.demo.modp.ModTest" in output, output)
        assertContains(output, "Running dev.demo.lib.GreeterTest")
        assertFalse("Running dev.demo.lib.CounterTest" in output, output)
    }

    @Test
    fun `under otherModulesStrict a change in a module this execution cannot see runs its tests`(@TempDir dir: File) {
        // The setting itself, and strict, which turns it on.
        listOf(arrayOf("-Dyoriwake.otherModulesStrict"), FunctionalMaven.STRICT_AFTER_PLAIN_RECORDING).forEach { flags ->
            val flag = flags.first()
            val project = captured(File(dir, flag.substringAfter('.')))
            editGreeter(project)

            val output = FunctionalMaven.run(
                maven, project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", *flags,
            ).succeeded().output

            assertFalse("not on this task's classpath" in selectingLine(output, "modp"), "$flag: $output")
            assertContains(output, "Running dev.demo.modp.ModTest", message = flag)
        }
    }

    @Test
    fun `a change in a module this execution does depend on still selects its tests`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertFalse("not on this task's classpath" in selectingLine(output, "app"), output)
        assertContains(output, "Running dev.demo.app.AppTest")
    }

    @Test
    fun `a changed test class of a module this execution depends on is no change when no classpath entry carries it`(@TempDir dir: File) {
        val project = captured(dir)
        File(project, "lib/src/test/java/dev/demo/lib/CounterTest.java").edit { it.replace("assertEquals(4, new Counter().twice(2))", "assertEquals(6, new Counter().twice(3))") }
        git(project, "commit", "-q", "-am", "a test edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertContains(selectingLine(output, "app"), "1 compiled to classes no entry of this task's classpath carries", message = output)
        assertFalse("Running dev.demo.app.AppTest" in output, output)
        assertContains(output, "Running dev.demo.lib.CounterTest")
    }

    @Test
    fun `a changed test class a test-jar puts on the classpath is still judged`(@TempDir dir: File) {
        val project = committed(dir)
        intoPom(
            project, "lib",
            "<build><plugins><plugin><artifactId>maven-jar-plugin</artifactId>" +
                "<executions><execution><goals><goal>test-jar</goal></goals></execution></executions></plugin></plugins></build>",
        )
        File(project, "app/pom.xml").edit {
            it.replace(
                "</dependencies>",
                "<dependency><groupId>dev.demo</groupId><artifactId>lib</artifactId><version>1.0</version>" +
                    "<type>test-jar</type><scope>test</scope></dependency>\n  </dependencies>",
            )
        }
        git(project, "commit", "-q", "-am", "app tests against lib's test-jar")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/test/java/dev/demo/lib/CounterTest.java").edit { it.replace("assertEquals(4, new Counter().twice(2))", "assertEquals(6, new Counter().twice(3))") }
        git(project, "commit", "-q", "-am", "a test edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        // Judged by coverage and absence as before, whatever that decides.
        assertFalse("no entry of this task's classpath carries" in selectingLine(output, "app"), output)
    }

    @Test
    fun `a changed constant in one module selects the test of the class in another that copied it`(@TempDir dir: File) {
        val project = committed(dir)
        val limits = File(project, "lib/src/main/java/dev/demo/lib/Limits.java")
        limits.writeText(
            """
            package dev.demo.lib;
            public class Limits {
                public static final int MAX = 10;
                public int max() { return MAX; }
            }
            """.trimIndent()
        )
        // javac copies MAX into Gate, which then names Limits nowhere.
        File(project, "app/src/main/java/dev/demo/app/Gate.java").writeText(
            """
            package dev.demo.app;
            public class Gate {
                public String classify(int n) { return n == dev.demo.lib.Limits.MAX ? "max" : "other"; }
            }
            """.trimIndent()
        )
        fun appTest(name: String, body: String) = File(project, "app/src/test/java/dev/demo/app/$name.java").writeText(
            """
            package dev.demo.app;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            import org.junit.jupiter.api.Test;
            class $name { @Test void passes() { $body } }
            """.trimIndent()
        )
        appTest("GateTest", "assertTrue(new Gate().classify(3).length() > 0);")
        appTest("LimitsTest", "assertTrue(new dev.demo.lib.Limits().max() > 0);")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a constant and the class that copies it")
        // By name AppTest runs first, before the shared test JVM loads Gate or Limits.
        val byName = "-Dsurefire.runOrder=alphabetical"
        FunctionalMaven.run(maven, project, "verify", byName).succeeded()
        limits.edit { it.replace("MAX = 10", "MAX = 11") }
        git(project, "commit", "-q", "-am", "the constant moves")

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib,app", byName, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1",
        ).succeeded().output

        // `lib`, where no test runs the class, says so as its reason; the build itself refuses in neither module.
        assertFalse("Limits declares a compile-time constant" in output, output)
        assertTrue(
            output.lines().any { "changed with no source change behind them" in it && "dev.demo.app.Gate" in it },
            "Gate was not recompiled with the new value, or the comparison did not name it:\n$output",
        )
        assertContains(output, "Running dev.demo.app.GateTest")
        assertContains(output, "Running dev.demo.app.LimitsTest")
        assertFalse("Running dev.demo.app.AppTest" in output, output)
    }

    @Test
    fun `a changed annotation selects the test that reads it and leaves an unrelated test out`(@TempDir dir: File) {
        val project = committed(dir)
        fun app(root: String, name: String, body: String) =
            File(project, "app/src/$root/java/dev/demo/app/$name.java").also { it.writeText(body.trimIndent()) }
        app(
            "main", "Mode",
            """
            package dev.demo.app;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            public @interface Mode { String value(); }
            """,
        )
        val gate = app(
            "main", "Gate",
            """
            package dev.demo.app;
            @Mode("a")
            public class Gate { public int one() { return 1; } }
            """,
        )
        fun appTest(name: String, body: String) = app(
            "test", name,
            """
            package dev.demo.app;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            import org.junit.jupiter.api.Test;
            class $name { @Test void passes() { $body } }
            """,
        )
        // Stands in for a framework's scan: it reads Gate's annotation and runs no line of it.
        appTest("BScanTest", "assertTrue(Gate.class.getAnnotation(Mode.class).value().length() > 0);")
        appTest("GateTest", "assertTrue(new Gate().one() > 0);")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "an annotated class and a test that reads the annotation")
        // By name AppTest runs first, before the shared test JVM loads Gate, and BScanTest is the
        // test that loads it.
        val byName = "-Dsurefire.runOrder=alphabetical"
        FunctionalMaven.run(maven, project, "verify", byName).succeeded()
        gate.edit { it.replace("@Mode(\"a\")", "@Mode(\"b\")") }
        git(project, "commit", "-q", "-am", "the annotation's value moves")

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib,app", byName, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1",
        ).succeeded().output

        assertFalse("carries annotations" in output, output)
        assertContains(output, "Running dev.demo.app.BScanTest")
        assertContains(output, "Running dev.demo.app.GateTest")
        assertFalse("Running dev.demo.app.AppTest" in output, output)
    }

    @Test
    fun `a scheduled full run falls due after fullRunEveryBuilds builds`(@TempDir dir: File) {
        val project = committed(dir)
        configured(project, "<fullRunEveryBuilds>2</fullRunEveryBuilds>")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")
        val select = arrayOf("verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")

        val first = FunctionalMaven.run(maven, project, *select).succeeded().output
        val second = FunctionalMaven.run(maven, project, *select).succeeded().output

        assertContains(first, "[yoriwake] lib surefire:test (default-test) selecting against ")
        assertContains(second, "2 builds since the last full run")
        assertContains(second, "Tests run: 2, Failures: 0")
    }

    /** A capture, a Greeter edit committed, and a selecting run that narrows and leaves its record. */
    private fun selectedOnce(dir: File): File = captured(dir).also { project ->
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")
        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output
        assertContains(output, "in dev.demo.lib.GreeterTest")
    }

    @Test
    fun `a complement run runs what the selecting run left out`(@TempDir dir: File) {
        val project = selectedOnce(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

        assertContains(output, "leaving out the 1 tests the selecting run at ")
        assertContains(output, "in dev.demo.lib.CounterTest")
        assertFalse("in dev.demo.lib.GreeterTest" in output.substringAfter("leaving out the "), output)
    }

    @Test
    fun `under complementStampStrict an untracked file a test reads by path that differs makes a complement run every test`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, ".gitignore").appendText("\nlocal.txt\n")
        val local = File(project, "local.txt").apply { writeText("one") }
        File(project, "lib/src/test/java/dev/demo/lib/LocalTest.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            class LocalTest {
                @Test void reads() throws Exception {
                    new Greeter();
                    java.nio.file.Files.readString(java.nio.file.Path.of("../local.txt"));
                }
            }
            """.trimIndent()
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a test that reads an ignored file")
        val strict = "-Dyoriwake.complementStampStrict"
        FunctionalMaven.run(maven, project, "verify").succeeded()
        editGreeter(project)
        val selecting = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", strict)
            .succeeded().output
        assertContains(selecting, "in dev.demo.lib.LocalTest")
        val same = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", strict).succeeded().output
        assertContains(same, "leaving out the 2 tests the selecting run at ")

        local.writeText("two")
        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", strict).succeeded().output

        assertContains(output, "differs from this run in `local.txt`, which a test reads by its path")
        listOf("GreeterTest", "CounterTest", "LocalTest").forEach { assertContains(output, "in dev.demo.lib.$it") }
    }

    @Test
    fun `on Maven 4 a complement run after a selecting run that gave the project its root narrows`(@TempDir dir: File) {
        val maven4 = FunctionalMaven.PRE_RELEASE
        val project = committed(dir)
        FunctionalMaven.run(maven4, project, "verify").succeeded()
        // A fresh checkout of a project that commits no `.mvn`: the selecting run starts without a
        // root and, packaging, creates `.mvn/target/project-local-repo`, which the complement sees.
        File(project, ".mvn").deleteRecursively()
        editGreeter(project)
        val selecting = FunctionalMaven.run(maven4, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output
        assertContains(selecting, "in dev.demo.lib.GreeterTest")
        assertTrue(File(project, ".mvn/target/project-local-repo").isDirectory, selecting)

        val output = FunctionalMaven.run(maven4, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

        assertContains(output, "leaving out the 1 tests the selecting run at ")
        assertContains(output, "in dev.demo.lib.CounterTest")
    }

    @Test
    fun `a complement run with another user property runs everything and names the configuration`(@TempDir dir: File) {
        val project = selectedOnce(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", "-Ddemo.flag=on")
            .succeeded().output

        assertContains(output, "differs from this run in")
        assertContains(output, "configuration")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a complement run with another value in the systemPropertiesFile runs everything`(@TempDir dir: File) {
        // Beside the checkout, so no change to the tree says it changed.
        val project = committed(dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration><systemPropertiesFile>../../local.properties</systemPropertiesFile></configuration>" +
                    "</plugin></plugins></build>",
            )
        }
        git(project, "commit", "-q", "-am", "a properties file")
        File(dir, "local.properties").writeText("mode=fast\n")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        editGreeter(project)
        val selected = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output
        assertContains(selected, "in dev.demo.lib.GreeterTest")
        File(dir, "local.properties").writeText("mode=slow\n")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

        assertContains(output, "differs from this run in")
        assertContains(output, "configuration")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    /**
     * As [selectedOnce], with lib's Surefire setting the system property `mode` and every run so far
     * passing `-Dmode=fast`: the test JVM gets the command line's value, not the POM's.
     */
    private fun selectedOnceUnderModeFast(dir: File): File = committed(dir).also { project ->
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration><systemPropertyVariables><mode>pom</mode></systemPropertyVariables></configuration>" +
                    "</plugin></plugins></build>",
            )
        }
        git(project, "commit", "-q", "-am", "a system property")
        FunctionalMaven.run(maven, project, "verify", "-Dmode=fast").succeeded()
        editGreeter(project)
        val selected = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", "-Dmode=fast")
            .succeeded().output
        assertContains(selected, "in dev.demo.lib.GreeterTest")
    }

    @Test
    fun `a complement run with another user property a systemPropertyVariables entry names runs everything`(@TempDir dir: File) {
        val project = selectedOnceUnderModeFast(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", "-Dmode=slow")
            .succeeded().output

        assertContains(output, "differs from this run in")
        assertContains(output, "configuration")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a complement run with the same user property a systemPropertyVariables entry names narrows`(@TempDir dir: File) {
        val project = selectedOnceUnderModeFast(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", "-Dmode=fast")
            .succeeded().output

        assertContains(output, "leaving out the 1 tests the selecting run at ")
    }

    @Test
    fun `with a trusted-map list a complement reading this build's own record runs everything`(@TempDir dir: File) {
        val project = selectedOnce(dir)
        File(project, "trusted.txt").writeText("")

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", "-Dyoriwake.trustedMaps=trusted.txt",
        ).succeeded().output

        assertContains(output, "is not one the trusted-map list vouches for")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `tests named with -Dtest all run in a selecting run`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1",
            "-Dtest=CounterTest,GreeterTest",
        ).succeeded().output

        assertContains(output, "tests were named with -Dtest=CounterTest,GreeterTest")
        assertContains(output, "in dev.demo.lib.CounterTest")
        assertContains(output, "in dev.demo.lib.GreeterTest")
    }

    @Test
    fun `two run kinds asked together fail the build before any test runs`(@TempDir dir: File) {
        val project = captured(dir)

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.observe")

        assertContains(result.output, "-Dyoriwake.select and -Dyoriwake.observe were set together")
        assertFalse("Tests run:" in result.output, result.output)
        assertTrue(result.exitCode != 0, result.output)
    }

    @Test
    fun `a complement run with no selecting run before it runs everything`(@TempDir dir: File) {
        val project = captured(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

        assertContains(output, "no selection.tsv for lib surefire:test (default-test) in this build's map directory")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `an empty change set runs every test`(@TempDir dir: File) {
        val project = captured(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        assertContains(output, "[yoriwake] running everything: the change set is empty")
        assertContains(output, "pass -Dyoriwake.base=<ref> to select against a specific base")
        assertFalse("-Pyoriwake" in output, output)
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `with no map a selecting run runs everything and records it`(@TempDir dir: File) {
        val project = committed(dir)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        assertContains(output, "Tests run: 2, Failures: 0")
        assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
    }

    @Test
    fun `a full run asked for on the command line runs everything and records the map`(@TempDir dir: File) {
        val project = captured(dir)
        editCounter(project)

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.fullRun", "-Dyoriwake.base=HEAD~1",
        ).succeeded().output

        assertContains(output, "a full run was requested with -Dyoriwake.fullRun, so selection is declined")
        assertContains(output, "Tests run: 2, Failures: 0")
        assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
    }

    @Test
    fun `a map captured at a commit git cannot relate refuses and captures`(@TempDir dir: File) {
        val project = captured(dir)
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty()
            .filter { it.name.startsWith("dev.demo-lib-") }
            .forEach { File(it, "capture-commit").writeText("0123456789abcdef0123456789abcdef01234567\n") }

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")
            .succeeded().output

        assertContains(output, "captured at a commit git cannot relate to")
        assertContains(output, "Tests run: 2, Failures: 0")
    }

    /** `lib`'s decision record, each test's verdict and reason by the row's test id; observing rows unprefixed. */
    private fun libDecisions(project: File): Map<String, List<String>> {
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty()
            .single { it.name.startsWith("dev.demo-lib-maven-surefire-plugin-default-test-") }
        return File(map, "decisions.tsv").readLines()
            // Surefire discovers a class it runs twice in one JVM; its tests still have one row each.
            .also { lines ->
                val ids = lines.filter { it.isNotBlank() && (!it.startsWith("#") || it.startsWith("#?")) }
                    .map { it.substringBefore("\t") }
                assertEquals(ids.distinct(), ids, "a test has several rows")
            }
            .map { it.removePrefix("#?") }
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split("\t") }
            .associate { it[0] to listOf(it[1], it[2]) }
    }

    @Test
    fun `an execution that ran its tests lists each test once in the decision record`(@TempDir dir: File) {
        val project = captured(dir)
        editCounter(project)
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~2")
            .succeeded().output

        assertContains(output, "Tests run: 2, Failures: 0")
        val decisions = libDecisions(project)
        assertEquals(2, decisions.size, decisions.toString())
        assertTrue(decisions.values.all { it[0] == "included" }, decisions.toString())
    }

    private fun counterDecision(project: File): List<String>? =
        libDecisions(project).entries.singleOrNull { "CounterTest" in it.key }?.value

    private fun writeWorkspaceId(project: File, id: String = "a-workspace-id") =
        File(project, ".mvn/.develocity/develocity-workspace-id").also { it.parentFile.mkdirs() }.writeText(id)

    private fun selecting(project: File, vararg arguments: String): String =
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", *arguments)
            .succeeded().output

    @Test
    fun `Develocity's untracked workspace id does not force a selecting run`(@TempDir dir: File) {
        val project = captured(dir)
        writeWorkspaceId(project)
        editGreeter(project)

        val output = selecting(project)

        val selectingLine = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
            .substringBefore("\n")
        assertContains(selectingLine, "0 paths coverage cannot see")
        assertContains(output, "in dev.demo.lib.GreeterTest")
        assertFalse("in dev.demo.lib.CounterTest" in output.substringAfter("selecting against "), output)
    }

    @Test
    fun `a tracked workspace id that changed still forces`(@TempDir dir: File) {
        val project = committed(dir)
        writeWorkspaceId(project)
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a tracked workspace id")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        writeWorkspaceId(project, "another-workspace-id")
        git(project, "commit", "-q", "-am", "a new workspace id")

        val output = selecting(project)

        assertContains(output, "Tests run: 2, Failures: 0")
    }

    @Test
    fun `a forced run names pathIgnore on Maven`(@TempDir dir: File) {
        val project = captured(dir)
        File(project, "notes.txt").writeText("notes")
        editGreeter(project)

        val output = selecting(project)

        assertContains(output, "notes.txt is untracked or ignored")
        assertContains(output, "list it in pathIgnore: \"notes.txt\"")
        assertFalse(".gitignore" in output.lines().filter { "[yoriwake]" in it && "notes.txt" in it }.joinToString("\n"), output)
    }

    @Test
    fun `a file a test writes during the capture is offered pathIgnore, not gitignore`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/src/test/java/dev/demo/lib/GreeterTest.java").edit {
            it.replace("void greets() {", "void greets() throws Exception {").replace(
                "new Greeter().greet(\"Ada\"));",
                "new Greeter().greet(\"Ada\"));\n        java.nio.file.Files.writeString(java.nio.file.Path.of(\"written.txt\"), String.valueOf(System.nanoTime()));",
            )
        }
        git(project, "commit", "-q", "-am", "a test that writes a file")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        editCounter(project)

        val output = selecting(project)

        val forced = output.lines().filter { "[yoriwake]" in it && "written.txt" in it }
        assertTrue(forced.any { "changed during" in it && "build directory" in it }, output)
        assertTrue(forced.any { "list it in pathIgnore" in it }, output)
        assertFalse(forced.any { ".gitignore" in it }, output)
    }

    @Test
    fun `with an untracked workspace id a complement run runs what the selecting run left out`(@TempDir dir: File) {
        val project = captured(dir)
        writeWorkspaceId(project)
        editGreeter(project)
        assertContains(selecting(project), "in dev.demo.lib.GreeterTest")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement").succeeded().output

        assertContains(output, "leaving out the 1 tests the selecting run at ")
        assertContains(output, "in dev.demo.lib.CounterTest")
    }

    @Test
    fun `a test alwaysRun names runs though the change cannot reach it`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1",
            "-Dyoriwake.alwaysRun=dev.demo.lib.CounterTest",
        ).succeeded().output

        val selecting = output.substringAfter("[yoriwake] lib surefire:test (default-test) selecting against ", "")
        assertContains(selecting, "in dev.demo.lib.CounterTest")
        assertEquals(listOf("included", "ALWAYS_RUN"), counterDecision(project), output)
    }

    @Test
    fun `a module's own alwaysRun pins its test in a full reactor run`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId><build><plugins><plugin><groupId>io.github.zeuspizza</groupId>" +
                    "<artifactId>yoriwake-maven-plugin</artifactId><configuration><alwaysRun>" +
                    "<pattern>dev.demo.lib.CounterTest</pattern></alwaysRun></configuration></plugin></plugins></build>",
            )
        }
        git(project, "commit", "-q", "-am", "pin a test in lib")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output

        assertEquals(listOf("included", "ALWAYS_RUN"), counterDecision(project), output)
    }

    @Test
    fun `an annotation alwaysRun names pins the test class carrying it as a meta-annotation`(@TempDir dir: File) {
        val project = committed(dir)
        val lib = File(project, "lib/src/test/java/dev/demo/lib")
        File(lib, "Container.java").writeText(
            "package dev.demo.lib;\n@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)\n" +
                "public @interface Container {}\n",
        )
        File(lib, "ContainerTest.java").writeText(
            "package dev.demo.lib;\n@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)\n" +
                "@Container\npublic @interface ContainerTest {}\n",
        )
        File(lib, "CounterTest.java").edit { it.replace("class CounterTest", "@ContainerTest\nclass CounterTest") }
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId><build><plugins><plugin><groupId>io.github.zeuspizza</groupId>" +
                    "<artifactId>yoriwake-maven-plugin</artifactId><configuration><alwaysRun>" +
                    "<pattern>@dev.demo.lib.Container</pattern></alwaysRun></configuration></plugin></plugins></build>",
            )
        }
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "pin a test in lib by annotation")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        editGreeter(project)

        val output = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output

        assertEquals(listOf("included", "ALWAYS_RUN"), counterDecision(project), output)
        assertFalse("matched NO test" in output, output)
    }

    @Test
    fun `an observing run records a pinned test as always-run`(@TempDir dir: File) {
        val project = captured(dir)
        editGreeter(project)

        val output = FunctionalMaven.run(
            maven, project, "verify", "-pl", "lib", "-Dyoriwake.observe", "-Dyoriwake.base=HEAD~1",
            "-Dyoriwake.alwaysRun=dev.demo.lib.CounterTest",
        ).succeeded().output

        assertEquals(listOf("included", "ALWAYS_RUN"), counterDecision(project), output)
    }

    @Test
    fun `a pattern alwaysRun cannot read fails the build naming it and where it came from`(@TempDir dir: File) {
        val project = committed(dir)

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.alwaysRun=**")

        assertTrue(result.exitCode != 0, result.output)
        assertContains(result.output, "-Dyoriwake.alwaysRun")
        assertContains(result.output, "'**' as an always-run pattern")
        assertContains(result.output, "-Dyoriwake.enabled=false")
        assertFalse("Tests run:" in result.output, result.output)
    }

    /** The demo with `Orphan` in `lib`, a class no test executes, loads or names; committed. */
    private fun withOrphan(dir: File, vararg files: Pair<String, String>): File = committed(dir).also { project ->
        (files.toList() + ("lib/src/main/java/dev/demo/lib/Orphan.java" to orphan(1))).forEach { (path, text) ->
            File(project, path).apply { parentFile.mkdirs() }.writeText(text)
        }
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "orphan")
    }

    private fun orphan(answer: Int) = "package dev.demo.lib;\npublic class Orphan { public int once() { return $answer; } }\n"

    private fun editOrphan(project: File) {
        File(project, "lib/src/main/java/dev/demo/lib/Orphan.java").writeText(orphan(2))
        git(project, "commit", "-q", "-am", "an edit to Orphan")
    }

    private fun libMap(project: File): File =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-maven-surefire-plugin-") }

    private fun union(project: File): String? = File(libMap(project), "loaded.txt").takeIf(File::isFile)?.readText()

    private fun selectLib(project: File, vararg extra: String) =
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", *extra).succeeded().output

    @Test
    fun `a class nothing executes, loads or names stops forcing a full run`(@TempDir dir: File) {
        val project = withOrphan(dir)
        // The rule refuses without a loaded-class union: coverage proves only that nothing executed
        // the class, and a test can load one and read its fields without executing a line of it.
        // A capture records one with no property set.
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        editOrphan(project)

        val output = selectLib(project)

        assertFalse("Running dev.demo.lib." in output, output)
    }

    @Test
    fun `an edited class annotated in its class file only, that nothing loads, runs no test`(@TempDir dir: File) {
        fun marked(answer: Int) = orphan(answer).replace("public class Orphan", "@Marker public class Marked")
        val project = withOrphan(
            dir,
            "lib/src/main/java/dev/demo/lib/Marker.java" to "package dev.demo.lib;\npublic @interface Marker { }\n",
            "lib/src/main/java/dev/demo/lib/Marked.java" to marked(1),
        )
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Marked.java").writeText(marked(2))
        git(project, "commit", "-q", "-am", "an edit to Marked")

        val output = selectLib(project)

        assertTrue(Regex("""of (\d+) tests discovered: skipped=\1\b""") in output, output)
        assertFalse("Running dev.demo.lib." in output, output)
    }

    @Test
    fun `a capture with the union switched off records no union`(@TempDir dir: File) {
        val project = withOrphan(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded=false").succeeded()

        assertFalse(File(libMap(project), "loaded.txt").exists())
        assertFalse(File(libMap(project), "loaded").exists())
        editOrphan(project)
        val output = selectLib(project, "-Dyoriwake.internal.loaded=false")

        assertContains(output, "Running dev.demo.lib.GreeterTest")
        assertContains(output, "Running dev.demo.lib.CounterTest")
    }

    @Test
    fun `turning the union off drops the one the map had and says so`(@TempDir dir: File) {
        val project = withOrphan(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        assertNotNull(union(project))

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded=false").succeeded().output

        assertNull(union(project))
        assertContains(
            output,
            "keeps no loaded-class union: it ran with -Dyoriwake.internal.loaded=false. Changes to code no test executes " +
                "will force a full run until a capture of the whole execution keeps one.",
        )
    }

    @Test
    fun `a value of the union switch that is no boolean fails the build naming it`(@TempDir dir: File) {
        val project = committed(dir)

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded=maybe")

        assertTrue(result.exitCode != 0, result.output)
        assertContains(result.output, "-Dyoriwake.internal.loaded=maybe is not a boolean")
        assertFalse("Tests run:" in result.output, result.output)
    }

    @Test
    fun `a class added after the capture runs no test, and every test once one listed a directory`(@TempDir dir: File) {
        // The union and the touches speak for the classes the capture held. A test that lists a directory
        // below the root could have found the new one without having read a file that existed then.
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        assertNotNull(union(project))
        File(project, "lib/src/main/java/dev/demo/lib/Orphan.java").writeText(orphan(1))
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "orphan")

        assertFalse("Running dev.demo.lib." in selectLib(project), "nothing calls the new class or could have found it")

        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        editOrphan(project)
        assertFalse("Running dev.demo.lib." in selectLib(project), "an edit to a class the capture held")

        File(project, "lib/src/main/java/dev/demo/lib/Orphan.java").delete()
        File(project, "lib/src/test/java/dev/demo/lib/ListingTest.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class ListingTest {
                @Test void lists() { assertTrue(new java.io.File("src/main/java/dev/demo/lib").list().length > 0); }
            }
            """.trimIndent()
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "listing")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Orphan.java").writeText(orphan(1))
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "orphan again")

        val listed = selectLib(project)

        assertContains(listed, "Running dev.demo.lib.GreeterTest")
        assertContains(listed, "Running dev.demo.lib.CounterTest")
        assertContains(listed, "Running dev.demo.lib.ListingTest")
        assertContains(listed, "every test ran: the map has no coverage for dev.demo.lib.Orphan (the map was recorded without it)")
        assertContains(File(libMap(project), "decisions.tsv").readLines(), "#!uncovered\tdev.demo.lib.Orphan=new-class")
    }

    @Test
    fun `a map without a union gets one from the next selecting run that runs everything`(@TempDir dir: File) {
        val project = withOrphan(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded=false").succeeded()
        editOrphan(project)

        val output = selectLib(project)

        assertContains(output, "Running dev.demo.lib.CounterTest")
        assertContains(assertNotNull(union(project)), "dev.demo.lib.Counter\n")
    }

    @Test
    fun `a selecting run keeps the union of the capture before it`(@TempDir dir: File) {
        val project = withOrphan(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded").succeeded()
        val before = union(project)
        assertTrue(before != null && "dev.demo.lib.Counter" in before, "no union after a whole capture: $before")
        editCounter(project)

        selectLib(project, "-Dyoriwake.internal.loaded")

        assertEquals(before, union(project))
    }

    @Test
    fun `a class a test loads but never executes runs the test that loads it`(@TempDir dir: File) {
        // Named by its package and simple name at run time, so no test class's constants name it.
        val project = withOrphan(
            dir,
            "lib/src/test/java/dev/demo/lib/LoaderTest.java" to """
                package dev.demo.lib;
                class LoaderTest {
                    @org.junit.jupiter.api.Test void loads() throws Exception {
                        String simple = "Orphan";
                        Class.forName(getClass().getPackageName() + "." + simple);
                    }
                }
            """.trimIndent() + "\n",
        )
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.internal.loaded").succeeded()
        // Never proven untested by its absence: the union holds it.
        assertContains(union(project).orEmpty(), "dev.demo.lib.Orphan\n")
        editOrphan(project)

        val output = selectLib(project)

        // Its load dates it, so the tests from that load on in its JVM run.
        assertContains(output, "Running dev.demo.lib.LoaderTest")
    }

    /** A database of one table, `catalog(state text)`, whose one row holds 24 letters, `x`: gzip, then Base64. */
    private val emptyCatalog =
        "H4sIAAAAAAAC/wsO9MksSVVIyy/KTSxRMGZgYmBkZHBQUGBgYGAGYiYGBACxWZD4jAyEATODXlk3L0gx4xEGIBoFNABWjGzi0tKMviWJSTmpyYkliTn56VCKyTnI1THEVSHE0cnHVQEqqFFckgiM85LUihJNSNw8YQCiUTBMgRQjk20FDgAAhhQVagAEAAA="

    /** The database lib's tests find on their classpath, as a step of the build would leave it, its row [state]. */
    private fun generateCatalog(project: File, state: String) {
        val empty = java.util.zip.GZIPInputStream(java.util.Base64.getDecoder().decode(emptyCatalog).inputStream()).readBytes()
        File(project, "lib/target/generated-catalog/catalog.db").apply { parentFile.mkdirs() }
            .writeBytes(String(empty, Charsets.ISO_8859_1).replace("x".repeat(24), state.padEnd(24)).toByteArray(Charsets.ISO_8859_1))
    }

    @Test
    fun `a generated database that changed runs the test that opens it through SQLite`(@TempDir dir: File) {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "only the Linux and macOS builds were reviewed")
        val project = committed(dir)
        intoPom(
            project, "lib",
            "<dependencies><dependency><groupId>org.xerial</groupId><artifactId>sqlite-jdbc</artifactId><version>3.53.4.0</version>" +
                "<scope>test</scope></dependency></dependencies>\n  <build><testResources><testResource>" +
                "<directory>\${project.build.directory}/generated-catalog</directory></testResource></testResources></build>",
        )
        // First, so no changed class has loaded in its JVM when it runs, and only the database could select it.
        File(project, "lib/src/test/java/dev/demo/lib/AaCatalogTest.java").writeText(
            """
            package dev.demo.lib;
            import java.io.InputStream;
            import java.nio.file.*;
            import java.sql.*;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class AaCatalogTest {
                static String path() throws Exception { return Paths.get(AaCatalogTest.class.getResource("/catalog.db").toURI()).toString(); }

                /** The driver's library from a folder it is told of: it finds its own by a child process on Linux. */
                static Connection connect(String name) throws Exception {
                    String os = System.getProperty("os.name").startsWith("Mac") ? "Mac" : "Linux";
                    String arch = System.getProperty("os.arch").matches("aarch64|arm64") ? "aarch64" : "x86_64";
                    String file = System.mapLibraryName("sqlitejdbc");
                    Path folder = Files.createTempDirectory("sqlite");
                    try (InputStream in = org.sqlite.SQLiteJDBCLoader.class.getResourceAsStream("/org/sqlite/native/" + os + "/" + arch + "/" + file)) {
                        Files.copy(in, folder.resolve(file));
                    }
                    System.setProperty("org.sqlite.lib.path", folder.toString());
                    return DriverManager.getConnection("jdbc:sqlite:" + name);
                }

                @Test void reads() throws Exception {
                    try (Connection connection = connect(path());
                            ResultSet row = connection.createStatement().executeQuery("select state from catalog")) {
                        row.next();
                        assertEquals(24, row.getString(1).length());
                    }
                }
            }
            """.trimIndent() + "\n",
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a catalog")
        generateCatalog(project, "old")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        editGreeter(project)
        assertFalse("Running dev.demo.lib.AaCatalogTest" in selecting(project))

        generateCatalog(project, "new")
        val output = selecting(project)

        assertContains(output, "Running dev.demo.lib.AaCatalogTest")
        assertContains(output, "lib/target/test-classes/catalog.db")
    }

    private fun advice(output: String) = output.lines().filter { "were not seen to use the code you changed" in it }

    /** Two classes of thirty tests in [module] that run after one that calls the Greeter, and never call it. */
    private fun sixtyAfterGreeter(project: File, module: String) {
        intoPom(project, module, "<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration><runOrder>alphabetical</runOrder></configuration></plugin></plugins></build>")
        val tests = File(project, "$module/src/test/java/dev/demo/$module")
        File(tests, "AaGreetsTest.java").writeText(
            "package dev.demo.$module;\nclass AaGreetsTest { @org.junit.jupiter.api.Test void greets() { new dev.demo.lib.Greeter().greet(\"x\"); } }\n",
        )
        for (name in listOf("YManyTest", "ZManyTest")) {
            val body = (1..30).joinToString("\n") { "@org.junit.jupiter.api.Test void t$it() {}" }
            File(tests, "$name.java").writeText("package dev.demo.$module;\nclass $name {\n$body\n}\n")
        }
    }

    @Test
    fun `most tests running for their shared JVM is said once, with the setting that works on Maven`(@TempDir dir: File) {
        val project = committed(dir)
        listOf("lib", "app").forEach { sixtyAfterGreeter(project, it) }
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "many tests")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app").succeeded()
        editGreeter(project)
        val select = arrayOf("-pl", "lib,app", "-Dyoriwake.base=HEAD~1")

        val selected = FunctionalMaven.run(maven, project, "verify", *select, "-T2", "-Dyoriwake.select").succeeded().output
        assertEquals(2, selected.lines().count { Regex("tests discovered: .*shares-jvm-with-change=[67]") in it }, selected)
        assertEquals(1, advice(selected).size, selected)
        assertContains(advice(selected).single(), "add -Dyoriwake.isolatedCapture to the test run that records, the one without -Dyoriwake.select")

        val explained = FunctionalMaven.run(maven, project, "package", "-DskipTests", "yoriwake:explain", *select).succeeded().output
        assertEquals(1, advice(explained).size, explained)
        assertContains(advice(explained).single(), "tests that would run were")

        FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app", "-Dyoriwake.isolatedCapture").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello,\" + \" \"", "\"Hello\" + \", \"") }
        git(project, "commit", "-q", "-am", "another edit")
        val narrowed = selecting(project)
        assertContains(narrowed, "skipped=6")
        assertEquals(emptyList(), advice(narrowed), narrowed)
    }
}
