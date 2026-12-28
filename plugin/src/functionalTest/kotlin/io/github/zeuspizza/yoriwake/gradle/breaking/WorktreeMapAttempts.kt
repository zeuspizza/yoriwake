package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains

/**
 * Attempts on a map copied from another worktree of the clone. Each target passed where the map was recorded
 * and fails here, before anything is edited here: only what differs between the two worktrees can select it.
 */
class WorktreeMapAttempts : StagedAttempt() {

    /** This machine's variables without those that say it is a CI machine, where nothing is copied. */
    private val environment = System.getenv() - listOf(
        "CI", "GITHUB_ACTIONS", "GITLAB_CI", "JENKINS_URL", "TEAMCITY_VERSION", "BUILDKITE", "CIRCLECI", "TF_BUILD", "BITBUCKET_BUILD_NUMBER",
    )

    /**
     * Commits [sources] in one worktree, adds a second one named [name], has [there] change the first and records
     * its map, copies that to the second, has [here] prepare that one, and judges a selecting run there.
     */
    private fun copied(
        dir: File, target: String, aim: Aim, sources: List<Pair<String, String>>, name: String = "here", here: (File) -> Unit = {}, there: (File) -> Unit,
    ): Result {
        val main = File(dir.canonicalFile, "main").apply { mkdirs() }
        build(main, "build.gradle.kts" to minimalBuild, *sources.toTypedArray())
        File(main, ".gitignore").writeText("build/\n.gradle/\nlocal/\n")
        git(main, "init")
        commit(main, "base")
        val second = File(main.parentFile, name)
        git(main, "worktree", "add", "-q", "-b", "second", second.path)
        there(main)
        val captured = recorded(main, target, gradle = { runner(main, *it).withEnvironment(environment) })
        here(second)
        assertContains(runner(second, "yoriwakeFetchMaps").withEnvironment(environment).build().output, "fetch-copied")
        return judged(second, target, aim, captured, gradle = { runner(second, *it).withEnvironment(environment) })
    }

    private val unreversed = codec.first to codec.second.replace("new StringBuilder(s).reverse().toString()", "s")

    // Track: code reading. Boundary: the map's commit is this worktree's own, so no commit lies between them; the class the map
    // was recorded with was an edit nobody committed there.
    @Test
    fun `an edit only the other worktree held as it recorded runs the test of the class`(@TempDir dir: File) {
        val result = copied(dir, "dev.sample.A9CodecTest", Aim.Row("reaches-change"), sample - codec + unreversed) { main ->
            File(main, codec.first).writeText(codec.second)
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the other branch's commit is no ancestor of this one, and the target meets its class only
    // through what an earlier test left in the JVM. The worktree's own path holds a space and a comma.
    @Test
    fun `a class the other worktree's branch changed runs the test that reads what an earlier one kept of it`(@TempDir dir: File) {
        val result = copied(
            dir, "dev.sample.A2KeptTest", Aim.Row("shares-jvm-changed-class"), sample - codec - codecTest + unreversed + keptEncoding, name = "new, work tree",
        ) { main ->
            File(main, codec.first).writeText(codec.second)
            commit(main, "reversed")
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the compiler copied the constant, so nothing the target runs belongs to the changed class: only the bytes of the class that copies it moved.
    @Test
    fun `a constant the other worktree's branch changed runs the test of the class that copies it`(@TempDir dir: File) {
        fun limits(most: Int) = "package dev.sample;\npublic class Limits { public static final int MOST = $most; public int most() { return MOST; } }"
        val path = "src/main/java/dev/sample/Limits.java"
        val result = copied(
            dir, "dev.sample.A1LimitTest", Aim.Row("changed-bytes"),
            sample + (path to limits(11)) + source("src/main/java/dev/sample/User.java", "package dev.sample;\npublic class User { public int most() { return Limits.MOST; } }") +
                limitTest("\"\" + new User().most()") + test("A5LimitsTest", "@Test void some() { assertTrue(new Limits().most() > 1); }"),
        ) { main ->
            File(main, path).writeText(limits(10))
            commit(main, "another limit")
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: git ignores the file, both worktrees hold it, and its length and time are the same.
    @Test
    fun `an ignored file of the same length and time but another content runs every test`(@TempDir dir: File) {
        fun local(at: File, text: String) = File(at, "local/most.txt").run {
            parentFile.mkdirs()
            writeText(text)
            setLastModified(1_700_000_000_000)
        }
        val result = copied(
            dir, "dev.sample.A1LimitTest", Aim.Forced("unmappable-paths"),
            sample + limitTest("Files.readString(Path.of(\"local\", \"most\" + \".txt\"))"), here = { local(it, "11\n") },
        ) { local(it, "10\n") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }
}
