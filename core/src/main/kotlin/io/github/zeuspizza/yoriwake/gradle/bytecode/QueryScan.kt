package io.github.zeuspizza.yoriwake.gradle.bytecode

import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import java.io.File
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
    fun testClasses(dirs: Collection<File>): List<String> = dirs.filter(File::isDirectory).flatMap { dir ->
        dir.walkTopDown().filter { it.isFile && it.name.endsWith(".class") && it.name != "module-info.class" && it.name != "package-info.class" }
            .mapNotNull { file ->
                val name = file.relativeTo(dir).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.')
                if (name.split('$').drop(1).any { part -> part.firstOrNull()?.isDigit() == true }) return@mapNotNull null
                val synthetic = runCatching { ClassReader(file.readBytes()).access and Opcodes.ACC_SYNTHETIC != 0 }.getOrDefault(false)
                name.takeUnless { synthetic }
            }.toList()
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
