package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import java.io.File
import java.security.MessageDigest

/**
 * What the other modules' changed class sources give a test task as an input. Gradle takes an edit of one
 * for no change of the task's where the classes stay the same or are not on its classpath, and a test may
 * read the text. Every such source as an input would run each unrelated module's task again on each edit,
 * and which ones a run counted, rather than leaving them out, is known only once it judged its change set.
 *
 * So a run notes them. While each one the last run counted holds the same, the input is that run's; without
 * a note over the same changes, it is the content of them all. A run in which a test starts counts each,
 * as nobody asked what it reads.
 */
internal object KeptSources {

    /** Beside the map, for the test task's next run in this checkout; no part of the map. */
    const val FILE = "kept-sources.tsv"

    private const val NOTED = "noted"
    private const val KEPT = "kept"
    private const val LEFT = "left"
    private const val ABSENT = "absent"

    /** Those of [changed] that are a class source, by their name, of a module other than [ownPath]. */
    fun among(changed: Collection<String>, moduleDirs: Map<String, String>, ownPath: String): List<String> = changed.filter { path ->
        SOURCE_SUFFIXES.any(path::endsWith) && ClasspathScope.ownerOf(path, moduleDirs).let { it != null && it.second != ownPath }
    }.sorted()

    /**
     * Notes for a run over [changed], whose [input] this gave, each of [sources], [counted] ones as such and
     * the others in case a later look needs them.
     */
    fun write(mapDir: File, rootDir: File, changed: Collection<String>, sources: Collection<String>, counted: Set<String>, input: String) {
        if (sources.isEmpty()) return forget(mapDir)
        write(
            mapDir,
            listOf(listOf(NOTED, of(changed), input)) + sources.sorted().map { listOf(if (it in counted) KEPT else LEFT, it, contentOf(rootDir, it)) },
        )
    }

    /** Counts every source noted in [mapDir]: whatever a test of the run started for, it may read one. */
    fun keepAll(mapDir: File) {
        read(mapDir)?.let { rows -> write(mapDir, rows.map { row -> if (row[0] == LEFT) listOf(KEPT) + row.drop(1) else row }) }
    }

    /** What [sources] give the test task of [mapDir] as an input, for a run over [changed]. */
    fun input(mapDir: File, rootDir: File, changed: Collection<String>, sources: Collection<String>): String {
        val now = now(rootDir, sources)
        val rows = read(mapDir) ?: return now
        val (kind, changes, input) = rows.first()
        if (kind != NOTED || changes != of(changed)) return now
        // One left out counts where it came or went: a test may have listed its directory.
        val same = rows.drop(1).all { (kind, path, held) ->
            if (kind == KEPT) contentOf(rootDir, path) == held else File(rootDir, path).exists() == (held != ABSENT)
        }
        if (same) return input
        // Never the last run's again: it may have had this content as its input, and read another.
        return digest("$now\u0000$input".toByteArray())
    }

    /**
     * Whether that is what they hold, and tells nothing of an earlier run: a result under it may be another checkout's.
     * False beside a note of one left out, which speaks for the run that wrote it alone: a result taken from elsewhere
     * would leave it standing, and the next edit would find the task up to date.
     */
    fun tellsAll(mapDir: File, rootDir: File, changed: Collection<String>, sources: Collection<String>): Boolean =
        input(mapDir, rootDir, changed, sources) == now(rootDir, sources) &&
            read(mapDir).orEmpty().let { rows -> rows.none { it[0] == LEFT } || rows.first()[1] != of(changed) }

    private fun now(rootDir: File, sources: Collection<String>) = of(sources.sorted().associateWith { contentOf(rootDir, it) })

    private fun read(mapDir: File): List<List<String>>? = runCatching {
        File(mapDir, FILE).readText().removeSuffix("\n").lines().map { Tsv.split(it).toList() }.takeIf { rows -> rows.all { it.size == 3 } }
    }.getOrNull()

    /** Never an older run's note beside this one's result: without one, every source is asked. */
    private fun write(mapDir: File, rows: List<List<String>>) {
        runCatching {
            mapDir.mkdirs()
            writeAtomically(File(mapDir, FILE), rows.joinToString("\n", postfix = "\n") { Tsv.join(*it.toTypedArray()) })
        }.onFailure { forget(mapDir) }
    }

    /** Deletes the note. */
    fun forget(mapDir: File) {
        runCatching { File(mapDir, FILE).delete() }
    }

    private fun of(changed: Collection<String>) = digest(changed.sorted().joinToString("\u0000").toByteArray())

    private fun of(content: Map<String, String>) = digest(content.entries.joinToString("\u0000") { (path, held) -> "$path\u0000$held" }.toByteArray())

    /** The digest of [path]'s bytes, that it is not there, or, where it cannot be told, one that equals none. */
    private fun contentOf(rootDir: File, path: String): String = runCatching {
        // git quotes a name it cannot print, which then names no file here.
        check(!path.startsWith('"'))
        File(rootDir, path).let { if (it.exists()) digest(it.readBytes()) else ABSENT }
    }.getOrElse { "unknown ${System.nanoTime()}" }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
