package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.gradle.facts.DirectorySpelling
import io.github.zeuspizza.yoriwake.gradle.facts.RealPaths
import io.github.zeuspizza.yoriwake.gradle.facts.anyCase
import io.github.zeuspizza.yoriwake.gradle.facts.pathOf
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * The build's `pathIgnore`: changed paths its owner declares no test reads, taken out of the change
 * set before anything else sees it. Paths that change what compiles or what a build reads are never
 * taken out, whatever an entry matches, and each match is reported either way, so a wrong
 * declaration can be found.
 *
 * A build also gets [DEFAULTS], unless it turns them off: documentation, docs-site sources, API
 * dumps and CI configuration, which no test build reads as a rule, the directory of another build
 * this one neither includes nor builds ([NESTED_BUILD]), and a Node project kept beside the build
 * ([NODE_PROJECT]). A default entry is held to more than a user's, since nobody vouched for it:
 * see [gated].
 */
internal object PathIgnore {

    /**
     * Matched after the build's own entries. `docs/` is the top-level directory only. An `.api` file
     * under an `api` directory is a binary-compatibility dump, which a check task reads, not a test.
     */
    val DEFAULTS = listOf(
        ".github/", "docs/", "**/README*", "**/*.md", "**/*.adoc", "**/RELEASE-NOTES*", "**/RELEASE_NOTES*",
        "**/*.mdx", "**/mkdocs.yml", "**/antora-playbook.yml", "**/api/**/*.api",
    )

    /**
     * The default entry for a path inside another build: a directory below the root with its own
     * settings file (on Maven, its own `pom.xml`) that this build neither includes nor builds
     * ([nestedBuildRoot]). Matched by directory, not by a pattern, after the build's own entries.
     */
    const val NESTED_BUILD = "nested-build"

    /**
     * The default entry for a path inside a Node project kept beside the build: a directory below
     * the root with its own `package.json` that is no project or module of this build
     * ([nodeProjectRoot]). Matched by directory after [NESTED_BUILD], on when [DEFAULTS] are.
     */
    const val NODE_PROJECT = "node-project"

    /**
     * The entry `testWrittenPathsUnread` turns on, for an untracked file the capture saw and no test
     * JVM read ([UntrackedUnread]). Judged after every other entry, on by itself whether or not
     * [DEFAULTS] are, and held to a default's protections.
     */
    const val UNTRACKED_UNREAD = "untracked-unread"

    /**
     * The entry `looseSourcesUnread` turns on, for a tracked class source that lies in no source set
     * ([LooseSources]). Matched after [DEFAULTS], on by itself whether or not they are, and held to a
     * default's protections.
     */
    const val LOOSE_SOURCE = "loose-source"

    /**
     * What a test that starts a Node tool names: the tool's process reads files the map does not
     * see. `node` itself is searched only under [Declaration.nodeStrict], being part of too many
     * names (`nodes`, `nodeId`).
     */
    private val NODE_LAUNCHERS = listOf("npm", "npx", "yarn", "pnpm")

    /**
     * The default entries for documentation, which a module's `src` directory keeps only where
     * the directory below it is a source set of that module or the module's source sets are not
     * all known ([Declaration.sourceSetNames]).
     */
    private val DOCUMENTATION = setOf("**/*.md", "**/*.adoc", "**/*.mdx", "**/mkdocs.yml", "**/antora-playbook.yml")

    /** How a default entry is spelled where an entry is written as text: the console and the change set. */
    private const val DEFAULT_PREFIX = "default:"

    /** Why a path an entry matches stays in the change set. */
    enum class Protection(val token: String) {
        /** Outside the Gradle root: git prints it verbatim, so it looks like a root-relative path. */
        OUTSIDE_ROOT("outside-root"),

        /**
         * Quoted by git, as it prints a name with bytes it escapes: the string is not the path, so no
         * protection below can be judged on it.
         */
        GIT_QUOTED("git-quoted"),

        /** A build script, a settings or properties file, a version catalog, or build logic. */
        BUILD_FILE("build-file"),

        /** Under a source set's directory, or under any `src` directory. */
        SOURCE_SET("source-set"),

        /**
         * A compiled class of the task holds the path or its file name; for a path inside another
         * build, the nested build's directory, its name, or a directory above it below the root; for
         * a path inside a Node project, the name of a Node tool that may run there.
         */
        NAMED_IN_CLASSES("named-in-classes"),

        /**
         * Inside another build or a Node project whose directory the test task hands its test JVM (a
         * JVM argument, a system property, an environment value, its working directory), or the
         * task's handed paths could not be read: a test may run that build or project in a process
         * of its own.
         */
        HANDED_TO_TESTS("handed-to-tests"),

        /**
         * [LOOSE_SOURCE] alone: a build script, `gradle.properties` or POM names the path's file name or a
         * directory above it below the root, or they could not all be read.
         */
        NAMED_IN_BUILD("named-in-build"),

        /** A default entry, and the map cannot show that no test JVM read the path. */
        NO_READ_EVIDENCE("no-read-evidence"),

        /**
         * A default entry, and the test task declares an input file under the root beyond its
         * classpath and test classes: what a build task derived from the path may reach the test there.
         */
        TASK_INPUT("task-input"),

        /**
         * An [UNTRACKED_UNREAD]: a test JVM read the path at capture. Running the tests from that
         * read on would not do, as what they read may be what an earlier test wrote. A new
         * or deleted [LOOSE_SOURCE]: a test JVM listed a directory above it, or its listings are not known.
         */
        READ_AT_CAPTURE("read-at-capture"),
    }

    /** What the map says about whether a test read an ignored path. */
    enum class Evidence(val token: String) {
        /** A test JVM read it, or every file, at capture: the tests from that point on run. */
        READ("read"),

        /** Every JVM that ran a test recorded its reads, and none read it. */
        NOT_READ("not-read"),

        /** The map records no reads, or some JVM's reads were not recorded. */
        NO_READ_EVIDENCE("no-read-evidence"),
    }

    /**
     * [default] when [entry] is one of [DEFAULTS] rather than the build's own; [nestedRoot] the
     * other build's directory when [entry] is [NESTED_BUILD].
     */
    data class Ignored(val path: String, val entry: String, val default: Boolean = false, val nestedRoot: String? = null) {
        /** [entry] as text names it: `default:docs/` for a default. */
        val label: String get() = labelOf(entry, default)
    }

    data class Kept(val path: String, val entry: String, val protection: Protection, val default: Boolean = false) {
        /** [entry] as text names it: `default:docs/` for a default. */
        val label: String get() = labelOf(entry, default)
    }

    private fun labelOf(entry: String, default: Boolean) = if (default) DEFAULT_PREFIX + entry else entry

    /** The change set after the declaration: [kept] goes on, [ignored] is logged, [notIgnored] too. */
    class Applied(val kept: List<String>, val ignored: List<Ignored>, val notIgnored: List<Kept>) {
        companion object {
            fun none(paths: List<String>) = Applied(paths, emptyList(), emptyList())
        }
    }

    /**
     * The entries and what protects a path from them, as plain values a task action may hold.
     * [sourceDirs] and [buildLogicDirs] are root-relative; [outsideRoot] holds the changed paths git
     * reported outside the Gradle root. [defaults] are tried after [entries]. [maven] adds Maven's
     * build files to Gradle's, with [moduleDirs] the reactor's module directories, root-relative: a
     * `pom.xml` in any other directory below the root is another build's. On Gradle, [moduleDirs]
     * are the projects' directories.
     */
    class Declaration(
        val entries: List<String>,
        val rootDir: File,
        val sourceDirs: List<String>,
        val buildLogicDirs: List<String>,
        val outsideRoot: Set<String>,
        val defaults: List<String> = emptyList(),
        val maven: Boolean = false,
        val moduleDirs: List<String> = emptyList(),
        /** Files a resource directory that is a whole module's directory takes in, kept as [Protection.SOURCE_SET]. */
        val sourceFiles: Set<String> = emptySet(),
        /**
         * The root-relative directories an `includeBuild` names in any settings file of this build or
         * the builds it includes, beside [buildLogicDirs]; null turns [NESTED_BUILD] off: the defaults
         * are off, or a settings file includes a build this could not read.
         */
        val includedBuildDirs: List<String>? = null,
        /**
         * Module directory to the names of its source sets, for each Gradle module that reports all
         * of them (no Android or Kotlin Multiplatform plugin). A module it leaves out keeps any `src`
         * directory protected from a documentation default.
         */
        val sourceSetNames: Map<String, Set<String>> = emptyMap(),
        /** Whether a compiled class naming `node` keeps every [NODE_PROJECT] path too. */
        val nodeStrict: Boolean = false,
        /** Whether [UNTRACKED_UNREAD] is matched. */
        val untrackedUnread: Boolean = false,
        /** What [LOOSE_SOURCE] is judged by; null matches none. */
        val looseSources: LooseSources? = null,
    ) : java.io.Serializable {
        /**
         * Whether [path] matches an entry or a default, [UNTRACKED_UNREAD] aside, which only the map can
         * tell. For [LOOSE_SOURCE], as far as [LooseSources.mayMatch] tells.
         */
        fun matches(path: String): Boolean =
            (entries + defaults).any { PathIgnore.matches(it, path) } || nestedBuildRoot(path, this) != null ||
                nodeProjectRoot(path, this) != null || looseSources?.mayMatch(rootDir, path) == true

        /**
         * Whether [path] lies in a Gradle project's directory outside its `src`, where a file may be
         * no change for a task that does not reach the project ([LooseFiles]).
         */
        fun mayBeLoose(path: String): Boolean =
            !maven && ClasspathScope.looseDir(path, moduleDirs.associateWith { it }, emptyMap()) != null

        /** Whether [path] lies outside the root: as git's difference names it, or as one git was told to overlook there, from the root. */
        fun liesOutside(path: String) = path in outsideRoot || path.startsWith("../")

        /** This declaration with [outside] as [outsideRoot]. */
        fun withOutsideRoot(outside: Set<String>) = copy(outsideRoot = outside)

        /** This declaration in another worktree of the same clone, at [root]. */
        fun rootedAt(root: File) = Declaration(
            entries, root, sourceDirs, buildLogicDirs, outsideRoot, defaults, maven, moduleDirs, sourceFiles,
            includedBuildDirs, sourceSetNames, nodeStrict, untrackedUnread, looseSources,
        )

        /** This declaration with the build's directories as [spelling] spells them. */
        internal fun spelledAs(spelling: DirectorySpelling) = Declaration(
            entries, rootDir, spelling.of(sourceDirs), spelling.of(buildLogicDirs), outsideRoot, defaults, maven, spelling.of(moduleDirs), sourceFiles,
            includedBuildDirs?.let(spelling::of), spelling.of(sourceSetNames), nodeStrict, untrackedUnread, looseSources,
        )

        /** This declaration with [strict] as [nodeStrict]. */
        fun withNodeStrict(strict: Boolean) = copy(nodeStrict = strict)

        /** This declaration with [UNTRACKED_UNREAD] matched. */
        fun withUntrackedUnread() = copy(untrackedUnread = true)

        /** This declaration with [LOOSE_SOURCE] judged by [sources]. */
        fun withLooseSources(sources: LooseSources?) = copy(looseSources = sources)

        private fun copy(
            outsideRoot: Set<String> = this.outsideRoot,
            nodeStrict: Boolean = this.nodeStrict,
            untrackedUnread: Boolean = this.untrackedUnread,
            looseSources: LooseSources? = this.looseSources,
        ) = Declaration(
            entries, rootDir, sourceDirs, buildLogicDirs, outsideRoot, defaults, maven, moduleDirs, sourceFiles,
            includedBuildDirs, sourceSetNames, nodeStrict, untrackedUnread, looseSources,
        )
    }

    /**
     * Why [entry] is not an entry this grammar reads, or null when it is. A pattern written for
     * another tool's dialect fails here rather than meaning something else.
     */
    fun problem(entry: String): String? {
        val segments = normalized(entry).split('/')
        return when {
            entry.isBlank() -> "is empty"
            entry.any(Char::isISOControl) -> "holds a control character"
            entry.startsWith("!") -> "starts with `!`, and negation is not supported"
            entry.startsWith("/") -> "starts with `/`, but entries are relative to the root project"
            DRIVE.containsMatchIn(entry) -> "names a drive, but entries are relative to the root project"
            '\\' in entry -> "holds a backslash; separate directories with `/`"
            entry.any { it in "[]{}" } -> "holds `[`, `]`, `{` or `}`, and character classes and braces are not supported"
            segments.any { it == "." || it == ".." } -> "has a `.` or `..` segment"
            segments.any { "**" in it && it != "**" } -> "has `**` inside a segment, where it means only `*`; use it as a whole segment"
            else -> null
        }
    }


    /**
     * Whether [path] matches [entry] whole, case-exact: `*` within one segment, `?` one character
     * within one, `**` as a segment any number of segments, none included, and a trailing `/`
     * everything below that directory.
     */
    fun matches(entry: String, path: String): Boolean =
        matchFrom(normalized(entry).split('/'), 0, path.split('/'), 0)

    /** Whether [entry] can match a path below the directory [directory]. */
    fun reachesBelow(entry: String, directory: String): Boolean {
        val pattern = normalized(entry).split('/')
        directory.removeSuffix("/").split('/').forEachIndexed { at, segment ->
            if (at >= pattern.size) return false
            if (pattern[at] == "**") return true
            if (!segmentMatches(pattern[at], segment)) return false
            if (at == pattern.lastIndex) return false
        }
        return true
    }

    private fun normalized(entry: String) = if (entry.endsWith("/")) "$entry**" else entry

    private fun matchFrom(pattern: List<String>, p: Int, segments: List<String>, s: Int): Boolean {
        if (p == pattern.size) return s == segments.size
        if (pattern[p] == "**") return (s..segments.size).any { matchFrom(pattern, p + 1, segments, it) }
        return s < segments.size && segmentMatches(pattern[p], segments[s]) && matchFrom(pattern, p + 1, segments, s + 1)
    }

    private fun segmentMatches(glob: String, segment: String): Boolean {
        if ('*' !in glob && '?' !in glob) return glob == segment
        val regex = buildString {
            var literal = StringBuilder()
            fun flush() { if (literal.isNotEmpty()) append(Regex.escape(literal.toString())); literal = StringBuilder() }
            glob.forEach { c ->
                when (c) {
                    '*' -> { flush(); append(".*") }
                    '?' -> { flush(); append('.') }
                    else -> literal.append(c)
                }
            }
            flush()
        }
        return Regex(regex, RegexOption.DOT_MATCHES_ALL).matches(segment)
    }

    /**
     * Takes every path an entry matches out of [paths], unless it is protected. [namedInClasses]
     * answers which candidates a compiled class of the task names; null or a throw keeps them all.
     * [handed] answers the paths the test task hands its test JVM, which keep another build's
     * directory they lie in or above; null or a throw keeps every path inside another build or a
     * Node project. [judged] answers what [UNTRACKED_UNREAD] matches among the paths no other entry
     * does; null or a throw matches none. [loose] answers which of those are [LOOSE_SOURCE], each with
     * what keeps it; a throw matches none.
     */
    fun apply(
        paths: List<String>,
        declaration: Declaration?,
        handed: () -> Collection<File>?,
        judged: (Collection<String>) -> UntrackedUnread.Judged?,
        loose: (Collection<String>) -> Map<String, Protection?> = { emptyMap() },
        namedInClasses: (Collection<String>) -> Set<String>?,
    ): Applied {
        if (declaration == null ||
            (declaration.entries.isEmpty() && declaration.defaults.isEmpty() && declaration.includedBuildDirs == null &&
                !declaration.untrackedUnread && declaration.looseSources == null)
        ) {
            return Applied.none(paths)
        }
        val nestedRoots = mutableMapOf<String, String>()
        val nodeRoots = mutableMapOf<String, String>()
        val byEntry = paths.distinct().mapNotNull { path ->
            declaration.entries.firstOrNull { matches(it, path) }?.let { path to (it to false) }
                ?: nestedBuildRoot(path, declaration)?.let { root -> nestedRoots[path] = root; path to (NESTED_BUILD to true) }
                ?: nodeProjectRoot(path, declaration)?.let { root -> nodeRoots[path] = root; path to (NODE_PROJECT to true) }
                ?: declaration.defaults.firstOrNull { matches(it, path) }?.let { path to (it to true) }
        }.toMap()
        val looseSources = if (declaration.looseSources == null) emptyMap() else
            runCatching { loose(paths.distinct() - byEntry.keys) }.getOrDefault(emptyMap())
        val untracked = if (!declaration.untrackedUnread) null else runCatching { judged(paths.distinct() - byEntry.keys) }.getOrNull()
        val matched = byEntry + looseSources.mapValues { LOOSE_SOURCE to true } + untracked?.seen.orEmpty().associateWith { UNTRACKED_UNREAD to true }
        if (matched.isEmpty()) return Applied.none(paths)
        val protectedBy = mutableMapOf<String, Protection>()
        matched.forEach { (path, entry) ->
            val why = if (path in nestedRoots) null else protection(path, declaration, entry.second, entry.first)
            why?.let { protectedBy[path] = it }
        }
        val handedPaths by lazy { runCatching { handed() }.getOrNull() }
        val real by lazy { RealPaths(declaration.rootDir.toPath()) }
        if (nestedRoots.isNotEmpty()) {
            // A test that runs the other build (TestKit, an invoker) does it in a process whose reads
            // the map does not hold; it finds the build by naming its directory.
            val roots = nestedRoots.values.toSet()
            // A directory above the root names it too, as a test that walks `samples/` finds the build there.
            val ancestors = roots.associateWith { root ->
                generateSequence(root) { it.substringBeforeLast('/', "").ifEmpty { null } }.toList()
            }
            val candidates = ancestors.values.flatten().toSet()
            val namedNames = runCatching { namedInClasses(candidates) }.getOrNull() ?: candidates
            val named = roots.filter { root -> ancestors.getValue(root).any { it in namedNames } }.toSet()
            val handedFiles = handedPaths
            val handedRoots = if (handedFiles == null) roots else roots.filter { handsOver(handedFiles, declaration.rootDir, it, real) }.toSet()
            nestedRoots.forEach { (path, root) ->
                when (root) {
                    in named -> protectedBy[path] = Protection.NAMED_IN_CLASSES
                    in handedRoots -> protectedBy[path] = Protection.HANDED_TO_TESTS
                }
            }
        }
        val nodePaths = nodeRoots.filterKeys { it !in protectedBy }
        if (nodePaths.isNotEmpty()) {
            // A test that starts a Node tool, or is handed the project's directory, may have a
            // process of its own read the project's files, and the map does not hold those reads.
            // The directory's name is not searched: `ui` or `e2e` is inside almost every class.
            val launchers = if (declaration.nodeStrict) NODE_LAUNCHERS + "node" else NODE_LAUNCHERS
            val launcherNamed = runCatching { namedInClasses(launchers) }.getOrNull()?.isNotEmpty() ?: true
            val handedFiles = handedPaths
            val handedRoots = nodePaths.values.filterTo(mutableSetOf()) { handedFiles == null || handsOver(handedFiles, declaration.rootDir, it, real) }
            nodePaths.forEach { (path, root) ->
                when {
                    launcherNamed -> protectedBy[path] = Protection.NAMED_IN_CLASSES
                    root in handedRoots -> protectedBy[path] = Protection.HANDED_TO_TESTS
                }
            }
        }
        looseSources.forEach { (path, why) -> why?.let { protectedBy.putIfAbsent(path, it) } }
        untracked?.read.orEmpty().forEach { protectedBy.putIfAbsent(it, Protection.READ_AT_CAPTURE) }
        // An untracked clone is listed with a trailing `/`, which no class names it by.
        val listed = (matched.keys - protectedBy.keys).groupBy { it.removeSuffix("/") }
        val candidates = listed.keys
        if (candidates.isNotEmpty()) {
            // A file a test names can be read without the read being seen: handed to a process,
            // or checked for and never opened.
            val named = runCatching { namedInClasses(candidates) }.getOrNull() ?: candidates
            listed.filterKeys { it in named }.values.flatten().forEach { protectedBy[it] = Protection.NAMED_IN_CLASSES }
        }
        val ignored = matched.filterKeys { it !in protectedBy }
        return Applied(
            paths.filterNot { it in ignored },
            ignored.map { (path, entry) -> Ignored(path, entry.first, entry.second, nestedRoots[path]) }.sortedBy { it.path },
            protectedBy.map { (path, why) -> matched.getValue(path).let { Kept(path, it.first, why, it.second) } }.sortedBy { it.path },
        )
    }

    /** [apply] with [UNTRACKED_UNREAD] matching nothing, where no map is there to judge it. */
    fun apply(
        paths: List<String>,
        declaration: Declaration?,
        handed: () -> Collection<File>?,
        namedInClasses: (Collection<String>) -> Set<String>?,
    ): Applied = apply(paths, declaration, handed, { null }, namedInClasses = namedInClasses)

    /**
     * [applied] with every path a default entry left out put back when [taskInputs] answers any
     * file (`task-input`), and otherwise when [everyJvmRecorded] does not hold (`no-read-evidence`).
     * A user's entry stands as declared without read evidence; a default has nobody to vouch for it.
     * A [LOOSE_SOURCE] is also put back for want of read evidence when [unobservedJvms] holds: the task
     * runs code in JVMs the agent cannot see. Neither question is asked when no default left a path out.
     */
    fun gated(
        applied: Applied,
        everyJvmRecorded: () -> Boolean,
        taskInputs: () -> List<String>,
        unobservedJvms: () -> Boolean = { false },
    ): Applied {
        val defaults = applied.ignored.filter { it.default }
        if (defaults.isEmpty()) return applied
        // Not the per-path evidence: a path one JVM read is still unvouched for in a JVM whose
        // reads went unrecorded, and the selector opens no window there, so its tests would skip.
        val putBack: Map<Ignored, Protection> = if (taskInputs().isNotEmpty()) {
            defaults.associateWith { Protection.TASK_INPUT }
        } else if (!everyJvmRecorded()) {
            defaults.associateWith { Protection.NO_READ_EVIDENCE }
        } else {
            defaults.filter { it.entry == LOOSE_SOURCE }.takeIf { it.isNotEmpty() && unobservedJvms() }.orEmpty()
                .associateWith { Protection.NO_READ_EVIDENCE }
        }
        if (putBack.isEmpty()) return applied
        return Applied(
            applied.kept + putBack.keys.map { it.path },
            applied.ignored - putBack.keys,
            (applied.notIgnored + putBack.map { (it, why) -> Kept(it.path, it.entry, why, default = true) }).sortedBy { it.path },
        )
    }

    /**
     * What the map at [mapDir] says about each of [paths]: read when the selector opens a window for
     * it in some JVM; otherwise not read when every JVM that ran a test recorded its reads, and no
     * read evidence when any did not. [letterCase] is the project's file system's.
     */
    fun evidence(paths: Collection<String>, mapDir: File, letterCase: LetterCase): Map<String, Evidence> {
        if (paths.isEmpty()) return emptyMap()
        val map = runCatching { MapReader.read(mapDir).comparedIn(letterCase, emptyList()) }.getOrNull()
        val everyJvmRecorded = recordedEveryJvm(map)
        // All at once first: most often no JVM read any, and one look at the reads says so.
        val read = map?.takeIf { it.isUsable && Selector.ignoredPathWindows(it, paths).isNotEmpty() }
        return paths.associateWith { path ->
            when {
                read != null && Selector.ignoredPathWindows(read, listOf(path)).isNotEmpty() -> Evidence.READ
                everyJvmRecorded -> Evidence.NOT_READ
                else -> Evidence.NO_READ_EVIDENCE
            }
        }
    }

    /**
     * The paths the JVMs of the map at [mapDir] read beneath the root, root-relative, an archive's
     * entry as `<archive>!/<entry>`, or `*` for every file. Null when the map did not record every
     * JVM's reads, so a path missing here is not known to be unread.
     */
    fun recordedReads(mapDir: File): List<String>? {
        val map = runCatching { MapReader.read(mapDir) }.getOrNull()
        if (!recordedEveryJvm(map)) return null
        return map?.resourceReads()?.reads()?.map { it.className() }
    }

    /**
     * Which of [paths], root-relative source files, a test JVM of the map at [mapDir] opened. Null
     * when the map does not say so of every JVM.
     */
    fun sourcesRead(mapDir: File?, paths: Collection<String>, letterCase: LetterCase): Set<String>? {
        val map = runCatching { MapReader.read(mapDir ?: return null) }.getOrNull()
        if (!recordedEveryJvm(map)) return null
        val reads = map?.resourceReads() ?: return null
        if (map.entries().any { entry -> map.positionsOf(entry.testId()).any { !reads.recordedSources(it.jvm()) } }) return null
        return readLocations(reads.reads().map { it.className() }, paths, letterCase)
    }

    /**
     * Which of [locations], root-relative files or `<archive>!/<entry>`, one of [reads] reads: the
     * file, a directory above it, the archive holding it read whole, an entry of it when it is an
     * archive, or every file. [letterCase] is the project's file system's: a read of `Notes.md`, found
     * or not, is one of `notes.md` where it ignores case.
     */
    fun readLocations(reads: List<String>, locations: Collection<String>, letterCase: LetterCase): Set<String> {
        if (letterCase.ignored()) {
            val read = readLocations(reads.map(letterCase::fold), locations.map(letterCase::fold), LetterCase.TOLD_APART)
            return locations.filterTo(mutableSetOf()) { letterCase.fold(it) in read }
        }
        return locations.filterTo(mutableSetOf()) { location ->
            reads.any { row ->
                row == AgentContract.FIRST_TOUCH_ANY || row == location || location.startsWith("$row/") ||
                    location.startsWith("$row!/") ||
                    row.startsWith("$location!/")
            }
        }
    }

    /** Whether the map at [mapDir] recorded the reads of every JVM that ran a test. */
    fun recordsEveryJvm(mapDir: File): Boolean = recordedEveryJvm(runCatching { MapReader.read(mapDir) }.getOrNull())

    private fun recordedEveryJvm(map: MapReader.Result?): Boolean {
        if (map == null || !map.isUsable) return false
        val reads = map.resourceReads() ?: return false
        // A test with no position ran in a JVM nobody can name, so nothing shows its reads recorded.
        // The records that stand for no single test (code run outside any test, a class's static
        // setup) have no position by design; the tests they serve carry their own.
        return map.entries().all { entry ->
            val id = entry.testId()
            val positions = map.positionsOf(id)
            id == AgentContract.UNATTRIBUTED_RECORD_ID || id.startsWith(AgentContract.CLASS_SCOPED_RECORD_PREFIX) ||
                (positions.isNotEmpty() && positions.all { reads.recorded(it.jvm()) })
        }
    }

    /** The other build's or Node project's directory whose default entry left [ignored] out as no path handed to the tests reaches it; else null. */
    fun unhandedRoot(ignored: Ignored, declaration: Declaration): String? = when (ignored.entry) {
        NESTED_BUILD -> ignored.nestedRoot
        NODE_PROJECT -> nodeProjectRoot(ignored.path, declaration)
        else -> null
    }

    /**
     * Whether any of [handed] lies at or below [nestedRoot] (another build's or a Node project's
     * directory), or above it strictly below [rootDir],
     * as [io.github.zeuspizza.yoriwake.gradle.facts.modulesHolding] reads a handed path.
     */
    private fun handsOver(handed: Collection<File>, rootDir: File, nestedRoot: String, real: RealPaths): Boolean {
        val root = anyCase(rootDir.absoluteFile.toPath().normalize())
        val dirs = rootDir.absoluteFile.toPath().resolve(nestedRoot).normalize().let { listOfNotNull(it, real.of(it)) }.map(::anyCase)
        return (handed + real.of(handed)).any { file ->
            val path = pathOf(file)?.let(::anyCase) ?: return@any false
            dirs.any { dir -> path.startsWith(dir) || (dir.startsWith(path) && path.startsWith(root) && path != root) }
        }
    }

    /**
     * The directory of the other build [path] lies in, or null when it lies in none, or in one this
     * build may include or build: the shallowest directory above [path] that holds a settings file
     * (on Maven, a `pom.xml` of no reactor module), when it lies under no `src` and no `buildSrc`,
     * no project or module directory but the root's lies at, above or below it, no included build
     * or reported source directory either, and no `includeBuild` names it. Null for every path when
     * [Declaration.includedBuildDirs] is.
     */
    fun nestedBuildRoot(path: String, declaration: Declaration): String? {
        val included = declaration.includedBuildDirs ?: return null
        if (declaration.liesOutside(path) || path.startsWith("\"")) return null
        val directories = path.split('/').dropLast(1)
        for (depth in directories.indices) {
            val segments = directories.subList(0, depth + 1)
            val dir = segments.joinToString("/")
            if (declaration.maven) {
                if (dir in declaration.moduleDirs || !File(declaration.rootDir, "$dir/pom.xml").isFile) continue
            } else if (SETTINGS_FILES.none { File(declaration.rootDir, "$dir/$it").isFile }) {
                continue
            }
            if ("src" in segments || "buildSrc" in segments) return null
            fun related(other: String) = other == dir || other.startsWith("$dir/") || dir.startsWith("$other/")
            if (declaration.moduleDirs.any { it.isNotEmpty() && related(it) }) return null
            if ((included + declaration.buildLogicDirs + declaration.sourceDirs).any(::related)) return null
            return dir
        }
        return null
    }

    /**
     * The Node project directory [path] lies in, or null when it lies in none or the project may be
     * part of this build: the shallowest directory below the root above [path] that holds a
     * `package.json`, when it lies under no `src` and no `buildSrc`, and no project or module
     * directory but the root's, no included build, build-logic or reported source directory lies
     * at, above or below it. Null for every path when [Declaration.defaults] are off or
     * [Declaration.includedBuildDirs] is null, since an included build may then lie in the directory.
     */
    fun nodeProjectRoot(path: String, declaration: Declaration): String? {
        val included = declaration.includedBuildDirs ?: return null
        if (declaration.defaults.isEmpty()) return null
        if (declaration.liesOutside(path) || path.startsWith("\"")) return null
        val directories = path.split('/').dropLast(1)
        for (depth in directories.indices) {
            val segments = directories.subList(0, depth + 1)
            val dir = segments.joinToString("/")
            if (!File(File(declaration.rootDir, dir), "package.json").isFile) continue
            if (segments.any { it == "src" || it == "buildSrc" }) return null
            fun related(other: String) = other == dir || other.startsWith("$dir/") || dir.startsWith("$other/")
            val projects = declaration.moduleDirs.filter { it.isNotEmpty() }
            val builds = included + declaration.buildLogicDirs + declaration.sourceDirs
            return dir.takeIf { projects.none(::related) && builds.none(::related) }
        }
        return null
    }

    /**
     * The directories the `includeBuild` calls in a settings file's [text] name, as written; null when
     * one names its build by anything but a plain string literal, which leaves it unknown. A call in
     * a comment counts: one more build taken for included only keeps more.
     */
    fun includedBuilds(text: String): List<String>? {
        val calls = Regex("""\bincludeBuild\b""").findAll(text).count()
        val literals = INCLUDE_BUILD.findAll(text).map { it.groupValues[2] }.toList()
        if (literals.size != calls || literals.any { '$' in it || '\\' in it }) return null
        return literals
    }

    private val INCLUDE_BUILD = Regex("""\bincludeBuild\s*\(?\s*(["'])([^"'\n]*)\1""")

    /**
     * What keeps [path] in the change set whatever matched it, or null when nothing does; [default]
     * when a default entry matched it rather than the build's own, [entry] the entry that did.
     */
    fun protection(path: String, declaration: Declaration, default: Boolean = true, entry: String? = null): Protection? {
        // git lists a submodule, a link to a directory, or an untracked clone (with a trailing `/`) as
        // one path: the rules then judge that directory itself and what it holds.
        val whole = path.removeSuffix("/")
        val segments = whole.split('/')
        val isDirectory = File(declaration.rootDir, whole).isDirectory
        val directories = if (isDirectory) segments else segments.dropLast(1)
        fun holds(dirs: List<String>) = dirs.any { it == whole || it.startsWith("$whole/") }
        return when {
            declaration.liesOutside(path) -> Protection.OUTSIDE_ROOT
            path.startsWith("\"") -> Protection.GIT_QUOTED
            // Gradle's names stay build files on Maven too, so a repository that builds both ways
            // keeps either build's files; a Gradle build treats a pom.xml as any other file.
            declaration.maven && isMavenBuildFile(segments.last(), directories, declaration) -> Protection.BUILD_FILE
            // Untracked settings a build or a container the tests start reads, which no test JVM opens.
            entry == UNTRACKED_UNREAD && (segments.last().startsWith(".env") || segments.last() == "local.properties") ->
                Protection.BUILD_FILE
            isBuildFile(segments.last(), directories) ||
                declaration.buildLogicDirs.any { path.startsWith("$it/") } ||
                inNestedBuild(declaration.rootDir, directories) -> Protection.BUILD_FILE
            holds(declaration.buildLogicDirs + declaration.includedBuildDirs.orEmpty() + declaration.moduleDirs) -> Protection.BUILD_FILE
            holds(declaration.sourceDirs) -> Protection.SOURCE_SET
            // A default keeps out of any `src` directory, not only the layouts the build reports:
            // Android and multiplatform test resources, assets and generator inputs live under one
            // too. The build's own entry may name a file there no module declares as a root, such
            // as the changes plugin's `src/changes/changes.xml`.
            // In a Gradle module that reports all its source sets, `src/<name>/` with no source set of
            // that name is no source tree (`src/docs/asciidoc`), so documentation there may go.
            (default && srcProtects(directories, declaration, entry)) || declaration.sourceDirs.any { path.startsWith("$it/") } -> Protection.SOURCE_SET
            path in declaration.sourceFiles -> Protection.SOURCE_SET
            isDirectory -> heldProtection(whole, declaration, default, entry)
            else -> null
        }
    }

    /**
     * Whether an entry of the build's own that spells [path] could leave it out, as far as can be
     * told before the task's classes are searched for it; [kept] is what the run's entries matched
     * and could not leave out. Never a path the run has evidence a test may read, and never a
     * directory: git lists a submodule as one path, which may hold sources or build logic.
     */
    fun listable(path: String, declaration: Declaration, kept: List<Kept>): Boolean =
        problem(path) == null && !File(declaration.rootDir, path).isDirectory &&
            protection(path, declaration, default = false) == null &&
            kept.none {
                it.path == path &&
                    (!it.default || it.protection == Protection.NAMED_IN_CLASSES || it.protection == Protection.HANDED_TO_TESTS)
            }

    private fun srcProtects(directories: List<String>, declaration: Declaration, entry: String?): Boolean {
        if ("src" !in directories) return false
        if (declaration.maven) return true
        // A Node project lies under no `src` and in no module, so a `src` in it is the project's
        // own, which a module that reports no source sets (a root with no JVM plugin) would keep.
        if (entry == NODE_PROJECT) return false
        if (entry !in DOCUMENTATION) return true
        return directories.indices.filter { directories[it] == "src" }.any { src ->
            val above = directories.subList(0, src).joinToString("/")
            val owner = declaration.moduleDirs.filter { it.isEmpty() || above == it || above.startsWith("$it/") }.maxByOrNull { it.length }
            val names = owner?.let { declaration.sourceSetNames[it] }
            val below = directories.getOrNull(src + 1)
            names == null || below == null || below in names
        }
    }

    internal fun isBuildFile(name: String, directories: List<String>): Boolean =
        name.endsWith(".gradle") || name.endsWith(".gradle.kts") || name.endsWith(".versions.toml") ||
            name in BUILD_FILE_NAMES || "gradle" in directories || "buildSrc" in directories

    /**
     * What the files below the directory [dir] keep it as, each judged as [protection] judges a file
     * of the repository, since git does not say which of them changed; null when none keeps it. A
     * directory that cannot be read, or holds more than [MAX_HELD_FILES], is kept as a build file.
     */
    private fun heldProtection(dir: String, declaration: Declaration, default: Boolean, entry: String?): Protection? {
        val above = dir.split('/')
        var held: Protection? = null
        var files = 0
        runCatching {
            // From the directory a link names; a link below it is not followed, so none is a cycle.
            val top = File(declaration.rootDir, dir).toPath().toRealPath()
            Files.walkFileTree(top, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(directory: Path, attributes: BasicFileAttributes) =
                    if (directory.fileName?.toString() == ".git") FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    val name = file.fileName.toString()
                    val directories = above + top.relativize(file).map(Path::toString).dropLast(1)
                    if (++files > MAX_HELD_FILES || isBuildFile(name, directories) ||
                        declaration.maven && isMavenBuildFileName(name, directories)
                    ) {
                        held = Protection.BUILD_FILE
                        return FileVisitResult.TERMINATE
                    }
                    if (default && srcProtects(directories, declaration, entry)) held = Protection.SOURCE_SET
                    return FileVisitResult.CONTINUE
                }
            })
        }.onFailure { held = Protection.BUILD_FILE }
        return held
    }

    /** Under a directory below the root that holds its own settings file: another build. */
    private fun inNestedBuild(rootDir: File, directories: List<String>): Boolean =
        directories.indices.any { depth ->
            val dir = File(rootDir, directories.subList(0, depth + 1).joinToString("/"))
            SETTINGS_FILES.any { File(dir, it).isFile }
        }

    private fun isMavenBuildFile(name: String, directories: List<String>, declaration: Declaration): Boolean =
        isMavenBuildFileName(name, directories) ||
            directories.indices.any { depth ->
                val dir = directories.subList(0, depth + 1).joinToString("/")
                dir !in declaration.moduleDirs && File(declaration.rootDir, "$dir/pom.xml").isFile
            }

    private fun isMavenBuildFileName(name: String, directories: List<String>): Boolean =
        name in MAVEN_BUILD_FILE_NAMES || name.startsWith("pom.") || ".mvn" in directories

    // `pom.*` covers the polyglot POMs (`pom.yml`, `pom.kts`) an extension in `.mvn` enables.
    private val MAVEN_BUILD_FILE_NAMES = setOf("mvnw", "mvnw.cmd")

    private val BUILD_FILE_NAMES = setOf("gradle.properties", "gradlew", "gradlew.bat")

    private val SETTINGS_FILES = listOf("settings.gradle", "settings.gradle.kts")

    /** How many files a directory git lists as one path may hold before it is kept unread. */
    private const val MAX_HELD_FILES = 200_000

    private val DRIVE = Regex("^[A-Za-z]:")

    /**
     * One change-set list item: path and entry, with `%` and `,` escaped, since the list is
     * comma-separated and either can be in a path. A default entry is written `default:<entry>`.
     */
    fun encode(ignored: Ignored): String = escape(ignored.path) + "\t" + escape(ignored.label)

    /** [value] with `%` and `,` escaped, for a comma-separated change-set list. */
    fun escape(value: String) = value.replace("%", "%25").replace(",", "%2C")
}
