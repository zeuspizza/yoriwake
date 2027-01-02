package io.github.zeuspizza.yoriwake.gradle.bytecode

import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * What a query reads from bytes to name what only the test JVM's discovery decides: the test classes
 * the map may never have seen, and whether a pin or declared-dependency tag can be in force at all.
 */
internal object QueryScan {

    /** The tags a test JVM reads from a descriptor at discovery, as their strings sit in a constant pool. */
    val TAGS = listOf(AlwaysRun.TAG, DependsOn.TAG_PREFIX)

    /** How many bytes the tag scan reads before it gives up and says so. */
    const val TAG_BUDGET_BYTES = 512L * 1024 * 1024

    /**
     * Every class in [dirs] that discovery could run as a test, by binary name: anonymous and local
     * classes (a numeric `$` segment) and synthetic ones are left out, since no engine discovers them.
     */
    fun testClasses(dirs: Collection<File>): List<String> = named(dirs) { name, file ->
        name.split('$').drop(1).none { part -> part.firstOrNull()?.isDigit() == true } &&
            !runCatching { ClassReader(file.readBytes()).access and Opcodes.ACC_SYNTHETIC != 0 }.getOrDefault(false)
    }

    /** Every class in [dirs], by binary name, the anonymous and synthetic ones too. */
    fun classes(dirs: Collection<File>): List<String> = named(dirs) { _, _ -> true }

    private fun named(dirs: Collection<File>, kept: (String, File) -> Boolean): List<String> = dirs.filter(File::isDirectory).flatMap { dir ->
        dir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") && it.name != "module-info.class" && it.name != "package-info.class" }
            .map { it.relativeTo(dir).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.') to it }
            .filter { (name, file) -> kept(name, file) }.map { it.first }.toList()
    }.distinct().sorted()

    /** Which of [TAGS] the scanned entries hold, and why the scan stopped short, or null when it finished. */
    class Tags(val found: List<String>, val incomplete: String?)

    /**
     * Searches every class on [classpath] but those [skip] names (the agent's own jar, which holds the
     * constants) for the tags' strings. Over-inclusive by design: a hit can only mark an answer open,
     * and a meta-annotation or an inherited tag puts the string somewhere on the classpath.
     */
    fun tags(classpath: Collection<File>, skip: (File) -> Boolean, budget: Long = TAG_BUDGET_BYTES): Tags {
        val needles = TAGS.map { it to it.toByteArray(Charsets.UTF_8) }
        val found = linkedSetOf<String>()
        var read = 0L
        fun look(bytes: ByteArray) {
            read += bytes.size
            needles.forEach { (tag, needle) -> if (tag !in found && contains(bytes, needle)) found += tag }
        }
        for (entry in classpath) {
            if (skip(entry) || !entry.exists()) continue
            if (found.size == needles.size) break
            if (read > budget) return Tags(found.toList(), "more than ${budget / (1024 * 1024)} MB of classes on the test runtime classpath")
            val failure = runCatching {
                if (entry.isDirectory) {
                    entry.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach { if (read <= budget) look(it.readBytes()) }
                } else if (entry.name.endsWith(".jar") || entry.name.endsWith(".zip")) {
                    ZipFile(entry).use { zip ->
                        zip.entries().asSequence().filter { it.name.endsWith(".class") }.forEach { e ->
                            if (read <= budget) look(zip.getInputStream(e).use { it.readBytes() })
                        }
                    }
                }
            }.exceptionOrNull()
            if (failure != null) return Tags(found.toList(), "${entry.name} could not be read ($failure)")
        }
        if (read > budget) return Tags(found.toList(), "more than ${budget / (1024 * 1024)} MB of classes on the test runtime classpath")
        return Tags(found.toList(), null)
    }

    /** What one jar holds, so a jar on many tasks' classpaths is read once per daemon. */
    private class JarTags(val globs: Set<String>, val alwaysRun: Boolean, val unstarted: String?, val junits: Boolean, val bytes: Long)

    private val jars = ConcurrentHashMap<String, JarTags>()

    /** The [globs] of every `yoriwake-depends-on:` constant, as written, and whether some class holds the always-run tag. */
    class Declared(
        val globs: Set<String>,
        val alwaysRun: Boolean,
        /** A class JUnit calls though no test or container starts ([JUnitTypes.REFUSED]), but for JUnit's own; null for none. */
        val unstarted: String?,
        /** The entries of the class path that hold a class in one of JUnit's packages. */
        val junits: Set<File>,
    )

    /**
     * The glob of every `yoriwake-depends-on:` constant in the classes of [classpath]'s directories
     * and jars, as written; null when they cannot be told: an entry that cannot be read, or more than
     * [budget] bytes of classes. A constant that only starts as a tag does, built further at run
     * time, is in the answer too, for the caller to refuse.
     */
    fun dependsOnGlobs(classpath: Collection<File>, budget: Long = TAG_BUDGET_BYTES): Set<String>? = declared(classpath, budget)?.globs

    /** What the classes of [classpath] declare by tag; null when it cannot be told, as for [dependsOnGlobs]. */
    fun declared(classpath: Collection<File>, budget: Long = TAG_BUDGET_BYTES): Declared? = runCatching {
        val globs = sortedSetOf<String>()
        var alwaysRun = false
        var unstarted: String? = null
        val junits = HashSet<File>()
        // Counted from a remembered jar as well, so the answer does not depend on what the daemon read before.
        var read = 0L
        for (entry in classpath) {
            if (entry.isDirectory) {
                entry.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach {
                    val bytes = it.readBytes()
                    read += bytes.size
                    if (read > budget) return null
                    globs += globsIn(bytes)
                    alwaysRun = alwaysRun || contains(bytes, ALWAYS_RUN)
                    unstarted = unstarted ?: runsUnstarted(bytes)
                    if (JUnitTypes.isInItsPackages(it.relativeTo(entry).invariantSeparatorsPath)) junits += entry
                }
            } else if (entry.isFile && (entry.name.endsWith(".jar") || entry.name.endsWith(".zip"))) {
                val jar = tagsOfJar(entry, budget)
                read += jar.bytes
                if (read > budget) return null
                globs += jar.globs
                alwaysRun = alwaysRun || jar.alwaysRun
                unstarted = unstarted ?: jar.unstarted
                if (jar.junits) junits += entry
            }
        }
        Declared(globs, alwaysRun, unstarted, junits)
    }.getOrNull()

    private fun tagsOfJar(jar: File, budget: Long): JarTags {
        val stat = Files.readAttributes(jar.toPath(), BasicFileAttributes::class.java)
        if (jars.size > MAX_JARS) jars.clear()
        return jars.computeIfAbsent("${jar.absolutePath}\u0000${stat.size()}\u0000${stat.lastModifiedTime()}\u0000${stat.fileKey()}\u0000$budget") {
            val globs = mutableSetOf<String>()
            var alwaysRun = false
            var unstarted: String? = null
            var junits = false
            var read = 0L
            ZipFile(jar).use { zip ->
                // Past the budget the tags cannot be told anyway.
                zip.entries().asSequence().filter { it.name.endsWith(".class") }.takeWhile { read <= budget }.forEach { entry ->
                    val bytes = zip.getInputStream(entry).use { it.readBytes() }
                    read += bytes.size
                    globs += globsIn(bytes)
                    alwaysRun = alwaysRun || contains(bytes, ALWAYS_RUN)
                    unstarted = unstarted ?: runsUnstarted(bytes)
                    // Under `META-INF/versions/<n>/` too, where a later Java looks first.
                    junits = junits || JUnitTypes.isInItsPackages(entry.name.replace(VERSIONED, ""))
                }
            }
            JarTags(globs, alwaysRun, unstarted, junits, read)
        }
    }

    private val DEPENDS_ON = DependsOn.TAG_PREFIX.toByteArray(Charsets.UTF_8)
    private val ALWAYS_RUN = AlwaysRun.TAG.toByteArray(Charsets.UTF_8)

    private val VERSIONED = Regex("^META-INF/versions/\\d+/")
    private val REFUSED = JUnitTypes.REFUSED.map { it.toByteArray(Charsets.UTF_8) }

    /** The class [bytes] hold, where it extends one of [JUnitTypes.REFUSED] directly; a class that extends it in turn has that one beside it. */
    private fun runsUnstarted(bytes: ByteArray): String? {
        if (REFUSED.none { contains(bytes, it) }) return null
        // One this cannot read is told as such a class, and leaves the tags of the others to be read.
        val reader = runCatching { ClassReader(bytes) }.getOrElse { return "a class that cannot be read" }
        if (JUnitTypes.isInItsPackages(reader.className)) return null
        // A type nested in one of them implements it.
        return reader.className.takeIf { (reader.interfaces.toList() + reader.superName).filterNotNull().any { type -> JUnitTypes.REFUSED.any { type == it || type.startsWith("$it$") } } }
    }

    private fun globsIn(bytes: ByteArray): List<String> {
        // Most classes hold none, and only one that does is parsed.
        if (!contains(bytes, DEPENDS_ON)) return emptyList()
        val reader = ClassReader(bytes)
        return (1 until reader.itemCount).mapNotNull { item ->
            val offset = reader.getItem(item)
            if (offset == 0 || reader.readByte(offset - 1) != UTF8_CONSTANT) return@mapNotNull null
            val length = Short.SIZE_BYTES + reader.readUnsignedShort(offset)
            // Trimmed, as JUnit trims a tag.
            DependsOn.globOf(DataInputStream(ByteArrayInputStream(bytes, offset, length)).readUTF().trim())
        }
    }

    /** A class file's constant-pool tag for a string's characters. */
    private const val UTF8_CONSTANT = 1

    /** Far above one build's own jars; past it the daemon has outlived many builds. */
    private const val MAX_JARS = 10_000

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean {
        val first = needle[0]
        outer@ for (i in 0..haystack.size - needle.size) {
            if (haystack[i] != first) continue
            for (j in 1 until needle.size) if (haystack[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }
}
