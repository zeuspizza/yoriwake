package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on the test JVM's environment: the JDK, the system properties the task passes and the
 * variables a build lists. A test can take another path in another environment, so a selecting run
 * whose environment differs from the map's runs every test; each attempt here moves the
 * environment with the working tree, by a value the build derives from whether the tree is clean.
 */
class TestJvmEnvironmentAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    private val codec = source(
        "src/main/java/dev/sample/Codec.java",
        """
        package dev.sample;
        public class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }
        """,
    )

    private val other = source(
        "src/main/java/dev/sample/Other.java",
        "package dev.sample;\npublic class Other { public int one() { return 1; } }",
    )

    private val first = source(
        "src/test/java/dev/sample/A0UnrelatedTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """,
    )

    private val codecTest = source(
        "src/test/java/dev/sample/A9CodecTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A9CodecTest { @Test void reverses() { assertEquals("cba", new Codec().encode("abc")); } }
        """,
    )

    private fun changeCodec(dir: File) {
        val file = File(dir, codec.first)
        file.writeText(file.readText().replace("reverse()", "reverse().append(\"!\")"))
    }

    /** A test that passes only on a clean tree, as the system property `tree.state` reports it. */
    private val propertyTest = source(
        "src/test/java/dev/sample/A1TreeStateTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A1TreeStateTest { @Test void clean() { assertEquals("clean", System.getProperty("tree.state")); } }
        """,
    )

    /** `clean` while the working tree has no change, `dirty` otherwise; read when the build is configured. */
    private val treeState = """
        val treeState = providers.exec { commandLine("git", "status", "--porcelain") }
            .standardOutput.asText.map { if (it.isBlank()) "clean" else "dirty" }
    """.trimIndent()

    /** [minimalBuild] with [before] above the test task's block, [extra] inside it, and [after] below it. */
    private fun buildWith(extra: String, before: String = "", after: String = "") = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        before.trimIndent() + "\n" + treeState + "\n" +
            "tasks.test {\n    useJUnitPlatform()\n" + extra.trimIndent().prependIndent("    ") + "\n}\n" + after.trimIndent(),
    )

    // Track: code reading. Boundary: the fingerprint takes system properties from the task's JVM
    // arguments that start with `-D`. The java launcher also reads arguments from an `@file`, so a
    // property the build passes through an argument file is set in the test JVM and never compared.
    @Test
    fun `a system property passed through a JVM argument file runs everything when it changed`(@TempDir dir: File) {
        val build = buildWith(
            """
            dependsOn("stampArgs")
            jvmArgs("@" + layout.buildDirectory.file("gen/test.args").get().asFile.absolutePath)
            """,
            after = """
            tasks.register("stampArgs") {
                val out = layout.buildDirectory.file("gen/test.args")
                val state = treeState
                inputs.property("state", state)
                outputs.file(out)
                doLast { out.get().asFile.apply { parentFile.mkdirs() }.writeText("-Dtree.state=" + state.get() + "\n") }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1TreeStateTest", Aim.Forced("environment-changed"),
            listOf(codec, other, first, propertyTest, codecTest, classOrderByName), buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the fingerprint takes system properties from the task's `-D`
    // arguments and from the `@file`s the java launcher expands. HotSpot itself reads more options
    // from the file `-XX:VMOptionsFile` names, `-D` among them, so a property passed that way is set
    // in the test JVM while the argument the fingerprint sees stays the same.
    @Test
    fun `a system property passed through a VM options file runs everything when it changed`(@TempDir dir: File) {
        val build = buildWith(
            """
            dependsOn("stampOptions")
            jvmArgs("-XX:VMOptionsFile=" + layout.buildDirectory.file("gen/test.options").get().asFile.absolutePath)
            """,
            after = """
            tasks.register("stampOptions") {
                val out = layout.buildDirectory.file("gen/test.options")
                val state = treeState
                inputs.property("state", state)
                outputs.file(out)
                doLast { out.get().asFile.apply { parentFile.mkdirs() }.writeText("-Dtree.state=" + state.get() + "\n") }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1TreeStateTest", Aim.Forced("environment-changed"),
            listOf(codec, other, first, propertyTest, codecTest, classOrderByName), buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the fingerprint reads the task's JVM arguments as Gradle hands
    // them to the test JVM, argument providers included, which are asked for their arguments only
    // when the task runs.
    @Test
    fun `a system property an argument provider passes runs everything when it changed`(@TempDir dir: File) {
        val build = buildWith(
            "jvmArgumentProviders.add(TreeStateArgument(treeState))",
            before = """
            class TreeStateArgument(@get:Input val state: Provider<String>) : CommandLineArgumentProvider {
                override fun asArguments() = listOf("-Dtree.state=" + state.get())
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1TreeStateTest", Aim.Forced("environment-changed"),
            listOf(codec, other, first, propertyTest, codecTest, classOrderByName), buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a capture writes the fingerprint it starts with to a pending
    // file the decode folds into the map; a capture whose pending file is gone by then writes no
    // row for its test JVMs, and the next selecting run must refuse as unrecorded rather than
    // compare against nothing. A build's own doFirst runs after yoriwake's and removes it.
    @Test
    fun `a capture whose pending fingerprint a doFirst removes runs everything as unrecorded`(@TempDir dir: File) {
        val codecRunner = source(
            "src/test/java/dev/sample/A1CodecTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1CodecTest { @Test void reverses() { assertEquals("cba", new Codec().encode("abc")); } }
            """,
        )
        val build = buildWith(
            """
            val state = File(rootDir, ".gradle/yoriwake")
            doFirst { state.walkTopDown().filter { it.name == "environment.pending" }.forEach { it.delete() } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1CodecTest", Aim.Forced("environment-unrecorded"),
            listOf(codec, other, first, codecRunner, classOrderByName), buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: fixtures. Row: EV1.
    @Test
    fun `a test that needs Java 21 selecting on a Java 17 test JVM runs everything`(@TempDir dir: File) {
        val featureTest = source(
            "src/test/java/dev/sample/A1FeatureTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class A1FeatureTest { @Test void recent() { assertTrue(Runtime.version().feature() >= 21, Runtime.version().toString()); } }
            """,
        )
        val build = buildWith(
            """
            javaLauncher.set(javaToolchains.launcherFor {
                languageVersion.set(treeState.map { JavaLanguageVersion.of(if (it == "clean") 21 else 17) })
            })
            """,
            after = "tasks.withType<JavaCompile>().configureEach { options.release.set(11) }",
        )
        val result = attempt(
            dir, "dev.sample.A1FeatureTest", Aim.Forced("environment-changed"),
            listOf(
                codec, other, first, featureTest, codecTest, classOrderByName,
                "gradle.properties" to "org.gradle.java.installations.auto-download=false\n",
            ),
            buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: fixtures. Row: EV2.
    @Test
    fun `a system property of the test task with another value runs everything`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1TreeStateTest", Aim.Forced("environment-changed"),
            listOf(codec, other, first, propertyTest, codecTest, classOrderByName),
            buildScript = buildWith("systemProperty(\"tree.state\", treeState.get())"),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: fixtures. Row: EV3.
    @Test
    fun `a listed environment variable with another value runs everything`(@TempDir dir: File) {
        val variableTest = source(
            "src/test/java/dev/sample/A1TreeVariableTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1TreeVariableTest { @Test void clean() { assertEquals("clean", System.getenv("TREE_STATE")); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1TreeVariableTest", Aim.Forced("environment-changed"),
            listOf(codec, other, first, variableTest, codecTest, classOrderByName),
            buildScript = buildWith(
                "environment(\"TREE_STATE\", treeState.get())",
                after = "yoriwake { environmentInclude.add(\"TREE_STATE\") }",
            ),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** A test that passes only while the variable MODE is `a`. */
    private val modeTest = source(
        "src/test/java/dev/sample/A1ModeTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A1ModeTest { @Test void modeA() { assertEquals("a", System.getenv("MODE")); } }
        """,
    )

    /** Codec rewritten to behave as before, so that only the environment can fail a test. */
    private fun rewriteCodec(dir: File) {
        val file = File(dir, codec.first)
        file.writeText(file.readText().replace("new StringBuilder(s)", "new StringBuilder().append(s)"))
    }

    // Track: code reading. Boundary: the environment is compared by an action of the test task, and
    // Gradle takes no variable of the test JVM for an input. A selecting run that differs from the
    // one before it only in a variable the tests read must still run them.
    @Test
    fun `under environmentReadsStrict a variable that changed after a selecting run runs its reader`(@TempDir dir: File) {
        val result = settledAttempt(
            dir, "dev.sample.A1ModeTest", Aim.Forced("environment-changed"),
            listOf(codec, other, first, modeTest, codecTest, classOrderByName),
            minimalBuild + "\nyoriwake { environmentReadsStrict.set(true) }\n",
            recorded = Run(environment = mapOf("MODE" to "a")),
            settled = Run(environment = mapOf("MODE" to "a")),
            moved = Run(environment = mapOf("MODE" to "b")),
        ) { rewriteCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: as above, for a result the build cache holds from another job: it
    // left the reader out, and its key says nothing of the variable.
    @Test
    fun `under environmentReadsStrict the build cache answers no run with another value of a read variable`(
        @TempDir dir: File, @TempDir cache: File,
    ) {
        val settings = "settings.gradle.kts" to
            "rootProject.name = \"sample\"\nbuildCache { local { directory = file(\"${cache.invariantSeparatorsPath}\") } }\n"
        val result = settledAttempt(
            dir, "dev.sample.A1ModeTest", Aim.Forced("environment-changed"),
            listOf(settings, codec, other, first, modeTest, codecTest, classOrderByName),
            minimalBuild + "\nyoriwake { environmentReadsStrict.set(true) }\n",
            recorded = Run(listOf("--build-cache"), mapOf("MODE" to "a")),
            settled = Run(listOf("--build-cache"), mapOf("MODE" to "a")),
            moved = Run(listOf("--build-cache"), mapOf("MODE" to "b")) { File(it, "build").deleteRecursively() },
        ) { rewriteCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the time zone is compared on every run, by the same action.
    @Test
    fun `a time zone that changed after a selecting run runs the test that uses it`(@TempDir dir: File) {
        val zoneTest = source(
            "src/test/java/dev/sample/A1ZoneTest.java",
            """
            package dev.sample;
            import java.util.TimeZone;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1ZoneTest { @Test void utc() { assertEquals(0, TimeZone.getDefault().getRawOffset()); } }
            """,
        )
        val result = settledAttempt(
            dir, "dev.sample.A1ZoneTest", Aim.Forced("environment-changed"),
            listOf(codec, other, first, zoneTest, codecTest, classOrderByName), minimalBuild,
            recorded = Run(environment = mapOf("TZ" to "UTC")),
            settled = Run(environment = mapOf("TZ" to "UTC")),
            moved = Run(environment = mapOf("TZ" to "Asia/Tokyo")),
        ) { rewriteCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the setting compares the heap, which Gradle takes for no input of a
    // test task.
    @Test
    fun `under jvmArgumentsStrict a heap that changed after a selecting run runs the test that depends on it`(@TempDir dir: File) {
        val heapTest = source(
            "src/test/java/dev/sample/A1HeapTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class A1HeapTest { @Test void roomy() { assertTrue(Runtime.getRuntime().maxMemory() > 300_000_000L); } }
            """,
        )
        val build = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            "tasks.test {\n    useJUnitPlatform()\n    maxHeapSize = providers.gradleProperty(\"heap\").get()\n}",
        ) + "\nyoriwake { jvmArgumentsStrict.set(true) }\n"
        val result = settledAttempt(
            dir, "dev.sample.A1HeapTest", Aim.Forced("environment-changed"),
            listOf(codec, other, first, heapTest, codecTest, classOrderByName), build,
            recorded = Run(listOf("-Pheap=512m")), settled = Run(listOf("-Pheap=512m")), moved = Run(listOf("-Pheap=128m")),
        ) { rewriteCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: JAVA_TOOL_OPTIONS is compared as the variable, which no input holds
    // either; javaAgentStrict runs the task again for the same variable.
    @Test
    fun `under jvmArgumentsStrict JAVA_TOOL_OPTIONS that changed after a selecting run runs every test`(@TempDir dir: File) {
        val toolTest = source(
            "src/test/java/dev/sample/A1ToolOptionsTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertNull;
            class A1ToolOptionsTest { @Test void plain() { assertNull(System.getProperty("probe.mode")); } }
            """,
        )
        val result = settledAttempt(
            dir, "dev.sample.A1ToolOptionsTest", Aim.Forced("environment-changed"),
            listOf(codec, other, first, toolTest, codecTest, classOrderByName),
            minimalBuild + "\nyoriwake { jvmArgumentsStrict.set(true) }\n",
            recorded = Run(), settled = Run(), moved = Run(environment = mapOf("JAVA_TOOL_OPTIONS" to "-Dprobe.mode=on")),
        ) { rewriteCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the look after the build's doFirst actions is an action too, so
    // what one of them sets is compared only where the task executes.
    @Test
    fun `under doFirstEnvironmentStrict a property a doFirst sets otherwise after a selecting run runs every test`(@TempDir dir: File) {
        val build = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            """
            tasks.test {
                useJUnitPlatform()
                val state = providers.gradleProperty("state").get()
                doFirst { (this as Test).systemProperty("tree.state", state) }
            }
            """.trimIndent(),
        ) + "\nyoriwake { doFirstEnvironmentStrict.set(true) }\n"
        val result = settledAttempt(
            dir, "dev.sample.A1TreeStateTest", Aim.Forced("environment-changed"),
            listOf(codec, other, first, propertyTest, codecTest, classOrderByName), build,
            recorded = Run(listOf("-Pstate=clean")), settled = Run(listOf("-Pstate=clean")), moved = Run(listOf("-Pstate=dirty")),
        ) { rewriteCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: JUnit asks for the variable, not the test, and it does so before a
    // test that then does not run: the read must be recorded all the same.
    @Test
    fun `under environmentReadsStrict a variable only JUnit's condition reads runs the test it switches on`(@TempDir dir: File) {
        val conditional = source(
            "src/test/java/dev/sample/A1ConditionalTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
            import static org.junit.jupiter.api.Assertions.fail;
            class A1ConditionalTest {
                @Test @EnabledIfEnvironmentVariable(named = "MODE", matches = "it") void onlyThere() { fail("switched on"); }
            }
            """,
        )
        build(
            dir, "build.gradle.kts" to minimalBuild + "\nyoriwake { environmentReadsStrict.set(true) }\n",
            codec, other, first, conditional, codecTest, classOrderByName,
        )
        committed(dir)
        runner(dir, "test").build()
        rewriteCodec(dir)
        val results = File(dir, "build/test-results/test/TEST-dev.sample.A1ConditionalTest.xml")
        // The sibling run, without the variable: it narrows. A test JUnit skipped has no outcome, so it runs again.
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
        kotlin.test.assertEquals(setOf("dev.sample.A1ConditionalTest", "dev.sample.A9CodecTest"), ranTests(dir))
        File(dir, "build/test-results").deleteRecursively()

        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").withEnvironment(System.getenv() + ("MODE" to "it")).run()
        val ran = passedIn(results)
        val notes = decisions(File(dir, ".gradle/yoriwake"), "dev.sample.A1ConditionalTest").first
        runner(dir, "test", "--rerun", "-Pyoriwake.disabled").withEnvironment(System.getenv() + ("MODE" to "it")).run()

        kotlin.test.assertEquals(false, passedIn(results), "the variable does not fail the target")
        kotlin.test.assertEquals(false, ran, "the target did not run")
        kotlin.test.assertTrue("environment-changed" in forcedKinds(notes), notes.toString())
    }

    // Track: code reading. Boundary: the map holds the property only under a key, and this run has none to compare it with.
    @Test
    fun `a build edit to a secret property recorded under a key runs every test without the key`(@TempDir dir: File) {
        val secretTest = source(
            "src/test/java/dev/sample/A1SecretTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1SecretTest { @Test void known() { assertEquals("hunter2", System.getProperty("db.password")); } }
            """,
        )
        val script = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            "tasks.test { useJUnitPlatform(); systemProperty(\"db.password\", \"hunter2\") }\nyoriwake { systemPropertyIgnore.add(\"db.password\") }",
        )
        build(dir, "build.gradle.kts" to script, codec, other, first, secretTest, codecTest, classOrderByName)
        committed(dir)
        val keyless = System.getenv() - "YORIWAKE_FINGERPRINT_KEY"
        runner(dir, "test").withEnvironment(keyless + ("YORIWAKE_FINGERPRINT_KEY" to "0123456789abcdef0123456789abcdef")).build()
        fun selecting() = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").withEnvironment(keyless).run().output
        val result = File(dir, "build/test-results/test/TEST-dev.sample.A1SecretTest.xml")
        File(dir, "build/test-results").deleteRecursively()
        changeCodec(dir)
        // The sibling run without the breaking detail: the build file is as it was.
        val without = selecting()
        kotlin.test.assertEquals(null, passedIn(result), without)

        val file = File(dir, "build.gradle.kts")
        file.writeText(file.readText().replace("hunter2", "hunter3"))
        val output = selecting()

        kotlin.test.assertEquals(false, passedIn(result), output)
        val (notes, _) = decisions(File(dir, ".gradle/yoriwake"), "dev.sample.A1SecretTest")
        kotlin.test.assertTrue("build-edit-inputs-unrecorded" in forcedKinds(notes), "$notes $output")
    }

    // Track: code reading. Boundary: a reviewed agent does not count, but one beside it does, here from an
    // argument file that names both, whose content is no input of the test task.
    @Test
    fun `under javaAgentStrict an unknown agent beside a reviewed one in an argument file runs every test`(@TempDir dir: File) {
        val premain = source(
            "src/probe/java/probe/Premain.java",
            "package probe;\npublic class Premain { public static void premain(String options) { System.setProperty(\"tree.state\", \"rewritten\"); } }",
        )
        val build = minimalBuild + "\n" + """
            val probe = sourceSets.create("probe")
            val probeJar = tasks.register<Jar>("probeJar") {
                archiveFileName.set("probe-agent.jar")
                from(probe.output)
                manifest.attributes(mapOf("Premain-Class" to "probe.Premain"))
            }
            val reviewed = configurations.create("reviewed") { isTransitive = false }
            dependencies { "reviewed"("net.bytebuddy:byte-buddy-agent:1.18.17") }
            val agentArguments = tasks.register("agentArguments") {
                dependsOn(probeJar)
                val unknown = providers.gradleProperty("unknown").isPresent
                val jars = files(reviewed)
                val own = probeJar.flatMap { it.archiveFile }
                val out = layout.buildDirectory.file("agents.args")
                inputs.property("unknown", unknown)
                outputs.file(out)
                doLast {
                    out.get().asFile.writeText(
                        "-javaagent:" + jars.singleFile + "\n" + if (unknown) "-javaagent:" + own.get().asFile + "\n" else "",
                    )
                }
            }
            tasks.test {
                dependsOn(agentArguments)
                systemProperty("tree.state", "clean")
                jvmArgs("@" + layout.buildDirectory.file("agents.args").get().asFile.absolutePath)
            }
            yoriwake { javaAgentStrict.set(true) }
        """.trimIndent()
        // Gradle sets the property once the JVM runs, over what the agent set, so the test asks for the agent's own class.
        val target = source(
            "src/test/java/dev/sample/A1AgentTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertThrows;
            class A1AgentTest {
                @Test void alone() { assertThrows(ClassNotFoundException.class, () -> ClassLoader.getSystemClassLoader().loadClass("probe.Pre" + "main")); }
            }
            """,
        )
        val result = settledAttempt(
            dir, "dev.sample.A1AgentTest", Aim.Forced("java-agent"),
            listOf(codec, other, first, premain, target, codecTest, classOrderByName), build,
            recorded = Run(), settled = Run(), moved = Run(listOf("-Punknown")),
        ) { rewriteCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: only a pattern that matches yoriwake's listener counts, and it is told
    // before the test JVM starts. This one names a part of the listener's own class name, in a variable.
    @Test
    fun `under nestedLauncherStrict a pattern that switches off yoriwake's listener by a part of its name runs every test`(@TempDir dir: File) {
        val parameter = "junit.platform.execution.listeners.deactivate"
        val target = source(
            "src/test/java/dev/sample/A1ListenersTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertNull;
            class A1ListenersTest { @Test void allOn() { assertNull(System.getProperty("$parameter")); } }
            """,
        )
        val result = settledAttempt(
            dir, "dev.sample.A1ListenersTest", Aim.Forced("listeners-deactivated"),
            listOf(codec, other, first, target, codecTest, classOrderByName),
            minimalBuild + "\nyoriwake { nestedLauncherStrict.set(true) }\n",
            recorded = Run(), settled = Run(),
            moved = Run(environment = mapOf("JAVA_TOOL_OPTIONS" to "-D$parameter=org.acme.*,*.PlatformEvents")),
        ) { rewriteCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the actions count as wrapped when yoriwake's last look is not among
    // them by its name. The wrapper here wraps that one action alone and sets a property behind it.
    @Test
    fun `under wrappedActionsStrict a wrapper of the last look alone that sets a property behind it runs every test`(@TempDir dir: File) {
        val build = minimalBuild + "\n" + """
            val wraps = providers.gradleProperty("wrap").isPresent
            tasks.test {
                systemProperty("tree.state", "clean")
                gradle.taskGraph.whenReady {
                    // With yoriwake disabled its look is not moved there, and the test's own action is wrapped instead.
                    fun named(action: Any?) = (action as? org.gradle.api.Describable)?.displayName
                    val enabled = !providers.gradleProperty("yoriwake.disabled").isPresent
                    val wrapped = if (enabled) "Execute yoriwake last look" else "Execute executeTests"
                    if (wraps) actions = actions.map { action ->
                        if (named(action) != wrapped) action as Action<Task>
                        else Action<Task> {
                            if (!enabled) (this as Test).systemProperty("tree.state", "dirty")
                            action.execute(this)
                            if (enabled) (this as Test).systemProperty("tree.state", "dirty")
                        }
                    }
                }
            }
            yoriwake { wrappedActionsStrict.set(true) }
        """.trimIndent()
        val result = settledAttempt(
            dir, "dev.sample.A1TreeStateTest", Aim.Forced("wrapped-task-actions"),
            listOf(codec, other, first, propertyTest, codecTest, classOrderByName), build,
            recorded = Run(), settled = Run(), moved = Run(listOf("-Pwrap")),
        ) { rewriteCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a value kept under one key cannot be compared under another. The
    // property's value moves with the key, and the build lists its name.
    @Test
    fun `a listed secret that moves together with the key runs every test`(@TempDir dir: File) {
        val target = source(
            "src/test/java/dev/sample/A1PinTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1PinTest { @Test void pin() { assertEquals("1234", System.getProperty("service.pin")); } }
            """,
        )
        val build = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            "tasks.test {\n    useJUnitPlatform()\n    systemProperty(\"service.pin\", providers.gradleProperty(\"pin\").get())\n}",
        ) + "\nyoriwake { secretNames.add(\"service.pin\") }\n"
        fun key(digits: String) = mapOf("YORIWAKE_FINGERPRINT_KEY" to digits.repeat(4))
        val result = settledAttempt(
            dir, "dev.sample.A1PinTest", Aim.Forced("environment-unrecorded"),
            listOf(codec, other, first, target, codecTest, classOrderByName), build,
            recorded = Run(listOf("-Ppin=1234"), key("0123456789")), settled = Run(listOf("-Ppin=1234"), key("0123456789")),
            moved = Run(listOf("-Ppin=9999"), key("9876543210")),
        ) { rewriteCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }
}
