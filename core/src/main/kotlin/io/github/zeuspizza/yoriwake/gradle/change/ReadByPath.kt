package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.JavaAgents
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime

/**
 * Under `buildOutputStrict`, the files a test JVM opened by path beneath a build directory, off its
 * classpath: a fixture a task generates from the commit, a property or the clock changes with no
 * tracked path behind it. Their digests are rows of the classpath-files table ([ClasspathFiles.table])
 * under a prefix of their own, beside a marker that says the recording looked for them: a run with the
 * setting trusts only a table with the marker, and one without it leaves the rows aside.
 *
 * Which files they are is known only once the tests ran, so they are digested then, and only a file
 * unchanged since the tests started holds what they read. One written since is [WRITTEN]: its readers
 * run on every selecting run. One gone by then is [ABSENT]: nothing while it stays so, as a test's
 * own scratch file does, and a changed file once it is there again before a run's tests start. One
 * the build names as secret is [HIDDEN]: these digests have no salt, so whoever reads the map could
 * test a guess against one, and its readers run on every selecting run instead.
 */
internal object ReadByPath {

    private const val PREFIX = "read-by-path:"

    /** The marker's key; no file beneath a build directory has it for a path. */
    private const val RECORDED = "$PREFIX#recorded"

    /** The row of a pending table that says when the tests started, by the file system's clock. */
    private const val STARTED = "$PREFIX#started"

    /** The first line of a [stamp], so that one of no files says it was taken. */
    private const val STAMP = "recorded"

    private const val WRITTEN = "written"
    private const val HIDDEN = "hidden"
    private const val ABSENT = "absent"

    /**
     * What Surefire and Failsafe hand each test JVM they fork, in a file of a name no other run
     * uses: its properties and its class path.
     */
    private val FORK_FILES = Regex("(^|/)surefire([^/]*tmp|booter[^/]*\\.jar)$")

    /** What a map recorded: [digests] by path, [ABSENT] for a file gone once the tests ran, and the [written] files, whose content it does not tell. */
    class Recorded(val digests: Map<String, String>, val written: List<String>) {
        /** The written files but those an entry of the build's `stampedFiles` lists, which no test outcome depends on. */
        fun writtenBut(stamped: List<String>) = written.filterNot { path -> stamped.any { PathIgnore.matches(it, path) } }
    }

    /** [table], a recording's before its tests start, with the time they do. */
    fun started(table: Map<String, String>, mapDir: File, buildDirs: Collection<String>): Map<String, String> {
        mapDir.mkdirs()
        // The time a file written now gets, from the clock of each file system the files lie on: the earliest.
        val dirs = (listOf(mapDir) + buildDirs.map(::File).filter(File::isDirectory))
            .distinctBy { runCatching { Files.getFileStore(it.toPath()) }.getOrNull() }
        val now = dirs.mapNotNull { dir ->
            runCatching {
                val probe = File.createTempFile("yoriwake", null, dir)
                try { probe.lastModified() } finally { probe.delete() }
            }.getOrNull()
        }.minOrNull() ?: 0L
        return table + (STARTED to now.toString())
    }

    /**
     * [table] as the map keeps it once the tests ran: unchanged when it was not [started], else with a
     * row for each file of [resourceTouches], the decode's rows, a test JVM read beneath one of
     * [buildDirs] that neither [table] nor [classpath] holds, one that [hides] without a digest of it.
     * Null when they cannot be told.
     */
    fun recorded(
        table: Map<String, String>?,
        resourceTouches: List<String>,
        buildDirs: Collection<String>,
        classpath: Collection<File>,
        rootDir: File,
        maxFiles: Int = ClasspathFiles.MAX_FILES,
        hides: (String) -> Boolean = { false },
    ): Map<String, String>? {
        val started = table?.get(STARTED) ?: return table
        val since = started.toLongOrNull() ?: return null
        val rows = table - STARTED
        val reads = resourceTouches.map(Tsv::split).filter { it.size == 4 }.mapNotNull { (_, _, kind, path) ->
            when (kind) {
                AgentContract.RESOURCE_READ -> path
                // The JDK's class loader takes fixed attributes from a manifest, and shows a test only those.
                AgentContract.RESOURCE_LOADER -> path + ClasspathFiles.EXPOSED_SUFFIX
                else -> null
            }
        }
        val paths = offClasspath(reads, rows, buildDirs, classpath, rootDir)
        if (rows.size + paths.size > maxFiles) return null
        val text = TrackedText(rootDir, byBytes = ClasspathFiles.BY_BYTES in rows)
        val read = paths.mapNotNull { path ->
            val file = File(rootDir, path.substringBefore("!/"))
            // A directory, or what is no regular file: opening one reads no content to compare.
            if (file.exists() && !file.isFile) return@mapNotNull null
            val digest = ClasspathFiles.digestAt(rootDir, path, text)
            // Asked after the digest, so a file written while it was digested counts as written.
            val changed = lastChange(file)
            PREFIX + path to when {
                changed == null -> ABSENT
                hides(path.substringBefore("!/")) -> HIDDEN
                changed >= since -> WRITTEN
                else -> digest ?: ABSENT
            }
        }
        return rows + read + (RECORDED to "true")
    }

    /**
     * Which of [reads], paths as the map's reads name them, are of a file beneath one of [buildDirs]
     * that neither [table], a classpath-files table, nor [classpath] holds.
     */
    fun offClasspath(
        reads: Collection<String>,
        table: Map<String, String>,
        buildDirs: Collection<String>,
        classpath: Collection<File>,
        rootDir: File,
        letterCase: LetterCase = LetterCase.of(rootDir),
    ): List<String> {
        val root = rootDir.absoluteFile.normalize()
        // One that was missing is known by the name asked for alone, whose directories a test may spell in another letter case.
        fun folded(file: File) = File(letterCase.fold(file.normalize().path))
        val dirs = buildDirs.map { folded(File(it).absoluteFile) }
        val entries = classpath.map { folded(it.absoluteFile) }
        val jars = table.keys.mapNotNullTo(hashSetOf()) { key -> key.indexOf("!/").takeIf { it > 0 }?.let { key.substring(0, it) } }
        return reads.distinct().filter { read ->
            val path = read.substringBefore("!/")
            read != AgentContract.FIRST_TOUCH_ANY && read !in table && path !in table && path !in jars && !FORK_FILES.containsMatchIn(path) &&
                // Gradle unpacks JaCoCo's agent under the build directory, as late as the test JVM's start.
                !JavaAgents.trusted(File(path)) &&
                folded(File(root, path)).let { file -> dirs.any(file::startsWith) && entries.none(file::startsWith) }
        }.sorted()
    }

    /** What [table] records, or null when its recording did not look. */
    fun of(table: Map<String, String>): Recorded? {
        if (RECORDED !in table) return null
        val read = byPath(table)
        return Recorded(
            read.filterValues { it != WRITTEN && it != HIDDEN },
            // The manifest attributes a class loader took have no reader the map names; the classes it then loaded do.
            read.filterValues { it == WRITTEN || it == HIDDEN }.keys.filterNot { it.endsWith(ClasspathFiles.EXPOSED_SUFFIX) }.sorted(),
        )
    }

    /** What this object added to [table] but its marker, by the files' own paths. */
    private fun byPath(table: Map<String, String>): Map<String, String> =
        table.filterKeys { it.startsWith(PREFIX) && it != RECORDED }.mapKeys { it.key.removePrefix(PREFIX) }

    /** [table] without what this object added. */
    fun without(table: Map<String, String>): Map<String, String> =
        if (table.keys.none { it.startsWith(PREFIX) }) table else table.filterKeys { !it.startsWith(PREFIX) }

    /** [now] without the files that are gone and were there when [recorded], which a comparison then sees as gone. */
    fun goneLeftOut(now: Map<String, String>, recorded: Map<String, String>): Map<String, String> =
        now.filter { (path, digest) -> digest != ABSENT || recorded[path] == ABSENT }

    /** The digest each of [paths] has now, [ABSENT] for one that is not there. */
    fun now(paths: Collection<String>, rootDir: File, text: TrackedText): Map<String, String> =
        paths.associateWith { ClasspathFiles.digestAt(rootDir, it, text) ?: ABSENT }

    /** What [now] gave, as rows of a table a later look reads with [again] and [plain]. */
    fun rows(now: Map<String, String>): Map<String, String> = now.mapKeys { PREFIX + it.key }

    /** The files [table]'s [rows] name, digested again. */
    fun again(table: Map<String, String>, rootDir: File, text: TrackedText): Map<String, String> =
        rows(now(byPath(table).keys, rootDir, text))

    /** [table] with its [rows] by their files' own paths, for a comparison. */
    fun plain(table: Map<String, String>): Map<String, String> = without(table) + byPath(table)

    /** The paths [table]'s [rows] name. */
    fun paths(table: Map<String, String>): Set<String> = byPath(table).keys

    /**
     * What a selection record says of these files: each of those the map at [mapDir] recorded with its
     * digest now or, given what a record says ([recorded]), each of the record's, since a complement
     * run in another job has no map.
     *
     * A map keeps its digest of a file named as secret since it was recorded, or gone when it was: one
     * that [hides] and is there is [HIDDEN] in a selecting run's record, which other jobs can read. No
     * digest a complement takes equals that, so it leaves nothing out.
     */
    fun stamp(mapDir: File, rootDir: File, text: TrackedText, recorded: String?, hides: (String) -> Boolean): String {
        val paths = recorded?.let(::stamped)?.keys ?: CoverageDecoder.readClasspathFiles(mapDir)?.let(::of)?.digests?.keys.orEmpty()
        val now = now(paths, rootDir, text).mapValues { (path, digest) ->
            if (recorded == null && digest != ABSENT && hides(path.substringBefore("!/"))) HIDDEN else digest
        }
        return (listOf(STAMP) + now.toSortedMap().map { (path, digest) -> Tsv.join(path, digest) }).joinToString("\n")
    }

    /** Whether the selection record in [mapDir] holds a digest of a file that [hides], named as secret since that run. */
    fun recordTells(mapDir: File, hides: (String) -> Boolean): Boolean {
        val text = runCatching { File(mapDir, AgentContract.SELECTION_FILE).readText() }.getOrNull() ?: return false
        return stamped(SelectionRecord.stampOf(SelectionRecord.read(text)).readByPath)
            .any { (path, digest) -> digest != ABSENT && digest != HIDDEN && hides(path.substringBefore("!/")) }
    }

    /** Whether [text] is a [stamp]'s. */
    fun isStamp(text: String): Boolean = text == STAMP || text.startsWith("$STAMP\n")

    /** The files a [stamp] names, each with its digest. */
    fun stamped(stamp: String): Map<String, String> = stamp.lines().drop(1).map(Tsv::split).associate { it[0] to it.getOrElse(1) { "" } }

    /**
     * How [now], a complement run's [stamp], differs from the [recorded] one, or null when it does not;
     * a file that cannot be read differs from itself. [recorded] is empty for a run without the setting.
     */
    fun mismatch(recorded: String, now: String): String? {
        if (recorded.isEmpty()) return "buildOutputStrict, which the selecting run did not have"
        val then = stamped(recorded)
        val path = stamped(now).entries.firstOrNull { (path, digest) -> digest != then[path] || digest == ClasspathFiles.UNREADABLE }?.key
        return path?.let {
            "a file its tests read by path: $it" + if (then[it] == HIDDEN) ", named as secret, so the record holds no digest of it" else ""
        }
    }

    /**
     * Whether a result of the test task may stand in for this run, given the map at [mapDir]: not once a
     * file its tests read holds something else, nor, for a run that [narrows], when it cannot be told.
     * With no map nothing is compared, and the task is as Gradle has it.
     */
    fun upToDate(mapDir: File, rootDir: File, text: TrackedText, stamped: List<String>, narrows: Boolean): Boolean {
        val recorded = CoverageDecoder.readClasspathFiles(mapDir)?.let(::of) ?: return !narrows || MapReader.noMap(mapDir)
        return now(recorded.digests.keys, rootDir, text) == recorded.digests && !(narrows && recorded.writtenBut(stamped).isNotEmpty())
    }

    /** Whether no test reads such a file, as the map at [mapDir] says: a cached result does not name what one held. */
    fun cacheable(mapDir: File): Boolean =
        CoverageDecoder.readClasspathFiles(mapDir)?.let(::of)?.let { it.digests.isEmpty() && it.written.isEmpty() } == true

    /**
     * The files there now, off [classpath] beneath one of [buildDirs], that the map at [mapDir] records
     * a test JVM reading by path, for the doctor; none without a map, null when the map does not record
     * what every test JVM read.
     */
    fun readsNow(mapDir: File, buildDirs: Collection<String>, classpath: Collection<File>, rootDir: File): List<String>? {
        if (MapReader.noMap(mapDir)) return emptyList()
        val reads = PathIgnore.recordedReads(mapDir) ?: return null
        val table = CoverageDecoder.readClasspathFiles(mapDir).orEmpty()
        return offClasspath(reads, without(table), buildDirs, classpath, rootDir)
            .filter { File(rootDir, it.substringBefore("!/")).isFile }
    }

    /** Names the files a selecting run cannot compare, whose readers it runs. */
    fun writtenLine(files: List<String>): String =
        "${files.size} file(s) under a build directory were written while the map's tests ran, or are named as secret, so what those tests read in them is " +
            "unknown: ${files.take(NAMED).joinToString()}${if (files.size > NAMED) " and ${files.size - NAMED} more" else ""}; the tests " +
            "that read them run on every selecting run under buildOutputStrict. Have the tests write outside the build directory, " +
            "or list a file no test outcome depends on in stampedFiles"

    private fun lastChange(file: File): Long? {
        val path = file.toPath()
        val modified = runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrNull() ?: return if (file.exists()) Long.MAX_VALUE else null
        // A copy that keeps the original's time still changes this one, where the file system has it.
        val changed = runCatching { (Files.getAttribute(path, "unix:ctime") as FileTime).toMillis() }.getOrDefault(modified)
        return maxOf(modified, changed)
    }

    private const val NAMED = 5
}
