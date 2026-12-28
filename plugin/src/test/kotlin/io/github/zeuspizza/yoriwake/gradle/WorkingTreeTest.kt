package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.report.percent
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The snapshot of what HEAD does not pin: changes `git diff` from the capture stamp cannot see.
class WorkingTreeTest {

    private fun git(dir: File, vararg args: String) {
        val exit = ProcessBuilder("git", *args).directory(dir).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
        assertEquals(0, exit, "git ${args.joinToString(" ")} failed")
    }

    /** A repository at [repo] whose Gradle root is [root], with one committed source. */
    private fun repo(repo: File, root: File = repo): File {
        git(repo, "init", "--initial-branch=main")
        File(root, "src/main/java/A.java").also { it.parentFile.mkdirs() }.writeText("class A {}")
        File(root, ".gitignore").writeText("build/\n.gradle/\n*.local\n")
        git(repo, "add", ".")
        git(repo, "-c", "user.email=t@e.com", "-c", "user.name=t", "-c", "commit.gpgsign=false",
            "commit", "-m", "base")
        return root
    }

    /** A map directory holding a map, so [WorkingTree.drift] has something to vouch for. */
    private fun mapDir(root: File, snapshot: String?): File {
        val dir = File(root, ".gradle/yoriwake/test").also { it.mkdirs() }
        File(dir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("1\n")
        snapshot?.let { File(dir, WorkingTree.SNAPSHOT_FILE).writeText(it) }
        return dir
    }

    private fun captured(root: File, excluded: List<String> = emptyList(), previous: String? = null) =
        WorkingTree.startSnapshot(root, assertNotNull(WorkingTree.listing(root, excluded)), previous)

    private fun moved(root: File, snapshot: String, excluded: List<String> = emptyList()): Set<String> =
        assertIs<WorkingTree.Drift.Moved>(WorkingTree.drift(root, mapDir(root, snapshot), excluded)).paths

    @Test
    fun `a dirty edit captured and then reverted is reported`(@TempDir dir: File) {
        // The hole the stamp alone leaves: HEAD is the stamp, the revert makes the file equal HEAD
        // again, and `git diff` from the stamp is empty -- while the records describe the edit.
        val root = repo(dir)
        val source = File(root, "src/main/java/A.java")
        source.writeText("class A { int edited; }")
        val snapshot = captured(root)
        source.writeText("class A {}")

        assertEquals(setOf("src/main/java/A.java"), moved(root, snapshot))
    }

    @Test
    fun `a file was there at the capture when its commit or its snapshot says so`(@TempDir dir: File) {
        val root = repo(dir, File(dir, "nested").also { it.mkdirs() })
        val sources = File(root, "src/main/java")
        File(sources, "Untracked.java").writeText("class Untracked {}")
        File(sources, "A.java").delete()
        val deleted = captured(root)
        File(sources, "New.java").writeText("class New {}")
        var padding = emptyList<String>()
        fun there(snapshot: String?, stamp: String = "HEAD") =
            WorkingTree.atCapture(root, mapDir(root, snapshot), stamp, listOf("A", "Untracked", "New").map { "src/main/java/$it.java" } + padding)
                .let { was -> listOf("A", "Untracked", "New").map { was("src/main/java/$it.java") } }

        assertEquals(listOf(false, true, false), there(deleted))
        File(dir, "nested/.gradle").deleteRecursively()
        assertEquals(listOf(true, false, false), there(null))
        padding = List(200) { "src/main/java/Other$it.java" }
        assertEquals(listOf(true, false, false), there(null), "more than the command line takes")
        assertEquals(listOf(null, null, null), there(null, stamp = "no-such-commit"))
    }

    @Test
    fun `an ignored file edited, added or removed is reported, and one left alone is not`(
        @TempDir dir: File,
    ) {
        val root = repo(dir)
        File(root, "edited.local").writeText("one")
        File(root, "removed.local").writeText("gone soon")
        File(root, "untouched.local").writeText("same")
        val snapshot = captured(root)

        File(root, "edited.local").writeText("two")
        File(root, "removed.local").delete()
        File(root, "added.local").writeText("new")
        // Rewritten with the same bytes: the stat moves, the content does not, and it must not
        // report -- or every regenerated ignored file forces every run.
        File(root, "untouched.local").writeText("same")

        assertEquals(setOf("added.local", "edited.local", "removed.local"), moved(root, snapshot))
    }

    @Test
    fun `an ignored script that can no longer be executed is reported, also by a copy of the map, and an older map tells nothing of it`(
        @TempDir dir: File,
    ) {
        Assumptions.assumeTrue(File.separatorChar == '/', "Windows has no such bit")
        val root = repo(dir)
        val (run, plain) = listOf("run.local", "plain.local").map { File(root, it).apply { writeText("x\n") } }
        assertTrue(run.setExecutable(true))
        val snapshot = captured(root)
        val copied = assertNotNull(WorkingTree.inAnotherPlace(snapshot, emptySet(), emptySet()))
        val again = assertNotNull(WorkingTree.inAnotherPlace(copied, emptySet(), emptySet()))
        val older = snapshot.replace(Regex(",[-x]\t"), "\t")
        for (each in listOf(snapshot, copied, again, older)) assertEquals(emptySet(), moved(root, each))

        assertTrue(run.setExecutable(false) && plain.setExecutable(true))

        assertEquals(setOf("run.local", "plain.local"), moved(root, snapshot))
        assertEquals(setOf("run.local", "plain.local"), moved(root, copied))
        assertEquals(setOf("run.local", "plain.local"), moved(root, again), "a copy of the copy")
        assertEquals(emptySet(), moved(root, older))
        val during = WorkingTree.reobserve(root, snapshot, WorkingTree.startStats(root, listOf("src/main/java/A.java"), emptyList()))
        assertEquals(setOf("run.local", "plain.local"), assertNotNull(WorkingTree.parseMoves(assertNotNull(during).moved)).paths.keys)
    }

    @Test
    fun `build output and gradle state are not snapshotted`(@TempDir dir: File) {
        val root = repo(dir)
        File(root, "build/classes/A.class").also { it.parentFile.mkdirs() }.writeText("x")
        File(root, "sub/out/B.class").also { it.parentFile.mkdirs() }.writeText("x")
        File(root, ".gradle/8/lock").also { it.parentFile.mkdirs() }.writeText("x")
        File(root, "sub/.gradle/lock").also { it.parentFile.mkdirs() }.writeText("x")
        // The Kotlin Gradle plugin's own state: a session marker per live compiler daemon.
        File(root, ".kotlin/sessions/kotlin-compiler-1.salive").also { it.parentFile.mkdirs() }.writeText("")
        File(root, "sub/.kotlin/errors/errors-1.log").also { it.parentFile.mkdirs() }.writeText("x")
        File(root, "kept.local").writeText("x")
        File(root, ".gitignore").appendText("sub/\n.kotlin/\n")

        val listed = assertNotNull(WorkingTree.listing(root, listOf("build", "sub/out")))

        // The .gitignore edit is tracked-dirty; the rest is the one ignored file that is not output.
        assertEquals(setOf(".gitignore", "kept.local"), listed.toSet())
    }

    @Test
    fun `git's answer for the listing leaves the Kotlin plugin's state out`(@TempDir dir: File) {
        // The configuration cache re-checks this answer; the filter alone would leave a build that
        // wrote `.kotlin` costing the next one its stored entry.
        val root = repo(dir)
        File(root, ".kotlin/sessions/kotlin-compiler-1.salive").also { it.parentFile.mkdirs() }.writeText("")
        File(root, "sub/.kotlin/errors/errors-1.log").also { it.parentFile.mkdirs() }.writeText("x")
        File(root, "kept.local").writeText("x")

        val said = assertNotNull(WorkingTree.askGit(emptyList()) { arguments ->
            ChangeDetection.directRunner(root).run(arguments)?.joinToString("\n")
        })

        assertEquals(listOf("kept.local"), said.untracked.split('\u0000').filter(String::isNotEmpty))
    }

    @Test
    fun `the Kotlin plugin's state written during a build is build state`(@TempDir dir: File) {
        // The listing's git answer leaves `.kotlin` out already; what the build writes there between
        // configuration and execution is held against this alone.
        val buildState = WorkingTree.buildState(repo(dir), emptyList())

        assertTrue(buildState(".kotlin/sessions/kotlin-compiler-1.salive"))
        assertTrue(buildState("sub/.kotlin/errors/errors-1.log"))
        assertFalse(buildState("src/kotlin/A.kt"))
    }

    @Test
    fun `the IntelliJ Platform plugin's cache is build state, a tracked file under it is not`(
        @TempDir dir: File,
    ) {
        val root = repo(dir)
        File(root, ".intellijPlatform/tracked.txt").also { it.parentFile.mkdirs() }.writeText("x")
        git(root, "add", ".")
        git(root, "-c", "user.email=t@e.com", "-c", "user.name=t", "-c", "commit.gpgsign=false",
            "commit", "-m", "tracked")
        File(root, ".intellijPlatform/tracked.txt").writeText("y")
        // Written by the plugin during the build, after the change set is taken, and never ignored.
        File(root, ".intellijPlatform/localPlatformArtifacts/ideaIC.xml").also { it.parentFile.mkdirs() }
            .writeText("x")
        File(root, "sub/.intellijPlatform/self-update.lock").also { it.parentFile.mkdirs() }.writeText("x")

        val listed = assertNotNull(WorkingTree.listing(root, emptyList()))

        assertEquals(setOf(".intellijPlatform/tracked.txt"), listed.toSet())
    }

    @Test
    fun `build directories are named relative to the root, and never as the whole tree`(
        @TempDir dir: File,
    ) {
        assertEquals(
            listOf("app/build", "build"),
            WorkingTree.excluded(
                dir,
                listOf(File(dir, "build").path, File(dir, "app/build").path, dir.path,
                    File(dir.parentFile, "elsewhere").path),
            ),
        )
    }

    @Test
    fun `a build directory that is or holds a module or its sources is no build output`(@TempDir dir: File) {
        fun output(buildDirs: List<String>, vararg modules: String) = WorkingTree.buildOutput(
            dir, buildDirs.map { File(dir, it).path }, modules.map { File(dir, it).path },
        )

        assertEquals(listOf("lib/target", "target"), output(listOf("target", "lib/target"), "", "lib"))
        // The module's own directory, its `src`, and one that a module lies below.
        assertEquals(emptyList(), output(listOf("lib", "app/src", "generated"), "lib", "app", "generated/api"))
        assertEquals(emptyList(), output(listOf("", "src"), ""))
        assertEquals(listOf("generated/api/target"), output(listOf("generated", "generated/api/target"), "", "generated/api"))
        // Beside a module or its `src`, or below it, under a name that starts alike.
        assertEquals(listOf("lib-out", "lib/src-gen", "lib/src/out"), output(listOf("lib-out", "lib/src-gen", "lib/src/out"), "lib"))
        // The sources a build script or a POM declares elsewhere than below `src`.
        val declared = listOf("gen/java", "app/src/main/java").map { File(dir, it).path }
        assertEquals(
            listOf("lib/target"),
            WorkingTree.buildOutput(dir, listOf("gen", "app/src/main", "lib/target").map { File(dir, it).path }, listOf(dir.path), declared),
        )
        // Shared by several modules, and outside the root.
        assertEquals(listOf("out"), output(listOf("out", "out", "../elsewhere"), "lib", "../lib"))
    }

    @Test
    fun `a stat that vouches for a file is trusted, and a racy one is not`(@TempDir dir: File) {
        val root = repo(dir)
        val file = File(root, "fixture.local").also { it.writeText("content") }
        val real = assertIs<WorkingTree.Present>(WorkingTree.observe(root, "fixture.local", null))
        val planted = real.copy(sha = "0".repeat(64))

        // Recorded well before the snapshot, stat unchanged: reused without hashing.
        val settled = WorkingTree.Snapshot(real.mtimeMillis + 60_000, mapOf("fixture.local" to planted))
        assertEquals(planted, WorkingTree.observe(root, "fixture.local", settled))

        // Recorded in the same instant it was last written: an edit in that tick of the same size
        // leaves the stat as it was, so the stat proves nothing and the file is read again.
        val racy = WorkingTree.Snapshot(real.mtimeMillis, mapOf("fixture.local" to planted))
        assertEquals(real.sha, assertIs<WorkingTree.Present>(WorkingTree.observe(root, "fixture.local", racy)).sha)
        assertTrue(file.isFile)
    }

    @Test
    fun `a recapture reuses what the stat vouches for`(@TempDir dir: File) {
        val root = repo(dir)
        File(root, "fixture.local").writeText("content")
        val stat = assertIs<WorkingTree.Present>(WorkingTree.observe(root, "fixture.local", null))
        val previous = WorkingTree.render(
            WorkingTree.Snapshot(
                stat.mtimeMillis + 60_000,
                mapOf("fixture.local" to stat.copy(sha = "0".repeat(64))),
            )
        )

        val recaptured = assertNotNull(WorkingTree.parse(captured(root, previous = previous)))

        assertEquals("0".repeat(64), (recaptured.entries["fixture.local"] as WorkingTree.Present).sha)
    }

    @Test
    fun `a build in a subdirectory lists paths relative to itself and nothing outside it`(
        @TempDir dir: File,
    ) {
        // `git diff` prints repository-relative paths and `ls-files` cwd-relative ones; the change
        // set is relative to the Gradle root, so both listings must arrive that way.
        val root = File(dir, "backend").also { it.mkdirs() }
        repo(dir, root)
        File(dir, "outside.local").writeText("not this build's")
        val source = File(root, "src/main/java/A.java")
        source.writeText("class A { int edited; }")
        File(root, "src/test/resources/fixture.local").also { it.parentFile.mkdirs() }.writeText("one")
        val snapshot = captured(root)
        assertEquals(
            setOf("src/main/java/A.java", "src/test/resources/fixture.local"),
            assertNotNull(WorkingTree.parse(snapshot)).entries.keys,
        )

        source.writeText("class A {}")
        File(root, "src/test/resources/fixture.local").writeText("two")
        File(dir, "outside.local").writeText("still not")

        assertEquals(
            setOf("src/main/java/A.java", "src/test/resources/fixture.local"),
            moved(root, snapshot),
        )
    }

    @Test
    fun `a map with no snapshot, or a damaged one, refuses, and no map at all does not`(
        @TempDir dir: File,
    ) {
        val root = repo(dir)
        val absent = WorkingTree.drift(root, mapDir(root, snapshot = null), emptyList())
        assertEquals(RefusalKind.SNAPSHOT_ABSENT, assertIs<WorkingTree.Drift.Unknown>(absent).kind)

        val whole = captured(root)
        // Cut short: one line fewer still parses line by line, which is why the footer counts.
        val truncated = whole.lines().filterNot { it.startsWith("end") }.joinToString("\n")
        val damaged = WorkingTree.drift(root, mapDir(root, truncated), emptyList())
        assertEquals(RefusalKind.SNAPSHOT_ABSENT, assertIs<WorkingTree.Drift.Unknown>(damaged).kind)

        val noMap = File(dir, "nomap").also { it.mkdirs() }
        assertEquals(WorkingTree.Drift.Moved(emptySet()), WorkingTree.drift(root, noMap, emptyList()))
    }

    @Test
    fun `a git that cannot list the tree is no answer, not an empty one`(@TempDir dir: File) {
        val root = repo(dir)
        val snapshot = captured(root)

        assertEquals(
            WorkingTree.Drift.Unlisted,
            WorkingTree.drift(root, mapDir(root, snapshot), emptyList()) { null },
        )
        assertNull(WorkingTree.listing(root, emptyList()) { null })
    }

    // Where a capture starts and where it ends: a path touched in between is unknown, even when its
    // content returned.

    private fun tracked(root: File): List<String> =
        ProcessBuilder("git", "ls-files", "-z").directory(root).start().inputStream.bufferedReader().readText()
            .split('\u0000').filter(String::isNotEmpty)

    private fun started(root: File): Pair<String, String> =
        WorkingTree.startSnapshot(root, assertNotNull(WorkingTree.listing(root, emptyList())), null) to
            WorkingTree.startStats(root, tracked(root), emptyList())

    /** A write that leaves the bytes as they were, late enough to move the stat. */
    private fun rewriteSame(file: File) {
        val bytes = file.readBytes()
        Thread.sleep(20)
        file.writeBytes(bytes)
    }

    private fun reobserved(root: File, start: Pair<String, String>) =
        assertNotNull(WorkingTree.parse(assertNotNull(WorkingTree.reobserve(root, start.first, start.second)).undated)).entries

    @Test
    fun `a capture where nothing moved ends with the snapshot it started with`(@TempDir dir: File) {
        val root = repo(dir)
        File(root, "fixture.local").writeText("one")
        val start = started(root)

        assertEquals(assertNotNull(WorkingTree.parse(start.first)).entries, reobserved(root, start))
    }

    @Test
    fun `an untracked file rewritten with the same content during a capture is unknown`(@TempDir dir: File) {
        val root = repo(dir)
        val fixture = File(root, "fixture.local").also { it.writeText("one") }
        val start = started(root)

        rewriteSame(fixture)

        assertEquals(WorkingTree.Unknown, reobserved(root, start)["fixture.local"])
    }

    @Test
    fun `a tracked file rewritten and restored during a capture is unknown`(@TempDir dir: File) {
        val root = repo(dir)
        val source = File(root, "src/main/java/A.java")
        val start = started(root)

        source.writeText("class A { int edited; }")
        Thread.sleep(20)
        source.writeText("class A {}")

        val entries = reobserved(root, start)
        assertEquals(WorkingTree.Unknown, entries["src/main/java/A.java"])
        // And a selecting run then reports it, though it equals HEAD again.
        assertContains(moved(root, assertNotNull(WorkingTree.reobserve(root, start.first, start.second)).undated), "src/main/java/A.java")
    }

    @Test
    fun `a tracked IDE file rewritten and restored during a capture is unknown only under ideStateStrict`(@TempDir dir: File) {
        val root = repo(dir)
        val style = File(root, ".idea/codeStyles/Project.xml").also { it.parentFile.mkdirs() }
        style.writeText("<style/>")
        val output = File(root, "out/.idea/misc.xml").also { it.parentFile.mkdirs() }
        output.writeText("<misc/>")
        git(root, "add", "-f", ".")
        git(root, "-c", "user.email=t@e.com", "-c", "user.name=t", "-c", "commit.gpgsign=false", "commit", "-m", "ide")
        assertFalse("out/.idea/misc.xml" in WorkingTree.startStats(root, tracked(root), listOf("out")))
        val start = started(root)

        style.writeText("<edited/>")
        Thread.sleep(20)
        style.writeText("<style/>")

        // With the setting off a run finds the same paths changed as before: none.
        assertFalse(".idea/codeStyles/Project.xml" in reobserved(root, start))
        val strict = assertNotNull(WorkingTree.reobserve(root, start.first, start.second, ideStateStrict = true)).undated
        assertEquals(WorkingTree.Unknown, assertNotNull(WorkingTree.parse(strict)).entries[".idea/codeStyles/Project.xml"])
    }

    /** Whether this platform's stat token carries a ctime, which only a hard link moves alone. */
    /** Windows has the size and the time of the last write alone. */
    private fun ctimeInToken(file: File) = WorkingTree.statToken(file.toPath()).orEmpty().split(',').size > 2

    private fun hardLink(root: File, source: File) {
        // Late enough to move the ctime; a second name for the same file, as Maven 4 installs a POM.
        Thread.sleep(20)
        Files.createLink(File(root, "linked.local").toPath(), source.toPath())
    }

    @Test
    fun `a tracked file given a hard link during a capture is judged by its content`(@TempDir dir: File) {
        val root = repo(dir)
        val source = File(root, "src/main/java/A.java")
        Assumptions.assumeTrue(ctimeInToken(source))
        val start = started(root)

        hardLink(root, source)

        assertNull(reobserved(root, start)["src/main/java/A.java"])
    }

    @Test
    fun `a dirty file given a hard link during a capture is judged by its content`(@TempDir dir: File) {
        val root = repo(dir)
        val source = File(root, "src/main/java/A.java").also { it.writeText("class A { int dirty; }") }
        Assumptions.assumeTrue(ctimeInToken(source))
        val start = started(root)

        hardLink(root, source)

        assertIs<WorkingTree.Present>(reobserved(root, start)["src/main/java/A.java"])
    }

    @Test
    fun `a clean tracked file left with other bytes of its size and its mtime restored is unknown`(@TempDir dir: File) {
        val root = repo(dir)
        val source = File(root, "src/main/java/A.java")
        Assumptions.assumeTrue(ctimeInToken(source))
        val start = started(root)
        val mtime = Files.getLastModifiedTime(source.toPath())

        Thread.sleep(20)
        // Only the ctime differs from what git's index holds, so git must hash it to list it.
        source.writeText("class B {}")
        Files.setLastModifiedTime(source.toPath(), mtime)

        assertEquals(WorkingTree.Unknown, reobserved(root, start)["src/main/java/A.java"])
    }

    @Test
    fun `a dirty file rewritten with other bytes of its size and its mtime restored is unknown`(@TempDir dir: File) {
        val root = repo(dir)
        val source = File(root, "src/main/java/A.java").also { it.writeText("class A { int dirty; }") }
        Assumptions.assumeTrue(ctimeInToken(source))
        val start = started(root)
        val mtime = Files.getLastModifiedTime(source.toPath())

        Thread.sleep(20)
        source.writeText("class A { int other; }")
        Files.setLastModifiedTime(source.toPath(), mtime)

        assertEquals(WorkingTree.Unknown, reobserved(root, start)["src/main/java/A.java"])
    }

    @Test
    fun `a tracked file deleted during a capture is unknown`(@TempDir dir: File) {
        val root = repo(dir)
        val start = started(root)

        File(root, "src/main/java/A.java").delete()

        assertEquals(WorkingTree.Unknown, reobserved(root, start)["src/main/java/A.java"])
    }

    @Test
    fun `a start file is read only by the build that wrote it`(@TempDir dir: File) {
        val file = File(dir, "start")
        file.writeText("yoriwake-start\tmine\ncontent")

        assertEquals("content", WorkingTree.readStart(file, "mine"))
        // Rewritten by another build configuring meanwhile, or never written by this one.
        assertNull(WorkingTree.readStart(file, "theirs"))
        assertNull(WorkingTree.readStart(file, null))
        assertNull(WorkingTree.readStart(File(dir, "absent"), "mine"))
    }

    @Test
    fun `a capture without its start reading of the tree writes no snapshot`(@TempDir dir: File) {
        val root = repo(dir)
        val start = started(root)

        assertNull(WorkingTree.reobserve(root, start.first, null))
        assertNull(WorkingTree.reobserve(root, null, start.second))
    }

    // What moved during a capture, recorded beside the snapshot it ends with.

    private fun movedDuring(root: File, start: Pair<String, String>): Map<String, WorkingTree.Move> =
        assertNotNull(WorkingTree.parseMoves(assertNotNull(WorkingTree.reobserve(root, start.first, start.second)).moved)).paths

    @Test
    fun `a capture records the untracked files it created, rewrote and deleted`(@TempDir dir: File) {
        val root = repo(dir)
        File(root, "rewritten.local").writeText("one")
        File(root, "deleted.local").writeText("gone soon")
        File(root, "untouched.local").writeText("same")
        val start = started(root)

        File(root, "created.local").writeText("new")
        File(root, "rewritten.local").writeText("two")
        File(root, "deleted.local").delete()

        assertEquals(
            mapOf(
                "created.local" to WorkingTree.Move.CREATED,
                "rewritten.local" to WorkingTree.Move.CHANGED,
                "deleted.local" to WorkingTree.Move.DELETED,
            ),
            movedDuring(root, start),
        )
    }

    @Test
    fun `a capture where nothing moved records no path`(@TempDir dir: File) {
        val root = repo(dir)
        File(root, "fixture.local").writeText("one")
        val start = started(root)

        assertEquals(emptyMap(), movedDuring(root, start))
    }

    @Test
    fun `a tracked file rewritten during a capture is not recorded as moved`(@TempDir dir: File) {
        val root = repo(dir)
        val start = started(root)

        File(root, "src/main/java/A.java").writeText("class A { int edited; }")

        assertEquals(emptyMap(), movedDuring(root, start))
    }

    @Test
    fun `a file unreadable where a capture starts and ends is not recorded as moved`(@TempDir dir: File) {
        val root = repo(dir)
        val secret = File(root, "secret.local").also { it.writeText("hidden") }
        org.junit.jupiter.api.Assumptions.assumeTrue(makeUnreadable(secret), "this user can read a file denied to it (root?)")
        try {
            val start = started(root)
            assertEquals(WorkingTree.Unknown, assertNotNull(WorkingTree.parse(start.first)).entries["secret.local"])

            assertEquals(emptyMap(), movedDuring(root, start))
        } finally {
            makeReadable(secret)
        }
    }

    @Test
    fun `the moved paths survive the file, and a file cut short is refused`() {
        val moves = WorkingTree.Moves(
            7L,
            mapOf("a\tb.local" to WorkingTree.Move.CREATED, "c%d.local" to WorkingTree.Move.CHANGED, "e\nf.local" to WorkingTree.Move.DELETED),
        )
        val text = WorkingTree.renderMoves(moves)
        val parsed = assertNotNull(WorkingTree.parseMoves(text))

        assertEquals(7L, parsed.takenMillis)
        assertEquals(moves.paths, parsed.paths)
        assertNull(WorkingTree.parseMoves(text.lines().dropLast(2).joinToString("\n")))
        assertNull(WorkingTree.parseMoves(text.replaceFirst("created", "touched")))
    }

    @Test
    fun `the moved paths are read only beside the snapshot they were written with`(@TempDir dir: File) {
        val moves = WorkingTree.Moves(7L, mapOf("run.log" to WorkingTree.Move.CREATED))
        File(dir, WorkingTree.MOVED_FILE).writeText(WorkingTree.renderMoves(moves))

        assertEquals(moves.paths, WorkingTree.capturedMoves(dir, 7L))
        assertNull(WorkingTree.capturedMoves(dir, 8L))
        assertNull(WorkingTree.capturedMoves(dir, null))
        assertNull(WorkingTree.capturedMoves(File(dir, "absent"), 7L))
    }

    @Test
    fun `a path with a tab, a newline or a percent sign survives the file`(@TempDir dir: File) {
        val paths = listOf("a\tb.local", "c\nd.local", "e%09f.local", "g\rh.local")
        val snapshot = WorkingTree.Snapshot(1L, paths.associateWith { WorkingTree.Absent })

        assertEquals(paths.toSet(), assertNotNull(WorkingTree.parse(WorkingTree.render(snapshot))).entries.keys)
    }

    @Test
    fun `a drift crosses the value source intact`() {
        val drifts = listOf(
            WorkingTree.Drift.Moved(setOf("a.local", "b/c.local")),
            WorkingTree.Drift.Moved(emptySet()),
            WorkingTree.Drift.Unlisted,
            WorkingTree.Drift.Unknown(RefusalKind.SNAPSHOT_ABSENT, "why"),
        )
        drifts.forEach { assertEquals(it, WorkingTree.decode(WorkingTree.encode(it))) }
        assertEquals(WorkingTree.Drift.Unlisted, WorkingTree.decode(null))
        assertEquals(WorkingTree.Drift.Unlisted, WorkingTree.decode("garbage"))
    }

    private val key = "0123456789abcdef0123456789abcdef"

    @Test
    fun `an environment file is kept hidden with a protection, and moves as it did by what a reader can compare`(@TempDir dir: File) {
        val root = repo(dir)
        val mapDir = File(dir, "map").apply { mkdirs() }
        val file = File(root, ".env").apply { writeText("TOKEN=hunter2") }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        fun snapshot(protection: ValueDigests.Protection): WorkingTree.Snapshot {
            val start = started(root)
            val text = assertNotNull(
                WorkingTree.reobserve(root, start.first, start.second, hidden = { path, content -> WorkingTree.hiddenForm(mapDir, protection, path, content) }),
            ).undated
            assertFalse(sha in text, text)
            assertFalse("${file.length()}," in text.lines().single { it.endsWith("\t.env") }, text)
            return assertNotNull(WorkingTree.parse(text))
        }
        fun moved(snapshot: WorkingTree.Snapshot, reader: String?): Boolean {
            File(mapDir, WorkingTree.SNAPSHOT_FILE).writeText(WorkingTree.render(snapshot))
            File(mapDir, io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("7\n")
            return ".env" in (WorkingTree.driftOver(root, mapDir, listOf(".env"), reader) as WorkingTree.Drift.Moved).paths
        }

        val keyed = snapshot(ValueDigests.Protection(emptyList(), key))
        val withheld = snapshot(ValueDigests.Protection(listOf(".env"), null))
        assertFalse(moved(keyed, key))
        assertTrue(moved(keyed, null), "what cannot be compared counts as moved")
        assertFalse(moved(withheld, null))
        file.writeText("TOKEN=hunter3")
        assertTrue(moved(keyed, key))
        assertFalse(moved(withheld, null), "a listed file is compared for its presence")
        assertTrue(moved(WorkingTree.Snapshot(1, mapOf(".env" to WorkingTree.Hidden("unreadable"))), key), "unreadable matches nothing")
        file.delete()
        assertTrue(moved(keyed, null))
        assertTrue(moved(withheld, null))
    }

    @Test
    fun `a start file that hides a path holds nothing of it and still tells whether it moved`(@TempDir dir: File) {
        val root = repo(dir)
        val file = File(root, ".env").apply { writeText("TOKEN=hunter2") }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        val stats = started(root).second
        val listed = assertNotNull(WorkingTree.listing(root, emptyList()))
        val start = WorkingTree.startSnapshot(root, listed, null) { it == ".env" }
        assertFalse(sha in start, start)

        fun state() = assertNotNull(WorkingTree.parse(assertNotNull(WorkingTree.reobserve(root, start, stats)).undated)).entries[".env"]
        assertEquals(sha, (state() as WorkingTree.Present).sha)
        // Restored to the same content, it was still touched.
        Thread.sleep(20)
        file.writeText("TOKEN=hunter2")
        assertEquals(WorkingTree.Unknown, state())
        // An earlier build's is no reading of the file's state to reuse.
        assertContains(WorkingTree.startSnapshot(root, listed, start), sha)
    }

    @Test
    fun `a listed file git tracks that was edited when recorded counts as moved once the edit is reverted`(@TempDir dir: File) {
        val root = repo(dir)
        val mapDir = mapDir(root, null)
        // Below a build directory too: the tree's readings leave those out, git's answer does not.
        val source = "src/main/java/A.java"
        val built = "build/local.properties"
        File(root, "build.gradle.kts").writeText("")
        File(root, built).apply { parentFile.mkdirs() }.writeText("token=a")
        git(root, "add", "-f", ".")
        git(root, "-c", "user.email=t@e.com", "-c", "user.name=t", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "a tracked file below a build directory")
        val paths = listOf(source, built)
        val committed = paths.associateWith { File(root, it).readText() }
        fun movedAfterRevert(reader: String?, protection: ValueDigests.Protection): Set<String> {
            paths.forEach { File(root, it).writeText("edited") }
            val start = started(root)
            val snapshot = assertNotNull(
                WorkingTree.reobserve(root, start.first, start.second, hidden = { path, sha -> WorkingTree.hiddenForm(mapDir, protection, path, sha) }),
            ).undated
            File(mapDir, WorkingTree.SNAPSHOT_FILE).writeText(snapshot)
            committed.forEach { (path, text) -> File(root, path).writeText(text) }
            return (WorkingTree.driftOver(root, mapDir, emptyList(), reader) as WorkingTree.Drift.Moved).paths
        }
        assertEquals(paths.toSet(), movedAfterRevert(null, ValueDigests.Protection(paths, null)))
        assertEquals(paths.toSet(), movedAfterRevert(key, ValueDigests.Protection(paths, key)))
    }
}
