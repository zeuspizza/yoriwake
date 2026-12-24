package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The build's own JaCoCo reports and coverage check, with the plugin applied. */
class HostCoverageFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private val off = "-Dyoriwake.enabled=false"

    /** Lines JaCoCo counts as covered, by class, for each of the reactor's reports. */
    private fun covered(project: File): Map<String, Map<String, Int>> =
        listOf("lib/jacoco", "app/jacoco", "app/jacoco-it", "report/jacoco-aggregate").associateWith { report ->
            val (module, name) = report.split('/')
            val csv = File(project, "$module/target/site/$name/jacoco.csv")
            if (!csv.isFile) return@associateWith emptyMap()
            val rows = csv.readLines().map { it.split(',') }
            val type = rows.first().indexOf("CLASS")
            val lines = rows.first().indexOf("LINE_COVERED")
            rows.drop(1).associate { it[type] to it[lines].toInt() }.filterValues { it > 0 }
        }

    private fun git(project: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    private fun mainClass(pkg: String, name: String, body: String = "return n * 2;") =
        "package $pkg;\npublic class $name {\n    public int go(int n) {\n        $body\n    }\n}\n"

    private fun testClass(pkg: String, name: String, type: String, expected: Int = 4) = """
        package $pkg;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        import org.junit.jupiter.api.Test;
        class $name {
            @Test void goes() { assertEquals($expected, new $type().go(2)); }
        }
    """.trimIndent() + "\n"

    /**
     * `lib`, whose check asks for the half of its lines its tests cover; `app`, with an integration
     * test of its own; and `report`, which aggregates both. [agent] configures `prepare-agent`,
     * [read] the goals that read its file, [surefire] Surefire. With [shared], one execution holds
     * `prepare-agent` and the goals that read its file.
     */
    private fun reactor(dir: File, agent: String = "", read: String = "", surefire: String = "", shared: Boolean = false): File {
        val project = File(dir, "reactor")
        fun write(path: String, text: String) = File(project, path).run { parentFile.mkdirs(); writeText(text) }
        fun execution(id: String, goals: String, configuration: String = "", phase: String? = null) =
            "<execution><id>$id</id>${phase?.let { "<phase>$it</phase>" }.orEmpty()}" +
                "<goals>${goals.split(' ').joinToString("") { "<goal>$it</goal>" }}</goals>" +
                "<configuration>$configuration</configuration></execution>"
        fun module(name: String, dependencies: List<String>, plugins: String) = write(
            "$name/pom.xml",
            """<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>
            <parent><groupId>dev.sample</groupId><artifactId>reactor</artifactId><version>1</version></parent>
            <artifactId>$name</artifactId>
            <dependencies>${dependencies.joinToString("") { "<dependency><groupId>dev.sample</groupId><artifactId>$it</artifactId><version>1</version></dependency>" }}</dependencies>
            <build><plugins>$plugins</plugins></build></project>""",
        )
        fun jacoco(vararg executions: String) =
            "<plugin><groupId>org.jacoco</groupId><artifactId>jacoco-maven-plugin</artifactId><version>0.8.12</version>" +
                "<executions>${executions.joinToString("")}</executions></plugin>"
        val rule = "<rules><rule><element>BUNDLE</element><limits><limit><counter>LINE</counter>" +
            "<value>COVEREDRATIO</value><minimum>\${floor}</minimum></limit></limits></rule></rules>"
        val own = if (shared) arrayOf(execution("coverage", "prepare-agent report check", agent + read + rule)) else arrayOf(
            execution("agent", "prepare-agent", agent), execution("report", "report", read, "verify"),
            execution("check", "check", read + rule, "verify"),
        )
        val integration = if (shared) arrayOf(execution("integration", "prepare-agent-integration report-integration")) else arrayOf(
            execution("integration-agent", "prepare-agent-integration"),
            execution("integration-report", "report-integration", phase = "verify"),
        )
        write(
            "pom.xml",
            """<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>
            <groupId>dev.sample</groupId><artifactId>reactor</artifactId><version>1</version><packaging>pom</packaging>
            <modules><module>lib</module><module>app</module><module>report</module></modules>
            <properties>
              <maven.compiler.release>17</maven.compiler.release>
              <floor>0.50</floor>
              <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
            </properties>
            <dependencies><dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId>
              <version>5.11.4</version><scope>test</scope></dependency></dependencies>
            <build><plugins>
              <plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version><configuration>$surefire</configuration></plugin>
              <plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId>
                <version>${'$'}{yoriwake.version}</version><extensions>true</extensions></plugin>
            </plugins></build></project>""",
        )
        module("lib", emptyList(), jacoco(*own))
        module(
            "app", listOf("lib"),
            jacoco(*own, *integration) + "<plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.5.6</version><executions><execution>" +
                "<goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions></plugin>",
        )
        module("report", listOf("lib", "app"), jacoco(execution("aggregate", "report-aggregate", phase = "verify")))
        listOf("Alpha", "Beta", "Gamma", "Idle").forEach { write("lib/src/main/java/dev/sample/lib/$it.java", mainClass("dev.sample.lib", it)) }
        write("lib/src/test/java/dev/sample/lib/AlphaTest.java", testClass("dev.sample.lib", "AlphaTest", "Alpha"))
        write("lib/src/test/java/dev/sample/lib/BetaTest.java", testClass("dev.sample.lib", "BetaTest", "Beta"))
        write("app/src/main/java/dev/sample/app/App.java", mainClass("dev.sample.app", "App", "return new dev.sample.lib.Gamma().go(n);"))
        write("app/src/main/java/dev/sample/app/Other.java", mainClass("dev.sample.app", "Other"))
        write("app/src/test/java/dev/sample/app/AppTest.java", testClass("dev.sample.app", "AppTest", "App"))
        write("app/src/test/java/dev/sample/app/OtherIT.java", testClass("dev.sample.app", "OtherIT", "Other"))
        write(".gitignore", "target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "one")
        return project
    }

    /** Asserts that a recording build of [project] passes and reports the coverage a build without the plugin does. */
    private fun assertSameCoverage(project: File, vararg arguments: String, version: String = maven): String {
        FunctionalMaven.run(version, project, "verify", off, *arguments).succeeded()
        val without = covered(project)
        FunctionalMaven.run(version, project, "clean", off).succeeded()
        assertTrue(File(project, ".yoriwake/yoriwake").listFiles().isNullOrEmpty())

        val output = FunctionalMaven.run(version, project, "verify", *arguments).succeeded().output

        assertEquals(mapOf("Alpha" to 2, "Beta" to 2), without["lib/jacoco"])
        assertEquals(mapOf("Other" to 2), without["app/jacoco-it"])
        assertEquals(without, covered(project), output)
        assertContains(output, "[yoriwake] lib surefire:test (default-test) map updated: ")
        assertFalse("the coverage of only the tests it ran" in output, output)
        return output
    }

    private val whole = mapOf("Alpha" to 2, "Beta" to 2, "Gamma" to 2, "App" to 2, "Other" to 2)

    @Test
    fun `a recording build meets its coverage check, and every report is the one without the plugin`(@TempDir dir: File) {
        val project = reactor(dir)

        assertSameCoverage(project)

        assertEquals(whole, covered(project)["report/jacoco-aggregate"])
    }

    @ParameterizedTest(name = "Maven {0}")
    @ValueSource(strings = ["3.9.16", "4.0.0-rc-7"])
    fun `report and check in one execution with prepare-agent read what they read without the plugin`(version: String, @TempDir dir: File) {
        val project = reactor(dir, shared = true)

        assertSameCoverage(project, version = version)

        // A rule the tests do not meet, which one that sees no class would let pass.
        for (plugin in listOf(off, "-Dyoriwake.enabled=true")) {
            val result = FunctionalMaven.run(version, project, "clean", "verify", "-pl", "lib", "-Dfloor=0.90", plugin)

            assertNotEquals(0, result.exitCode, "$plugin\n${result.output}")
            assertContains(result.output, "lines covered ratio is 0.50, but expected minimum is 0.90")
        }
        val scopes = effectiveScopes(project)
        assertEquals(3, scopes.size)
        scopes.forEach { assertEquals(listOf("include\tdev.sample.app.*", "include\tdev.sample.lib.*"), it) }
    }

    @Test
    fun `includes the build sets on an execution of several goals reach them all, as without the plugin`(@TempDir dir: File) {
        val project = reactor(dir, agent = "<includes><include>dev.sample.lib.Al*</include><include>**/Beta*</include></includes>", shared = true)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", off, "-Dfloor=0").succeeded()
        val reported = File(project, "lib/target/site/jacoco/jacoco.csv").readLines()
        FunctionalMaven.run(maven, project, "clean", off).succeeded()

        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dfloor=0").succeeded()

        // The agent takes class names and the report file patterns: Beta's row is there, and uncovered.
        assertEquals(listOf("Beta"), reported.drop(1).map { it.split(',')[2] })
        assertEquals(reported, File(project, "lib/target/site/jacoco/jacoco.csv").readLines())
        assertEquals(listOf(listOf("include\t**/Beta*", "include\tdev.sample.lib.Al*")), effectiveScopes(project).map { it.sorted() })
    }

    @Test
    fun `one execution file for the whole reactor, built in parallel, keeps every module's coverage`(@TempDir dir: File) {
        val shared = "\${maven.multiModuleProjectDirectory}/target/all runs.exec"
        // Read afterwards: while the modules build side by side, a report reads whatever is there so far.
        val project = reactor(dir, agent = "<destFile>$shared</destFile>")
        val poms = listOf("lib", "app").map { File(project, "$it/pom.xml") }
        poms.forEach { pom -> pom.writeText(pom.readText().replace("<goal>check</goal>", "<goal>help</goal>")) }
        // On its own, so that both modules' tests run at once.
        poms.last().run {
            writeText(readText().replace(Regex("<dependencies>.*?</dependencies>"), ""))
        }
        File(project, "app/src/main/java/dev/sample/app/App.java").writeText(mainClass("dev.sample.app", "App"))

        FunctionalMaven.run(maven, project, "verify", "-T", "2").succeeded()
        FunctionalMaven.run(
            maven, project, "org.jacoco:jacoco-maven-plugin:0.8.12:report", off, "-Djacoco.dataFile=${File(project, "target/all runs.exec")}",
        ).succeeded()

        assertEquals(mapOf("Alpha" to 2, "Beta" to 2), covered(project)["lib/jacoco"])
        assertEquals(mapOf("App" to 2), covered(project)["app/jacoco"])
    }

    @Test
    fun `a file per fork, and a JVM per test class, lose nothing`(@TempDir dir: File) {
        val project = reactor(
            dir,
            agent = "<destFile>\${project.build.directory}/jacoco-\${surefire.forkNumber}.exec</destFile><append>true</append>",
            surefire = "<forkCount>2</forkCount><reuseForks>false</reuseForks>",
        )
        val poms = listOf("lib", "app").map { File(project, "$it/pom.xml") }
        poms.forEach { pom -> pom.writeText(pom.readText().replace("<goal>check</goal>", "<goal>help</goal>")) }

        FunctionalMaven.run(maven, project, "verify").succeeded()

        val files = File(project, "lib/target").listFiles()!!.map { it.name }.filter { it.endsWith(".exec") }
        assertTrue("jacoco-1.exec" in files && files.all { Regex("jacoco-[12]\\.exec").matches(it) }, "$files")
        assertEquals(whole, covered(project)["report/jacoco-aggregate"])
    }

    @Test
    fun `a failing test's build reports what ran`(@TempDir dir: File) {
        val project = reactor(dir)
        File(project, "lib/src/test/java/dev/sample/lib/BetaTest.java").writeText(testClass("dev.sample.lib", "BetaTest", "Beta", expected = 5))

        assertSameCoverage(project, "-Dmaven.test.failure.ignore=true")
    }

    @Test
    fun `building again without a clean grows the file by one session, not by a record for each test`(@TempDir dir: File) {
        val project = reactor(dir)
        val file = File(project, "lib/target/jacoco.exec")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", off).succeeded()
        val plain = file.length()
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()

        // The union once: its records, one for each test and more for what ran around them, repeat it.
        assertTrue(file.length() in plain + 1..2 * plain + 100, "$plain bytes became ${file.length()}")
    }

    @Test
    fun `a narrowed run's file holds only what ran, and says so`(@TempDir dir: File) {
        val project = reactor(dir)
        FunctionalMaven.run(maven, project, "verify").succeeded()
        File(project, "lib/src/main/java/dev/sample/lib/Beta.java").writeText(mainClass("dev.sample.lib", "Beta", "return n + n;"))
        git(project, "commit", "-q", "-am", "two")

        val result = FunctionalMaven.run(
            maven, project, "clean", "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1",
        )

        assertNotEquals(0, result.exitCode, result.output)
        assertContains(result.output, "[yoriwake] lib surefire:test (default-test): this run adds the coverage of only the tests it ran to ")
        assertContains(result.output, "lines covered ratio is 0.25, but expected minimum is 0.50")
        assertEquals(mapOf("Beta" to 2), covered(project)["lib/jacoco"])
    }

    @Test
    fun `a selecting or observing run that ran every test does not call its file partial`(@TempDir dir: File) {
        val project = reactor(dir)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        File(project, "notes.properties").writeText("a=b\n")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "two")

        for (flag in listOf("-Dyoriwake.observe", "-Dyoriwake.select")) {
            val output = FunctionalMaven.run(maven, project, "clean", "verify", "-pl", "lib", flag, "-Dyoriwake.base=HEAD~1").succeeded().output

            assertFalse("the coverage of only the tests it ran" in output, output)
            assertEquals(mapOf("Alpha" to 2, "Beta" to 2), covered(project)["lib/jacoco"])
        }
    }

    @Test
    fun `an agent that writes no file at exit is named, and gets none`(@TempDir dir: File) {
        val project = reactor(dir, agent = "<dumpOnExit>false</dumpOnExit>")

        val output = FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test): JaCoCo's agent writes no file as its JVM exits")
        // The agent opens its file as its JVM starts, and leaves it empty.
        assertEquals(0L, File(project, "lib/target/jacoco.exec").length())
    }

    /**
     * [reactor], with `lib` compiling `org.gen.Made` from a source the build generates out of a
     * template and the property `factor`, and `app` using it from a test and an integration test.
     */
    private fun generating(dir: File, agent: String = ""): File {
        val project = reactor(dir, agent)
        fun edit(path: String, from: String, to: String) =
            File(project, path).run { check(from in readText()) { path }; writeText(readText().replace(from, to)) }
        fun write(path: String, text: String) = File(project, path).run { parentFile.mkdirs(); writeText(text) }
        edit("pom.xml", "<properties>", "<properties><factor>2</factor>")
        edit(
            "lib/pom.xml", "<build><plugins>",
            "<build><plugins><plugin><artifactId>maven-resources-plugin</artifactId><executions><execution><id>generate</id>" +
                "<phase>generate-sources</phase><goals><goal>copy-resources</goal></goals><configuration>" +
                "<outputDirectory>\${project.build.directory}/generated</outputDirectory><resources><resource>" +
                "<directory>templates</directory><filtering>true</filtering></resource></resources></configuration></execution>" +
                "</executions></plugin><plugin><groupId>org.codehaus.mojo</groupId><artifactId>build-helper-maven-plugin</artifactId>" +
                "<version>3.6.1</version><executions><execution><id>add</id><phase>generate-sources</phase><goals>" +
                "<goal>add-source</goal></goals><configuration><sources><source>\${project.build.directory}/generated</source>" +
                "</sources></configuration></execution></executions></plugin>",
        )
        write("lib/templates/org/gen/Made.java", mainClass("org.gen", "Made", "return n * \${factor};"))
        write("lib/src/test/java/dev/sample/lib/MadeTest.java", testClass("dev.sample.lib", "MadeTest", "org.gen.Made"))
        write("app/src/test/java/dev/sample/app/MadeAppTest.java", testClass("dev.sample.app", "MadeAppTest", "org.gen.Made"))
        write("app/src/test/java/dev/sample/app/MadeIT.java", testClass("dev.sample.app", "MadeIT", "org.gen.Made"))
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "generated")
        return project
    }

    private fun effectiveScopes(project: File) = File(project, ".yoriwake/yoriwake").listFiles()!!
        .map { File(it, "effective-scope") }.filter(File::isFile).map { it.readLines().drop(1) }

    @Test
    fun `a package only generated sources declare counts as it does without the plugin`(@TempDir dir: File) {
        val project = generating(dir)
        FunctionalMaven.run(maven, project, "verify", off).succeeded()
        val without = covered(project)
        FunctionalMaven.run(maven, project, "clean", off).succeeded()

        val output = FunctionalMaven.run(maven, project, "verify").succeeded().output

        assertEquals(mapOf("Alpha" to 2, "Beta" to 2, "Made" to 2), without["lib/jacoco"])
        assertEquals(without, covered(project), output)
        val scopes = effectiveScopes(project)
        assertEquals(3, scopes.size)
        scopes.forEach { assertEquals(listOf("include\tdev.sample.app.*", "include\tdev.sample.lib.*", "include\torg.gen.*"), it) }
    }

    @Test
    fun `a change behind a generated class runs the tests that ran it, integration tests on the same agent too`(@TempDir dir: File) {
        val project = generating(dir)
        // Failsafe then takes the agent Surefire's execution was given, its scope already widened.
        File(project, "app/pom.xml").run { writeText(readText().replace("<goal>prepare-agent-integration</goal>", "<goal>help</goal>")) }
        git(project, "commit", "-q", "-am", "one agent")
        // On both runs: a property set on one only would run every test for that.
        val lenient = arrayOf("-Dmaven.test.failure.ignore=true", "-Djacoco.haltOnFailure=false")
        FunctionalMaven.run(maven, project, "verify", *lenient).succeeded()
        // A map whose patterns left out a package its agent watched keeps every record and names no scope.
        val maps = File(project, ".yoriwake/yoriwake").listFiles()!!.filter { File(it, "coverage.tsv").isFile }
        assertEquals(3, maps.size)
        maps.forEach { map ->
            val scope = File(map, "scope").takeIf(File::isFile)?.readLines().orEmpty()
            assertEquals(setOf("dev.sample.app", "dev.sample.lib", "org.gen"), scope.toSet(), map.path)
        }
        File(project, "pom.xml").run { writeText(readText().replace("<factor>2<", "<factor>3<")) }
        git(project, "commit", "-q", "-am", "two")

        val result = FunctionalMaven.run(
            maven, project, "clean", "verify", *lenient, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1",
        )

        for (test in listOf("lib.MadeTest", "app.MadeAppTest", "app.MadeIT")) {
            assertContains(result.output, Regex("FAILURE!.* dev\\.sample\\.$test"))
        }
        // It ends before its test JVM loads the generated class. In `app` every test reaches the changed `lib`.
        assertFalse("Running dev.sample.lib.AlphaTest" in result.output, result.output)
        assertFalse("running everything" in result.output, result.output)
    }

    private fun writeLater(project: File) =
        File(project, "lib/src/main/java/org/gen/Later.java").run { parentFile.mkdirs(); writeText(mainClass("org.gen", "Later")) }

    /** The test classes that ran in a build that recorded, and then selected over `org.gen.Later`, and what it printed. */
    private fun ranOverLater(project: File, vararg arguments: String): Pair<Set<String>, String> {
        writeLater(project)
        val output = FunctionalMaven.run(maven, project, "test", *arguments, "-Dyoriwake.select", "-Dyoriwake.base=HEAD").succeeded().output
        return Regex("""Running dev\.sample\.(\S+)""").findAll(output).map { it.groupValues[1] }.toSet() to output
    }

    private fun loadedScopes(project: File) = File(project, ".yoriwake/yoriwake").listFiles()!!.map { File(it, "loaded-scope") }.filter(File::isFile)

    @Test
    fun `a new class written into a generated package leaves out every test when none could have found it`(@TempDir dir: File) {
        val project = generating(dir)
        FunctionalMaven.run(maven, project, "test").succeeded()

        // `app` compiles nothing into the package: `lib`, which it depends on, does.
        assertEquals(List(2) { listOf("dev.sample.app", "dev.sample.lib", "org.gen") }, loadedScopes(project).map(File::readLines))
        val (ran, output) = ranOverLater(project)

        assertEquals(emptySet(), ran, output)
        assertContains(output, "lib surefire:test (default-test) of 3 tests discovered: skipped=3")
        assertContains(output, "app surefire:test (default-test) of 2 tests discovered: skipped=2")
    }

    @Test
    fun `a new class written into a generated package runs every test after a listing, and only the test that asked for it by name`(@TempDir dir: File) {
        // A listing could have found any class; a name asked for in vain says which test would.
        val every = setOf("lib.AlphaTest", "lib.BetaTest", "lib.MadeTest")
        val finds = mapOf(
            "ListsTest" to "new java.io.File(\"target/classes/org/gen\").list();",
            "ScansTest" to "new java.io.File(getClass().getResource(\"/org/gen\").toURI()).list();",
            "AsksTest" to "try { Class.forName(\"org.gen.\" + new StringBuilder(\"retaL\").reverse()); } catch (ClassNotFoundException none) { }",
        )
        for ((name, body) in finds) {
            val project = generating(File(dir, name).apply { mkdirs() })
            writeFinder(project, name, body)
            // A test JVM per class: in a shared one the classes after it run too.
            FunctionalMaven.run(maven, project, "test", "-pl", "lib", "-Dyoriwake.isolatedCapture").succeeded()

            val (ran, output) = ranOverLater(project, "-pl", "lib")

            assertEquals(if (name == "AsksTest") setOf("lib.$name") else every + "lib.$name", ran, output)
            if (name != "AsksTest") assertContains(output, "a test JVM listed lib/target/classes/org/gen, ")
        }
    }

    /** `app` compiles nothing into the package, and reads it in `lib`'s output directory. */
    @Test
    fun `a new class written into a module's generated package runs every test of the module whose test scanned it`(@TempDir dir: File) {
        val project = generating(dir)
        writeFinder(project, "ScansTest", "new java.io.File(getClass().getResource(\"/org/gen\").toURI()).list();", "app")
        FunctionalMaven.run(maven, project, "test").succeeded()

        val (ran, output) = ranOverLater(project)

        assertEquals(setOf("AppTest", "MadeAppTest", "ScansTest").map { "app.$it" }.toSet(), ran, output)
        assertContains(output, "app surefire:test (default-test): a class or its source came, went or moved, and a test JVM listed lib/target/classes/org/gen, ")
    }

    /** No changed source stands for it, so it is not judged as a class nothing could have found. */
    @Test
    fun `a new generated class runs every test`(@TempDir dir: File) {
        val project = generating(dir)
        // Outside the repository: a new file in it runs every test itself.
        File(project, "lib/pom.xml").run {
            writeText(readText().replace("<resources>", "<resources><resource><directory>${File(dir, "outside")}</directory></resource>"))
        }
        git(project, "commit", "-q", "-am", "outside")
        FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded()
        File(dir, "outside/org/gen/Later.java").run { parentFile.mkdirs(); writeText(mainClass("org.gen", "Later")) }
        // A change that alone runs no test: with none at all every test runs, whatever the class.
        File(project, "lib/src/main/java/dev/sample/lib/Idle.java").writeText(mainClass("dev.sample.lib", "Idle", "return n * 3;"))

        val output = FunctionalMaven.run(maven, project, "test", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD").succeeded().output

        for (test in listOf("AlphaTest", "BetaTest", "MadeTest")) assertContains(output, "Running dev.sample.lib.$test")
        assertContains(output, "no test recorded org.gen.Later, whose compiled bytes changed with no source change behind them")
    }

    /** A source directory a plugin adds as the build runs is not read for its packages, as a generated one is not. */
    @Test
    fun `a change to a class no test loaded, in a package only an added source directory declares, runs no test`(@TempDir dir: File) {
        val project = generating(dir)
        val idle = File(project, "lib/src/added/java/org/added/Idle.java").apply { parentFile.mkdirs() }
        idle.writeText(mainClass("org.added", "Idle"))
        File(project, "lib/pom.xml").run {
            writeText(readText().replace("<sources>", "<sources><source>src/added/java</source>"))
        }
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "added")
        FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded()
        idle.writeText(mainClass("org.added", "Idle", "return n * 3;"))

        val output = FunctionalMaven.run(maven, project, "test", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD").succeeded().output

        assertContains(output, "lib surefire:test (default-test) of 3 tests discovered: skipped=3")
    }

    /** The list of loaded classes speaks for such a package, so an annotation no program can read is judged there too. */
    @Test
    fun `an edited class annotated in its class file only, in a package only an added source directory declares, runs only a test that read it`(@TempDir dir: File) {
        val project = generating(dir)
        val added = File(project, "lib/src/added/java/org/added").apply { mkdirs() }
        fun write(name: String, body: String) =
            File(added, "$name.java").writeText(mainClass("org.added", name, body).replace("public class", "@Marker public class"))
        File(added, "Marker.java").writeText("package org.added;\npublic @interface Marker { }\n")
        write("Idle", "return n * 2;")
        write("Seen", "return n * 2;")
        File(project, "lib/pom.xml").run {
            writeText(readText().replace("<sources>", "<sources><source>src/added/java</source>"))
        }
        writeFinder(project, "ReadsTest", "try (var file = getClass().getResourceAsStream(\"/org/added/Seen.class\")) { file.readAllBytes(); }")
        FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded()
        fun selecting() =
            FunctionalMaven.run(maven, project, "test", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD").succeeded().output

        write("Idle", "return n * 3;")
        assertContains(selecting(), "lib surefire:test (default-test) of 4 tests discovered: skipped=4")

        write("Seen", "return n * 3;")
        assertContains(selecting(), "Running dev.sample.lib.ReadsTest")
    }

    /** Started in a module's directory, Maven knows that module alone, and the map stays the root's. */
    @Test
    fun `an edited class annotated in its class file only runs the test that reads the root's build directory, from the module's directory too`(@TempDir dir: File) {
        val project = generating(dir)
        File(project, ".mvn").mkdirs()
        File(project, ".mvn/maven.config").writeText("")
        val marked = File(project, "lib/src/main/java/dev/sample/lib/Marked.java")
        fun write(body: String) = marked.writeText(mainClass("dev.sample.lib", "Marked", body).replace("public class", "@Marker public class"))
        File(marked.parentFile, "Marker.java").writeText("package dev.sample.lib;\npublic @interface Marker { }\n")
        write("return n * 2;")
        writeFinder(project, "ReadsTest", "try { java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(\"../target/contracts.txt\")); } catch (java.nio.file.NoSuchFileException none) { }")
        // Stands for what a goal of the build lists of the annotated classes.
        val list = File(project, "target/contracts.txt").apply { parentFile.mkdirs(); writeText("Marked 1\n") }
        FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded()

        // Gone as after a `clean`: one that is there runs every test as an untracked file does.
        assertTrue(list.delete())
        write("return n * 3;")
        val output = FunctionalMaven.run(maven, project, "test", "-f", "lib/pom.xml", "-Dyoriwake.select", "-Dyoriwake.base=HEAD").succeeded().output

        assertContains(output, "Running dev.sample.lib.ReadsTest")
        assertContains(output, "the map has no coverage for dev.sample.lib.Marked (it carries a class-level annotation)")
    }

    private fun writeFinder(project: File, name: String, body: String, module: String = "lib") {
        File(project, "$module/src/test/java/dev/sample/$module/$name.java")
            .writeText("package dev.sample.$module;\nclass $name {\n    @org.junit.jupiter.api.Test void finds() throws Exception { $body }\n}\n")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", name)
    }

    /** As one recorded before the list held the packages only generated sources declare: the map says which it speaks for. */
    @Test
    fun `a new class written into a generated package runs every test over a map whose list leaves the package out`(@TempDir dir: File) {
        val project = generating(dir)
        FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded()
        loadedScopes(project).single().run { writeText(readText().replace("org.gen\n", "")) }

        val (ran, output) = ranOverLater(project, "-pl", "lib")

        assertEquals(setOf("lib.AlphaTest", "lib.BetaTest", "lib.MadeTest"), ran, output)
        assertContains(output, "the map has no coverage for org.gen.Later (the map was recorded without it)")
    }

    /** JaCoCo watched no class of it, so nothing says which test asked for the new one. */
    @Test
    fun `a new class written into a generated package the build's own includes leave out runs every test`(@TempDir dir: File) {
        val project = generating(dir, agent = "<includes><include>dev.sample.app.*</include><include>dev.sample.lib.*</include></includes>")
        FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded()

        val (ran, output) = ranOverLater(project, "-pl", "lib")

        assertEquals(setOf("lib.AlphaTest", "lib.BetaTest", "lib.MadeTest"), ran, output)
        assertContains(output, "the map has no coverage for org.gen.Later (JaCoCo was not instrumenting it)")
    }

    @Test
    fun `a source in the default package leaves the list to speak for the generated package`(@TempDir dir: File) {
        val project = generating(dir)
        File(project, "lib/src/main/java/Top.java").writeText("public class Top { }\n")

        FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded()

        assertEquals(listOf(listOf("include\t*")), effectiveScopes(project))
        assertEquals(listOf("dev.sample.app", "dev.sample.lib", "org.gen"), loadedScopes(project).single().readLines())
    }

    @Test
    fun `an execution declined as it starts reports a generated package too`(@TempDir dir: File) {
        val project = generating(dir)
        File(project, "lib/src/test/resources/junit-platform.properties").run {
            parentFile.mkdirs()
            writeText("junit.jupiter.execution.parallel.enabled=true\n")
        }

        val output = FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] lib surefire:test (default-test) declined, ")
        assertEquals(mapOf("Alpha" to 2, "Beta" to 2, "Made" to 2), covered(project)["lib/jacoco"])
    }

    @Test
    fun `more packages than a command line may hold leave the scope as the sources declare it, with a warning`(@TempDir dir: File) {
        val project = generating(dir)
        // Classes unpacked into the output directory, as a shaded library's are.
        for (i in 1..120) File(project, "lib/src/main/resources/lib$i/${"long".repeat(10)}/Unpacked.class").run { parentFile.mkdirs(); writeBytes(byteArrayOf()) }

        val output = FunctionalMaven.run(maven, project, "test", "-pl", "lib").succeeded().output

        assertContains(output, "[yoriwake] lib: its compiled classes are in more packages than a command line may hold")
        assertEquals(listOf(listOf("include\tdev.sample.app.*", "include\tdev.sample.lib.*")), effectiveScopes(project))
    }

    @Test
    fun `includes the build sets are not widened, though they are the packages its sources declare`(@TempDir dir: File) {
        val project = generating(dir, agent = "<includes><include>dev.sample.app.*</include><include>dev.sample.lib.*</include></includes>")

        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Djacoco.haltOnFailure=false").succeeded()

        assertEquals(listOf(listOf("include\tdev.sample.app.*", "include\tdev.sample.lib.*")), effectiveScopes(project))
        assertEquals(mapOf("Alpha" to 2, "Beta" to 2), covered(project)["lib/jacoco"])
    }
}
