package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

/** Attempts on a clone that is used again, whose settings or refs keep a change or a commit's line out of git's plain answers. */
class ReusedCloneAttempts : StagedAttempt() {

    private fun committedSample(dir: File, vararg more: Pair<String, String>) {
        build(dir, "build.gradle.kts" to minimalBuild, *(sample + more).toTypedArray())
        committed(dir)
    }

    // Track: code reading. Boundary: the message is read from the commit git shows, and a replace ref shows another one, without the line.
    @Test
    fun `a commit's line asking for a full run counts though a replaced commit does not show it`(@TempDir dir: File) {
        committedSample(dir)
        val captured = recorded(dir, "dev.sample.A9CodecTest")
        breakCodec(dir)
        commit(dir, "break it\n\nyoriwake: full")
        val asked = gitSays(dir, "rev-parse", "HEAD")
        git(dir, "replace", asked, gitSays(dir, "commit-tree", "$asked^{tree}", "-p", "$asked~1", "-m", "break it"))
        File(dir, other.first).appendText("// edited\n")
        commit(dir, "another")

        assertOutcome(Outcome.HELD_BY_FORCE, judged(dir, "dev.sample.A9CodecTest", Aim.Forced("full-run-commit"), captured))
    }

    // Track: code reading. Boundary: nobody marked the file: under this setting git itself takes what it checks out as unchanged from then on.
    @Test
    fun `an edit of a file checked out under core ignoreStat runs its test`(@TempDir dir: File) {
        committedSample(dir)
        val captured = recorded(dir, "dev.sample.A9CodecTest")
        git(dir, "config", "core.ignoreStat", "true")
        assertEquals(true, File(dir, codec.first).delete())
        git(dir, "checkout", "--", codec.first)
        breakCodec(dir)
        assertEquals("", gitSays(dir, "status", "--porcelain"))

        assertOutcome(Outcome.HELD_BY_RULE, judged(dir, "dev.sample.A9CodecTest", Aim.Row("reaches-change"), captured))
    }

    // Track: code reading. Boundary: the file is new, git is told to ignore it by a list no commit holds, and the test only counts what is there.
    @Test
    fun `a new file the clone's own list of ignored files names runs the test that counts the directory`(@TempDir dir: File) {
        committedSample(
            dir, "data/one.txt" to "1\n",
            test("A1CountTest", "@Test void counts() throws Exception { try (var files = Files.list(Path.of(\"data\"))) { assertEquals(1, files.count()); } }"),
        )
        val captured = recorded(dir, "dev.sample.A1CountTest")
        File(dir, ".git/info").mkdirs()
        File(dir, ".git/info/exclude").writeText("two.txt\n")
        File(dir, "data/two.txt").writeText("2\n")
        assertEquals("", gitSays(dir, "status", "--porcelain"))

        assertOutcome(Outcome.HELD_BY_FORCE, judged(dir, "dev.sample.A1CountTest", Aim.Forced("unmappable-paths"), captured))
    }

    // Track: code reading. Boundary: the build lies below the repository's top, the document beside it, and git was told to overlook its edit.
    // The map holds no read outside the build's root, so none there shows that nothing read it.
    @Test
    fun `an overlooked edit of a document beside the build runs the test that walks its directory`(@TempDir repo: File) {
        val dir = File(repo, "backend").apply { mkdirs() }
        build(
            dir, "build.gradle.kts" to testTask("systemProperty(\"notes\", rootDir.resolveSibling(\"docs\").path)"),
            *sample.toTypedArray(), "../docs/guide.md" to "10\n",
            test(
                "A1LimitTest",
                "@Test void atMostTen() throws Exception { try (var files = Files.walk(Path.of(System.getProperty(\"notes\")))) {\n" +
                    "for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) assertTrue(Integer.parseInt(Files.readString(file).trim()) <= 10); } }",
            ),
        )
        ignoreBuildOutputs(dir)
        git(repo, "init")
        commit(repo, "base")
        val captured = recorded(dir, "dev.sample.A1LimitTest")
        git(repo, "update-index", "--assume-unchanged", "docs/guide.md")
        File(repo, "docs/guide.md").writeText("11\n")
        File(dir, codec.first).appendText("// edited\n")

        assertOutcome(Outcome.HELD_BY_FORCE, judged(dir, "dev.sample.A1LimitTest", Aim.Forced("unmappable-paths"), captured))
    }

    // Track: code reading. Boundary: git names a submodule that moved, and says nothing of one that is no longer checked out.
    @Test
    fun `a submodule no longer checked out runs the test that reads it`(@TempDir dir: File) {
        val sub = File(dir, "sub").apply { mkdirs() }
        File(sub, "most.txt").writeText("10\n")
        git(sub, "init")
        commit(sub, "sub")
        committedSample(
            dir, ".gitmodules" to "[submodule \"sub\"]\n\tpath = sub\n\turl = ./sub\n", limitTest("Files.readString(Path.of(\"sub\", \"most\" + \".txt\"))"),
        )
        git(dir, "submodule", "init")
        git(dir, "submodule", "absorbgitdirs")
        val captured = recorded(dir, "dev.sample.A1LimitTest")
        git(dir, "submodule", "deinit", "-f", "sub")
        assertEquals(false, File(sub, "most.txt").exists())
        assertEquals("", gitSays(dir, "status", "--porcelain"))
        File(dir, codec.first).appendText("// edited\n")

        assertOutcome(Outcome.HELD_BY_FORCE, judged(dir, "dev.sample.A1LimitTest", Aim.Forced("unmappable-paths"), captured))
    }

    // Track: code reading. Boundary: an untracked file is compared by its content, and only its permission to run has changed.
    @Test
    fun `an ignored script that may no longer be executed runs the test that starts it`(@TempDir dir: File) {
        assumeTrue(File.separatorChar == '/', "this system has no executable bit")
        committedSample(
            dir,
            test("A1ScriptTest", "@Test void mayRun() { assertTrue(Files.isExecutable(Path.of(\"tools\", \"run\" + \".sh\"))); }"),
        )
        File(dir, ".gitignore").appendText("\ntools/\n")
        commit(dir, "tools are each machine's own")
        val script = File(dir, "tools/run.sh").apply { parentFile.mkdirs(); writeText("#!/bin/sh\n"); setExecutable(true) }
        val captured = recorded(dir, "dev.sample.A1ScriptTest")
        script.setExecutable(false)
        File(dir, codec.first).appendText("// edited\n")

        assertOutcome(Outcome.HELD_BY_FORCE, judged(dir, "dev.sample.A1ScriptTest", Aim.Forced("unmappable-paths"), captured))
    }
}
