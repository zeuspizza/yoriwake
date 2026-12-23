package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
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
     * [read] the goals that read its file, [surefire] Surefire.
     */
    private fun reactor(dir: File, agent: String = "", read: String = "", surefire: String = ""): File {
        val project = File(dir, "reactor")
        fun write(path: String, text: String) = File(project, path).run { parentFile.mkdirs(); writeText(text) }
        fun execution(id: String, goal: String, configuration: String = "", phase: String? = null) =
            "<execution><id>$id</id>${phase?.let { "<phase>$it</phase>" }.orEmpty()}<goals><goal>$goal</goal></goals>" +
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
            "<value>COVEREDRATIO</value><minimum>0.50</minimum></limit></limits></rule></rules>"
        val own = arrayOf(
            execution("agent", "prepare-agent", agent), execution("report", "report", read, "verify"),
            execution("check", "check", read + rule, "verify"),
        )
        write(
            "pom.xml",
            """<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>
            <groupId>dev.sample</groupId><artifactId>reactor</artifactId><version>1</version><packaging>pom</packaging>
            <modules><module>lib</module><module>app</module><module>report</module></modules>
            <properties>
              <maven.compiler.release>17</maven.compiler.release>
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
            jacoco(
                *own, execution("integration-agent", "prepare-agent-integration"),
                execution("integration-report", "report-integration", phase = "verify"),
            ) + "<plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.5.6</version><executions><execution>" +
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
    private fun assertSameCoverage(project: File, vararg arguments: String): String {
        FunctionalMaven.run(maven, project, "verify", off, *arguments).succeeded()
        val without = covered(project)
        FunctionalMaven.run(maven, project, "clean", off).succeeded()
        assertTrue(File(project, ".yoriwake/yoriwake").listFiles().isNullOrEmpty())

        val output = FunctionalMaven.run(maven, project, "verify", *arguments).succeeded().output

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
}
