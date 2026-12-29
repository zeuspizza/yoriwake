package io.github.zeuspizza.yoriwake.maven

import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** `mvn yoriwake:changed-coverage`: one report for the reactor, by the maps of every Surefire and Failsafe execution. */
class ChangedCoverageFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun git(project: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    /** The claims about `Greeter.java`, one a line. */
    private fun claims(project: File): List<String> =
        File(project, "target/reports/yoriwake/changed-coverage.json").readText().substringAfter("Greeter.java").substringBefore("\"classes\"")
            .lines().filter { "\"state\"" in it }.map { it.trim().removeSuffix(",").substringBefore(", \"methods\"") }

    @Test
    fun `the goal reports and gates what no execution's test executes`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, ".gitignore").writeText("target/\n")
        git(project, "init", "-q", "-b", "main")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
        git(project, "checkout", "-q", "-b", "topic")
        val source = File(project, "lib/src/main/java/dev/demo/lib/Greeter.java")
        val before = source.readText()
        source.writeText(before.replaceFirst("        return ", "        if (name.isEmpty()) {\n            return null;\n        }\n        return ").also { check(it != before) })
        git(project, "commit", "-q", "-am", "a guard")
        val guard = source.readLines().indexOf("            return null;") + 1
        val report = arrayOf("yoriwake:changed-coverage", "-Dyoriwake.base=main")

        FunctionalMaven.run(maven, project, "verify", "-pl", "lib,app").succeeded()
        FunctionalMaven.run(maven, project, *report).succeeded()
        assertContains(claims(project), """{"state": "unjudged", "reason": "no-map", "atHead": false, "lines": "$guard"""", "other modules' tests were not recorded")

        val named = "-Dyoriwake.changedCoverage.executions=lib:default-test,app:default-test"
        val gate = "-Dyoriwake.maxUncoveredChangedLines=0"
        val failed = FunctionalMaven.run(maven, project, *report, named, gate)
        assertFalse(failed.exitCode == 0, failed.output)
        assertContains(failed.output, "lib/src/main/java/dev/demo/lib/Greeter.java:$guard (not-executed)")
        assertContains(claims(project), """{"state": "not-executed", "reason": null, "atHead": true, "lines": "$guard"""")
        assertContains(claims(project), """{"state": "executed", "reason": null, "atHead": true, "lines": "${guard - 1}"""")
        assertContains(File(project, "target/reports/yoriwake/changed-coverage.json").readText(), "app surefire:test (default-test)")
        FunctionalMaven.run(maven, project, *report, named, "-Dyoriwake.maxUncoveredChangedLines=1").succeeded()

        // Under a trusted-map list, this checkout's own maps are judged by, and one altered since is not.
        val list = File(dir, "trusted.tsv").apply { writeText("") }
        val trust = "-Dyoriwake.trustedMaps=${list.path}"
        assertFalse(FunctionalMaven.run(maven, project, *report, named, gate, trust).exitCode == 0)
        val lib = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        File(lib, "line-coverage.tsv").run { writeText(readText().replace("executed\tdev.demo.lib.Greeter\t", "unread\tdev.demo.lib.Greeter\t")) }
        FunctionalMaven.run(maven, project, *report, named, gate, trust).succeeded()
        assertContains(claims(project), """{"state": "unjudged", "reason": "map-unverified", "atHead": false, "lines": "$guard"""")

        FunctionalMaven.run(maven, project, "verify", "-Dsurefire.excludes=**/Slow*").succeeded()
        FunctionalMaven.run(maven, project, *report).succeeded()
        assertContains(claims(project), """{"state": "unjudged", "reason": "tests-filtered", "atHead": false, "lines": "$guard"""")

        File(project, ".yoriwake").deleteRecursively()
        val without = FunctionalMaven.run(maven, project, *report, named, gate).succeeded().output
        assertContains(without, "changed coverage was not judged")
        val refused = FunctionalMaven.run(maven, project, *report, "-Dyoriwake.maxUncoveredChangedLines=ten")
        assertEquals(1, refused.exitCode, refused.output)
        assertContains(refused.output, "-Dyoriwake.maxUncoveredChangedLines is 'ten'")
    }
}
