package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A clone a CI machine uses again keeps what an earlier build left in it. What of that keeps a change out of
 * git's answers leaves no test out: the change is selected on as if the clone were fresh.
 */
class ReusedCloneFunctionalTest : FunctionalTestSupport() {

    private val names = listOf("Committed", "Monitored", "Overlooked", "Shown", "SameTime", "Untouched")

    private fun source(name: String, value: Int) = "package dev.sample;\npublic class $name { public int value() { return $value; } }\n"

    private fun sourceOf(dir: File, name: String) = File(dir, "src/main/java/dev/sample/$name.java")

    /** Each of [names] with a test of its own, which runs in a JVM of its own and passes whatever the class answers. */
    private fun sample(dir: File, vararg files: Pair<String, String>) = build(
        dir, "build.gradle.kts" to "$minimalBuild\ntasks.test { setForkEvery(1) }\n", *files,
        *names.map { "src/main/java/dev/sample/$it.java" to source(it, 1) }.toTypedArray(),
        *names.map { name ->
            "src/test/java/dev/sample/${name}Test.java" to """
                package dev.sample;
                class ${name}Test { @org.junit.jupiter.api.Test void runs() { new $name().value(); } }
            """.trimIndent()
        }.toTypedArray(),
    )

    private fun select(dir: File): String {
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select").build().output
    }

    @Test
    fun `a checkout made sparse runs every test with the map of a full one, until it records its own`(@TempDir dir: File) {
        sample(dir, "notes/plan.txt" to "one\n")
        committed(dir)
        runner(dir, "test").build()
        git(dir, "sparse-checkout", "set", "--no-cone", "/*", "!/notes/")
        assertEquals(false, File(dir, "notes").exists())

        val output = select(dir)
        assertEquals(names.map { "dev.sample.${it}Test" }.toSet(), ranTests(dir), output)

        runner(dir, "test", "--rerun").build()
        sourceOf(dir, "Shown").writeText(source("Shown", 2))
        val own = select(dir)
        assertEquals(setOf("dev.sample.ShownTest"), ranTests(dir), own)
    }

    @Test
    fun `changes an earlier build's leftovers hide from git each run their tests, and no other`(@TempDir dir: File) {
        sample(dir)
        // Long before the index is written: git reads a file as new as its index again, whatever it was told.
        val old = FileTime.fromMillis(1_500_000_000_000)
        names.forEach { Files.setLastModifiedTime(sourceOf(dir, it).toPath(), old) }
        committed(dir)
        runner(dir, "test").build()

        // The commit the map was recorded at, shown as the next one, whose edit then is none.
        sourceOf(dir, "Committed").writeText(source("Committed", 2))
        commit(dir, "hidden")
        git(dir, "replace", "HEAD~1", "HEAD")
        sourceOf(dir, "Shown").writeText(source("Shown", 2))
        commit(dir, "shown")
        git(dir, "update-index", "--assume-unchanged", "src/main/java/dev/sample/Overlooked.java")
        git(dir, "config", "core.trustctime", "false")
        val monitor = File(dir, ".git/monitor").apply { writeText("#!/bin/sh\nprintf 'token\\0'\n") }.also { it.setExecutable(true) }
        git(dir, "config", "core.fsmonitor", monitor.absolutePath.replace(File.separatorChar, '/'))
        git(dir, "update-index", "--fsmonitor")
        repeat(2) { git(dir, "status") }
        // git compares a file's change time in whole seconds.
        Thread.sleep(1_100)
        sourceOf(dir, "Monitored").writeText(source("Monitored", 2) + "\n")
        sourceOf(dir, "Overlooked").writeText(source("Overlooked", 2))
        // Windows keeps no change time: such an edit is seen nowhere there.
        val sameTime = if (windows) emptySet() else setOf("dev.sample.SameTimeTest")
        if (!windows) sourceOf(dir, "SameTime").let {
            it.writeText(source("SameTime", 2))
            Files.setLastModifiedTime(it.toPath(), old)
        }
        val output = select(dir)

        assertEquals(
            setOf("dev.sample.CommittedTest", "dev.sample.MonitoredTest", "dev.sample.OverlookedTest", "dev.sample.ShownTest") + sameTime,
            ranTests(dir), output,
        )
    }

    @Test
    fun `a change beside the build and a commit's line asking for a full run count whatever the clone's configuration says`(
        @TempDir repo: File, @TempDir other: File,
    ) {
        val dir = File(repo, "service").apply { mkdirs() }
        sample(dir, "../shared.txt" to "one\n", "../guide.md" to "one\n", "notes.txt" to "one\n")
        ignoreBuildOutputs(dir)
        git(repo, "init")
        commit(repo, "base")
        runner(dir, "test").build()

        // Diffs of the current directory alone.
        git(repo, "config", "diff.relative", "true")
        File(repo, "shared.txt").writeText("two\n")
        sourceOf(dir, "Shown").writeText(source("Shown", 2))
        commit(repo, "beside")
        assertContains(select(dir), "shared.txt")
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE])
        git(repo, "config", "--unset", "diff.relative")

        // A file no class or classpath tells of, whose edit git was told to overlook.
        git(repo, "update-index", "--skip-worktree", "service/notes.txt")
        File(dir, "notes.txt").writeText("two\n")
        sourceOf(dir, "Shown").writeText(source("Shown", 7))
        assertContains(select(dir), "notes.txt")
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE])
        git(repo, "update-index", "--no-skip-worktree", "service/notes.txt")

        // Documentation beside the build, whose reads no map holds.
        git(repo, "checkout", "-f", "HEAD", "--", ".")
        runner(dir, "test", "--rerun").build()
        git(repo, "update-index", "--assume-unchanged", "guide.md")
        File(repo, "guide.md").writeText("two\n")
        assertContains(select(dir), "../guide.md")
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE])
        git(repo, "update-index", "--no-assume-unchanged", "guide.md")
        git(repo, "checkout", "-f", "HEAD", "--", ".")

        // The commit that asks for a full run is no ancestor any more.
        sourceOf(dir, "Shown").writeText(source("Shown", 3))
        git(repo, "add", ".")
        commit(repo, "edit\n\nyoriwake: full")
        sourceOf(dir, "Shown").writeText(source("Shown", 4))
        commit(repo, "edit")
        val (head, _, base) = revisions(repo)
        File(repo, ".git/info").mkdirs()
        File(repo, ".git/info/grafts").writeText("$head $base\n")
        val asked = select(dir)
        assertEquals(names.map { "dev.sample.${it}Test" }.toSet(), ranTests(dir), asked)
        assertContains(asked, "yoriwake: full")
        File(repo, ".git/info/grafts").delete()

        // Another directory, whose files are those of HEAD, in place of the build's.
        sourceOf(dir, "Untouched").writeText(source("Untouched", 2))
        commit(repo, "seen")
        git(repo, "--work-tree=${other.absolutePath}", "checkout", "-f", "HEAD", "--", ".")
        git(repo, "config", "core.worktree", other.absolutePath)
        sourceOf(dir, "Shown").writeText(source("Shown", 5))
        val elsewhere = select(dir)
        assertEquals(names.map { "dev.sample.${it}Test" }.toSet(), ranTests(dir), elsewhere)
    }

    @Test
    fun `a build a commit's hook starts selects beside a submodule`(@TempDir dir: File) {
        val lib = File(dir, "lib").apply { mkdirs() }
        File(lib, "note.txt").writeText("one\n")
        git(lib, "init")
        commit(lib, "lib")
        sample(dir, ".gitmodules" to "[submodule \"lib\"]\n\tpath = lib\n\turl = ./lib\n")
        committed(dir)
        // As `git submodule add` leaves it: the submodule's `.git` is a file.
        git(dir, "submodule", "absorbgitdirs")
        runner(dir, "test").build()
        sourceOf(dir, "Shown").writeText(source("Shown", 2))

        // What `git --literal-pathspecs commit` gives its hooks. The index is no submodule's.
        val hook = System.getenv() + mapOf("GIT_INDEX_FILE" to ".git/index", "GIT_LITERAL_PATHSPECS" to "1")
        File(dir, "build/test-results").deleteRecursively()
        val output = runner(dir, "test", "-Pyoriwake.select").withEnvironment(hook).build().output

        assertEquals(setOf("dev.sample.ShownTest"), ranTests(dir), output)
    }

    /** HEAD and the commits before it. */
    private fun revisions(repo: File): List<String> =
        ProcessBuilder("git", "log", "--format=%H").directory(repo).start().inputStream.bufferedReader().readLines()
}
