package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The host's JaCoCo agent, scoped to the reactor's packages or to the host's own includes. */
class ScopeFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    /** Every package root the demo's modules declare, each kept apart as on Gradle. */
    private val REACTOR = listOf("dev.demo.app.*", "dev.demo.kt.*", "dev.demo.lib.*", "dev.demo.modp.*")

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    /** The options of the JaCoCo agent `prepare-agent` hands [module]'s tests under [property], by name. */
    private fun agentOptions(
        project: File, module: String, vararg arguments: String, property: String = "argLine", version: String = maven,
    ): Map<String, String> {
        // Up to `compile`, from which on Maven resolves one module from another's output.
        val output = FunctionalMaven.run(version, project, "compile", *arguments).succeeded().output
        val goal = output.lines().dropWhile { !Regex("""prepare-agent \([^)]*\) @ $module\b.*""").containsMatchIn(it) }
        val own = goal.take(1) + goal.drop(1).takeWhile { "--- " !in it }
        val line = assertNotNull(own.firstOrNull { "$property set to " in it }, output)
        return line.substringAfter(".jar=").trim('"').split(',').associate { it.substringBefore('=') to it.substringAfter('=') }
    }

    private fun includes(options: Map<String, String>) = options["includes"]?.split(':')

    @ParameterizedTest(name = "Maven {0}")
    @ValueSource(strings = ["3.9.16", "4.0.0-rc-7"])
    fun `with no includes of its own, the agent is scoped to every package the reactor declares`(version: String, @TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)

        val options = agentOptions(project, "lib", version = version)

        assertEquals(REACTOR, includes(options))
        assertEquals("true", options["inclnolocationclasses"])
        assertEquals("sun.reflect.DelegatingClassLoader:jdk.internal.reflect.DelegatingClassLoader", options["exclclassloader"])
    }

    @Test
    fun `the host's own includes are adopted, not replaced`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, "pom.xml").edit {
            it.replace("<id>prepare-agent</id>", "<id>prepare-agent</id>\n            <configuration><includes><include>dev.demo.lib.*</include></includes></configuration>")
        }

        assertEquals(listOf("dev.demo.lib.*"), includes(agentOptions(project, "lib")))
    }

    @Test
    fun `class loaders left out by a property are named with what to do, and by an element left out`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        val both = "sun.reflect.DelegatingClassLoader:jdk.internal.reflect.DelegatingClassLoader"
        fun told(vararg arguments: String) = FunctionalMaven.run(maven, project, "validate", "-pl", "lib", *arguments).succeeded().output
            .lines().filter { "jacoco.exclClassLoaders" in it }

        val line = told("-Djacoco.exclClassLoaders=com.acme.Loader:sun.reflect.DelegatingClassLoader").single()
        assertContains(line, "[yoriwake] lib: jacoco.exclClassLoaders (com.acme.Loader) has no effect as a property")
        assertContains(line, "set <exclClassLoaders> in the <configuration> of its execution prepare-agent")
        assertEquals(both, agentOptions(project, "lib", "-Djacoco.exclClassLoaders=com.acme.Loader")["exclclassloader"])
        assertEquals(emptyList(), told())
        assertEquals(emptyList(), told("-Djacoco.exclClassLoaders=$both"))

        File(project, "pom.xml").edit { it.replaceFirst("<properties>", "<properties>\n    <jacoco.exclClassLoaders>com.acme.Loader</jacoco.exclClassLoaders>") }
        assertEquals(1, told().size)
        File(project, "pom.xml").edit {
            it.replace("<id>prepare-agent</id>", "<id>prepare-agent</id>\n            <configuration><exclClassLoaders>\${jacoco.exclClassLoaders}</exclClassLoaders></configuration>")
        }
        assertEquals(emptyList(), told())
        assertEquals("com.acme.Loader:$both", agentOptions(project, "lib")["exclclassloader"])
    }

    @Test
    fun `a declined Failsafe keeps the agent its host configured beside Surefire's in one execution`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, "pom.xml").edit { it.replaceFirst("<goal>prepare-agent</goal>", "<goal>prepare-agent</goal><goal>prepare-agent-integration</goal>") }
        fun agents(failsafe: String): Pair<String, String> {
            val lib = File(project, "lib/pom.xml")
            val before = lib.readText()
            lib.edit {
                it.replace(
                    "<artifactId>lib</artifactId>",
                    "<artifactId>lib</artifactId><build><plugins><plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.5.6</version>" +
                        "<configuration>$failsafe</configuration><executions><execution><goals><goal>integration-test</goal></goals></execution></executions>" +
                        "</plugin></plugins></build>",
                )
            }
            val output = FunctionalMaven.run(maven, project, "pre-integration-test", "-pl", "lib", "-Dmaven.test.skip.exec").succeeded().output
            lib.writeText(before)
            assertEquals(failsafe.isNotEmpty(), "failsafe:integration-test (default) declined" in output, output)
            val set = output.lines().filter { "argLine set to " in it }
            assertEquals(2, set.size, output)
            return set[0] to set[1]
        }

        val (surefire, declined) = agents("<forkCount>0</forkCount>")
        assertContains(surefire, "includes=dev.demo.app.*")
        assertFalse("includes=" in declined, declined)
        val (_, recorded) = agents("")
        assertContains(recorded, "includes=dev.demo.app.*")
    }

    @Test
    fun `an agent under its own property name is scoped too`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, "pom.xml").edit {
            it.replace("<id>prepare-agent</id>", "<id>prepare-agent</id>\n            <configuration><propertyName>coverageAgent</propertyName></configuration>")
                .replace(
                    "<artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version>",
                    "<artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version><configuration><argLine>@{coverageAgent}</argLine></configuration>",
                )
        }

        assertEquals(REACTOR, includes(agentOptions(project, "lib", property = "coverageAgent")))
    }

    @Test
    fun `a source file that cannot be read widens the scope to everything`(@TempDir dir: File) {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "file permissions do not deny a read there")
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        val unreadable = File(project, "lib/src/main/java/dev/demo/lib/Counter.java")
        Files.setPosixFilePermissions(unreadable.toPath(), PosixFilePermissions.fromString("---------"))
        try {
            assumeFalse(unreadable.canRead(), "this user reads any file")

            assertEquals(listOf("*"), includes(agentOptions(project, "lib", "-pl", "lib", "-Dmaven.main.skip")))
        } finally {
            Files.setPosixFilePermissions(unreadable.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        }
    }

    @Test
    fun `a build of one module derives the scope of the whole reactor`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)

        assertEquals(REACTOR, includes(agentOptions(project, "lib", "-pl", "lib")))
    }

    private fun git(project: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    /** The demo, [edit] applied and committed. */
    private fun committed(dir: File, edit: (File) -> Unit = {}): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        edit(project)
        File(project, ".gitignore").writeText("target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
    }

    /** The demo, [edit] applied, committed and captured. */
    private fun captured(dir: File, edit: (File) -> Unit = {}): File =
        committed(dir, edit).also { FunctionalMaven.run(maven, it, "verify").succeeded() }

    /** The map of `lib`'s Surefire `default-test` execution. */
    private fun libMap(project: File): File? = File(project, ".yoriwake/yoriwake").listFiles().orEmpty()
        .singleOrNull { it.name.startsWith("dev.demo-lib-maven-surefire-plugin-default-test-") }

    /** The scope `lib`'s Surefire map records, one line per pattern. */
    private fun libScope(project: File): List<String> = File(assertNotNull(libMap(project)), "effective-scope").readLines()

    /** JaCoCo's agent jar of [version], where the builds resolved it. */
    private fun agentJar(version: String): File =
        FunctionalMaven.resolved("org/jacoco/org.jacoco.agent/$version/org.jacoco.agent-$version-runtime.jar")

    /** `lib`'s POM, its Surefire configured with [surefire] and [dependencies] declared. */
    private fun configureLib(project: File, surefire: String, dependencies: String = "") = File(project, "lib/pom.xml").edit {
        it.replace(
            "<artifactId>lib</artifactId>",
            "<artifactId>lib</artifactId>$dependencies<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                "<configuration>$surefire</configuration></plugin></plugins></build>",
        )
    }

    /** [agent] as the `java` launcher of the fork reads it, from the execution's environment. */
    private fun launcherOptions(agent: String) = "<environmentVariables><JDK_JAVA_OPTIONS>$agent</JDK_JAVA_OPTIONS></environmentVariables>"

    @Test
    fun `a capture records the scope its JaCoCo agent was given`(@TempDir dir: File) {
        val project = captured(dir)

        assertEquals(listOf("yoriwake-effective-scope 1") + REACTOR.map { "include\t$it" }, libScope(project))

        // A class the map has never seen: the absence rule now has a scope to ask.
        File(project, "lib/src/main/java/dev/demo/lib/Extra.java").writeText("package dev.demo.lib;\npublic class Extra {}\n")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a new class")
        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output
        assertFalse("the map does not record the scope" in output, output)
    }

    @Test
    fun `the host's excludes are in the recorded scope`(@TempDir dir: File) {
        val project = captured(dir) {
            File(it, "pom.xml").edit { pom ->
                pom.replace("<id>prepare-agent</id>", "<id>prepare-agent</id>\n            <configuration><excludes><exclude>dev.demo.lib.Counter</exclude></excludes></configuration>")
            }
        }

        assertTrue("exclude\tdev.demo.lib.Counter" in libScope(project), libScope(project).toString())
    }

    @Test
    fun `a JaCoCo agent handed over only in JDK_JAVA_OPTIONS captures and records its scope`(@TempDir dir: File) {
        // The argLine drops the agent prepare-agent built, so the launcher's variable is the only way in.
        val agent = "-javaagent:${agentJar("0.8.12").invariantSeparatorsPath}=destfile=target/launcher.exec,includes=dev.demo.*"
        val project = committed(dir) { configureLib(it, "<argLine>-Xmx256m</argLine>" + launcherOptions(agent)) }

        val captured = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertFalse("lib surefire:test (default-test) declined" in captured, captured)
        assertContains(captured, "[yoriwake] lib surefire:test (default-test) map updated: ")
        assertEquals(listOf("yoriwake-effective-scope 1", "include\tdev.demo.*"), libScope(project))

        // A class the map has never seen is judged against the scope that agent was given.
        File(project, "lib/src/main/java/dev/demo/lib/Extra.java").writeText("package dev.demo.lib;\npublic class Extra {}\n")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a new class")
        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output
        assertFalse("the map does not record the scope" in output, output)
    }

    @Test
    fun `a JaCoCo agent JDK_JAVA_OPTIONS names by a property captures and records its scope`(@TempDir dir: File) {
        // prepare-agent's property, read by the launcher's variable instead of the argLine.
        val project = committed(dir) { configureLib(it, "<argLine>-Xmx256m</argLine>" + launcherOptions("\${argLine}")) }

        val captured = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertFalse("lib surefire:test (default-test) declined" in captured, captured)
        assertContains(captured, "[yoriwake] lib surefire:test (default-test) map updated: ")
        assertEquals(listOf("yoriwake-effective-scope 1") + REACTOR.map { "include\t$it" }, libScope(project))
    }

    @Test
    fun `a second JaCoCo agent of another version in JDK_JAVA_OPTIONS fails the test JVM and dates no map`(@TempDir dir: File) {
        val second = agentJar("0.8.13")
        val project = committed(dir) {
            configureLib(
                it,
                launcherOptions("-javaagent:${second.invariantSeparatorsPath}=destfile=target/second.exec,includes=dev.demo.app.*"),
                // A dependency of the module, so that this build brings the jar into the local repository.
                "<dependencies><dependency><groupId>org.jacoco</groupId><artifactId>org.jacoco.agent</artifactId>" +
                    "<version>0.8.13</version><classifier>runtime</classifier><scope>test</scope></dependency></dependencies>",
            )
        }

        val result = FunctionalMaven.run(maven, project, "verify", "-pl", "lib")

        assertNotEquals(0, result.exitCode, result.output)
        assertTrue(second.isFile, "the second agent's jar is not in the local repository")
        assertFalse("map updated" in result.output, result.output)
        assertFalse(libMap(project)?.let { File(it, "capture-commit").exists() } == true, "the map was dated")
    }

    @Test
    fun `a JaCoCo agent only in Maven's own JDK_JAVA_OPTIONS captures and records its scope`(@TempDir dir: File) {
        // Without the variable the agent is missing; with it in Maven's environment, the fork inherits it.
        val project = committed(dir) { configureLib(it, "<argLine>-Xmx256m</argLine>") }
        val declined = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output
        assertContains(declined, "[yoriwake] lib surefire:test (default-test) declined, no-jacoco-plugin")
        // Resolved by that build: Maven's own launcher reads the variable too, before it resolves anything.
        val agent = "-javaagent:${agentJar("0.8.12").invariantSeparatorsPath}=destfile=target/launcher.exec,includes=dev.demo.*"

        val captured = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", environment = mapOf("JDK_JAVA_OPTIONS" to agent))
            .succeeded().output

        assertFalse("lib surefire:test (default-test) declined" in captured, captured)
        assertContains(captured, "[yoriwake] lib surefire:test (default-test) map updated: ")
        assertEquals(listOf("yoriwake-effective-scope 1", "include\tdev.demo.*"), libScope(project))
    }

    @Test
    fun `a JaCoCo agent handed to Failsafe only in JDK_JAVA_OPTIONS captures and records its scope`(@TempDir dir: File) {
        val agent = "-javaagent:${agentJar("0.8.12").invariantSeparatorsPath}=destfile=target/launcher-it.exec,includes=dev.demo.*"
        val project = committed(dir) {
            File(it, "lib/pom.xml").edit { pom ->
                pom.replace(
                    "<artifactId>lib</artifactId>",
                    "<artifactId>lib</artifactId><build><plugins><plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.5.6</version>" +
                        "<configuration><argLine>-Xmx256m</argLine>${launcherOptions(agent)}</configuration>" +
                        "<executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions>" +
                        "</plugin></plugins></build>",
                )
            }
            File(it, "lib/src/test/java/dev/demo/lib/GreeterIT.java").writeText(
                File(it, "lib/src/test/java/dev/demo/lib/GreeterTest.java").readText().replace("class GreeterTest", "class GreeterIT")
            )
        }

        val captured = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertFalse("lib failsafe:integration-test (default) declined" in captured, captured)
        assertContains(captured, "[yoriwake] lib failsafe:integration-test (default) map updated: ")
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty()
            .single { it.name.startsWith("dev.demo-lib-maven-failsafe-plugin-default-") }
        assertEquals(listOf("yoriwake-effective-scope 1", "include\tdev.demo.*"), File(map, "effective-scope").readLines())
    }

    @Test
    fun `a JaCoCo agent whose destfile is quoted around a space records the options after it`(@TempDir dir: File) {
        // Surefire, like the java launcher, keeps a quoted run inside an argument in that argument.
        val agent = "-javaagent:${agentJar("0.8.12").invariantSeparatorsPath}=destfile=\"target/with space.exec\",includes=dev.demo.lib.*"
        val project = committed(dir) { configureLib(it, "<argLine>$agent</argLine>") }

        val captured = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertContains(captured, "[yoriwake] lib surefire:test (default-test) map updated: ")
        assertTrue(File(project, "lib/target/with space.exec").isFile, captured)
        assertEquals(listOf("yoriwake-effective-scope 1", "include\tdev.demo.lib.*"), libScope(project))
    }

    private fun idle(project: File, more: String = "") = File(project, "lib/src/main/java/dev/other/core/Idle.java").apply { parentFile.mkdirs() }
        .writeText("package dev.other.core;\npublic class Idle { public int one() { return 1; } $more }\n")

    /**
     * The demo under [includes], with tests of `lib` that read a class of `dev.other.core` as a
     * resource and in its listed directory, as an architecture test does, and load it nowhere.
     */
    private fun readsAClassItNeverLoads(dir: File, vararg includes: String): File = committed(dir) { project ->
        File(project, "pom.xml").edit {
            it.replace(
                "<id>prepare-agent</id>",
                "<id>prepare-agent</id>\n<configuration><includes>${includes.joinToString("") { i -> "<include>$i</include>" }}</includes></configuration>",
            )
        }
        idle(project)
        fun test(name: String, reads: String) = File(project, "lib/src/test/java/dev/demo/lib/$name.java").writeText(
            """
            package dev.demo.lib;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class $name {
                @Test void nothingAdded() throws Exception { $reads }
                private static void check(java.io.InputStream in) throws Exception {
                    try { assertFalse(new String(in.readAllBytes(), "ISO-8859-1").contains("added")); } finally { in.close(); }
                }
            }
            """.trimIndent(),
        )
        test("ReadsResourceTest", """check(getClass().getResourceAsStream("/dev/other/core/Idle.class"));""")
        test(
            "ReadsDirectoryTest",
            """for (java.io.File f : new java.io.File(getClass().getResource("/dev/other/core").toURI()).listFiles()) check(new java.io.FileInputStream(f));""",
        )
    }

    private fun ranInLib(project: File): Set<String> = File(project, "lib/target/surefire-reports").listFiles().orEmpty()
        .filter { it.name.startsWith("TEST-") && "<testcase" in it.readText() }
        .map { it.name.removeSurrounding("TEST-", ".xml").substringAfterLast('.') }.toSet()

    private fun selectingLib(project: File): String {
        File(project, "lib/target/surefire-reports").deleteRecursively()
        return FunctionalMaven.run(maven, project, "test", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD").output
    }

    @Test
    fun `a class only a Maven include with an inner wildcard matches selects the tests that read it`(@TempDir dir: File) {
        for ((name, wide) in listOf("inner" to "*.core.*", "all" to "*")) {
            val project = readsAClassItNeverLoads(File(dir, name).apply { mkdirs() }, "dev.demo.lib.*", wide)
            FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded()
            idle(project, "public int added() { return 2; }")

            val output = selectingLib(project)

            // By its record: a map that lacked it would be refused, and every test would run.
            assertFalse("did not keep every class" in output || "running everything" in output, output)
            assertTrue(ranInLib(project).containsAll(listOf("ReadsResourceTest", "ReadsDirectoryTest")), "$wide ran ${ranInLib(project)}\n$output")
        }
    }

    @Test
    fun `a Maven map an earlier release recorded under an inner wildcard runs everything once and is recorded again`(@TempDir dir: File) {
        val project = readsAClassItNeverLoads(dir, "dev.demo.lib.*", "*.core.*")
        FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded()
        val all = ranInLib(project)
        val scope = File(assertNotNull(libMap(project)), "scope")
        assertFalse(scope.exists(), "the map keeps only the classes of ${scope.takeIf(File::isFile)?.readText()}")
        // What 0.10.0 left beside the same scope: the includes cut to prefixes.
        scope.writeText("dev.demo.lib\n*.core\n")

        val refused = selectingLib(project)

        assertContains(refused, "did not keep every class JaCoCo's include `*.core.*` matches")
        assertEquals(all, ranInLib(project), refused)
        assertFalse(scope.exists(), "the refused run did not record the map again\n$refused")
        val next = selectingLib(project)
        assertFalse("did not keep every class" in next, next)
    }

    @Test
    fun `a test is left out under Maven includes written with slashes`(@TempDir dir: File) {
        val project = committed(dir) {
            File(it, "pom.xml").edit { pom ->
                pom.replace(
                    "<id>prepare-agent</id>",
                    "<id>prepare-agent</id>\n<configuration><includes><include>dev/demo/lib/**</include></includes></configuration>",
                )
            }
            // By name, so that CounterTest ends before GreeterTest loads the class the edit is in.
            configureLib(it, "<runOrder>alphabetical</runOrder>")
        }
        FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded()
        assertEquals(setOf("CounterTest", "GreeterTest"), ranInLib(project))
        assertEquals(listOf("yoriwake-effective-scope 1", "include\tdev/demo/lib/**"), libScope(project))
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \" + name", "\"Hello, \".concat(name)") }

        val output = selectingLib(project)

        assertEquals(setOf("GreeterTest"), ranInLib(project), output)
    }
}
