package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `mvn yoriwake:replay` and `mvn yoriwake:doctor -Dyoriwake.replay`: the replay of a reactor's own
 * history, each commit built by the Maven running the goal with the plugin and JaCoCo added, so the
 * commits from before the POM declared either are judged too.
 */
class ReplayFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    private fun commit(project: File, message: String): String {
        git(project, "add", "-A")
        git(project, "commit", "-q", "-m", message)
        return git(project, "rev-parse", "HEAD")
    }

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    /** The demo's `lib` and `app` (which runs no `Counter` code), its root POM's `<build>` as [build]. */
    private fun reactor(dir: File, build: String): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        File(project, "kotlin").deleteRecursively()
        File(project, "modp").deleteRecursively()
        File(project, "pom.xml").edit { pom ->
            pom.replace("    <module>kotlin</module>\n    <module>modp</module>\n", "")
                .replace(Regex("(?s)    <plugins>\n      <!-- The one entry.*?\n    </plugins>\n")) { build }
        }
        File(project, ".gitignore").writeText("target/\n.yoriwake/\n")
        git(project, "init", "-q")
    }

    private val adopted by lazy {
        Regex("(?s)    <plugins>\n      <!-- The one entry.*?\n    </plugins>\n").find(File(FunctionalMaven.demo, "pom.xml").readText())!!.value
    }

    /**
     * Five commits: two before the POM declared yoriwake or JaCoCo, the adoption, one that breaks
     * `lib`'s `CounterTest`, which no `app` test reaches, and one that edits `app`.
     */
    private fun history(dir: File): Pair<File, String> {
        val project = reactor(dir, "")
        commit(project, "a reactor without yoriwake")
        val counter = File(project, "lib/src/main/java/dev/demo/lib/Counter.java")
        counter.edit { it.replace("public class Counter {", "/** Doubles. */\npublic class Counter {") }
        commit(project, "counter documented")
        File(project, "pom.xml").edit { it.replace("  </build>", adopted + "  </build>") }
        commit(project, "yoriwake adopted")
        counter.edit { it.replace("return n * 2;", "return n + 2 + 1;") }
        val broke = commit(project, "counter broken")
        File(project, "app/src/main/java/dev/demo/app/App.java").edit { it.replace("\"app\"", "\"app\" ") }
        commit(project, "app edited")
        return project to broke
    }

    @Test
    fun `the doctor replays the history, judging the commits before adoption, and recommends in Maven's form`(@TempDir dir: File) {
        val (project, broke) = history(dir)
        val status = git(project, "status", "--porcelain", "--untracked-files=all")

        val result = FunctionalMaven.run(
            maven, project, "package", "-DskipTests", "yoriwake:doctor", "-Dyoriwake.replay", "-Dyoriwake.replay.commits=4", "-Dyoriwake.replay.yes",
        ).succeeded()

        val out = File(project, "target/yoriwake-replay")
        val rows = File(out, "replay.jsonl").readLines()
        // Step 0 is the first commit, which declares neither yoriwake nor JaCoCo.
        assertContains(rows[1], "\"state\":\"baseline\"", message = result.output)
        assertContains(rows[1], "\"trialState\":\"recorded\"", message = rows[1])
        val brokeRow = rows.single { "\"commit\":\"$broke\"" in it }
        assertContains(brokeRow, "\"class\":\"induced\",\"selected\":true", message = brokeRow)
        assertContains(brokeRow, "dev.demo:lib:maven-surefire-plugin:default-test", message = brokeRow)
        assertContains(brokeRow, "dev.demo:app:maven-surefire-plugin:default-test", message = brokeRow)
        val json = File(out, "replay.json").readText()
        assertContains(json, "\"inducedFailures\":1,\"inducedFailuresSelected\":1")
        assertContains(json, "\"maven\":")
        val table = File(out, "settings.md").readText()
        assertTrue(table.indexOf("| default |") in 0 until table.indexOf("| optimistic |"), table)
        assertContains(table, "narrowPlainRunners")
        assertContains(table, "does not leave out plain JUnit 4 classes")
        assertContains(result.output, "From a replay of this build's history")
        assertFalse("-Pyoriwake." in result.output.substringAfter("From a replay of this build's history"), result.output)
        assertEquals(status, git(project, "status", "--porcelain", "--untracked-files=all"), "the replay changed the checkout")
        assertEquals(1, git(project, "worktree", "list").lines().count { it.isNotBlank() }, "the replay left its worktree")
        // A replay asked for and refused is not answered by the table the one above left.
        val refused = FunctionalMaven.run(maven, project, "test-compile", "yoriwake:doctor", "-Dyoriwake.replay", "-Dyoriwake.replay.commits=201")
            .succeeded().output
        assertContains(refused, "the replay asked for did not finish")
        assertFalse("measured on" in refused, refused)
    }

    @Test
    fun `a large replay warns before its first full run, and one past the confirmation stops after it`(@TempDir dir: File) {
        val project = reactor(dir, adopted)
        commit(project, "a reactor")
        repeat(60) { git(project, "commit", "-q", "--allow-empty", "-m", "empty $it") }

        val result = FunctionalMaven.run(
            maven, project, "yoriwake:replay", "-Dyoriwake.replay.commits=60",
            environment = mapOf("YORIWAKE_REPLAY_CONFIRM_ABOVE_SECONDS" to "0"),
        )

        val output = result.output
        val warning = output.indexOf("[yoriwake] replay: warning: 60 commits is about 61 full runs")
        assertTrue(warning >= 0, output)
        assertTrue(warning < output.indexOf("[yoriwake] replay: step 0 took"), output)
        assertContains(output, "stopped after step 0")
        assertContains(output, "-Dyoriwake.replay.resume -Dyoriwake.replay.yes")
        assertEquals(1, result.exitCode, output)
    }

    @Test
    fun `asking for a number of commits and the whole history is refused before any build`(@TempDir dir: File) {
        val project = reactor(dir, adopted)
        commit(project, "a reactor")

        val result = FunctionalMaven.run(maven, project, "yoriwake:replay", "-Dyoriwake.replay.commits=5", "-Dyoriwake.replay.all")

        assertEquals(1, result.exitCode, result.output)
        assertContains(result.output, "-Dyoriwake.replay.all and -Dyoriwake.replay.commits ask for two different chains")
        assertFalse("replay: step 0" in result.output, result.output)
    }
}
