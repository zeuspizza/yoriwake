package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `mvn yoriwake:survey` and `mvn yoriwake:rank`: one report per execution, from the map it left. */
class MapReportFunctionalTest : SelectionFunctionalFixture() {

    private fun report(project: File, module: String, kind: String, name: String = "default-test.md") =
        File(project, "$module/target/reports/yoriwake/$kind/$name").readText()

    /** Failsafe runs a class of its own in `app`, under an execution of the same id as another's of Surefire. */
    private fun withIntegrationTest(project: File) {
        intoPom(
            project, "app",
            "<build><plugins>" +
                "<plugin><artifactId>maven-surefire-plugin</artifactId><executions><execution><id>both</id><goals><goal>test</goal></goals></execution></executions></plugin>" +
                "<plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.5.6</version>" +
                "<executions><execution><id>both</id><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions></plugin>" +
                "</plugins></build>",
        )
        File(project, "app/src/test/java/dev/demo/app/AppIT.java").writeText(
            """
            package dev.demo.app;
            import org.junit.jupiter.api.Test;
            class AppIT { @Test void starts() throws Exception { Thread.sleep(300); new App(); } }
            """.trimIndent(),
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "an integration test")
    }

    @ParameterizedTest
    @MethodSource("versions")
    fun `each execution has both reports, from a map they leave alone`(version: String, @TempDir dir: File) {
        val project = committed(dir)
        FunctionalMaven.run(version, project, "verify").succeeded()
        val maps = File(project, ".yoriwake")
        fun mapFiles() = maps.walkTopDown().filter(File::isFile).associate { it.relativeTo(maps).path to it.readBytes().toList() }
        val before = mapFiles()
        File(project, "lib/target/surefire-reports").deleteRecursively()

        val output = FunctionalMaven.run(version, project, "yoriwake:survey", "yoriwake:rank").succeeded().output

        for (module in listOf("lib", "app")) {
            assertContains(output, "[yoriwake] $module surefire:test (default-test): survey written to ")
            assertContains(output, "[yoriwake] $module surefire:test (default-test): ranking written to ")
        }
        assertEquals(before, mapFiles())
        assertFalse(File(project, "lib/target/surefire-reports").exists(), "a report ran the tests")
        val survey = report(project, "lib", "survey")
        assertContains(survey, "| `dev.demo.lib.Counter` | `dev.demo.lib.CounterTest.")
        assertFalse("| `dev.demo.lib.CounterTest` |" in survey, survey)
        assertFalse("not compiled here" in survey, survey)
        assertContains(survey, "`-Dyoriwake.isolatedCapture`")
        assertContains(report(project, "lib", "rank"), "| `dev.demo.lib.GreeterTest` |")
    }

    @Test
    fun `Surefire's and Failsafe's execution of one id each keep a report, and one can be picked`(@TempDir dir: File) {
        val project = committed(dir)
        withIntegrationTest(project)
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app").succeeded()

        FunctionalMaven.run(maven, project, "yoriwake:rank", "-pl", "lib,app", "-Dyoriwake.execution=both", "-Dyoriwake.top=1").succeeded()

        assertContains(report(project, "app", "rank", "failsafe-both.md"), "| `dev.demo.app.AppIT.starts()` |")
        assertFalse("AppIT" in report(project, "app", "rank", "surefire-both.md"))
        assertFalse(File(project, "app/target/reports/yoriwake/rank/default-test.md").exists())
        assertFalse(File(project, "lib/target/reports").exists())
    }

    @Test
    fun `a failure of the last run is listed`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello, \"", "\"Bye, \"") }
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").also { assertTrue(it.exitCode != 0, it.output) }

        FunctionalMaven.run(maven, project, "yoriwake:rank", "-pl", "lib").succeeded()

        val lists = report(project, "lib", "rank").split("## Tests that failed\n")
        assertEquals(2, lists.size)
        assertTrue(Regex("""\| `dev\.demo\.lib\.GreeterTest\.[^`]+` \| failed \|""").containsMatchIn(lists[1]), lists[1])
    }

    @Test
    fun `no map, a declined execution and an unknown count are each named`(@TempDir dir: File) {
        val project = committed(dir)

        val none = FunctionalMaven.run(maven, project, "yoriwake:survey", "-pl", "lib").succeeded().output
        assertContains(none, "[yoriwake] lib surefire:test (default-test): nothing to list, no-map: there is no map yet. Run `mvn verify` to record one.")

        val counted = FunctionalMaven.run(maven, project, "yoriwake:rank", "-pl", "lib", "-Dyoriwake.top=0")
        assertTrue(counted.exitCode != 0, counted.output)
        assertContains(counted.output, "-Dyoriwake.top=0 is not a number of rows")

        intoPom(
            project, "lib",
            "<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration><forkCount>0</forkCount></configuration></plugin></plugins></build>",
        )
        val declined = FunctionalMaven.run(maven, project, "yoriwake:survey", "yoriwake:rank", "-pl", "lib").succeeded().output
        val token = Regex("nothing to list, ([a-z-]+): yoriwake declined this task").findAll(declined).map { it.groupValues[1] }.toList()
        assertEquals(2, token.size, declined)
        assertContains(report(project, "lib", "rank", "default-test.json"), "\"status\": \"${token.first()}\"")
    }

    companion object {
        @JvmStatic
        fun versions() = FunctionalMaven.MATRIX
    }
}
