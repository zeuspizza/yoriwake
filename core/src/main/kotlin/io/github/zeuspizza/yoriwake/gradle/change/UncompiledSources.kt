package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.MapProvenance
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipFile

/**
 * The changed class sources whose classes a test task loads as they were before the change, because nothing
 * compiled it: Gradle took its compilation for up to date over an edit it had not been told of, or the
 * compilation was left out. The build is then green over the old classes, with yoriwake or without, and a
 * selecting run is the one that knows the source changed.
 *
 * A class file older than its source proves nothing by itself: the same content may have been saved again. So
 * a source is named only where it holds another text than the one its classes were made from, which two things
 * tell. Each run notes the text and the class files of every changed source that it finds compiled. For the
 * first edit after a recording, of which there is no note, the map tells: the classes are still those it was
 * recorded with, and the source is not. Wherever neither says so, nothing is said.
 */
internal object UncompiledSources {

    /** The note, beside the map for this checkout's next run; no part of the map. */
    const val FILE = "compiled-sources.tsv"

    /** What the last selecting run named, for its own report; outside what the run's first action empties. */
    const val NAMED_FILE = "uncompiled-sources.tsv"

    /** What the test task loads: class directories and jars, which stay open until this is closed. */
    class Loaded(classpath: Collection<File>, testOutputs: Collection<File>, private val buildDirs: Collection<File>) : AutoCloseable {
        private val directories = (classpath + testOutputs).mapTo(HashSet()) { it.absoluteFile.normalize() }
        private val jars = classpath.filter { it.name.endsWith(".jar") && it.isFile }
        private val may = HashMap<File, Boolean>()
        private val opened = HashMap<File, ZipFile?>()

        private fun buildDirOf(classDir: File) = buildDirs.filter(classDir::startsWith).maxByOrNull { it.path.length }

        /** Whether anything of this build still compiles to [classDir], or the task loads it: a build directory may have moved, or its module. */
        fun inUse(classDir: File): Boolean = classDir.absoluteFile.normalize() in directories || buildDirOf(classDir) != null

        /** Whether the task may load a class of [classDir]: asked first, as it reads no file. */
        fun mayLoad(classDir: File): Boolean = may.getOrPut(classDir) {
            classDir.absoluteFile.normalize() in directories ||
                buildDirOf(classDir)?.let { build -> jars.any { it.startsWith(build) || it.path.split(File.separatorChar).any(TRANSFORMS::contains) } } == true
        }

        /**
         * Whether the task loads [file] of [classDir], from there or from a jar that holds the same class. By the
         * name alone in the module's own jar, whose classes a plugin may have rewritten; but only for the main
         * classes, as another source set may have a class of that name.
         */
        fun loads(classDir: File, file: File): Boolean {
            if (classDir.absoluteFile.normalize() in directories) return true
            val build = buildDirOf(classDir) ?: return false
            val entry = file.relativeTo(classDir).invariantSeparatorsPath
            return jars.any { jar ->
                val held = opened.getOrPut(jar) { runCatching { ZipFile(jar) }.getOrNull() }?.getEntry(entry) ?: return@any false
                val ownMainJar = classDir.name == MAIN && jar.startsWith(build)
                ownMainJar || (held.size == file.length() && held.crc == crcOf(file))
            }
        }

        override fun close() = opened.values.forEach { runCatching { it?.close() } }

        private fun crcOf(file: File) = CRC32().apply { update(file.readBytes()) }.value
    }

    /** What a check is asked about. */
    class Asked(
        val mapDir: File,
        val rootDir: File,
        /** The change set, from [rootDir]. */
        val changed: Collection<String>,
        /** The commit the map was recorded at; null when it says none. */
        val stamp: String?,
        /** The class directories of the source set that holds a source, none where nobody can tell it. */
        val classDirs: (path: String) -> Collection<File>,
        val loaded: Loaded,
        val git: ChangeDetection.Runner = ChangeDetection.directRunner(rootDir),
        /** What a commit holds, as git prints it. */
        val raw: (List<String>) -> String? = { ChangeDetection.rawGit(rootDir, it) },
        /** Whether this clone recorded the map, so that its times are of the clock the class files have. */
        val recordedHere: () -> Boolean = { MapProvenance.isRecordedHere(rootDir, mapDir) },
    )

    /** A class file by its class directory and when it was written, in nanoseconds. */
    private data class Written(val classDir: File, val file: File, val at: Long) {
        fun stays() = timeOf(file) == at
    }

    /** The text a source's classes were made from, by its digest, and those classes. */
    private class Made(val text: String, val classes: List<Written>)

    /**
     * A source as it is now: the digest of its [text] with every line ended alike, as Gradle compares one, and
     * [forms], that of each text it may have been recorded with.
     */
    private class Now(val at: Long, val text: String, val forms: Set<String>)

    /**
     * The sources of which the task's tests run, or ran, without the change, sorted; and writes what this run
     * knows for the next one. Never fails the build: what cannot be read is not named.
     */
    fun check(asked: Asked): List<String> = runCatching { asked.loaded.use { look(asked) } }.getOrElse {
        // What an earlier run noted must not speak for this one.
        forget(asked.mapDir)
        emptyList()
    }

    private fun look(asked: Asked): List<String> {
        val noted = read(asked.mapDir)
        val recorded by lazy { Recorded(asked) }
        val listing = HashMap<File, Map<String, List<File>>>()
        val made = sortedMapOf<String, Made>()
        val named = mutableListOf<String>()
        // Gradle compares a source by its place below its source directory, so one moved to another is compiled already.
        fun movedTo(path: String, text: String) = asked.changed.find {
            it != path && it.substringAfterLast('/') == path.substringAfterLast('/') && nowOf(File(asked.rootDir, it))?.forms?.contains(text) == true
        }
        for (path in (noted.keys + asked.changed.filter(::isSource)).toSortedSet()) {
            val note = noted[path]?.takeIf { note -> note.classes.all { it.stays() && asked.loaded.inUse(it.classDir) } }
            val now = nowOf(File(asked.rootDir, path))
            if (note != null) {
                val gone = now == null && !File(asked.rootDir, path).exists()
                val to = if (gone) movedTo(path, note.text) else null
                if (to != null) {
                    made.putIfAbsent(to, note)
                    continue
                }
                // Once the compilation ran without a source, its classes are gone too.
                val same = if (now == null) !gone else note.text in now.forms
                if (!same && note.classes.any { asked.loaded.loads(it.classDir, it.file) }) named += path
                // One that is back at the recorded text needs no note: the map tells of its next edit.
                if (!same || path in asked.changed || asked.stamp == null) made[path] = note
                continue
            }
            if (now == null || path !in asked.changed) continue
            val classes = classesOf(asked, path, listing)
            if (classes.isEmpty()) continue
            if (classes.all { it.at >= now.at }) {
                made[path] = Made(now.text, classes)
            } else if (classes.all { it.at < now.at } && classes.any { asked.loaded.loads(it.classDir, it.file) }) {
                recorded.textBehind(path, now, classes)?.let { made[path] = Made(it, classes); named += path }
            }
        }
        runCatching {
            write(asked.mapDir, NAMED_FILE, named.map(::listOf))
            write(asked.mapDir, FILE, made.map { (path, of) ->
                listOf(path, of.text) + of.classes.flatMap { listOf(it.classDir.path, it.file.relativeTo(it.classDir).invariantSeparatorsPath, "${it.at}") }
            })
        }.onFailure { forget(asked.mapDir) }
        return named
    }

    /** What the last check of [mapDir] named. */
    fun named(mapDir: File): List<String> = rows(mapDir, NAMED_FILE).mapNotNull { it.firstOrNull() }

    /** The line for [named] sources of [task]. */
    fun line(task: String, named: List<String>): String =
        "[yoriwake] $task: no test of this task ran a change that nothing has compiled: " +
            named.take(MOST_NAMED).joinToString(", ") + (if (named.size > MOST_NAMED) " and ${named.size - MOST_NAMED} more" else "") +
            ". Gradle took the compilation for up to date, or it was left out (-x). Run the build again with --no-watch-fs, so that " +
            "Gradle looks at the files itself; if it says so again, with --rerun-tasks"

    private fun forget(mapDir: File) = listOf(FILE, NAMED_FILE).forEach { runCatching { File(mapDir, it).delete() } }

    /** What the map tells of a source it was recorded with. */
    private class Recorded(private val asked: Asked) {
        private val digests by lazy { CoverageDecoder.readClassDigests(asked.mapDir).orEmpty() }
        private val tree by lazy { File(asked.mapDir, WorkingTree.SNAPSHOT_FILE).takeIf(File::isFile)?.readText()?.let(WorkingTree::parse) }
        private val here by lazy(asked.recordedHere)
        private val tracked by lazy { asked.stamp?.let { ChangeDetection.trackedPaths(asked.git, asked.rootDir, it) }.orEmpty().toHashSet() }

        /**
         * The digest of the text the map was recorded with, where [classes] are still the ones it was recorded
         * with and the source holds another text [now]; else null. They are where the map holds their digests. Of a
         * module whose jar an artifact transform rewrites it holds none: then, where they were written before this
         * clone had recorded it. The snapshot of the working tree speaks
         * first: git knows nothing of a source that was not committed then.
         */
        fun textBehind(path: String, now: Now, classes: List<Written>): String? {
            val recorded = tree ?: return null
            val same = classes.all { each ->
                val name = each.file.relativeTo(each.classDir).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.')
                digests[name]?.let { it == Recordability.classDigest(each.file.readBytes()).value }
                    ?: (each.at <= TimeUnit.MILLISECONDS.toNanos(recorded.takenMillis) && here)
            }
            if (!same) return null
            val text = when (val state = recorded.entries[path]) {
                is WorkingTree.Present -> state.sha
                null -> committed(path) ?: return null
                else -> return null
            }
            return text.takeIf { it !in now.forms }
        }

        /** As the commit holds it, where git counts it as changed since: a filter may write it otherwise into the working tree. */
        private fun committed(path: String): String? {
            if (path !in tracked) return null
            val text = asked.raw(listOf("cat-file", "blob", "${asked.stamp}:./$path")) ?: return null
            return if (UNREADABLE in text) null else digest(text.replace("\r\n", "\n").toByteArray())
        }
    }

    private fun isSource(path: String) = SOURCE_SUFFIXES.any(path::endsWith) && !path.startsWith('"')

    private fun nowOf(source: File): Now? = runCatching {
        val at = timeOf(source)!!
        val bytes = source.readBytes()
        // Saved while it was read: its time and its text may not belong together.
        check(timeOf(source) == at)
        val unix = bytes.toString(Charsets.ISO_8859_1).replace("\r\n", "\n")
        val (text, windows) = listOf(unix, unix.replace("\n", "\r\n")).map { digest(it.toByteArray(Charsets.ISO_8859_1)) }
        Now(at, text, setOf(digest(bytes), text, windows))
    }.getOrNull()

    /** The class files the source at [path] compiled to, none where a part of them cannot be told. */
    private fun classesOf(asked: Asked, path: String, listing: MutableMap<File, Map<String, List<File>>>): List<Written> {
        val dirs = asked.classDirs(path).filter(asked.loaded::mayLoad).ifEmpty { return emptyList() }
        val packages = (if (path.endsWith(ChangeDetection.SCALA)) ChangeDetection.scalaPackagesOf(asked.rootDir, path)
        else ChangeDetection.packageOf(asked.rootDir, path)?.let(::setOf)) ?: return emptyList()
        return dirs.flatMap { dir ->
            packages.flatMap { name ->
                val directory = if (name.isEmpty()) dir else File(dir, name.replace('.', '/'))
                listing.getOrPut(directory) { bySource(directory) }[path.substringAfterLast('/')].orEmpty()
                    .map { Written(dir, it, timeOf(it) ?: return emptyList()) }
            }
        }
    }

    /** The class files of [directory] by the source file each names. */
    private fun bySource(directory: File): Map<String, List<File>> =
        directory.listFiles().orEmpty().filter { it.name.endsWith(".class") && it.isFile }.sorted()
            .groupBy { artifacts.sourceFileOf(it.readBytes()).orEmpty() }

    /** For what it reads of one class file, which asks nothing of a classpath. */
    private val artifacts = TaskArtifacts(emptyList(), emptyList())

    private fun timeOf(file: File): Long? = runCatching { Files.getLastModifiedTime(file.toPath()).to(TimeUnit.NANOSECONDS) }.getOrNull()

    private fun read(mapDir: File): Map<String, Made> = rows(mapDir, FILE).mapNotNull { row ->
        val classes = row.drop(2).chunked(3)
        if (row.size < 5 || classes.any { it.size != 3 }) return@mapNotNull null
        row[0] to Made(row[1], classes.map { (dir, file, at) -> Written(File(dir), File(dir, file), at.toLongOrNull() ?: return@mapNotNull null) })
    }.toMap()

    private fun rows(mapDir: File, name: String): List<List<String>> = runCatching {
        File(mapDir, name).takeIf(File::isFile)?.readLines().orEmpty().map { Tsv.split(it).toList() }
    }.getOrDefault(emptyList())

    private fun write(mapDir: File, name: String, rows: List<List<String>>) {
        val file = File(mapDir, name)
        if (rows.isEmpty()) {
            file.delete()
            check(!file.exists())
            return
        }
        mapDir.mkdirs()
        writeAtomically(file, rows.joinToString("") { Tsv.join(*it.toTypedArray()) + "\n" })
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** What a byte that is no text of the charset git's output is read in becomes. */
    private const val UNREADABLE = '\uFFFD'

    private const val MAIN = "main"
    private const val MOST_NAMED = 5

    /** The directories Gradle keeps what an artifact transform made of a jar in. */
    private val TRANSFORMS = setOf("transforms", ".transforms")
}
