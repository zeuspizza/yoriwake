package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `mvn yoriwake:audit` reads each execution's map and says whether selection would pay off. */
class AuditAndExplainFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    private fun committed(dir: File): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        File(project, ".gitignore").writeText("target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
    }

    @Test
    fun `an audit after a capture reports each execution and writes its file`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()

        val output = FunctionalMaven.run(maven, project, "yoriwake:audit").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test): ")
        assertContains(output, "[yoriwake] app surefire:test (default-test): ")
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        assertTrue(File(map, "audit.json").isFile, "no audit.json in $map")
        // The run recorded its framework, and measuring the toll times Maven's run.
        val lib = output.substringAfter("[yoriwake] lib surefire:test (default-test): ").substringBefore("[yoriwake] app surefire:test")
        assertContains(lib, "UNMEASURED")
        assertFalse("framework-unknown" in lib, lib)
        assertContains(lib, "time two full runs of `mvn verify`, one as usual and one with -Dyoriwake.enabled=false")
    }

    @Test
    fun `a module and an execution with no tests say so, and are no alarm`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "pom.xml").edit {
            it.replace("<module>kotlin</module>\n    <module>modp</module>", "<module>tools</module>")
        }
        File(project, "tools").mkdirs()
        File(project, "tools/pom.xml").writeText(File(project, "app/pom.xml").readText()
            .replace("<artifactId>app</artifactId>", "<artifactId>tools</artifactId>").replace(Regex("(?s)<dependencies>.*</dependencies>"), ""))
        File(project, "tools/src/main/java/dev/demo/tools").mkdirs()
        File(project, "tools/src/main/java/dev/demo/tools/Tool.java").writeText("package dev.demo.tools;\npublic class Tool { public int one() { return 1; } }\n")
        // Integration tests bound where there are none: the module's test classes are unit tests alone.
        File(project, "app/pom.xml").edit {
            it.replace(
                "<artifactId>app</artifactId>",
                "<artifactId>app</artifactId>\n  <build><plugins><plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.5.6</version>" +
                    "<executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions></plugin></plugins></build>",
            )
        }
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a module with no tests")
        val tools = "tools surefire:test (default-test)"
        val integration = "app failsafe:integration-test (default)"

        val run = FunctionalMaven.run(maven, project, "verify").succeeded().output

        assertContains(run, "[yoriwake] $tools: no test classes here, so there is nothing to record")
        assertContains(run, "[yoriwake] $integration: no tests ran here, so there is nothing to record")
        assertFalse("recorded no coverage" in run, run)

        val audit = FunctionalMaven.run(maven, project, "yoriwake:audit").succeeded().output
        for (name in listOf(tools, integration)) assertContains(audit, "[yoriwake] $name: NO TESTS -- $name: no tests here")
        assertFalse("NO CONCLUSION" in audit, audit)
        assertEquals(1, Regex("The plugin version that wrote this map").findAll(audit).count(), audit)

        // Before anything is compiled too: there is no test source.
        val doctor = FunctionalMaven.run(maven, project, "clean", "yoriwake:doctor", "-pl", "lib,tools").succeeded().output
        assertContains(doctor.substringAfter("[yoriwake] $tools").lineSequence().drop(1).first(), "no test classes, so there is nothing to record or select")
        assertFalse("BLOCKS" in doctor, doctor)
        val ok = doctor.lines().filter { "[yoriwake]   ok " in it && "the same as for another task" !in it && "no test" !in it }
        assertEquals(ok.distinct(), ok, "a check was printed for two modules")
    }

    @Test
    fun `a doctor before the first run leaves nothing git reports, and flags no file of yoriwake's own`(@TempDir dir: File) {
        val project = committed(dir)

        val output = FunctionalMaven.run(maven, project, "yoriwake:doctor", "-pl", "lib").succeeded().output

        assertContains(output, "no map in .yoriwake yet")
        assertFalse("git could not tell tracked from untracked" in output, output)
        assertEquals("", git(project, "status", "--porcelain"), output)
        assertFalse(output.lines().any { "widens" in it && ".yoriwake/" in it }, output)
    }

    @Test
    fun `an audit given two timings answers the payback question`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()

        val output = FunctionalMaven.run(
            maven, project, "yoriwake:audit", "-pl", "lib", "-Dyoriwake.audit.measureToll",
            "-Dyoriwake.audit.instrumentedSeconds=12", "-Dyoriwake.audit.uninstrumentedSeconds=10",
        ).succeeded().output

        assertFalse("UNMEASURED" in output, output)
        assertContains(output, "Measured toll: 20.0%")
        assertContains(output, "without JaCoCo's own cost")
    }

    @Test
    fun `an audit of several executions refuses one invocation's timings`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()

        val output = FunctionalMaven.run(
            maven, project, "yoriwake:audit", "-Dyoriwake.audit.measureToll",
            "-Dyoriwake.audit.instrumentedSeconds=12", "-Dyoriwake.audit.uninstrumentedSeconds=10",
        ).succeeded().output

        assertContains(output, "the two timings are of the whole invocation")
        assertFalse("Measured toll" in output, output)
    }

    @Test
    fun `an audit asked to measure with one timing reports a failed run`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()

        val output = FunctionalMaven.run(
            maven, project, "yoriwake:audit", "-pl", "lib", "-Dyoriwake.audit.measureToll", "-Dyoriwake.audit.instrumentedSeconds=12",
        ).succeeded().output

        assertContains(output, "the uninstrumented run did not complete")
        assertContains(output, "-Dyoriwake.audit.uninstrumentedSeconds")
        assertFalse("-Pyoriwake" in output, output)
    }

    /** What yoriwake printed, without Maven's own lines. */
    private fun yoriwakeLines(output: String) = output.lines().filter { "[yoriwake]" in it }.joinToString("\n")

    /** No remedy a Maven user cannot follow: a Gradle setting, flag or init script. */
    private fun assertNoGradleRemedy(output: String) {
        val printed = yoriwakeLines(output)
        for (gradle in listOf(
            "framework-unknown", "narrowPlainRunners = true", "-Pyoriwake", "init.gradle", "`jacoco` plugin", "jacoco extension",
        )) {
            assertFalse(gradle in printed, printed)
        }
    }

    /** The demo on plain JUnit 4, with no JUnit Platform on its classpath, committed. */
    private fun onJUnit4(dir: File): File {
        val project = committed(dir)
        File(project, "pom.xml").edit {
            it.replace(
                Regex("""<groupId>org\.junit\.jupiter</groupId>\s*<artifactId>junit-jupiter</artifactId>"""),
                "<groupId>junit</groupId><artifactId>junit</artifactId><version>4.13.2</version>",
            )
        }
        File(project, "lib/src/test/java/dev/demo/lib").listFiles().orEmpty().forEach { test ->
            test.edit {
                it.replace("org.junit.jupiter.api.Assertions.assertEquals", "org.junit.Assert.assertEquals")
                    .replace("org.junit.jupiter.api.Test", "org.junit.Test")
                    .replace("\nclass ", "\npublic class ")
                    .replace("    void ", "    public void ")
            }
        }
        git(project, "commit", "-q", "-am", "JUnit 4 alone")
        return project
    }

    @Test
    fun `plain JUnit 4 on a Surefire that runs it on the Platform is named so by the doctor and the audit`(@TempDir dir: File) {
        val project = onJUnit4(dir)
        val surefire = "<artifactId>maven-surefire-plugin</artifactId><version>3.6.1</version>"
        File(project, "pom.xml").edit {
            it.replace(Regex("""<artifactId>maven-surefire-plugin</artifactId>\s*<version>[^<]+</version>"""), surefire)
        }
        assertContains(File(project, "pom.xml").readText(), surefire)

        val doctor = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-pl", "lib").succeeded().output
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        val audit = FunctionalMaven.run(maven, project, "yoriwake:audit", "-pl", "lib").succeeded().output

        assertContains(doctor, "framework: junit-platform")
        for (output in listOf(doctor, audit)) assertFalse("not-on-junit-platform" in output, output)
    }

    @Test
    fun `an execution on JUnit 4 alone audits as off the Platform with a Maven remedy`(@TempDir dir: File) {
        val project = onJUnit4(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()

        val output = FunctionalMaven.run(maven, project, "yoriwake:audit", "-pl", "lib").succeeded().output

        assertContains(output, "[not-on-junit-platform] this task runs on JUnit 4, off the Platform")
        assertContains(output, "org.junit.vintage:junit-vintage-engine")
        assertContains(output, "<narrowPlainRunners>true</narrowPlainRunners>")
        assertNoGradleRemedy(output)
    }

    @Test
    fun `a legacy provider named in the POM audits with its decline's remedy`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><dependencies>" +
                    "<dependency><groupId>org.apache.maven.surefire</groupId><artifactId>surefire-testng</artifactId>" +
                    "<version>3.5.6</version></dependency></dependencies></plugin></plugins></build>",
            )
        }

        val output = FunctionalMaven.run(maven, project, "yoriwake:audit", "-pl", "lib").succeeded().output

        assertContains(output, "the plugin declined to configure this task: the POM gives maven-surefire-plugin the surefire-testng provider")
        assertContains(output, "remove the legacy provider from the plugin's dependencies")
        assertNoGradleRemedy(output)
    }

    @Test
    fun `a skipped JaCoCo agent audits with the Maven remedy`(@TempDir dir: File) {
        val project = committed(dir)

        val output = FunctionalMaven.run(maven, project, "yoriwake:audit", "-pl", "lib", "-Djacoco.skip=true").succeeded().output

        assertContains(output, "the jacoco-maven-plugin `prepare-agent` execution is skipped")
        assertNoGradleRemedy(output)
    }

    @Test
    fun `an argLine without the JaCoCo agent audits as declined with the Maven remedy`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/pom.xml").edit {
            it.replace(
                "<artifactId>lib</artifactId>",
                "<artifactId>lib</artifactId>\n  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                    "<configuration><argLine>-Xmx256m</argLine></configuration></plugin></plugins></build>",
            )
        }
        git(project, "commit", "-q", "-am", "an argLine without the agent")
        val declined = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output
        assertContains(declined, "Start this module's <argLine> with @{argLine}")

        val output = FunctionalMaven.run(maven, project, "yoriwake:audit", "-pl", "lib").succeeded().output

        assertContains(output, "the JaCoCo agent does not reach the test JVM's argLine")
        assertContains(output, "keep `@{argLine}` in it")
        assertNoGradleRemedy(output)
    }

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    @Test
    fun `explain says what a selecting run would run and writes its file`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:explain", "-pl", "lib", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) would run 1 of 2 known tests")
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        assertTrue(File(map, "explain.json").isFile, "no explain.json in $map")
        assertContains(File(map, "explain.json").readText(), "\"classes\": [\"dev.demo.lib.Greeter\"] }")
        assertFalse(map.list().orEmpty().any { it.startsWith("change-set") } || File(map, "selection-start.pending").exists(), "explain wrote into the map")
    }

    @Test
    fun `explain after package answers for a module behind a sibling's jar as the selecting run decides`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        // Reached by no test of app, which has lib's jar on its classpath.
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "an edit")
        val app = "[yoriwake] app surefire:test (default-test) "

        // Fails to resolve lib, after the line that says what to run.
        val alone = FunctionalMaven.run(maven, project, "yoriwake:explain", "-Dyoriwake.base=HEAD~1").output
        val explained = FunctionalMaven.run(maven, project, "package", "-DskipTests", "yoriwake:explain", "-Dyoriwake.base=HEAD~1").succeeded().output
        val selected = FunctionalMaven.run(maven, project, "verify", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1").succeeded().output

        assertContains(alone, "run mvn package -DskipTests yoriwake:explain")
        assertFalse("only once the modules are packaged" in explained, explained)
        assertContains(explained, "${app}would run 0 of 1 known tests")
        assertContains(explained, "[yoriwake] lib surefire:test (default-test) would run 2 of 2 known tests")
        assertFalse("Running dev.demo.app.AppTest" in selected, selected)
        assertContains(selected, "Running dev.demo.lib.CounterTest")
    }

    @Test
    fun `asked after package, explain runs no test and leaves the map alone, whatever the POM makes of skipTests`(@TempDir dir: File) {
        val project = committed(dir)
        // Surefire takes the element over the property, and JaCoCo's switch follows the property.
        File(project, "pom.xml").edit {
            it.replace("<version>3.5.6</version></plugin>", "<version>3.5.6</version><configuration><skipTests>\${skipUnit}</skipTests></configuration></plugin>")
                .replace("<properties>", "<properties>\n    <skipUnit>false</skipUnit><skipTests>false</skipTests><jacoco.skip>\${skipTests}</jacoco.skip>")
        }
        git(project, "commit", "-q", "-am", "switches")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        val digests = File(project, ".yoriwake/yoriwake").walkTopDown().filter { it.name == "map-digest" }.associateWith { it.readText() }
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { it.replace("n * 2", "n + n") }
        git(project, "commit", "-q", "-am", "an edit")

        val switchedOff = FunctionalMaven.run(maven, project, "package", "-DskipTests", "yoriwake:explain", "-Dyoriwake.base=HEAD~1").succeeded().output
        val explained = FunctionalMaven.run(maven, project, "package", "-Dmaven.test.skip.exec=true", "yoriwake:explain", "-Dyoriwake.base=HEAD~1").succeeded().output

        assertContains(switchedOff, "ask with -Dmaven.test.skip.exec=true instead of -DskipTests")
        assertContains(explained, "[yoriwake] app surefire:test (default-test) would run 0 of 1 known tests")
        assertFalse("ask with" in explained, explained)
        for (output in listOf(switchedOff, explained)) assertFalse("Running dev.demo" in output, output)
        assertEquals(digests, digests.mapValues { it.key.readText() })
    }

    @Test
    fun `asked after verify without a test, explain does not fail on an earlier run's failed integration tests`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "app/pom.xml").edit {
            it.replace(
                "</dependencies>",
                "</dependencies>\n  <build><plugins><plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.6.1</version>" +
                    "<executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions></plugin></plugins></build>",
            )
        }
        File(project, "app/src/test/java/dev/demo/app/FailingIT.java").writeText(
            "package dev.demo.app;\n\nclass FailingIT {\n    @org.junit.jupiter.api.Test void fails() { throw new AssertionError(); }\n}\n",
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a failing integration test")
        assertContains(FunctionalMaven.run(maven, project, "verify").output, "maven-failsafe-plugin:3.6.1:verify")

        val output = FunctionalMaven.run(maven, project, "verify", "-DskipTests", "yoriwake:explain", "-Dyoriwake.base=HEAD").succeeded().output

        assertContains(output, "[yoriwake] app failsafe:integration-test (default) would run")
        assertFalse("Running dev.demo" in output, output)
    }

    @Test
    fun `explain says that a map recorded under skipTests narrows only with it`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-DskipTests=false").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "package", "-DskipTests", "yoriwake:explain", "-pl", "lib", "-Dyoriwake.base=HEAD~1").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) would run 1 of 2 known tests")
        assertContains(output, "the map was recorded with -DskipTests given, so a selecting run without the same -DskipTests runs everything")
    }

    @Test
    fun `a selecting run reports a depends-on tag that matches no file`(@TempDir dir: File) {
        val project = committed(dir)
        for (test in listOf("GreeterTest", "CounterTest")) {
            File(project, "lib/src/test/java/dev/demo/lib/$test.java").edit {
                it.replace("\nclass $test", "\n@org.junit.jupiter.api.Tag(\"yoriwake-depends-on:src/main/resources/missing/**\")\nclass $test")
            }
        }
        git(project, "commit", "-q", "-am", "tagged")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Hello,\" + \" \"") }
        git(project, "commit", "-q", "-am", "an edit")

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1")
            .succeeded().output

        assertContains(
            output,
            "tag 'yoriwake-depends-on:src/main/resources/missing/**' on dev.demo.lib.CounterTest (2 test classes) matches no file",
        )
    }

    @Test
    fun `explain on an empty change set names Maven's base flag`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:explain", "-pl", "lib", "-Dyoriwake.base=HEAD")
            .succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) would run everything: the change set is empty")
        assertContains(output, "pass -Dyoriwake.base=<ref> to select against a specific base")
        assertFalse("-Pyoriwake" in output, output)
    }

    @Test
    fun `explain with no map says the run would run everything`(@TempDir dir: File) {
        val project = committed(dir)

        val output = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:explain", "-pl", "lib", "-Dyoriwake.base=HEAD")
            .succeeded().output

        // The module's own map directory, not the copy the goal reads.
        assertContains(output, Regex("""\[yoriwake] lib surefire:test \(default-test\) would run everything: no map at [^\n]*[/\\]\.yoriwake[/\\]yoriwake[/\\]dev\.demo-lib-"""))
        assertFalse("yoriwake-explain" in output, output)
        assertFalse("was not observed" in output, output)
    }

    @Test
    fun `query lists the tests the selecting run includes, and adds a file asked about`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        val out = File(dir, "query-out")

        FunctionalMaven.run(
            maven, project, "test-compile", "yoriwake:query", "-pl", "lib", "-Dyoriwake.base=HEAD",
            "-Dyoriwake.query.files=lib/src/main/java/dev/demo/lib/Greeter.java", "-Dyoriwake.query.outputDir=${out.absolutePath}",
        ).succeeded()

        val answer = out.listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }.readText()
        assertContains(answer, "\"run\": \"selected\"")
        assertContains(answer, "GreeterTest")
        assertFalse("CounterTest" in answer, answer)
        assertContains(answer, "\"runCommand\": \"mvn verify -Dyoriwake.select -Dyoriwake.base=HEAD\"")
        assertContains(answer, "\"mapCommit\": \"${git(project, "rev-parse", "HEAD")}\"")
        assertTrue(out.listFiles().orEmpty().any { it.name.startsWith("project-dev.demo-lib") }, out.list().orEmpty().joinToString())
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        assertFalse(map.list().orEmpty().any { it.startsWith("change-set") } || File(map, "explain.json").exists(), "the query wrote into the map")
    }

    @Test
    fun `query lists a test alwaysRun names, though the change cannot reach it`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()

        FunctionalMaven.run(
            maven, project, "test-compile", "yoriwake:query", "-pl", "lib", "-Dyoriwake.base=HEAD",
            "-Dyoriwake.query.files=lib/src/main/java/dev/demo/lib/Greeter.java", "-Dyoriwake.alwaysRun=dev.demo.lib.CounterTest",
        ).succeeded()

        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        val answer = File(map, "query.json").readText()
        assertContains(answer, "\"className\": \"dev.demo.lib.CounterTest\", \"verdict\": \"ALWAYS_RUN\"")
        assertContains(answer, "\"alwaysRunPatterns\": [\"dev.demo.lib.CounterTest\"]")
    }

    @Test
    fun `query on a POM edit runs everything and lists nothing`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/pom.xml").edit { it.replace("</project>", "<!-- edited -->\n</project>") }

        FunctionalMaven.run(maven, project, "test-compile", "yoriwake:query", "-pl", "lib").succeeded()

        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        val answer = File(map, "query.json").readText()
        assertContains(answer, "\"run\": \"everything\"")
        assertFalse("\"tests\"" in answer, answer)
        assertContains(answer, "\"mapCommit\": \"${git(project, "rev-parse", "HEAD")}\"")

        val explained = FunctionalMaven.run(maven, project, "package", "-DskipTests", "yoriwake:explain", "-pl", "lib").succeeded().output
        assertContains(explained, "a POM edit is judged here by its path alone")
    }

    @Test
    fun `query off the JUnit Platform runs everything, as the run does`(@TempDir dir: File) {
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
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").appendText("\n")

        FunctionalMaven.run(maven, project, "test-compile", "yoriwake:query", "-pl", "lib").succeeded()

        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        val answer = File(map, "query.json").readText()
        assertContains(answer, "\"run\": \"everything\"")
        assertContains(answer, "does not run on the JUnit Platform")
        assertFalse("\"tests\"" in answer, answer)
    }

    @Test
    fun `query declines where the run declines in-JVM parallelism`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").appendText("\n")

        FunctionalMaven.run(
            maven, project, "test-compile", "yoriwake:query", "-pl", "lib", "-Djunit.jupiter.execution.parallel.enabled=true",
        ).succeeded()

        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        val answer = File(map, "query.json").readText()
        assertContains(answer, "\"refusalKind\": \"in-jvm-parallelism\"")
        assertContains(answer, "\"run\": \"everything\"")
    }

    @Test
    fun `query reads a request file, and a test class the map has not seen leaves the answer open`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/test/java/dev/demo/lib/ZetaTest.java").writeText(
            "package dev.demo.lib;\nimport org.junit.jupiter.api.Test;\nclass ZetaTest { @Test void runs() {} }\n"
        )
        val out = File(dir, "query-out")
        val request = File(dir, "request.properties").apply {
            writeText(
                java.util.Properties().apply {
                    setProperty("files", "lib/src/main/java/dev/demo/lib/Greeter.java")
                    setProperty("classes", "dev.demo.lib.Nope\ndev.demo.lib.Gone")
                    setProperty("outputDir", out.absolutePath)
                }.let { java.io.StringWriter().also { w -> it.store(w, null) }.toString() } + "#end\n"
            )
        }

        FunctionalMaven.run(
            maven, project, "test-compile", "yoriwake:query", "-pl", "lib", "-Dyoriwake.base=HEAD",
            "-Dyoriwake.query.request=${request.absolutePath}",
        ).succeeded()

        val answer = out.listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }.readText()
        assertContains(answer, "GreeterTest")
        assertContains(answer, "\"unresolved\": [\"dev.demo.lib.Nope\", \"dev.demo.lib.Gone\"]")
        assertContains(answer, "\"notInMapClasses\": [\"dev.demo.lib.ZetaTest\"]")
        assertContains(answer, "\"complete\": false")
    }

    @Test
    fun `mcp-setup extracts the server and prints its configuration`(@TempDir dir: File) {
        val project = committed(dir)

        val output = FunctionalMaven.run(maven, project, "yoriwake:mcp-setup").succeeded().output

        assertTrue(File(project, ".yoriwake/yoriwake-mcp/yoriwake-mcp.jar").isFile)
        assertContains(output, "\"args\": [\"-jar\", \".yoriwake/yoriwake-mcp/yoriwake-mcp.jar\", \"serve\"]")
    }

    @Test
    fun `the extracted jar says which recorded tests ran a class and starts no build`(@TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(maven, project, "yoriwake:mcp-setup").succeeded()
        listOf("mvnw", "mvnw.cmd").forEach { File(project, it).writeText("exit 1\n") }
        val lookup = { name: String ->
            val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-jar", ".yoriwake/yoriwake-mcp/yoriwake-mcp.jar", "lookup", "--class", name)
                .directory(project).redirectErrorStream(true).redirectOutput(File(project, "target/lookup.txt").apply { parentFile.mkdirs() }).start()
            assertTrue(process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS), "the lookup did not end")
            File(project, "target/lookup.txt").readText()
        }
        assertContains(lookup("Greeter"), "mvn verify")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a wrapper")

        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()

        val found = lookup("dev.demo.lib.Greeter")
        assertContains(found, "Recorded at ${git(project, "rev-parse", "HEAD")}: dev.demo-lib-maven-surefire-plugin-default-test (")
        assertContains(found, "dev.demo.lib.GreeterTest: ")
        assertContains(lookup("dev.demo.lib.Greeetr"), "the map has never seen it")
    }

    @Test
    fun `an audit with no map says so and fails nothing`(@TempDir dir: File) {
        val project = committed(dir)

        val output = FunctionalMaven.run(maven, project, "yoriwake:audit", "-Dyoriwake.execution=default-test").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test): ")
    }
}
