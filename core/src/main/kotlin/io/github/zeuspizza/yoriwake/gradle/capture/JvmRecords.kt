package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import java.io.File

/**
 * A record per test JVM of a map, kept in three files: [pendingFile], written by a capturing run
 * before its test JVM starts and folded in by the decode; [rowsFile], each JVM to its record's id;
 * and [blocksFile], each record by id, one component per line in [order]. The environment
 * fingerprint and the test inputs are each one, so a fix to how one is stored holds for both.
 */
internal class JvmRecords(
    private val pendingFile: String,
    private val rowsFile: String,
    private val blocksFile: String,
    private val order: Comparator<String>,
) {

    /** Writes [components] as the pending record. */
    fun writePending(mapDir: File, components: Map<String, String>) {
        writeAtomically(File(mapDir, pendingFile), components.entries.joinToString("") { Tsv.join(it.key, it.value) + "\n" })
    }

    /** The pending record, or null when there is none or it cannot be read whole. */
    fun readPending(mapDir: File): Map<String, String>? = runCatching {
        val text = File(mapDir, pendingFile).takeIf(File::isFile)?.readText() ?: return null
        if (!text.endsWith("\n")) return null
        val components = sortedMapOf<String, String>(order)
        text.trimEnd('\n').split('\n').forEach { line ->
            val parts = Tsv.split(line)
            if (parts.size != 2 || parts[0].isEmpty()) return null
            components[parts[0]] = parts[1]
        }
        components.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * Rewrites both tables: the rows of the [retained] JVMs and the records they name, and a row per
     * JVM of this capture for [pending]. With no [pending], this capture's JVMs get no row.
     *
     * A [pending] record that names what it protects drops the retained rows that were made without
     * the same protection, as their values may be ones it hides; returns whether it dropped any.
     */
    fun write(mapDir: File, retained: Collection<String>, decodedJvms: List<String>, pending: Map<String, String>?): Boolean {
        val keep = retained.toHashSet()
        val blocks = readBlocks(mapDir).orEmpty()
        val protection = pending?.get(ValueDigests.PROTECTION)
        val (rows, dropped) = EnvironmentFingerprint.readTable(File(mapDir, rowsFile), 2).orEmpty().filter { it[0] in keep }
            .partition { protection == null || blocks[it[1]]?.get(ValueDigests.PROTECTION) == protection }
        val kept = rows.map { it[1] }.toHashSet()
        val table = blocks.filterKeys { it in kept }.toMutableMap()
        val newRows = rows.map { Tsv.join(it[0], it[1]) }.toMutableList()
        if (pending != null) {
            val id = EnvironmentFingerprint.idOf(pending)
            table[id] = pending
            decodedJvms.forEach { newRows += Tsv.join(it, id) }
        }
        writeAtomically(File(mapDir, blocksFile), table.entries.sortedBy { it.key }.joinToString("") { (id, components) ->
            components.entries.sortedWith(compareBy(order) { it.key }).joinToString("") { Tsv.join(id, it.key, it.value) + "\n" }
        })
        writeAtomically(File(mapDir, rowsFile), newRows.distinct().sorted().joinToString("") { "$it\n" })
        return dropped.isNotEmpty()
    }

    /** Each JVM to its record's id, or null for a torn or malformed table. */
    fun readRows(mapDir: File): Map<String, String>? =
        EnvironmentFingerprint.readTable(File(mapDir, rowsFile), 2)?.associate { it[0] to it[1] }

    /** Each record by id, or null for a torn or malformed table. */
    fun readBlocks(mapDir: File): Map<String, Map<String, String>>? =
        EnvironmentFingerprint.readTable(File(mapDir, blocksFile), 3)?.groupBy({ it[0] }, { it[1] to it[2] })
            ?.mapValues { (_, components) -> components.toMap() }
}
