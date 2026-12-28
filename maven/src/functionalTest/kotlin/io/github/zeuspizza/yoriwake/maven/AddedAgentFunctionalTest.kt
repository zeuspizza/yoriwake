package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A module with no JaCoCo of its own records through an agent yoriwake adds; one with any form of it
 * is left as its POM has it, and no build runs with JaCoCo that gets nothing for it.
 */
class AddedAgentFunctionalTest : SelectionFunctionalFixture() {

    private val hostJacoco = Regex("""\s*<plugin>\s*<groupId>org.jacoco</groupId>.*?</plugin>""", RegexOption.DOT_MATCHES_ALL)

    /** The demo without JaCoCo, [edit]ed and committed; `lib`'s `CounterTest` writes the arguments its JVM started with to a file. */
    private fun withoutJacoco(dir: File, edit: (File) -> Unit = {}): File = committed(dir).also { project ->
        File(project, "pom.xml").edit { it.replace(hostJacoco, "") }
        File(project, "lib/src/test/java/dev/demo/lib/CounterTest.java").edit {
            it.replace(
                "void doubles() {",
                "void doubles() throws Exception {\n        java.nio.file.Files.writeString(java.nio.file.Path.of(\"target\", getClass().getSimpleName()), " +
                    "java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().toString());",
            )
        }
        edit(project)
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "no JaCoCo")
    }

    private fun run(project: File, vararg arguments: String, version: String = maven): String =
        FunctionalMaven.run(version, project, *arguments).succeeded().output

    private fun libMap(project: File): File = File(project, ".yoriwake/yoriwake").listFiles().orEmpty()
        .single { it.name.startsWith("dev.demo-lib-maven-surefire-plugin-default-test-") }

    /** How many JaCoCo agents the JVM of `lib`'s [test] started with. */
    private fun jacocoAgents(project: File, test: String = "CounterTest"): Int {
        val started = File(project, "lib/target/$test")
        return Regex("-javaagent:[^,]*org\\.jacoco\\.agent").findAll(started.readText()).count().also { started.delete() }
    }

    /** That a change to `lib`'s `Counter` ran its test, and not `app`'s, which reaches none of it. */
    private fun assertNarrowed(output: String) {
        assertContains(output, "[yoriwake] lib surefire:test (default-test) of 2 tests discovered: reaches-change=1")
        assertContains(output, "[yoriwake] app surefire:test (default-test) of 1 tests discovered: skipped=1")
    }

    private fun declined(output: String, token: String = "no-jacoco-plugin") =
        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, $token")

    private val surefire = "maven-surefire-plugin"

    private fun configure(project: File, plugin: String, body: String) =
        intoPom(project, "lib", "<build><plugins><plugin><artifactId>$plugin</artifactId>$body</plugin></plugins></build>")

    private fun dependency(group: String, artifact: String, version: String) =
        "<dependency><groupId>$group</groupId><artifactId>$artifact</artifactId><version>$version</version><scope>test</scope></dependency>"

    private fun manageJacoco(project: File, version: String) = File(project, "pom.xml").edit {
        it.replace(
            "<pluginManagement>\n      <plugins>",
            "<pluginManagement>\n      <plugins>\n        <plugin><groupId>org.jacoco</groupId><artifactId>jacoco-maven-plugin</artifactId>" +
                "<version>$version</version></plugin>",
        )
    }

    @Test
    fun `a build without JaCoCo records through the agent yoriwake adds, and then selects`(@TempDir dir: File) {
        val project = withoutJacoco(dir)

        val captured = run(project, "verify")

        assertContains(captured, "[yoriwake] no JaCoCo in lib, app, kotlin, modp: yoriwake adds JaCoCo 0.8.15's agent")
        assertFalse(" declined, " in captured, captured)
        assertFalse("JaCoCo's agent writes no file" in captured, captured)
        assertContains(captured, "[yoriwake] lib surefire:test (default-test) map updated: ")
        assertContains(File(libMap(project), "jacoco-version").readText(), "0.8.15")
        assertEquals(1, jacocoAgents(project))
        assertEquals(emptyList(), project.walkTopDown().filter { it.name == "jacoco.exec" }.toList(), "the build got a file it did not have")

        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "an edit")
        val selected = run(project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
        assertNarrowed(selected)
        assertEquals(0, jacocoAgents(project), "a run that records nothing was instrumented")
    }

    @Test
    fun `the oldest Maven and Maven 4 take the added agent too`(@TempDir dir: File) {
        for (version in listOf(FunctionalMaven.MATRIX.first(), FunctionalMaven.PRE_RELEASE)) {
            val project = withoutJacoco(File(dir, version).apply { mkdirs() })

            val output = run(project, "verify", "-pl", "lib", version = version)

            assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
        }
    }

    @Test
    fun `a module that declares JaCoCo for its report alone is declined as before`(@TempDir dir: File) {
        val project = withoutJacoco(dir) {
            intoPom(
                it, "lib",
                "<build><plugins><plugin><groupId>org.jacoco</groupId><artifactId>jacoco-maven-plugin</artifactId><version>0.8.12</version>" +
                    "<executions><execution><goals><goal>report</goal></goals></execution></executions></plugin></plugins></build>",
            )
        }

        val output = run(project, "verify", "-pl", "lib")

        declined(output)
        assertFalse("yoriwake adds JaCoCo" in output, output)
        assertEquals(0, jacocoAgents(project))
    }

    @Test
    fun `a JaCoCo agent the build brings any other way gets no second one`(@TempDir dir: File) {
        // Resolves the agent the second case names, and is itself the first: the goal typed on the command line.
        val typed = withoutJacoco(File(dir, "typed").apply { mkdirs() })
        val output = run(typed, "org.jacoco:jacoco-maven-plugin:0.8.12:prepare-agent", "verify", "-pl", "lib")
        declined(output)
        assertEquals(1, jacocoAgents(typed))
        assertTrue(File(typed, "lib/target/jacoco.exec").isFile, "the build's own agent no longer writes its file")

        val jar = FunctionalMaven.resolved("org/jacoco/org.jacoco.agent/0.8.12/org.jacoco.agent-0.8.12-runtime.jar").invariantSeparatorsPath
        val agent = "-javaagent:$jar=destfile=target/own.exec"
        val named = withoutJacoco(File(dir, "named").apply { mkdirs() }) {
            // The property Surefire takes without an `<argLine>`, and the one an added agent would come in too.
            intoPom(it, "lib", "<properties><argLine>$agent</argLine></properties>")
        }
        declined(run(named, "verify", "-pl", "lib"))
        assertEquals(1, jacocoAgents(named))

        // Empty here, and filled by whatever sets it: its name says whose it is.
        val property = withoutJacoco(File(dir, "property").apply { mkdirs() }) {
            configure(it, surefire, "<configuration><argLine>@{jacocoArgLine}</argLine></configuration>")
            intoPom(it, "lib", "<properties><jacocoArgLine></jacocoArgLine></properties>")
        }
        declined(run(property, "verify", "-pl", "lib"), "no-jacoco-plugin: lib has no jacoco-maven-plugin prepare-agent execution")
        assertEquals(0, jacocoAgents(property))

        val launcher = withoutJacoco(File(dir, "launcher").apply { mkdirs() }) {
            configure(it, surefire, "<configuration><environmentVariables><JDK_JAVA_OPTIONS>$agent</JDK_JAVA_OPTIONS></environmentVariables></configuration>")
        }
        declined(run(launcher, "verify", "-pl", "lib"))
        assertEquals(1, jacocoAgents(launcher))
    }

    @Test
    fun `a module that depends on JaCoCo's runtime gets no agent beside it`(@TempDir dir: File) {
        val project = withoutJacoco(dir) {
            intoPom(it, "lib", "<dependencies>${dependency("org.jacoco", "org.jacoco.core", "0.8.12")}</dependencies>")
        }

        declined(run(project, "verify", "-pl", "lib"))

        assertEquals(0, jacocoAgents(project))
    }

    @Test
    fun `Failsafe records through the added agent, also where Surefire's tests are not recorded`(@TempDir dir: File) {
        val project = withoutJacoco(dir) {
            // Runs concurrently, which declines Surefire's execution as it starts; Failsafe's stays sequential.
            configure(
                it, surefire,
                // With no `argLine` property in the POM, which the JVM would be handed as it is written once the agent is out of it.
                "<configuration><argLine>@{argLine}</argLine><properties><configurationParameters>junit.jupiter.execution.parallel.enabled=true</configurationParameters>" +
                    "</properties></configuration></plugin><plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.5.6</version>" +
                    "<executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions>",
            )
            val tests = File(it, "lib/src/test/java/dev/demo/lib")
            File(tests, "CounterIT.java").writeText(File(tests, "CounterTest.java").readText().replace("class CounterTest", "class CounterIT"))
        }

        val output = run(project, "verify", "-pl", "lib")

        declined(output, "in-jvm-parallelism")
        assertEquals(0, jacocoAgents(project), "an execution that records nothing ran with the added agent")
        assertContains(output, "[yoriwake] lib failsafe:integration-test (default) map updated: ")
        assertEquals(1, jacocoAgents(project, "CounterIT"))
    }

    @Test
    fun `TestNG tests off the JUnit Platform run without the added agent`(@TempDir dir: File) {
        val project = withoutJacoco(dir) {
            File(it, "pom.xml").edit { pom ->
                pom.replace(
                    Regex("""</dependencyManagement>\s*<dependencies>.*?</dependencies>""", RegexOption.DOT_MATCHES_ALL),
                    "</dependencyManagement>\n  <dependencies>${dependency("org.testng", "testng", "7.10.2")}</dependencies>",
                )
            }
            File(it, "lib/src/test/java/dev/demo/lib").listFiles().orEmpty().forEach { test ->
                test.edit { text ->
                    text.replace("org.junit.jupiter.api.Assertions.", "org.testng.Assert.").replace("org.junit.jupiter.api.Test", "org.testng.annotations.Test")
                        .replace("\nclass ", "\npublic class ").replace("    void ", "    public void ")
                }
            }
        }

        val output = run(project, "verify", "-pl", "lib")

        declined(output, "surefire-legacy-provider: Surefire runs its TestNG tests outside the JUnit Platform")
        assertEquals(0, jacocoAgents(project))
    }

    @Test
    fun `a managed version is the one added, and one too old for the module's Java is not`(@TempDir dir: File) {
        // 0.8.2's agent ends a JVM of this suite's Java before its first test, whatever the classes were compiled for.
        val project = withoutJacoco(dir) { manageJacoco(it, "0.8.2") }
        declined(run(project, "verify", "-pl", "lib"), "no-jacoco-plugin: JaCoCo 0.8.2, which the POM of lib manages, does not start")
        assertEquals(0, jacocoAgents(project))
        File(project, "pom.xml").edit { it.replace("<version>0.8.2</version>", "<version>0.8.13</version>") }
        assertContains(run(project, "verify", "-pl", "lib"), "yoriwake adds JaCoCo 0.8.13's agent")
        assertContains(File(libMap(project), "jacoco-version").readText(), "0.8.13")

        File(project, "pom.xml").edit { it.replace("<version>0.8.13</version>", "<version>0.8.5</version>") }
        val old = run(project, "verify", "-pl", "lib")

        declined(old, "no-jacoco-plugin: lib is compiled for Java 17, and JaCoCo 0.8.5, which yoriwake would add")
        assertEquals(0, jacocoAgents(project))
    }

    @Test
    fun `what the POM manages of JaCoCo's configuration holds for the added agent`(@TempDir dir: File) {
        fun managing(name: String, configuration: String) = withoutJacoco(File(dir, name).apply { mkdirs() }) {
            manageJacoco(it, "0.8.15")
            File(it, "pom.xml").edit { pom -> pom.replace("<version>0.8.15</version></plugin>", "<version>0.8.15</version><configuration>$configuration</configuration></plugin>") }
        }
        val excluding = managing("excluding", "<excludes><exclude>dev.demo.lib.Greeter</exclude></excludes>")
        run(excluding, "verify", "-pl", "lib", "-Djacoco.exclClassLoaders=com.acme.Loader")
        assertContains(File(excluding, "lib/target/CounterTest").readText(), "exclclassloader=com.acme.Loader:sun.reflect")
        assertContains(File(libMap(excluding), "effective-scope").readText(), "exclude\tdev.demo.lib.Greeter")

        val skipping = managing("skipping", "<skip>true</skip>")
        declined(run(skipping, "verify", "-pl", "lib"), "jacoco-disabled")
        assertEquals(0, jacocoAgents(skipping))

        // Surefire reads `argLine`, and this agent comes in another property.
        val renamed = managing("renamed", "<propertyName>coverage</propertyName>")
        val output = run(renamed, "verify", "-pl", "lib")
        declined(output, "no-jacoco-plugin: the <argLine> of lib leaves out")
        assertContains(output, "Start this module's <argLine> with @{coverage}")
    }

    @Test
    fun `an argLine property with quotes reaches the test JVM as the POM writes it`(@TempDir dir: File) {
        val project = withoutJacoco(dir) { intoPom(it, "lib", "<properties><argLine>-Dquoted=\"a b\" -Xmx256m</argLine></properties>") }
        fun assertStarted(agents: Int) {
            assertContains(File(project, "lib/target/CounterTest").readText(), "-Dquoted=a b, -Xmx256m")
            assertEquals(agents, jacocoAgents(project))
        }

        run(project, "verify", "-pl", "lib")
        assertStarted(agents = 1)
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        assertContains(run(project, "verify", "-pl", "lib", "-Dyoriwake.select"), "reaches-change=1")
        assertStarted(agents = 0)
    }

    @Test
    fun `a module with nothing to record is given no agent`(@TempDir dir: File) {
        val project = withoutJacoco(dir) {
            File(it, "pom.xml").edit { pom ->
                pom.replace(
                    "<artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version>",
                    "<artifactId>maven-surefire-plugin</artifactId><version>2.22.2</version>",
                )
            }
        }

        val output = run(project, "verify", "-pl", "lib")

        declined(output, "surefire-version: maven-surefire-plugin 2.22.2 is older than 3.0.0")
        assertFalse("yoriwake adds JaCoCo" in output, output)
        assertEquals(0, jacocoAgents(project))
    }

    @Test
    fun `a build's own agent stays in a run that narrows`(@TempDir dir: File) {
        val project = captured(dir)
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        File(project, "lib/target/jacoco.exec").delete()

        assertNarrowed(run(project, "verify", "-Dyoriwake.select"))

        assertTrue(File(project, "lib/target/jacoco.exec").isFile, "the build's JaCoCo wrote no file")
    }

    @Test
    fun `a build whose coverage profile brings JaCoCo shares its map with the one without`(@TempDir dir: File) {
        val project = withoutJacoco(dir) {
            val plugin = hostJacoco.find(File(FunctionalMaven.demo, "pom.xml").readText())!!.value
            File(it, "pom.xml").edit { pom ->
                pom.replace("</project>", "<profiles><profile><id>coverage</id><build><plugins>$plugin</plugins></build></profile></profiles></project>")
            }
        }
        run(project, "verify")
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }

        for (profile in listOf(emptyArray(), arrayOf("-Pcoverage"))) {
            assertNarrowed(run(project, "verify", "-Dyoriwake.select", *profile))
        }
    }

    @Test
    fun `a JaCoCo that cannot be resolved declines the module and fails no build, and the audit says what to do`(@TempDir dir: File) {
        val project = withoutJacoco(dir) { manageJacoco(it, "0.8.99") }

        val output = run(project, "verify", "yoriwake:audit", "-pl", "lib")

        declined(output, "no-jacoco-plugin: lib has no JaCoCo, and yoriwake could not add org.jacoco:jacoco-maven-plugin:0.8.99: ")
        assertContains(output, "Tests run: 2, Failures: 0")
        val audit = output.substringAfter("[yoriwake] lib surefire:test (default-test): ")
        assertContains(audit, "Make that plugin resolvable")
        assertFalse("take JaCoCo out of the module" in audit, audit)
    }

    @Test
    fun `a module that skips JaCoCo, or shares its agent with a declined execution, gets none`(@TempDir dir: File) {
        val skipping = withoutJacoco(File(dir, "skipping").apply { mkdirs() }) {
            intoPom(it, "lib", "<properties><jacoco.skip>true</jacoco.skip></properties>")
        }
        declined(run(skipping, "verify", "-pl", "lib"), "jacoco-disabled: JaCoCo is skipped")
        assertEquals(0, jacocoAgents(skipping))

        val shared = withoutJacoco(File(dir, "shared").apply { mkdirs() }) {
            configure(
                it, "maven-failsafe-plugin",
                "<version>2.22.2</version><executions><execution><goals><goal>integration-test</goal></goals></execution></executions>",
            )
        }
        declined(run(shared, "verify", "-pl", "lib"), "surefire-version: the JaCoCo agent yoriwake would add also reaches lib failsafe:integration-test")
        assertEquals(0, jacocoAgents(shared))
    }

    @Test
    fun `a build that runs no test is told nothing and resolves no JaCoCo`(@TempDir dir: File) {
        // A version nobody has: asking for it would show.
        val project = withoutJacoco(dir) { manageJacoco(it, "0.8.99") }

        for (goals in listOf(arrayOf("test-compile"), arrayOf("package", "-DskipTests"))) {
            val output = run(project, *goals)

            assertFalse("jacoco" in output.lowercase(), output)
        }
    }

    @Test
    fun `an argLine that drops the added agent is told how to keep it`(@TempDir dir: File) {
        val project = withoutJacoco(dir) { configure(it, surefire, "<configuration><argLine>-Xmx256m</argLine></configuration>") }

        val output = run(project, "verify", "-pl", "lib")
        declined(output, "no-jacoco-plugin: the <argLine> of lib leaves out the JaCoCo agent yoriwake would add")
        assertFalse("yoriwake adds JaCoCo" in output, output)
        assertContains(output, "which keeps the agent yoriwake adds, and give the POM an empty <argLine></argLine> property")

        File(project, "lib/pom.xml").edit { it.replace("<argLine>-Xmx256m", "<argLine>@{argLine} -Xmx256m") }
        intoPom(project, "lib", "<properties><argLine></argLine></properties>")
        assertContains(run(project, "verify", "-pl", "lib"), "[yoriwake] lib surefire:test (default-test) map updated: ")
        run(project, "verify", "-pl", "lib", "-Dyoriwake.enabled=false")
        assertEquals(0, jacocoAgents(project))
    }

    @Test
    fun `doctor and explain answer for the build that gets the agent`(@TempDir dir: File) {
        val project = withoutJacoco(dir)
        run(project, "verify")

        for (phase in listOf("package", "compile")) {
            val output = run(project, phase, "-DskipTests", "yoriwake:doctor", "yoriwake:explain", "-pl", "lib")

            assertContains(output, "yoriwake adds JaCoCo 0.8.15's agent")
            assertFalse("no-jacoco-plugin" in output, output)
        }
    }

    @Test
    fun `a map recorded with the POM's own JaCoCo is kept when the POM drops it`(@TempDir dir: File) {
        val project = committed(dir)
        run(project, "verify")
        val recorded = File(libMap(project), "capture-commit").readText()
        File(project, "pom.xml").edit { it.replace(hostJacoco, "") }
        git(project, "commit", "-q", "-am", "no JaCoCo of its own")

        val output = run(project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1", "-pl", "lib")

        // The edit changes what ran before the tests, so it runs them all, once.
        assertContains(output, "Tests run: 2, Failures: 0")
        assertFalse("discard" in output, output)
        assertEquals(recorded, File(libMap(project), "capture-commit").readText())
        assertContains(run(project, "verify", "-pl", "lib"), "[yoriwake] lib surefire:test (default-test) map updated: ")
    }

    /** A JDK that runs this one's tools and says it is [version], or nothing of it. */
    private fun jdk(dir: File, version: String?): File = File(dir, "jdk-$version").also { home ->
        File(home, "bin").mkdirs()
        for (tool in listOf("java", "javac")) File(home, "bin/$tool").apply {
            writeText("#!/bin/sh\nexec '${System.getProperty("java.home")}/bin/$tool' \"$@\"\n")
            setExecutable(true)
        }
        if (version != null) File(home, "release").writeText("IMPLEMENTOR=\"x\"\nJAVA_VERSION=\"$version\"\n")
    }

    /**
     * yoriwake's agent starts on Java 11 and newer: a test JVM below it would end before its first
     * test, in a build that passed before the plugin came.
     */
    @Test
    fun `tests on a Java older than the agent's run without any agent`(@TempDir dir: File) {
        val toolchains = File(dir, "toolchains.xml").apply {
            writeText(
                "<toolchains>" + listOf("1.8" to jdk(dir, "1.8.0_402"), "17" to jdk(dir, "17.0.9")).joinToString("") { (version, home) ->
                    "<toolchain><type>jdk</type><provides><version>$version</version></provides><configuration><jdkHome>$home</jdkHome></configuration></toolchain>"
                } + "</toolchains>",
            )
        }
        val chosen = { version: String ->
            "<build><plugins><plugin><artifactId>maven-toolchains-plugin</artifactId><version>3.2.0</version><executions><execution><goals><goal>toolchain</goal></goals>" +
                "</execution></executions><configuration><toolchains><jdk><version>$version</version></jdk></toolchains></configuration></plugin></plugins></build>"
        }
        val asked = { version: String ->
            "<build><plugins><plugin><artifactId>$surefire</artifactId><configuration><jdkToolchain><version>$version</version></jdkToolchain></configuration></plugin></plugins></build>"
        }
        val named = { home: File ->
            "<build><plugins><plugin><artifactId>$surefire</artifactId><configuration><jvm>$home/bin/java</jvm></configuration></plugin></plugins></build>"
        }
        val old = "test-jvm-unsupported: its test JVM runs Java 8, and yoriwake's agent starts on Java 11 or newer"
        val unknown = "test-jvm-unsupported: which Java its test JVM runs cannot be told"
        for ((index, case) in listOf(
            asked("1.8") to old, named(jdk(dir, "1.8.0_402")) to old, named(jdk(dir, null)) to unknown,
            asked("17") to null, named(jdk(dir, "17.0.9")) to null,
        ).withIndex()) {
            val (pom, decline) = case
            val project = withoutJacoco(File(dir, "$index").apply { mkdirs() }) { intoPom(it, "lib", pom) }

            val output = run(project, "verify", "-pl", "lib", "-t", toolchains.path)

            if (decline != null) declined(output, decline) else assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
            assertEquals(if (decline != null) 0 else 1, jacocoAgents(project), output)
            val arguments = File(project, "lib/target/surefire-reports").walkTopDown().filter { it.extension == "xml" }.toList()
            assertTrue(arguments.isNotEmpty(), "the tests did not run: $output")
        }
        // A goal of the build chooses it, after yoriwake has given the module its agent; compiling takes it too.
        val project = withoutJacoco(File(dir, "goal").apply { mkdirs() }) { intoPom(it, "lib", chosen("1.8")) }
        declined(run(project, "verify", "-pl", "lib", "-t", toolchains.path), old)
        assertEquals(0, jacocoAgents(project))
    }

    @Test
    fun `a JaCoCo of the POM's own does not take yoriwake's agent into an old Java`(@TempDir dir: File) {
        val project = committed(dir)
        intoPom(
            project, "lib",
            "<build><plugins><plugin><artifactId>$surefire</artifactId><configuration><jvm>${jdk(dir, "1.8.0_402")}/bin/java</jvm></configuration></plugin></plugins></build>",
        )

        declined(run(project, "verify", "-pl", "lib"), "test-jvm-unsupported: its test JVM runs Java 8")
    }
}
