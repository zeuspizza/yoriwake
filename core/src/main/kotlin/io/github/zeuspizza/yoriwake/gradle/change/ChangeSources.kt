package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import java.io.File

/**
 * Which changed file gave which class of the change set, and which gave none
 * ([AgentContract.CHANGE_SOURCES_PROPERTY]). A file that is no change for the task (ignored, an
 * IDE's state, another module's) is in neither, since the scoped change does not hold it.
 */
internal object ChangeSources {

    /**
     * The files behind [change], and those of [unlinked], which it holds no class of, each path as [path] spells it. Classes are named as the selector
     * judges them: a moved Kotlin file's under the file it moved from, beside the new file's path.
     */
    fun of(change: ChangeDetection.Change, unlinked: Collection<String>, path: (String) -> String): List<String> {
        // The names a moved file took over: the file it moved from still holds them, and is gone.
        val taken = change.prefixesByPath.values.flatten().filter { change.movedFrom(it) != it }.mapTo(HashSet(), change::movedFrom)
        return change.prefixesByPath.flatMap { (source, classes) ->
            classes.filterNot { it in taken }
                .map { PathIgnore.escape(path(source)) + "\t" + PathIgnore.escape(change.movedFrom(it)) }
        }.distinct() + (change.unmappablePaths + unlinked).map { PathIgnore.escape(path(it)) + "\t" }.distinct()
    }

    /**
     * A changed path from the repository's top level: git names one below the build's root from that
     * root, and any other from the top already. As it is when git cannot say where the root lies.
     */
    fun fromTop(rootDir: File, bases: List<String>): (String) -> String {
        // The usual build, which asks git nothing.
        if (File(rootDir, ".git").exists()) return { it }
        val git = ChangeDetection.directRunner(rootDir)
        val prefix = ChangeDetection.rootPrefix(git, rootDir).orEmpty()
        if (prefix.isEmpty()) return { it }
        val outside = bases.flatMapTo(HashSet()) { ChangeDetection.outsideRoot(git, rootDir, it).orEmpty() }
        return { if (it in outside) it else "$prefix/$it" }
    }

    /** What the list says: the files behind each class, and those behind none. */
    class Read(private val filesByClass: Map<String, Set<String>>, val unlinked: List<String>) {
        /** The one file [name] came from; null when none did, or more than one. */
        fun fileOf(name: String): String? = filesByClass[name]?.singleOrNull()
    }

    /** Reads [items], unescaped by the caller's split of the list. */
    fun read(items: List<String>): Read {
        val classes = HashMap<String, MutableSet<String>>()
        val unlinked = sortedSetOf<String>()
        for (item in items) {
            val path = item.substringBeforeLast('\t')
            val name = item.substringAfterLast('\t')
            if (name.isEmpty()) unlinked += path else classes.getOrPut(name, ::sortedSetOf) += path
        }
        return Read(classes, unlinked.toList())
    }
}
