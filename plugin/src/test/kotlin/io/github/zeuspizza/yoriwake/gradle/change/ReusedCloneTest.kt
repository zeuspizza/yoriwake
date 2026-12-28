package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What an earlier build, or a developer, can leave in a clone that keeps a change out of git's answers: each
 * state is set as it would be left there, and the change is still told.
 */
class ReusedCloneTest {

    private val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    @TempDir
    lateinit var clone: File

    private val head get() = said(clone, "rev-parse", "HEAD")

    private fun said(dir: File, vararg arguments: String): String {
        val process = ProcessBuilder(
            listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false", "-c", "protocol.file.allow=always") + arguments
        ).directory(dir).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "git ${arguments.joinToString(" ")}")
        return output.trim()
    }

    private fun write(path: String, text: String) = File(clone, path).apply { parentFile.mkdirs() }.also { it.writeText(text) }

    /** The paths of the change set since [base]. */
    private fun changedSince(base: String, root: File = clone) = ChangeDetection.changedPaths(ChangeDetection.directRunner(root), root, base)

    /** What a capture hashes and a selecting run compares: every path HEAD does not pin. */
    private fun unpinned(root: File = clone) = assertNotNull(WorkingTree.listing(root, emptyList())).toSet()

    @BeforeEach
    fun committed() {
        said(clone, "init", "-q", "-b", "main")
        // Its own, so that a machine's setting changes no byte these tests compare.
        said(clone, "config", "core.autocrlf", "false")
        write("app/a.txt", "one\n")
        write("app/b.txt", "one\n")
        write("beside.txt", "one\n")
        // Long before the index is written: git reads a file as new as its index again, whatever it was told.
        clone.walk().filter { it.isFile && ".git" !in it.path.split(File.separatorChar) }.forEach { it.setLastModified(1_500_000_000_000) }
        said(clone, "add", "-A")
        said(clone, "commit", "-q", "-m", "base")
    }

    @Test
    fun `a commit another one stands in for is still what the change is told against`() {
        val base = head
        write("app/a.txt", "two\n")
        said(clone, "commit", "-q", "-am", "hidden")
        said(clone, "replace", base, "HEAD")

        assertEquals("", said(clone, "diff", "--name-only", base, "HEAD"), "git's own answer")
        assertEquals(listOf("app/a.txt"), changedSince(base))
        assertEquals("one\n", ChangeDetection.rawGit(clone, listOf("show", "$base:./app/a.txt")))
    }

    @Test
    fun `a commit given another parent keeps its own, so its line asking for a full run is read`() {
        val base = head
        write("app/a.txt", "two\n")
        said(clone, "commit", "-q", "-am", "edit\n\nyoriwake: full")
        val edited = head
        write("app/b.txt", "two\n")
        said(clone, "commit", "-q", "-am", "edit")
        File(clone, ".git/info").mkdirs()
        write(".git/info/grafts", "$head $base\n$edited\n")

        val ancestor = ChangeDetection.directRunner(clone).run(listOf("merge-base", "HEAD", edited))
        assertEquals(listOf(edited), ancestor)
        val read = ChangeDetection.scanCommitMessages({ ChangeDetection.rawGit(clone, it) }, base) as ChangeDetection.CommitScan.Read
        assertEquals(edited, read.marked?.sha)
    }

    @Test
    fun `a commit message is read whatever encoding the clone has git write`() {
        val base = head
        said(clone, "commit", "-q", "--allow-empty", "-m", "yoriwake: full")
        said(clone, "config", "i18n.logOutputEncoding", "UTF-16")

        val read = ChangeDetection.scanCommitMessages({ ChangeDetection.rawGit(clone, it) }, base) as ChangeDetection.CommitScan.Read
        assertEquals(head, read.marked?.sha)
    }

    @Test
    fun `a file monitor that names no file hides no edit`() {
        val hook = write(".git/monitor", "#!/bin/sh\nprintf 'token\\0'\n").apply { setExecutable(true) }
        said(clone, "config", "core.fsmonitor", hook.absolutePath.replace(File.separatorChar, '/'))
        said(clone, "update-index", "--fsmonitor")
        repeat(2) { said(clone, "status") }
        write("app/a.txt", "two\n")

        assertEquals("", said(clone, "diff", "--name-only", "HEAD"), "git's own answer")
        assertEquals(listOf("app/a.txt"), changedSince("HEAD"))
        assertEquals(setOf("app/a.txt"), unpinned())
    }

    @Test
    fun `an edit that keeps a file's size and time is seen by its change time`() {
        assumeFalse(windows, "Windows keeps no such time")
        val file = File(clone, "app/a.txt").toPath()
        for (setting in listOf("core.trustctime" to "false", "core.checkStat" to "minimal")) {
            said(clone, "config", setting.first, setting.second)
            Files.writeString(file, "one\n")
            Files.setLastModifiedTime(file, FileTime.fromMillis(1_500_000_000_000))
            said(clone, "update-index", "--really-refresh")
            // Most builds of git compare the change time in whole seconds.
            Thread.sleep(1_100)
            Files.writeString(file, "two\n")
            Files.setLastModifiedTime(file, FileTime.fromMillis(1_500_000_000_000))

            assertEquals("", said(clone, "diff", "--name-only", "HEAD"), "git's own answer with $setting")
            assertEquals(listOf("app/a.txt"), changedSince("HEAD"), "$setting")
            said(clone, "config", "--unset", setting.first)
        }
    }

    @Test
    fun `a change beside the build's own directory counts where diffs are of the current directory alone`() {
        val base = head
        write("beside.txt", "two\n")
        said(clone, "commit", "-q", "-am", "beside")
        said(clone, "config", "diff.relative", "true")

        assertEquals("", said(File(clone, "app"), "diff", "--name-only", base), "git's own answer")
        assertEquals(listOf("beside.txt"), changedSince(base, File(clone, "app")))
    }

    @Test
    fun `where git compares another directory than the build's, it has no answer`(@TempDir other: File) {
        val base = head
        said(clone, "worktree", "add", "-q", "--detach", File(other, "linked").path)
        assertEquals(emptySet(), unpinned(File(other, "linked")), "a linked worktree is no other directory")
        assertEquals(emptyList(), changedSince(base, File(other, "linked")))
        write("app/a.txt", "two\n")
        assertEquals(listOf("app/a.txt"), changedSince(base))
        listOf("app/a.txt", "app/b.txt", "beside.txt").forEach { File(other, it).apply { parentFile.mkdirs() }.writeText("one\n") }
        said(clone, "config", "core.worktree", other.path)

        assertEquals("", said(clone, "diff", "--name-only", base), "git's own answer")
        assertNull(WorkingTree.listing(clone, emptyList()), "what a run selects on, and a map is dated by")
        assertNull(ChangeDetection.status(ChangeDetection.directRunner(clone)), "whether the tree is clean")
    }

    @Test
    fun `an edit git was told to overlook is listed, and an overlooked file that holds what was committed is not`() {
        for (flag in listOf("assume-unchanged", "skip-worktree")) {
            said(clone, "update-index", "--$flag", "app/a.txt", "app/b.txt", "beside.txt")
            assertEquals(emptySet(), unpinned(), flag)
            write("app/a.txt", "two\n")
            write("beside.txt", "two\n")

            assertEquals("", said(clone, "diff", "--name-only", "HEAD"), "git's own answer with $flag")
            assertEquals(setOf("app/a.txt", "beside.txt"), unpinned(), flag)
            assertEquals(setOf("a.txt", "../beside.txt"), unpinned(File(clone, "app")), flag)
            assertEquals(listOf(" M app/a.txt", " M beside.txt"), ChangeDetection.status(ChangeDetection.directRunner(clone)), "not a clean tree with $flag")
            write("app/a.txt", "one\n")
            write("beside.txt", "one\n")
            said(clone, "update-index", "--no-$flag", "app/a.txt", "app/b.txt", "beside.txt")
        }
    }

    @Test
    fun `an overlooked file git writes otherwise than it keeps it is listed only once it is edited`() {
        write(".gitattributes", "*.txt text eol=crlf\n")
        said(clone, "add", "-A")
        said(clone, "commit", "-q", "-m", "endings")
        val file = write("app/a.txt", "one\r\n")
        said(clone, "update-index", "--assume-unchanged", "app/a.txt")
        assertEquals(emptySet(), unpinned())
        file.writeText("two\r\n")

        assertEquals(setOf("app/a.txt"), unpinned())
    }

    @Test
    fun `a marked file that is gone is listed, and one a sparse checkout may leave out makes no tree unclean`() {
        said(clone, "update-index", "--assume-unchanged", "app/a.txt")
        said(clone, "update-index", "--skip-worktree", "app/b.txt")
        File(clone, "app/a.txt").delete()
        File(clone, "app/b.txt").delete()

        assertEquals(setOf("app/a.txt", "app/b.txt"), unpinned())
        assertEquals(listOf(" M app/a.txt"), ChangeDetection.status(ChangeDetection.directRunner(clone)))
        // Gone at the capture too is no change; there again is one.
        val snapshot = assertNotNull(WorkingTree.parse(WorkingTree.startSnapshot(clone, unpinned().toList(), null)))
        assertEquals(emptySet(), WorkingTree.moved(clone, snapshot, unpinned()))
        write("app/b.txt", "one\n")
        assertEquals(setOf("app/b.txt"), WorkingTree.moved(clone, snapshot, unpinned()))
    }

    @Test
    fun `an overlooked file that can be executed now is listed`() {
        assumeFalse(windows, "Windows has no such bit")
        said(clone, "update-index", "--assume-unchanged", "app/a.txt")
        File(clone, "app/a.txt").setExecutable(true)

        assertEquals(setOf("app/a.txt"), unpinned())
    }

    @Test
    fun `a path git is asked for is no literal name though a git command above the build says so`() {
        val listed = ChangeDetection.rawGitIn(clone, listOf("ls-files", "--", ":/"), given = mapOf("GIT_LITERAL_PATHSPECS" to "1"))

        assertEquals("app/a.txt\napp/b.txt\nbeside.txt\n", listed)
    }

    @Test
    fun `a full run asked for in a commit a shallow clone leaves out cannot be told`(@TempDir other: File) {
        val base = head
        said(clone, "checkout", "-q", "-b", "side")
        said(clone, "commit", "-q", "--allow-empty", "-m", "yoriwake: full")
        said(clone, "commit", "-q", "--allow-empty", "-m", "last")
        // Signed, by nobody.
        val signature = "gpgsig -----BEGIN PGP SIGNATURE-----\n \n aaaa\n -----END PGP SIGNATURE-----\n"
        val signed = write(".git/signed", said(clone, "cat-file", "commit", "HEAD").replaceFirst("\n\n", "\n$signature\n") + "\n")
        said(clone, "reset", "-q", "--hard", said(clone, "hash-object", "-t", "commit", "-w", signed.path))
        val last = head
        said(clone, "checkout", "-q", "main")
        said(clone, "commit", "-q", "--allow-empty", "-m", "beside")
        said(clone, "merge", "-q", "--no-ff", "-m", "merged", "side")
        fun scan() = ChangeDetection.scanCommitMessages({ ChangeDetection.rawGit(clone, it) }, base)
        assertNotNull((scan() as ChangeDetection.CommitScan.Read).marked)
        write(".git/shallow", "$last\n")

        assertIs<ChangeDetection.CommitScan.Failed>(scan())
        said(clone, "config", "log.showSignature", "true")
        assertIs<ChangeDetection.CommitScan.Failed>(scan(), "where git writes what it thinks of a signature before the commit")
        // A clone of one commit, asked about from that commit on, leaves none out.
        said(other, "clone", "-q", "--depth", "1", "file://${clone.absolutePath.replace(File.separatorChar, '/')}", "one")
        val one = File(other, "one")
        assertIs<ChangeDetection.CommitScan.Read>(ChangeDetection.scanCommitMessages({ ChangeDetection.rawGit(one, it) }, said(one, "rev-parse", "HEAD")))
    }

    @Test
    fun `an overlooked link is compared by where it leads`() {
        assumeFalse(windows, "links need a privilege on Windows")
        val link = File(clone, "app/link").toPath()
        Files.createSymbolicLink(link, File("a.txt").toPath())
        said(clone, "add", "-A")
        said(clone, "commit", "-q", "-m", "link")
        said(clone, "update-index", "--assume-unchanged", "app/link")
        assertEquals(emptySet(), unpinned())
        Files.delete(link)
        Files.createSymbolicLink(link, File("b.txt").toPath())

        assertEquals(setOf("app/link"), unpinned())
    }

    @Test
    fun `an edit overlooked in a submodule, or a submodule overlooked itself, is told as the submodule`(@TempDir other: File) {
        said(other, "init", "-q")
        File(other, "mode.txt").writeText("strict\n")
        said(other, "add", "-A")
        said(other, "commit", "-q", "-m", "lib")
        said(clone, "submodule", "add", "-q", other.path, "lib")
        said(clone, "commit", "-q", "-am", "lib")
        assertEquals(emptySet(), unpinned())

        said(File(clone, "lib"), "update-index", "--assume-unchanged", "mode.txt")
        assertEquals(emptySet(), unpinned())
        File(clone, "lib/mode.txt").writeText("lenient\n")
        assertEquals(setOf("lib"), unpinned())
        assertEquals(setOf("../lib"), unpinned(File(clone, "app")))

        said(File(clone, "lib"), "checkout", "-q", "-f", "HEAD")
        said(File(clone, "lib"), "update-index", "--no-assume-unchanged", "mode.txt")
        said(clone, "update-index", "--assume-unchanged", "lib")
        assertEquals(setOf("lib"), unpinned())
    }

    /** [clone] with a repository in `lib` it holds as a submodule that `.gitmodules` does not name. */
    private fun embedded(): File {
        val lib = File(clone, "lib").apply { mkdirs() }
        said(lib, "init", "-q")
        said(lib, "config", "core.autocrlf", "false")
        File(lib, "mode.txt").writeText("strict\n")
        said(lib, "add", "-A")
        said(lib, "commit", "-q", "-m", "lib")
        said(clone, "add", "lib")
        said(clone, "commit", "-q", "-m", "lib")
        assertEquals(emptySet(), unpinned())
        return lib
    }

    @Test
    fun `an edit is overlooked in a submodule gitmodules does not name, and in one that lost its repository`() {
        val lib = embedded()
        said(lib, "update-index", "--assume-unchanged", "mode.txt")
        File(lib, "mode.txt").writeText("lenient\n")
        assertEquals(setOf("lib"), unpinned())

        assertTrue(File(lib, ".git").renameTo(File(clone, ".git/lost")))
        assertEquals(emptyList(), changedSince("HEAD"), "git's own answer")
        assertEquals(setOf("lib"), unpinned())
    }

    @Test
    fun `a submodule whose files are gone since the capture is moved, and so is one checked out since`() {
        val lib = embedded()
        fun captured() = assertNotNull(WorkingTree.parse(WorkingTree.startSnapshot(clone, unpinned().toList(), null)))
        val with = captured()
        assertTrue(File(lib, ".git").renameTo(File(clone, ".git/lost")))
        assertTrue(File(lib, "mode.txt").renameTo(File(clone, ".git/mode.txt")))
        assertEquals("", said(clone, "status", "--porcelain"), "git's own answer")

        assertEquals(setOf("lib"), WorkingTree.moved(clone, with, unpinned()))
        assertEquals(emptyList(), ChangeDetection.status(ChangeDetection.directRunner(clone)), "it is no edit")
        val without = captured()
        assertEquals(emptySet(), WorkingTree.moved(clone, without, unpinned()), "a clone that never has it narrows")
        assertTrue(File(clone, ".git/lost").renameTo(File(lib, ".git")))
        assertTrue(File(clone, ".git/mode.txt").renameTo(File(lib, "mode.txt")))
        assertEquals(setOf("lib"), WorkingTree.moved(clone, without, unpinned()))
    }

    @Test
    fun `a submodule nested in another that is gone since the capture is moved, and a clone that never had it narrows`(@TempDir other: File) {
        val (inner, middle) = listOf("inner", "middle").map { name ->
            File(other, name).apply { mkdirs() }.also { said(it, "init", "-q"); File(it, "mode.txt").writeText("strict\n"); said(it, "add", "-A"); said(it, "commit", "-q", "-m", name) }
        }
        said(middle, "submodule", "--quiet", "add", inner.path, "inner")
        said(middle, "commit", "-q", "-m", "inner")
        said(clone, "submodule", "--quiet", "add", middle.path, "mid")
        said(clone, "submodule", "--quiet", "update", "--init", "--recursive")
        said(clone, "commit", "-q", "-am", "mid")
        fun captured() = assertNotNull(WorkingTree.parse(WorkingTree.startSnapshot(clone, unpinned().toList(), null)))
        val with = captured()

        said(File(clone, "mid"), "submodule", "--quiet", "deinit", "-f", "inner")

        assertEquals("", said(clone, "status", "--porcelain"), "git's own answer")
        assertEquals(setOf("mid/inner"), WorkingTree.moved(clone, with, unpinned()))
        val without = captured()
        assertEquals(emptySet(), WorkingTree.moved(clone, without, unpinned()))
        said(File(clone, "mid"), "submodule", "--quiet", "update", "--init")
        assertEquals(setOf("mid/inner"), WorkingTree.moved(clone, without, unpinned()))
    }

    @Test
    fun `a new file in a submodule counts whatever its configuration shows, and one compared elsewhere has no answer`(@TempDir other: File) {
        val lib = embedded()
        said(lib, "config", "status.showUntrackedFiles", "no")
        File(lib, "new.txt").writeText("new\n")
        assertEquals("", said(clone, "diff", "--name-only", "HEAD"), "git's own answer")
        assertEquals(listOf("lib"), changedSince("HEAD"))

        File(other, "mode.txt").writeText("strict\n")
        said(lib, "config", "core.worktree", other.path)
        assertNull(WorkingTree.listing(clone, emptyList()))
    }

    @Test
    fun `an overlooked edit made since the capture is moved, and one the capture saw is not`() {
        said(clone, "update-index", "--skip-worktree", "app/a.txt", "app/b.txt")
        write("app/a.txt", "mine\n")
        val snapshot = assertNotNull(WorkingTree.parse(WorkingTree.startSnapshot(clone, unpinned().toList(), null)))
        write("app/b.txt", "mine\n")

        assertEquals(setOf("app/b.txt"), WorkingTree.moved(clone, snapshot, unpinned()))
        write("app/a.txt", "one\n")
        assertEquals(setOf("app/a.txt", "app/b.txt"), WorkingTree.moved(clone, snapshot, unpinned()))
    }

    @Test
    fun `the server and the replay give git the same settings`() {
        val source = File("../mcp/src/main/java/io/github/zeuspizza/yoriwake/mcp/GitCommand.java").readText()

        assertEquals(ChangeDetection.settings(LetterCase.IGNORED), Regex("\"([^\"]+)\"").findAll(source.substringAfter("List.of(").substringBefore(");")).map { it.groupValues[1] }.toList())
    }

    @Test
    fun `names are compared with their letter case wherever the file system tells it apart`() {
        assertContains(ChangeDetection.settings(LetterCase.TOLD_APART), "core.ignoreCase=false")
        assertEquals(false, "core.ignoreCase=false" in ChangeDetection.settings(LetterCase.IGNORED))

        assumeTrue(LetterCase.of(clone) == LetterCase.TOLD_APART, "this file system ignores letter case")
        said(clone, "config", "core.ignoreCase", "true")
        write("app/A.txt", "new\n")
        assertEquals("", said(clone, "ls-files", "--others"), "git's own answer")
        assertEquals(setOf("app/A.txt"), unpinned())
    }
}
