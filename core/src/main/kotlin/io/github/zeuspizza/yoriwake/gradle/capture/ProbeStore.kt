package io.github.zeuspizza.yoriwake.gradle.capture

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.jacoco.core.data.ExecutionData

/**
 * What each record of a capture executed, as JaCoCo's own probes, so that `carryCoverage` can give a
 * later report what the tests it left out covered. The map itself names only the classes a test ran, and
 * the raw records behind it are cleared by the next run. Written only while the setting is on. No run
 * selects by it. It is part of the map's digest where there is one, as whoever could write it could
 * write a coverage report.
 */
internal object ProbeStore {

    const val FILE = "test-probes.gz"

    private const val FORMAT = "yoriwake-test-probes 1"

    /** What one record ran of one class; [id] is JaCoCo's id of the class's bytes, [name] its binary name. */
    class Probes(val id: Long, val name: String, val hits: BooleanArray)

    /** One record of the capture: a test's, or the code run between two test classes. Several can share an [id]. */
    class Window(val id: String, val probes: List<Probes>)

    class Store(
        /** The JaCoCo that recorded it, which decides where a class's probes sit; empty when unknown. */
        val jacocoVersion: String,
        /** The digest of the build's own test filter it was recorded under; empty without one. */
        val filter: String,
        /** How the build forked its test JVMs, which decides what a test found already built. */
        val forking: String,
        val recordedAt: Long,
        val windows: List<Window>,
    )

    /** Collects a capture's records. Equal probes of a class are held, and written, once. */
    class Builder {
        private class Held(val id: Long, val name: String, val size: Int, val packed: ByteArray) {
            override fun equals(other: Any?) = other is Held && id == other.id && size == other.size && packed.contentEquals(other.packed)
            override fun hashCode() = 31 * id.hashCode() + packed.contentHashCode()
        }

        private val distinct = LinkedHashMap<Held, Int>()
        private val windows = mutableListOf<Pair<String, IntArray>>()
        private var whole = true

        /** Never throws: the caller is reading a record that the map needs whether or not its probes are kept. */
        fun add(record: String, data: Collection<ExecutionData>) {
            if (!whole) return
            runCatching {
                windows += record to data.filter(ExecutionData::hasHits).map { each ->
                    val hits = each.probes
                    distinct.getOrPut(Held(each.id, each.name.replace('/', '.'), hits.size, packed(hits))) { distinct.size }
                }.toIntArray()
            }.onFailure {
                whole = false
                distinct.clear()
                windows.clear()
            }
        }

        /** Writes what was added of the classes [keeps] names, under [stamp], which [read] asks for again. */
        fun write(mapDir: File, stamp: String, jacocoVersion: String?, filter: String?, forking: String, keeps: (String) -> Boolean, now: Long = System.currentTimeMillis()) {
            check(whole) { "a record's probes could not be kept" }
            val kept = distinct.keys.withIndex().filter { keeps(it.value.name) }
            val place = kept.withIndex().associate { (at, each) -> each.index to at }
            val target = File(mapDir, FILE)
            val temporary = File(mapDir, "$FILE.tmp")
            try {
                DataOutputStream(GZIPOutputStream(temporary.outputStream().buffered())).use { out ->
                    out.writeText(FORMAT)
                    out.writeText(stamp)
                    out.writeText(jacocoVersion.orEmpty())
                    out.writeText(filter.orEmpty())
                    out.writeText(forking)
                    out.writeLong(now)
                    out.writeInt(kept.size)
                    for ((_, each) in kept) {
                        out.writeLong(each.id)
                        out.writeText(each.name)
                        out.writeInt(each.size)
                        out.write(each.packed)
                    }
                    out.writeInt(windows.size)
                    for ((record, indices) in windows) {
                        out.writeText(record)
                        val held = indices.toList().mapNotNull(place::get)
                        out.writeInt(held.size)
                        held.forEach(out::writeInt)
                    }
                    out.writeText(FORMAT)
                }
                Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temporary.delete()
            }
        }
    }

    /** Whether [mapDir] holds a store written with [stamp], by its first bytes alone. */
    fun isCurrent(mapDir: File, stamp: String?): Boolean = runCatching {
        stamp != null && open(File(mapDir, FILE)).use { it.readText() == FORMAT && it.readText() == stamp }
    }.getOrDefault(false)

    /** The store in [mapDir], or null when there is none, it is torn, or [stamp] is not the one it was written with. */
    fun read(mapDir: File, stamp: String?): Store? = runCatching {
        open(File(mapDir, FILE)).use { from ->
            if (stamp == null || from.readText() != FORMAT || from.readText() != stamp) return null
            val (jacoco, filter, forking) = List(3) { from.readText() }
            val recordedAt = from.readLong()
            val probes = List(from.readInt()) {
                val (id, name) = from.readLong() to from.readText()
                Probes(id, name, unpacked(from, from.readInt()))
            }
            val windows = List(from.readInt()) { Window(from.readText(), List(from.readInt()) { probes[from.readInt()] }) }
            // To the end, where the file's checksum is.
            if (from.readText() != FORMAT || from.read() != -1) return null
            Store(jacoco, filter, forking, recordedAt, windows)
        }
    }.getOrNull()

    private fun open(file: File) = DataInputStream(GZIPInputStream(file.inputStream().buffered()).buffered())

    private fun packed(hits: BooleanArray): ByteArray {
        val bytes = ByteArray((hits.size + 7) / 8)
        hits.indices.forEach { if (hits[it]) bytes[it / 8] = (bytes[it / 8].toInt() or (1 shl (it % 8))).toByte() }
        return bytes
    }

    private fun unpacked(from: DataInputStream, size: Int): BooleanArray {
        val bytes = ByteArray((size + 7) / 8).also(from::readFully)
        return BooleanArray(size) { bytes[it / 8].toInt() shr (it % 8) and 1 == 1 }
    }

    /** A test id may be longer than `writeUTF` takes. */
    private fun DataOutputStream.writeText(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readText(): String = String(ByteArray(readInt()).also(::readFully), Charsets.UTF_8)
}
