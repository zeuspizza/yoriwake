package io.github.zeuspizza.yoriwake.gradle.change

import java.io.DataInputStream
import java.io.File
import java.util.zip.ZipFile

/**
 * Whether a build's own classes name something that is not the same in two worktrees of one clone: `.git`
 * (the main worktree's is a directory, a linked one's a file) or a path that leads out of the worktree. A
 * map does not say whether a test asked for one, only which files below the root it opened.
 */
internal object NamedPlaces {

    /** One text of a class, and the class file it is in. */
    class Found(val text: String, val where: String)

    /** The classes could not all be read; [why]. */
    class Unread(val why: String) : Exception(why)

    /**
     * The first text among the constants of the classes under [roots] and in [jars] that has `.git` as a
     * segment or leads more than [depth] directories up, or that alone when [neighbours], two worktrees
     * in one directory, find the same file there; null when none does. A test's working directory lies
     * [depth] directories below the worktree's top. Throws [Unread].
     */
    fun find(roots: Collection<File>, jars: Collection<File>, depth: Int, neighbours: Boolean): Found? {
        fun match(bytes: ByteArray, where: String): Found? =
            (constantsOf(bytes) ?: throw Unread("$where could not be read")).firstOrNull { differs(it, depth, neighbours) }?.let { Found(it, where) }
        if (roots.isEmpty() && jars.isEmpty()) throw Unread("none is compiled here")
        var visited = 0
        for (root in roots) {
            val pending = ArrayDeque(listOf(root))
            while (pending.isNotEmpty()) {
                val dir = pending.removeLast()
                val entries = dir.listFiles() ?: throw Unread("$dir could not be listed")
                visited += entries.size
                if (visited > MAX_FILES) throw Unread("there are more than $MAX_FILES files under the class directories")
                for (entry in entries) {
                    if (entry.isDirectory) pending += entry
                    else if (entry.name.endsWith(".class")) match(readFully(entry), entry.path)?.let { return it }
                }
            }
        }
        for (jar in jars) {
            ZipFile(jar).use { zip ->
                for (entry in zip.entries()) {
                    if (!entry.name.endsWith(".class")) continue
                    match(zip.getInputStream(entry).use { it.readBytes() }, "${jar.path}!/${entry.name}")?.let { return it }
                }
            }
        }
        return null
    }

    private fun readFully(file: File) = runCatching { file.readBytes() }.getOrElse { throw Unread("$file could not be read") }

    internal fun differs(text: String, depth: Int, neighbours: Boolean): Boolean {
        // A joined text (`dir + "/.git"`) keeps its constant parts in one entry, a control character for each other part.
        val segments = text.split('/', '\\', '\u0001', '\u0002')
        if (GIT in segments) return true
        return !neighbours && segments.takeWhile { it == ".." || it == "." }.count { it == ".." } > depth
    }

    /** Every UTF-8 entry of the constant pool of the class file [bytes], or null when they are not one. */
    internal fun constantsOf(bytes: ByteArray): List<String>? = runCatching {
        DataInputStream(bytes.inputStream()).use { input ->
            fun skip(bytes: Int) = require(input.readNBytes(bytes).size == bytes)
            require(input.readInt() == 0xCAFEBABE.toInt())
            input.readInt()
            val count = input.readUnsignedShort()
            val texts = mutableListOf<String>()
            var index = 1
            while (index < count) {
                when (val tag = input.readUnsignedByte()) {
                    1 -> texts += input.readUTF()
                    3, 4, 9, 10, 11, 12, 17, 18 -> skip(4)
                    // Each takes two places of the pool.
                    5, 6 -> { skip(8); index++ }
                    7, 8, 16, 19, 20 -> skip(2)
                    15 -> skip(3)
                    else -> error("tag $tag")
                }
                index++
            }
            texts
        }
    }.getOrNull()

    private const val GIT = ".git"
    private const val MAX_FILES = 200_000
}
