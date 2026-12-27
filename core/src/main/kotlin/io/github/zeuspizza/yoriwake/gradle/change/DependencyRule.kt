package io.github.zeuspizza.yoriwake.gradle.change

import java.io.File
import java.util.jar.JarFile

/**
 * What `narrowDependencies` makes of a change set holding build files: a file that changes
 * dependency versions and nothing else ([CoordinateDiff]) is accepted instead of forcing, and the
 * resolved classpath, compared with the one the map recorded ([ClasspathRecord]), says which modules
 * moved. Each moved module then selects the tests that reached its jar; everything a bump can do that
 * no record bounds forces, each under its own [RefusalKind]:
 * - a module new to the classpath, a changed order, a bumped module that now shadows a later entry;
 * - a bumped coordinate on no compared classpath, or declared in a configuration it does not extend;
 * - a bumped module's jar named in the test JVM's arguments;
 * - a version key a plugin shares, a library alias build logic names, a version read as a value;
 * - a build script value read anywhere but a notation's version, read in bulk or by a computed name.
 *
 * Bytes an own class compiled against the new version holds (an inlined constant, a Kotlin `inline`
 * body) are the class-digest rule's, which refuses whenever it cannot compare.
 */
internal object DependencyRule {

    /** What the host knows about the test task that a bump is judged against. */
    class Context(
        /** git's answer by line, blank lines left out. */
        val git: ChangeDetection.Runner,
        /** git's whole answer, or null when it could not answer. */
        val raw: (List<String>) -> String?,
        /** The classpath the test JVM starts with, as [ClasspathRecord] records it; null when it cannot be told. */
        val current: () -> ClasspathRecord.Record?,
        /** The test JVM's arguments and system property values. */
        val jvmArguments: () -> List<String>,
        /**
         * Which libraries the test JVM may take from the module path ([ModulePath]); a host that
         * cannot tell throws, which counts as any. On the class path the JDK reads no descriptor.
         */
        val modulePath: () -> ModulePath.Libraries,
        /**
         * The configurations this task's classpaths are resolved from, with every one they extend;
         * null when they cannot be told, which forces a bump in a build script.
         */
        val configurations: () -> Set<String>?,
        /**
         * Whether a changed module script or POM is one this build reads: a module's own build script
         * or a reactor POM. One that only looks like it (a test's fixture, another build's) is data a
         * test may read, and stays a path coverage cannot see.
         */
        val ownBuildFile: (String) -> Boolean,
        /** On Maven, the reactor's POMs, which are the only build files a bump may change; see [Maven]. */
        val maven: Maven? = null,
        /**
         * On Maven, the tested module's POM and its parents: the only module build files judged by
         * their effect, as the record holds the tested module's own plugin executions only, not what
         * a sibling's write. Null, as on Gradle, judges every one [ownBuildFile] confirms: whichever
         * script configures the test task, its effect is in the same record.
         */
        val effectBuildFiles: Set<String>? = null,
        /**
         * On Gradle, whether a changed path is the `gradle.properties` of a module of this build other
         * than the root: Gradle reads it as that module's properties, so its edit is judged by its
         * effect as the module's script is. The text rule never reads it.
         */
        val moduleProperties: (String) -> Boolean = { false },
        /**
         * The build directories of the build's modules: only a jar under one is a module's output, renamed
         * by a version bump ([Verdict.Accepted.renamed]). Any other jar beneath the root, such as one a
         * `files(...)` dependency names, has its classes compared by nothing, so it is never paired.
         */
        val buildDirs: Collection<File> = emptyList(),
        /** Whether `narrowDependencies` is set: only then is a bump judged by its text, see [decide]. */
        val narrowDependencies: Boolean = true,
        /**
         * How what the test task runs its tests with compares with the map's record; null when this
         * host cannot tell, which leaves a build file to the text rule or forcing.
         */
        val effect: (() -> Effect)? = null,
    )

    /** What a build file's edit did to the test task, apart from its classpath and class bytes. */
    sealed interface Effect {
        data object Same : Effect

        /** [component] is what differs, named on the console, its value never shown. */
        data class Differs(val kind: RefusalKind, val component: String) : Effect

        data class Unrecorded(val reason: String) : Effect

        /** As far as could be compared nothing differs, and a value could not be: forces whatever the settings. */
        data class Uncomparable(val reason: String) : Effect
    }

    /**
     * [Effect] from the test task's actions and its inputs: [untrustedAction] names an action no
     * record can show, which differs first; then a differing dependency output or another input.
     */
    fun effectOf(untrustedAction: String?, inputs: io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.Verdict): Effect {
        if (untrustedAction != null) return Effect.Differs(RefusalKind.BUILD_EDIT_TASK_ACTIONS, untrustedAction)
        return when (inputs) {
            io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.Verdict.Matches -> Effect.Same
            is io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.Verdict.Unrecorded -> Effect.Unrecorded(inputs.reason)
            is io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.Verdict.Uncomparable -> Effect.Uncomparable(inputs.reason)
            is io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.Verdict.Changed -> Effect.Differs(
                if (inputs.component.startsWith(io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.DEPENDENCY_OUTPUT)) {
                    RefusalKind.BUILD_EDIT_DEPENDENCY_OUTPUTS
                } else {
                    RefusalKind.BUILD_EDIT_INPUTS_CHANGED
                },
                inputs.component,
            )
        }
    }

    /** What a Maven build tells about its POMs, for the rules on a bumped property. */
    class Maven(
        /** Every POM of the reactor, relative to the root. */
        val poms: () -> List<String>,
        /** Whether any module's parent POM lies outside the checkout, where it may read or declare any property. */
        val outsideParent: () -> Boolean,
    )

    class Inputs(
        val rootDir: File,
        /** The run's changed paths, relative to [rootDir]. */
        val paths: List<String>,
        /** The base the change set was taken against. */
        val against: String,
        val mapDir: File,
        val context: Context,
        /**
         * The changed paths that stay paths coverage cannot see once the rest of the change set's
         * rules ran: only those are judged by their effect. A sibling's script the classpath scope
         * drops is no change already, and the text rule reads only these too. Null judges every changed
         * build file. Asked only when a changed path is a build file either rule reads: working it out
         * reads the change set again.
         */
        unmappable: () -> Set<String>? = { null },
    ) {
        val git get() = context.git

        /** [unmappable]'s answer, worked out once for both rules. */
        val unmappable: Set<String>? by lazy(unmappable)
    }

    sealed interface Verdict {
        /** No changed path is a build file this rule reads. */
        data object NotApplicable : Verdict

        /** A changed build file is not a version bump: it stays a path coverage cannot see. */
        data class Unaccepted(val path: String, val why: String) : Verdict

        data class Forced(val kind: RefusalKind, val reason: String) : Verdict

        data class Accepted(
            /** The build files accepted, which leave the change set. */
            val paths: List<String>,
            /** The identities of the modules that moved or are gone. */
            val modules: List<String>,
            /** The directories whose entry names a moved module changed. */
            val directories: List<String>,
            /** The classpath-files rows that belong to a moved module's jar, old or new. */
            val discount: (String) -> Boolean,
            /** Whether the edit was judged by its effect on the test task rather than by its text. */
            val byEffect: Boolean = false,
            /**
             * Files beneath the root a test read that git does not track and no classpath entry holds,
             * as a build writes them: an accepted edit may have changed them, so their readers run.
             */
            val builtReads: List<String> = emptyList(),
            /**
             * Each built jar a version bump renamed, by its path now to its recorded path
             * ([ClasspathFiles.renamedJars]): only an edit judged by its effect pairs them, and its
             * entries are then compared by their path inside it.
             */
            val renamed: Map<String, String> = emptyMap(),
        ) : Verdict
    }

    /**
     * The edit by its [Context.effect] when the host can tell it, and otherwise, with
     * `narrowDependencies`, by its text; without either, a changed build file stays a path coverage
     * cannot see. A build file the effect rule does not judge (a Maven sibling's POM) is one it cannot
     * tell, so the flag judges it by its text. When the effect rule also judges the module's own POM
     * in the same change, its verdict is the one returned, and the sibling's POM stays in the change
     * set and forces ([Verdict.Accepted.paths] leaves it out of the accepted ones).
     */
    fun decide(inputs: Inputs): Verdict {
        inputs.context.effect?.let { effect -> byEffect(inputs, effect)?.let { return it } }
        if (!inputs.context.narrowDependencies) return Verdict.NotApplicable
        return byText(inputs)
    }

    /**
     * Whether [path] is a build file an edit to which is judged by its effect: a module's own build
     * script or `gradle.properties`, the root's settings script, `gradle.properties` and version
     * catalog, or a reactor POM.
     * The wrapper, `buildSrc`, an included build and `.mvn` keep forcing: their code runs in the
     * build itself, where no record of the test task sees it.
     */
    private fun judgedByEffect(path: String, context: Context): Boolean {
        val module = runCatching { context.ownBuildFile(path) }.getOrDefault(false) && context.effectBuildFiles?.contains(path) != false
        if (context.maven != null) return module
        return path in ROOT_BUILD_FILES || ROOT_CATALOG.matches(path) || module ||
            runCatching { context.moduleProperties(path) }.getOrDefault(false)
    }

    private val ROOT_BUILD_FILES = setOf("settings.gradle", "settings.gradle.kts", "gradle.properties")
    private val ROOT_CATALOG = Regex("""gradle/[^/]+\.versions\.toml""")

    /**
     * Accepts the changed build files [judgedByEffect] names when the test task runs its tests with
     * what the map recorded; the classpath record then says which modules moved, as for a bump. Null
     * hands an unrecorded effect, or a change set with no build file it judges, to the text rule when
     * `narrowDependencies` is set.
     */
    private fun byEffect(inputs: Inputs, effect: () -> Effect): Verdict? {
        val buildFiles = inputs.paths.filter { judgedByEffect(it, inputs.context) }
        if (buildFiles.isEmpty()) return null
        val unmappable = inputs.unmappable
        val candidates = buildFiles.filter { unmappable?.contains(it) != false }
        if (candidates.isEmpty()) return Verdict.NotApplicable
        val named = candidates.joinToString()
        when (val judged = runCatching(effect).getOrElse { Effect.Unrecorded("what the test task runs its tests with could not be read ($it)") }) {
            is Effect.Unrecorded -> return if (inputs.context.narrowDependencies) null else Verdict.Forced(
                RefusalKind.BUILD_EDIT_INPUTS_UNRECORDED, "$named changed, and ${judged.reason}",
            )
            is Effect.Uncomparable -> return Verdict.Forced(
                RefusalKind.BUILD_EDIT_INPUTS_UNRECORDED, "$named changed, and ${judged.reason}",
            )
            is Effect.Differs -> return Verdict.Forced(
                judged.kind,
                when (judged.kind) {
                    RefusalKind.BUILD_EDIT_TASK_ACTIONS ->
                        "$named changed, and the test task or a task it depends on runs an action of the build's or a plugin's (${judged.component}), whose code no record shows"
                    RefusalKind.BUILD_EDIT_DEPENDENCY_OUTPUTS ->
                        "$named changed, and what a task the test task depends on wrote off its classpath differs from the map's record (${judged.component})"
                    else -> "$named changed, and what the test task runs its tests with differs from the map's record (${judged.component})"
                },
            )
            Effect.Same -> Unit
        }
        val recorded = ClasspathRecord.readMap(inputs.mapDir)
            ?: return Verdict.Forced(
                RefusalKind.CLASSPATH_UNRECORDED,
                "$named leave the test task's inputs as recorded, but the map records no resolved classpath to compare against; " +
                    "a map recorded before it did looks like this, and the next capture records one",
            )
        val current = runCatching { inputs.context.current() }.getOrNull()
            ?: return Verdict.Forced(
                RefusalKind.CLASSPATH_UNRECORDED,
                "$named leave the test task's inputs as recorded, but this task's resolved classpath could not be read",
            )
        val compared = compare(inputs, candidates, recorded, current, pairRenamed = true)
        val accepted = compared as? Verdict.Accepted ?: return compared
        val reads = builtReads(inputs)
            ?: return Verdict.Forced(
                RefusalKind.BUILD_EDIT_INPUTS_UNRECORDED,
                "$named leave the test task's inputs as recorded, but the map does not record which files every test JVM read, " +
                    "so a file the build writes for a test to read cannot be ruled out",
            )
        return accepted.copy(byEffect = true, builtReads = reads)
    }

    /**
     * The files beneath the root a test read at capture that git did not track and no classpath
     * entry held, whose content differs now, sorted; null when some test JVM's reads were not
     * recorded or the capture could not tell which files those were.
     */
    private fun builtReads(inputs: Inputs): List<String>? {
        if (!PathIgnore.recordsEveryJvm(inputs.mapDir)) return null
        val recorded = io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.builtReads(inputs.mapDir, inputs.rootDir) ?: return null
        return recorded.filterValues { it }.keys.sorted()
    }

    private fun byText(inputs: Inputs): Verdict {
        val maven = inputs.context.maven != null
        val listed = if (maven) emptyList() else includedBuilds(inputs.git)
        // Unlisted, every build script counts as this build's: an included build's then stays a
        // candidate, and is refused below rather than dropped.
        val includedBuilds = listed.orEmpty()
        val shaped = inputs.paths.filter { path ->
            when (CoordinateDiff.shapeOf(path, includedBuilds, maven)) {
                null -> false
                CoordinateDiff.Shape.CATALOG -> true
                else -> runCatching { inputs.context.ownBuildFile(path) }.getOrDefault(false)
            }
        }
        // A build file the other rules drop is no change, which neither a refusal nor an unrecorded
        // classpath may undo.
        val candidates = if (shaped.isEmpty()) shaped else inputs.unmappable?.let { kept -> shaped.filter(kept::contains) } ?: shaped
        if (candidates.isEmpty()) return Verdict.NotApplicable
        if (listed == null) return Verdict.Unaccepted(candidates.first(), LS_FILES_FAILED)
        val bumps = mutableListOf<CoordinateDiff.Bump>()
        val catalogs = mutableMapOf<String, String>()
        for (path in candidates) {
            val shape = CoordinateDiff.shapeOf(path, includedBuilds, maven)!!
            val new = runCatching { File(inputs.rootDir, path).readText() }.getOrNull()
                ?: return Verdict.Unaccepted(path, "the file is gone")
            // `./`: the path is relative to the root project, which git runs in, not to the repository.
            val old = inputs.context.raw(listOf("show", "${inputs.against}:./$path"))
                ?: return Verdict.Unaccepted(path, "the file is new")
            val diff = inputs.git.run(
                listOf("diff", "-U0", "--no-color", "--no-ext-diff", "--no-textconv", "--text", "--no-renames", inputs.against, "--", path)
            ) ?: return Verdict.Unaccepted(path, "git gave no diff of it")
            when (val verdict = CoordinateDiff.classify(path, shape, diff, old, new)) {
                is CoordinateDiff.Verdict.Refused -> return Verdict.Unaccepted(path, "${verdict.why}: `${verdict.hunk.trim()}`")
                is CoordinateDiff.Verdict.Accepted -> bumps += verdict.bumps
            }
            if (shape == CoordinateDiff.Shape.CATALOG) catalogs[path] = new
        }
        val propertyReaders = mutableMapOf<String, List<String>>()
        val valueReaders = mutableMapOf<String, List<Pair<String, String>>>()
        if (inputs.context.maven != null) {
            pomReads(inputs, inputs.context.maven, bumps, propertyReaders)?.let { return it }
        } else {
            buildLogicReads(inputs, bumps, catalogs, includedBuilds)?.let { return it }
            valueReads(inputs, bumps, includedBuilds, valueReaders)?.let { return it }
        }

        val recorded = ClasspathRecord.readMap(inputs.mapDir)
            ?: return Verdict.Forced(
                RefusalKind.CLASSPATH_UNRECORDED,
                "${candidates.joinToString()} change dependency versions only, but the map records no resolved " +
                    "classpath to compare against; a map recorded before it did looks like this, and the next capture records one",
            )
        val current = runCatching { inputs.context.current() }.getOrNull()
            ?: return Verdict.Forced(
                RefusalKind.CLASSPATH_UNRECORDED,
                "${candidates.joinToString()} change dependency versions only, but this task's resolved classpath could not be read",
            )
        located(inputs, bumps, catalogs, propertyReaders, valueReaders, recorded, current)?.let { return it }
        return compare(inputs, candidates, recorded, current)
    }

    /** Directories of builds this one includes: each holds a settings file of its own. Null when git fails. */
    private fun includedBuilds(git: ChangeDetection.Runner): List<String>? =
        git.run(listOf("ls-files", "--cached", "--others", "--exclude-standard", "--", "*settings.gradle", "*settings.gradle.kts"))
            ?.map { it.substringBeforeLast('/', "") }?.filter(String::isNotEmpty)?.distinct()

    /**
     * The refusals for a version the build reads where no classpath shows it: a version key a
     * `[plugins]` entry shares, a library alias named in build logic, a settings file or a
     * `buildscript` block, or a version key read as a value anywhere a build is configured. A text
     * search, so a name that only looks alike forces too.
     */
    private fun buildLogicReads(
        inputs: Inputs,
        bumps: List<CoordinateDiff.Bump>,
        catalogs: Map<String, String>,
        includedBuilds: List<String>,
    ): Verdict? {
        val keys = bumps.mapNotNull { it.versionKey }.distinct()
        val aliases = (bumps.mapNotNull { it.alias } + keys.flatMap { key -> catalogs.values.flatMap { librariesUsing(it, key).keys } }).distinct()
        if (keys.isEmpty() && aliases.isEmpty()) return null
        fun unaccepted(why: String) = Verdict.Unaccepted(bumps.first { it.shape == CoordinateDiff.Shape.CATALOG }.path, why)
        for ((path, text) in catalogs) {
            for (key in keys) {
                if (pluginsUsing(text, key)) {
                    return unaccepted("the version key `$key` is also used outside a plain `[libraries]` entry in $path, as a plugin's version is")
                }
            }
        }
        val sources = inputs.git.run(
            listOf(
                "ls-files", "--cached", "--others", "--exclude-standard", "--",
                "*.gradle", "*.gradle.kts", "buildSrc/*", "build-logic/*",
            ) + includedBuilds.map { "$it/*" }
        )?.filter { path -> SOURCE_SUFFIXES.any(path::endsWith) }?.distinct() ?: return unaccepted(LS_FILES_FAILED)
        for (path in sources) {
            val text = runCatching { File(inputs.rootDir, path).readText() }.getOrNull() ?: continue
            for (key in keys) {
                val dotted = Regex.escape(key.replace('-', '.').replace('_', '.'))
                if (Regex("""versions\.$dotted(?![A-Za-z0-9_])""").containsMatchIn(text) ||
                    Regex("""findVersion\(\s*["']${Regex.escape(key)}["']""").containsMatchIn(text)
                ) {
                    return unaccepted("$path reads the version `$key` as a value, which reaches a test through no classpath")
                }
            }
            val buildLogic = path.substringAfterLast('/').startsWith("settings.gradle") ||
                path.startsWith("buildSrc/") || path.startsWith("build-logic/") ||
                includedBuilds.any { path.startsWith("$it/") } || !path.substringAfterLast('/').startsWith("build.gradle")
            for (alias in aliases) {
                val accessor = Regex("""\.${Regex.escape(alias.replace('-', '.').replace('_', '.'))}(?![A-Za-z0-9_])""")
                val named = if (buildLogic) accessor.containsMatchIn(text) else inBuildscript(text, accessor)
                if (named) return unaccepted("$path names the library `$alias` where the build itself is configured")
            }
        }
        return null
    }

    /**
     * On Maven, a bumped property is accepted only when every `${'$'}{key}` that reads
     * it, across the reactor's POMs, is the `<version>` of a dependency of their own `<dependencies>`
     * or `<dependencyManagement>`, at least one does, no parent POM lies outside the checkout and no
     * POM imports a BOM: both may read or declare any property, unseen. [readers] gets each bumped
     * property's readers by `group:name`.
     */
    private fun pomReads(inputs: Inputs, maven: Maven, bumps: List<CoordinateDiff.Bump>, readers: MutableMap<String, List<String>>): Verdict? {
        val keys = bumps.mapNotNull { it.versionKey }.distinct()
        if (keys.isEmpty()) return null
        val path = bumps.first { it.versionKey != null }.path
        if (runCatching { maven.outsideParent() }.getOrDefault(true)) {
            return Verdict.Unaccepted(path, "a parent POM outside the checkout may read or declare the property `${keys.first()}`")
        }
        val poms = runCatching { maven.poms() }.getOrNull() ?: return Verdict.Unaccepted(path, "the reactor's POMs could not be listed")
        val texts = poms.associateWith { runCatching { File(inputs.rootDir, it).readText() }.getOrNull() ?: return Verdict.Unaccepted(it, "it could not be read") }
        texts.entries.firstOrNull { Regex("""<scope>\s*import\s*</scope>""").containsMatchIn(it.value) }?.let { (pom, _) ->
            return Verdict.Unaccepted(path, "$pom imports a BOM, which may read or declare the property `${keys.first()}`")
        }
        for (key in keys) {
            val found = mutableListOf<String>()
            val reference = "${'$'}{$key}"
            for ((pom, text) in texts) {
                val lines = text.lines()
                val elements = CoordinateDiff.pomElements(lines)
                for ((index, line) in lines.withIndex()) {
                    if (reference !in line) continue
                    val dependency = elements[index] in CoordinateDiff.DEPENDENCY_PATHS &&
                        Regex("""^\s*<version>\s*${Regex.escape(reference)}\s*</version>\s*$""").matches(line)
                    if (!dependency) return Verdict.Unaccepted(path, "$pom reads the property `$key` outside a dependency's version: `${line.trim()}`")
                    found += CoordinateDiff.pomCoordinate(lines, index) ?: return Verdict.Unaccepted(path, "$pom reads `$key` in a dependency it names no literal coordinate for")
                }
            }
            if (found.isEmpty()) return Verdict.Unaccepted(path, "no POM of the checkout reads the property `$key`, so whatever reads it lies outside")
            readers[key] = found
        }
        return null
    }

    /** A failed listing is no evidence that nothing reads the version: the bump is refused. */
    private const val LS_FILES_FAILED = "git could not list the build's scripts"

    private val SOURCE_SUFFIXES = listOf(".gradle", ".gradle.kts", ".kt", ".kts", ".java", ".groovy")

    /**
     * A build script value whose version changed is accepted only when every place the build names
     * it is the version of a dependency notation [CoordinateDiff] reads: then the resolved classpath
     * shows all the change did. [readers] gets each value's notations, by `group:name` and
     * configuration. A value named anywhere else (a system property, a tool's version, `buildSrc`, a
     * plugin's classpath), named nowhere, or reachable unnamed (the build's properties read in bulk,
     * a lookup by a computed name) stays a path coverage cannot see. A text search, so a name that
     * only looks alike refuses too.
     */
    private fun valueReads(
        inputs: Inputs,
        bumps: List<CoordinateDiff.Bump>,
        includedBuilds: List<String>,
        readers: MutableMap<String, List<Pair<String, String>>>,
    ): Verdict? {
        val values = bumps.filter { it.valueName != null }
        if (values.isEmpty()) return null
        val first = values.first()
        fun unaccepted(why: String) = Verdict.Unaccepted(first.path, why)
        val sources = inputs.git.run(
            listOf(
                "ls-files", "--cached", "--others", "--exclude-standard", "--",
                "*.gradle", "*.gradle.kts", "buildSrc/*", "build-logic/*", "gradle.properties", "*/gradle.properties",
            ) + includedBuilds.map { "$it/*" }
        )?.filter { path -> path.substringAfterLast('/') == "gradle.properties" || SOURCE_SUFFIXES.any(path::endsWith) }?.distinct()
            ?: return unaccepted(LS_FILES_FAILED)
        val texts = sources.mapNotNull { path -> runCatching { File(inputs.rootDir, path).readText() }.getOrNull()?.let { path to it } }
        val scanned = texts.associate { (path, text) -> path to if (path.endsWith("gradle.properties")) null else scan(text) }
        for ((path, scan) in scanned) {
            scan ?: continue
            BULK_READ.find(scan.masked)?.let {
                return unaccepted("$path reads the build's properties in bulk (`${it.value.trim()}`), which hands over the value `${first.valueName}` unnamed")
            }
            DYNAMIC_LOOKUPS.firstNotNullOfOrNull { it.find(scan.masked) }?.let {
                return unaccepted("$path looks a property up by a name it computes (`${lineAt(texts.first { t -> t.first == path }.second, it.range.first).trim()}`), which may be the value `${first.valueName}`")
            }
        }
        for (name in values.map { it.valueName!! }.distinct()) {
            val word = Regex("(?<![A-Za-z0-9_])${Regex.escape(name)}(?![A-Za-z0-9_])")
            val notation = notationOf(name)
            val found = mutableListOf<Pair<String, String>>()
            for ((path, text) in texts) {
                val scan = scanned.getValue(path)
                if (scan == null) {
                    if (word.containsMatchIn(text)) return unaccepted("$path names the value `$name`, which is no dependency notation's version")
                    continue
                }
                val script = path.endsWith(".gradle") || path.endsWith(".gradle.kts")
                val buildLogic = path.substringAfterLast('/').startsWith("settings.gradle") ||
                    path.startsWith("buildSrc/") || path.startsWith("build-logic/") || path.contains("/buildSrc/") ||
                    includedBuilds.any { path.startsWith("$it/") }
                val lineStarts = listOf(0) + text.indices.filter { text[it] == '\n' }.map { it + 1 }
                val lineOf = { offset: Int -> lineStarts.binarySearch(offset).let { if (it >= 0) it else -it - 2 } }
                val blocks by lazy { CoordinateDiff.blocks(scan.masked.lines()) }
                val occurrences = word.findAll(scan.masked).map { it.range.first } +
                    scan.strings.filter { it.plain && it.content(text) == name }.map { it.start }
                for (offset in occurrences) {
                    val line = lineOf(offset)
                    if (values.any { it.valueName == name && it.path == path && it.line == line }) continue
                    // The outermost string around the occurrence: a notation names the value in its version.
                    val outer = scan.strings.filter { it.start < offset && offset < it.end }.minByOrNull { it.start }
                    val reader = outer?.takeIf { script && !buildLogic && it.quote == "\"" }?.let { string ->
                        val parts = notation.matchEntire(string.content(text)) ?: return@let null
                        if (lineOf(string.end - 1) != line || blocks.getOrNull(line) !in CoordinateDiff.NOTATION_BLOCKS) return@let null
                        val start = lineStarts[line]
                        val end = lineStarts.getOrNull(line + 1)?.minus(1) ?: text.length
                        val prefix = scan.masked.substring(start, string.start)
                        val suffix = scan.masked.substring(string.end, end)
                        val configuration = NOTATION_PREFIX.matchEntire(prefix)?.groupValues?.get(1) ?: return@let null
                        if (!NOTATION_SUFFIX.matches(suffix) || prefix.count { it == '(' } != suffix.count { it == ')' }) return@let null
                        "${parts.groupValues[1]}:${parts.groupValues[2]}" to configuration
                    } ?: return unaccepted("$path names the value `$name` outside a dependency notation's version: `${lineAt(text, offset).trim()}`")
                    found += reader
                }
            }
            if (found.isEmpty()) return unaccepted("no build script of the checkout reads the value `$name`, so whatever reads it lies outside")
            readers[name] = found.distinct()
        }
        return null
    }

    /**
     * A dependency notation's whole string whose version reads [name]: `g:a:${'$'}name`,
     * `g:a:${'$'}{rootProject.ext.name}`, or an accessor naming it in full (`extra["name"]`,
     * `property("name")`).
     */
    private fun notationOf(name: String): Regex {
        val n = Regex.escape(name)
        val qualifier = "(?:[A-Za-z_][A-Za-z0-9_]*\\.)*"
        val literal = "[\"']$n[\"']"
        val expression = "$qualifier(?:$n|(?:ext|extra)\\[\\s*$literal\\s*]|(?:ext|extra)\\.get\\(\\s*$literal\\s*\\)|(?:property|findProperty)\\(\\s*$literal\\s*\\))"
        return Regex("^([^:\"'$\\s]+):([^:\"'$\\s]+):(?:\\$\\{\\s*$expression\\s*}|\\$$qualifier$n)$")
    }

    /** What precedes a notation on its line, comments blanked: its configuration, maybe a platform wrapper. */
    private val NOTATION_PREFIX = Regex("""^\s*([A-Za-z_][A-Za-z0-9_]*)\s*(?:\(\s*)?(?:(?:platform|enforcedPlatform)\s*\(\s*)?$""")
    private val NOTATION_SUFFIX = Regex("""^\s*\)?\s*\)?\s*;?\s*$""")

    /** A read of every property at once: `project.properties` holds every `ext` value too. */
    private val BULK_READ = Regex("""(?<![A-Za-z0-9_])(?:properties|getProperties|gradlePropertiesPrefixedBy)(?![A-Za-z0-9_])""")

    /** A property looked up by anything but a whole literal name; string contents are blanked to [BLANK]. */
    private val DYNAMIC_LOOKUPS = listOf(
        Regex("""(?<![A-Za-z0-9_])(?<!objects\.)(?:property|findProperty|getProperty|hasProperty|gradleProperty)\s*+(?:\(\s*+)?+(?!$WHOLE_NAME)"""),
        Regex("""(?<![A-Za-z0-9_])(?:ext|extra|extraProperties|project|rootProject)\s*+\[\s*+(?!["']\u0001*+["']\s*+])"""),
        Regex("""(?<![A-Za-z0-9_])(?:ext|extra|extraProperties)\s*+\.\s*+(?:get|set|has)\s*+\(\s*+(?!$WHOLE_NAME)"""),
        // Groovy's dynamic member access by an interpolated name: `project."${'$'}{lib}Version"`.
        Regex("""\.\s*+"\u0001*+\$"""),
    )

    private const val BLANK = '\u0001'

    /** A whole literal name and nothing joined to it: the argument ends right after the string. */
    private const val WHOLE_NAME = """["']\u0001*+["'][ \t]*+(?:[),;}\n]|$)"""

    private fun lineAt(text: String, offset: Int): String =
        text.substring(text.lastIndexOf('\n', offset - 1) + 1, text.indexOf('\n', offset).let { if (it < 0) text.length else it })

    /** A string literal of a script, from its opening quote to past its closing one. */
    private class StringLiteral(val start: Int, val end: Int, val quote: String, val plain: Boolean) {
        fun content(text: String) = text.substring(start + quote.length, maxOf(start + quote.length, end - quote.length))
    }

    /** A script with comments blanked and string contents set to [BLANK], interpolations kept, and its strings. */
    private class Scan(val masked: String, val strings: List<StringLiteral>)

    /**
     * Reads a Kotlin, Groovy or Java source as code, comments and strings, an interpolation
     * (`${'$'}name`, `${'$'}{...}`) of a double-quoted string read as code.
     */
    private fun scan(text: String): Scan {
        val out = StringBuilder(text)
        val strings = mutableListOf<StringLiteral>()
        fun blank(from: Int, to: Int, with: Char) {
            for (k in from until minOf(to, text.length)) if (text[k] != '\n') out.setCharAt(k, with)
        }
        lateinit var code: (Int, Boolean) -> Int
        fun string(start: Int): Int {
            val quote = when {
                text.startsWith("\"\"\"", start) -> "\"\"\""
                text.startsWith("'''", start) -> "'''"
                else -> text[start].toString()
            }
            val interpolating = quote[0] == '"'
            var plain = true
            var i = start + quote.length
            while (i < text.length) {
                if (text.startsWith(quote, i)) { i += quote.length; break }
                val c = text[i]
                if (quote.length == 1 && c == '\n') break
                when {
                    c == '\\' && quote.length == 1 -> { blank(i, i + 2, BLANK); i += 2 }
                    interpolating && c == '$' && text.getOrNull(i + 1) == '{' -> {
                        plain = false
                        i = code(i + 2, true) + 1
                    }
                    interpolating && c == '$' && text.getOrNull(i + 1)?.let { it.isLetter() || it == '_' } == true -> {
                        plain = false
                        i++
                        while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_' ||
                                (text[i] == '.' && text.getOrNull(i + 1)?.let { it.isLetter() || it == '_' } == true))
                        ) i++
                    }
                    else -> { blank(i, i + 1, BLANK); i++ }
                }
            }
            strings += StringLiteral(start, minOf(i, text.length), quote, plain)
            return i
        }
        code = { from, nested ->
            var i = from
            var depth = 0
            var result = text.length
            while (i < text.length) {
                val c = text[i]
                when {
                    text.startsWith("//", i) -> {
                        val end = text.indexOf('\n', i).let { if (it < 0) text.length else it }
                        blank(i, end, ' '); i = end
                    }
                    text.startsWith("/*", i) -> {
                        val end = text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }
                        blank(i, end, ' '); i = end
                    }
                    c == '"' || c == '\'' -> i = string(i)
                    c == '{' -> { depth++; i++ }
                    c == '}' -> {
                        if (nested && depth == 0) { result = i; break }
                        depth--; i++
                    }
                    else -> i++
                }
            }
            result
        }
        code(0, false)
        return Scan(out.toString(), strings)
    }

    /** Whether [accessor] occurs inside a `buildscript {}` block of [text]. */
    private fun inBuildscript(text: String, accessor: Regex): Boolean {
        var at = 0
        while (true) {
            val start = Regex("""\bbuildscript\s*\{""").find(text, at) ?: return false
            var depth = 0
            var end = start.range.last
            while (end < text.length) {
                when (text[end]) {
                    '{' -> depth++
                    '}' -> if (--depth == 0) break
                }
                end++
            }
            if (accessor.containsMatchIn(text.substring(start.range.first, minOf(end + 1, text.length)))) return true
            at = end + 1
        }
    }

    private fun section(text: String, name: String): List<String> {
        val lines = text.lines()
        return lines.zip(CoordinateDiff.sections(lines)).filter { it.second == name }.map { it.first }
    }

    private fun refersTo(line: String, key: String) =
        Regex("""version\.ref\s*=\s*"${Regex.escape(key)}"""").containsMatchIn(line) ||
            Regex("""version\s*=\s*\{\s*ref\s*=\s*"${Regex.escape(key)}"""").containsMatchIn(line)

    /**
     * Whether [key] is named anywhere in [catalog] but a `[versions]` line and a `[libraries]` entry
     * of the one inline form [librariesUsing] reads: by a plugin, a table-form entry
     * (`[libraries.x]`), a single-quoted reference. Any of them reads the version where no classpath
     * shows it, or where this rule cannot tell which library it is.
     */
    private fun pluginsUsing(catalog: String, key: String): Boolean {
        val quoted = Regex("""["']${Regex.escape(key)}["']""")
        val lines = catalog.lines()
        for ((line, section) in lines.zip(CoordinateDiff.sections(lines))) {
            if (section == "versions" || !quoted.containsMatchIn(line)) continue
            if (section == "libraries" && refersTo(line, key)) continue
            return true
        }
        return false
    }

    /** Alias to `group:name` of each `[libraries]` entry whose version is [key]. */
    private fun librariesUsing(catalog: String, key: String): Map<String, String?> =
        section(catalog, "libraries").filter { refersTo(it, key) }.associate { line ->
            val alias = line.substringBefore('=').trim()
            val module = Regex("""module\s*=\s*"([^"]+)"""").find(line)?.groupValues?.get(1)
            val group = Regex("""group\s*=\s*"([^"]+)"""").find(line)?.groupValues?.get(1)
            val name = Regex("""name\s*=\s*"([^"]+)"""").find(line)?.groupValues?.get(1)
            alias to (module ?: if (group != null && name != null) "$group:$name" else null)
        }

    /**
     * Every bumped coordinate is a module of this task's classpath, before or now, and every
     * notation is declared in a configuration it extends. A bump in an agent's or a generator's
     * configuration moves no compared classpath, so it would select nothing.
     */
    private fun located(
        inputs: Inputs,
        bumps: List<CoordinateDiff.Bump>,
        catalogs: Map<String, String>,
        /** On Maven, each bumped property's readers, by `group:name`. */
        propertyReaders: Map<String, List<String>>,
        /** Each bumped build script value's notations, by `group:name` and configuration. */
        valueReaders: Map<String, List<Pair<String, String>>>,
        recorded: ClasspathRecord.Record,
        current: ClasspathRecord.Record,
    ): Verdict? {
        val onClasspath = (recorded.modules + current.modules).mapTo(HashSet()) { coordinateOf(it.identity) }
        for (bump in bumps) {
            val declared: List<Pair<String, String?>> = when {
                bump.coordinate == "?" -> return unlocated("a dependency bumped in ${bump.path} names no literal `groupId` and `artifactId`")
                bump.coordinate != null -> listOf(bump.coordinate to bump.configuration)
                bump.valueName != null -> valueReaders[bump.valueName].orEmpty()
                bump.versionKey != null && bump.shape == CoordinateDiff.Shape.POM -> propertyReaders[bump.versionKey].orEmpty().map { it to null }
                bump.versionKey != null -> catalogs.values.flatMap { librariesUsing(it, bump.versionKey).values }
                    .map { (it ?: return unlocated("the version `${bump.versionKey}` is used by a library whose coordinate cannot be read")) to null }
                else -> emptyList()
            }
            for ((coordinate, configuration) in declared) {
                if (coordinate !in onClasspath) {
                    return unlocated("`$coordinate`, bumped in ${bump.path}, is on none of this task's classpaths")
                }
                configuration ?: continue
                val configurations = runCatching { inputs.context.configurations() }.getOrNull()
                if (configurations == null || configuration !in configurations) {
                    return unlocated("`$coordinate`, bumped in ${bump.path}, is declared in `$configuration`, which this task's classpath does not extend")
                }
            }
        }
        return null
    }

    private fun unlocated(why: String) = Verdict.Forced(RefusalKind.DEPENDENCY_UNLOCATED, why)

    /** `group:name` of a module identity. */
    fun coordinateOf(identity: String): String = identity.split(':').take(2).joinToString(":")

    /** What [argument] is, never its value: an agent's options or a property can hold a password. */
    private fun optionOf(argument: String): String = when {
        argument.startsWith("-javaagent:") -> "-javaagent"
        argument.startsWith("-D") && '=' in argument -> argument.substringBefore('=')
        else -> "an option or a system property's value"
    }

    private fun compare(
        inputs: Inputs,
        candidates: List<String>,
        recorded: ClasspathRecord.Record,
        current: ClasspathRecord.Record,
        /** Whether a built jar renamed by its version alone keeps its recorded identity ([Verdict.Accepted.renamed]). */
        pairRenamed: Boolean = false,
    ): Verdict {
        val before = recorded.modules.associateBy { it.identity }
        val now = current.modules.associateBy { it.identity }
        val added = now.keys - before.keys
        if (added.isNotEmpty()) {
            return Verdict.Forced(
                RefusalKind.DEPENDENCY_ADDED,
                "the bump in ${candidates.joinToString()} puts ${added.sorted().joinToString()} on this task's classpath, " +
                    "which the map never saw",
            )
        }
        val buildDirs = inputs.context.buildDirs.map(File::getAbsoluteFile)
        val built = { entry: ClasspathRecord.Entry ->
            entry.file?.absoluteFile?.let { file -> buildDirs.any { file.startsWith(it) } } == true
        }
        val renamed = if (!pairRenamed) emptyMap() else ClasspathFiles.renamedJars(
            recorded.entries.filter { it.kind == ClasspathRecord.PROJECT }.map { it.identity },
            current.entries.filter { it.kind == ClasspathRecord.PROJECT }.map { it.identity },
        ).filterKeys { path -> current.entries.any { it.identity == path && built(it) } }
        // A renamed jar keeps its place in the order under its recorded identity, so one that moved forces.
        val beforeSequence = recorded.entries.map { it.identity }
        val nowSequence = current.entries.map { if (it.kind == ClasspathRecord.PROJECT) renamed[it.identity] ?: it.identity else it.identity }
        val beforeIds = beforeSequence.toHashSet()
        val nowIds = nowSequence.toHashSet()
        if (beforeSequence.filter { it in nowIds } != nowSequence.filter { it in beforeIds }) {
            return Verdict.Forced(RefusalKind.CLASSPATH_REORDERED, "the bump in ${candidates.joinToString()} changed this task's classpath order")
        }
        val gone = before.keys - now.keys
        // A digest that could not be read at either end never vouches for an unchanged jar.
        val moved = now.values.filter { entry ->
            before[entry.identity].let {
                it != null && (it.key != entry.key || it.digest != entry.digest || entry.digest == ClasspathFiles.UNREADABLE)
            }
        }
        val arguments = runCatching { inputs.context.jvmArguments() }.getOrNull()
            ?: return Verdict.Forced(RefusalKind.DEPENDENCY_IN_JVM_ARGUMENTS, "the test JVM's arguments could not be read, so a bumped `-javaagent` cannot be ruled out")
        for (entry in moved) {
            val file = entry.file ?: continue
            for (argument in arguments) {
                val oldName = before.getValue(entry.identity).key.let(ClasspathFiles::fileNameOf)
                if (argument.contains(file.absolutePath) || argument.contains(file.name) || argument.contains(oldName)) {
                    return Verdict.Forced(
                        RefusalKind.DEPENDENCY_IN_JVM_ARGUMENTS,
                        "the bumped ${entry.identity} is named in the test JVM's arguments (${optionOf(argument)}), so it acts before anything is recorded",
                    )
                }
            }
        }
        val modulePath by lazy { runCatching { inputs.context.modulePath() }.getOrDefault(ModulePath.Libraries.ANY) }
        fun onModulePath(vararg versions: Map<String, String>) = when (modulePath) {
            ModulePath.Libraries.NONE -> false
            ModulePath.Libraries.NAMED -> versions.any(ClasspathRecord::namesItsModule)
            ModulePath.Libraries.ANY -> true
        }
        gone.sorted().firstOrNull { onModulePath(recorded.dirs[it].orEmpty()) }?.let {
            return Verdict.Forced(
                RefusalKind.DEPENDENCY_ADDED,
                "the change in ${candidates.joinToString()} takes $it off this task's module path, and a test that asks for its modules reads no jar",
            )
        }
        val directories = sortedSetOf<String>()
        for (entry in moved) {
            val old = recorded.dirs[entry.identity].orEmpty()
            val new = current.dirs[entry.identity].orEmpty()
            if (old[ClasspathRecord.MANIFEST] == null || old[ClasspathRecord.MANIFEST] != new[ClasspathRecord.MANIFEST]) {
                return Verdict.Forced(
                    RefusalKind.DEPENDENCY_ADDED,
                    "the bumped ${entry.identity} changed what its manifest gives the class loader (`Class-Path`, " +
                        "`Multi-Release`), or the map does not record it, so other files may be on the class path",
                )
            }
            asModule(entry.identity, old, new)?.let { why ->
                if (onModulePath(old, new)) {
                    return Verdict.Forced(RefusalKind.DEPENDENCY_ADDED, "$why, which the tests see on the module path before anything is recorded")
                }
            }
            val changed = (ClasspathRecord.names(old) + ClasspathRecord.names(new)).filter { dir ->
                old[dir] == null || old[dir] != new[dir] || old[dir] == ClasspathFiles.UNREADABLE
            }
            directories += changed
            directories += movedEntries(old, new)
            shadowed(entry, changed, current)?.let { return it }
        }
        // A key two files share (`classes.jar`, `classes.jar#2`) may pass from a moved module to another
        // file. Another module that took it moved too; the change of a file that is none is not accounted for.
        val accounted = moved.mapTo(HashSet()) { it.identity } + gone
        val owners = listOf(recorded, current).map { record -> record.entries.associateBy { it.key } }
        val movedKeys = (moved.flatMap { listOf(it.key, before.getValue(it.identity).key) } + gone.map { before.getValue(it).key })
            .filterTo(hashSetOf()) { key -> owners.mapNotNull { it[key] }.all { it.kind == ClasspathRecord.MODULE && it.identity in accounted } }
        // What a transform wrote beside a module that is gone went with it, unless its key has another owner.
        val keys = movedKeys + gone.map { before.getValue(it).key }.filter { it in movedKeys && it !in owners[1] }.map { it + TransformedEntries.BESIDE }
        val discount = { row: String ->
            row == ClasspathFiles.DEPENDENCY_ORDER || keys.any { key ->
                // A dependency has one row, whose key another's may begin with now that neither names its workspace.
                row == key || !key.startsWith(ClasspathFiles.DEPENDENCY_PREFIX) && (row.startsWith("$key!/") || row.startsWith("$key/"))
            }
        }
        return Verdict.Accepted(candidates, (moved.map { it.identity } + gone).sorted(), directories.toList(), discount, renamed = renamed)
    }

    /**
     * What the JDK's module system sees changed between the [old] and [new] rows of the library
     * [identity], or null: its descriptor, or a package new to it. A class of a package no module has
     * is looked for in no jar, so a test that found none left no lookup to select it by.
     */
    private fun asModule(identity: String, old: Map<String, String>, new: Map<String, String>): String? {
        val recorded = old[ClasspathRecord.DESCRIPTOR]
            ?: return "the bumped $identity may declare another module than before (the map does not record its module descriptor)"
        if (recorded != new[ClasspathRecord.DESCRIPTOR]) return "the bumped $identity changed its module descriptor (its name, services or what it requires and exports)"
        return ClasspathRecord.addedPackage(old, new)
            ?.let { "the bumped $identity adds the package ${it.removeSuffix("/").replace('/', '.')}" }
    }

    /**
     * The directories a lookup of one whose own entry came or went was recorded in: `a/b/` for
     * `getResource("a/b/")`, `a/` for `getResource("a/b")`, and the same under the plain name of one a
     * multi-release jar holds for some version. An older yoriwake's record does not say which entries
     * the jar had, so each it has now counts.
     */
    private fun movedEntries(old: Map<String, String>, new: Map<String, String>): List<String> {
        val before = ClasspathRecord.directoryEntries(old)
        val now = ClasspathRecord.directoryEntries(new)
        return (before.keys + now.keys).filter { before[it] != now[it] }.flatMap { listOf(it, ClasspathRecord.parentOf(it.removeSuffix("/"))) }
    }

    /**
     * [DEPENDENCY_SHADOWS][RefusalKind.DEPENDENCY_SHADOWS] when a class of [entry]'s new jar, in one of
     * the [changed] directories, is also held by an entry after it: a test that found the class there
     * reached the later entry, and the lookup that missed in this jar was answered, so nothing records it.
     */
    private fun shadowed(entry: ClasspathRecord.Entry, changed: List<String>, current: ClasspathRecord.Record): Verdict? {
        if (changed.isEmpty()) return null
        val file = entry.file ?: return null
        val classes = runCatching {
            JarFile(file, false).use { jar ->
                namesOf(jar)
                    .filter { it.endsWith(".class") && (it.substringBeforeLast('/', "").let { d -> if (d.isEmpty()) "/" else "$d/" }) in changed }
                    .toList()
            }
        }.getOrElse { return shadows(entry, "its jar could not be listed") }
        if (classes.isEmpty()) return null
        val later = current.entries.dropWhile { it !== entry }.drop(1)
        for (other in later) {
            val otherFile = other.file ?: continue
            val held = when {
                otherFile.isDirectory -> classes.firstOrNull { File(otherFile, it).isFile }
                otherFile.isFile -> runCatching { JarFile(otherFile, false).use { jar -> namesOf(jar).let { names -> classes.firstOrNull(names::contains) } } }
                    .getOrElse { return shadows(entry, "${otherFile.name} could not be listed") }
                else -> null
            }
            if (held != null) return shadows(entry, "${other.identity} also holds $held")
        }
        return null
    }

    /** The names a class loader finds [jar]'s entries by, a multi-release jar's versioned ones included. */
    private fun namesOf(jar: JarFile): Set<String> {
        val multiRelease = ClasspathRecord.isMultiRelease(jar.manifest?.mainAttributes)
        return jar.entries().asSequence().map { it.name }
            .flatMapTo(linkedSetOf()) { name -> listOfNotNull(name, if (multiRelease) ClasspathRecord.plainName(name) else null) }
    }

    private fun shadows(entry: ClasspathRecord.Entry, why: String) = Verdict.Forced(
        RefusalKind.DEPENDENCY_SHADOWS,
        "the bumped ${entry.identity} changed a package a later classpath entry shares: $why",
    )
}
