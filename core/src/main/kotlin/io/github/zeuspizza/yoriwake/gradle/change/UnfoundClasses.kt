package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import java.io.File
import java.nio.file.Path

/**
 * Which changed files whose classes the capture did not hold no test could have found. Nothing the map
 * records names a class that did not exist: a test that lists the classes' directory, or asks for a file
 * by name, answers otherwise once it does. So such a class may be judged by its absence, as an unloaded
 * class the capture held is, only when no test JVM did anything that could have found it.
 *
 * It never says which tests a listing would date. Any one that could show the class keeps the full run.
 */
internal object UnfoundClasses {

    /** The files of [unfound] no test could have found, with their [newClasses], and why each other file was not vouched for. */
    class Verdict(
        val unfound: Set<String>,
        val newClasses: Set<String>,
        val reasons: Map<String, String>,
    ) {
        companion object {
            val NONE = Verdict(emptySet(), emptySet(), emptyMap())
        }
    }

    /**
     * Of [prefixes], those with a class the map's digest table does not hold; the others are not in the
     * answer at all. None of them may be this task's own test output, which discovery runs.
     */
    fun judge(
        prefixes: Collection<String>,
        mapDir: File,
        artifacts: TaskArtifacts,
        change: ChangeDetection.Change,
        facts: ClasspathView,
        /** The digest of the build-script filter this run is under; see [MapReader.read]. */
        unionFilter: String?,
        /** The class digests the capture recorded. */
        held: Map<String, String>,
        letterCase: LetterCase = LetterCase.of(facts.rootDir),
    ): Verdict {
        val new = prefixes.associateWith { prefix ->
            artifacts.classesFor(prefix).orEmpty().filter { (name, _) -> change.movedFrom(name) !in held }
        }.filterValues { it.isNotEmpty() }
        if (new.isEmpty()) return Verdict.NONE
        if (new.size > MOST_JUDGED) return Verdict(emptySet(), emptySet(), new.mapValues { "the change adds more than $MOST_JUDGED such files" })
        // A class or source file asked for in vain is touched by the class name it was asked for by, whose letter case may differ.
        val names = new.values.flatMapTo(mutableSetOf()) { classes -> classes.map { it.first } }
        val map = runCatching { MapReader.read(mapDir, unionFilter).comparedIn(letterCase, names) }.getOrNull()
        val everywhere = whatCouldFindAnything(mapDir, map, artifacts, facts)
        // The class's own reason first: what the map holds may be mended, and it would still force.
        val annotated = new.mapNotNull { (prefix, classes) -> annotationReason(classes)?.let { prefix to it } }.toMap()
        if (map == null || everywhere != null) return Verdict(emptySet(), emptySet(), new.mapValues { everywhere.orEmpty() } + annotated)
        val reasons = new.mapNotNull { (prefix, classes) ->
            (annotated[prefix] ?: whatCouldFind(prefix, classes, map, artifacts, change, facts.rootDir, held.keys))?.let { prefix to it }
        }.toMap().toMutableMap()
        // Last and at once, since each reads the whole output.
        val left = (new - reasons.keys).mapValues { (_, classes) ->
            TaskArtifacts.Mention(classes.mapTo(sortedSetOf()) { it.first }, filesOf(classes, artifacts).orEmpty())
        }
        reasons += artifacts.mentionsOutside(left) { isOf(it, change.classPrefixes) }
        reasons += mentionsRead(left - reasons.keys, map, artifacts, change, facts.rootDir, letterCase)
        val unfound = new - reasons.keys
        return Verdict(unfound.keys, unfound.values.flatten().mapTo(mutableSetOf()) { it.first }, reasons)
    }

    /** What could have found any class whatever its name, or null. The reads come last: there can be thousands. */
    private fun whatCouldFindAnything(mapDir: File, map: MapReader.Result?, artifacts: TaskArtifacts, facts: ClasspathView): String? {
        whatWasNotRecorded(mapDir, map, facts)?.let { return it }
        val written = BuildState(facts, artifacts)
        val listings = map!!.listings()
        listedInBuild(listings, written)?.let { return it }
        val touches = map.firstTouches().asSequence() + map.namedTouches().asSequence()
        if (touches.any { it.className() == ANY }) return "a test JVM could have seen every class"
        if (map.loadedClasses() == null) return "no loaded-class list this run can trust was recorded"
        // Whatever the directory is, there now or not: a copy of the classes, or one generated file for
        // each, is named in no way that can be told, and the build or a test can make it after this.
        listings.values(AgentContract.LISTING_DIRECTORY).firstOrNull()?.let { return "a test JVM listed the directory $it" }
        return listings.values(AgentContract.LISTING_ARCHIVE).firstOrNull { !File(it).isAbsolute || File(it).exists() }
            ?.let { "a test JVM listed the entries of $it" }
            ?: readInBuild(map, written)
    }

    /**
     * What a test JVM read or listed, or could have, that the build writes off the class path, or null.
     * The build can write there what it found in the classes, their names or their annotations, in a file
     * or as one file for each, and do so again after this run was decided, whether or not it is there now.
     */
    fun whatTheBuildCouldTell(mapDir: File, map: MapReader.Result?, artifacts: TaskArtifacts, facts: ClasspathView): String? {
        whatWasNotRecorded(mapDir, map, facts)?.let { return it }
        val written = BuildState(facts, artifacts)
        return listedInBuild(map!!.listings(), written) ?: readInBuild(map, written)
    }

    /** Why the map cannot say all that its test JVMs read and listed, or null. */
    private fun whatWasNotRecorded(mapDir: File, map: MapReader.Result?, facts: ClasspathView): String? {
        if (map == null || !map.isUsable) return "the map could not be read"
        val listings = map.listings() ?: return "the map does not record what the test JVMs listed"
        val reads = map.resourceReads() ?: return "the map does not record what the test JVMs read"
        val jvms = map.jvms() + (recordedJvms(mapDir) ?: return "the map does not say which test JVMs it holds")
        if (jvms.any { !listings.recorded(it) || !reads.recorded(it) }) {
            return "a test JVM's listings or reads were not recorded"
        }
        if (reads.reads().any { it.className() == ANY } || KINDS.any { ANY in listings.values(it) }) {
            return "a test JVM could have seen every class"
        }
        // A listing or a read outside the root leaves no row, so none there says nothing.
        val root = realPath(facts.rootDir)
        return facts.buildDirs.values.firstOrNull { !beneath(root, File(it)) }
            ?.let { "the build directory $it lies outside the root project" }
    }

    private fun listedInBuild(listings: MapReader.Listings, written: BuildState): String? =
        (listings.values(AgentContract.LISTING_DIRECTORY) + listings.values(AgentContract.LISTING_ARCHIVE)).firstOrNull(written::holds)
            ?.let { "a test JVM listed $it, which the build writes" }

    private fun readInBuild(map: MapReader.Result, written: BuildState): String? =
        map.resourceReads().reads().asSequence().map { it.className() }.distinct().firstOrNull(written::holds)
            ?.let { "a test JVM read $it, which the build writes" }

    /**
     * What the build writes off the class path. Each directory of the build is resolved once, since a map
     * can hold thousands of reads and a build hundreds of modules.
     */
    private class BuildState(private val facts: ClasspathView, private val artifacts: TaskArtifacts) {
        private val root by lazy { realPath(facts.rootDir) }
        private val modules by lazy { facts.moduleDirs.keys.map { realPath(File(facts.rootDir, it)) } }
        private val buildDirs by lazy { facts.buildDirs.values.map { realPath(File(it)) to realPath(File(it, "surefire")) } }

        /** Whether the file a recorded read or listing names is one. */
        fun holds(read: String): Boolean = readFrom(facts.rootDir, read).let { file -> isBuildState(file) && !artifacts.onClasspath(file) }

        /**
         * Whether [file] lies in a module's build directory, but for what the build tool itself puts there
         * and every test JVM reads: the files of Surefire's own directory, and the JaCoCo agent Gradle
         * unpacks. A path this system cannot name does, and so does one below the root in no module this run
         * knows: Maven started in a module's directory keeps the root's map, and knows no build directory but
         * that module's.
         */
        private fun isBuildState(file: File): Boolean = runCatching {
            file.toPath()
            if (file.name == JACOCO_AGENT) return false
            val path = realPath(file) ?: return false
            fun below(directory: Path?) = directory != null && path.startsWith(directory)
            buildDirs.any { (build, surefire) -> below(build) && !below(surefire) } || below(root) && modules.none(::below)
        }.getOrDefault(true)
    }

    /** The file a recorded read or listing names: a path below the root, an absolute one outside it, or `<archive>!/<entry>`. */
    private fun readFrom(rootDir: File, read: String): File =
        read.substringBefore("!/").let { path -> File(path).takeIf(File::isAbsolute) ?: File(rootDir, path) }

    /** What could have found one of [classes], the new classes of [prefix], or null. */
    private fun whatCouldFind(
        prefix: String,
        classes: List<Pair<String, ByteArray>>,
        map: MapReader.Result,
        artifacts: TaskArtifacts,
        change: ChangeDetection.Change,
        rootDir: File,
        held: Set<String>,
    ): String? {
        val names = classes.mapTo(sortedSetOf()) { it.first }
        val files = filesOf(classes, artifacts) ?: return "one of its classes does not say which file it was compiled from"
        for (name in names) {
            if (change.movedFrom(name) != name) return "$name is judged under the name of the file it moved from"
            val outputs = artifacts.outputsHolding(name)
            if (outputs.isEmpty() || outputs.any { !beneath(rootDir, it) }) return "the output that holds $name lies outside the root project"
            if (!artifacts.sitsBesideAnother(name) { it in held && !isOf(it, change.classPrefixes) }) {
                return "no class of its package that the capture held sits beside $name"
            }
        }
        val sources = change.prefixesByPath.filterValues { prefix in it }.keys
        if (sources.any { !beneath(rootDir, File(rootDir, it)) }) return "its source file lies outside the root project"
        if (!map.unionSpeaksFor(prefix)) return "the loaded-class list does not speak for it"
        (map.firstTouches().asSequence() + map.namedTouches().asSequence()).firstOrNull { it.className() in names }
            ?.let { return "a test JVM looked for ${it.className()}" }
        map.listings().values(AgentContract.LISTING_NAME)
            .firstOrNull { asked -> files.any { it.equals(asked.substringAfterLast('/'), ignoreCase = true) } }
            ?.let { return "a test JVM asked for the file $it" }
        return null
    }

    /** Why an annotation could have one of [classes] found, or null. */
    private fun annotationReason(classes: List<Pair<String, ByteArray>>): String? = classes.firstNotNullOfOrNull { (name, bytes) ->
        when (Recordability.carriesRuntimeAnnotation(bytes)) {
            null -> "the annotations of $name could not be read"
            // A test class of another module: its annotations are for an engine that runs it there.
            true -> "$name carries an annotation that can be read at run time".takeUnless { Recordability.declaresTestMethod(bytes) }
            false -> null
        }
    }

    /** The class files and source files of [classes]; null when one does not name its source file. */
    private fun filesOf(classes: List<Pair<String, ByteArray>>, artifacts: TaskArtifacts): Set<String>? =
        classes.flatMapTo(sortedSetOf()) { (name, bytes) ->
            val source = artifacts.sourceFileOf(bytes)?.ifEmpty { null } ?: return null
            listOf(name.substringAfterLast('.') + ".class", source)
        }

    /** Of [mentions], each a file some test read holds or is named by, with the reason. */
    private fun mentionsRead(
        mentions: Map<String, TaskArtifacts.Mention>,
        map: MapReader.Result,
        artifacts: TaskArtifacts,
        change: ChangeDetection.Change,
        rootDir: File,
        letterCase: LetterCase,
    ): Map<String, String> {
        // A changed source is no list of classes, and the caller of the new class names it.
        val read = map.resourceReads().reads().mapTo(sortedSetOf()) { it.className() } - change.prefixesByPath.keys
        val files = read.map { path -> readFrom(rootDir, path).path + path.removePrefix(path.substringBefore("!/")) }
        val paths = read + read.map(letterCase::fold)
        fun held(forms: Collection<String>) =
            (forms + letterCase.fold(forms)).let { names -> paths.any { path -> names.any(path::contains) } } || artifacts.anyHolds(files, forms)
        if (mentions.isEmpty() || !held(mentions.values.flatMap { it.forms })) return emptyMap()
        return mentions.filterValues { held(it.forms) }.mapValues { "a file a test read names it, or could not be searched" }
    }

    /** Whether the class [name] is one a changed source file compiled to. */
    private fun isOf(name: String, prefixes: Set<String>): Boolean =
        name.substringBefore('$').let { outer -> outer in prefixes || outer.removeSuffix("Kt") in prefixes } || name in prefixes

    /** Whether [file] lies beneath [root] once links are followed, whether or not it exists. */
    private fun beneath(root: File, file: File): Boolean = beneath(realPath(root), file)

    private fun beneath(root: Path?, file: File): Boolean = root != null && realPath(file)?.startsWith(root) == true

    /** Where [file] lies once links are followed; null for a path this system cannot name. */
    private fun realPath(file: File): Path? = runCatching { RealPlace.of(file).toPath() }.getOrNull()

    /** The JVMs of [AgentContract.JVM_MODE_FILE], one that ran no test included; null when it cannot be read. */
    private fun recordedJvms(mapDir: File): Set<String>? = runCatching {
        File(mapDir, AgentContract.JVM_MODE_FILE).readLines().filter(String::isNotBlank).mapTo(mutableSetOf()) { Tsv.split(it).first() }
    }.getOrNull()

    private const val ANY = AgentContract.FIRST_TOUCH_ANY

    /** Each is looked for in every class and resource of the build; more than this is no small change. */
    private const val MOST_JUDGED = 50

    private const val JACOCO_AGENT = "jacocoagent.jar"

    private val KINDS = listOf(AgentContract.LISTING_DIRECTORY, AgentContract.LISTING_ARCHIVE, AgentContract.LISTING_NAME)
}
