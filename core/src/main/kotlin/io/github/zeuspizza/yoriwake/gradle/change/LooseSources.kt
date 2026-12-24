package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.gradle.facts.pathOf
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * What `looseSourcesUnread` may leave out: a class source git tracks that lies in no source set, such
 * as a script in `.jbang/`. The build's facts are plain values a task action may hold; what needs git,
 * the scripts or the tree is asked by [judge], when the run decides. A Gradle build gives its projects
 * and their scripts, a Maven reactor its POMs.
 */
internal class LooseSources(
    /** Every source and resource directory of every project or module, absolute; one that is the root or above it leaves no path loose. */
    private val sourceDirs: List<File>,
    /** Each project's root-relative directory to its path, and each project's build script. Empty on Maven. */
    private val projects: Map<String, String> = emptyMap(),
    private val buildFiles: Map<String, String> = emptyMap(),
    /** The directories of the projects whose source directories the build does not report in full. */
    private val unreported: Set<String> = emptySet(),
    /** The root-relative directories of the builds this one includes; null when a settings file names one this cannot tell. */
    private val includedBuildDirs: List<String>? = emptyList(),
    /** Maven's files that may name a path: each POM of the reactor and of its parents below the root. Null on Gradle. */
    private val poms: List<File>? = null,
    /** The build's `notReadByTests`, which lets a path go without asking who read it. */
    private val notReadByTests: List<String> = emptyList(),
) : java.io.Serializable {

    /** [sourceDirs] as paths; null when one cannot be told. Kept between calls, not in a stored configuration. */
    @Transient
    private var roots: Set<Path>? = null

    private fun roots(): Set<Path>? = roots ?: under(sourceDirs.map(::pathOf))?.also { roots = it }

    /** Whether [path] may be a loose source as far as its name and the build's directories tell; git and the scripts are not asked. */
    fun mayMatch(rootDir: File, path: String): Boolean {
        if (!shaped(path) || NotRead.isIdeState(path) || NotRead.declared(notReadByTests)(path)) return false
        val file = pathOf(File(rootDir, path)) ?: return false
        return holder(path) !in unreported && roots()?.let { !it.hold(file) } == true
    }

    /** The project directory [path] lies in, the innermost one. */
    private fun holder(path: String): String? =
        projects.keys.filter { it.isEmpty() || path.startsWith("$it/") }.maxByOrNull { it.length }

    /**
     * Those of [candidates] that are loose sources of the build at [rootDir], each to what keeps it in
     * the change set, or null when nothing asked here does. [bases] is every commit the change set was
     * taken against, [mapDir] the task's map. None when git cannot say what it tracks.
     */
    fun judge(
        rootDir: File,
        bases: List<String>,
        candidates: Collection<String>,
        mapDir: File?,
        git: (List<String>) -> String? = { ChangeDetection.rawGit(rootDir, it) },
        read: (String) -> String? = BuildFileReach.reader(rootDir),
        letterCase: LetterCase = LetterCase.of(rootDir),
    ): Map<String, PathIgnore.Protection?> {
        val shaped = candidates.filter { mayMatch(rootDir, it) }
        if (shaped.isEmpty()) return emptyMap()
        val tree = ForcingPaths.TrackedTree.list(bases, git) ?: return emptyMap()
        val sources by lazy { under(sourceDirs.map(::real)) }
        val loose = shaped.filter { path ->
            val file = File(rootDir, path)
            // The directory as the file system has it: a source set may name it through a link or in another case.
            tree.tracksBelowRoot(path) && !Files.isSymbolicLink(file.toPath()) && !file.isDirectory &&
                real(file)?.let { at -> sources?.let { !it.hold(at) } } == true
        }
        if (loose.isEmpty()) return emptyMap()
        val naming = naming(rootDir, read)
        val listed by lazy { listedDirectories(mapDir)?.let(letterCase::fold) }
        val new = newSince(bases, loose, git)
        return loose.associateWith { path ->
            when {
                includedBuildDirs?.any { path.startsWith("$it/") } != false -> PathIgnore.Protection.BUILD_FILE
                naming(path) -> PathIgnore.Protection.NAMED_IN_BUILD
                // A listing answers otherwise once a file came or went, and no read can name one the recording did not hold.
                (path in new || !File(rootDir, path).exists()) && listed?.let { dirs -> directoriesAbove(path).any { letterCase.fold(it) in dirs } } != false ->
                    PathIgnore.Protection.READ_AT_CAPTURE
                else -> null
            }
        }
    }

    /** Those of [paths] some one of [bases] does not hold, or git cannot say it does. */
    private fun newSince(bases: List<String>, paths: List<String>, git: (List<String>) -> String?): Set<String> =
        bases.distinct().flatMapTo(HashSet()) { base ->
            paths.chunked(PATHS_A_CALL).flatMap { some ->
                some - git(listOf("ls-tree", "-z", "--name-only", base, "--") + some)?.split('\u0000').orEmpty().toSet()
            }
        }

    /** The root-relative directories the test JVMs of the map at [mapDir] listed, `.` the root; null when that is not known of every one. */
    private fun listedDirectories(mapDir: File?): Set<String>? {
        val map = runCatching { MapReader.read(mapDir ?: return null) }.getOrNull()?.takeIf { it.isUsable } ?: return null
        val listings = map.listings() ?: return null
        if (map.jvms().any { !listings.recorded(it) }) return null
        return listings.values(AgentContract.LISTING_DIRECTORY).takeUnless { AgentContract.FIRST_TOUCH_ANY in it }
    }

    private fun directoriesAbove(path: String) =
        generateSequence(path.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "").takeIf(String::isNotEmpty) }.filter(String::isNotEmpty) + "."

    /** Whether a script or POM of the build names a path; every path when they cannot all be read. */
    private fun naming(rootDir: File, read: (String) -> String?): (String) -> Boolean {
        val texts = if (poms == null) {
            BuildFileReach.everyScript(projects, buildFiles, read) { File(rootDir, it).isFile }
                ?.let { own -> logicScripts(rootDir, read)?.let(own::plus) }
        } else {
            poms.map { pom -> runCatching { pom.readText() }.getOrNull() ?: return { true } }
        } ?: return { true }
        // A listing of the root, or of a directory above a project, finds the file whatever it is called.
        if (texts.any(BuildFileReach::listsAbove)) return { true }
        val patterns = texts.flatMapTo(HashSet(), ::patternsIn).map { Regex(it, RegexOption.IGNORE_CASE) }
        val words = texts.flatMapTo(HashSet(), ::wordsIn)
        // Asked once a name: a repository can hold thousands of such files.
        val named = HashMap<String, Boolean>()
        return { path ->
            path.split('/').any { segment ->
                named.getOrPut(segment) {
                    segment.lowercase() in words || patterns.any { it.matches(segment) } ||
                        // Characters no word holds, such as a space: searched for as they are.
                        !WORD.matches(segment) && texts.any { it.contains(segment, ignoreCase = true) }
                }
            }
        }
    }

    /**
     * The scripts and properties `buildSrc` and the included builds are built by, one of which may give a
     * source set a directory outside its own build; null when one cannot be read. Not what lies under a
     * `src`, such as a precompiled convention plugin.
     */
    private fun logicScripts(rootDir: File, read: (String) -> String?): List<String>? =
        (includedBuildDirs.orEmpty() + "buildSrc").distinct().flatMap { build ->
            File(rootDir, build).walkTopDown().onEnter { it.name !in NO_SCRIPTS }
                .filter { it.isFile && (it.name.endsWith(".gradle") || it.name.endsWith(".gradle.kts") || it.name == "gradle.properties") }
                .map { it.relativeTo(rootDir).invariantSeparatorsPath }.toList()
        }.map { read(it) ?: return null }

    /** [file]'s path with every link and letter case as on disk, through the nearest directory there is; null when that cannot be read. */
    private fun real(file: File): Path? {
        val path = pathOf(file) ?: return null
        var above: Path? = path
        while (above != null && !Files.exists(above)) above = above.parent
        val there = above ?: return null
        return runCatching { there.toRealPath().resolve(there.relativize(path)).normalize() }.getOrNull()
    }

    companion object {
        /** [sources], asked only when one of [paths] is shaped as a loose source; null when none of them may be one. */
        fun forChange(rootDir: File, paths: Collection<String>, sources: () -> LooseSources?): LooseSources? =
            if (paths.none(::shaped)) null else sources()?.takeIf { paths.any { path -> it.mayMatch(rootDir, path) } }

        /** Few enough paths for any platform's command line. */
        private const val PATHS_A_CALL = 100

        private val NO_SCRIPTS = setOf("src", "build", ".gradle", ".git", "node_modules")

        /** Whether [path] is a class source under no `src` directory. A `.kts` file is a script, which another may apply. */
        fun shaped(path: String): Boolean =
            SOURCE_SUFFIXES.any(path::endsWith) && !path.startsWith("\"") && "src" !in path.split('/').dropLast(1)

        /** [paths] as a set, or null when one of them is unknown. */
        private fun under(paths: List<Path?>): Set<Path>? = if (null in paths) null else paths.filterNotNullTo(HashSet())

        private fun Set<Path>.hold(file: Path) = generateSequence(file) { it.parent }.any(::contains)

        /**
         * The names in [text] with a part left open, by `*`, `?` or a variable (`.jb*`, `tools-$kind`,
         * `$name.java`), each as a regular expression over one directory or file name. Left out are a
         * name that is one variable, and a pattern open to every file of a type: `**`, `*.java`, `.*`.
         */
        fun patternsIn(text: String): Set<String> =
            NAMES.findAll(VARIABLE.replace(text, "\u0001")).map { it.value }.filter { name ->
                val fixed = name.filterNot { it in "*?\u0001" }
                when {
                    fixed.none(Char::isLetterOrDigit) || fixed.length == name.length -> false
                    '\u0001' in name -> true
                    else -> !EVERY_OF_A_TYPE.matches(name)
                }
            }.mapTo(HashSet()) { name ->
                buildString {
                    name.forEach { c -> append(when (c) { '*', '\u0001' -> ".*"; '?' -> "."; else -> Regex.escape(c.toString()) }) }
                }
            }

        private val VARIABLE = Regex("""\$\{[^}]*\}|\$[A-Za-z_]\w*""")
        private val NAMES = Regex("""[^\s"'<>,;:()\[\]{}=/\\]+""")
        private val EVERY_OF_A_TYPE = Regex("""\*+\.\w+""")

        /**
         * What [text] names, in lower case, as a file system may ignore the case: each word of letters,
         * digits, `_`, `.` and `-` whole, and up to each of its dots. So `dev.jbang` does not name `.jbang`.
         */
        fun wordsIn(text: String): Set<String> = WORD.findAll(text).flatMapTo(HashSet()) { found ->
            val word = found.value.lowercase()
            word.indices.filter { word[it] == '.' }.map { word.substring(0, it) } + word
        }

        private val WORD = Regex("""[\w.-]+""")
    }
}
