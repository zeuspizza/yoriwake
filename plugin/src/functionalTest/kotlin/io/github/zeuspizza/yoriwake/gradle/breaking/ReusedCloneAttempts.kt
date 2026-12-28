package io.github.zeuspizza.yoriwake.gradle.breaking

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
}
