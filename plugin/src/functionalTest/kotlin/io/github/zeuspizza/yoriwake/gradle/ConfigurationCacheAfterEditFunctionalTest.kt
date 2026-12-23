package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * After an edit the configuration cache keeps its entry where the entry does not depend on the edit,
 * and a build that reused one records as one configured afresh.
 */
class ConfigurationCacheAfterEditFunctionalTest : FunctionalTestSupport() {

    private val libClass = "lib/src/main/java/dev/lib/Lib.java"
    private val alpha = "app/${oneClass.first}"
    private val alphaTest = "app/${oneTest.first}"
    private val beta = "app/${secondClass.first}"
    private val extra = "app/src/main/java/dev/sample/Extra.java"

    /** Two modules, `app` on `lib`, with a test for each of the three classes; committed on `main`. */
    private fun twoModules(dir: File, commit: (File) -> Unit = ::committed) {
        build(
            dir,
            "lib/build.gradle.kts" to minimalBuild,
            libClass to lib("return 1;"),
            "app/build.gradle.kts" to minimalBuild + "\ndependencies { implementation(project(\":lib\")) }\n" +
                // A JVM each: an edit selects the tests of its class alone.
                "tasks.test { setForkEvery(1) }\n",
            alpha to oneClass.second,
            beta to secondClass.second,
            alphaTest to oneTest.second,
            "app/${secondTest.first}" to secondTest.second,
            "app/src/test/java/dev/sample/LibTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class LibTest {
                    @Test void passes() { assertEquals(1, new dev.lib.Lib().one()); }
                }
            """.trimIndent(),
            "app/${classOrderByName.first}" to classOrderByName.second,
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"lib\", \"app\")\n")
        commit(dir)
    }

    private fun lib(body: String) = "package dev.lib;\npublic class Lib { public int one() { $body } }\n"

    private fun alphaIs(dir: File, body: String, beside: String = "") =
        File(dir, alpha).writeText("package dev.sample;\npublic class Alpha { public int twice(int n) { $body } }\n$beside")

    /** Runs [arguments] and checks what Gradle says it did with the entry. */
    private fun run(dir: File, entry: String, step: String, vararg arguments: String, fails: Boolean = false): String {
        File(dir, "app/build/test-results").deleteRecursively()
        val runner = runner(dir, *arguments)
        val output = (if (fails) runner.buildAndFail() else runner.build()).output
        val said = output.lines().filter { "onfiguration cache" in it }
        assertEquals(entry, Regex("Configuration cache entry (stored|reused)").find(output)?.groupValues?.get(1), "$step: $said")
        return output
    }

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    /** Each path of the map's working-tree snapshot to its content's digest, or to its state where it has none. */
    private fun snapshot(dir: File): Map<String, String> =
        File(mapDir(dir), WorkingTree.SNAPSHOT_FILE).readLines().drop(1).dropLast(1).map { it.split('\t') }
            .associate { it.last() to if (it[0] == "F") it[3] else it[0] }

    private fun digest(file: File) =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    /** What the map says, without what differs between two recordings of one tree. */
    private fun recorded(dir: File): Map<String, Any> =
        listOf(
            AgentContract.COVERAGE_FILE, AgentContract.CAPTURE_COMMIT_FILE, AgentContract.SCOPE_FILE,
            AgentContract.EFFECTIVE_SCOPE_FILE, AgentContract.LOADED_FILE,
        ).associateWith { name ->
            File(mapDir(dir), name).readLines()
                // Without how long each test took.
                .map { line -> if (name == AgentContract.COVERAGE_FILE) line.split('\t').filterIndexed { i, _ -> i != 1 }.joinToString("\t") else line }
                .sorted()
        } + mapOf("snapshot" to snapshot(dir))

    private fun runWithoutTheCache(dir: File, vararg arguments: String) {
        File(dir, "app/build/test-results").deleteRecursively()
        runner(dir).withArguments(*arguments, "--no-configuration-cache", "--stacktrace", "--no-watch-fs").run()
    }

    @Test
    fun `a build without a test task keeps its entry over an edit and drops it with a package`(@TempDir dir: File) {
        twoModules(dir)
        run(dir, "stored", "first", ":app:assemble")
        alphaIs(dir, "return n + n;")
        run(dir, "reused", "an edited method", ":app:assemble")
        File(dir, extra).writeText("package dev.sample;\nclass Extra { }\n")
        run(dir, "reused", "a new class in a known package", ":app:assemble")
        File(dir, extra).writeText("package org.extra;\nclass Extra { }\n")
        run(dir, "stored", "a changed package line", ":app:assemble")
        File(dir, extra).writeText("class Extra { }\n")
        run(dir, "stored", "a first class in the default package", ":app:assemble")
        File(dir, extra).delete()
        run(dir, "stored", "its only class deleted", ":app:assemble")
    }

    @Test
    fun `a recording that reuses its entry after an edit records the tree the tests see`(@TempDir dir: File) {
        twoModules(dir)
        run(dir, "stored", "first", ":app:test")
        fun recordedAs(entry: String, step: String, vararg changed: String) {
            run(dir, entry, step, ":app:test")
            assertEquals(changed.associateWith { digest(File(dir, it)) }, snapshot(dir).filterKeys { it in changed }, step)
        }

        alphaIs(dir, "return n + n;")
        recordedAs("reused", "a first edit", alpha)
        alphaIs(dir, "return 2 * n;")
        recordedAs("reused", "a second edit", alpha)
        File(dir, alphaTest).appendText("\n// edited\n")
        recordedAs("reused", "an edited test", alpha, alphaTest)
        File(dir, extra).writeText("package dev.sample;\nclass Extra { }\n")
        recordedAs("reused", "a new class in a known package", alpha, alphaTest, extra)
        git(dir, "add", ".")
        recordedAs("reused", "the edits staged", alpha, alphaTest, extra)
        File(dir, extra).writeText("package dev.sample;\nclass Extra { int n; }\n")
        recordedAs("reused", "a staged file edited again", alpha, alphaTest, extra)
        val reused = recorded(dir)
        runWithoutTheCache(dir, ":app:test", "--rerun")
        assertEquals(recorded(dir), reused, "the reused entry's map is not the one a build without the cache writes")

        git(dir, "rm", "-q", "-f", extra)
        File(dir, "app/${secondTest.first}").delete()
        File(dir, beta).delete()
        run(dir, "reused", "a deleted class", ":app:test")
        assertEquals("D", snapshot(dir)[beta])
        assertFalse(extra in snapshot(dir))
    }

    @Test
    fun `a recording stores a new entry for a package, a commit and a branch`(@TempDir dir: File) {
        twoModules(dir)
        run(dir, "stored", "first", ":app:test")
        File(dir, extra).writeText("package dev.sample;\nclass Extra { }\n")
        run(dir, "reused", "a new class in a known package", ":app:test")

        File(dir, extra).writeText("package org.extra;\nclass Extra { }\n")
        assertContains(run(dir, "stored", "a changed package line", ":app:test"), "includes=[dev.lib.*, dev.sample.*, org.extra.*] ")
        File(dir, extra).delete()
        assertContains(run(dir, "stored", "the package gone", ":app:test"), "includes=[dev.lib.*, dev.sample.*] ")

        alphaIs(dir, "return n + n;")
        commit(dir, "an edit")
        run(dir, "stored", "a commit", ":app:test")
        assertEquals(head(dir), File(mapDir(dir), AgentContract.CAPTURE_COMMIT_FILE).readText().trim())
        git(dir, "checkout", "-q", "-b", "older", "HEAD~1")
        run(dir, "stored", "another branch", ":app:test")
        assertEquals(head(dir), File(mapDir(dir), AgentContract.CAPTURE_COMMIT_FILE).readText().trim())
    }

    private fun head(dir: File): String =
        ProcessBuilder("git", "rev-parse", "HEAD").directory(dir).start().inputStream.bufferedReader().readText().trim()

    /** `lib` as a submodule: git names the whole of it as one path, however many of its files changed. */
    @Test
    fun `an edit inside a submodule is seen on a reused entry`(@TempDir dir: File) {
        twoModules(dir) {
            File(dir, ".gitmodules").writeText("[submodule \"lib\"]\n\tpath = lib\n\turl = ./lib\n")
            File(dir, "lib/.gitignore").writeText("build/\n")
            git(File(dir, "lib"), "init")
            commit(File(dir, "lib"), "lib")
            committed(dir)
        }
        fun libIs(body: String) = File(dir, libClass).writeText(lib(body))

        run(dir, "stored", "first", ":app:test")
        libIs("return 2 - 1;")
        run(dir, "reused", "a recording after an edit", ":app:test")
        libIs("return 2;")
        assertContains(run(dir, "reused", "a recording after a break", ":app:test", fails = true), "LibTest > passes() FAILED")
        git(File(dir, "lib"), "checkout", "-q", "--", ".")
        File(dir, "lib/src/main/java/dev/lib/Other.java").writeText("package org.other;\nclass Other { }\n")
        assertContains(run(dir, "stored", "a new package", ":app:test"), "org.other.*")
    }

    @Test
    fun `a recording without a repository says what git could not answer`(@TempDir dir: File) {
        twoModules(dir) { }

        val output = run(dir, "stored", "first", ":app:test", ":app:yoriwakeAuditTest")

        assertContains(output, "git diff --name-only --no-renames --ignore-submodules=none --relative -z HEAD could not answer")
        assertContains(output, "git-unavailable")
        assertFalse(File(mapDir(dir), WorkingTree.SNAPSHOT_FILE).exists())
        alphaIs(dir, "return n + n;")
        assertContains(run(dir, "reused", "an edit", ":app:test", ":app:yoriwakeAuditTest"), "git-unavailable")
        committed(dir)
        run(dir, "stored", "git answers", ":app:test")
        assertEquals(head(dir), File(mapDir(dir), AgentContract.CAPTURE_COMMIT_FILE).readText().trim())
    }

    @Test
    fun `an included build's tests are scoped to its own packages`(@TempDir dir: File) {
        val inc = File(dir, "inc").apply { mkdirs() }
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)
        build(
            inc, "build.gradle.kts" to minimalBuild,
            "src/main/java/org/inc/Inc.java" to "package org.inc;\npublic class Inc { public int one() { return 1; } }\n",
            "src/test/java/org/inc/IncTest.java" to """
                package org.inc;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class IncTest { @Test void passes() { assertEquals(1, new Inc().one()); } }
            """.trimIndent(),
        )
        File(inc, "settings.gradle.kts").writeText("rootProject.name = \"inc\"\n")
        File(dir, "settings.gradle.kts").appendText("\nincludeBuild(\"inc\")\n")
        committed(dir)

        val output = runner(dir, "test", ":inc:test").build().output

        // Both print the task's path within its own build.
        assertContains(output, Regex("""inc[/\\]\.gradle[/\\]yoriwake[/\\]\S+ scope=\S+ includes=\[org\.inc\.\*] """))
        assertContains(output, Regex("""(?<!inc)[/\\]\.gradle[/\\]yoriwake[/\\]\S+ scope=\S+ includes=\[dev\.sample\.\*] """))
    }
}
