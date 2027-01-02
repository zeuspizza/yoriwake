package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** The sample's git hooks on the sample itself, with the build's own wrapper. */
@DisabledOnOs(OS.WINDOWS, disabledReason = "git starts a copied hook by its executable bit")
class CommitHooksFunctionalTest : ReplayFunctionalTestSupport() {

    private class Ended(val exit: Int, val output: String)

    private val running = mapOf("YORIWAKE_HOOK" to "run")

    private fun run(where: File, vararg command: String, env: Map<String, String> = emptyMap()): Ended {
        val output = File(where.parentFile, "output.txt")
        val process = ProcessBuilder(*command).directory(where).redirectErrorStream(true).redirectOutput(output)
            .apply { environment() += env }.start()
        process.outputStream.close()
        check(process.waitFor(10, TimeUnit.MINUTES)) { process.destroyForcibly(); output.readText() }
        return Ended(process.exitValue(), output.readText())
    }

    private fun hooked(repo: File, vararg arguments: String, env: Map<String, String> = emptyMap()) =
        run(repo, "git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false", *arguments, env = env)

    private fun done(repo: File, vararg arguments: String): String =
        hooked(repo, *arguments).also { assertEquals(0, it.exit, it.output) }.output.trim()

    /** The recorded sample with the hook [name], taking the plugin as this suite publishes it. */
    private fun recorded(dir: File, name: String): File {
        val sample = File("../samples/demo").absoluteFile
        val files = (File(sample, "src").walk().filter(File::isFile) + File(sample, "build.gradle.kts") + File(sample, "settings.gradle.kts"))
            .associate { it.relativeTo(sample).invariantSeparatorsPath to it.readText() }.toMutableMap()
        fun replace(path: String, from: String, to: String) { files[path] = files.getValue(path).also { check(from in it) { "$path lacks $from" } }.replace(from, to) }
        replace("build.gradle.kts", "0.1.0-SNAPSHOT", version)
        replace("settings.gradle.kts", "mavenLocal()", "maven { url = uri(\"${File(localRepository).toURI()}\") }")
        val repo = repository(dir, *files.toList().toTypedArray())
        run(repo, "./gradlew", "--no-watch-fs", "test").let { assertEquals(0, it.exit, it.output) }
        File(repo, "build/test-results").deleteRecursively()
        File(repo, ".git/hooks/$name").apply { parentFile.mkdirs(); writeText(File(sample, "hooks/$name").readText()); setExecutable(true) }
        return repo
    }

    private fun gamma(repo: File, twice: String) {
        val source = File(repo, "src/main/java/dev/demo/Gamma.java")
        source.writeText(source.readText().replace(Regex("(twice\\(int n\\) \\{\\s+return )[^;]+;"), "$1$twice;"))
        done(repo, "add", ".")
    }

    @Test
    fun `a commit lists its tests, runs them when asked to, and is refused for one that fails`(@TempDir dir: File) {
        val repo = recorded(dir, "pre-commit")

        gamma(repo, "n + n")
        val listed = hooked(repo, "commit", "-qm", "listed")
        assertEquals(0, listed.exit, listed.output)
        assertContains(listed.output, Regex("""\[yoriwake] :test: \d+ of \d+ known tests related\n"""))
        assertContains(listed.output, "[yoriwake]     dev.demo.GammaTest: 6 (")
        assertContains(listed.output, "[yoriwake] run: ./gradlew :test -Pyoriwake.select -Pyoriwake.base=HEAD\n")
        assertEquals(emptySet(), ranTests(repo))

        gamma(repo, "2 * n")
        val green = hooked(repo, "commit", "-qm", "green", env = running)
        assertEquals(0, green.exit, green.output)
        assertContains(ranTests(repo), "dev.demo.GammaTest")

        gamma(repo, "3 * n")
        val head = done(repo, "rev-parse", "HEAD")
        val red = hooked(repo, "commit", "-qm", "red", env = running)
        assertEquals(1, red.exit, red.output)
        assertContains(red.output, "GammaTest > doubles() FAILED")
        assertEquals(head, done(repo, "rev-parse", "HEAD"))
    }
}
