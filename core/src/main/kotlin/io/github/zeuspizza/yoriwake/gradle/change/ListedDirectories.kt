package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.facts.DirectorySpelling
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile

/**
 * What the capture's test JVMs listed, or asked for by name, that answers otherwise now because a class
 * or a class source came, went or moved: a naming check, a rule over every test class, a scan.
 *
 * One rule for all of them. A source changes every directory above it. A class changes every listed
 * directory and archive in a module's build directory that has to do with its package ([Places]): which
 * output held it then, or holds it now, is not asked, so a copy the build makes counts as the output
 * does. An edit that adds no class and no source, and removes none, changes nothing here.
 *
 * A new class outside the task's own test output mostly never gets here: it forces when a test listed
 * anything ([UnfoundClasses]).
 */
internal object ListedDirectories {

    /** Stands for a directory outside the root project, where the map records no listing. */
    private const val ANYWHERE = AgentContract.FIRST_TOUCH_ANY + "/"

    /** Ends an archive, as a `/` ends a directory. */
    private const val ARCHIVE = "!/"

    private val LISTED = listOf(AgentContract.LISTING_DIRECTORY, AgentContract.LISTING_ARCHIVE)

    /** What there is to judge. */
    class Changes(
        val change: ChangeDetection.Change,
        /** The changed class sources [change] leaves out, since the task's classpath carries no class of theirs. */
        val offClasspath: Collection<String>,
        /** The comparison with the capture's classes; null when it did not run. */
        val compared: DigestWidening?,
        /** The classes the capture recorded. */
        val held: Set<String>,
        /** Whether a source was there when the map was recorded; null when nobody can tell. */
        val wasThere: (path: String) -> Boolean?,
    )

    /**
     * Each directory and archive of [listings] that answers otherwise, as [AgentContract.MOVED_FILES_PROPERTY]
     * holds one, and the names of the class files and source files in question, a `/` before each: a test can
     * have asked for one as a resource. The root is always among them once anything came, went or moved,
     * so a JVM whose listings were not recorded runs whole.
     */
    fun changed(changes: Changes, facts: ClasspathView, artifacts: TaskArtifacts, listings: MapReader.Listings?): Set<String> =
        // A path this system cannot name, or a disk error, must not fail the build: any listing may have changed.
        runCatching { judge(changes, facts, artifacts, listings) }.getOrDefault(setOf(ANYWHERE))

    private fun judge(changes: Changes, facts: ClasspathView, artifacts: TaskArtifacts, listings: MapReader.Listings?): Set<String> {
        val compared = changes.compared ?: return setOf(ANYWHERE)
        // Where nobody can tell what was there, it counts as moved.
        fun there(path: String) = File(facts.rootDir, path).exists()
        fun moved(path: String) = there(path) != changes.wasThere(path)
        val sources = changes.change.prefixesByPath.filterKeys(::moved)
        val offClasspath = changes.offClasspath.filter(::moved)
        fun parent(path: String) = File(facts.rootDir, path).absoluteFile.parentFile
        val stayed = changes.held - compared.gone
        val names = compared.added.filterTo(sortedSetOf()) { it !in stayed && !isNestedInMain(it, stayed, artifacts) }
        // What holds a class that was only added is all that ever did; one that left may have been anywhere.
        val left = names.any { it in changes.held && !isAnonymous(it) } || !sources.keys.all(::there)
        val inTestOutput = !left && artifacts.onlyInTestOutput(names.map { it to ByteArray(0) })
        val outputs = if (inTestOutput) facts.testOutputFiles() else artifacts.ownRoots() + artifacts.ownJars
        for (prefix in sources.values.flatten()) {
            names += prefix
            artifacts.classesFor(prefix).orEmpty().mapTo(names) { it.first }
        }
        names.removeAll(::isAnonymous)
        if (names.isEmpty() && sources.isEmpty() && offClasspath.isEmpty()) return emptySet()

        val changed = sortedSetOf("./")
        names.mapTo(changed) { "/" + it.substringAfterLast('.') + ".class" }
        (sources.keys + offClasspath).mapTo(changed) { "/" + it.substringAfterLast('/') }
        // Named by its file: no class path entry says what it compiled to.
        offClasspath.mapTo(changed) { "/" + it.substringAfterLast('/').substringBeforeLast('.') + ".class" }
        val places = Places(facts, artifacts)
        // A listing out there leaves no row, so any JVM may have made one.
        if (names.isNotEmpty() && outputs.any(places::isOutside) || sources.keys.any { places.isOutside(parent(it)) }) changed += ANYWHERE
        if (listings == null || LISTED.all { listings.values(it).isEmpty() }) return changed

        val above = (sources.keys + offClasspath).flatMapTo(HashSet()) { places.above(parent(it)) }
        val judges = mutableListOf<Places.Judge>()
        if (names.isNotEmpty()) judges += places.anywhere(names.mapTo(HashSet()) { it.substringBeforeLast('.', "") }, left)
        val moduleDirs = DirectorySpelling(offClasspath, LetterCase.of(facts.rootDir)).of(facts.moduleDirs)
        offClasspath.groupBy { compiledOutputOf(it, facts, moduleDirs) }.forEach { (buildDir, paths) ->
            if (buildDir != null) judges += places.offClasspath(File(buildDir), paths.flatMapTo(HashSet()) { packagesOf(it, facts) }, !paths.all(::there))
        }
        listings.values(AgentContract.LISTING_DIRECTORY).filter { it.lowercase(Locale.ROOT) in above || judges.any { judge -> judge.directory(it) } }
            .mapTo(changed) { "$it/" }
        listings.values(AgentContract.LISTING_ARCHIVE).filter { judges.any { judge -> judge.archive(it) } }
            .mapTo(changed) { it + ARCHIVE }
        return changed
    }

    /** Why the tests of some JVM run for [changed], for the run's own report; null when none does. */
    fun reason(mapDir: File, changed: Set<String>): String? {
        if (changed.isEmpty()) return null
        val listings = MapReader.listingsOf(mapDir) ?: return "the map does not record what the test JVMs listed, so every test runs"
        if (ANYWHERE in changed) return "it lies outside the root project, where no listing is recorded, so every test runs"
        fun told(kind: String, end: String, unknown: String) = listings.values(kind)
            .filter { it == AgentContract.FIRST_TOUCH_ANY || it + end in changed }
            .map { if (it == AgentContract.FIRST_TOUCH_ANY) unknown else it }
        val listed = told(AgentContract.LISTING_DIRECTORY, "/", "a directory that could not be told") +
            told(AgentContract.LISTING_ARCHIVE, ARCHIVE, "an archive that could not be told")
        val asked = listings.values(AgentContract.LISTING_NAME)
            .filter { name -> changed.any { it.equals("/" + name.substringAfterLast('/'), ignoreCase = true) } }
        return when {
            listed.isNotEmpty() -> "a test JVM listed ${listed.joinToString()}, so the tests from that listing on run"
            asked.isNotEmpty() -> "a test JVM asked for ${asked.joinToString()}, so the tests from there on run"
            else -> null
        }
    }

    /**
     * Whether [name] is a class the compiler names: an anonymous one or a lambda (`Outer$1`, `Outer$foo$1`), a
     * Groovy closure (`Outer$_closure2`), a Kotlin table for an enum (`Outer$WhenMappings`). An ordinary edit
     * adds and removes them, and no rule over names could judge one. A local class (`Outer$1Local`) has a name.
     */
    private fun isAnonymous(name: String): Boolean = UNNAMED.matches(name.substringAfterLast('$', ""))

    private val UNNAMED = Regex("(.*_(closure|lambda))?[0-9]+|(When|Entries)Mappings")

    /** Whether [name] is nested in a main class that [stayed]: an ordinary edit adds and removes one, so it counts for a test class only. */
    private fun isNestedInMain(name: String, stayed: Set<String>, artifacts: TaskArtifacts): Boolean =
        name.substringBefore('$').let { outer ->
            outer != name && outer in stayed && !artifacts.onlyInTestOutput(listOf(outer to ByteArray(0)))
        }

    private fun packagesOf(path: String, facts: ClasspathView): Set<String> =
        (if (path.endsWith(ChangeDetection.SCALA)) ChangeDetection.scalaPackagesOf(facts.rootDir, path) else null)
            ?: ChangeDetection.packageOf(facts.rootDir, path)?.let(::setOf)
            ?: setOf(ChangeDetection.pathName(path, facts.compileRoots())?.substringBeforeLast('.', "").orEmpty())
}

/**
 * Where the classes of a package can lie in a build, by the paths the agent records: relative to the root
 * project, as named and as their links lead. Compared without letter case, which some file systems ignore.
 */
private class Places(private val facts: ClasspathView, artifacts: TaskArtifacts) {

    private val root = facts.rootDir.absoluteFile.toPath().normalize()
    private val realRoot = RealPlace.of(facts.rootDir).toPath()
    private val ownRoots = artifacts.ownRoots()
    private val onClasspath = ownRoots + artifacts.ownJars

    /** The compiled classes' directories the build names, and Maven's, there or not. */
    private val outputs = facts.sourceSets().values.flatten().flatMap { it.outputDirs } +
        facts.buildDirs.values.flatMap { listOf(File(it, "classes"), File(it, "test-classes")) }

    fun isOutside(file: File): Boolean = !RealPlace.of(file).toPath().startsWith(realRoot)

    /** [directory] and every one above it up to the root. */
    fun above(directory: File): Set<String> = forms(directory).flatMapTo(HashSet(), ::upwards)

    /** For classes of [packages] that any module's build directory can hold. */
    fun anywhere(packages: Set<String>, left: Boolean) =
        Judge(packages, left, facts.buildDirs.values.map(::File) + ownRoots, ownRoots + outputs, emptyList())

    /** For classes of [packages] in [buildDir] that are not on the classpath, whose own entries hold none of them. */
    fun offClasspath(buildDir: File, packages: Set<String>, left: Boolean) =
        Judge(packages, left, listOf(buildDir), outputs.filter { it.startsWith(buildDir) } - onClasspath.toSet(), onClasspath)

    /** Which listed directories and archives of [buildDirs] have to do with [packages], of which a class was added or, with [left], went. */
    inner class Judge(packages: Set<String>, private val left: Boolean, buildDirs: Collection<File>, classRoots: Collection<File>, except: Collection<File>) {

        private val paths = packages.map { it.replace('.', '/').lowercase(Locale.ROOT) }
        private val defaultPackage = "" in paths
        /** `a` and `a/b` for `a/b`: a walk that shows a class of a new package had listed one of these, or its root. */
        private val leading = paths.flatMapTo(HashSet(), ::upwards) - ""
        private val topDirectories = packages.mapTo(HashSet()) { it.substringBefore('.') } - ""
        private val builds = buildDirs.flatMapTo(HashSet(), ::forms)
        private val aboveRoots = classRoots.flatMapTo(HashSet(), ::above)
        private val roots = classRoots.flatMapTo(HashSet(), ::forms)
        private val excepted = except.flatMapTo(HashSet(), ::forms)

        /**
         * One above the compiled classes, a package's own directory or one leading to it, or one that holds its
         * first directory. Outside the compiled classes, once a class left, any: a copy does not say what it held.
         */
        fun directory(listed: String): Boolean {
            val path = listed.lowercase(Locale.ROOT)
            if (path in aboveRoots) return true
            if (!counts(path)) return false
            val there = File(facts.rootDir, listed)
            if (upwards(path).none(roots::contains)) {
                // A test's own temporary directories, which it lists to remove them.
                if (!there.exists() && builds.any { path.startsWith("$it/tmp/") }) return false
                if (left) return true
            }
            return path.indices.any { (it == 0 || path[it - 1] == '/') && path.substring(it) in leading } ||
                topDirectories.any { File(there, it).exists() } ||
                defaultPackage && there.list().orEmpty().any { it.endsWith(".class") }
        }

        /** One whose entries name a package, or cannot say: one that cannot be read or holds another, and any once a class left. */
        fun archive(listed: String): Boolean = counts(listed.lowercase(Locale.ROOT)) && (left || defaultPackage || runCatching {
            ZipFile(File(facts.rootDir, listed)).use { zip ->
                zip.entries().asSequence().map { "/" + it.name.lowercase(Locale.ROOT) }
                    .any { entry -> NESTED.any(entry::endsWith) || paths.any { "/$it/" in entry } }
            }
        }.getOrDefault(true))

        private fun counts(path: String): Boolean {
            val upwards = upwards(path)
            return upwards.any(builds::contains) && upwards.none(excepted::contains)
        }
    }

    /** [file] below the root as named and where its links lead, `.` for the root itself; empty when neither lies there. */
    private fun forms(file: File): Set<String> = listOf(root to file.absoluteFile.toPath().normalize(), realRoot to RealPlace.of(file).toPath())
        .filter { (root, path) -> path.startsWith(root) }
        .mapTo(HashSet()) { (root, path) -> root.relativize(path).toString().replace(File.separatorChar, '/').lowercase(Locale.ROOT).ifEmpty { "." } }

    /** [path] and each part that leads to it, with `.` for the root. */
    private fun upwards(path: String): List<String> =
        UntrackedUnread.upwards(path) + "."

    private companion object {
        /** An archive in an archive, as a Spring Boot jar holds the build's other modules. */
        val NESTED = listOf(".jar", ".war", ".zip")
    }
}
