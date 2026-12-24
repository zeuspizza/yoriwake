package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A recording run on Maven captures each test execution into its own map, and dates it only when it saw every test. */
class CaptureFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    private fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    /** The demo, committed, so a capture has a HEAD to date its map with. */
    private fun committed(dir: File): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
    }

    /** The map of `lib`'s Surefire `default-test` execution. */
    private fun libMap(project: File): File? =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().singleOrNull { it.name.startsWith("dev.demo-lib-maven-surefire-plugin-default-test-") }

    private fun captureCommit(project: File): String? = libMap(project)?.let { File(it, "capture-commit") }?.takeIf(File::isFile)?.readText()?.trim()

    @Test
    fun `a map from an autocrlf checkout runs the test that reads a converted resource only under lineEndingsStrict`(@TempDir root: File) {
        val origin = FunctionalMaven.copy(FunctionalMaven.demo, File(root, "origin"))
        File(origin, ".gitignore").writeText("target/\n.yoriwake/\n")
        File(origin, "lib/src/test/resources/data.txt").apply { parentFile.mkdirs() }.writeText("one\ntwo\n")
        File(origin, "lib/src/test/java/dev/demo/lib/DataTest.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            class DataTest {
                @Test void reads() throws Exception {
                    try (var in = getClass().getResourceAsStream("/data.txt")) { in.readAllBytes(); }
                }
            }
            """.trimIndent()
        )
        git(origin, "init", "-q")
        git(origin, "add", ".")
        git(origin, "commit", "-q", "-m", "demo")
        fun ran(name: String, capturing: Boolean, selecting: Boolean, vararg flags: String): Pair<Boolean, String> {
            val captures = File(root, "$name-captures")
            val selects = File(root, "$name-selects")
            git(root, "clone", "-q", "-c", "core.autocrlf=$capturing", origin.absolutePath, captures.absolutePath)
            git(root, "clone", "-q", "-c", "core.autocrlf=$selecting", origin.absolutePath, selects.absolutePath)
            FunctionalMaven.run(maven, captures, "verify", "-pl", "lib", *flags).succeeded()
            File(captures, ".yoriwake/yoriwake").copyRecursively(File(selects, ".yoriwake/yoriwake"))
            // A change no test reads: an empty change set runs everything.
            File(selects, "README.md").writeText("# Demo, again\n")
            // Explained before the run below, whose capture may date the map.
            val explained = FunctionalMaven.run(
                maven, selects, "test-compile", "yoriwake:explain", "-pl", "lib", "-Dyoriwake.base=HEAD", *flags,
            ).succeeded().output
            val output = FunctionalMaven.run(
                maven, selects, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD", *flags,
            ).succeeded().output
            assertEquals("data.txt (changed)" in output, "data.txt (changed)" in explained, explained)
            return ("Running dev.demo.lib.DataTest" in output) to output
        }

        val default = ran("default", capturing = true, selecting = false)
        assertFalse(default.first, default.second)
        val strict = ran("strict", capturing = true, selecting = false, "-Dyoriwake.lineEndingsStrict")
        assertTrue(strict.first, strict.second)
        assertContains(strict.second, "data.txt (changed)")
        val same = ran("same", capturing = true, selecting = true, "-Dyoriwake.lineEndingsStrict")
        assertFalse(same.first, same.second)
    }

    @Test
    fun `under buildOutputStrict a changed file a test reads by path under target runs that test, and without it does not`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, ".gitignore").writeText("target/\n.yoriwake/\n")
        File(project, "lib/src/test/java/dev/demo/lib/FixtureTest.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            class FixtureTest {
                @Test void reads() throws Exception {
                    java.nio.file.Files.readString(java.nio.file.Path.of("target/fixture/stamp.txt"));
                }
            }
            """.trimIndent()
        )
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
        fun stamp(value: String) = File(project, "lib/target/fixture/stamp.txt").apply { parentFile.mkdirs() }.writeText(value).also { Thread.sleep(50) }
        fun select(vararg flags: String) =
            FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD", *flags).succeeded().output
        val strict = "-Dyoriwake.buildOutputStrict"
        stamp("a")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", strict).succeeded()
        // Its test runs after the reader, so the window it opens in their JVM holds no other.
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").appendText("\n// edited\n")

        // The files Surefire writes for its fork are there or gone after a run, and no test's read.
        val same = select(strict)
        assertFalse("Running dev.demo.lib.FixtureTest" in same, same)

        stamp("b")
        val off = select()
        assertFalse("Running dev.demo.lib.FixtureTest" in off, off)
        val changed = select(strict)
        assertTrue("Running dev.demo.lib.FixtureTest" in changed, changed)
        assertContains(changed, "lib/target/fixture/stamp.txt (changed)")

        // Named as secret since the recording: the record other jobs read holds no digest of it.
        File(project, "pom.xml").edit {
            it.replace(
                "<extensions>true</extensions>\n      </plugin>",
                "<extensions>true</extensions>\n        <configuration><secretNames><name>lib/target/fixture/stamp.txt</name></secretNames></configuration>\n      </plugin>",
            )
        }
        git(project, "commit", "-q", "-am", "the fixture listed")
        select(strict)
        val record = File(project, ".yoriwake").walkTopDown().single { it.name == "selection.tsv" }.readText()
        assertContains(record, Regex("lib/target/fixture/stamp\\.txt\\\\thidden"))

        val offered = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output
        assertContains(offered, "buildOutputStrict closes a gap")
        assertContains(offered, "<buildOutputStrict>true</buildOutputStrict>")
    }

    @Test
    fun `under lineEndingsStrict a file read by its source path runs its reader in a checkout with other line endings`(@TempDir root: File) {
        val origin = FunctionalMaven.copy(FunctionalMaven.demo, File(root, "origin"))
        File(origin, ".gitignore").writeText("target/\n.yoriwake/\n")
        File(origin, "docs/data.txt").apply { parentFile.mkdirs() }.writeText("one\ntwo\n")
        File(origin, "lib/src/test/java/dev/demo/lib/DataTest.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            class DataTest {
                @Test void reads() throws Exception {
                    try (var in = new java.io.FileInputStream("../docs/data.txt")) { in.readAllBytes(); }
                }
            }
            """.trimIndent()
        )
        git(origin, "init", "-q")
        git(origin, "add", ".")
        git(origin, "commit", "-q", "-m", "demo")
        fun clone(name: String, converts: Boolean) = File(root, name).also {
            git(root, "clone", "-q", "-c", "core.autocrlf=$converts", origin.absolutePath, it.absolutePath)
        }
        val captures = clone("captures", converts = true)
        FunctionalMaven.run(maven, captures, "verify", "-pl", "lib", "-Dyoriwake.lineEndingsStrict").succeeded()
        fun selected(name: String, converts: Boolean): String {
            val selects = clone(name, converts)
            File(captures, ".yoriwake/yoriwake").copyRecursively(File(selects, ".yoriwake/yoriwake"))
            // Not an empty change set, which runs everything.
            File(selects, "lib/src/main/java/dev/demo/lib/Greeter.java").appendText("// again\n")
            return FunctionalMaven.run(
                maven, selects, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD", "-Dyoriwake.lineEndingsStrict",
            ).succeeded().output
        }

        val other = selected("other", converts = false)
        assertContains(other, "so the tests that read them by path run: docs/data.txt")
        assertTrue("Running dev.demo.lib.DataTest" in other, other)
        val same = selected("same", converts = true)
        assertFalse("so the tests that read them by path run" in same, same)
    }

    @ParameterizedTest(name = "Maven {0}")
    @ValueSource(strings = ["3.9.16", "4.0.0-rc-7"])
    fun `a full run captures each module and dates its map`(version: String, @TempDir dir: File) {
        val project = committed(dir)

        val output = FunctionalMaven.run(version, project, "verify").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
        assertContains(output, "[yoriwake] app surefire:test (default-test) map updated")
        assertEquals(git(project, "rev-parse", "HEAD"), captureCommit(project))
        assertEquals("*\n", File(project, ".yoriwake/.gitignore").readText())
    }

    @Test
    fun `a run with a failing test still decodes and dates the map`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/src/test/java/dev/demo/lib/GreeterTest.java").edit { it.replace("\"Hello, Ada\"", "\"Goodbye, Ada\"") }
        git(project, "commit", "-q", "-am", "a failing test")

        val output = FunctionalMaven.run(maven, project, "verify").output

        assertContains(output, "Tests run: 2, Failures: 1")
        assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
        assertEquals(git(project, "rev-parse", "HEAD"), captureCommit(project))
    }

    @Test
    fun `tests named on the command line are captured but do not date the map`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        val dated = captureCommit(project)
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dtest=GreeterTest").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test): the run was filtered with -Dtest=GreeterTest, so this run's coverage was not kept")
        assertEquals(dated, captureCommit(project))
    }

    @Test
    fun `a capture that stops after a failure leaves the map's stamp as it was`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        val dated = captureCommit(project)
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dsurefire.skipAfterFailureCount=1").succeeded().output

        assertContains(output, "the run stops after 1 failure(s)")
        assertEquals(dated, captureCommit(project))
    }

    @Test
    fun `a capture of only the last failures keeps the map of every test`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, ".gitignore").writeText("target/\n")
        File(project, "pom.xml").edit { it.replace("maven-surefire-plugin</artifactId><version>3.5.6<", "maven-surefire-plugin</artifactId><version>3.7.0<") }
        // Set by a profile: no property reaches the test JVM to tell the runs apart.
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration><reportsDirectory>target/unit-reports</reportsDirectory></configuration></plugin></plugins></build>" +
                    "<profiles><profile><id>again</id><build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration><runLastFailed>true</runLastFailed></configuration></plugin></plugins></build></profile></profiles>",
            )
        }
        val greeter = File(project, "lib/src/main/java/dev/demo/lib/Greeter.java")
        greeter.edit { it.replace("\"Hello, \"", "\"Goodbye, \"") }
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a failing test")
        // With no earlier run's reports every test runs, so this run dates the map although the profile is on.
        assertContains(FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Pagain").output, "Tests run: 2, Failures: 1")
        val dated = assertNotNull(captureCommit(project))
        greeter.edit { it.replace("\"Goodbye, \"", "\"Hello, \"") }
        git(project, "commit", "-q", "-am", "the greeting fixed")

        val again = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Pagain").succeeded().output

        assertContains(again, "Tests run: 1, Failures: 0")
        assertContains(
            again,
            "[yoriwake] lib surefire:test (default-test): runLastFailed is set, so the run may hold only the tests that failed last time, so this run's coverage was not kept",
        )
        assertEquals(dated, captureCommit(project))
        greeter.edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")
        val narrowedAgain = "[yoriwake] lib surefire:test (default-test): runLastFailed is set, so only the tests that failed last time run, of those this run would"
        val selectingAgain = arrayOf("verify", "-pl", "lib", "-Pagain", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
        assertContains(FunctionalMaven.run(maven, project, *selectingAgain).succeeded().output, narrowedAgain)
        // CounterTest, which the last run did not hold, is still in the map, so it is left out.
        val selecting = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output
        assertContains(selecting, "Running dev.demo.lib.GreeterTest")
        assertFalse("Running dev.demo.lib.CounterTest" in selecting, File(assertNotNull(libMap(project)), "decisions.tsv").readText() + selecting)

        // Under the profile it would hold none of what the selecting run left out.
        val complement = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.complement", "-Pagain").succeeded().output
        assertContains(complement, "differs from this run in")

        // With no earlier run to narrow by, every test the selection picks runs.
        File(project, "lib/target/unit-reports").deleteRecursively()
        val fresh = FunctionalMaven.run(maven, project, *selectingAgain).succeeded().output
        assertContains(fresh, "Running dev.demo.lib.GreeterTest")
        assertFalse("Running dev.demo.lib.CounterTest" in fresh || narrowedAgain in fresh, fresh)

        // A run killed before its first report leaves only this marker, by which Surefire narrows too.
        File(project, "lib/target/unit-reports").deleteRecursively()
        File(project, "lib/target/.unit-reports-run-in-progress").writeText("dev.demo.lib.GreeterTest\n")
        assertContains(FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Pagain").output, "runLastFailed is set, so")
    }

    @Test
    fun `a test that exits the JVM leaves the map undated`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/src/test/java/dev/demo/lib/ZExitTest.java").writeText(
            """
            package dev.demo.lib;
            class ZExitTest {
                @org.junit.jupiter.api.Test void exits() { System.exit(0); }
            }
            """.trimIndent()
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a test that exits")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").output

        assertContains(output, "did not finish its run")
        assertNull(captureCommit(project))
    }

    @Test
    fun `skipping the tests leaves the last capture as it was`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        val dated = assertNotNull(captureCommit(project))

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-DskipTests").succeeded().output

        assertFalse("[yoriwake] lib" in output, output)
        assertEquals(dated, captureCommit(project))
    }

    @Test
    fun `a module built against a reactor module from a repository captures nothing`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "install", "-pl", ":demo-maven,:lib", "-DskipTests").succeeded()

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "app").succeeded().output

        assertContains(output, "[yoriwake] app surefire:test (default-test) declined, reactor-module-from-repository: lib come(s) from a repository, not this build (add -am)")
        assertFalse("app surefire:test (default-test) map updated" in output, output)
    }

    @Test
    fun `mvn clean keeps the map`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        val dated = assertNotNull(captureCommit(project))

        FunctionalMaven.run(maven, project, "clean", "-pl", "lib").succeeded()

        assertEquals(dated, captureCommit(project))
    }

    @Test
    fun `a goal typed on its own did not compile the classes and captures nothing`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "test-compile", "-pl", "lib").succeeded()

        // The declared execution by name: run outside the lifecycle, no compile phase ran this session.
        val output = FunctionalMaven.run(maven, project, "surefire:test@default-test", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test): this session did not compile lib's classes and tests, so nothing is captured")
        assertFalse("map updated" in output, output)
        assertTrue(libMap(project) == null || captureCommit(project) == null)
    }

    @Test
    fun `tests compiled by a testCompile goal in the compile phase are captured`(@TempDir dir: File) {
        val project = committed(dir)
        // The default executions off, one execution in the compile phase compiles both.
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-compiler-plugin</artifactId><executions>" +
                    "<execution><id>default-compile</id><phase>none</phase></execution>" +
                    "<execution><id>default-testCompile</id><phase>none</phase></execution>" +
                    "<execution><id>compile-all</id><phase>compile</phase><goals><goal>compile</goal><goal>testCompile</goal></goals></execution>" +
                    "</executions></plugin></plugins></build>",
            )
        }
        git(project, "commit", "-q", "-am", "compile the tests in the compile phase")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertFalse("did not compile" in output, output)
        assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
        assertEquals(git(project, "rev-parse", "HEAD"), captureCommit(project))
    }

    @Test
    fun `a skipped testCompile in the compile phase captures nothing`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-compiler-plugin</artifactId><executions>" +
                    "<execution><id>default-compile</id><phase>none</phase></execution>" +
                    "<execution><id>default-testCompile</id><phase>none</phase></execution>" +
                    "<execution><id>compile-main</id><phase>compile</phase><goals><goal>compile</goal></goals></execution>" +
                    "<execution><id>compile-tests</id><phase>compile</phase><goals><goal>testCompile</goal></goals>" +
                    "<configuration><skip>true</skip></configuration></execution>" +
                    "</executions></plugin></plugins></build>",
            )
        }
        git(project, "commit", "-q", "-am", "skip the test compile in the compile phase")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertContains(output, "did not compile lib's classes and tests")
        assertFalse("map updated" in output, output)
        assertNull(captureCommit(project))
    }

    private val loaded = "-Dyoriwake.internal.loaded"

    /** lib's loaded-class union, or null when its map holds none. */
    private fun union(project: File): String? = libMap(project)?.let { File(it, "loaded.txt") }?.takeIf(File::isFile)?.readText()

    /** Whether lib's union is keyed to a test filter. */
    private fun keyed(project: File): Boolean =
        libMap(project)?.let { File(it, "loaded-provenance") }?.takeIf(File::isFile)?.readText()?.startsWith("full filtered ") == true

    /** lib's Surefire given [xml] as its configuration; committed. */
    private fun surefire(project: File, xml: String) {
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration>$xml</configuration></plugin></plugins></build>",
            )
        }
        git(project, "commit", "-q", "-am", "configure Surefire")
    }

    @Test
    fun `a capture filtered by groups keys the union to them`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", loaded).succeeded()
        assertFalse(keyed(project))
        surefire(project, "<groups>fast</groups>")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", loaded).succeeded().output

        assertNotNull(union(project))
        assertTrue(keyed(project), "the union is not keyed to the groups it was recorded under")
        assertFalse("keeps no loaded-class union" in output, output)
    }

    @Test
    fun `tags Surefire hands the JUnit Platform key the union to them`(@TempDir dir: File) {
        val project = committed(dir)
        surefire(project, "<properties><includeTags>fast</includeTags></properties>")

        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", loaded).succeeded()

        assertTrue(keyed(project), "the union is not keyed to the tags it was recorded under")
    }

    @Test
    fun `a capture that stops after a failure keeps the union of the capture before it`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        val before = assertNotNull(union(project))

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dsurefire.skipAfterFailureCount=1").succeeded().output

        // Its lists may lack what the tests it never ran would load; the earlier union still holds.
        assertContains(output, "the run stops after 1 failure(s), so this run's coverage was not kept and the map is as it was")
        assertEquals(before, union(project))
    }

    @Test
    fun `a capture of named tests leaves the union as it was`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", loaded).succeeded()
        val before = assertNotNull(union(project))

        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", loaded, "-Dtest=GreeterTest").succeeded()

        assertEquals(before, union(project))
    }

    @Test
    fun `POM includes still record a union`(@TempDir dir: File) {
        val project = committed(dir)
        // They define which classes are tests, as a Gradle task's include does, and filter nothing.
        surefire(project, "<includes><include>**/GreeterTest.java</include></includes>")

        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", loaded).succeeded()

        assertContains(assertNotNull(union(project)), "dev.demo.lib.Greeter")
    }

    @Test
    fun `an engine excluded in the POM keys the union to it`(@TempDir dir: File) {
        val project = committed(dir)
        surefire(project, "<excludeJUnit5Engines><excludeJUnit5Engine>junit-vintage</excludeJUnit5Engine></excludeJUnit5Engines>")

        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", loaded).succeeded()

        assertTrue(keyed(project), "the union is not keyed to the engines it was recorded under")
    }

    @Test
    fun `a capture run through a TestNG suite file keys the union to it`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "pom.xml").edit {
            it.replace(
                Regex("""<groupId>org\.junit\.jupiter</groupId>\s*<artifactId>junit-jupiter</artifactId>"""),
                "<groupId>org.testng</groupId><artifactId>testng</artifactId><version>7.10.2</version>",
            )
        }
        File(project, "lib/src/test/java/dev/demo/lib").listFiles().orEmpty().forEach { test ->
            test.edit {
                it.replace("org.junit.jupiter.api.Assertions.assertEquals", "org.testng.Assert.assertEquals")
                    .replace("org.junit.jupiter.api.Test", "org.testng.annotations.Test")
                    .replace("\nclass ", "\npublic class ")
                    .replace("    void ", "    public void ")
            }
        }
        git(project, "commit", "-q", "-am", "TestNG alone")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", loaded).succeeded()
        assertNotNull(union(project))
        // A suite file says which tests run, and may leave some out: here it names one class of two.
        File(project, "lib/testng.xml").writeText(
            """<suite name="lib"><test name="some"><classes><class name="dev.demo.lib.GreeterTest"/></classes></test></suite>""" + "\n"
        )
        git(project, "add", "lib/testng.xml")
        surefire(project, "<suiteXmlFiles><suiteXmlFile>testng.xml</suiteXmlFile></suiteXmlFiles>")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", loaded).succeeded().output

        assertContains(output, "Tests run: 1, Failures: 0")
        assertTrue(keyed(project), "the union is not keyed to the suite file it was recorded under")
    }
}
