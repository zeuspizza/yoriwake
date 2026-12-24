package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import java.io.File

/**
 * The directories a listing of which answers otherwise since the capture, because a class came or a
 * class source went. A new class of this task's own test output is no absence to judge, since
 * discovery runs its tests, but another test can list the directory it came to: a naming check, a
 * rule over every test class. Any other new class forces when a test listed anything
 * ([UnfoundClasses]), unless a test JVM's lookup of its name places it; the listings count then too.
 */
internal object ListedDirectories {

    /** Stands for a directory outside the root project, where the map records no listing. */
    private const val ANYWHERE = AgentContract.FIRST_TOUCH_ANY + "/"

    /**
     * Each such directory and every one above it up to the root, relative to the root with a `/` at the
     * end, as [AgentContract.MOVED_FILES_PROPERTY] holds one: a walk from further up shows a class in a
     * package that is new too. With them, the class file and source file names of each new class, a `/`
     * before each: a test can have asked for one as a resource and not found it.
     */
    fun changed(
        change: ChangeDetection.Change,
        /** The classes the comparison with the capture found new, gone or changed; null when it did not run. */
        moved: Set<String>?,
        artifacts: TaskArtifacts,
        rootDir: File,
        /** The classes the capture recorded. */
        held: Set<String>,
    ): Set<String> {
        if (moved == null) return setOf(ANYWHERE)
        val changed = mutableSetOf<File>()
        val asked = sortedSetOf<String>()
        fun inTestOutput(name: String) = artifacts.onlyInTestOutput(listOf(name to ByteArray(0)))
        for (name in moved) {
            if (isAnonymous(name)) continue
            val outputs = artifacts.outputsHolding(name)
            val gone = outputs.isEmpty()
            if (name in held && !gone) continue
            val outer = name.substringBefore('$')
            // A nested class that came to a class the capture held, or left it, counts for a test class only.
            if (outer != name && outer in held && artifacts.outputsHolding(outer).isNotEmpty() && !inTestOutput(outer)) continue
            // Nothing says which output held a class that is gone.
            (if (gone) artifacts.ownRoots() else outputs).mapTo(changed) { packageDir(it, name) }
            if (!gone) asked += "/" + name.substringAfterLast('.') + ".class"
        }
        val (there, gone) = change.prefixesByPath.entries.partition { File(rootDir, it.key).exists() }
        gone.mapTo(changed) { File(rootDir, it.key).absoluteFile.parentFile }
        val leftBehind = gone.flatMapTo(mutableSetOf()) { it.value }
        for ((path, prefixes) in there) {
            val names = prefixes.flatMap { artifacts.classesFor(it).orEmpty() }.map { it.first }
            // A class the capture held whose source file went came back in a new one: another
            // language, or another source directory.
            if (names.isEmpty() || (names.any(held::contains) && prefixes.none(leftBehind::contains))) continue
            changed += File(rootDir, path).absoluteFile.parentFile
            asked += "/" + path.substringAfterLast('/')
        }
        return changed.flatMapTo(sortedSetOf()) { upwards(rootDir, it) } + asked
    }

    /** Why the tests of some JVM run for [directories], for the run's own report; null when none does. */
    fun reason(mapDir: File, directories: Set<String>, letterCase: LetterCase): String? {
        if (directories.isEmpty()) return null
        val listings = MapReader.listingsOf(mapDir) ?: return "the map does not record what the test JVMs listed, so every test runs"
        if (ANYWHERE in directories) return "it lies outside the root project, where no listing is recorded, so every test runs"
        val changed = letterCase.fold(directories)
        val listed = listings.values(AgentContract.LISTING_DIRECTORY)
            .filter { it == AgentContract.FIRST_TOUCH_ANY || letterCase.fold(it) + "/" in changed }
            .map { if (it == AgentContract.FIRST_TOUCH_ANY) "a directory that could not be told" else it }
        val asked = listings.values(AgentContract.LISTING_NAME)
            .filter { name -> directories.any { it.equals("/" + name.substringAfterLast('/'), ignoreCase = true) } }
        return when {
            listed.isNotEmpty() -> "a test JVM listed ${listed.joinToString()}, so the tests from that listing on run"
            asked.isNotEmpty() -> "a test JVM asked for ${asked.joinToString()}, so the tests from there on run"
            else -> null
        }
    }

    /**
     * Whether [name] is an anonymous class or a lambda compiled to one (`Outer$1`, `Outer$foo$1`): an ordinary
     * edit adds and removes them, and its number is no name a scan could judge. A local class
     * (`Outer$1Local`) has one.
     */
    private fun isAnonymous(name: String): Boolean =
        name.substringAfterLast('$', "").let { last -> last.isNotEmpty() && last.all { it in '0'..'9' } }

    private fun packageDir(output: File, className: String): File =
        className.substringBeforeLast('.', "").let { if (it.isEmpty()) output else File(output, it.replace('.', '/')) }

    /** [directory] as it is named and where its links lead, as the agent records a listing of it. */
    private fun upwards(rootDir: File, directory: File): Set<String> {
        val place = above(RealPlace.of(rootDir), RealPlace.of(directory)) ?: setOf(ANYWHERE)
        return above(rootDir, directory).orEmpty() + place
    }

    /** Null when [directory] is not beneath [rootDir], or this system cannot name it. */
    private fun above(rootDir: File, directory: File): Set<String>? = runCatching {
        val root = rootDir.absoluteFile.toPath().normalize()
        val path = directory.absoluteFile.toPath().normalize()
        if (!path.startsWith(root)) return null
        generateSequence(path) { it.parent }.takeWhile { it != root }
            .mapTo(mutableSetOf("./")) { root.relativize(it).toString().replace(File.separatorChar, '/') + "/" }
    }.getOrNull()
}
