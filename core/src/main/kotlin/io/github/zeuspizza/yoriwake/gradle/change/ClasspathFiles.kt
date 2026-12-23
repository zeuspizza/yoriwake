package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.gradle.wiring.AgentJar
import io.github.zeuspizza.yoriwake.agent.capture.ZipContent
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.jar.Manifest

/**
 * The non-class files the build produced onto a test task's runtime classpath, by content.
 *
 * Change detection leaves build output out: a change reaches it through the tracked sources that
 * produce it. That fails for a file generated from git state, a property or the clock, so its
 * content is recorded at each dating capture and compared before a selecting run's tests start.
 * Class files are the class-digest rule's.
 *
 * The same table names each jar or directory the classpath takes from outside the build ([table]):
 * a dependency that resolves to another jar changes what the tests run against with no changed path
 * behind it, whatever moved it (a properties file, a `-P` or `-D` property, a dynamic version).
 */
internal object ClasspathFiles {

    /** What a file that could not be read digests to: never equal to anything, itself included. */
    const val UNREADABLE = "unreadable"

    /**
     * Appended to a jar manifest's path for the digest of what the JDK's class loader takes from
     * it ([LOADER_EXPOSED]); [UNREADABLE] when the manifest does not parse.
     */
    const val EXPOSED_SUFFIX = "#loader-exposed"

    /**
     * Appended to a jar manifest's path for a digest of each attribute of each section
     * ([attributes]), which a build's runtime classpath normalization compares attribute by
     * attribute ([normalized]). A detail of the manifest's row, never a file: [compare] leaves it out.
     */
    const val ATTRIBUTES_SUFFIX = "#attributes"

    /**
     * Appended to a built jar's path for which of its directories have an entry of their own
     * ([directoryEntries]): a package scan or `getResource("a/b/")` finds a directory only by it.
     * No file, and no map before 0.12 holds it: [compare] leaves out one only one side has.
     */
    const val DIRECTORIES_SUFFIX = "!/#directory-entries"

    /**
     * The manifest attributes the JDK's class loader acts on or hands to code: the class path and
     * multi-release flag it opens the jar with, the module name it gives the jar on the module
     * path, and what a package defined from the jar reports.
     */
    private val LOADER_EXPOSED = listOf(
        "Class-Path", "Multi-Release", "Automatic-Module-Name",
        "Specification-Title", "Specification-Version", "Specification-Vendor",
        "Implementation-Title", "Implementation-Version", "Implementation-Vendor", "Sealed",
    ).map(Attributes::Name)

    sealed interface Walk {
        /** Path to digest for every non-class file of every build-produced entry. */
        data class Found(val digests: Map<String, String>) : Walk

        /** This walk with [rows] beside its own; a refused one stays refused. */
        fun plus(rows: Map<String, String>): Walk = if (this is Found) Found(digests + rows) else this

        /** The walk could not finish, so no table can vouch for anything. */
        data class Refused(val reason: String) : Walk
    }

    /**
     * Every non-class file of each classpath entry under [rootDir] (outside its `.gradle`) or under
     * one of [buildDirs]:
     * each file of a directory, each entry of a jar, never a jar whole (an own jar keeps entry
     * timestamps, so its whole-file digest moves on every clean rebuild). Dependency jars from
     * elsewhere are not the build's output. Paths are relative to [rootDir]; a jar entry is
     * `<jar>!/<entry>`. With [classes], class files are walked too. Each jar has a row more, for
     * the entries of its directories ([DIRECTORIES_SUFFIX]).
     *
     * What the manifest `Class-Path` of a walked jar, or of any other file walked whole, names is on
     * the test JVM's class path too, and on no classpath Gradle lists: the JDK's class loader opens
     * every class-path file as a jar, whatever its name. It is walked wherever it lies, but in
     * Gradle's module cache under [gradleUserHome] or the read-only cache, whose paths name their
     * content, and with its class files, which the class-digest rule never reads. Without
     * [gradleUserHome] nothing else it names is taken for the module cache. What a classpath entry
     * that is a link into another directory names is walked from the link's target too.
     *
     * A copy of a tracked text file that git writes with `\r\n` in this checkout is digested with
     * its line endings as `\n` ([TrackedText]), so a checkout with other line-ending settings
     * records the same digest. Every other file is digested by its bytes, as each one is under
     * `lineEndingsStrict`, which adds the row [BY_BYTES].
     *
     * The walk refuses past [maxFiles] files, [spent] of which [classPathRows] has read already.
     */
    fun walk(
        classpath: Collection<File>,
        buildDirs: Collection<String>,
        rootDir: File,
        maxFiles: Int = MAX_FILES,
        classes: Boolean = false,
        text: TrackedText = TrackedText(rootDir),
        dependency: (File) -> Boolean = { false },
        gradleUserHome: File? = null,
        spent: Int = 0,
    ): Walk {
        val roots = buildDirs.map { File(it).absoluteFile } + rootDir.absoluteFile
        // Gradle's and the plugin's own state, such as the agent jar, is not the build's output.
        val state = File(rootDir.absoluteFile, ".gradle").path + File.separator
        val produced = classpath.map(File::getAbsoluteFile).distinct().filter { entry ->
            roots.any { root -> entry.path.startsWith(root.path + File.separator) } && !entry.path.startsWith(state) &&
                !dependency(entry)
        }
        val digests = sortedMapOf<String, String>()
        if (text.byBytes) digests[BY_BYTES] = "true"
        var files = spent
        // Each entry with whether its class files are walked; what a manifest names joins at the end.
        val pending = ArrayDeque(produced.map { it to classes })
        val seen = classpath.mapTo(mutableSetOf()) { it.absoluteFile.normalize() }
        val entries = seen.toSet()
        while (pending.isNotEmpty()) {
            val (entry, withClasses) = pending.removeFirst()
            when {
                entry.isDirectory -> {
                    val stack = ArrayDeque(listOf(entry))
                    while (stack.isNotEmpty()) {
                        val listed = stack.removeLast().listFiles()
                        if (listed == null) {
                            // A directory that cannot be listed moves everything recorded under it.
                            digests[pathOf(rootDir, entry)] = UNREADABLE
                            break
                        }
                        for (file in listed) {
                            if (file.isDirectory) {
                                stack.addLast(file)
                                continue
                            }
                            if (!withClasses && file.name.endsWith(".class")) continue
                            if (++files > maxFiles) return budgetSpent(maxFiles)
                            digests[pathOf(rootDir, file)] = runCatching {
                                digestOf(file::inputStream, pathOf(entry, file), text)
                            }.getOrDefault(UNREADABLE)
                        }
                    }
                }
                entry.isFile && (entry.name.endsWith(".jar") || entry.name.endsWith(".zip")) -> {
                    val jar = pathOf(rootDir, entry)
                    val read = runCatching {
                        JarFile(entry, false).use { zip ->
                            for (zipped in zip.entries()) {
                                if (zipped.isDirectory || (!withClasses && zipped.name.endsWith(".class"))) continue
                                if (++files > maxFiles) return budgetSpent(maxFiles)
                                val key = "$jar!/${zipped.name}"
                                if (zipped.name == JarFile.MANIFEST_NAME) {
                                    val bytes = runCatching { zip.getInputStream(zipped).use { it.readBytes() } }.getOrNull()
                                    digests[key] = bytes?.let { sha256(ByteArrayInputStream(it)) } ?: UNREADABLE
                                    digests[key + EXPOSED_SUFFIX] = bytes?.let(::exposed) ?: UNREADABLE
                                    digests[key + ATTRIBUTES_SUFFIX] = bytes?.let(::attributes) ?: UNREADABLE
                                    continue
                                }
                                digests[key] = runCatching {
                                    digestOf({ zip.getInputStream(zipped) }, zipped.name, text)
                                }.getOrDefault(UNREADABLE)
                            }
                            directoryEntries(zip.entries().asSequence().map { it.name })?.let { digests[jar + DIRECTORIES_SUFFIX] = it }
                            for ((token, named) in classPathOf(entry, zip.manifest, entry.normalize() in entries)) {
                                if (named == null) {
                                    // Not resolved here, so it forces rather than guesses.
                                    digests["$jar Class-Path $token"] = UNREADABLE
                                } else if (!inModuleCache(named, gradleUserHome) && seen.add(named)) {
                                    pending.addLast(named to true)
                                }
                            }
                        }
                    }
                    if (read.isFailure) digests[jar] = UNREADABLE
                }
                entry.isFile -> {
                    if (++files > maxFiles) return budgetSpent(maxFiles)
                    val file = pathOf(rootDir, entry)
                    digests[file] = runCatching {
                        digestOf(entry::inputStream, entry.name, text)
                    }.getOrDefault(UNREADABLE)
                    // A file no zip reader opens has no manifest the JVM can read either.
                    val manifest = runCatching { JarFile(entry, false).use { it.manifest } }.getOrNull()
                    for ((token, named) in classPathOf(entry, manifest, entry.normalize() in entries)) {
                        if (named == null) {
                            digests["$file Class-Path $token"] = UNREADABLE
                        } else if (!inModuleCache(named, gradleUserHome) && seen.add(named)) {
                            pending.add(named to true)
                        }
                    }
                }
                // An entry that does not exist (a resource directory with nothing in it) holds nothing.
            }
        }
        return Walk.Found(digests)
    }

    /**
     * [walk]'s digests plus one row per classpath entry from outside the build, keyed
     * `dependency:<where>/<path>` so that another checkout or machine names it alike, and
     * [DEPENDENCY_ORDER], a digest of every entry's key in classpath order. [homes] maps a
     * placeholder ([GRADLE_USER_HOME], [PROJECT_CACHE_DIR], [MAVEN_REPOSITORY], [USER_HOME]) to its
     * directory. An entry under one is a dependency, a local repository inside the checkout included,
     * unless a root or build directory holding it lies deeper, as a checkout in the user's home does.
     *
     * Named by its path and never read: Gradle's module cache wherever it lies (a read-only cache
     * included, keyed alike), whose paths carry each file's SHA-1. An entry of Gradle's transform
     * cache is keyed without its workspace's hash and read by content
     * ([TransformedEntries], through [digests] when given), with a row for what its transform wrote beside it: the hash moves with every parameter of
     * the transform, and stays when the transform reads something it does not declare. The plugin's
     * own agent jar gets no row. Every other entry under a home is read whole: a released version in the Maven repository, a generated
     * Gradle API jar or a wrapper distribution's jar can be replaced in place, its path unchanged.
     * `mavenLocal()` under the user's home and what a build keeps under [PROJECT_CACHE_DIR] are
     * keyed by their path and read by content. Any other
     * entry, such as the jar of a build this one includes or an absolute `files(...)`, is keyed
     * `dependency:<outside>/<name>`, with `#2`, `#3` for a name repeated in classpath order, since
     * its path differs between machines, and read by content: a jar entry by entry (a rebuilt jar
     * keeps entry timestamps), a directory file by file, its files counted against [maxFiles].
     *
     * What the manifest `Class-Path` of an entry read by content names is on the test JVM's class path
     * too, and on no classpath Gradle or Maven lists, whatever the naming file is called: each file
     * it names, and what a named file names in turn, gets a row keyed `<the naming row's key>
     * Class-Path <token>`, read by content (a directory with each jar in it by its entries),
     * [ABSENT] when missing, since a file that later appears there shadows every later entry. A
     * classpath entry that is a link into another directory has each token resolved from the
     * link's target too ([classPathOf]), that row keyed with [REAL_PATH] appended. A file on the classpath or already named, or in
     * Gradle's module cache under the [GRADLE_USER_HOME] home, gets none, and nor does what a transform
     * cache entry names. The files of the directories named count against [maxFiles] with those of the `<outside>` directories and those
     * [walk] reads; past it the table refuses.
     */
    fun table(
        classpath: Collection<File>,
        buildDirs: Collection<String>,
        rootDir: File,
        homes: Map<String, File>,
        maxFiles: Int = MAX_FILES,
        text: TrackedText = TrackedText(rootDir),
        digests: DigestMemo? = null,
        /** Whether the build's own class files are walked too, as [walk]'s `classes`. */
        classes: Boolean = false,
    ): Walk {
        val root = rootDir.absoluteFile
        val roots = buildDirs.map { File(it).absoluteFile } + root
        val state = File(root, ".gradle")
        fun File.holds(entry: File) = entry == this || entry.path.startsWith(path + File.separator)
        // The deepest first, so a home inside another (a Gradle user home under the user's) wins.
        val gradleUserHome = homes[GRADLE_USER_HOME]
        val byDepth = homes.mapValues { it.value.absoluteFile }.entries.sortedByDescending { it.value.path.length }
        // A home counts only where it lies deeper than the root or build directory holding the entry:
        // a local repository inside the checkout holds dependencies, a checkout inside the user's home
        // holds build output.
        fun homeOf(entry: File) = byDepth.firstOrNull { (_, home) -> home.holds(entry) && home != entry }
            ?.takeIf { (_, home) -> roots.none { it.holds(entry) && it.path.length >= home.path.length } }
        val rows = sortedMapOf<String, String>()
        val order = mutableListOf<String>()
        val repeated = mutableMapOf<String, Int>()
        val transforms = TransformedEntries(digests ?: DigestMemo()).apply { readAhead(classpath) }
        val transformedEntries = mutableListOf<TransformedEntries.Transformed>()
        // Each entry read by content with its row's key, for what its manifest's `Class-Path` names.
        val following = ArrayDeque<Pair<String, File>>()
        // The files read in directories from outside the build: any directory may be put there.
        var outside = 0
        for (entry in classpath.map(File::getAbsoluteFile).distinct()) {
            // The plugin's own agent, not an input of the tests: present or not, it changes nothing they
            // read, and a task the wiring finds without it already runs everything for that reason. Told
            // by its path, as a build's own jar may share its name.
            if (isPluginAgent(entry)) continue
            val home = homeOf(entry)
            val built = home == null && !state.holds(entry) && roots.any { it.holds(entry) }
            if (built) {
                order += pathOf(rootDir, entry)
                continue
            }
            val moduleCache = entry.invariantSeparatorsPath.substringAfter(MODULE_CACHE_FILES, "")
            val relative = home?.let { entry.relativeTo(it.value).invariantSeparatorsPath }
            val transformed = relative?.takeIf { home.key == GRADLE_USER_HOME }?.let { transforms.of(entry, it) }
            val key = if (moduleCache.isNotEmpty()) {
                // Gradle's module cache names each file by its SHA-1, under the user home or a read-only
                // cache alike, so one key serves both.
                "$DEPENDENCY_PREFIX$MODULE_CACHE/$moduleCache".also { rows[it] = NAMED_BY_PATH }
            } else if (transformed != null) {
                "$DEPENDENCY_PREFIX$GRADLE_USER_HOME/${transformed.key}".also { rows[it] = transforms.digest(transformed) }
            } else if (home != null && relative != null && (home.key != USER_HOME || relative.startsWith(MAVEN_LOCAL))) {
                val digest = when {
                    home.key == GRADLE_USER_HOME && NAMED_LAYOUTS.any { it.containsMatchIn(relative) } -> NAMED_BY_PATH
                    // A jar the build writes there itself is made again on each fresh checkout.
                    home.key == PROJECT_CACHE_DIR -> contentDigest(entry)
                    home.key == USER_HOME -> contentDigest(entry)
                    else -> wholeDigest(entry)
                }
                "$DEPENDENCY_PREFIX${home.key}/$relative".also { rows[it] = digest }
            } else {
                // Where other builds live, such as one this build includes: under the user's home or not,
                // its path differs between machines, so it is named by its file name and read.
                val count = repeated.merge(entry.name, 1, Int::plus)!!
                val suffix = if (count > 1) "#$count" else ""
                val digest = if (entry.isDirectory) {
                    runCatching { directoryDigest(entry) { ++outside > maxFiles } }.getOrDefault(UNREADABLE)
                        ?: return outsideBudgetSpent(maxFiles)
                } else {
                    contentDigest(entry)
                }
                "$DEPENDENCY_PREFIX$OUTSIDE/${entry.name}$suffix".also { rows[it] = digest }
            }
            order += key
            // What a transformed jar's manifest names is compared only where its own transform wrote it.
            if (transformed != null) {
                transformedEntries += transformed
                continue
            }
            if (rows[key] != NAMED_BY_PATH) following.addLast(key to entry)
        }
        val named = classPathRows(following, classpath, gradleUserHome, maxFiles, outside)
            ?: return namedBudgetSpent(maxFiles)
        rows += named.rows
        transforms.beside(transformedEntries).forEach { (key, digest) -> rows["$DEPENDENCY_PREFIX$GRADLE_USER_HOME/$key"] = digest }
        rows[DEPENDENCY_ORDER] = sha256(ByteArrayInputStream(order.joinToString("\n").toByteArray()))
        return when (val walk = walk(
            classpath, buildDirs, rootDir, maxFiles, classes, text = text, dependency = { homeOf(it) != null },
            gradleUserHome = gradleUserHome, spent = named.files,
        )) {
            is Walk.Refused -> walk
            is Walk.Found -> Walk.Found((walk.digests + rows).toSortedMap())
        }
    }

    /** [classPathRows]' rows, and how many files it read in the directories named for them, with those spent before. */
    data class Named(val rows: Map<String, String>, val files: Int)

    /**
     * The rows [table] gives what the manifest `Class-Path` of [entries] names, each entry a file
     * read by content with its row's key, in the order the files are found. A file on [classpath]
     * or already named, or in Gradle's module cache under [gradleUserHome], gets none. A token the
     * class loader resolves to a file this cannot name, and a directory holding a file that cannot
     * be read, give [UNREADABLE].
     *
     * Null when the directories named hold more than [maxFiles] files ([namedBudgetSpent]), [spent]
     * of which the caller has read already: a manifest may name any directory, the file system's
     * root included.
     */
    fun classPathRows(
        entries: Collection<Pair<String, File>>,
        classpath: Collection<File>,
        gradleUserHome: File?,
        maxFiles: Int = MAX_FILES,
        spent: Int = 0,
    ): Named? {
        val rows = linkedMapOf<String, String>()
        var files = spent
        val following = ArrayDeque(entries)
        val seen = classpath.mapTo(mutableSetOf()) { it.absoluteFile.normalize() }
        val onClasspath = seen.toSet()
        while (following.isNotEmpty()) {
            val (referrer, jar) = following.removeFirst()
            // The JDK's class loader opens every class-path file as a jar, whatever its name.
            if (!jar.isFile) continue
            // A file no zip reader opens has no manifest the JVM can read either; its own row moves with its bytes.
            val manifest = runCatching { JarFile(jar, false).use { it.manifest } }.getOrNull()
            for ((token, named, real) in classPathOf(jar, manifest, jar.absoluteFile.normalize() in onClasspath)) {
                val key = "$referrer Class-Path $token" + if (real) REAL_PATH else ""
                if (named == null) {
                    // The class loader does not ignore it, so it forces rather than guesses.
                    rows[key] = UNREADABLE
                    continue
                }
                if (inModuleCache(named, gradleUserHome) || !seen.add(named)) continue
                rows[key] = if (named.isDirectory) {
                    runCatching { namedDirectoryDigest(named) { ++files > maxFiles } }.getOrDefault(UNREADABLE) ?: return null
                } else {
                    contentDigest(named)
                }
                following.addLast(key to named)
            }
        }
        return Named(rows, files)
    }

    /** Why a table refuses when [classPathRows] gives none. */
    fun namedBudgetSpent(maxFiles: Int = MAX_FILES) =
        Walk.Refused("the files a manifest Class-Path names exceed the $maxFiles-file budget")

    /** Why a table refuses, and the complement digest matches nothing, past the budget for directories from outside the build. */
    fun outsideBudgetSpent(maxFiles: Int = MAX_FILES) =
        Walk.Refused("the classpath directories from outside the build exceed the $maxFiles-file budget")

    private fun isPluginAgent(entry: File) = entry.name == AgentJar.RESOURCE && entry.parentFile?.name == AgentJar.DIRECTORY

    /** How [table] reads a dependency entry for its row; [BUILT] marks build output, which has none. */
    enum class Read { BUILT, NAMED, CONTENT, WHOLE }

    /** One classpath entry with the key [table] gives it, how its row is read, and as what a transform wrote it, if one did. */
    data class Key(val file: File, val key: String, val read: Read, val transformed: TransformedEntries.Transformed? = null)

    /**
     * The key [table] gives each entry of [classpath], in classpath order: a dependency row's key, or
     * for build output its path relative to [rootDir], under which [walk] keys its files. The
     * plugin's own agent jar gets none. Keyed as [table] keys them, without reading anything.
     */
    fun keys(classpath: Collection<File>, buildDirs: Collection<String>, rootDir: File, homes: Map<String, File>): List<Key> {
        val root = rootDir.absoluteFile
        val roots = buildDirs.map { File(it).absoluteFile } + root
        val state = File(root, ".gradle")
        fun File.holds(entry: File) = entry == this || entry.path.startsWith(path + File.separator)
        val byDepth = homes.mapValues { it.value.absoluteFile }.entries.sortedByDescending { it.value.path.length }
        fun homeOf(entry: File) = byDepth.firstOrNull { (_, home) -> home.holds(entry) && home != entry }
            ?.takeIf { (_, home) -> roots.none { it.holds(entry) && it.path.length >= home.path.length } }
        val repeated = mutableMapOf<String, Int>()
        val transforms = TransformedEntries()
        val keys = mutableListOf<Key>()
        for (entry in classpath.map(File::getAbsoluteFile).distinct()) {
            if (isPluginAgent(entry)) continue
            val home = homeOf(entry)
            if (home == null && !state.holds(entry) && roots.any { it.holds(entry) }) {
                keys += Key(entry, pathOf(rootDir, entry), Read.BUILT)
                continue
            }
            val moduleCache = entry.invariantSeparatorsPath.substringAfter(MODULE_CACHE_FILES, "")
            val relative = home?.let { entry.relativeTo(it.value).invariantSeparatorsPath }
            val transformed = relative?.takeIf { home.key == GRADLE_USER_HOME }?.let { transforms.of(entry, it) }
            keys += when {
                moduleCache.isNotEmpty() -> Key(entry, "$DEPENDENCY_PREFIX$MODULE_CACHE/$moduleCache", Read.NAMED)
                transformed != null -> Key(entry, "$DEPENDENCY_PREFIX$GRADLE_USER_HOME/${transformed.key}", Read.CONTENT, transformed)
                home != null && relative != null && (home.key != USER_HOME || relative.startsWith(MAVEN_LOCAL)) -> Key(
                    entry, "$DEPENDENCY_PREFIX${home.key}/$relative",
                    when {
                        home.key == GRADLE_USER_HOME && NAMED_LAYOUTS.any { it.containsMatchIn(relative) } -> Read.NAMED
                        home.key == PROJECT_CACHE_DIR || home.key == USER_HOME -> Read.CONTENT
                        else -> Read.WHOLE
                    },
                )
                else -> {
                    val count = repeated.merge(entry.name, 1, Int::plus)!!
                    Key(entry, "$DEPENDENCY_PREFIX$OUTSIDE/${entry.name}${if (count > 1) "#$count" else ""}", Read.CONTENT)
                }
            }
        }
        return keys
    }

    /** The name of the file a [Key.key] names, without the `#2` a repeated key ends in. */
    fun fileNameOf(key: String): String = key.substringAfterLast('/').replace(REPEATED, "")

    private val REPEATED = Regex("#[0-9]+$")

    /** A `Class-Path` token with a file it names, [real] when resolved against the naming jar's real path. */
    private data class Token(val token: String, val file: File?, val real: Boolean)

    /**
     * Each token of [manifest]'s `Class-Path` with the file it names against [jar]'s path as given
     * ([resolved]). When [jar] is a classpath [entry] reached through a link, a token that names
     * another file against the jar's real path follows with that file: a JVM handed the entry on
     * its class path opens it by its real path and resolves its tokens from there, while one
     * handed it through a manifest, as Maven Surefire's default fork does, resolves them from the
     * path as given. A jar a token names is opened by the path the token gave, so it has one
     * resolution.
     */
    private fun classPathOf(jar: File, manifest: Manifest?, entry: Boolean): List<Token> {
        val classPath = manifest?.mainAttributes?.getValue(Attributes.Name.CLASS_PATH).orEmpty()
        if (classPath.isBlank()) return emptyList()
        val given = resolved(jar.toURI().toURL(), classPath)
        val realPath = if (entry) runCatching { jar.toPath().toRealPath() }.getOrNull()?.takeIf { it != jar.toPath() } else null
        if (realPath == null) return given.map { (token, file) -> Token(token, file, false) }
        val above = spellings(jar)
        val real = resolved(realPath.toUri().toURL(), classPath).toMap()
        return given.flatMap { (token, file) ->
            val second = real[token]?.let { respelled(it, above) }?.takeIf { it != file }
            listOfNotNull(Token(token, file, false), second?.let { Token(token, it, true) })
        }
    }

    /** Each directory above [jar] that can be resolved, the deepest first, with its real path. */
    private fun spellings(jar: File): List<Pair<File, java.nio.file.Path>> =
        generateSequence(jar.parentFile) { it.parentFile }
            .mapNotNull { above -> runCatching { above to above.toPath().toRealPath() }.getOrNull() }.toList()

    /**
     * [file], found from a jar's real path, spelled through the jar's path as given where a
     * directory [above] the jar leads to it: under a link in a directory above (macOS's `/var`, a
     * linked checkout), or beside a link's target in the same directory, both resolutions name
     * one file, which is then spelled as the classpath, the root and the homes are.
     */
    private fun respelled(file: File, above: List<Pair<File, java.nio.file.Path>>): File {
        val (given, real) = above.firstOrNull { (_, real) -> file.toPath().startsWith(real) } ?: return file
        return given.toPath().resolve(real.relativize(file.toPath())).toFile()
    }

    /**
     * Each token of [classPath] with the file it names, resolved against [base] as the
     * JDK's class loader resolves it: with `java.net.URL`, which takes characters `java.net.URI`
     * rejects, and the path's escapes decoded. Null for a `file:` URL the class loader does not
     * ignore and this cannot turn into a file: one with a malformed escape, which the class loader
     * throws on, or on another host. A token the class loader ignores or drops is left out: a URL
     * that is not a `file:` one, or of no known protocol.
     */
    private fun resolved(base: URL, classPath: String): List<Pair<String, File?>> {
        return classPath.split(' ', '\t', '\n', '\r', '\u000c').filter(String::isNotEmpty).mapNotNull { token ->
            @Suppress("DEPRECATION")
            val url = runCatching { URL(base, token) }.getOrNull() ?: return@mapNotNull null
            if (!url.protocol.equals("file", ignoreCase = true)) return@mapNotNull null
            token to runCatching {
                require(url.host.isNullOrEmpty() || url.host.equals("localhost", ignoreCase = true))
                // The path with its query, as the class loader takes it; a fragment names nothing.
                File(URI("file", null, unescaped(url.file), null)).absoluteFile.normalize()
            }.getOrNull()
        }
    }

    /**
     * [path] with each run of `%XX` escapes decoded as UTF-8 and nothing else touched (a `+` stays
     * one), as the JDK's class loader decodes a `file:` URL's path; throws on a malformed escape.
     */
    private fun unescaped(path: String): String {
        if ('%' !in path) return path
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = StringBuilder(path.length)
        var at = 0
        while (at < path.length) {
            if (path[at] != '%') {
                text.append(path[at++])
                continue
            }
            val bytes = ByteArrayOutputStream()
            while (at < path.length && path[at] == '%') {
                val high = path.getOrNull(at + 1)?.let { Character.digit(it, 16) } ?: -1
                val low = path.getOrNull(at + 2)?.let { Character.digit(it, 16) } ?: -1
                require(high >= 0 && low >= 0) { "malformed escape in $path" }
                bytes.write(high * 16 + low)
                at += 3
            }
            text.append(decoder.decode(ByteBuffer.wrap(bytes.toByteArray())))
        }
        return text.toString()
    }

    /**
     * Each built jar of [current] that is one of [recorded] renamed by its version alone, by its
     * path now to its recorded path ([renamedByVersion]): both in one directory, the recorded one
     * absent now and the current one absent then, with no other such candidate on either side. A
     * project version bump renames a sibling project's jar this way, and its entries are then
     * compared with the recorded jar's by their path inside it.
     */
    fun renamedJars(recorded: Collection<String>, current: Collection<String>): Map<String, String> {
        val gone = (recorded.toSet() - current.toSet()).filter { it.endsWith(".jar") }
        val new = (current.toSet() - recorded.toSet()).filter { it.endsWith(".jar") }
        fun pairs(path: String, others: List<String>) = others.filter { other ->
            other.substringBeforeLast('/', "") == path.substringBeforeLast('/', "") &&
                renamedByVersion(path.substringAfterLast('/'), other.substringAfterLast('/'))
        }
        return new.mapNotNull { now ->
            val then = pairs(now, gone).singleOrNull() ?: return@mapNotNull null
            (now to then).takeIf { pairs(then, new).size == 1 }
        }.toMap()
    }

    /**
     * Whether file names [a] and [b] differ in one version segment only: past their common prefix cut
     * back to a `-`, and before their common suffix cut forward to a `-` or `.`, each holds a
     * version, whose `-` separated parts start with a digit, a later one with a digit or
     * `SNAPSHOT`. `core-1.2.jar` and `core-1.3.jar` do; `core-api-1.0.jar` and `core-impl-1.0.jar`,
     * or `core-1.2.jar` and `core-1.3-test-fixtures.jar`, do not.
     */
    fun renamedByVersion(a: String, b: String): Boolean {
        if (a == b) return false
        val prefix = a.commonPrefixWith(b).lastIndexOf('-') + 1
        if (prefix == 0) return false
        val restA = a.substring(prefix)
        val restB = b.substring(prefix)
        val common = restA.commonSuffixWith(restB)
        val suffix = common.indexOfFirst { it == '-' || it == '.' }.let { if (it < 0) "" else common.substring(it) }
        return listOf(restA.removeSuffix(suffix), restB.removeSuffix(suffix)).all { middle ->
            val parts = middle.split('-')
            middle.isNotEmpty() && '/' !in middle && parts.first().firstOrNull()?.isDigit() == true &&
                parts.drop(1).all { it.firstOrNull()?.isDigit() == true || it == "SNAPSHOT" }
        }
    }

    /**
     * [digests] with every row of each jar [renamed] holds, by its path now, keyed under its
     * recorded path instead: `<jar>`, `<jar>!/<entry>` and the manifest's suffixed rows, and the
     * `<jar> Class-Path <token>` rows. A jar whose recorded path some row already uses keeps its
     * rows as they are, so nothing is hidden behind the rename.
     */
    fun renamedRows(digests: Map<String, String>, renamed: Map<String, String>): Map<String, String> {
        fun owner(row: String, jars: Collection<String>) = jars.firstOrNull { jar -> row == jar || row.startsWith("$jar!/") || row.startsWith("$jar ") }
        val clashing = digests.keys.mapNotNullTo(hashSetOf()) { owner(it, renamed.values) }
        val kept = renamed.filterValues { it !in clashing }
        if (kept.isEmpty()) return digests
        return digests.entries.associateTo(sortedMapOf()) { (row, digest) ->
            val jar = owner(row, kept.keys)
            (if (jar == null) row else kept.getValue(jar) + row.removePrefix(jar)) to digest
        }
    }

    /** What moved since the capture, each file with how; empty when nothing did. */
    data class Moved(
        val files: Map<String, String>,
        /** The paths the map records a test reading by path, off the classpath ([ReadByPath]). */
        val byPath: Set<String> = emptySet(),
    ) {
        val isEmpty: Boolean get() = files.isEmpty()

        /** What moved, as a report's sentence starts with it. */
        val subject: String get() {
            val dependency = files.keys.any { it.startsWith(DEPENDENCY_PREFIX) }
            val read = files.keys.any(byPath::contains)
            return when {
                dependency && read -> "what this task's tests read"
                dependency -> "a dependency on this task's classpath"
                read -> "build output this task's tests read"
                else -> "build output on this task's classpath"
            }
        }

        /**
         * The moved files whose readers a capture records, when every move is one: a non-class file
         * beneath the root whose content changed and, for a jar's manifest, nothing the class
         * loader takes from it. Null when any move is not:
         * - a file that appeared or is gone, which is seen without a read;
         * - the entries of a jar's directories, which a lookup that found none asked for;
         * - one that cannot be read;
         * - a class or source file, read as a class rather than a file;
         * - an archive inside a directory, compared whole but read by its entries;
         * - one outside the root, whose reads are not recorded;
         * - a manifest whose loaded attributes moved or cannot be told.
         *
         * A changed file [byPath] is one whatever it holds: the map names the open itself.
         */
        fun traceable(rootDir: File): List<String>? {
            val handed = mutableListOf<String>()
            for ((path, how) in files) {
                if (path.startsWith(DEPENDENCY_PREFIX)) return null
                if (path.endsWith(DIRECTORIES_SUFFIX)) return null
                if (how != "changed" || path.endsWith(EXPOSED_SUFFIX) || path.endsWith(".class")) return null
                // Recorded as the very file that was opened, whatever it is.
                if (path in byPath) {
                    handed += path
                    continue
                }
                if (SOURCE_SUFFIXES.any(path::endsWith)) return null
                if ("!/" !in path && isArchive(File(rootDir, path))) return null
                if (path.startsWith("../") || File(path).isAbsolute) return null
                handed += path
            }
            return handed
        }

        /** Up to five files with how each moved, and how many more. */
        fun named(): String {
            // A manifest's loaded attributes are shown on the manifest, unless the manifest is too.
            val real = files.filterKeys { !it.endsWith(EXPOSED_SUFFIX) || it.removeSuffix(EXPOSED_SUFFIX) !in files }
            val shown = real.entries.take(NAMED).joinToString(", ") { (path, how) ->
                if (path.endsWith(EXPOSED_SUFFIX)) "${path.removeSuffix(EXPOSED_SUFFIX)} (its loaded attributes $how)"
                else if (path.endsWith(DIRECTORIES_SUFFIX)) "${path.removeSuffix(DIRECTORIES_SUFFIX)} (its directory entries $how)"
                else "$path ($how)"
            }
            return if (real.size > NAMED) "$shown and ${real.size - NAMED} more" else shown
        }
    }

    /**
     * The files of [moved] the build's `stampedFiles` declares no test outcome depends on: each
     * whose key (`<dir>/<file>`, `<jar>!/<entry>`, relative to the root) an entry of [stamped]
     * matches, as `pathIgnore` matches a path, and whose readers a capture records ([Moved.traceable]):
     * a non-class file beneath the root whose content changed. A file that appeared, is gone or
     * cannot be read, a dependency, and what the class loader takes from a manifest still move.
     */
    fun stamped(moved: Moved, stamped: List<String>, rootDir: File): Set<String> {
        if (stamped.isEmpty()) return emptySet()
        return moved.files.filter { (path, how) ->
            stamped.any { PathIgnore.matches(it, path) } && Moved(mapOf(path to how), moved.byPath).traceable(rootDir) != null
        }.keys
    }

    /**
     * What a build's runtime classpath normalization (Gradle's `normalization { runtimeClasspath }`)
     * leaves out of its own up-to-date check of the test task's classpath.
     */
    interface Normalization {
        /** Whether a file at [path], relative to the classpath entry holding it, is left out whole. */
        fun ignoresResource(path: String): Boolean

        /** Whether a jar manifest's attribute [name] is left out. */
        fun ignoresAttribute(name: String): Boolean
    }

    /**
     * The files of [moved] a build's [normalization] leaves out, as its own up-to-date check of the
     * test task would: a file whose path within each classpath entry holding it is ignored, and a
     * jar manifest whose attributes, less the ignored ones, are those of [recorded] (an older map
     * records none, so its manifests still move). Only a non-class file beneath the root whose content
     * changed qualifies ([Moved.traceable]); what the class loader takes from a manifest still moves.
     * [classpath] names the classpath entries, whose directories are the roots a path is taken
     * within; a jar [renamed] holds is taken by its recorded path, as its rows are.
     */
    fun normalized(
        moved: Moved,
        recorded: Map<String, String>,
        current: Map<String, String>,
        normalization: Normalization?,
        classpath: Collection<File>,
        rootDir: File,
        renamed: Map<String, String> = emptyMap(),
    ): Set<String> {
        if (normalization == null) return emptySet()
        val entries = classpath.map(File::getAbsoluteFile)
        val dirs = entries.filter(File::isDirectory).map { pathOf(rootDir, it) + "/" }
        // Only a jar on the classpath itself: Gradle never fingerprints one a manifest names.
        val jars = entries.filter(File::isFile).mapTo(hashSetOf()) { pathOf(rootDir, it).let { path -> renamed[path] ?: path } }
        return moved.files.filter { (path, how) ->
            Moved(mapOf(path to how)).traceable(rootDir) != null && (
                ignoredWhole(path, dirs, jars, normalization) ||
                    (path.endsWith("!/" + JarFile.MANIFEST_NAME) && path.substringBefore("!/") in jars &&
                        sameAttributes(path, recorded, current, normalization))
                )
        }.keys
    }

    /** Whether [path] is ignored within every classpath entry holding it; one no entry holds is not, nor an entry of a jar not on it. */
    private fun ignoredWhole(path: String, dirs: List<String>, jars: Set<String>, normalization: Normalization): Boolean {
        val bang = path.indexOf("!/")
        if (bang >= 0) return path.substring(0, bang) in jars && normalization.ignoresResource(path.substring(bang + 2))
        val within = dirs.filter { path.startsWith(it) }.map { path.removePrefix(it) }
        return within.isNotEmpty() && within.all(normalization::ignoresResource)
    }

    /** Whether every attribute of [manifest] that differs from [recorded]'s, added or removed ones included, is ignored. */
    private fun sameAttributes(
        manifest: String,
        recorded: Map<String, String>,
        current: Map<String, String>,
        normalization: Normalization,
    ): Boolean {
        val then = recorded[manifest + ATTRIBUTES_SUFFIX]?.takeIf { it != UNREADABLE }?.let(::parseAttributes) ?: return false
        val now = current[manifest + ATTRIBUTES_SUFFIX]?.takeIf { it != UNREADABLE }?.let(::parseAttributes) ?: return false
        return (then.keys + now.keys).filter { then[it] != now[it] }
            .all { normalization.ignoresAttribute(it.substringAfter('/')) }
    }

    private fun parseAttributes(row: String): Map<String, String> =
        if (row.isEmpty()) emptyMap()
        else row.split(';').associate { it.substringBeforeLast('=') to it.substringAfterLast('=') }

    /**
     * Every file whose digest differs from [recorded], that appeared, or that is gone. A file that
     * could not be read at either end counts as moved. A manifest's [ATTRIBUTES_SUFFIX] row is no
     * file: a map recorded before it existed would otherwise read every manifest's as appeared.
     * Nor is a jar's [DIRECTORIES_SUFFIX] row, which moves only where both sides hold it.
     * What a transform wrote beside an entry, unchanged but keyed after another file name since the
     * entry's own version moved, is no move of its own: the entry's row is.
     */
    fun compare(recorded: Map<String, String>, current: Map<String, String>): Moved {
        val moved = sortedMapOf<String, String>()
        for ((path, now) in current) {
            if (path.endsWith(ATTRIBUTES_SUFFIX)) continue
            val then = recorded[path]
            if (then == null && path.endsWith(DIRECTORIES_SUFFIX)) continue
            moved[path] = when {
                then == null -> "appeared"
                now == UNREADABLE || then == UNREADABLE -> "unreadable"
                now != then -> "changed"
                else -> continue
            }
        }
        for (path in recorded.keys) {
            if (path.endsWith(DIRECTORIES_SUFFIX)) continue
            if (path !in current && !path.endsWith(ATTRIBUTES_SUFFIX)) moved[path] = "gone"
        }
        fun beside(how: String) = moved.filter { (path, was) ->
            was == how && path.endsWith(TransformedEntries.BESIDE) && moved[path.removeSuffix(TransformedEntries.BESIDE)] == how
        }.keys
        val appeared = beside("appeared").toMutableList()
        for (gone in beside("gone")) {
            val now = appeared.firstOrNull { current.getValue(it) == recorded.getValue(gone) } ?: continue
            appeared -= now
            moved -= listOf(gone, now)
        }
        return Moved(moved)
    }

    /**
     * Which directories holding a file, in a jar with the entries [names], have an entry of their own:
     * `all`, as Gradle's and Maven's jar tasks write them, `none`, or else a digest of those that have
     * none. So a package that comes or goes moves nothing in a jar written either of the first two
     * ways: its files do. Null where no directory holds a file. An empty directory never counts: an
     * incremental compiler leaves one behind in the output, which the jar then lists.
     */
    private fun directoryEntries(names: Sequence<String>): String? {
        val listed = hashSetOf<String>()
        val holding = hashSetOf<String>()
        for (name in names) {
            if (name.endsWith("/")) {
                listed += name
                continue
            }
            var end = name.lastIndexOf('/')
            while (end > 0 && holding.add(name.substring(0, end + 1))) end = name.lastIndexOf('/', end - 1)
        }
        if (holding.isEmpty()) return null
        val without = holding - listed
        return when (without.size) {
            0 -> "all"
            holding.size -> "none"
            else -> digestOf(without.sorted())
        }
    }

    /**
     * A digest of [LOADER_EXPOSED] in the main section and every per-entry section, in a fixed
     * order; [UNREADABLE] when the manifest does not parse.
     */
    private fun exposed(bytes: ByteArray): String = runCatching {
        val manifest = Manifest(ByteArrayInputStream(bytes))
        val sections = listOf("" to manifest.mainAttributes) + manifest.entries.entries.sortedBy { it.key }.map { it.key to it.value }
        val text = buildString {
            for ((section, attributes) in sections) {
                for (name in LOADER_EXPOSED) {
                    val value = attributes.getValue(name) ?: continue
                    append(section).append('\u0000').append(name).append('\u0000').append(value).append('\n')
                }
            }
        }
        sha256(ByteArrayInputStream(text.toByteArray()))
    }.getOrDefault(UNREADABLE)

    /**
     * Each attribute of each section of a manifest, as `<section>/<name>=<digest>` joined by `;`
     * in a fixed order: the main section as an empty section, a per-entry section by a digest of
     * its name, the name lower-cased as the JDK compares it. [UNREADABLE] when it does not parse.
     */
    private fun attributes(bytes: ByteArray): String = runCatching {
        val manifest = Manifest(ByteArrayInputStream(bytes))
        val sections = listOf("" to manifest.mainAttributes) +
            manifest.entries.entries.map { sha256(ByteArrayInputStream(it.key.toByteArray())).take(16) to it.value }
        sections.flatMap { (section, attributes) ->
            attributes.entries.map { (name, value) ->
                "$section/${name.toString().lowercase(java.util.Locale.ROOT)}=" +
                    sha256(ByteArrayInputStream(value.toString().toByteArray())).take(16)
            }
        }.sorted().joinToString(";")
    }.getOrDefault(UNREADABLE)

    /**
     * The key [walk] gives a file a test JVM read, by its absolute path or as `<jar>!/<entry>`:
     * relative to [rootDir] as given and, failing that, as both resolve. Null when it is not
     * beneath the root.
     */
    fun keyOf(rootDir: File, read: String): String? {
        val bang = read.indexOf("!/")
        val file = File(if (bang < 0) read else read.substring(0, bang))
        val relative = beneath(rootDir, file) ?: return null
        return if (bang < 0) relative else relative + read.substring(bang)
    }

    private fun beneath(rootDir: File, file: File): String? {
        val given = runCatching {
            rootDir.absoluteFile.toPath().normalize().relativize(file.absoluteFile.toPath().normalize()).toString()
        }.getOrNull()
        val relative = given?.takeUnless { it.startsWith("..") } ?: runCatching {
            rootDir.toPath().toRealPath().relativize(file.toPath().toRealPath()).toString()
        }.getOrNull()?.takeUnless { it.startsWith("..") }
        return relative?.replace(File.separatorChar, '/')
    }

    /** What the agent records a read of as a class's, never as a file's. */
    private val SOURCE_SUFFIXES = listOf(".java", ".kt", ".groovy", ".scala")

    /**
     * An archive by its name, by its first bytes, or by the content test the agent records reads by;
     * one that cannot be read counts as one. What the agent takes for an archive it records as entry
     * reads, which never name the file, so such a file must not be handed over as a plain one.
     */
    private fun isArchive(file: File): Boolean {
        val name = file.name
        if (ARCHIVE_SUFFIXES.any(name::endsWith)) return true
        if (ZipContent.holdsAZip(file)) return true
        return runCatching {
            file.inputStream().use { input ->
                val head = input.readNBytes(2)
                head.size == 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
            }
        }.getOrDefault(true)
    }

    private val ARCHIVE_SUFFIXES = listOf(".jar", ".zip", ".war", ".ear", ".aar", ".jmod")

    /** The prefix of every row [table] adds; no path relative to the root starts with it. */
    const val DEPENDENCY_PREFIX = "dependency:"

    /** The row digesting the classpath's order; a table without it was recorded before dependency rows were. */
    const val DEPENDENCY_ORDER = DEPENDENCY_PREFIX + "#order"

    /**
     * The row of a table or walk made under `lineEndingsStrict`. A digest without it may leave line
     * endings out, and equals the bytes digest of a copy checked out with `\n`.
     */
    const val BY_BYTES = "line-endings:#by-bytes"

    const val GRADLE_USER_HOME = "<gradle-user-home>"
    const val PROJECT_CACHE_DIR = "<project-cache-dir>"
    const val MAVEN_REPOSITORY = "<maven-repository>"
    const val USER_HOME = "<home>"
    private const val OUTSIDE = "<outside>"

    /** Gradle's module cache, wherever it lies: the files below it are keyed from here on. */
    private const val MODULE_CACHE = "<gradle-module-cache>"
    private const val MODULE_CACHE_FILES = "/modules-2/files-2.1/"

    /** Gradle's `mavenLocal()` under the user's home, keyed by its path as the Maven repository is. */
    private const val MAVEN_LOCAL = ".m2/repository/"

    /** What a row whose path names its content records, having read nothing. */
    private const val NAMED_BY_PATH = "named"

    /** Appended to the key of a `Class-Path` row resolved against the naming entry's real path; no token holds a space. */
    private const val REAL_PATH = " (real path)"

    /** What a classpath entry that does not exist records. */
    private const val ABSENT = "absent"

    /** Layouts under the Gradle user home whose paths name what they hold: the module cache, by each file's SHA-1. */
    private val NAMED_LAYOUTS = listOf(
        Regex("^caches/modules-2/"),
    )

    /** A file's bytes, or a directory's files by relative path and bytes; [ABSENT] when neither. */
    private fun wholeDigest(entry: File): String = runCatching {
        when {
            entry.isFile -> entry.inputStream().use(::sha256)
            entry.isDirectory -> checkNotNull(directoryDigest(entry) { false })
            else -> ABSENT
        }
    }.getOrDefault(UNREADABLE)

    /** Whether [file] is an archive by its name. */
    internal fun namesAnArchive(file: File): Boolean = ARCHIVE_SUFFIXES.any(file.name::endsWith)

    /** The digest of [file]'s bytes; throws when it cannot be read. */
    internal fun bytesOf(file: File): String = file.inputStream().use(::sha256)

    internal fun digestOf(lines: List<String>): String = sha256(ByteArrayInputStream(lines.joinToString("\n").toByteArray()))

    /**
     * As [wholeDigest], but a jar by each entry's name and bytes, never its entry timestamps: a jar
     * made again has others. The entries of directories count, since a package scan or
     * `getResource("a/b/")` finds a directory only by its entry. One a transform wrote
     * ([transformed]) is read as a jar whatever it is called, as the JVM opens it.
     */
    internal fun contentDigest(entry: File, transformed: Boolean = false): String {
        if (!entry.isFile || !(transformed || entry.name.endsWith(".jar") || entry.name.endsWith(".zip"))) return wholeDigest(entry)
        return entriesDigest(entry, transformed)
    }

    /** An archive by each entry's name and bytes; by its own bytes when no zip reader opens it. */
    private fun entriesDigest(entry: File, transformed: Boolean = false): String {
        return runCatching {
            JarFile(entry, false).use { zip ->
                val lines = zip.entries().asSequence().sortedBy { it.name }
                    .map { "${it.name}\u0000${zip.getInputStream(it).use(::sha256)}" }.toList()
                sha256(ByteArrayInputStream(lines.joinToString("\n").toByteArray()))
            }
        }.getOrElse {
            // A file the JVM puts on a class path though no zip reader opens it, such as an empty jar.
            wholeDigest(entry)
        }
    }

    /**
     * A directory's files by relative path and bytes. Null once [overBudget] says so; it is asked
     * per file while the tree is listed, before anything is read. Throws when a directory in it
     * cannot be listed or a file cannot be read: either may hold anything.
     */
    private fun directoryDigest(directory: File, overBudget: () -> Boolean): String? {
        val found = mutableListOf<Pair<String, File>>()
        for (file in directory.walkTopDown().onFail { _, failure -> throw failure }.filter { it.isFile }) {
            if (overBudget()) return null
            found += file.relativeTo(directory).invariantSeparatorsPath to file
        }
        val lines = found.sortedBy { it.first }
            .map { (relative, file) -> "$relative\u0000${file.inputStream().use(::sha256)}" }
        return sha256(ByteArrayInputStream(lines.joinToString("\n").toByteArray()))
    }

    /**
     * As [directoryDigest] with each jar by its entries, for a directory a `Class-Path` names:
     * [UNREADABLE] when a directory in it cannot be listed or a file cannot be read. Null once
     * [overBudget] says so; it is asked per file while the tree is listed, before anything is read.
     */
    private fun namedDirectoryDigest(directory: File, overBudget: () -> Boolean): String? {
        val found = mutableListOf<Pair<String, File>>()
        val stack = ArrayDeque(listOf(directory))
        while (stack.isNotEmpty()) {
            // A directory that cannot be listed may hold anything.
            val listed = stack.removeLast().listFiles() ?: return UNREADABLE
            for (file in listed) {
                if (file.isDirectory) {
                    stack.addLast(file)
                } else if (file.isFile) {
                    if (overBudget()) return null
                    found += file.relativeTo(directory).invariantSeparatorsPath to file
                }
            }
        }
        val lines = found.sortedBy { it.first }.map { (relative, file) ->
            val digest = contentDigest(file)
            if (digest == UNREADABLE) return UNREADABLE
            "$relative\u0000$digest"
        }
        return sha256(ByteArrayInputStream(lines.joinToString("\n").toByteArray()))
    }

    /**
     * Gradle's module cache, whose paths name their content: by where it lies, under
     * [gradleUserHome] or the read-only cache `GRADLE_RO_DEP_CACHE` names, since any other
     * directory may spell its path alike.
     */
    private fun inModuleCache(file: File, gradleUserHome: File?) =
        gradleUserHome != null && file.startsWith(File(gradleUserHome.absoluteFile.normalize(), "caches/modules-2")) ||
            readOnlyModuleCache()?.let(file::startsWith) == true

    /**
     * The module cache of the read-only dependency cache [root] names (`GRADLE_RO_DEP_CACHE`), laid
     * out as the Gradle user home's `caches/modules-2`; null when it names none.
     */
    fun readOnlyModuleCache(root: String? = System.getenv("GRADLE_RO_DEP_CACHE")): File? =
        root?.takeIf(String::isNotEmpty)?.let { File(File(it).absoluteFile.normalize(), "modules-2") }

    /**
     * The digest of the one file [key] names, as [walk] digests it: a path relative to [rootDir], or
     * `<jar>!/<entry>`, [EXPOSED_SUFFIX] kept; an archive whole by its entries. Null when there is
     * no such file or entry, [UNREADABLE] for a directory and for one that cannot be read.
     */
    fun digestAt(rootDir: File, key: String, text: TrackedText): String? {
        val path = key.removeSuffix(EXPOSED_SUFFIX)
        val file = File(rootDir, path.substringBefore("!/"))
        if (!file.exists()) return null
        if (!file.isFile) return UNREADABLE
        val name = path.substringAfter("!/", "")
        if (name.isEmpty()) return runCatching {
            if (ARCHIVE_SUFFIXES.any(file.name::endsWith)) entriesDigest(file) else digestOf(file::inputStream, path, text)
        }.getOrDefault(UNREADABLE)
        return runCatching {
            JarFile(file, false).use { zip ->
                val entry = zip.getEntry(name) ?: return null
                when {
                    key.endsWith(EXPOSED_SUFFIX) -> exposed(zip.getInputStream(entry).use { it.readBytes() })
                    name == JarFile.MANIFEST_NAME -> zip.getInputStream(entry).use(::sha256)
                    else -> digestOf({ zip.getInputStream(entry) }, name, text)
                }
            }
        }.getOrDefault(UNREADABLE)
    }

    private fun budgetSpent(maxFiles: Int) =
        Walk.Refused("the build-produced files on the classpath exceed the $maxFiles-file budget")

    private fun pathOf(rootDir: File, file: File): String =
        runCatching { rootDir.absoluteFile.toPath().relativize(file.absoluteFile.toPath()).toString() }
            .getOrDefault(file.absolutePath)
            .replace(File.separatorChar, '/')

    /**
     * The digest of what [open] reads: its `\n` form when [text] vouches for it as a copy of a
     * tracked file at a path ending with [relative], else its bytes. A class file, or one too large
     * to hold, is only ever digested by its bytes.
     */
    private fun digestOf(open: () -> java.io.InputStream, relative: String, text: TrackedText): String {
        if (relative.endsWith(".class")) return open().use(::sha256)
        val bytes = open().use { it.readNBytes(TEXT_CAP + 1) }
        if (bytes.size > TEXT_CAP) return open().use(::sha256)
        // A lookup that fails only costs the exemption, never the file's digest.
        return runCatching { text.digest(bytes, relative) }.getOrNull() ?: sha256(ByteArrayInputStream(bytes))
    }

    private fun sha256(input: java.io.InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private const val NAMED = 5

    const val MAX_FILES = 200_000

    /** The largest file read whole to look for line endings to normalise. */
    private const val TEXT_CAP = 8 * 1024 * 1024
}
