package io.github.zeuspizza.yoriwake.gradle.change

import java.io.File
import java.nio.file.Files

/**
 * One classpath's entries in Gradle's transform cache: their keys, asked in classpath order, and
 * their digests, through [memo].
 *
 * Gradle keeps each artifact transform's output in a workspace named by a hash of the transform's
 * input, parameters and implementation, so a parameter that lists every jar moves the path of each
 * of them on one library's bump. The key leaves the hash out. Two outputs then share a file name
 * (`classes.jar`), so a repeated key gets `#2`, `#3` in classpath order.
 */
internal class TransformedEntries(private val memo: DigestMemo = DigestMemo()) {
    /** An [entry] with its [key], the [output] its transform wrote, which holds the entry or is it, and the workspace's [hash]. */
    data class Transformed(val entry: File, val key: String, val output: File, val hash: String)

    private val repeated = mutableMapOf<String, Int>()

    /** [entry], at [relative] under the Gradle user home; null outside the transform cache. */
    fun of(entry: File, relative: String): Transformed? {
        val (cache, hash, output, rest) = ENTRY.matchEntire(relative)?.destructured ?: return null
        val key = "$cache*/$output$rest"
        val count = repeated.merge(key, 1, Int::plus)!!
        val path = entry.absoluteFile.normalize().path
        return Transformed(File(path), if (count > 1) "$key#$count" else key, File(path.dropLast(rest.length)), hash)
    }

    /**
     * Reads every transformed jar of [classpath] into the memo, several at once: a module path of
     * 350 MB takes seconds one jar after another. What [digest] then finds missing it reads itself.
     */
    fun readAhead(classpath: Collection<File>) {
        classpath.filter { IN_CACHE.containsMatchIn(it.invariantSeparatorsPath) }
            .parallelStream().map { it.absoluteFile.normalize() }.filter(File::isFile).forEach { archive(it) }
    }

    /**
     * The entry's own content: a jar by its entries, its directory entries included, a directory by
     * its files and directories; "absent" when missing. Its key does not tell a transform that now
     * writes another directory entry, which a package scan or `getResources("a/b/")` sees. A
     * directory past the file budget is named by its workspace's hash, as nothing smaller vouches for it.
     */
    fun digest(transformed: Transformed): String {
        val entry = transformed.entry
        return when {
            entry.isFile -> archive(entry)
            entry.isDirectory -> runCatching { tree(entry, emptySet(), ClasspathFiles.MAX_FILES, Long.MAX_VALUE) }
                .getOrElse { return ClasspathFiles.UNREADABLE } ?: transformed.hash
            else -> ClasspathFiles.contentDigest(entry)
        }
    }

    /**
     * What the transforms of [entries] wrote beside them, by the key of each workspace's first
     * entry with [BESIDE] appended: a library's resources, a jar the entry's manifest names. A workspace that holds
     * nothing else has none. One whose other files are too many or too large to read for this, such
     * as an unpacked distribution, or cannot be read, is named by its hash: any other input then
     * moves it, as Gradle's own path for it does.
     */
    fun beside(entries: Collection<Transformed>): Map<String, String> =
        entries.groupBy { it.output }.mapNotNull { (output, inIt) ->
            val own = inIt.mapTo(hashSetOf()) { it.entry }
            if (output in own) return@mapNotNull null
            val digest = runCatching { tree(output, own, BESIDE_FILES, BESIDE_BYTES) }.getOrNull() ?: inIt.first().hash
            if (digest == NOTHING) null else inIt.first().key + BESIDE to digest
        }.toMap()

    /**
     * Each file and directory beneath [directory] by its path and content, leaving out [except] and
     * the directories above them; [NOTHING] when nothing is left, null past [maxFiles] files and
     * directories or [maxBytes]. Throws when anything cannot be listed or read.
     */
    private fun tree(directory: File, except: Set<File>, maxFiles: Int, maxBytes: Long): String? {
        val above = except.flatMapTo(hashSetOf()) { entry -> generateSequence(entry.parentFile) { it.parentFile }.takeWhile { it != directory } }
        var files = 0
        var bytes = 0L
        val found = mutableListOf<File>()
        for (file in directory.walkTopDown().onEnter { it !in except }.onFail { _, failure -> throw failure }) {
            if (file == directory || file in except || file in above) continue
            if (++files > maxFiles) return null
            if (file.isFile) bytes += file.length()
            if (bytes > maxBytes) return null
            found += file
        }
        if (found.isEmpty()) return NOTHING
        return ClasspathFiles.digestOf(
            found.map { file ->
                // A tool a transform unpacks runs or not by this bit; Windows has none and reports every file as executable.
                val executable = if (File.separatorChar == '/' && file.isFile && file.canExecute()) "\u0000executable" else ""
                val path = file.relativeTo(directory).invariantSeparatorsPath + executable
                when {
                    file.isDirectory -> "$path/"
                    // A link to nothing holds nothing to read; an unpacked archive may carry one.
                    !file.exists() && Files.isSymbolicLink(file.toPath()) -> "$path\u0000-> ${Files.readSymbolicLink(file.toPath())}"
                    ClasspathFiles.namesAnArchive(file) -> "$path\u0000${archive(file).also { check(it != ClasspathFiles.UNREADABLE) }}"
                    else -> "$path\u0000${memo.digest(file, "bytes") { ClasspathFiles.bytesOf(file) }}"
                }
            }.sorted(),
        )
    }

    private fun archive(file: File) = memo.digest(file, "entries") { ClasspathFiles.contentDigest(file, transformed = true) }

    companion object {
        /** Appended to an entry's key for the row of what its transform wrote beside it. */
        const val BESIDE = " (written beside it)"

        /** The cache, the workspace's hash, what the transform wrote there (`transformed`), and the path in it. */
        private val ENTRY = Regex("(caches/[^/]+/transforms/)([^/]+)/([^/]+)(.*)")

        /** Whether [file] lies in the cache under [gradleUserHome]. */
        fun holds(file: File, gradleUserHome: File): Boolean =
            file.absoluteFile.relativeToOrNull(gradleUserHome.absoluteFile)?.let { ENTRY.matches(it.invariantSeparatorsPath) } == true

        private val IN_CACHE = Regex("/caches/[^/]+/transforms/[^/]+/")

        private const val NOTHING = "nothing"

        /** Above any exploded Android library's, whose largest known holds 544 files in 4 MB. */
        private const val BESIDE_FILES = 5_000
        private const val BESIDE_BYTES = 64L * 1024 * 1024
    }
}

/** Whether [file] lies in Gradle's transform cache under [gradleUserHome], where a project's own artifact can too. */
internal fun isTransformed(file: File, gradleUserHome: File): Boolean = TransformedEntries.holds(file, gradleUserHome)
