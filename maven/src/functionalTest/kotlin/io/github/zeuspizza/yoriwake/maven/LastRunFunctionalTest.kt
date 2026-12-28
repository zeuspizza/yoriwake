package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.report.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `raw/last-run.json` on Maven, of a Surefire and of a Failsafe execution. */
class LastRunFunctionalTest : SelectionFunctionalFixture() {

    private val thingTest = "[engine:junit-jupiter]/[class:acme.ThingTest]"

    private fun write(project: File, path: String, text: String) =
        File(project, path).apply { parentFile.mkdirs() }.writeText(text)

    private fun thing(project: File, value: String) =
        write(project, "src/main/java/acme/Thing.java", "package acme;\npublic class Thing {\n    public int one() { return $value; }\n}\n")

    /**
     * One module with a class and two unit tests, one of them reaching it, and an integration test.
     * A file under `script/`, outside the checkout, arms what a test does.
     */
    private fun recorded(dir: File): File = File(dir, "module").also { project ->
        val plugin = { name: String, more: String -> "<plugin><artifactId>maven-$name-plugin</artifactId><version>3.5.6</version>$more</plugin>" }
        write(
            project, "pom.xml",
            """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion><groupId>acme</groupId><artifactId>module</artifactId><version>1</version>
              <properties><maven.compiler.release>17</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>
              <dependencies><dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><version>5.13.3</version><scope>test</scope></dependency></dependencies>
              <build><plugins>
                ${plugin("surefire", "")}
                ${plugin("failsafe", "<executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions>")}
                <plugin><groupId>org.jacoco</groupId><artifactId>jacoco-maven-plugin</artifactId><version>0.8.13</version>
                  <executions><execution><goals><goal>prepare-agent</goal></goals></execution></executions></plugin>
                <plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId>
                  <version>${'$'}{yoriwake.version}</version><extensions>true</extensions></plugin>
              </plugins></build>
            </project>
            """.trimIndent(),
        )
        write(project, ".gitignore", "target/\n")
        thing(project, "1")
        val scripts = File(dir, "script").apply { mkdirs() }.invariantSeparatorsPath
        val on = { name: String -> "java.nio.file.Files.exists(java.nio.file.Path.of(\"$scripts/$name\"))" }
        write(
            project, "src/test/java/acme/ThingTest.java",
            """
            package acme;
            import org.junit.jupiter.api.*;
            @TestMethodOrder(MethodOrderer.MethodName.class)
            class ThingTest {
                @BeforeAll static void setUp() { if (${on("setup")}) throw new IllegalStateException("no"); }
                @Test void aReaches() { Assertions.assertEquals(1, new Thing().one()); }
                @Test void bHalts() throws Exception {
                    Assertions.assertEquals(1, new Thing().one());
                    if (${on("halt")}) Runtime.getRuntime().halt(1);
                    if (java.nio.file.Files.deleteIfExists(java.nio.file.Path.of("$scripts/once"))) throw new IllegalStateException("once");
                }
            }
            """.trimIndent(),
        )
        write(
            project, "src/test/java/acme/ThingIT.java",
            "package acme;\nclass ThingIT {\n    @org.junit.jupiter.api.Test void it() throws Exception { if (${on("it")} || java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(\"$scripts/itOnce\"))) throw new IllegalStateException(\"no\"); " +
                "org.junit.jupiter.api.Assertions.assertEquals(1, new Thing().one()); }\n}\n",
        )
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a module")
        mvn(project, "verify").succeeded()
    }

    private fun arm(dir: File, vararg names: String) {
        File(dir, "script").listFiles()!!.forEach(File::delete)
        names.forEach { File(dir, "script/$it").writeText("") }
    }

    private fun mvn(project: File, vararg arguments: String) = FunctionalMaven.run(maven, project, *arguments)

    @Suppress("UNCHECKED_CAST")
    private fun lastRun(project: File, plugin: String = "surefire"): Map<String, Any?> {
        val map = File(project, ".yoriwake/yoriwake").listFiles()!!.single { "maven-$plugin-plugin" in it.name }
        return Json.parse(File(map, "raw/last-run.json").readText()) as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.failures() = get("failures") as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.incomplete() = (get("incomplete") as List<Map<String, Any?>>).map { it["kind"] }

    private val select = arrayOf("-Dyoriwake.select", "-Dyoriwake.base=HEAD")

    @Test
    fun `a failing test, a failing set-up and a halted test are linked to the change`(@TempDir dir: File) {
        val project = recorded(dir)
        thing(project, "2 - 0")

        assertTrue(mvn(project, "test", *select).exitCode != 0)
        val run = lastRun(project)
        assertEquals(listOf("select", true, true), listOf("kind", "changeSet", "complete").map(run::get), run.toString())
        assertEquals(listOf("$thingTest/[method:aReaches()]", "$thingTest/[method:bHalts()]"), run.failures().map { it["id"] })
        val first = run.failures().first()
        assertEquals(listOf("coverage", null, "SUCCESSFUL"), listOf("link", "linkUnjudged", "outcomeAtCapture").map(first::get))
        assertEquals(listOf(mapOf("name" to "acme.Thing", "file" to "src/main/java/acme/Thing.java")), first["changedClasses"])

        thing(project, "2 - 1")
        arm(dir, "setup")
        assertTrue(mvn(project, "test", *select).exitCode != 0)
        assertEquals(listOf(listOf(thingTest, "container", "coverage")), lastRun(project).failures().map { listOf(it["id"], it["type"], it["link"]) })

        // No assertion failed, which Surefire words in another way.
        assertEquals(true, lastRun(project)["complete"], lastRun(project)["incomplete"].toString())

        arm(dir, "halt")
        assertTrue(mvn(project, "test", *select).exitCode != 0)
        val halted = lastRun(project)
        assertEquals(listOf("jvm-did-not-finish"), halted.incomplete())
        assertEquals(
            listOf(listOf("$thingTest/[method:bHalts()]", "DID_NOT_FINISH", "coverage")),
            halted.failures().map { listOf(it["id"], it["outcome"], it["link"]) },
        )

        // Its test JVM left no word of what its tests declare.
        assertEquals("declarations-not-read", halted.failures().single()["linkUnjudged"])

        // A class no test recorded, beside the one the failing tests ran.
        arm(dir)
        thing(project, "2 - 0")
        write(project, "src/main/java/acme/Unseen.java", "package acme;\npublic class Unseen { public int two() { return 2; } }\n")
        assertTrue(mvn(project, "test", *select).exitCode != 0)
        assertEquals(setOf<Any?>("coverage" to "changed-class-not-recorded"), lastRun(project).failures().map { it["link"] to it["linkUnjudged"] }.toSet())
    }

    @Suppress("UNCHECKED_CAST")
    private fun status(project: File, plugin: String = "surefire") = lastRun(project, plugin)["status"] as Map<String, Any?>

    @Test
    fun `a run says what kind it was, and a filter given for it is none of the POM's`(@TempDir dir: File) {
        val project = recorded(dir)
        fun told(plugin: String = "surefire") = listOf("kind", "taskPassed").map(status(project, plugin)::get)
        assertEquals(listOf<Any?>("full-run", true), told(), status(project).toString())

        thing(project, "2 - 1")
        mvn(project, "verify", *select).succeeded()
        assertEquals(listOf<Any?>("safe-selection", true), told(), status(project).toString())
        assertEquals(listOf<Any?>("safe-selection", true), told("failsafe"), status(project, "failsafe").toString())

        mvn(project, "test", *select, "-Dtest=ThingTest").succeeded()
        assertEquals(listOf<Any?>("filtered", false), told(), status(project).toString())

        mvn(project, "test", *select, "-Dyoriwake.mode=optimistic").succeeded()
        assertEquals(listOf<Any?>("bypass", false), told(), status(project).toString())

        write(project, ".mvn/maven.config", "-DexcludedGroups=slow\n")
        mvn(project, "test", *select).succeeded()
        assertEquals(listOf<Any?>("filtered", false), told(), status(project).toString())
        File(project, ".mvn/maven.config").delete()

        File(project, "pom.xml").edit { it.replaceFirst("<version>3.5.6</version>", "<version>3.5.6</version><configuration><excludedGroups>\${tags}</excludedGroups></configuration>")
            .replaceFirst("<properties>", "<properties><tags>slow</tags>") }
        mvn(project, "test").succeeded()
        assertEquals(listOf<Any?>("full-run", true), told(), status(project).toString())
        mvn(project, "test", "-Dtags=quick").succeeded()
        assertEquals(listOf<Any?>("filtered", false), told(), status(project).toString())
    }

    @Test
    fun `a filter or a switch that this machine's settings give is none of the POM's`(@TempDir dir: File) {
        val project = recorded(dir)
        fun with(properties: String) = File(dir, "global.xml").apply {
            writeText(
                "<settings><profiles><profile><id>mine</id><properties>$properties</properties></profile></profiles>" +
                    "<activeProfiles><activeProfile>mine</activeProfile></activeProfiles></settings>",
            )
        }.path
        fun told(plugin: String = "surefire") = listOf("kind", "taskPassed").map(status(project, plugin)::get)
        thing(project, "2 - 1")

        mvn(project, "test", *select, "-gs", with("<excludedGroups>slow</excludedGroups>")).succeeded()
        assertEquals(listOf<Any?>("filtered", false), told(), status(project).toString())
        assertTrue("excludedGroups=slow in a profile of settings.xml" in status(project)["statement"].toString(), status(project).toString())

        mvn(project, "test", *select, "-gs", with("<unrelated>slow</unrelated>")).succeeded()
        assertEquals(listOf<Any?>("safe-selection", true), told(), status(project).toString())

        val answers = File(dir, "answers").apply { mkdirs() }
        mvn(project, "verify", *select, "-D${io.github.zeuspizza.yoriwake.gradle.report.RunAnswers.PROPERTY}=${answers.path}", "-gs", with("<skipITs>true</skipITs>")).succeeded()
        val said = answers.walkTopDown().filter(File::isFile).joinToString("\n") { it.readText() }
        assertTrue("switched-off" in said && "skipITs in a profile of settings.xml" in said, said)
    }

    /** Fails, and leaves the next JVM an option it does not know: it ends before any agent starts in it. */
    private fun lastJvm(project: File, name: String, options: File) = write(
        project, "src/test/java/acme/$name.java",
        "package acme;\nclass $name {\n    @org.junit.jupiter.api.Test void fails() throws Exception {\n" +
            "        java.nio.file.Files.writeString(java.nio.file.Path.of(\"${options.invariantSeparatorsPath}\"), \"-XX:NoSuchOption=1\\n\");\n" +
            "        throw new IllegalStateException(\"a failure of its own\");\n    }\n}\n",
    )

    @Test
    fun `a test JVM that dies before the agent starts leaves no list complete, beside a failure of another`(@TempDir dir: File) {
        val options = File(dir, "vm.options").apply { writeText("-Dfine=1\n") }
        val project = recorded(dir)
        File(project, "pom.xml").edit {
            it.replace(
                "<version>3.5.6</version>",
                "<version>3.5.6</version><configuration><reuseForks>false</reuseForks><runOrder>alphabetical</runOrder>" +
                    "<argLine>@{argLine} -XX:VMOptionsFile=${options.invariantSeparatorsPath}</argLine></configuration>",
            )
        }
        fun assertIncomplete(plugin: String) {
            val run = lastRun(project, plugin)
            assertEquals(1, run.failures().size, "two JVMs ran, so none died: $run")
            assertEquals(listOf("task-failed"), run.incomplete())
        }

        listOf("AFirstTest", "ASecondTest").forEach { lastJvm(project, it, options) }
        for (flags in listOf(emptyList(), listOf("-Dmaven.test.failure.ignore"))) {
            options.writeText("-Dfine=1\n")
            assertTrue(mvn(project, "test", *flags.toTypedArray()).exitCode != 0, "$flags")
            assertIncomplete("surefire")
        }

        listOf("AFirstTest", "ASecondTest").forEach { File(project, "src/test/java/acme/$it.java").delete() }
        listOf("AFirstIT", "ASecondIT").forEach { lastJvm(project, it, options) }
        options.writeText("-Dfine=1\n")
        assertTrue(mvn(project, "clean", "verify").exitCode != 0)
        assertIncomplete("failsafe")
    }

    @Test
    fun `a rerun that passes says so, and Failsafe's failure is listed though its goal passes`(@TempDir dir: File) {
        val project = recorded(dir)
        arm(dir, "once", "it")

        assertTrue(mvn(project, "verify", "-Dsurefire.rerunFailingTestsCount=1").exitCode != 0)

        val unit = lastRun(project)
        assertEquals(listOf("$thingTest/[method:bHalts()]" to true), unit.failures().map { it["id"] to it["passedOnRetry"] })
        assertEquals(true, unit["complete"], unit["incomplete"].toString())
        val integration = lastRun(project, "failsafe")
        assertEquals(listOf("[engine:junit-jupiter]/[class:acme.ThingIT]/[method:it()]"), integration.failures().map { it["id"] })
        assertEquals(true, integration["complete"], integration["incomplete"].toString())

        // `integration-test` passes, and `verify` fails the build over the flake.
        arm(dir, "itOnce")
        assertTrue(mvn(project, "verify", "-Dfailsafe.rerunFailingTestsCount=1", "-Dfailsafe.failOnFlakeCount=1").exitCode != 0)
        assertEquals(listOf<Any?>(false), lastRun(project, "failsafe").failures().map { it["passedOnRetry"] })
    }
}
