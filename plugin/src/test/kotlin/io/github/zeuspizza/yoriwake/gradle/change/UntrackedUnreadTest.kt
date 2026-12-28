package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore.Protection
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What `testWrittenPathsUnread` leaves out: an untracked file the map's own snapshot lists and none
 * of its test JVMs read, judged in a real repository.
 */
class UntrackedUnreadTest {

    private val log = "app/logs/app.log"

    private fun git(root: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    private fun write(root: File, path: String, text: String = "x") = File(root, path).apply { parentFile.mkdirs() }.writeText(text)

    private fun repository(root: File): File = root.also {
        write(it, "app/build.gradle.kts")
        git(it, "init", "-q")
        commit(it)
        write(it, log)
    }

    private fun commit(root: File): String {
        git(root, "add", "app/build.gradle.kts")
        git(root, "commit", "-q", "--allow-empty", "-m", "c")
        return git(root, "rev-parse", "HEAD")
    }

    /** A map whose snapshot lists [captured] and whose one test JVM read [reads]; null for one whose reads went unrecorded. */
    private fun map(root: File, captured: Map<String, WorkingTree.State>, reads: List<String>?): File =
        File(root, ".gradle/map").apply {
            deleteRecursively()
            mkdirs()
            File(this, AgentContract.COVERAGE_FILE).writeText("SUCCESSFUL\t1\tdev.T\tdev.T#t\n")
            File(this, AgentContract.POSITIONS_FILE).writeText("run/w1\t1\tdev.T#t\n")
            File(this, AgentContract.FIRST_TOUCH_FILE).writeText("")
            File(this, AgentContract.NAMED_TOUCH_FILE).writeText("")
            File(this, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}")
            File(this, AgentContract.RESOURCE_TOUCH_FILE).writeText(
                if (reads == null) "" else "run/w1\t0\trecorded\tsources\n" + reads.joinToString("") { "run/w1\t1\tread\t$it\n" },
            )
            File(this, WorkingTree.SNAPSHOT_FILE).writeText(WorkingTree.render(WorkingTree.Snapshot(1, captured)))
        }

    private val moved = mapOf<String, WorkingTree.State>(log to WorkingTree.Unknown)

    private fun applied(
        root: File,
        changed: List<String> = listOf(log),
        captured: Map<String, WorkingTree.State> = moved,
        reads: List<String>? = emptyList(),
        entries: List<String> = emptyList(),
        defaults: List<String> = emptyList(),
        bases: List<String> = listOf("HEAD"),
        on: Boolean = true,
        named: Set<String> = emptySet(),
        taskInputs: List<String> = emptyList(),
        git: (List<String>) -> String? = { ChangeDetection.rawGit(root, it) },
        letterCase: LetterCase = LetterCase.TOLD_APART,
    ): PathIgnore.Applied {
        val mapDir = map(root, captured, reads)
        val declaration = PathIgnore.Declaration(entries, root, emptyList(), emptyList(), emptySet(), defaults)
            .let { if (on) it.withUntrackedUnread() else it }
        return PathIgnore.gated(
            PathIgnore.apply(
                changed, declaration, { emptyList() },
                judged = { UntrackedUnread.judge(root, mapDir, bases, changed, it, git, letterCase) },
            ) { candidates -> candidates.filterTo(mutableSetOf()) { it in named } },
            { PathIgnore.recordsEveryJvm(mapDir) },
            { taskInputs },
        )
    }

    private fun assertLeftOut(applied: PathIgnore.Applied, path: String = log, case: String = "") {
        assertEquals(listOf("default:untracked-unread"), applied.ignored.filter { it.path == path }.map { it.label }, case)
        assertTrue(path !in applied.kept, case)
    }

    /** [path] stays, by [protection]; null for one the entry does not match at all. */
    private fun assertStays(applied: PathIgnore.Applied, protection: Protection?, path: String = log, case: String = "") {
        assertTrue(path in applied.kept, case)
        assertEquals(listOfNotNull(protection), applied.notIgnored.filter { it.path == path }.map { it.protection }, case)
    }

    @Test
    fun `an untracked file the capture saw and no test read is left out, moved then or not, and once deleted`(@TempDir root: File) {
        repository(root)
        assertLeftOut(applied(root), case = "moved during the capture")
        assertLeftOut(applied(root, captured = mapOf(log to WorkingTree.Present("s", 1, "0".repeat(64)))), case = "still during the capture")
        assertLeftOut(applied(root, reads = listOf("app/other.txt", "app/logs2/app.log", "app/logs/app.log.1")), case = "another file read")
        File(root, log).delete()
        assertLeftOut(applied(root), case = "absent now")
    }

    @Test
    fun `where the file system ignores case, a file read under another letter case stays`(@TempDir root: File) {
        repository(root)
        for (read in listOf(log.uppercase(), log.substringBeforeLast('/').uppercase(), log.uppercase() + "/below")) {
            assertLeftOut(applied(root, reads = listOf(read)), case = read)
            assertStays(applied(root, reads = listOf(read), letterCase = LetterCase.IGNORED), Protection.READ_AT_CAPTURE, case = read)
        }
    }

    @Test
    fun `a log's content counts for the test task unless the run would leave the log out`(@TempDir root: File) {
        repository(root)
        fun unread(reads: List<String>?, named: Set<String> = emptySet(), inputs: List<String> = emptyList()) =
            WrittenContentSource.unread(root, map(root, moved, reads), listOf("HEAD"), listOf(log), listOf(log), { inputs }) { named }

        assertEquals(setOf(log), unread(emptyList()))
        assertEquals(emptySet(), unread(listOf(log)), "a test read it")
        assertEquals(emptySet(), unread(emptyList(), named = setOf(log)), "a class names it")
        assertEquals(emptySet(), unread(null), "a JVM's reads went unrecorded")
        assertEquals(emptySet(), unread(emptyList(), inputs = listOf("app/config.yml")), "the task has an input beyond its classpath")
        git(root, "add", "-f", log)
        assertEquals(emptySet(), unread(emptyList()), "git tracks it")
    }

    @Test
    fun `a file git tracks in the index or at any base stays`(@TempDir root: File) {
        repository(root)
        val untracked = git(root, "rev-parse", "HEAD")
        git(root, "add", "-f", log)
        assertStays(applied(root), null, case = "in the index only")
        git(root, "commit", "-q", "-m", "tracked")
        val tracked = git(root, "rev-parse", "HEAD")
        git(root, "rm", "-q", "--cached", log)
        git(root, "commit", "-q", "-m", "untracked again")

        assertLeftOut(applied(root, bases = listOf("HEAD", untracked)), case = "at neither base")
        assertStays(applied(root, bases = listOf(tracked, "HEAD")), null, case = "at the first base")
        assertStays(applied(root, bases = listOf("HEAD", tracked)), null, case = "at the capture commit")
    }

    @Test
    fun `a file stays when the capture did not see it or git cannot answer for every base`(@TempDir root: File) {
        repository(root)
        assertStays(applied(root, captured = mapOf("app/other.log" to WorkingTree.Unknown)), null, case = "not in the snapshot")
        assertStays(applied(root, git = { null }), null, case = "git silent")
        assertStays(applied(root, bases = listOf("HEAD", "0123456789012345678901234567890123456789")), null, case = "a base git lacks")
        assertStays(applied(root, bases = emptyList()), null, case = "no base")
    }

    /** As git names one it was told to overlook there. */
    @Test
    fun `a file beside the build stays, as no map holds its reads`(@TempDir dir: File) {
        val root = repository(File(dir, "build").apply { mkdirs() })
        write(dir, "beside.log")
        val held = map(root, mapOf("../beside.log" to WorkingTree.Unknown), reads = emptyList())

        val judged = UntrackedUnread.judge(root, held, listOf("HEAD"), listOf("../beside.log"), listOf("../beside.log"))

        assertTrue("../beside.log" !in judged?.seen.orEmpty())
    }

    @Test
    fun `a file a test JVM read stays, by itself, above it, below it or as every file`(@TempDir root: File) {
        repository(root)
        listOf(log, "app/logs", "app", "$log/inside", "*").forEach { read ->
            assertStays(applied(root, reads = listOf(read)), Protection.READ_AT_CAPTURE, case = read)
        }
        assertStays(applied(root, reads = listOf(log), named = setOf(log)), Protection.READ_AT_CAPTURE, case = "read and named")
    }

    @Test
    fun `every protection of a default keeps the file`(@TempDir root: File) {
        repository(root)
        assertStays(applied(root, reads = null), Protection.NO_READ_EVIDENCE)
        assertStays(applied(root, taskInputs = listOf("app/in.txt")), Protection.TASK_INPUT)
        assertStays(applied(root, named = setOf(log)), Protection.NAMED_IN_CLASSES)
        val inSrc = "app/src/test/data/run.log"
        write(root, inSrc)
        assertStays(applied(root, listOf(inSrc), mapOf(inSrc to WorkingTree.Unknown)), Protection.SOURCE_SET, inSrc)
        val buildFile = "app/gradle/run.log"
        write(root, buildFile)
        assertStays(applied(root, listOf(buildFile), mapOf(buildFile to WorkingTree.Unknown)), Protection.BUILD_FILE, buildFile)
        listOf(".env", "app/.env.local", "local.properties").forEach { settings ->
            write(root, settings)
            assertStays(applied(root, listOf(settings), mapOf(settings to WorkingTree.Unknown)), Protection.BUILD_FILE, settings, settings)
        }
    }

    @Test
    fun `a source, an archive, a class file, a link, a directory or a file beside sources is never left out`(@TempDir root: File) {
        repository(root)
        listOf("app/out/A.java", "app/out/A.kt", "app/out/A.class", "app/out/a.jar", "app/out/repo/").forEach { path ->
            assertStays(applied(root, listOf(path), mapOf(path to WorkingTree.Unknown)), null, path, path)
        }
        write(root, "app/data/x.bin")
        assertStays(applied(root, listOf("app/data"), mapOf("app/data" to WorkingTree.Unknown)), null, "app/data")
        val link = "app/current.log"
        java.nio.file.Files.createSymbolicLink(File(root, link).toPath(), File(root, log).toPath())
        assertStays(applied(root, listOf(link), mapOf(link to WorkingTree.Unknown)), null, link, "a link")
        val archive = "app/out/plain.bin"
        write(root, archive, "PK\u0003\u0004" + "x".repeat(40))
        assertStays(applied(root, listOf(archive), mapOf(archive to WorkingTree.Unknown)), null, archive)

        val beside = "app/gen/run.log"
        val generated = mapOf<String, WorkingTree.State>(beside to WorkingTree.Unknown)
        write(root, beside)
        assertLeftOut(applied(root, listOf(beside), generated), beside)
        assertStays(applied(root, listOf(beside, "app/gen/A.java"), generated), null, beside, "a changed source beside it")
        File(root, "app/gen/main/java").mkdirs()
        assertStays(applied(root, listOf(beside), generated), null, beside, "a source tree beside it")
    }

    @Test
    fun `any other entry that matches wins, and pathIgnoreDefaults off leaves this one on`(@TempDir root: File) {
        repository(root)
        val note = "app/notes.md"
        write(root, note)
        val captured = moved + (note to WorkingTree.Unknown)
        val changed = listOf(log, note)

        val own = applied(root, changed, captured, entries = listOf("**/*.log"), defaults = PathIgnore.DEFAULTS)
        assertEquals(mapOf(log to "**/*.log", note to "default:**/*.md"), own.ignored.associate { it.path to it.label })
        val alone = applied(root, changed, captured)
        assertEquals(setOf("default:untracked-unread"), alone.ignored.map { it.label }.toSet())
        assertEquals(emptyList(), alone.kept)
    }

    @Test
    fun `a judgement that fails leaves every path in the change set`(@TempDir root: File) {
        repository(root)
        assertStays(applied(root, git = { error("git failed") }), null)
    }

    @Test
    fun `off, neither git nor the map is asked`(@TempDir root: File) {
        repository(root)
        val asked = mutableListOf<List<String>>()
        assertStays(applied(root, on = false, defaults = PathIgnore.DEFAULTS, git = { asked += it; null }), null)
        assertEquals(emptyList(), asked)
    }
}
