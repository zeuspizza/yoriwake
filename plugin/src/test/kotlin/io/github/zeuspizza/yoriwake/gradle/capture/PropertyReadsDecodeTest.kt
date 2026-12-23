package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import org.jacoco.core.data.ExecutionData
import org.jacoco.core.data.ExecutionDataWriter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What the map keeps of the system properties each test JVM's tests read, across full and partial captures. */
class PropertyReadsDecodeTest {

    private fun execData(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        ExecutionDataWriter(out).visitClassExecution(ExecutionData(1, name.replace('.', '/'), booleanArrayOf(true)))
        return out.toByteArray()
    }

    /** A worker that ran [tests] and, unless [reads] is null, wrote the properties they read. */
    private fun worker(mapDir: File, worker: String, tests: List<String>, reads: List<String>?) {
        val dir = File(CoverageDecoder.recordsDir(mapDir), "worker-$worker").apply { mkdirs() }
        val index = StringBuilder()
        tests.forEachIndexed { i, test ->
            val seq = i + 1
            val blob = execData("com.acme.C$seq")
            File(dir, "%06d.exec".format(seq)).writeBytes(blob)
            index.append("$seq\t1000000\t${blob.size}\tSUCCESSFUL\t[class:$test]/[method:t()]\n")
        }
        File(dir, "index.tsv").writeText(index.toString())
        File(dir, AgentContract.RAW_SCHEMA_VERSION_FILE).writeText("${AgentContract.RAW_SCHEMA_VERSION}\n")
        File(dir, AgentContract.TOUCHES_FILE).writeText(AgentContract.TOUCHES_COMPLETE + "\n")
        reads?.let { names -> File(dir, AgentContract.PROPERTY_READS_FILE).writeText(names.joinToString("") { Tsv.escape(it) + "\n" }) }
    }

    private fun nextCapture(mapDir: File) = CoverageDecoder.recordsDir(mapDir).deleteRecursively()

    private fun rows(mapDir: File) = File(mapDir, AgentContract.PROPERTY_READS_FILE).readLines()
        .filter(String::isNotBlank).map { Tsv.split(it).drop(1) }

    @Test
    fun `each JVM keeps its own row, an empty one for a JVM whose tests read none`(@TempDir mapDir: File) {
        worker(mapDir, "1", listOf("A"), listOf("*", "a.b", "tab\there"))
        worker(mapDir, "2", listOf("B"), emptyList())

        CoverageDecoder.decode(mapDir, listOf("com.acme"))

        assertEquals(setOf(listOf("*", "a.b", "tab\there"), emptyList()), rows(mapDir).toSet())
        assertEquals(sortedSetOf("*", "a.b", "tab\there"), EnvironmentFingerprint.propertyReads(mapDir))
    }

    @Test
    fun `the decode adds the variables the workers read, or no fingerprint when one's reads are not known`(@TempDir mapDir: File) {
        val asked = mutableListOf<Set<String>?>()
        fun decode() = CoverageDecoder.decode(mapDir, listOf("com.acme"), environment = mapOf("a" to "1"), withReads = { names ->
            asked += names
            names?.let { mapOf("a" to "1", "env:read" to "2") }
        })
        fun reads(worker: String, vararg names: String) =
            File(CoverageDecoder.recordsDir(mapDir), "worker-$worker/${AgentContract.ENV_READS_FILE}").writeText(names.joinToString("") { Tsv.escape(it) + "\n" })
        worker(mapDir, "1", listOf("A"), null)
        worker(mapDir, "2", listOf("B"), null)
        reads("1", "DB_MODE", "tab\there")
        reads("2", "*")
        decode()
        assertEquals(setOf("env:read", "a"), EnvironmentFingerprint.recorded(mapDir).single().keys)

        File(CoverageDecoder.recordsDir(mapDir), "worker-2/${AgentContract.ENV_READS_FILE}").delete()
        decode()
        assertEquals(listOf(setOf("DB_MODE", "tab\there", "*"), null), asked.toList())
        assertEquals(emptyList(), EnvironmentFingerprint.recorded(mapDir).toList())
    }

    @Test
    fun `a partial recapture that does not rerun the reading test still shows its read`(@TempDir mapDir: File) {
        worker(mapDir, "1", listOf("A"), listOf("a.b"))
        worker(mapDir, "2", listOf("B"), emptyList())
        CoverageDecoder.decode(mapDir, listOf("com.acme"))
        nextCapture(mapDir)

        worker(mapDir, "3", listOf("B"), listOf("c.d"))
        CoverageDecoder.decode(mapDir, listOf("com.acme"))

        // Worker 2 ran only B, which ran again: its JVM left the map, and its row with it.
        assertEquals(setOf(listOf("a.b"), listOf("c.d")), rows(mapDir).toSet())
        assertEquals(sortedSetOf("a.b", "c.d"), EnvironmentFingerprint.propertyReads(mapDir))
    }

    @Test
    fun `a JVM of the map with no row makes the record read as not recorded`(@TempDir mapDir: File) {
        worker(mapDir, "1", listOf("A"), listOf("a.b"))
        worker(mapDir, "2", listOf("B"), null)

        CoverageDecoder.decode(mapDir, listOf("com.acme"))

        assertEquals(listOf(listOf("a.b")), rows(mapDir))
        assertNull(EnvironmentFingerprint.propertyReads(mapDir))
    }

    @Test
    fun `a map recorded without the record reads as not recorded, before and after a partial recapture`(@TempDir mapDir: File) {
        worker(mapDir, "1", listOf("A"), null)
        CoverageDecoder.decode(mapDir, listOf("com.acme"))
        File(mapDir, AgentContract.PROPERTY_READS_FILE).delete()
        assertNull(EnvironmentFingerprint.propertyReads(mapDir), "a map without the file reads as no reads")
        nextCapture(mapDir)

        worker(mapDir, "2", listOf("B"), emptyList())
        CoverageDecoder.decode(mapDir, listOf("com.acme"))

        assertNull(EnvironmentFingerprint.propertyReads(mapDir), "the retained JVM was never recorded")
    }
}
