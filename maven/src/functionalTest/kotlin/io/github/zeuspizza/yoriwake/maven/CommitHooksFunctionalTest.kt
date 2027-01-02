package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The sample's git hooks and `yoriwake:related`, through real commits and a push. */
@DisabledOnOs(OS.WINDOWS, disabledReason = "the wrapper this writes is a shell script")
class CommitHooksFunctionalTest {

    private class Ended(val exit: Int, val output: String)

    private fun git(project: File, vararg arguments: String, env: Map<String, String> = emptyMap()): Ended {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).apply { environment() += env }.start()
        val output = process.inputStream.bufferedReader().readText()
        return Ended(process.waitFor(), output)
    }

    private fun done(project: File, vararg arguments: String) =
        git(project, *arguments).also { check(it.exit == 0) { "git ${arguments.toList()} failed:\n${it.output}" } }.output.trim()

    private fun edit(project: File, path: String, from: String, to: String) =
        File(project, path).run { writeText(readText().also { check(from in it) }.replaceFirst(from, to)) }

    private val running = mapOf("YORIWAKE_HOOK" to "run")
    private val greeter = "lib/src/main/java/dev/demo/lib/Greeter.java"

    @Test
    fun `the hooks list and run the tests a change reaches, and a failing one refuses it`(@TempDir dir: File) {
        val project = FunctionalMaven.copy(FunctionalMaven.demo, dir)
        File(project, ".gitignore").writeText("target/\n.yoriwake/\n")
        FunctionalMaven.wrapper(FunctionalMaven.MATRIX[1], project)
        done(project, "init", "-q", "-b", "main")
        done(project, "add", "."); done(project, "commit", "-q", "-m", "demo")
        done(dir, "init", "-q", "--bare", "remote.git")
        done(project, "remote", "add", "origin", File(dir, "remote.git").path); done(project, "push", "-q", "origin", "main")
        FunctionalMaven.run(FunctionalMaven.MATRIX[1], project, "verify").succeeded()
        for (name in listOf("pre-commit", "pre-push")) File(project, "hooks/$name").copyTo(File(project, ".git/hooks/$name")).setExecutable(true)

        edit(project, greeter, "{", "{\n    static int added() { return 1; }\n")
        done(project, "add", ".")
        val listed = git(project, "commit", "-q", "-m", "covered")
        assertEquals(0, listed.exit, listed.output)
        assertContains(listed.output, "dev.demo.lib.GreeterTest")
        assertFalse("CounterTest" in listed.output, listed.output)
        assertEquals(1, Regex("""\[yoriwake] run: \./mvnw verify -Dyoriwake\.select -Dyoriwake\.base=HEAD\n""").findAll(listed.output).count(), listed.output)

        edit(project, "README.md", "\n", "\nmore\n")
        done(project, "add", "."); done(project, "commit", "-q", "--no-verify", "-m", "docs")
        val remote = done(project, "rev-parse", "origin/main")
        val pushed = git(project, "push", "-q", "origin", "main", env = running)
        assertEquals(0, pushed.exit, pushed.output)
        assertContains(pushed.output, "-Dyoriwake.base=$remote")
        assertContains(pushed.output, "dev.demo.lib.GreeterTest")

        edit(project, "lib/src/test/java/dev/demo/lib/GreeterTest.java", "assertEquals(", "org.junit.jupiter.api.Assertions.fail(\"red\"); assertEquals(")
        done(project, "add", ".")
        val head = done(project, "rev-parse", "HEAD")
        val refused = git(project, "commit", "-q", "-m", "red", env = running)
        assertEquals(1, refused.exit, refused.output)
        assertContains(refused.output, "There are test failures")
        assertEquals(head, done(project, "rev-parse", "HEAD"))

        // Its exit code says nothing any more, so the hook does not ask for it.
        File(project, ".mvn/maven.config").apply { parentFile.mkdirs(); writeText("-Dmaven.test.failure.ignore=true\n") }
        done(project, "add", ".")
        val ignoring = git(project, "commit", "-q", "-m", "red", env = running)
        assertEquals(1, ignoring.exit, ignoring.output)
        assertContains(ignoring.output, "the build would not say that one failed")
    }
}
