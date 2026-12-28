package io.github.zeuspizza.yoriwake.gradle.report

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The runs kept beside the maps: written whole, read back the same, and deleted in time. */
class RunHistoryTest {

    @TempDir
    lateinit var dir: File

    private val now = System.currentTimeMillis()

    private fun run(owner: String = "/test", at: Long = now, ran: Set<String> = setOf("r", "x2")) = RunHistory.Run(
        "", owner, at, LastRun.SELECT, RunStatus.Kind.SAFE_SELECTION.token, "abc", clean = true, "Linux, Java 21", selection = "s", completes = null,
        refused = false, buildFilter = true, heard = true, fullRunCause = null, whole = true, plainClasses = 2,
        leftOut = setOf("[method:a\tb\n]", "x"), loosened = setOf("o"), ran = ran, failed = setOf("r"), failedOnce = setOf("p"),
    )

    private fun read(since: Long = 0, vararg others: File) = RunHistory.read(dir, others.toList(), "/test", since)

    @Test
    fun `a run reads back as it was`() {
        RunHistory.write(dir, run())
        val back = read().also { assertEquals(0, it.unreadable) }.runs.single()
        assertEquals(setOf("[method:a\tb\n]", "x"), back.leftOut.toSet())
        assertEquals(listOf(setOf("o"), setOf("r", "x2"), setOf("r")), listOf(back.loosened.toSet(), back.ran.toSet(), back.failed.toSet()))
        assertEquals(listOf<Any?>("abc", true, "Linux, Java 21", "s", null, false, true, true, null, true, 2, now),
            back.run { listOf(commit, clean, platform, selection, completes, refused, buildFilter, heard, fullRunCause, whole, plainClasses, at) })
        assertFalse("nowhere" in back.leftOut)
        assertEquals(setOf("p"), back.failedOnce.toSet())
        assertEquals(1, dir.list()!!.size, "a temporary file stayed")

        RunHistory.write(dir, run(at = now + 9, ran = setOf("[class:A]/[method:a]")))
        assertEquals(setOf("[class:A]/[method:a]", "[class:A]"), read(now + 9).runs.single().reached.toSet())
    }

    @Test
    fun `a file cut short, or no run at all, is counted and not read`() {
        RunHistory.write(dir, run())
        val file = dir.listFiles()!!.single()
        File(dir, "$now-cut${RunHistory.SUFFIX}").writeBytes(file.readBytes().let { it.copyOf(it.size / 2) })
        // Compressed whole, with rows missing.
        val lines = GZIPInputStream(file.inputStream()).bufferedReader().readLines()
        GZIPOutputStream(File(dir, "$now-short${RunHistory.SUFFIX}").outputStream()).bufferedWriter().use { it.write((lines.dropLast(3) + lines.last()).joinToString("\n", postfix = "\n")) }
        File(dir, "$now-odd${RunHistory.SUFFIX}").writeText("nothing")
        File(dir, "README").writeText("not one")
        assertEquals(1 to 3, read().let { it.runs.size to it.unreadable })
    }

    @Test
    fun `another directory's runs count once, those of another task not at all, and none is this checkout's`(@TempDir other: File) {
        RunHistory.write(dir, run())
        val copy = File(other, "job/yoriwake-runs/test").apply { mkdirs() }
        dir.listFiles()!!.single().let { it.copyTo(File(copy, it.name)) }
        RunHistory.write(copy, run(at = now + 1))
        RunHistory.write(copy, run("frontend/test"))
        val read = read(0, other, File(other, "none"))
        assertEquals(listOf(now, now + 1), read.runs.map { it.at })
        assertEquals(listOf(now), read.own.map { it.at })
        assertEquals(0, read(since = now + 5, other).runs.size)
    }

    @Test
    fun `runs too old, too many or too large go, the oldest first, and the newest stays`() {
        fun file(at: Long, bytes: Int = 1) = File(dir, "$at-a${RunHistory.SUFFIX}").apply { writeBytes(ByteArray(bytes)) }
        val old = file(now - RunHistory.KEPT.toMillis() - 1)
        val stranger = File(dir, "notes.txt").apply { writeText("mine") }
        val left = File(dir, "1-a${RunHistory.SUFFIX}.tmp").apply { writeText(""); setLastModified(now - Duration.ofDays(2).toMillis()) }
        (1..RunHistory.MOST_RUNS + 2).forEach { file(now - it) }
        RunHistory.prune(dir, now)
        assertFalse(old.exists() || left.exists())
        assertTrue(stranger.exists())
        assertEquals(RunHistory.MOST_RUNS + 1, dir.list()!!.size)
        assertTrue(File(dir, "${now - 1}-a${RunHistory.SUFFIX}").exists())

        val large = file(now, RunHistory.MOST_BYTES.toInt() + 1)
        RunHistory.prune(dir, now)
        assertEquals(setOf(large.name, stranger.name), dir.list()!!.toSet())
    }

    @Test
    fun `two builds of one repository keep their runs apart, wherever it is checked out`() {
        val owners = listOf("one", "two").map { checkout ->
            val top = File(dir, checkout).apply { File(this, ".git").mkdirs() }
            listOf(top, File(top, "tools/backend")).map { RunHistory.ownerOf(File(it, ".gradle/yoriwake/test-1"), it) }
        }
        assertEquals(listOf("/test-1", "tools/backend/test-1"), owners[0])
        assertEquals(owners[0], owners[1])
    }

    /** A record of the past that decided what runs would let one wrong run excuse the next. */
    @Test
    fun `nothing but the decode and the report reads the kept runs`() {
        val root = generateSequence(File("").absoluteFile, File::getParentFile).first { File(it, "settings.gradle.kts").isFile && File(it, "core").isDirectory }
        val naming = listOf("agent", "core", "plugin", "maven", "mcp").flatMap { File(root, "$it/src/main").walkTopDown().filter(File::isFile).toList() }
            .filter { file -> file.extension in setOf("kt", "java") && file.readText().let { "RunHistory" in it || "yoriwake-runs" in it } }.map { it.name }.toSet()
        assertEquals(setOf("RunHistory.kt", "Savings.kt", "SavingsRender.kt", "DecodeRun.kt"), naming)
        val decode = File(root, "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/DecodeRun.kt").readText()
        assertFalse("RunHistory.read" in decode)
    }
}
