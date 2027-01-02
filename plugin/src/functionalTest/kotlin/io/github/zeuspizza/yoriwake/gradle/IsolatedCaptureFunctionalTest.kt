package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `-Pyoriwake.isolatedCapture` gives each test class a JVM of its own while a run records the map,
 * and changes nothing else: a selecting run, or a run that captures nothing, keeps the host's own
 * fork settings. What the flag buys in selection is pinned in [JvmSharedFunctionalTest].
 */
class IsolatedCaptureFunctionalTest : FunctionalTestSupport() {

    /** The host's own fork settings, and a line that reports what the task ran with. */
    private fun hostBuild(extra: String = "") = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        tasks.test {
            useJUnitPlatform()
            maxParallelForks = 2
            $extra
            doLast { println("host forks: every=" + (this as Test).forkEvery + " parallel=" + maxParallelForks) }
        }
        """.trimIndent(),
    )

    private fun forks(output: String) =
        output.lines().single { it.startsWith("host forks:") }.removePrefix("host forks: ")

    private fun sample(
        dir: File,
        buildScript: String = hostBuild(),
        tests: List<Pair<String, String>> = listOf(oneTest, secondTest),
    ) {
        build(dir, "build.gradle.kts" to buildScript, oneClass, secondClass, *tests.toTypedArray())
        committed(dir)
    }

    @Test
    fun `a capture with the flag forks every test class and keeps the host's parallel forks`(
        @TempDir dir: File,
    ) {
        sample(dir)

        val output = runner(dir, "test", "-Pyoriwake.isolatedCapture").build().output

        assertEquals("every=1 parallel=2", forks(output))
        assertContains(output, "recording with a fresh test JVM per test class")
        val explained = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build().output
        assertContains(explained, "the map was recorded with a fresh test JVM per test class")
    }

    @Test
    fun `a test that needs an earlier class is told of the setting that ran it alone, and passes with the command the line gives`(
        @TempDir dir: File,
    ) {
        fun test(name: String, body: String) = "src/test/java/dev/sample/$name.java" to
            "package dev.sample;\nclass $name { @org.junit.jupiter.api.Test void runs() { $body } }"
        sample(
            dir,
            hostBuild("maxParallelForks = 1\nsystemProperty(\"junit.jupiter.testclass.order.default\", \"org.junit.jupiter.api.ClassOrderer\${'$'}ClassName\")"),
            listOf(
                oneTest,
                test("A0SetsTest", "System.setProperty(\"left.behind\", \"yes\");"),
                test("A1NeedsTest", "org.junit.jupiter.api.Assertions.assertEquals(\"yes\", System.getProperty(\"left.behind\"));"),
            ),
        )

        val red = runner(dir, "test", "-Pyoriwake.isolatedCapture").buildAndFail().output

        val line = red.lines().single { "in a Java process (a test JVM) of its own" in it }
        assertContains(line, "[yoriwake] :test: dev.sample.A1NeedsTest failed in a Java process (a test JVM) of its own, as the setting yoriwake.isolatedCapture asks for.")
        val command = line.substringAfter("./gradlew ").substringBefore(". If")
        assertEquals(":test --rerun -Pyoriwake.isolatedCapture=false -Pyoriwake.select=false", command)
        val green = runner(dir, *command.split(' ').toTypedArray()).build().output
        assertFalse("of its own" in green, green)
        assertTrue(ranTests(dir).containsAll(listOf("dev.sample.A0SetsTest", "dev.sample.A1NeedsTest")), green)
    }

    /** Whether the run told the class files that may hold a test from the others. */
    private fun toldApart(output: String) = "class files may hold a test" in output

    /** The test classes each recorded test JVM ran a test of; an empty set for a JVM that ran none. */
    private fun jvms(dir: File): List<Set<String>> {
        val ran = File(mapDir(dir), AgentContract.POSITIONS_FILE).readLines().filter(String::isNotBlank).map { it.split('\t') }
            .groupBy({ it[0] }, { Regex("\\[(?:class|runner):([^\\]]+)]").find(it.last())!!.groupValues[1] })
        return File(mapDir(dir), AgentContract.JVM_MODE_FILE).readLines().filter(String::isNotBlank)
            .map { ran[it.substringBefore('\t')].orEmpty().toSet() }
    }

    private fun cases(dir: File): List<String> = File(dir, "build/test-results/test").listFiles { f: File -> f.extension == "xml" }.orEmpty()
        .flatMap { Regex("""<testcase name="([^"]+)" classname="([^"]+)"""").findAll(it.readText()).map { m -> "${m.groupValues[2]} ${m.groupValues[1]}" } }
        .sorted()

    @Test
    fun `only the classes with tests get a test JVM each, and every test runs once`(@TempDir dir: File) {
        val shapes = "src/test/java/dev/sample/ShapesTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.*;
            class ShapesTest {
                @Test void own() { new Beta().thrice(1); }
                @Nested class Inner { @Test void nested() { } }
                static class Settings { Object bean() { return new Alpha(); } }
                static class More { }
                static class Apart { @Test void apart() { } }
            }
            interface Contract { @Test default void kept() { } }
        """.trimIndent()
        val keeps = "src/test/java/dev/sample/KeepsTest.java" to "package dev.sample;\nclass KeepsTest implements Contract { }"
        val old = "src/test/java/dev/sample/OldTest.java" to
            "package dev.sample;\npublic class OldTest { @org.junit.Test public void old() { } }"
        val vintage = hostBuild("maxParallelForks = 1").replace(
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n" +
                "    testImplementation(\"junit:junit:4.13.2\")\n    testRuntimeOnly(\"org.junit.vintage:junit-vintage-engine\")",
        )
        sample(dir, vintage, listOf(oneTest, shapes, keeps, old))
        val shared = runner(dir, "test", "--info").build().output
        val everyTest = cases(dir)
        assertEquals(6, everyTest.size, "$everyTest")
        assertFalse(toldApart(shared), "a recording in shared JVMs was split")
        // So the classes are told apart by their bytes, not by what the recording before saw.
        assertTrue(mapDir(dir).deleteRecursively())

        val output = runner(dir, "test", "--rerun", "--info", "-Pyoriwake.isolatedCapture").build().output

        assertTrue(toldApart(output), output)
        assertEquals(everyTest, cases(dir), output)
        val withTests = setOf("AlphaTest", "ShapesTest", "ShapesTest\$Apart", "KeepsTest", "OldTest").map { setOf("dev.sample.$it") }
        assertEquals((withTests + setOf(emptySet())).map { "$it" }.sorted(), jvms(dir).map { "$it" }.sorted())
    }

    @Test
    fun `a class wrongly taken for a helper still runs its tests, and gets its own JVM in the next recording`(@TempDir dir: File) {
        val checks = listOf("One", "Two").map { name ->
            "src/test/java/dev/sample/${name}Checks.java" to """
                package dev.sample;
                class ${name}Checks { void checkIt() { if (new Beta().thrice(1) != 3) throw new AssertionError("not three"); } }
            """.trimIndent()
        }
        sample(dir, checksBuild.replace("useJUnitPlatform()", "useJUnitPlatform(); failFast = providers.gradleProperty(\"fast\").isPresent"), listOf(oneTest) + checks + checksEngine)
        val both = setOf("dev.sample.OneChecks", "dev.sample.TwoChecks")

        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()

        assertEquals(both + "dev.sample.AlphaTest", ranTests(dir))
        assertEquals(setOf(both, setOf("dev.sample.AlphaTest")), jvms(dir).toSet())
        assertEquals(setOf("isolated", "shared"), modes(dir))

        runner(dir, "test", "--rerun", "-Pyoriwake.isolatedCapture").build()

        assertEquals((both + "dev.sample.AlphaTest").map { setOf(it) }.toSet() + setOf(emptySet()), jvms(dir).toSet())
        assertEquals(setOf("isolated"), modes(dir))

        // A failure in the first round fails the build, also where it stops the run.
        assertTrue(mapDir(dir).deleteRecursively())
        File(dir, "src/test/java/dev/sample/OneChecks.java").run { writeText(readText().replace("!= 3", "== 3")) }
        val red = runner(dir, "test", "-Pyoriwake.isolatedCapture").buildAndFail().output
        assertEquals(both + "dev.sample.AlphaTest", ranTests(dir), red)
        // With the map, each would have a JVM of its own by now.
        assertTrue(mapDir(dir).deleteRecursively())
        File(dir, "build/test-results").deleteRecursively()
        val stopped = runner(dir, "test", "-Pyoriwake.isolatedCapture", "-Pfast").buildAndFail().output
        assertContains(stopped, "There were failing tests")
        assertFalse("dev.sample.AlphaTest" in ranTests(dir), stopped)
    }

    @Test
    fun `a test JVM that dies among the helpers fails the build, and the other classes still run`(@TempDir dir: File) {
        val dying = "src/test/java/dev/sample/DyingChecks.java" to
            "package dev.sample;\nclass DyingChecks { void checkIt() { Runtime.getRuntime().halt(3); } }"
        // Gradle 8.14 writes no test report once a test JVM has died.
        val marks = "src/test/java/dev/sample/MarksTest.java" to "package dev.sample;\n" +
            "class MarksTest { @org.junit.jupiter.api.Test void runs() throws Exception { new java.io.File(\"build/ran\").createNewFile(); } }"
        sample(dir, checksBuild, listOf(marks, dying) + checksEngine)

        val output = runner(dir, "test", "-Pyoriwake.isolatedCapture").buildAndFail().output

        assertContains(output, "finished with non-zero exit value 3")
        assertTrue(File(dir, "build/ran").isFile, output)
    }

    @Test
    fun `each directory of test definitions keeps a test JVM of its own`(@TempDir dir: File) {
        assumeTrue(FunctionalGradle.atLeast(9, 4), "Gradle before 9.4 has no test definition directories")
        val engine = "src/test/java/dev/sample/DirectoryEngine.java" to """
            package dev.sample;
            import org.junit.platform.engine.*;
            import org.junit.platform.engine.discovery.DirectorySelector;
            import org.junit.platform.engine.support.descriptor.*;
            /** One test per directory, which fails when it is not the first in its JVM. */
            public class DirectoryEngine implements TestEngine {
                private static int ran;
                @Override public String getId() { return "directories"; }
                @Override public TestDescriptor discover(EngineDiscoveryRequest request, UniqueId root) {
                    EngineDescriptor engine = new EngineDescriptor(root, "directories");
                    for (DirectorySelector selector : request.getSelectorsByType(DirectorySelector.class)) {
                        String name = selector.getDirectory().getName();
                        engine.addChild(new AbstractTestDescriptor(root.append("directory", name), name, DirectorySource.from(selector.getDirectory())) {
                            @Override public Type getType() { return Type.TEST; }
                        });
                    }
                    return engine;
                }
                @Override public void execute(ExecutionRequest request) {
                    EngineExecutionListener listener = request.getEngineExecutionListener();
                    listener.executionStarted(request.getRootTestDescriptor());
                    for (TestDescriptor test : request.getRootTestDescriptor().getChildren()) {
                        listener.executionStarted(test);
                        listener.executionFinished(test, ran++ == 0 ? TestExecutionResult.successful()
                            : TestExecutionResult.failed(new AssertionError("ran after another directory")));
                    }
                    listener.executionFinished(request.getRootTestDescriptor(), TestExecutionResult.successful());
                }
            }
        """.trimIndent()
        val directories = listOf("one", "two").map { "src/definitions-$it/a.def" to "a\n" }
        sample(
            dir,
            checksBuild.replace("useJUnitPlatform()", "useJUnitPlatform(); testDefinitionDirs.from(\"src/definitions-one\", \"src/definitions-two\")"),
            listOf(oneTest, engine, "src/test/resources/META-INF/services/org.junit.platform.engine.TestEngine" to "dev.sample.DirectoryEngine\n") + directories,
        )
        assertContains(runner(dir, "test").buildAndFail().output, "AssertionError at DirectoryEngine.java")

        val output = runner(dir, "test", "--info", "-Pyoriwake.isolatedCapture").build().output

        assertTrue(toldApart(output), output)
    }

    @Test
    fun `a failure in a class with a JVM of its own fails the build, and stops it under failFast`(@TempDir dir: File) {
        sample(dir, hostBuild("failFast = true"))
        File(dir, "src/test/java/dev/sample/AlphaTest.java").run { writeText(readText().replace("assertEquals(2", "assertEquals(3")) }

        val output = runner(dir, "test", "--info", "-Pyoriwake.isolatedCapture").buildAndFail().output

        assertContains(output, "There were failing tests")
    }

    @Test
    fun `a selecting run and a budgeted recording do not tell the classes apart`(@TempDir dir: File) {
        sample(dir)
        val isolated = runner(dir, "test", "--info", "-Pyoriwake.isolatedCapture").build().output
        assertTrue(toldApart(isolated), isolated)
        changeBeta(dir)

        assertFalse(toldApart(runner(dir, "test", "--info", "-Pyoriwake.select", "-Pyoriwake.isolatedCapture").build().output))
        assertFalse(toldApart(runner(dir, "test", "--info", "-Pyoriwake.isolatedCaptureBudget=4x").build().output))
    }

    @Test
    fun `a selecting run with the flag runs the host's tests with the host's fork settings`(
        @TempDir dir: File,
    ) {
        sample(dir)
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        changeBeta(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.isolatedCapture", "-Pyoriwake.isolatedCaptureForks=3").build().output

        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertEquals("every=0 parallel=2", forks(output))
    }

    @Test
    fun `a selecting run that falls back to capturing keeps the host's fork settings`(@TempDir dir: File) {
        sample(dir)

        // No map yet: the run refuses, runs everything, and captures.
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.isolatedCapture", "-Pyoriwake.isolatedCaptureForks=3").build().output

        assertContains(output, "running everything, so this run also captures")
        assertEquals("every=0 parallel=2", forks(output))
    }

    @Test
    fun `a selecting run that falls back to capturing labels its map shared`(@TempDir dir: File) {
        // One test class, so its one JVM ran one class: only the run's own mode can say "shared".
        sample(dir, tests = listOf(oneTest))

        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.isolatedCapture").build()

        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val modes = File(mapDir, "jvm-mode.tsv").readLines().filter(String::isNotBlank).map { it.substringAfter('\t') }
        assertEquals(setOf("shared"), modes.toSet())
    }

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    /** Every file the decode writes, by name, with its bytes. */
    private fun mapFiles(dir: File): Map<String, List<Byte>> = listOf(
        AgentContract.COVERAGE_FILE, AgentContract.POSITIONS_FILE, AgentContract.FIRST_TOUCH_FILE,
        AgentContract.NAMED_TOUCH_FILE, AgentContract.JVM_MODE_FILE, AgentContract.SCOPE_FILE,
        AgentContract.EFFECTIVE_SCOPE_FILE, AgentContract.MAP_SCHEMA_VERSION_FILE, AgentContract.LOADED_FILE,
        AgentContract.LOADED_PROVENANCE_FILE, AgentContract.LOADED_SCOPE_FILE, CoverageDecoder.CAPTURE_COMMIT_FILE,
        CoverageDecoder.CONSTANTS_FILE, CoverageDecoder.CLASS_DIGESTS_FILE, CoverageDecoder.ANNOTATION_DIGESTS_FILE,
        WorkingTree.SNAPSHOT_FILE,
    ).mapNotNull { name -> File(mapDir(dir), name).takeIf(File::isFile)?.let { name to it.readBytes().toList() } }
        .toMap()

    private fun modes(dir: File) =
        File(mapDir(dir), AgentContract.JVM_MODE_FILE).readLines().filter(String::isNotBlank)
            .map { it.substringAfter('\t') }.toSet()

    /** A change coverage can learn from, beside one it cannot see, so the run falls back and would capture. */
    private fun forceAFallback(dir: File) {
        changeBeta(dir)
        File(dir, "config.yaml").writeText("forces a full run\n")
    }

    private fun selecting(dir: File, vararg extra: String): String {
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select", *extra).build().output
    }

    @Test
    fun `a selecting run that falls back leaves an isolated map exactly as it was`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        val recorded = mapFiles(dir)
        forceAFallback(dir)

        val output = selecting(dir, "-Pyoriwake.isolatedCaptureForks=3")

        assertEquals("full-run", decisionNotes(dir)["outcome"], output)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
        assertEquals("every=0 parallel=2", forks(output))
        assertContains(output, "leaves it alone and nothing is instrumented")
        assertEquals(recorded, mapFiles(dir), "a fallback rewrote a map recorded in isolation")
        assertEquals(setOf("isolated"), modes(dir))

        // With what forced it gone, the next selecting run narrows from the map it left alone. The
        // change is committed, so only the base widened back to the map's older stamp still sees it.
        File(dir, "config.yaml").delete()
        commit(dir, "beta")
        selecting(dir)

        assertEquals("narrowed", decisionNotes(dir)["outcome"])
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir))
    }

    /**
     * With `-PfailingRecording`, every JVM's list of loaded classes is made unreadable, as [makeUnreadable] does
     * it on each system, and a failed test does not stop that run. Any other damage to a record is read as less
     * evidence, and the recording goes on.
     */
    private val failingRecording = """
        val mapRoot = file(".gradle/yoriwake")
        if (providers.gradleProperty("failingRecording").isPresent) {
            ignoreFailures = true
            doLast {
                mapRoot.walk().filter { it.parentFile.name == "loaded" && it.extension == "txt" }.toList().forEach { list ->
                    val acl = Files.getFileAttributeView(list.toPath(), AclFileAttributeView::class.java)
                    if (acl == null) list.setReadable(false)
                    else acl.acl = listOf(
                        AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(acl.owner)
                            .setPermissions(AclEntryPermission.READ_DATA).build(),
                    ) + acl.acl
                }
            }
        }
    """.trimIndent()

    @Test
    fun `a recording that fails leaves the older map, which then runs the test it saw fail`(@TempDir dir: File) {
        val probe = File(dir, "probe").apply { writeText("") }
        assumeTrue(makeUnreadable(probe), "this user can read a file denied to it (root?)")
        probe.delete()
        // Imported, as `java` in a build script is the plugin's extension.
        sample(dir, "import java.nio.file.Files\nimport java.nio.file.attribute.*\n" + hostBuild(failingRecording))
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        val alpha = File(dir, oneTest.first)
        alpha.writeText(oneTest.second.replace("assertEquals(2", "assertEquals(5"))

        val failed = runner(dir, "test", "-Pyoriwake.isolatedCapture", "-PfailingRecording").build().output

        assertContains(failed, "could not update the map")
        assertContains(failed, "the older map stays, with the 1 test(s) this run saw fail or skip marked to run")
        // Only Beta changes from here on, which the older map says AlphaTest never reached.
        alpha.writeText(oneTest.second)
        changeBeta(dir)

        val output = selecting(dir)

        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
        assertFalse("did not finish" in output, output)
    }

    @Test
    fun `a red recording without a report gives the older map up before it is read`(@TempDir dir: File) {
        sample(dir, hostBuild("reports.junitXml.required.set(false)"))
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        File(dir, oneTest.first).writeText(oneTest.second.replace("assertEquals(2", "assertEquals(5"))

        val red = runner(dir, "test", "-Pyoriwake.isolatedCapture", "--info").buildAndFail().output

        assertContains(red, "so the older map is out of use until this one is written")
        assertContains(red, ":test map updated")
    }

    @Test
    fun `a build that stops before its tests start keeps the map`(@TempDir dir: File) {
        sample(dir, hostBuild("""val stop = providers.gradleProperty("stopTests").isPresent
            doFirst { if (stop) throw GradleException("stopped before the tests") }"""))
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        val recorded = mapFiles(dir)

        runner(dir, "test", "--rerun", "-Pyoriwake.isolatedCapture", "-PstopTests").buildAndFail()

        assertEquals(recorded, mapFiles(dir))
    }

    @Test
    fun `the run after a recording that broke off while it wrote the map says so, and records a whole one`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        val inTheWay = File(mapDir(dir), "${AgentContract.FIRST_TOUCH_FILE}.tmp").apply { resolve("x").mkdirs() }
        assertContains(
            runner(dir, "test", "--rerun", "-Pyoriwake.isolatedCapture").build().output,
            "so the next selecting run runs every test",
        )
        inTheWay.deleteRecursively()
        changeBeta(dir)

        val output = selecting(dir)

        assertContains(output, "the last recording did not finish (java.io.FileNotFoundException")
        assertFalse("annotations" in output || "environment" in output, output)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))

        commit(dir, "beta")
        changeBetaAgain(dir)
        assertFalse("did not finish" in selecting(dir))
        assertEquals("narrowed", decisionNotes(dir)["outcome"])
    }

    private fun changeBetaAgain(dir: File) = File(dir, secondClass.first).run { writeText(readText().replace("n + n + n", "2 * n + n")) }

    @Test
    fun `a selecting run that falls back refreshes a shared map`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test").build()
        val recorded = mapFiles(dir)
        forceAFallback(dir)

        val output = selecting(dir)

        assertContains(output, "running everything, so this run also captures")
        assertTrue(
            recorded[AgentContract.POSITIONS_FILE] != mapFiles(dir)[AgentContract.POSITIONS_FILE],
            "the fallback did not re-record the shared map",
        )
        assertEquals(setOf("shared"), modes(dir))
    }

    @Test
    fun `a selecting run that falls back leaves a map that is partly isolated alone`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test").build()
        // A map that is partly isolated, written directly: a filtered isolated run no longer merges
        // into the map, and no other run leaves both modes in one map.
        // The mode is read per JVM that holds a position, so the isolated JVM holds one.
        val alpha = File(mapDir(dir), AgentContract.POSITIONS_FILE).readLines().first { "AlphaTest" in it }
        File(mapDir(dir), AgentContract.POSITIONS_FILE).appendText("earlier/worker-1\t1\t${alpha.substringAfterLast('\t')}\n")
        File(mapDir(dir), AgentContract.JVM_MODE_FILE).appendText("earlier/worker-1\tisolated\n")
        assertEquals(setOf("isolated", "shared"), modes(dir))
        val recorded = mapFiles(dir)
        forceAFallback(dir)

        val output = selecting(dir)

        assertEquals("full-run", decisionNotes(dir)["outcome"], output)
        assertContains(output, "leaves it alone and nothing is instrumented")
        assertEquals(recorded, mapFiles(dir), "a fallback rewrote a map partly recorded in isolation")
    }

    @Test
    fun `a selecting run that refuses over the map's age leaves an isolated map alone`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        assertTrue(File(mapDir(dir), CoverageDecoder.CAPTURE_COMMIT_FILE).delete())
        val recorded = mapFiles(dir)

        val output = selecting(dir)

        assertContains(output, "the next recording run clears it")
        assertContains(output, "leaves it alone and nothing is instrumented")
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
        assertEquals(recorded, mapFiles(dir), "a refused run rewrote a map recorded in isolation")
    }

    @Test
    fun `a selecting run git cannot report changes for leaves an isolated map alone`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        val recorded = mapFiles(dir)
        // A corrupt index fails `git diff` and `git ls-files`, while the commits still resolve.
        File(dir, ".git/index").writeText("not an index")

        val output = selecting(dir)

        assertContains(output, "git could not report changes")
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
        assertEquals(recorded, mapFiles(dir), "a run without a change set rewrote a map recorded in isolation")
        assertContains(output, "leaves it alone and nothing is instrumented")
    }

    @Test
    fun `the flag with the plugin disabled changes nothing`(@TempDir dir: File) {
        sample(dir)

        val output = runner(dir, "test", "-Pyoriwake.disabled", "-Pyoriwake.isolatedCapture").build().output

        assertEquals("every=0 parallel=2", forks(output))
    }

    @Test
    fun `the flag on a run declined over in-JVM parallelism changes nothing`(@TempDir dir: File) {
        sample(dir, hostBuild("systemProperty(\"junit.jupiter.execution.parallel.enabled\", \"true\")"))

        val output = runner(dir, "test", "-Pyoriwake.isolatedCapture").build().output

        assertContains(output, "in-JVM parallel test execution is enabled")
        assertEquals("every=0 parallel=2", forks(output))
    }

    @Test
    fun `an isolated recording run takes the forks setting`(@TempDir dir: File) {
        sample(dir)

        val output = runner(dir, "test", "-Pyoriwake.isolatedCapture", "-Pyoriwake.isolatedCaptureForks=3").build().output

        assertEquals("every=1 parallel=3", forks(output))
        assertContains(output, "up to 3 at a time")
    }

    @Test
    fun `the forks setting never lowers the build's own`(@TempDir dir: File) {
        sample(dir)

        val output = runner(dir, "test", "-Pyoriwake.isolatedCapture", "-Pyoriwake.isolatedCaptureForks=1").build().output

        assertEquals("every=1 parallel=2", forks(output))
    }

    @Test
    fun `a complement with no record to read records with the forks setting`(@TempDir dir: File) {
        sample(dir)

        val output = runner(
            dir, "test", "-Pyoriwake.complement", "-Pyoriwake.isolatedCapture", "-Pyoriwake.isolatedCaptureForks=3",
        ).build().output

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
        assertEquals("every=1 parallel=3", forks(output))
    }

    /**
     * A map file's lines with each test JVM's id replaced by the test class it ran, sorted: the ids
     * are a random run id plus a worker number, which more forks hand out in a different order. A
     * coverage row's duration, its second column, is blanked: no two runs time a test alike.
     */
    private fun byClass(dir: File): Map<String, List<String>> {
        val classOf = File(mapDir(dir), AgentContract.POSITIONS_FILE).readLines().filter(String::isNotBlank)
            .map { it.split('\t') }.groupBy({ it[0] }, { it.last().substringBefore('#').substringBefore('(') })
            .mapValues { (jvm, classes) -> classes.toSet().single().also { check(jvm.isNotEmpty()) } }
        return listOf(
            AgentContract.COVERAGE_FILE, AgentContract.FIRST_TOUCH_FILE, AgentContract.NAMED_TOUCH_FILE,
            AgentContract.POSITIONS_FILE, AgentContract.JVM_MODE_FILE,
        ).associateWith { name ->
            File(mapDir(dir), name).readLines().filter(String::isNotBlank)
                .map { line ->
                    val cells = line.split('\t').map { classOf[it] ?: it }.toMutableList()
                    if (name == AgentContract.COVERAGE_FILE) cells[1] = ""
                    cells.joinToString("\t")
                }.sorted()
        }
    }

    @Test
    fun `more forks record the same isolated map`(@TempDir dir: File) {
        // One JVM at a time first, so the second recording runs both classes at once.
        sample(dir, hostBuild().replace("maxParallelForks = 2", "maxParallelForks = 1"))
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        val sequential = byClass(dir)

        val output = runner(dir, "test", "-Pyoriwake.isolatedCapture", "-Pyoriwake.isolatedCaptureForks=3", "--rerun-tasks")
            .build().output

        assertEquals("every=1 parallel=3", forks(output))
        assertEquals(sequential, byClass(dir), "more forks recorded a different isolated map")
    }

    @Test
    fun `a forks value that is not a count fails the build and names the setting`(@TempDir dir: File) {
        sample(dir)

        listOf("two", "0").forEach { value ->
            val output = runner(dir, "test", "-Pyoriwake.isolatedCapture", "-Pyoriwake.isolatedCaptureForks=$value")
                .buildAndFail().output
            assertContains(output, "-Pyoriwake.isolatedCaptureForks=$value")
        }
    }

    @Test
    fun `an isolatedCapture value that is not a boolean fails the build and names the flag`(@TempDir dir: File) {
        sample(dir)

        val output = runner(dir, "test", "-Pyoriwake.isolatedCapture=yes").buildAndFail().output

        assertContains(output, "-Pyoriwake.isolatedCapture=yes is not a boolean")
    }
}
