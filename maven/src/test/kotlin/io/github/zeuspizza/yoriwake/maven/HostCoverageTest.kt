package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import org.jacoco.core.data.ExecutionData
import org.jacoco.core.data.ExecutionDataWriter
import org.jacoco.core.data.SessionInfo
import org.jacoco.core.tools.ExecFileLoader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which file a JaCoCo agent writes, and what a run's records add to it. */
class HostCoverageTest {

    @TempDir
    lateinit var dir: File

    /** One record: [classes] by name with the probes hit, of three each. */
    private fun record(name: String, session: String, time: Long, vararg classes: Pair<String, Set<Int>>) = File(dir, name).apply {
        outputStream().use { out ->
            ExecutionDataWriter(out).apply {
                visitSessionInfo(SessionInfo(session, time, time + 1))
                classes.forEach { (type, hits) -> visitClassExecution(ExecutionData(type.hashCode().toLong(), type, BooleanArray(3) { it in hits })) }
                flush()
            }
        }
    }

    private fun read(file: File) = ExecFileLoader().apply { load(file) }

    private fun hits(file: File) = read(file).executionDataStore.contents.associate { data ->
        data.name to data.probes.withIndex().filter { it.value }.map { it.index }.toSet()
    }

    private fun sessions(file: File) = read(file).sessionInfoStore.infos

    @Test
    fun `the agent's own file is resolved as its JVM resolves it`() {
        val absolute = File(dir, "target/jacoco.exec")

        assertEquals(absolute, executionFile(mapOf("destfile" to absolute.path), File("/elsewhere")))
        assertEquals(absolute, executionFile(mapOf("destfile" to "target/jacoco.exec"), dir))
        assertEquals(File(dir, "jacoco.exec"), executionFile(emptyMap(), dir))
        assertEquals(File(dir, "jacoco.exec"), executionFile(mapOf("output" to "file"), dir))
    }

    @Test
    fun `an agent that writes no file at exit gets none`() {
        assertNull(executionFile(mapOf("output" to "tcpserver", "destfile" to "x.exec"), dir))
        assertNull(executionFile(mapOf("dumponexit" to "false", "destfile" to "x.exec"), dir))
    }

    @Test
    fun `an expression in the agent's path is kept apart until it is known`() {
        val lookup = { name: String -> mapOf("argLine" to "-Dx=1 \${surefire.forkNumber}", "dir" to "/d", "line" to "\${root}/x", "nested" to "\${dir}/x")[name] }

        assertEquals("/d/x", forkText("\${dir}/x", lookup))
        assertEquals(forkText("-Dx=1 \${surefire.threadNumber}", lookup), forkText("@{argLine}", lookup))
        assertNull(executionFile(mapOf("destfile" to forkText("\${session.executionRootDirectory}/target/jacoco.exec", lookup)), dir))
        assertNull(executionFile(mapOf("destfile" to forkText("\${line}", lookup)), dir))
        assertEquals("/d/x", forkText("\${nested}", lookup))
        assertNull(executionFile(emptyMap(), File(forkText("\${unknown}", lookup))))
    }

    @Test
    fun `a test JVM's directory is taken from its module's, one of its fork's number standing for no directory`() {
        val module = File(dir, "app")

        assertEquals(module, workingDirectory(module, ""))
        assertEquals(File(module, "it-run"), workingDirectory(module, " it-run "))
        assertEquals(dir.absoluteFile, workingDirectory(module, dir.absolutePath))
        assertEquals(module, workingDirectory(module, forkText("\${unset}") { null }))
        // Not `it-run`, whose files another test JVM may start with.
        val forked = workingDirectory(module, forkText("it-run\${surefire.forkNumber}") { null })
        assertTrue(forked.name.startsWith("it-run") && forked.name != "it-run", forked.name)
        assertTrue(isKnown(forked), "every run has the same forks")
        assertFalse(isKnown(workingDirectory(module, forkText("\${session.executionRootDirectory}/conf") { null })))
        assertFalse(isKnown(workingDirectory(module, forkText("\${session.executionRootDirectory}", ::ofMaven))), "Maven resolves it")
        for (name in listOf("basedir/conf", "settings.localRepository", "project.artifact", "localRepository")) assertNotNull(ofMaven(name), name)
        for (name in listOf("it.dir", "projects", "sessionDir")) assertNull(ofMaven(name), name)
    }

    @Test
    fun `a file per fork is the one a test JVM of this run wrote`() {
        val pattern = File(dir, forkText("jacoco-\${surefire.forkNumber}.exec") { null })
        assertEquals(File(dir, "jacoco-1.exec"), forkFile(pattern))

        File(dir, "jacoco-1.exec").run { writeText("old"); setLastModified(1_000_000) }
        File(dir, "jacoco-12.exec").run { writeText("new"); setLastModified(2_000_000) }

        assertEquals(File(dir, "jacoco-12.exec"), forkFile(pattern))
        assertEquals(File(dir, "jacoco-1.exec"), forkFile(File(dir, "jacoco-1.exec")))
    }

    @Test
    fun `a comma in the agent's path is part of it`() {
        val options = EffectiveScope.agentOptions(listOf("-javaagent:/m2/org.jacoco.agent-0.8.12-runtime.jar=destfile=/a,b/jacoco.exec,includes=dev.*"))

        assertEquals(File("/a,b/jacoco.exec").path, options?.get("destfile")?.let { File(it).path })
    }

    @Test
    fun `the records join what the file holds, as one session`() {
        val file = record("jacoco.exec", "host", 1, "a/Startup" to setOf(0))

        appendCoverage(
            file,
            listOf(
                record("1", "one", 10, "a/Alpha" to setOf(0)), record("2", "one", 20, "a/Alpha" to setOf(2), "a/Beta" to setOf(1)),
                File(dir, "skipped").apply { writeText("") }, record("3", "two", 30, "a/Beta" to setOf(0)),
            ),
        )

        assertEquals(mapOf("a/Startup" to setOf(0), "a/Alpha" to setOf(0, 2), "a/Beta" to setOf(0, 1)), hits(file))
        assertEquals(
            listOf(Triple("host", 1L, 2L), Triple("one", 10L, 31L)),
            sessions(file).map { Triple(it.id, it.startTimeStamp, it.dumpTimeStamp) },
        )
    }

    @Test
    fun `a run without records leaves the file alone, and makes none`() {
        val skipped = listOf(File(dir, "skipped").apply { writeText("") })
        val file = record("jacoco.exec", "host", 1, "a/Startup" to setOf(0))
        val before = file.readBytes()

        appendCoverage(file, skipped)
        appendCoverage(File(dir, "other.exec"), skipped)

        assertContentEquals(before, file.readBytes())
        assertFalse(File(dir, "other.exec").exists())
    }

    @Test
    fun `a file whose JVM wrote none is made`() {
        val file = File(dir, "target/new/jacoco.exec")

        appendCoverage(file, listOf(record("1", "one", 10, "a/Alpha" to setOf(0))))

        assertEquals(mapOf("a/Alpha" to setOf(0)), hits(file))
    }

    @Test
    fun `a record that cannot be read leaves the file as JaCoCo wrote it`() {
        val file = record("jacoco.exec", "host", 1, "a/Startup" to setOf(0))
        val before = file.readBytes()
        val good = record("1", "one", 10, "a/Alpha" to setOf(0))
        val broken = File(dir, "2").apply { writeText("not an execution file") }

        assertFailsWith<Exception> { appendCoverage(file, listOf(good, broken)) }

        assertContentEquals(before, file.readBytes())
    }

    @Test
    fun `a write that fails half way leaves the file as JaCoCo wrote it`() {
        val file = record("jacoco.exec", "host", 1, "a/Startup" to setOf(0))
        val before = file.readBytes()

        assertFailsWith<IOException> {
            appendCoverage(file, listOf(record("1", "one", 10, "a/Alpha" to setOf(0)))) { out, bytes ->
                out.write(bytes, 0, bytes.size / 2)
                throw IOException("disk full")
            }
        }

        assertContentEquals(before, file.readBytes())
    }

    @Test
    fun `modules built side by side add to one file whole`() {
        val file = File(dir, "shared.exec")
        val pool = Executors.newFixedThreadPool(4)
        try {
            val records = (0 until 4).map { listOf(record("r$it", "s$it", it.toLong(), "a/C$it" to setOf(1))) }
            pool.invokeAll(records.map {
                Callable {
                    // Long enough for the other threads to come to the lock while this one holds it.
                    appendCoverage(file, it) { out, bytes -> Thread.sleep(200); out.write(bytes) }
                }
            }).forEach { it.get() }
        } finally {
            pool.shutdown()
        }

        assertEquals((0 until 4).associate { "a/C$it" to setOf(1) }, hits(file))
    }

    /** A map directory whose run left one record in each of [workers]. */
    private fun mapWith(vararg workers: String): File = File(dir, "map").also { map ->
        workers.forEachIndexed { index, worker ->
            val directory = File(CoverageDecoder.recordsDir(map), worker).apply { mkdirs() }
            val bytes = record("source$index", worker, 10, "a/$worker" to setOf(0)).readBytes()
            File(directory, "000001.exec").writeBytes(bytes)
            File(directory, "index.tsv").writeText("1\t5\t${bytes.size}\tSUCCESSFUL\ttest$index\n")
        }
    }

    private val said = mutableListOf<String>()

    private fun HostCoverage.restore(map: File) = restore("lib surefire:test", map, { said += "info $it" }, { said += "warn $it" })

    @Test
    fun `a run's records are added, and an earlier run's that could not be cleared are not`() {
        val map = mapWith("worker-old", "worker-new")
        val file = File(dir, "jacoco.exec")
        val before = map.walk().filter(File::isFile).associate { it.path to it.readText(Charsets.ISO_8859_1) }

        HostCoverage(file, read = true, stale = setOf("worker-old")).restore(map)

        assertEquals(mapOf("a/worker-new" to setOf(0)), hits(file))
        assertEquals(emptyList(), said)
        assertEquals(before, map.walk().filter(File::isFile).associate { it.path to it.readText(Charsets.ISO_8859_1) })
    }

    @Test
    fun `a file that cannot be written costs a warning`() {
        File(dir, "blocked").writeText("a file, not a directory")

        HostCoverage(File(dir, "blocked/jacoco.exec"), read = true).restore(mapWith("worker-1"))

        assertTrue(said.single().startsWith("warn [yoriwake] lib surefire:test: could not add this run's coverage to "), "$said")
    }

    @Test
    fun `a run whose agent names no file warns only when it captured`() {
        HostCoverage(null, read = true).restore(File(dir, "empty"))
        assertEquals(emptyList(), said)

        HostCoverage(null, read = true).restore(mapWith("worker-1"))
        assertTrue(said.single().startsWith("warn [yoriwake] lib surefire:test: JaCoCo's agent writes no file"), "$said")
    }

    @Test
    fun `a run that left a test out says so only to a build that reads coverage`() {
        val map = File(dir, "map").apply { mkdirs() }
        File(map, "decisions.tsv.1-1.part").writeText("[engine:x]/[class:B]\texcluded\tSKIPPED\n")

        HostCoverage(File(dir, "jacoco.exec"), read = false).restore(map)
        assertEquals(emptyList(), said)

        HostCoverage(File(dir, "jacoco.exec"), read = true).restore(map)
        assertTrue("the coverage of only the tests it ran" in said.single(), "$said")
    }

    @Test
    fun `only an excluded test counts as left out`() {
        val part = File(dir, "decisions.tsv.1-1.part")
        part.writeText("# test\tverdict\treason\n#!outcome\texcluded\n[engine:x]/[class:A]\tincluded\tREACHES_CHANGE\n")
        assertFalse(leftTestsOut(dir))

        part.appendText("[engine:x]/[class:B]\texcluded\tSKIPPED\n")
        assertTrue(leftTestsOut(dir))
    }
}
