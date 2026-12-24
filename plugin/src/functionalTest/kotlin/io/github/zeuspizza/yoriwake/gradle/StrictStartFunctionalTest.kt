package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The strict settings that judge how a test JVM starts: under one, a run whose test task shows its
 * gap runs every test, and so does a run whose map was recorded without it.
 */
class StrictStartFunctionalTest : FunctionalTestSupport() {

    private val everyTest = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest", "dev.sample.GammaTest")

    /** What a change to Beta reaches; AlphaTest runs in the same JVM before both. */
    private val reached = setOf("dev.sample.BetaTest", "dev.sample.GammaTest")

    private val thirdTest = "src/test/java/dev/sample/GammaTest.java" to
        "package dev.sample;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n" +
        "class GammaTest { @Test void passes() { assertEquals(3, new Beta().thrice(1)); } }\n"

    private fun sample(dir: File, extraBuild: String, vararg files: Pair<String, String>) {
        build(
            dir, "build.gradle.kts" to "$minimalBuild\n$extraBuild\n",
            oneClass, oneTest, secondClass, secondTest, thirdTest, classOrderByName, *files,
        )
        committed(dir)
    }

    private var edits = 0

    private fun commitChangeToBeta(dir: File) {
        // Other bytes each time: the same ones would leave the test task up to date.
        File(dir, secondClass.first).writeText(
            "package dev.sample;\npublic class Beta { public int thrice(int n) { int edit = ${++edits}; return n * 3; } }\n",
        )
        commit(dir, "change beta")
    }

    private fun refusal(dir: File) = decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE]

    private fun selectionRecord(dir: File) =
        File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory).let { File(it, AgentContract.SELECTION_FILE) }

    /** A Java agent of the build's own, attached as `-Pagent=argument`, `provider`, `doFirst` or `environment` says. */
    private val agentBuild = """
        val probe = sourceSets.create("probe")
        val probeJar = tasks.register<Jar>("probeJar") {
            archiveFileName.set("probe-agent.jar")
            from(probe.output)
            manifest.attributes(mapOf("Premain-Class" to "probe.Premain"))
        }
        val attached = providers.gradleProperty("agent").orNull
        tasks.test {
            dependsOn(probeJar)
            val option = "-javaagent:" + probeJar.get().archiveFile.get().asFile.absolutePath
            when (attached) {
                "argument" -> jvmArgs(option)
                "provider" -> jvmArgumentProviders.add(CommandLineArgumentProvider { listOf(option) })
                "doFirst" -> doFirst { (this as Test).jvmArgs(option) }
                "environment" -> environment("JAVA_TOOL_OPTIONS", option)
            }
        }
    """.trimIndent()

    private val premain = "src/probe/java/probe/Premain.java" to
        "package probe;\npublic class Premain { public static void premain(String options) {} }\n"

    private val agentStrict = "-Pyoriwake.javaAgentStrict"

    @Test
    fun `under javaAgentStrict a run whose test JVM starts with a Java agent runs every test, however it is attached`(@TempDir dir: File) {
        sample(dir, agentBuild, premain)
        runner(dir, "test", agentStrict).build()
        commitChangeToBeta(dir)

        // JaCoCo's agent and yoriwake's own are attached here too, and neither counts.
        val alone = runner(dir, "test", SELECT, BASE, agentStrict).build().output
        assertEquals(reached, ranTests(dir), alone)
        val record = selectionRecord(dir).readText()

        // The environment first: it is no input of the task, whose last result left AlphaTest out.
        for (how in listOf("environment", "argument", "provider", "doFirst")) {
            val output = runner(dir, "test", SELECT, BASE, agentStrict, "-Pagent=$how").build().output
            assertEquals(everyTest, ranTests(dir), "$how:\n$output")
            assertEquals("java-agent", refusal(dir), "$how:\n$output")
            assertContains(output, "probe-agent.jar")
            assertFalse(selectionRecord(dir).exists(), "$how: a run that ran every test left a record")
        }

        selectionRecord(dir).writeText(record)
        val complement = runner(dir, "test", COMPLEMENT, agentStrict, "-Pagent=environment").build().output
        assertEquals(everyTest, ranTests(dir), complement)
        assertEquals("java-agent", refusal(dir), complement)
        assertContains(complement, "every test ran")

        val optimistic = runner(dir, "test", SELECT, BASE, agentStrict, "-Pagent=environment", "-Pyoriwake.mode=optimistic").build().output
        assertEquals(everyTest, ranTests(dir), optimistic)

        val off = runner(dir, "test", SELECT, BASE, "-Pagent=argument").build().output
        assertEquals(reached, ranTests(dir), off)
        val explained = runner(dir, "yoriwakeExplainTest", BASE, agentStrict, "-Pagent=environment").build().output
        assertContains(explained, "would run everything: the test JVM starts with the Java agent probe-agent.jar (from JAVA_TOOL_OPTIONS)")
    }

    @Test
    fun `under javaAgentStrict a complement run is not up to date once an agent arrives in the environment`(@TempDir dir: File) {
        sample(dir, agentBuild, premain)
        runner(dir, "test", agentStrict).build()
        commitChangeToBeta(dir)
        runner(dir, "test", SELECT, BASE, agentStrict).build()
        assertEquals(reached, ranTests(dir))

        runner(dir, "test", COMPLEMENT, agentStrict).build()
        assertEquals(setOf("dev.sample.AlphaTest"), ranTests(dir))
        assertEquals(TaskOutcome.UP_TO_DATE, runner(dir, "test", COMPLEMENT, agentStrict).build().task(":test")?.outcome)

        // The environment is no input of the task, and the complement run's result is not keyed on it.
        val output = runner(dir, "test", COMPLEMENT, agentStrict, "-Pagent=environment").build().output
        assertEquals(everyTest, ranTests(dir), output)
        assertEquals("java-agent", refusal(dir), output)
    }

    @Test
    fun `under javaAgentStrict a map recorded without it, or with an agent attached, runs every test once`(@TempDir dir: File) {
        sample(dir, agentBuild, premain)
        runner(dir, "test").build()
        commitChangeToBeta(dir)

        val unvouched = runner(dir, "test", SELECT, BASE, agentStrict).build().output
        assertEquals(everyTest, ranTests(dir), unvouched)
        assertEquals("environment-changed", refusal(dir), unvouched)
        assertContains(unvouched, "the map was recorded without javaAgentStrict")

        commitChangeToBeta(dir)
        val vouched = runner(dir, "test", SELECT, BASE, agentStrict).build().output
        assertEquals(reached, ranTests(dir), vouched)

        // Attached after the recording's environment was read, by the build's own doFirst.
        runner(dir, "test", agentStrict, "-Pagent=doFirst", "--rerun").build()
        commitChangeToBeta(dir)
        val attached = runner(dir, "test", SELECT, BASE, agentStrict).build().output
        assertEquals(everyTest, ranTests(dir), attached)
        assertContains(attached, "javaAgentStrict found probe-agent.jar when the map was recorded and none now")

        commitChangeToBeta(dir)
        val off = runner(dir, "test", SELECT, BASE).build().output
        assertEquals(reached, ranTests(dir), "a run without the setting compares nothing of it\n$off")
        assertNull(refusal(dir), off)

        runner(dir, "test", agentStrict, "-Pagent=environment").build()
        val again = runner(dir, "test", agentStrict).build()
        assertEquals(TaskOutcome.SUCCESS, again.task(":test")?.outcome, "a recording without the agent replaces the map\n${again.output}")
        val settled = runner(dir, "test", agentStrict).build()
        assertEquals(TaskOutcome.UP_TO_DATE, settled.task(":test")?.outcome, settled.output)
    }

    @Test
    fun `the doctor offers javaAgentStrict where a Java agent besides JaCoCo's is attached`(@TempDir dir: File) {
        sample(dir, agentBuild, premain)

        val alone = runner(dir, "yoriwakeDoctorTest").build().output
        assertFalse("javaAgentStrict closes a gap" in alone, alone)

        val attached = runner(dir, "yoriwakeDoctorTest", "-Pagent=argument").build().output
        assertContains(attached, "javaAgentStrict closes a gap")
        assertContains(attached, "probe-agent.jar")
        assertContains(attached, "yoriwake { javaAgentStrict = true }")

        val set = runner(dir, "yoriwakeDoctorTest", "-Pagent=argument", agentStrict).build().output
        assertFalse("javaAgentStrict closes a gap" in set, set)
    }

    /** The released agents `-Pagents=` names, comma-separated, attached to the test JVM. */
    private val releasedAgents = """
        val released = configurations.create("released") { isTransitive = false }
        dependencies {
            testImplementation("org.mockito:mockito-core:5.25.0")
            "released"("org.mockito:mockito-core:5.25.0")
            "released"("net.bytebuddy:byte-buddy-agent:1.18.17")
            "released"("org.jetbrains.kotlinx:kover-jvm-agent:0.9.11")
        }
        val coverageOptions = file("kover.args")
        val names = providers.gradleProperty("agents").get().split(",").filter(String::isNotEmpty)
        tasks.test {
            names.forEach { name ->
                val jar = released.files.single { it.name.startsWith(name + "-") }.absolutePath
                jvmArgs("-javaagent:" + jar + if (name == "kover-jvm-agent") "=file:" + coverageOptions.absolutePath else "")
            }
        }
    """.trimIndent()

    /** Mocks the class whose opens yoriwake hooks, before ReadsTest opens Delta's class file through it. */
    private val mockThenRead = arrayOf(
        "src/main/java/dev/sample/Delta.java" to "package dev.sample;\npublic class Delta { public int one() { return 1; } }\n",
        "src/test/java/dev/sample/MocksTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            import static org.mockito.Mockito.*;
            class MocksTest {
                @Test void mocks() throws Exception {
                    java.io.FileInputStream stream = mock(java.io.FileInputStream.class);
                    when(stream.read()).thenReturn(7);
                    assertEquals(7, stream.read());
                    Alpha alpha = mock(Alpha.class);
                    when(alpha.twice(1)).thenReturn(5);
                    assertEquals(5, alpha.twice(1));
                }
            }
        """.trimIndent(),
        "src/test/java/dev/sample/ReadsTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class ReadsTest {
                @Test void reads() throws Exception {
                    try (java.io.InputStream in = new java.io.FileInputStream("build/classes/java/main/dev/sample/Delta.class")) {
                        assertTrue(in.readAllBytes().length > 0);
                    }
                }
            }
        """.trimIndent(),
    )

    /** Each test and the classes the map says it executed. */
    private fun recordedClasses(dir: File) = File(selectionRecord(dir).parentFile, "coverage.tsv").readLines()
        .filter { "[method:" in it }.map { it.split('\t') }
        .associate { columns -> columns.first { "[method:" in it } to columns[2] }

    @Test
    fun `under javaAgentStrict a reviewed release of a well-known agent leaves selection as it is without one`(@TempDir root: File) {
        var alone: Map<String, String>? = null
        for (agents in listOf("", "mockito-core", "byte-buddy-agent", "kover-jvm-agent,mockito-core")) {
            val dir = File(root, "with-" + agents.replace(',', '-')).apply { mkdirs() }
            sample(dir, releasedAgents, "kover.args" to "report.file=build/kover.ic\n", *mockThenRead)
            val attached = "-Pagents=$agents"
            runner(dir, "test", agentStrict, attached).build()
            val recorded = recordedClasses(dir)
            assertTrue(recorded.values.any { "Beta" in it }, "$agents: $recorded")
            assertEquals(alone ?: recorded, recorded, agents)
            alone = recorded

            // Only the read says that ReadsTest depends on Delta, through a hook in the class MocksTest mocked.
            File(dir, "src/main/java/dev/sample/Delta.java").writeText("package dev.sample;\npublic class Delta { public int one() { return 2; } }\n")
            commit(dir, "change delta")
            val delta = runner(dir, "test", SELECT, BASE, agentStrict, attached).build().output
            assertEquals(setOf("dev.sample.ReadsTest"), ranTests(dir), "$agents:\n$delta")
            assertNull(refusal(dir), "$agents:\n$delta")

            // Every test from the first that loads Beta on may see it; AlphaTest ran before.
            commitChangeToBeta(dir)
            val beta = runner(dir, "test", SELECT, BASE, agentStrict, attached).build().output
            assertEquals(reached + setOf("dev.sample.MocksTest", "dev.sample.ReadsTest"), ranTests(dir), "$agents:\n$beta")
            assertNull(refusal(dir), "$agents:\n$beta")

            val doctor = runner(dir, "yoriwakeDoctorTest", attached).build().output
            assertFalse("javaAgentStrict closes a gap" in doctor, "$agents:\n$doctor")

            if (agents != "mockito-core") continue
            // A test may need the agent itself, so one that is gone runs every test once.
            val gone = runner(dir, "test", SELECT, BASE, agentStrict, "-Pagents=").build().output
            assertEquals("environment-changed", refusal(dir), gone)
            assertContains(gone, "started with the reviewed Java agents mockito-core-5.25.0.jar when the map was recorded and none now")
        }
    }

    /**
     * An engine whose `discover()` runs AlphaTest in a launcher of its own, once `build/launch` exists,
     * and writes how many tests that launcher found and passed.
     */
    private val launchingEngine = arrayOf(
        "src/test/resources/META-INF/services/org.junit.platform.engine.TestEngine" to "dev.sample.LaunchingEngine\n",
        "src/test/java/dev/sample/LaunchingEngine.java" to """
            package dev.sample;
            import java.nio.file.*;
            import org.junit.platform.engine.*;
            import org.junit.platform.engine.support.descriptor.EngineDescriptor;
            import org.junit.platform.launcher.EngineFilter;
            import org.junit.platform.launcher.core.*;
            import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
            import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
            public class LaunchingEngine implements TestEngine {
                @Override public String getId() { return "launching"; }
                @Override public TestDescriptor discover(EngineDiscoveryRequest request, UniqueId id) {
                    if (!Files.exists(Paths.get("build/launch"))) return new EngineDescriptor(id, "launching");
                    SummaryGeneratingListener summary = new SummaryGeneratingListener();
                    LauncherFactory.create().execute(
                        LauncherDiscoveryRequestBuilder.request().selectors(selectClass("dev.sample.AlphaTest"))
                            .filters(EngineFilter.includeEngines("junit-jupiter")).build(), summary);
                    try {
                        Files.createDirectories(Paths.get("build"));
                        Files.writeString(Paths.get("build/nested.txt"),
                            summary.getSummary().getTestsFoundCount() + " " + summary.getSummary().getTestsSucceededCount());
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                    return new EngineDescriptor(id, "launching");
                }
                @Override public void execute(ExecutionRequest request) {}
            }
        """.trimIndent(),
    )

    private val launcherAtCompile = minimalBuild.replace(
        """testRuntimeOnly("org.junit.platform:junit-platform-launcher")""",
        """testImplementation("org.junit.platform:junit-platform-launcher")""",
    )

    private val nestedStrict = "-Pyoriwake.nestedLauncherStrict"

    private fun nested(dir: File) = File(dir, "build/nested.txt").readText()

    /** The test classes of the map's own test records. */
    private fun recordedTests(dir: File) = File(selectionRecord(dir).parentFile, "coverage.tsv").readLines()
        .filter { "[method:" in it }.map { Regex("""\[class:([^\]]+)]""").find(it)!!.groupValues[1] }

    @Test
    fun `under nestedLauncherStrict a launcher an engine starts while it discovers runs every test it discovers`(@TempDir dir: File) {
        sample(dir, "", "build.gradle.kts" to launcherAtCompile, *launchingEngine)
        runner(dir, "test").build()
        File(dir, "build/launch").writeText("")
        commitChangeToBeta(dir)

        val off = runner(dir, "test", SELECT, BASE).build().output
        assertEquals("0 0", nested(dir), "filtered as the outer launcher is\n$off")

        val unvouched = runner(dir, "test", SELECT, BASE, nestedStrict).build().output
        assertEquals(everyTest, ranTests(dir), unvouched)
        assertContains(unvouched, "the map was recorded without nestedLauncherStrict")
        assertEquals(everyTest.sorted(), recordedTests(dir).sorted(), "the nested launcher's test was recorded as the task's")
        commitChangeToBeta(dir)

        val strict = runner(dir, "test", SELECT, BASE, nestedStrict).build().output
        assertEquals("1 1", nested(dir), strict)
        assertEquals(reached, ranTests(dir), strict)
        // The merged record names no writer; each test JVM's part does.
        val writers = selectionRecord(dir).parentFile.listFiles()!!
            .filter { it.name.startsWith(AgentContract.DECISIONS_FILE + ".") && it.name.endsWith(AgentContract.DECISIONS_PART_SUFFIX) }
            .map { part -> part.readLines().single { it.startsWith(AgentContract.NOTE_PREFIX + AgentContract.WRITER_NOTE + "\t") }.substringAfter('\t') }
        assertEquals(listOf("1 of 1"), writers, strict)
        assertEquals(everyTest, decisionReasons(dir).keys.mapNotNull { Regex("""\[class:([^\]]+)]""").find(it)?.groupValues?.get(1) }.toSet())
    }

    /** Listeners switched off as `-Plisteners=<pattern>` says, where no fingerprint compares it. */
    private val listenersBuild = """
        providers.gradleProperty("listeners").orNull?.let { pattern ->
            tasks.test { environment("JAVA_TOOL_OPTIONS", "-Djunit.platform.execution.listeners.deactivate=" + pattern) }
        }
    """.trimIndent()

    @Test
    fun `under nestedLauncherStrict a run whose listeners are switched off runs every test`(@TempDir dir: File) {
        sample(dir, listenersBuild)
        runner(dir, "test", nestedStrict).build()
        commitChangeToBeta(dir)

        val spared = runner(dir, "test", SELECT, BASE, nestedStrict, "-Plisteners=org.acme.*").build().output
        assertEquals(reached, ranTests(dir), spared)
        val record = selectionRecord(dir).readText()

        val explained = runner(dir, "yoriwakeExplainTest", BASE, nestedStrict, "-Plisteners=io.github.*").build().output
        assertContains(explained, "would run everything: yoriwake's JUnit Platform listener is switched off")
        val switchedOff = runner(dir, "test", SELECT, BASE, nestedStrict, "-Plisteners=io.github.*").build().output
        assertEquals(everyTest, ranTests(dir), switchedOff)
        assertEquals("listeners-deactivated", refusal(dir), switchedOff)
        assertFalse(selectionRecord(dir).exists(), "a run that ran every test left a record")

        selectionRecord(dir).writeText(record)
        val complement = runner(dir, "test", COMPLEMENT, nestedStrict, "-Plisteners=*").build().output
        assertEquals(everyTest, ranTests(dir), complement)
        assertEquals("listeners-deactivated", refusal(dir), complement)
        assertContains(complement, "every test ran")

        val off = runner(dir, "test", SELECT, BASE, "-Plisteners=*").build().output
        assertEquals(reached, ranTests(dir), off)
    }

    @Test
    fun `explain finds the listeners switched off by a file a variable names from the test's working directory, as the run does`(@TempDir dir: File) {
        File(dir, "options.txt").writeText("-Djunit.platform.execution.listeners.deactivate=*\n")
        sample(dir, "if (providers.gradleProperty(\"file\").isPresent) tasks.test { environment(\"JDK_JAVA_OPTIONS\", \"@options.txt\") }")
        runner(dir, "test", nestedStrict).build()
        commitChangeToBeta(dir)

        val explained = runner(dir, "yoriwakeExplainTest", BASE, nestedStrict, "-Pfile").build().output
        assertContains(explained, "would run everything: yoriwake's JUnit Platform listener is switched off")
        val output = runner(dir, "test", SELECT, BASE, nestedStrict, "-Pfile").build().output
        assertEquals(everyTest, ranTests(dir), output)
        assertEquals("listeners-deactivated", refusal(dir), output)
    }

    @Test
    fun `the doctor offers nestedLauncherStrict where the build switches yoriwake's listener off`(@TempDir dir: File) {
        sample(dir, listenersBuild)

        val spared = runner(dir, "yoriwakeDoctorTest", "-Plisteners=org.acme.*").build().output
        assertFalse("nestedLauncherStrict closes a gap" in spared, spared)

        val switchedOff = runner(dir, "yoriwakeDoctorTest", "-Plisteners=*").build().output
        assertContains(switchedOff, "nestedLauncherStrict closes a gap")
        assertContains(switchedOff, "junit.platform.execution.listeners.deactivate=* from JAVA_TOOL_OPTIONS")

        File(dir, classOrderByName.first).appendText("junit.platform.execution.listeners.deactivate=io.github.zeuspizza.*\n")
        val inFile = runner(dir, "yoriwakeDoctorTest").build().output
        assertContains(inFile, "nestedLauncherStrict closes a gap")
        assertContains(inFile, "junit-platform.properties")
    }

    /** Given `-Pwrap`, wraps every action of the test task once the task graph is ready. */
    private val wrappingBuild = """
        if (providers.gradleProperty("wrap").isPresent) {
            tasks.test {
                gradle.taskGraph.whenReady {
                    actions = actions.map { action -> Action<Task> { action.execute(this) } }
                }
            }
        }
    """.trimIndent()

    private val wrappedStrict = "-Pyoriwake.wrappedActionsStrict"

    @Test
    fun `under wrappedActionsStrict a run whose build wraps the test task's actions runs every test`(@TempDir dir: File) {
        sample(dir, wrappingBuild)
        // Recorded while wrapped: what the wrapper did after the last look is not in its map.
        runner(dir, "test", wrappedStrict, "-Pwrap").build()
        commitChangeToBeta(dir)
        val recordedWrapped = runner(dir, "test", SELECT, BASE, wrappedStrict).build().output
        assertEquals(everyTest, ranTests(dir), recordedWrapped)
        assertContains(recordedWrapped, "wrappedActionsStrict found wrapped actions when the map was recorded and none now")
        commitChangeToBeta(dir)

        val unwrapped = runner(dir, "test", SELECT, BASE, wrappedStrict).build().output
        assertEquals(reached, ranTests(dir), unwrapped)
        val record = selectionRecord(dir).readText()

        val explained = runner(dir, "yoriwakeExplainTest", BASE, wrappedStrict, "-Pwrap").build().output
        assertContains(explained, "would run everything: the test task's actions are wrapped")
        val wrapped = runner(dir, "test", SELECT, BASE, wrappedStrict, "-Pwrap").build().output
        assertEquals(everyTest, ranTests(dir), wrapped)
        assertEquals("wrapped-task-actions", refusal(dir), wrapped)
        assertFalse(selectionRecord(dir).exists(), "a run that ran every test left a record")

        selectionRecord(dir).writeText(record)
        val complement = runner(dir, "test", COMPLEMENT, wrappedStrict, "-Pwrap").build().output
        assertEquals(everyTest, ranTests(dir), complement)
        assertEquals("wrapped-task-actions", refusal(dir), complement)
        assertContains(complement, "every test ran")

        val off = runner(dir, "test", SELECT, BASE, "-Pwrap").build().output
        assertEquals(reached, ranTests(dir), off)
    }

    @Test
    fun `the doctor offers wrappedActionsStrict where the build wraps the test task's actions`(@TempDir dir: File) {
        sample(dir, wrappingBuild)

        val unwrapped = runner(dir, "yoriwakeDoctorTest").build().output
        assertFalse("wrappedActionsStrict closes a gap" in unwrapped, unwrapped)

        val wrapped = runner(dir, "yoriwakeDoctorTest", "-Pwrap").build().output
        assertContains(wrapped, "wrappedActionsStrict closes a gap")
        assertContains(wrapped, "yoriwake { wrappedActionsStrict = true }")
    }

    @Test
    fun `under aliasReadsStrict a recording lists the classpath's directories for its test JVMs, and a map without it runs every test`(@TempDir dir: File) {
        // A test sees the list its own JVM was given; the map keeps none.
        val listTest = "src/test/java/dev/sample/ListTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            class ListTest {
                @Test void lists() throws Exception {
                    String file = System.getProperty("yoriwake.internal.capture.innerDirectories");
                    // A run that narrows captures nothing, and is given none.
                    if (file != null && new java.io.File(file).exists()) for (String line : java.nio.file.Files.readAllLines(java.nio.file.Path.of(file))) System.out.println("inner " + line);
                }
            }
        """.trimIndent()
        sample(dir, "tasks.test { testLogging.showStandardStreams = true }", listTest)
        val strict = "-Pyoriwake.aliasReadsStrict"
        val plain = runner(dir, "test").build().output
        assertFalse("inner " in plain, plain)
        commitChangeToBeta(dir)

        val first = runner(dir, "test", SELECT, BASE, strict).build().output
        assertEquals(everyTest + "dev.sample.ListTest", ranTests(dir), first)
        assertContains(first, "the map was recorded without aliasReadsStrict")
        // The file holds a backslash escaped, as the product reads it back; collapse the doubled separator too.
        assertContains(first.replace('\\', '/').replace(Regex("/+"), "/"), "/build/resources/test")
        assertFalse(File(selectionRecord(dir).parentFile, "inner-directories.tsv").exists(), "machine paths beside the map")

        commitChangeToBeta(dir)
        val second = runner(dir, "test", SELECT, BASE, strict).build().output
        assertFalse("dev.sample.AlphaTest" in ranTests(dir), second)
    }

    private companion object {
        const val SELECT = "-Pyoriwake.select"
        const val COMPLEMENT = "-Pyoriwake.complement"
        const val BASE = "-Pyoriwake.base=HEAD~1"
    }
}
