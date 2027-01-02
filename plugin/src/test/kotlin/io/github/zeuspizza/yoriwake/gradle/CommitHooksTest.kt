package io.github.zeuspizza.yoriwake.gradle

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * The git hooks of the samples, in real repositories with a build that only notes what it saw. First of
 * all a hook may not lose or change an edit that is not committed, however it ends. Git starts each hook,
 * and the hook the build, in the shell git comes with, on Windows too.
 */
class CommitHooksTest {

    @TempDir lateinit var dir: File

    private val sources = listOf(File("../samples"), File("samples")).first(File::isDirectory)
    private val windows = System.getProperty("os.name").startsWith("Windows")
    private lateinit var repo: File
    private val seen by lazy { File(dir, "seen") }

    /** Lets a build that waits end, also one whose hook was killed and that nothing else would end. */
    private val stop by lazy { File(dir, "seen.stop") }
    private var started = 0

    private companion object {
        /** Holds each kind of repository once, for the tests to copy. */
        @TempDir @JvmStatic lateinit var shared: File

        /** By [shared] and kind, as the class may run again in one JVM. */
        val made = mutableMapOf<String, File>()
    }

    private class Ended(val exit: Int, val output: String)

    private fun start(where: File, vararg command: String, env: Map<String, String> = emptyMap(), output: File = File(dir, "output${++started}")): Process =
        ProcessBuilder(*command).directory(where).redirectErrorStream(true).redirectOutput(output)
            .redirectInput(File(dir, "empty").apply { createNewFile() })
            .apply {
                environment().keys.removeAll { it.startsWith("GIT_") || it.startsWith("YORIWAKE_") }
                environment() += mapOf("GIT_CONFIG_GLOBAL" to File(dir, "gitconfig").path, "GIT_CONFIG_NOSYSTEM" to "1", "SEEN" to seen.invariantSeparatorsPath) + env
            }.start()

    private fun run(where: File, vararg command: String, env: Map<String, String> = emptyMap()): Ended {
        val output = File(dir, "output${++started}")
        val process = start(where, *command, env = env, output = output)
        check(process.waitFor(60, TimeUnit.SECONDS)) { process.destroyForcibly(); "${command.toList()} hangs" }
        return Ended(process.exitValue(), output.readText())
    }

    private fun git(vararg arguments: String, env: Map<String, String> = emptyMap(), where: File = repo) = run(where, "git", *arguments, env = env)

    private fun done(vararg arguments: String, where: File = repo): String =
        git(*arguments, where = where).also { check(it.exit == 0) { "git ${arguments.toList()}: ${it.output}" } }.output.trim()

    private fun write(path: String, text: String) = File(repo, path).apply { parentFile.mkdirs(); writeText(text) }

    /**
     * A repository with the hook [name] and a build that names the one task `:test`, whose run ends as MODE
     * says; with [dirty], every kind of change that can lie beside a commit. Each kind is made once and
     * copied: starting git costs most of this class's time on Windows.
     */
    private fun repository(name: String = "pre-commit", dirty: Boolean = false) {
        File(dir, "gitconfig").writeText(
            "[user]\nname=t\nemail=t@t\n[commit]\ngpgsign=false\n[init]\ndefaultBranch=main\ndefaultRefFormat=files\n[protocol \"file\"]\nallow=always\n" +
                "[gc]\nauto=0\n[maintenance]\nauto=false\n",
        )
        val kept = kept(dirty)
        // Another directory each time, as Windows does not delete one that a process still uses.
        val own = File(dir, "work${++started}")
        copy(kept, own)
        repo = own
        File(repo, ".git/hooks/$name").apply { parentFile.mkdirs(); writeText(File(sources, "demo/hooks/$name").readText()); setExecutable(true) }
        assertFalse("\r" in File(repo, ".git/hooks/$name").readText(), "checked out with line endings a shell takes for part of a command")
    }

    /** The repository of its kind to copy, made on first use; only a whole one is kept. */
    private fun kept(dirty: Boolean): File = made.getOrPut("$shared $dirty") {
        val clean = if (dirty) kept(false) else null
        val at = Files.createTempDirectory(shared.toPath(), "kept").toFile()
        repo = File(at, "repo")
        if (clean == null) clean() else { copy(clean, repo); dirty(File(at, "library")) }
        repo
    }

    /** With times and executable bits. Git still finds each file another one than it noted, and so compares it. */
    private fun copy(from: File, to: File) = Files.walk(from.toPath()).use { all ->
        all.forEach { Files.copy(it, to.toPath().resolve(from.toPath().relativize(it)), StandardCopyOption.COPY_ATTRIBUTES) }
    }

    private fun clean() {
        repo.mkdirs()
        done("init", "-q")
        write("gradlew", """
            #!/bin/sh
            printf '%s\n' "$*" >> "${'$'}SEEN"
            case "$*" in
            *yoriwakeRelated*) [ "${'$'}MODE" != broken ] || { echo "does not compile"; exit 1; }
                printf 'caf\351\n'
                echo "[yoriwake] :test: 1 of 2 known tests related"
                case "${'$'}MODE" in
                nothing) echo "[yoriwake] no test to run" ;;
                silent) ;;
                ignoring) echo "[yoriwake] :test: a failing test does not fail this build"; echo "[yoriwake] run: ./gradlew :test" ;;
                two*) printf '[yoriwake] run: ./gradlew :a:test\r\n[yoriwake] run: ./gradlew :b:test\r\n' ;;
                *) echo "[yoriwake] run: ./gradlew :test -Pyoriwake.select" ;;
                esac ;;
            *) case "${'$'}MODE" in
                red) exit 1 ;;
                slow) echo running >> "${'$'}SEEN"; i=0
                    while [ ! -f "${'$'}SEEN.stop" ] && [ ${'$'}i -lt 50 ]; do sleep 1; i=${'$'}((i + 1)); done
                    echo ended >> "${'$'}SEEN" ;;
                killed) kill -9 ${'$'}${'$'} ;;
                edits) echo more >> f ;;
                adds) echo more > New.java ;;
                stages) echo more >> f; git add f ;;
                commits) echo more >> f; git commit -qam later --no-verify ;;
                two-first-red) case "$*" in *:a:*) exit 1 ;; esac ;;
                two-last-red) case "$*" in *:b:*) exit 1 ;; esac ;;
                esac ;;
            esac
        """.trimIndent() + "\n").setExecutable(true)
        write("f", "a\nb\nc\n")
        write("gone", "x\n")
        write("with space/a b", "x\n")
        write("touched", "x\n")
        write(".gitignore", "*.ign\n")
        done("add", "."); done("commit", "-qm", "first")
    }

    private fun indexFile() = File(repo, ".git/index").readBytes().toList()

    private fun refs() = (File(repo, ".git/refs").walk() + File(repo, ".git/packed-refs")).filter(File::isFile).sorted()
        .joinToString { "${it.relativeTo(repo).invariantSeparatorsPath} ${it.readText()}" }

    /**
     * Every file of [where] with its bytes and its executable bit, and what the index holds. Not the index
     * file's own bytes, in which `git commit` notes what it looked up before it starts a hook.
     */
    private fun state(where: File = repo, index: Boolean = true): Map<String, String> =
        where.walkTopDown().onEnter { it.name != ".git" }.filter(File::isFile).associate {
            it.relativeTo(where).path to "${it.canExecute()} ${it.readBytes().toList()}"
        } + if (index) mapOf("the index" to done("ls-files", "-s", where = where), "the refs" to refs()) else emptyMap()

    private fun builds() = if (seen.isFile) seen.readLines().filter { it !in setOf("running", "ended") } else emptyList()

    private val running = mapOf("YORIWAKE_HOOK" to "run")

    private fun dirty(library: File) {
        library.mkdirs()
        done("init", "-q", where = library)
        File(library, "inner").writeText("1\n")
        done("add", ".", where = library); done("commit", "-qm", "library", where = library)
        done("submodule", "--quiet", "add", "../library", "sub")
        write("moved", "moved\n"); write("removed", "x\n"); write("tool", "x\n"); write("crlf", "a\r\nb\r\n")
        done("add", "."); done("commit", "-qm", "more", "--no-verify")
        write("f", "a\nSTAGED\nc\n"); done("add", "f"); write("f", "a\nEDITED\nc\n")
        write("untracked", "u\n"); write("ignored.ign", "i\n"); write("with space/a b", "edited\n")
        done("rm", "-q", "removed"); File(repo, "gone").delete()
        done("mv", "moved", "moved here")
        write("crlf", "a\r\nb\r\nc\r\n"); File(repo, "tool").setExecutable(true)
        File(repo, "sub/inner").writeText("2\n")
        // The same bytes at another time: git would note that in the index.
        File(repo, "touched").setLastModified(1_000_000_000_000)
    }

    @Test
    fun `beside other edits the run form stops before it builds, and every file and the index stay`() {
        repository(dirty = true)
        val before = state()

        val ended = git("commit", "-qm", "partly", env = running)

        assertEquals(1, ended.exit, ended.output)
        assertEquals(before, state())
        assertEquals(emptyList(), builds())
        // Windows has no executable bit to change.
        for (name in listOf("f", "gone", "\"with space/a b\"", "crlf", "sub", "untracked") + if (windows) emptyList() else listOf("tool")) assertContains(ended.output, "\n    $name\n")
        for (name in listOf("ignored.ign", "touched")) assertFalse(name in ended.output, ended.output)
    }

    /** Not by a commit, as git's own work on the index would hide the hook's. */
    @Test
    fun `the hook writes not one byte of the index, in either form`() {
        repository(dirty = true)
        val files = state()
        val index = indexFile()
        for (env in listOf(emptyMap(), running)) {
            val ended = git("hook", "run", "pre-commit", env = env)
            assertEquals(env.size, ended.exit, ended.output)
            assertEquals(index, indexFile())
            assertEquals(files, state())
        }
    }

    @Test
    fun `the list form says that it counts the other edits, and the commit is made as it was staged`() {
        repository(dirty = true)
        val before = state(index = false)

        val ended = git("commit", "-qm", "partly")

        assertEquals(0, ended.exit, ended.output)
        assertContains(ended.output, "the list below counts them too")
        assertContains(ended.output, "[yoriwake] :test: 1 of 2 known tests related")
        assertEquals(before, state(index = false))
        assertEquals("a\nSTAGED\nc", done("show", "HEAD:f"))
        assertEquals(1, builds().size)
    }

    @Test
    fun `the run form runs the command the list names, and a red or ended build refuses the commit`() {
        repository()
        write("f", "changed\n"); done("add", "f")
        val before = state()
        for (mode in listOf("red", "broken", "killed")) {
            val ended = git("commit", "-qm", "c", env = running + ("MODE" to mode))
            assertEquals(1, ended.exit, "$mode: ${ended.output}")
            assertEquals(before, state(), mode)
            if (mode == "broken") assertContains(ended.output, "does not compile")
        }
        seen.delete()

        assertEquals(0, git("commit", "-qm", "c", env = running).exit)
        assertEquals(listOf("-q --console=plain --no-watch-fs yoriwakeRelated", ":test -Pyoriwake.select --no-watch-fs"), builds())
    }

    /** What the tests saw is then not what git is about to take. */
    @Test
    fun `a file edited, added or staged while the tests run refuses the commit`() {
        for (mode in listOf("edits", "adds", "stages")) {
            repository()
            write("f", "changed\n"); done("add", "f")
            val ended = git("commit", "-qm", "c", env = running + ("MODE" to mode))
            assertEquals(1, ended.exit, "$mode: ${ended.output}")
            assertContains(ended.output, "changed while the tests ran")
        }
    }

    @Test
    fun `every command the build names is run, and one that fails refuses the commit`() {
        repository()
        write("f", "changed\n"); done("add", "f")
        // The first too, which a loop that ends as its last command did would forget.
        for (mode in listOf("two-first-red", "two-last-red")) {
            val ended = git("commit", "-qm", "c", env = running + ("MODE" to mode))
            assertEquals(1, ended.exit, "$mode: ${ended.output}")
        }
        seen.delete()
        assertEquals(0, git("commit", "-qm", "c", env = running + ("MODE" to "two")).exit)
        assertEquals(listOf(":a:test --no-watch-fs", ":b:test --no-watch-fs"), builds().drop(1))
    }

    @Test
    fun `where nothing would say that a test failed, the run form refuses`() {
        repository()
        write("f", "changed\n"); done("add", "f")
        for ((env, why) in mapOf(
            running + ("MODE" to "silent") to "the build gave no answer", running + ("MODE" to "ignoring") to "would not say that one failed",
            mapOf("YORIWAKE_HOOK" to "1") to "YORIWAKE_HOOK is run or not set", mapOf("MODE" to "broken") to "the build failed",
        )) {
            val ended = git("commit", "-qm", "c", env = env)
            assertEquals(1, ended.exit, ended.output)
            assertContains(ended.output, why)
        }
        assertTrue(builds().all { "yoriwakeRelated" in it }, "${builds()}")
    }

    @Test
    fun `a file git is told not to look at, or a submodule that is not there, is not passed over`() {
        repository(dirty = true)
        done("add", "."); done("commit", "-qm", "all", "--no-verify")
        done("submodule", "--quiet", "deinit", "-f", "sub")
        done("update-index", "--assume-unchanged", "f"); done("update-index", "--skip-worktree", "crlf")
        write("gone", "staged\n"); done("add", "gone")
        val ended = git("commit", "-qm", "c", env = running)
        assertEquals(1, ended.exit, ended.output)
        for (name in listOf("f", "crlf", "sub")) assertContains(ended.output, "\n    $name\n")

        // Still a submodule to git, whatever became of the file that describes it.
        done("update-index", "--no-assume-unchanged", "f"); done("update-index", "--no-skip-worktree", "crlf")
        done("checkout", "-q", "--", "f", "crlf"); done("rm", "-q", "-f", ".gitmodules")
        val undescribed = git("commit", "-qm", "c", env = running)
        assertEquals(1, undescribed.exit, undescribed.output)
        assertContains(undescribed.output, "\n    sub\n")
    }

    @Test
    fun `a list that reaches no test runs none`() {
        repository()
        write("f", "changed\n"); done("add", "f")
        val none = git("commit", "-qm", "c", env = running + ("MODE" to "nothing"))
        assertEquals(0, none.exit, none.output)
        assertContains(none.output, "no test to run")
        assertEquals(1, builds().size)
    }

    private fun awaitTests(hook: Process) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!(seen.isFile && "running" in seen.readText())) { check(hook.isAlive && System.nanoTime() < until); Thread.sleep(20) }
    }

    /** Ends [hook] and all it started. What another shell started is not known to be its own on Windows, so that is asked to stop. */
    private fun killAll(hook: Process) {
        (listOf(hook.toHandle()) + hook.descendants().toList()).forEach { it.destroyForcibly() }
        check(hook.waitFor(30, TimeUnit.SECONDS))
        stop.createNewFile()
        if (windows) repeat(50) { if ("ended" !in seen.readText()) Thread.sleep(100) }
    }

    /** Nothing was put aside, so there is nothing to bring back, not even after an end no script can catch. */
    @Test
    fun `a hook that is killed with all it started leaves everything as it was, and the next commit goes through`() {
        repository()
        write("f", "changed\n"); done("add", "f"); write("ignored.ign", "i\n")
        val before = state()
        val index = indexFile()
        val hook = start(repo, "git", "hook", "run", "pre-commit", env = running + ("MODE" to "slow"))
        awaitTests(hook)

        killAll(hook)

        assertEquals(index, indexFile())
        assertEquals(before, state())
        assertEquals(0, git("commit", "-qm", "c", env = running).exit)
    }

    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows sends no process another's signal; an end by force is the test above")
    @ParameterizedTest
    @ValueSource(strings = ["INT", "TERM", "KILL"])
    fun `a hook that is ended leaves everything as it was, and the next commit goes through`(signal: String) {
        repository()
        write("f", "changed\n"); done("add", "f"); write("ignored.ign", "i\n")
        val before = state()
        val index = indexFile()
        // As git starts it; git itself is left out, as its own lock outlives a KILL.
        val hook = start(repo, "sh", ".git/hooks/pre-commit", env = running + ("MODE" to "slow"))
        awaitTests(hook)

        val all = listOf(hook.toHandle()) + hook.descendants().toList()
        // The terminal's Ctrl-C reaches the build too, KILL the hook alone.
        val ended = if (signal == "KILL") all.take(1) else all
        ended.reversed().forEach { run(dir, "kill", "-$signal", "${it.pid()}") }
        if (signal == "INT") all.forEach { if (it.isAlive) run(dir, "kill", "-TERM", "${it.pid()}") }

        assertTrue(hook.waitFor(30, TimeUnit.SECONDS) && hook.exitValue() != 0)
        all.forEach { it.destroyForcibly() }
        assertEquals(index, indexFile())
        assertEquals(before, state())
        assertEquals(0, git("commit", "-qm", "c", env = running).exit)
    }

    @Test
    fun `a commit of all, of one path, amended, and the first of a repository are taken as git makes them`() {
        repository()
        write("f", "1\n")
        assertEquals(0, git("commit", "-qam", "all", env = running).exit)
        write("f", "2\n"); write("gone", "staged\n"); done("add", "gone")
        val one = git("commit", "-qm", "one", "f", env = running)
        assertEquals(1, one.exit, one.output)
        assertContains(one.output, "\n    gone\n")
        done("add", ".")
        assertEquals(0, git("commit", "-q", "--amend", "-m", "amended", env = running).exit)

        done("checkout", "-q", "--orphan", "fresh")
        assertEquals(0, git("commit", "-qm", "first of all", env = running).exit)
        done("checkout", "-q", "--orphan", "empty"); done("rm", "-rqf", "--cached", ".")
        val untracked = state()
        val empty = git("commit", "--allow-empty", "-qm", "empty", env = running)
        assertEquals(1, empty.exit, empty.output)
        assertEquals(untracked, state())
    }

    @Test
    fun `a merge, a cherry-pick and a rebase under way are concluded, or left as they are`() {
        for (way in listOf("merge", "cherry-pick", "rebase")) {
            repository()
            done("checkout", "-qb", "side"); write("f", "side\n"); done("commit", "-qam", "side", "--no-verify")
            done("checkout", "-q", "main"); write("f", "main\n"); done("commit", "-qam", "main", "--no-verify")
            assertTrue(git(way, "side").exit != 0, way)
            write("f", "both\n"); done("add", "f"); write("untracked", "u\n")
            val before = state()

            assertEquals(1, git("commit", "-qm", "both", env = running).exit, way)
            assertEquals(before, state(), way)
            File(repo, "untracked").delete()
            val ended = git("commit", "-qm", "both", env = running)
            assertEquals(0, ended.exit, "$way: ${ended.output}")
            assertEquals("both", done("show", "HEAD:f"), way)
        }
    }

    @Test
    fun `a linked worktree is judged by its own files, and a second commit meanwhile changes nothing`() {
        repository()
        val linked = File(dir, "linked")
        done("worktree", "add", "-q", linked.path)
        write("untracked", "in the first one only\n"); write("f", "first\n"); done("add", "f")
        File(linked, "f").writeText("linked\n"); done("add", "f", where = linked)
        val first = state()

        val slow = start(linked, "git", "commit", "-qm", "linked", env = running + ("MODE" to "slow"))
        awaitTests(slow)
        val both = state(linked)
        git("commit", "-qm", "second", where = linked, env = mapOf("SEEN" to File(dir, "other").invariantSeparatorsPath, "YORIWAKE_HOOK" to "list"))
        assertEquals(both.filterKeys { !it.startsWith("the ") }, state(linked).filterKeys { !it.startsWith("the ") })
        killAll(slow)

        assertEquals(first.filterKeys { it != "the refs" }, state().filterKeys { it != "the refs" })
    }

    /** With [dirty], the last commit is not pushed yet. */
    private fun pushing(dirty: Boolean = false): File {
        repository("pre-push", dirty)
        val remote = File(dir, "remote.git")
        done("init", "-q", "--bare", remote.path, where = dir)
        done("remote", "add", "origin", remote.path)
        done("push", "-q", "--no-verify", "origin", if (dirty) "main~1:refs/heads/main" else "main")
        return remote
    }

    @Test
    fun `a push is compared with what the remote has, and a red run refuses it`() {
        pushing()
        val remote = done("rev-parse", "HEAD")
        write("f", "1\n"); done("commit", "-qam", "covered"); write("readme", "2\n"); done("add", "."); done("commit", "-qm", "docs")

        for (mode in listOf("two-first-red", "two-last-red")) {
            val ended = git("push", "-q", "origin", "main", env = running + ("MODE" to mode))
            assertEquals(1, ended.exit, "$mode: ${ended.output}")
            assertEquals(remote, done("rev-parse", "origin/main"), mode)
        }
        assertEquals(listOf("-q --console=plain --no-watch-fs yoriwakeRelated -Pyoriwake.base=$remote", ":a:test --no-watch-fs"), builds().take(2))
        assertEquals(0, git("push", "-q", "origin", "main", env = running).exit)
    }

    @Test
    fun `beside staged, edited or untracked files the run form of a push stops, and changes none of them`() {
        pushing(dirty = true)
        val before = state()
        val index = indexFile()
        val stopped = git("push", "-q", "origin", "main", env = running)
        assertEquals(1, stopped.exit, stopped.output)
        for (name in listOf("f", "gone", "untracked", "sub")) assertContains(stopped.output, "\n    $name\n")
        assertEquals(before, state())
        assertEquals(emptyList(), builds())
        assertEquals(0, git("push", "-q", "origin", "main").exit, "the list form lists and lets it pass")
        assertEquals(before - "the refs", state() - "the refs")
        assertEquals(index, indexFile())
    }

    @Test
    fun `a commit made while the tests of a push run refuses it`() {
        pushing()
        write("f", "1\n"); done("commit", "-qam", "covered")
        for (mode in listOf("commits", "edits")) {
            val ended = git("push", "-q", "origin", "main", env = running + ("MODE" to mode))
            assertEquals(1, ended.exit, "$mode: ${ended.output}")
            assertContains(ended.output, "changed while the tests ran")
        }
    }

    @Test
    fun `a push to several branches is compared with what all of them have`() {
        pushing()
        val oldest = done("rev-parse", "HEAD")
        write("f", "1\n"); done("commit", "-qam", "one"); done("push", "-q", "--no-verify", "origin", "main:ahead")
        write("f", "2\n"); done("commit", "-qam", "two")
        assertEquals(0, git("push", "-q", "origin", "main:ahead", "main:main", env = running).exit)
        assertEquals("-q --console=plain --no-watch-fs yoriwakeRelated -Pyoriwake.base=$oldest", builds().first())
    }

    @Test
    fun `a ref that is not checked out, or is deleted, is named as not tested`() {
        pushing()
        done("branch", "other"); write("f", "1\n"); done("commit", "-qam", "covered")
        val other = git("push", "-q", "origin", "other:other", env = running)
        assertEquals(0, other.exit, other.output)
        assertContains(other.output, "refs/heads/other not tested: it is not checked out")
        assertContains(git("push", "-q", "origin", ":other", env = running).output, "refs/heads/other not tested: it is deleted")
        assertContains(git("hook", "run", "pre-push", "--", "origin", "somewhere", env = running).output, "nothing tested: no ref to push was named")
        assertEquals(emptyList(), builds())
    }

    @Test
    fun `a new branch is compared with the remote's default branch, and without one with the map's commit`() {
        pushing()
        val remote = done("rev-parse", "HEAD")
        done("checkout", "-qb", "feature"); write("f", "1\n"); done("commit", "-qam", "covered")
        val unknown = git("push", "-q", "origin", "feature", env = running)
        assertContains(unknown.output, "what the remote has is not known here")
        assertEquals("-q --console=plain --no-watch-fs yoriwakeRelated", builds().first())

        done("remote", "set-head", "origin", "main"); seen.delete()
        assertEquals(0, git("push", "-q", "origin", "feature:another", env = running).exit)
        assertEquals("-q --console=plain --no-watch-fs yoriwakeRelated -Pyoriwake.base=$remote", builds().first())
    }

    @Test
    fun `the Maven hooks differ from Gradle's in the commands alone`() {
        for (name in listOf("pre-commit", "pre-push")) {
            val gradle = File(sources, "demo/hooks/$name").readLines()
            val maven = File(sources, "demo-maven/hooks/$name").readLines()
            val own = { line: String -> listOf("list='", "base_flag=", "run_flag=").any(line::startsWith) }
            assertEquals(gradle.filterNot(own), maven.filterNot(own), name)
        }
    }
}
