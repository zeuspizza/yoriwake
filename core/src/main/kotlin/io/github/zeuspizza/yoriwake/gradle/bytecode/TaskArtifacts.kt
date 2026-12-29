package io.github.zeuspizza.yoriwake.gradle.bytecode

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.change.RealPlace
import io.github.zeuspizza.yoriwake.gradle.facts.anyCase
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.Optional
import java.util.zip.ZipFile

/** What the inline scan found, or why it refused to answer. A refusal always names its cause. */
internal sealed interface InlineScan {
    /** The classes that inline one of the changed sources. Empty means none, and is a fact. */
    data class Found(val classes: Set<String>) : InlineScan

    /**
     * The scan did not finish, so nothing may be deselected on its strength. [kind] says which
     * remedy could help; [reason] names the file, directory or build it happened to.
     */
    data class Refused(val reason: String, val kind: Kind) : InlineScan

    /** Which refusal this is, in a form nothing has to substring-match English to read. */
    enum class Kind {
        /** There is no own output directory and no own jar: the scan could not start. */
        NOTHING_TO_SCAN,

        /** A classpath directory holds classes and is nobody's module output, so it was not walked. */
        UNACCOUNTED_OUTPUT,

        /** A class, entry or jar could not be read, was over a cap, or the file budget ran out. */
        INCOMPLETE,

        /** The walk completed, but the output holds Kotlin and no class carries an SMAP. */
        SMAP_ABSENT,

        /**
         * The classpath could not be resolved, so the scan never began. A fact about the caller:
         * Gradle will not resolve an entry mapped from a transform task (Android unit tests) before
         * that task has run, and `yoriwakeAudit` runs no tasks.
         */
        CLASSPATH_UNRESOLVED,
    }
}

/**
 * Runs an inline scan and says whether resolving the classpath or scanning it failed: the two have
 * unrelated remedies, and a selecting build resolves the classpath only after its producers ran.
 */
internal fun scanOrExplain(
    resolve: () -> TaskArtifacts,
    scan: (TaskArtifacts) -> InlineScan,
): InlineScan = runCatching(resolve).fold(
    onSuccess = { artifacts ->
        runCatching { scan(artifacts) }.getOrElse { problem ->
            InlineScan.Refused(
                "the scan threw ${problem::class.java.name}" +
                    (problem.message?.let { ": $it" } ?: " with no message"),
                InlineScan.Kind.INCOMPLETE,
            )
        }
    },
    onFailure = { problem ->
        InlineScan.Refused(
            "the classpath could not be resolved here: ${problem::class.java.name}" +
                (problem.message?.let { ": $it" } ?: " with no message"),
            InlineScan.Kind.CLASSPATH_UNRESOLVED,
        )
    },
)

/** The newest class-file major version among a task's own classes, and the first class at it. */
internal data class ClassFileVersions(val maxMajor: Int, val firstAtMax: String)

/**
 * Why a bounded walk over this build's own classes stopped. [budgetSpent] is separate because a
 * budget is a number somebody can raise, and everything else is a file somebody has to look at.
 */
internal data class WalkStop(val reason: String, val budgetSpent: Boolean = false)

/**
 * Every class of this build's own output, digested -- or why the walk could not finish. Kept apart
 * from an empty map: reading a class absent from an unfinished walk as "unchanged" would narrow.
 */
internal sealed interface DigestScan {
    /** Complete. Every class of the own output is in [digests]. */
    data class Found(val digests: Map<String, String>, val counts: Counts) : DigestScan

    /** Incomplete, so nothing may be concluded from a name's presence or absence in it. */
    data class Refused(val reason: String, val kind: Kind, val counts: Counts) : DigestScan

    enum class Kind {
        /** There is no own output directory and no own jar: the walk could not start. */
        NOTHING_TO_SCAN,

        /** A classpath directory holds classes and is nobody's module output, so it was not walked. */
        UNACCOUNTED_OUTPUT,

        /** A class file could not be read, or its bytecode could not be understood. */
        UNREADABLE,

        /** The file budget ran out, so an unknown number of classes were never reached. */
        BUDGET_SPENT,
    }

    /** What the walk did before it stopped. No budget-skipped count: nobody knows that number. */
    data class Counts(val considered: Int = 0, val digested: Int = 0, val unreadable: Int = 0)
}

/**
 * The compiled classes and readable resources of a test task, as files on disk.
 *
 * Everything here answers null or false rather than throwing. This runs inside someone else's build,
 * and a question it cannot answer must degrade into a full run, never into a failure.
 */
internal class TaskArtifacts(
    classpath: Collection<File>,
    private val moduleBuildDirs: Collection<String>,
    /** This task's own compiled test classes: `Test.testClassesDirs` on Gradle, the test output on Maven. */
    private val testOutputs: Collection<File> = emptyList(),
    /** The file budget the own-classes walk stops at; a parameter so tests can make it fire. */
    private val maxFiles: Int = MAX_FILES,
    /**
     * Each module directory's build directory, relative to the repository root when it lies inside
     * it and absolute otherwise, with forward slashes. Read only under [Naming.CLASS_SOURCE].
     */
    private val moduleBuildDir: Map<String, String> = emptyMap(),
) {

    private val directories = classpath.filter(File::isDirectory)

    /** What the path of each module's output starts with, in any letter case ([anyCase]). */
    private val ownPrefixes = moduleBuildDirs.map { anyCase(it + File.separator) }

    private val jars = classpath.filter { it.isFile && it.name.endsWith(".jar") }

    /** The jars of this build's own modules on the classpath. */
    val ownJars = jars.filter(::isOwnOutput)

    // Dependencies can name an application class too (a service file, a Jackson registration).
    // They are read under MAX_SCAN_BYTES, and anything not found when it runs out counts as named.
    private val otherJars = jars - ownJars.toSet()

    private val buildDirPaths = moduleBuildDirs.map { it.replace(File.separatorChar, '/') }

    /** Each module build directory's part below [moduleDir] (`out` for `<root>/beta/out`). */
    private fun buildDirsBelow(moduleDir: String): List<String> =
        buildDirPaths.mapNotNull { dir -> dir.substringAfterLast("/$moduleDir/", "").ifEmpty { null } }

    /**
     * What names [moduleDir]'s build directory wherever it lies: each trailing part of its path of
     * two or more segments, or its name alone when it is one directory below the root. A single
     * name there can only keep that module's sources.
     */
    private fun buildDirForms(moduleDir: String): List<String> {
        val dir = moduleBuildDir[moduleDir] ?: return emptyList()
        val parts = dir.split('/').filter { it.isNotEmpty() }
        return if (parts.size == 1 && !dir.startsWith("/")) parts else (2..parts.size).map { parts.takeLast(it).joinToString("/") }
    }

    /**
     * Every compiled class a changed source file produced, nested and file classes included, since
     * the file is judged as a whole, and each multi-release variant of them under its binary name.
     * Null when nothing could be searched: a refusal, not "none".
     */
    fun classesFor(prefix: String): List<Pair<String, ByteArray>>? =
        compiled.getOrPut(prefix) { Optional.ofNullable(findClassesFor(prefix)) }.orElse(null)

    /** Memoised: the test-output rule and the absence rule ask about the same prefix. */
    private val compiled = mutableMapOf<String, Optional<List<Pair<String, ByteArray>>>>()

    private fun findClassesFor(prefix: String): List<Pair<String, ByteArray>>? {
        if (directories.isEmpty() && ownJars.isEmpty()) {
            return null
        }
        val binary = prefix.replace('.', '/')
        val packageDir = binary.substringBeforeLast('/', "")
        val simpleName = binary.substringAfterLast('/')
        val found = mutableListOf<Pair<String, ByteArray>>()
        for (dir in directories.flatMap { packageDirs(it, packageDir) }) {
            for (candidate in dir.listFiles().orEmpty()) {
                if (candidate.isFile && candidate.name.endsWith(".class") && declaredBy(candidate.name, simpleName)) {
                    val bytes = runCatching { candidate.readBytes() }.getOrNull() ?: return null
                    val name = (if (packageDir.isEmpty()) "" else packageDir.replace('/', '.') + ".") +
                        candidate.name.removeSuffix(".class")
                    found += name to bytes
                }
            }
        }
        // A module that packages its output as a jar has no classes directory for the walk above.
        ownJars.forEach { jar -> found += classesInJar(jar, packageDir, simpleName) }
        return found
    }


    /**
     * The binary names of the classes one source file compiled to: those in [packageName]'s
     * directory of the outputs under [buildDir], class directories and own jars alike, whose
     * `SourceFile` is [fileName]. Null when no output under [buildDir] is on the classpath or a
     * class there could not be read: a refusal, not "none". For a Scala file a class there that names
     * no source is one too: nothing else would name the file's class.
     */
    fun classesCompiledFrom(buildDir: String, packageName: String, fileName: String): List<String>? =
        classFilesCompiledFrom(buildDir, packageName, fileName)?.map { it.first }?.distinct()?.sorted()

    /** The classes [classesCompiledFrom] names, each with its bytes: more than one where the outputs hold it as different ones. */
    fun classFilesCompiledFrom(buildDir: String, packageName: String, fileName: String): List<Pair<String, ByteArray>>? = runCatching {
        val beneath = anyCase(buildDir.trimEnd(File.separatorChar) + File.separator)
        val below = { file: File -> anyCase(file.absolutePath).startsWith(beneath) }
        val roots = (directories + testOutputs).filter { it.isDirectory && below(it) }.distinct()
        val jars = ownJars.filter(below)
        if (roots.isEmpty() && jars.isEmpty()) return null
        val packageDir = packageName.replace('.', '/')
        val prefix = if (packageName.isEmpty()) "" else "$packageName."
        val found = mutableListOf<Pair<String, ByteArray>>()
        for (root in roots) {
            for (dir in packageDirs(root, packageDir)) {
                for (candidate in dir.listFiles().orEmpty()) {
                    if (!candidate.isFile || !candidate.name.endsWith(".class")) continue
                    val bytes = candidate.readBytes()
                    val source = sourceFileOf(bytes) ?: return null
                    if (source.isEmpty() && fileName.endsWith(".scala")) return null
                    if (source == fileName) found += prefix + candidate.name.removeSuffix(".class") to bytes
                }
            }
        }
        for (jar in jars) {
            ZipFile(jar).use { zip ->
                for (entry in zip.entries()) {
                    val name = entry.name.replace(VERSIONED_ENTRY, "")
                    if (entry.isDirectory || !name.endsWith(".class") || name.substringBeforeLast('/', "") != packageDir) continue
                    val bytes = zip.getInputStream(entry).use { it.readBytes() }
                    val source = sourceFileOf(bytes) ?: return null
                    if (source.isEmpty() && fileName.endsWith(".scala")) return null
                    if (source == fileName) found += name.removeSuffix(".class").replace('/', '.') to bytes
                }
            }
        }
        found
    }.getOrNull()

    /**
     * The binary names of the classes one source file compiled to anywhere under [buildDir], on this
     * task's classpath or not: in [packageName]'s directory of each class directory there whose
     * `SourceFile` is [fileName]. Null when none is found or a class there could not be read: the
     * file may not be compiled yet, which is not an absence. A Scala file is refused as in
     * [classesCompiledFrom].
     */
    fun classesCompiledUnder(buildDir: String, packageName: String, fileName: String): List<String>? = runCatching {
        val base = File(buildDir)
        if (!base.isDirectory) return null
        val packageDir = packageName.replace('.', '/')
        val prefix = if (packageName.isEmpty()) "" else "$packageName."
        val found = sortedSetOf<String>()
        base.walkTopDown().maxDepth(CLASS_ROOT_DEPTH).filter(File::isDirectory).forEach { root ->
            for (dir in packageDirs(root, packageDir)) {
                for (candidate in dir.listFiles().orEmpty()) {
                    if (!candidate.isFile || !candidate.name.endsWith(".class")) continue
                    val source = sourceFileOf(candidate.readBytes()) ?: return null
                    if (source.isEmpty() && fileName.endsWith(".scala")) return null
                    if (source == fileName) found += prefix + candidate.name.removeSuffix(".class")
                }
            }
        }
        found.toList().ifEmpty { null }
    }.getOrNull()

    /**
     * Which of [names] (binary class names) some entry of the classpath carries: a class directory,
     * this task's test output, or any jar, a library's included, versioned entries too. A directory's
     * versioned entry counts: a directory is no multi-release jar, but a jar built from it, or the
     * versioned directory itself handed to the test JVM, loads it. Null when an entry could not be read.
     */
    fun carried(names: Collection<String>): Set<String>? = runCatching {
        val entries = names.associateBy { it.replace('.', '/') + ".class" }
        val found = mutableSetOf<String>()
        for (root in (directories + testOutputs).distinct()) {
            val bases = packageDirs(root, "")
            entries.forEach { (entry, name) -> if (bases.any { File(it, entry).isFile }) found += name }
        }
        for (jar in jars) {
            ZipFile(jar).use { zip ->
                for (entry in zip.entries()) {
                    val path = entry.name.replace(VERSIONED_ENTRY, "")
                    entries[path]?.let { found += it }
                }
            }
        }
        found
    }.getOrNull()

    /** A class's `SourceFile` attribute; "" when it has none, null when the bytes cannot be read. */
    fun sourceFileOf(bytes: ByteArray): String? = runCatching {
        var source = ""
        ClassReader(bytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitSource(file: String?, debug: String?) { source = file.orEmpty() }
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES,
        )
        source
    }.getOrNull()

    private fun classesInJar(jar: File, packageDir: String, simpleName: String): List<Pair<String, ByteArray>> =
        runCatching {
            ZipFile(jar).use { zip ->
                zip.entries().asSequence()
                    .filter { entry ->
                        val path = entry.name.replace(VERSIONED_ENTRY, "")
                        !entry.isDirectory && path.endsWith(".class") &&
                            path.substringBeforeLast('/', "") == packageDir &&
                            declaredBy(path.substringAfterLast('/'), simpleName)
                    }
                    .map { entry -> binaryNameOf(entry.name) to zip.getInputStream(entry).use { it.readBytes() } }
                    .toList()
            }
        }.getOrDefault(emptyList())

    /** Which strings in a class count as naming a path; see [pathsNamedInClasses]. */
    enum class Naming {
        /** The path and its file name: a directory name such as `docs` is in too many classes. */
        FILE_NAME,

        /** The path, its file name, and every ancestor directory, whole or by its last name. */
        ANCESTORS,

        /**
         * For a Java, Kotlin, Groovy or Scala source: the path, an ancestor directory, a part from its module's
         * name on, a trailing part ending in its file name, its module's `build` or `target`, or
         * that module's build directory wherever it lies, each of two or more segments except a build
         * directory one level below the root, which is named alone ([buildDirForms]). A single name
         * such as `java`, a package root or `Thing.java` is in almost every class, and a class's own
         * name holds no `.java`.
         */
        CLASS_SOURCE,
    }

    /**
     * Which of these repository paths any compiled class on the classpath can name; a test can only
     * read a file it can name. [naming] says what counts as naming one; an ancestor counts for paths
     * assembled at runtime. Known limit: a test that walks the repository from its root names
     * nothing, and under [Naming.CLASS_SOURCE] neither does one that joins single names. [looseIn]
     * gives the module directory of a path outside that module's `src`; see [needles]. With [ignoringCase]
     * the file's name, alone or with directories before it, counts in any letter case, a class's `straße.md`
     * for `STRASSE.md` too; one without a
     * dot, such as `VERSION`, only as a string constant or the end of one, since `getVersion` holds it.
     * So does a directory of two or more names that names the path, such as its module's `lib/build`,
     * before a `/` or as that end.
     */
    fun pathsNamedInClasses(
        paths: Collection<String>,
        naming: Naming = Naming.ANCESTORS,
        ignoringCase: Boolean = false,
        looseIn: (path: String) -> String? = { null },
    ): Set<String> {
        if (paths.isEmpty()) {
            return emptySet()
        }
        // Nothing to search means every path is named: an empty answer would license a skip.
        if (directories.isEmpty() && ownJars.isEmpty()) {
            return paths.toSet()
        }
        // A non-ASCII path counts as named: class files hold modified UTF-8, so its bytes vary.
        val unsearchable = paths.filterTo(mutableSetOf()) { path -> path.any { it.code > 127 } }
        val textsByPath = (paths - unsearchable).associateWith { path -> needles(path, naming, looseIn(path)).filter { it.isNotEmpty() } }
        val needlesByPath = textsByPath.mapValues { (_, texts) -> texts.map { it.toByteArray(Charsets.ISO_8859_1) } }
        fun small(texts: List<String>) = texts.map { text -> text.toByteArray(Charsets.ISO_8859_1).also(::lowerCase) }
        // The file's name and what leads to it anywhere: `core/build` in any case is in every class `BuildX` of a package `core`.
        val inAnyCase = if (!ignoringCase) emptyMap() else textsByPath.mapValues { (path, texts) ->
            val (anywhere, directories) = texts.partition { it.endsWith(path.substringAfterLast('/')) || "/src" in it }
            AnyCase(small(anywhere), small(directories.filter { '/' in it }))
        }
        if (needlesByPath.isEmpty()) {
            return unsearchable
        }
        val found = mutableSetOf<String>()
        directories.forEach { root -> searchClasses(root, needlesByPath, found, inAnyCase) }
        // Without own jars, a module that packages its classes could vouch for no path.
        ownJars.forEach { jar ->
            searchJarEntries(jar, needlesByPath.keys, found, { it.endsWith(".class") }) { bytes, hits ->
                matchPaths(bytes, needlesByPath, hits, inAnyCase)
            }
        }
        return found + unsearchable
    }

    /**
     * The strings that name [path] under [naming]; see [Naming]. [looseIn] is its module's directory
     * when it lies outside the module's `src`, whose name then starts the module's part of the path;
     * a test can also list that directory whole (`../beta`), with the file right in it.
     */
    internal fun needles(path: String, naming: Naming, looseIn: String? = null): Set<String> {
        if (naming == Naming.CLASS_SOURCE) {
            val segments = path.split('/')
            val forms = mutableSetOf(path)
            (2 until segments.size).flatMapTo(forms) { n ->
                listOf(segments.take(n).joinToString("/"), segments.takeLast(n).joinToString("/"))
            }
            // From the module's own name on, as `../beta/src/main/java` names a nested module, and
            // its build output, which a test can read by path without depending on the module.
            fun fromModule(src: Int) {
                (src until segments.size).mapTo(forms) { end -> segments.subList(src - 1, end + 1).joinToString("/") }
                val moduleDir = segments.subList(0, src).joinToString("/")
                // A build directory the module sets itself (`out`) is read by path like the default.
                val below = listOf("build", "target") + buildDirsBelow(moduleDir)
                listOf(moduleDir, segments[src - 1]).forEach { module ->
                    below.forEach { forms += "$module/$it" }
                }
                // One set outside the module (`<root>/build/beta`) holds none of the forms above.
                forms += buildDirForms(moduleDir)
            }
            // Every `src` counts: a module kept under a directory named `src` has two.
            segments.indices.filter { it > 0 && segments[it] == "src" }.forEach { src -> fromModule(src) }
            if (looseIn != null) {
                fromModule(looseIn.split('/').size)
                forms += "../" + looseIn.substringAfterLast('/')
            }
            return forms
        }
        val forms = mutableSetOf(path, path.substringAfterLast('/'))
        var parent = if (naming == Naming.ANCESTORS) path.substringBeforeLast('/', "") else ""
        while (parent.isNotEmpty()) {
            forms += parent
            forms += parent.substringAfterLast('/')
            parent = parent.substringBeforeLast('/', "")
        }
        return forms
    }

    /** What names a path in any letter case, in small letters: [anywhere], or as the [directories] of a longer path. */
    private class AnyCase(val anywhere: List<ByteArray>, val directories: List<ByteArray>)

    private fun searchClasses(
        root: File,
        needlesByPath: Map<String, List<ByteArray>>,
        found: MutableSet<String>,
        /** What names each path in any letter case, in small letters; none where case is told apart. */
        inAnyCase: Map<String, AnyCase>,
    ) {
        val stack = ArrayDeque(listOf(root))
        var visited = 0
        while (stack.isNotEmpty()) {
            if (found.size == needlesByPath.size) return
            val current = stack.removeLast()
            if (visited > MAX_FILES) {
                found += needlesByPath.keys
                return
            }
            val entries = current.listFiles() ?: continue
            // Counted per file, not per directory, or the budget guard almost never fires.
            visited += entries.size
            entries.forEach { entry ->
                when {
                    entry.isDirectory -> stack.addLast(entry)
                    !entry.name.endsWith(".class") -> Unit
                    // Too big to read is not "the name is not in it".
                    entry.length() > MAX_RESOURCE_BYTES -> found += needlesByPath.keys
                    else -> matchPaths(runCatching { entry.readBytes() }.getOrNull(), needlesByPath, found, inAnyCase)
                }
            }
        }
    }

    /**
     * Whether any compiled class other than this prefix's own, or any resource, holds its name, in
     * binary or internal form: a reference, a descriptor, an annotation value or a string handed to
     * `Class.forName`. Anything that cannot be searched to the end counts as naming it.
     */
    fun namedOutsideItself(prefix: String): Boolean {
        val own = classesFor(prefix)?.mapTo(mutableSetOf()) { (name, _) -> name.replace('.', '/') + ".class" }
            ?: return true
        val internal = prefix.replace('.', '/')
        val needles = listOf(internal, prefix).map { it.toByteArray(Charsets.ISO_8859_1) }
        if (prefix.any { it.code > 127 }) return true
        var visited = 0
        for (root in directories) {
            val stack = ArrayDeque(listOf(root))
            while (stack.isNotEmpty()) {
                val current = stack.removeLast()
                val entries = current.listFiles() ?: continue
                visited += entries.size
                if (visited > maxFiles) return true
                for (entry in entries) {
                    when {
                        entry.isDirectory -> stack.addLast(entry)
                        !entry.name.endsWith(".class") -> Unit
                        entry.relativeTo(root).invariantSeparatorsPath in own -> Unit
                        entry.length() > MAX_RESOURCE_BYTES -> return true
                        else -> {
                            val bytes = runCatching { entry.readBytes() }.getOrNull() ?: return true
                            if (needles.any { contains(bytes, it) }) return true
                        }
                    }
                }
            }
        }
        for (jar in ownJars) {
            val hit = runCatching {
                ZipFile(jar).use { zip ->
                    zip.entries().asSequence().any { entry ->
                        !entry.isDirectory && entry.name.endsWith(".class") && entry.name !in own &&
                            (entry.size > MAX_RESOURCE_BYTES ||
                                zip.getInputStream(entry).use { it.readBytes() }.let { bytes -> needles.any { contains(bytes, it) } })
                    }
                }
            }.getOrElse { true }
            if (hit) return true
        }
        return namedInResources(listOf(prefix, internal)).isNotEmpty()
    }

    /** The output directories and own jars that hold the class [name]; empty when one could not be read. */
    fun outputsHolding(name: String): List<File> = runCatching {
        val packageDir = name.substringBeforeLast('.', "").replace('.', '/')
        val file = name.substringAfterLast('.') + ".class"
        directories.filter { root -> packageDirs(root, packageDir).any { File(it, file).isFile } } +
            ownJars.filter { jar -> name in classNamesOf(jar) }
    }.getOrDefault(emptyList())

    /** Read once: every own jar is asked for each new class that is judged by its absence. */
    private fun classNamesOf(jar: File): Set<String> = jarClasses.getOrPut(jar) {
        ZipFile(jar).use { zip -> zip.entries().asSequence().filter { it.name.endsWith(".class") }.mapTo(HashSet()) { binaryNameOf(it.name) } }
    }

    private val jarClasses = mutableMapOf<File, Set<String>>()

    /**
     * Whether in every output directory and own jar that holds [name], versioned directories apart, some
     * class of the same package that satisfies [witness] sits beside it. False when nothing holds it.
     */
    fun sitsBesideAnother(name: String, witness: (String) -> Boolean): Boolean = runCatching {
        val packageDir = name.substringBeforeLast('.', "").replace('.', '/')
        val file = name.substringAfterLast('.') + ".class"
        val packageName = if (packageDir.isEmpty()) "" else packageDir.replace('/', '.') + "."
        val beside = mutableListOf<List<String>>()
        for (dir in directories.flatMap { packageDirs(it, packageDir) }) {
            if (File(dir, file).isFile) beside += dir.list().orEmpty().toList()
        }
        for (jar in ownJars) {
            ZipFile(jar).use { zip ->
                zip.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }
                    .groupBy({ it.substringBeforeLast('/', "") }, { it.substringAfterLast('/') })
                    .filterKeys { it.replace(VERSIONED_PACKAGE, "") == packageDir }
                    .values.filterTo(beside) { file in it }
            }
        }
        beside.isNotEmpty() && beside.all { siblings ->
            siblings.any { it != file && it.endsWith(".class") && witness(packageName + it.removeSuffix(".class")) }
        }
    }.getOrDefault(false)

    /** What a new source file could be written down as: its [classes], and its class and source [files] (`New.class`, `New.java`). */
    class Mention(val classes: Set<String>, val files: Set<String>) {
        private val qualified = classes + classes.map { it.replace('.', '/') }

        /** Every form, for a text in which any occurrence counts. */
        val forms: Set<String> = qualified + files

        /** The last word of each form, by which a text is ruled out before [isIn] is asked. */
        val words: Set<String> = (classes + files.map { it.substringBeforeLast('.') }).mapTo(mutableSetOf()) { WORD.findAll(it).lastOrNull()?.value.orEmpty() }

        private val whole = qualified.map { Regex(Regex.escape(it) + "(?!$LETTER)") } + files.map { Regex("(?<!$LETTER)" + Regex.escape(it)) }

        /** Whether [text] holds a form as a whole name: most class names begin or end another. */
        fun isIn(text: String): Boolean = whole.any { it.containsMatchIn(text) }
    }

    /**
     * Of [mentions], each written down in this build's own output, with where: a string of a compiled
     * class for which [changed] is false, or a resource's path or content. The name of a class's own
     * source file is not a mention. What cannot be searched to the end counts as a mention of every one.
     */
    fun mentionsOutside(mentions: Map<String, Mention>, changed: (String) -> Boolean): Map<String, String> {
        val found = mutableMapOf<String, String>()
        mentions.filterValues { mention -> mention.forms.any { form -> form.any { it.code > 127 } } }
            .keys.associateWithTo(found) { "its name is not ASCII, so where it is written down cannot be told" }
        fun unsearched(what: String) = (mentions.keys - found.keys).associateWithTo(found) { "$what could not be searched for its name" }
        val needles = mentions.mapValues { (_, mention) -> mention.forms.flatMap { form -> OWN_RESOURCE_CHARSETS.map { form.toByteArray(it) } } }
        fun search(path: String, size: Long, read: () -> ByteArray) {
            val left = mentions - found.keys
            if (left.isEmpty()) return
            if (size > MAX_RESOURCE_BYTES) {
                unsearched(path)
            } else if (!path.endsWith(".class")) {
                val bytes = read()
                left.filter { (key, mention) -> mention.forms.any(path::contains) || needles.getValue(key).any { contains(bytes, it) } }
                    .keys.associateWithTo(found) { "$path names it" }
            } else if (!changed(path.replace(VERSIONED_ENTRY, "").removeSuffix(".class").replace('/', '.'))) {
                mentionsIn(read(), left).associateWithTo(found) { "$path names it" }
            }
        }
        var visited = 0
        for (root in directories) {
            val stack = ArrayDeque(listOf(root))
            while (stack.isNotEmpty() && found.size < mentions.size) {
                val directory = stack.removeLast()
                val entries = directory.listFiles()
                visited += entries?.size ?: 0
                if (entries == null || visited > maxFiles) return found.also { unsearched(directory.path) }
                for (entry in entries) {
                    if (entry.isDirectory) stack.addLast(entry)
                    else runCatching { search(entry.relativeTo(root).invariantSeparatorsPath, entry.length(), entry::readBytes) }.onFailure { unsearched(entry.path) }
                }
            }
        }
        for (jar in ownJars) {
            runCatching {
                ZipFile(jar).use { zip ->
                    for (entry in zip.entries()) {
                        if (!entry.isDirectory) search(entry.name, entry.size) { zip.getInputStream(entry).use { it.readBytes() } }
                    }
                }
            }.onFailure { unsearched(jar.path) }
        }
        return found
    }

    /** The keys of [mentions] a UTF-8 entry of the class's constant pool holds: literals, annotation values and descriptors alike. */
    private fun mentionsIn(bytes: ByteArray, mentions: Map<String, Mention>): Set<String> {
        val byWord = mutableMapOf<String, MutableList<String>>()
        mentions.forEach { (key, mention) -> mention.words.forEach { byWord.getOrPut(it) { mutableListOf() } += key } }
        val reader = ClassReader(bytes)
        val found = mutableSetOf<String>()
        for (index in 1 until reader.itemCount) {
            val offset = reader.getItem(index)
            if (offset == 0 || bytes[offset - 1].toInt() != UTF8_ENTRY) continue
            val text = String(bytes, offset + 2, reader.readUnsignedShort(offset), Charsets.UTF_8)
            // A form with no word in it, such as `$`, is asked for in every text.
            val asked = WORD.findAll(text).flatMapTo(byWord[""].orEmpty().toMutableSet()) { byWord[it.value].orEmpty() }
            val named = asked.filter { mentions.getValue(it).isIn(text) }
            if (named.isEmpty()) continue
            val literal = (1 until reader.itemCount).any { other ->
                reader.getItem(other).let { it != 0 && bytes[it - 1].toInt() == STRING_ENTRY && reader.readUnsignedShort(it) == index }
            }
            if (literal || text != sourceFileOf(bytes)) found += named
        }
        return found
    }

    /** Whether [file] is an entry of the classpath or lies in a directory of it. */
    fun onClasspath(file: File): Boolean = runCatching {
        val path = RealPlace.of(file).toPath()
        realEntries.any(path::startsWith)
    }.getOrDefault(false)

    /** The entries of the classpath once links are followed, resolved once for the thousands of files asked about. */
    private val realEntries by lazy { (directories + jars).mapNotNull { runCatching { RealPlace.of(it).toPath() }.getOrNull() } }

    /**
     * The library on this task's classpath that runs code in child JVMs the agent cannot see, which
     * the absence rule would call untested, or null. Only Gradle TestKit and the libraries that fork
     * a Maven build are detected; the general case is a README known limit.
     */
    fun unobservedJvmRunner(): String? = UNOBSERVED_JVM_RUNNERS.firstOrNull { name -> jars.any { it.name.startsWith(name) } }
        ?: "gradle-testkit".takeIf { name -> directories.any { it.absolutePath.contains(name) } }

    /** Whether [unobservedJvmRunner] finds one. */
    fun runsCodeInUnobservedJvms(): Boolean = unobservedJvmRunner() != null

    /**
     * Whether every class this prefix compiles to lives in this task's own test output. Such a
     * class need not force: a test the map has never seen runs anyway. False when unanswerable.
     */
    fun onlyInTestOutput(classes: List<Pair<String, ByteArray>>?): Boolean {
        if (classes.isNullOrEmpty() || testOutputs.isEmpty()) {
            return false
        }
        // The separator matters: `build/classes/java/test` is a string prefix of
        // `build/classes/java/testFixtures`, whose classes must not count as this task's own.
        val roots = testOutputs.map { it.absolutePath.trimEnd(File.separatorChar) + File.separator }
        return classes.all { (name, _) -> locations(name).any { file -> roots.any(file::startsWith) } }
    }

    private fun locations(className: String): List<String> {
        val relative = className.replace('.', '/') + ".class"
        return directories.map { File(it, relative).absolutePath }
            .filter { File(it).isFile }
    }

    fun testOutputCount(): Int = testOutputs.count(File::isDirectory)

    /**
     * Which of these class names appear as text in any resource this task can read. A hit forces:
     * a `META-INF/services` entry or a YAML naming a class leaves no bytecode or coverage edge.
     * One pass over raw bytes for every name, since decoding every resource can exhaust the daemon.
     */
    fun namedInResources(names: Collection<String>): Set<String> {
        if (names.isEmpty()) {
            return emptySet()
        }
        val needles = names.associateWith { listOf(it.toByteArray(Charsets.ISO_8859_1)) }
        val found = namedInOwnResources(needles)
        val budget = longArrayOf(MAX_SCAN_BYTES)
        otherJars.forEach { jar ->
            if (found.size == needles.size) return found
            if (budget[0] <= 0) {
                found += needles.keys
                return found
            }
            searchJar(jar, needles, found, budget)
        }
        return found
    }

    /**
     * As [namedInResources], over this build's own output alone: for names no dependency can know,
     * such as a path in this repository. A name counts in ASCII or in UTF-16 of either byte order (a
     * file written with a byte order mark is big-endian after it), since a build's own task may
     * write the list of paths it needs; other encodings and compressed resources are not read.
     */
    fun namedInOwnResources(names: Collection<String>): Set<String> =
        if (names.isEmpty()) {
            emptySet()
        } else {
            namedInOwnResources(
                names.associateWith { name -> OWN_RESOURCE_CHARSETS.map { name.toByteArray(it) } },
            )
        }

    /**
     * Where in this build's own output each of [names] appears, as [namedInOwnResources] finds it:
     * a file under a classpath directory, or `<jar>!/<entry>` for an own jar's entry, absolute; a
     * name found nowhere is left out. Null when a hit could not be pinned to a location: a resource
     * too large or unreadable, an own jar that cannot be opened, or the search's budget spent.
     */
    fun ownResourceLocations(names: Collection<String>): Map<String, List<String>>? {
        if (names.isEmpty()) return emptyMap()
        val needles = names.associateWith { name -> OWN_RESOURCE_CHARSETS.map { name.toByteArray(it) } }
        val located = mutableMapOf<String, MutableList<String>>()
        fun scan(bytes: ByteArray, location: String) = needles.forEach { (name, forms) ->
            if (forms.any { contains(bytes, it) }) located.getOrPut(name) { mutableListOf() } += location
        }
        for (root in directories) {
            val stack = ArrayDeque(listOf(root))
            var visited = 0
            while (stack.isNotEmpty()) {
                val entries = stack.removeLast().listFiles() ?: continue
                visited += entries.size
                if (visited > MAX_FILES) return null
                for (entry in entries) {
                    when {
                        entry.isDirectory -> stack.addLast(entry)
                        entry.name.endsWith(".class") -> Unit
                        entry.length() > MAX_RESOURCE_BYTES -> return null
                        else -> scan(runCatching { entry.readBytes() }.getOrNull() ?: return null, entry.absolutePath)
                    }
                }
            }
        }
        for (jar in ownJars) {
            val zip = runCatching { ZipFile(jar) }.getOrNull() ?: return null
            zip.use {
                for (entry in zip.entries().asSequence()) {
                    if (entry.isDirectory || entry.name.endsWith(".class")) continue
                    if (entry.size > MAX_RESOURCE_BYTES) return null
                    val bytes = runCatching { zip.getInputStream(entry).use { it.readBytes() } }.getOrNull() ?: return null
                    scan(bytes, "${jar.absolutePath}!/${entry.name}")
                }
            }
        }
        return located
    }

    /**
     * Whether any of [files] holds one of [names] as [namedInOwnResources] reads text: absolute
     * paths, an archive's entry as `<archive>!/<entry>`. A directory, or a file or entry gone since,
     * holds nothing a test can read now; one too large or unreadable, or files past the scan
     * budget, count as holding them.
     */
    fun anyHolds(files: Collection<String>, names: Collection<String>): Boolean {
        val needles = names.flatMap { name -> OWN_RESOURCE_CHARSETS.map { name.toByteArray(it) } }
        var budget = MAX_SCAN_BYTES
        for (location in files) {
            val archive = File(location.substringBefore("!/"))
            val entry = location.substringAfter("!/", "")
            if (!archive.isFile) continue
            val bytes = if (entry.isEmpty()) {
                if (archive.length() > MAX_RESOURCE_BYTES) return true
                runCatching { archive.readBytes() }.getOrNull() ?: return true
            } else {
                val read = runCatching {
                    ZipFile(archive).use { zip ->
                        val found = zip.getEntry(entry)
                        when {
                            found == null -> ByteArray(0)
                            found.size !in 0..MAX_RESOURCE_BYTES -> null
                            else -> zip.getInputStream(found).use { it.readBytes() }
                        }
                    }
                }
                read.getOrNull() ?: return true
            }
            budget -= bytes.size
            if (budget < 0 || needles.any { contains(bytes, it) }) return true
        }
        return false
    }

    private fun namedInOwnResources(needles: Map<String, List<ByteArray>>): MutableSet<String> {
        val found = mutableSetOf<String>()
        directories.forEach { root -> searchTree(root, needles, found) }
        ownJars.forEach { jar -> searchJar(jar, needles, found) }
        return found
    }

    private fun searchTree(root: File, needles: Map<String, List<ByteArray>>, found: MutableSet<String>) {
        val stack = ArrayDeque(listOf(root))
        var visited = 0
        while (stack.isNotEmpty()) {
            if (found.size == needles.size) return
            val current = stack.removeLast()
            if (visited > MAX_FILES) {
                // An unfinished search that answers "not found" is a silent skip; answer "found".
                found += needles.keys
                return
            }
            val entries = current.listFiles() ?: continue
            // Counted per file, not per directory, or the budget guard almost never fires.
            visited += entries.size
            entries.forEach { entry ->
                when {
                    entry.isDirectory -> stack.addLast(entry)
                    entry.name.endsWith(".class") -> Unit
                    entry.length() > MAX_RESOURCE_BYTES -> found += needles.keys
                    else -> search(runCatching { entry.readBytes() }.getOrNull(), needles, found)
                }
            }
        }
    }

    /** [bytes] with their ASCII capitals made small, in place. */
    private fun lowerCase(bytes: ByteArray) {
        for (index in bytes.indices) if (bytes[index] in 'A'.code..'Z'.code) bytes[index] = (bytes[index] + 32).toByte()
    }

    /** Every path whose name, or an ancestor of it, appears in these bytes. Null bytes are a hit. */
    private fun matchPaths(
        bytes: ByteArray?,
        needlesByPath: Map<String, List<ByteArray>>,
        found: MutableSet<String>,
        /** What names each path in any letter case, in small letters; none where case is told apart. */
        inAnyCase: Map<String, AnyCase>,
    ) {
        if (bytes == null) {
            found += needlesByPath.keys
            return
        }
        needlesByPath.forEach { (path, needles) ->
            if (path !in found && needles.any { contains(bytes, it) }) {
                found += path
            }
        }
        if (inAnyCase.isEmpty()) return
        matchFolded(bytes, inAnyCase, found)
        val small = bytes.copyOf().also(::lowerCase)
        // Reads the class through; the paths of one module share what names its directories.
        val ends = mutableMapOf<String, Boolean>()
        inAnyCase.forEach { (path, needles) ->
            val bare = '.' !in path.substringAfterLast('/')
            fun ends(needle: ByteArray) = String(needle, Charsets.ISO_8859_1).let { ends.getOrPut(it) { endsAConstant(bytes, it) } }
            if (path !in found &&
                (needles.anywhere.any { contains(small, it) && (!bare || ends(it)) } ||
                    needles.directories.any { contains(small, it) && (contains(small, it + '/'.code.toByte()) || ends(it)) })
            ) {
                found += path
            }
        }
    }

    /**
     * As [matchPaths] in any letter case, for a class that writes a name with a letter other than ASCII a
     * file system takes for ASCII ones, as APFS takes `straße.md` for `STRASSE.md`. A path that holds one
     * itself is never searched for: it counts as named.
     */
    private fun matchFolded(bytes: ByteArray, inAnyCase: Map<String, AnyCase>, found: MutableSet<String>) {
        if (!holdsFoldedLetter(bytes)) return
        val texts = runCatching { foldedTexts(bytes) }.getOrElse {
            found += inAnyCase.keys
            return
        }
        inAnyCase.forEach { (path, needles) ->
            if (path in found) return@forEach
            fun ends(text: String, needle: String) =
                text.endsWith(needle) && (text.length == needle.length || text[text.length - needle.length - 1] in "/\\")
            val whole = '.' !in path.substringAfterLast('/')
            fun named(needle: ByteArray, matches: (text: String, needle: String) -> Boolean): Boolean {
                val folded = LetterCase.IGNORED.fold(String(needle, Charsets.ISO_8859_1))
                return texts.any { matches(it, folded) }
            }
            if (needles.anywhere.any { named(it) { text, needle -> if (whole) ends(text, needle) else needle in text } } ||
                needles.directories.any { named(it) { text, needle -> "$needle/" in text || ends(text, needle) } }
            ) {
                found += path
            }
        }
    }

    /** Whether [bytes] hold one of [FOLDED_LETTERS] as a class file writes it; two or three bytes of code can look like one. */
    private fun holdsFoldedLetter(bytes: ByteArray): Boolean {
        for (index in 0 until bytes.size - 1) {
            val lead = bytes[index].toInt() and 0xFF
            if (lead < 0xC2) continue
            val second = bytes[index + 1].toInt() and 0xFF
            val packed = when {
                lead < 0xE0 -> (lead shl 8) or second
                lead < 0xF0 && index + 2 < bytes.size -> (lead shl 16) or (second shl 8) or (bytes[index + 2].toInt() and 0xFF)
                else -> continue
            }
            if (java.util.Arrays.binarySearch(FOLDED_LETTERS, packed) >= 0) return true
        }
        return false
    }

    /** The texts of the class's constant pool that hold a letter other than ASCII, as [LetterCase.fold] writes them. */
    private fun foldedTexts(bytes: ByteArray): List<String> {
        val reader = ClassReader(bytes)
        return (1 until reader.itemCount).mapNotNull { index ->
            val at = reader.getItem(index)
            if (at == 0 || bytes[at - 1].toInt() != UTF8_ENTRY) return@mapNotNull null
            String(bytes, at + 2, reader.readUnsignedShort(at), Charsets.UTF_8).takeIf { text -> text.any { it.code > 127 } }
                // An archive's entry keeps its case there, as in the archive.
                ?.let(LetterCase.IGNORED::fold)
        }
    }

    /** Whether a string constant of the class is [name] in any letter case, or a path that ends in it; so for a class that cannot be read. */
    private fun endsAConstant(bytes: ByteArray, name: String): Boolean = runCatching {
        val reader = ClassReader(bytes)
        (1 until reader.itemCount).any { index ->
            val at = reader.getItem(index)
            if (at == 0 || bytes[at - 1].toInt() != STRING_ENTRY) return@any false
            val text = reader.getItem(reader.readUnsignedShort(at))
            val constant = String(bytes, text + 2, reader.readUnsignedShort(text), Charsets.UTF_8)
            constant.endsWith(name, ignoreCase = true) && (constant.length == name.length || constant[constant.length - name.length - 1] in "/\\")
        }
    }.getOrDefault(true)

    private fun searchJar(
        jar: File,
        needles: Map<String, List<ByteArray>>,
        found: MutableSet<String>,
        budget: LongArray? = null,
    ) = searchJarEntries(jar, needles.keys, found, { name -> !name.endsWith(".class") }, budget) { bytes, hits ->
        search(bytes, needles, hits)
    }

    /** Every accepted entry of a jar, searched. An oversized entry or unopenable jar is a hit. */
    private fun searchJarEntries(
        jar: File,
        keys: Set<String>,
        found: MutableSet<String>,
        accept: (String) -> Boolean,
        budget: LongArray? = null,
        scan: (ByteArray?, MutableSet<String>) -> Unit,
    ) {
        runCatching {
            ZipFile(jar).use { zip ->
                for (entry in zip.entries().asSequence()) {
                    if (found.size == keys.size) return
                    if (entry.isDirectory || !accept(entry.name)) continue
                    if (entry.size > MAX_RESOURCE_BYTES) {
                        found += keys
                        continue
                    }
                    if (budget != null) {
                        if (budget[0] <= 0) {
                            found += keys
                            return
                        }
                        budget[0] -= entry.size
                    }
                    scan(zip.getInputStream(entry).use { it.readBytes() }, found)
                }
            }
        }.onFailure {
            found += keys
        }
    }

    /** Null bytes mean a file we could not read, which is a file we cannot rule anything out from. */
    private fun search(bytes: ByteArray?, needles: Map<String, List<ByteArray>>, found: MutableSet<String>) {
        if (bytes == null) {
            found += needles.keys
            return
        }
        needles.forEach { (name, forms) ->
            if (name !in found && forms.any { contains(bytes, it) }) {
                found += name
            }
        }
    }

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        val first = needle[0]
        outer@ for (start in 0..haystack.size - needle.size) {
            if (haystack[start] != first) continue
            for (offset in 1 until needle.size) {
                if (haystack[start + offset] != needle[offset]) continue@outer
            }
            return true
        }
        return false
    }

    /** `Foo.class`, `Foo$Inner.class`, `FooKt.class` (Kotlin file class), never `FooBar.class`. */
    private fun declaredBy(fileName: String, simpleName: String): Boolean {
        val name = fileName.removeSuffix(".class")
        return name == simpleName ||
            name == simpleName + "Kt" ||
            name.startsWith("$simpleName$") ||
            // A nested type compiles to `Outer$Name` but the change set names it `pkg.Name`. A name
            // coincidence only pulls more classes into the judgement: a full run, never a skip.
            name.endsWith("$" + simpleName)
    }

    private fun containsInTree(root: File, needle: String): Boolean {
        val stack = ArrayDeque(listOf(root))
        var visited = 0
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            if (visited > MAX_FILES) {
                // An unfinished search that answers "not found" is a silent skip; answer "found".
                return true
            }
            val entries = current.listFiles() ?: continue
            // Counted per file, not per directory, or the budget guard almost never fires.
            visited += entries.size
            entries.forEach { entry ->
                when {
                    entry.isDirectory -> stack.addLast(entry)
                    entry.name.endsWith(".class") -> Unit
                    entry.length() > MAX_RESOURCE_BYTES -> Unit
                    contains(entry, needle) -> return true
                }
            }
        }
        return false
    }

    private fun contains(file: File, needle: String): Boolean =
        runCatching { file.readText(Charsets.ISO_8859_1).contains(needle) }.getOrElse { true }

    private fun containsInJar(jar: File, needle: String): Boolean = runCatching {
        ZipFile(jar).use { zip ->
            zip.entries().asSequence().any { entry ->
                !entry.isDirectory &&
                    !entry.name.endsWith(".class") &&
                    entry.size <= MAX_RESOURCE_BYTES &&
                    zip.getInputStream(entry).use { stream ->
                        stream.readBytes().toString(Charsets.ISO_8859_1).contains(needle)
                    }
            }
        }
    }.getOrElse { true }


    /**
     * Classes whose bytecode carries code inlined from any of these changed sources -- the edge
     * coverage cannot see. Read from the SMAP Kotlin emits for debuggers; see [InlinedSources].
     *
     * Refuses rather than answering "nothing inlines this" when nothing can be scanned, a class or
     * jar cannot be read, the budget runs out, or a Kotlin output carries no SMAP at all (e.g. a
     * tool stripped the attribute). A pure Java output does not refuse: Java has no inline bodies.
     */
    internal fun classesInlining(
        prefixes: Collection<String>,
        /** False when no changed source could be inlined, so a missing SMAP is no blind spot. */
        inlinableSourceChanged: Boolean = true,
        /**
         * Whether an SMAP name must be the file of a prefix itself rather than start with it, for
         * a caller asking which classes inlined one file: `pkg.PlatformUtils` did not inline
         * `pkg.Platform`.
         */
        exact: Boolean = false,
    ): InlineScan {
        if (prefixes.isEmpty()) return InlineScan.Found(emptySet())
        // Own output only: walking the whole classpath delays the test JVM's start.
        val roots = ownRoots()
        if (roots.isEmpty() && ownJars.isEmpty()) return InlineScan.Refused(
            "there is nothing to scan: no own output directory and no own jar on the classpath",
            InlineScan.Kind.NOTHING_TO_SCAN,
        )
        // Skipped, but not trusted: a non-module directory holding classes could hold a consumer.
        val unwalked = directories.filter { it.isDirectory && it !in roots }
        val unaccounted = unwalked.firstOrNull(::holdsClasses)
        if (unaccounted != null) {
            return InlineScan.Refused(
                "${unaccounted.absolutePath} is on the classpath, holds classes, and is nobody's module output",
                InlineScan.Kind.UNACCOUNTED_OUTPUT,
            )
        }

        val found = mutableSetOf<String>()
        val evidence = SmapEvidence()
        walkOwnClasses(roots) { root, entry ->
            val scan = scanOf(entry)
                ?: return@walkOwnClasses "${entry.absolutePath} could not be read"
            if (!evidence.accept(scan)) {
                // "Not understood" is an unparsable SMAP or ASM rejecting the class file; the
                // version and `diagnose` tell a reader which.
                val bytes = runCatching { entry.readBytes() }.getOrNull()
                return@walkOwnClasses "${entry.absolutePath}" +
                    (bytes?.let { " (class file v${ClassFileSupport.majorOf(it)})" } ?: "") +
                    " was not understood: " +
                    (bytes?.let { InlinedSources.diagnose(it) } ?: "its bytes could not be re-read")
            }
            if (matches(scan.inlined, prefixes, exact)) {
                found += classNameOf(root, entry)
            }
            null
        }?.let { return InlineScan.Refused(it.reason, InlineScan.Kind.INCOMPLETE) }
        for (jar in ownJars) {
            val outcome = scanJar(jar, prefixes, found, evidence, exact)
            if (outcome is InlineScan.Refused) return outcome
        }
        // Only when a changed source could be inlined, or a Java project with a few SMAP-less
        // Kotlin classes would refuse on every change.
        if (inlinableSourceChanged && !evidence.usable()) return InlineScan.Refused(evidence.census(), InlineScan.Kind.SMAP_ABSENT)
        return InlineScan.Found(found)
    }

    /** The class and resource directories this build's own modules and this task's tests are compiled to. */
    fun ownRoots(): List<File> =
        (testOutputs + directories.filter(::isOwnOutput)).filter(File::isDirectory).distinct()

    /**
     * Hands [visit] every class of this build's own output but the task's test output: its binary
     * name and bytes, a multi-release variant under the name of the class it overlays. False when the
     * walk could not finish, and what was not handed over is then unknown.
     */
    fun visitMainClasses(visit: (name: String, bytes: ByteArray) -> Unit): Boolean {
        val roots = directories.filter(::isOwnOutput).filterNot { it in testOutputs }.distinct()
        walkOwnClasses(roots) { root, entry ->
            visit(binaryNameOf(root, entry), entry.readBytes())
            null
        }?.let { return false }
        for (jar in ownJars) {
            ZipFile(jar).use { zip ->
                for (entry in zip.entries()) {
                    if (entry.isDirectory || !entry.name.endsWith(".class")) continue
                    if (entry.size > MAX_RESOURCE_BYTES) return false
                    visit(binaryNameOf(entry.name), zip.getInputStream(entry).use { it.readBytes() })
                }
            }
        }
        return true
    }

    /**
     * Visits every `.class` under [roots] within the file and size budgets; null when it finished.
     * [visit] answers null to carry on or a reason to stop. An unlistable directory stops the walk.
     */
    private fun walkOwnClasses(roots: List<File>, visit: (root: File, entry: File) -> String?): WalkStop? {
        var visited = 0
        for (root in roots) {
            val stack = ArrayDeque(listOf(root))
            while (stack.isNotEmpty()) {
                val current = stack.removeLast()
                val entries = current.listFiles()
                    ?: return WalkStop("${current.absolutePath} could not be listed")
                visited += entries.size
                if (visited > maxFiles) {
                    return WalkStop("the scan passed its $maxFiles-file budget", budgetSpent = true)
                }
                for (entry in entries) {
                    if (entry.isDirectory) {
                        stack.addLast(entry)
                        continue
                    }
                    if (!entry.name.endsWith(".class")) continue
                    if (entry.length() > MAX_RESOURCE_BYTES) {
                        return WalkStop(
                            "${entry.absolutePath} is larger than the $MAX_RESOURCE_BYTES-byte read cap"
                        )
                    }
                    visit(root, entry)?.let { return WalkStop(it) }
                }
            }
        }
        return null
    }

    /**
     * `className -> constant digest` for own classes that have one, recorded at capture (see
     * CoverageDecoder.CONSTANTS_FILE). Null when the walk could not finish: a partial set would
     * read a missing digest as "no constant", a silent skip.
     */
    fun constantDigests(): Map<String, String>? {
        // Own jars too: [classesFor] reads them, and a constant it finds unrecorded forces.
        val roots = ownRoots()
        if (roots.isEmpty() && ownJars.isEmpty()) return null
        val digests = mutableMapOf<String, String>()
        val refusal = walkOwnClasses(roots) { root, entry ->
            val bytes = runCatching { entry.readBytes() }.getOrNull()
                ?: return@walkOwnClasses "${entry.absolutePath} could not be read"
            Recordability.constantDigest(bytes)?.let { digests[classNameOf(root, entry)] = it }
            null
        }
        if (refusal != null) return null

        for (jar in ownJars) {
            val ok = runCatching {
                ZipFile(jar).use { zip ->
                    for (entry in zip.entries()) {
                        if (entry.isDirectory || !entry.name.endsWith(".class")) continue
                        if (entry.size > MAX_RESOURCE_BYTES) return null
                        val bytes = zip.getInputStream(entry).use { it.readBytes() }
                        Recordability.constantDigest(bytes)?.let {
                            digests[entry.name.removeSuffix(".class").replace('/', '.')] = it
                        }
                    }
                }
                true
            }.getOrDefault(false)
            if (!ok) return null
        }
        return digests
    }

    /**
     * `className -> its constant fields` for own classes that declare one, walked as
     * [constantDigests] walks them. Null when the walk could not finish, or a class could not be read.
     */
    fun constantFields(): Map<String, List<Recordability.ConstantField>>? {
        val roots = ownRoots()
        if (roots.isEmpty() && ownJars.isEmpty()) return null
        val fields = mutableMapOf<String, List<Recordability.ConstantField>>()
        fun add(name: String, bytes: ByteArray): Boolean {
            val declared = Recordability.constantFields(bytes) ?: return false
            if (declared.isNotEmpty()) fields[name] = declared
            return true
        }
        val refusal = walkOwnClasses(roots) { root, entry ->
            val bytes = runCatching { entry.readBytes() }.getOrNull()
                ?: return@walkOwnClasses "${entry.absolutePath} could not be read"
            if (add(classNameOf(root, entry), bytes)) null else "${entry.absolutePath} could not be read as a class"
        }
        if (refusal != null) return null
        for (jar in ownJars) {
            val ok = runCatching {
                ZipFile(jar).use { zip ->
                    for (entry in zip.entries()) {
                        if (entry.isDirectory || !entry.name.endsWith(".class")) continue
                        if (entry.size > MAX_RESOURCE_BYTES) return null
                        val bytes = zip.getInputStream(entry).use { it.readBytes() }
                        if (!add(entry.name.removeSuffix(".class").replace('/', '.'), bytes)) return null
                    }
                }
                true
            }.getOrDefault(false)
            if (!ok) return null
        }
        return fields
    }

    /**
     * `className -> class digest` for every own class. Sees constants and `inline` bodies copied
     * into a consumer whose source `git diff` shows unchanged. Complete or refused, never partial:
     * a class missing from a partial map would read as a matching digest.
     */
    internal fun classDigests(
        /** What each class digests to; the annotation table walks the same classes. */
        digestOf: (ByteArray) -> Recordability.Digest = Recordability::classDigest,
    ): DigestScan {
        val roots = ownRoots()
        if (roots.isEmpty() && ownJars.isEmpty()) {
            return DigestScan.Refused(
                "there is nothing to walk: no own output directory and no own jar on the classpath",
                DigestScan.Kind.NOTHING_TO_SCAN,
                DigestScan.Counts(),
            )
        }
        val unaccounted = directories.filter { it.isDirectory && it !in roots }.firstOrNull(::holdsClasses)
        if (unaccounted != null) {
            return DigestScan.Refused(
                "${unaccounted.absolutePath} is on the classpath, holds classes, and is nobody's module output",
                DigestScan.Kind.UNACCOUNTED_OUTPUT,
                DigestScan.Counts(),
            )
        }

        // Each class's digest per release, 0 for the base: a multi-release variant is the class it overlays.
        val digests = mutableMapOf<String, MutableMap<Int, String>>()
        var considered = 0
        var unreadable = 0
        val stopped = walkOwnClasses(roots) { root, entry ->
            considered++
            val bytes = runCatching { entry.readBytes() }.getOrNull()
            if (bytes == null) {
                unreadable++
                return@walkOwnClasses "${entry.absolutePath} could not be read"
            }
            val digest = digestOf(bytes)
            val value = digest.value
            if (value == null) {
                unreadable++
                return@walkOwnClasses "${entry.absolutePath} ${digest.reason}"
            }
            digests.getOrPut(binaryNameOf(root, entry)) { mutableMapOf() }[releaseOf(root, entry)] = value
            null
        }
        if (stopped != null) {
            return DigestScan.Refused(
                stopped.reason,
                when {
                    stopped.budgetSpent -> DigestScan.Kind.BUDGET_SPENT
                    else -> DigestScan.Kind.UNREADABLE
                },
                DigestScan.Counts(considered, digests.size, unreadable),
            )
        }

        for (jar in ownJars) {
            var refusal: DigestScan.Refused? = null
            val opened = runCatching {
                ZipFile(jar).use { zip ->
                    for (entry in zip.entries()) {
                        if (entry.isDirectory || !entry.name.endsWith(".class")) continue
                        considered++
                        if (entry.size > MAX_RESOURCE_BYTES) {
                            refusal = DigestScan.Refused(
                                "${jar.absolutePath}!${entry.name} is larger than the " +
                                    "$MAX_RESOURCE_BYTES-byte read cap",
                                DigestScan.Kind.UNREADABLE,
                                DigestScan.Counts(considered, digests.size, unreadable + 1),
                            )
                            return@use
                        }
                        val bytes = zip.getInputStream(entry).use { it.readBytes() }
                        val digest = digestOf(bytes)
                        val value = digest.value
                        if (value == null) {
                            unreadable++
                            refusal = DigestScan.Refused(
                                "${jar.absolutePath}!${entry.name} ${digest.reason}",
                                DigestScan.Kind.UNREADABLE,
                                DigestScan.Counts(considered, digests.size, unreadable),
                            )
                            return@use
                        }
                        digests.getOrPut(binaryNameOf(entry.name)) { mutableMapOf() }[releaseOf(entry.name)] = value
                    }
                }
            }.isSuccess
            refusal?.let { return it }
            if (!opened) {
                return DigestScan.Refused(
                    "${jar.absolutePath} could not be opened",
                    DigestScan.Kind.UNREADABLE,
                    DigestScan.Counts(considered, digests.size, unreadable + 1),
                )
            }
        }
        val combined = digests.mapValues { (_, byRelease) ->
            byRelease.values.singleOrNull() ?: Recordability.variantsDigest(byRelease)
        }
        return DigestScan.Found(combined, DigestScan.Counts(considered, combined.size, unreadable))
    }

    /**
     * The names of own classes that have a multi-release variant (`META-INF/versions/<n>/`), as
     * [classDigests] names them. Null when the walk could not finish.
     */
    fun versionedNames(): Set<String>? = versioned.orElse(null)

    private val versioned: Optional<Set<String>> by lazy {
        val names = mutableSetOf<String>()
        val stopped = walkOwnClasses(ownRoots()) { root, entry ->
            if (releaseOf(root, entry) > 0) names += binaryNameOf(root, entry)
            null
        }
        val jarsRead = stopped == null && ownJars.all { jar ->
            runCatching {
                ZipFile(jar).use { zip ->
                    for (entry in zip.entries()) {
                        if (!entry.isDirectory && entry.name.endsWith(".class") && releaseOf(entry.name) > 0) names += binaryNameOf(entry.name)
                    }
                }
            }.isSuccess
        }
        Optional.ofNullable(names.takeIf { jarsRead })
    }

    /**
     * The newest class-file version among the classes [classDigests] walks, and the first class
     * found at it, read from each header alone: the digests are skipped when the map has none, and
     * a class too new to read is exactly what leaves a map without them. A multi-release entry counts
     * only where a test JVM of [testJvm] would load it, and everywhere when that is unknown. Null
     * when the walk could not finish; the walks after it refuse on their own then.
     */
    internal fun classFileVersions(testJvm: Int?): ClassFileVersions? {
        var newest: ClassFileVersions? = null
        fun consider(name: String, header: ByteArray?) {
            // Not a class file's header at all: the walks that read the whole class refuse on it,
            // under a token that names what is wrong.
            if (header == null || !ClassFileSupport.isClassHeader(header)) return
            val major = ClassFileSupport.majorOf(header)
            val current = newest
            if (current == null || major > current.maxMajor) newest = ClassFileVersions(major, name)
        }
        fun loaded(path: String): Boolean {
            if (!path.contains(MULTI_RELEASE_DIR)) return true
            val release = MULTI_RELEASE.find(path)?.groupValues?.get(1)?.toIntOrNull() ?: return true
            return testJvm == null || release <= testJvm
        }

        val stopped = walkOwnClasses(ownRoots()) { root, entry ->
            if (loaded(entry.absolutePath.removePrefix(root.absolutePath).replace(File.separatorChar, '/'))) {
                consider(binaryNameOf(root, entry), runCatching { entry.inputStream().use { it.readNBytes(8) } }.getOrNull())
            }
            null
        }
        if (stopped != null) return null
        for (jar in ownJars) {
            val read = runCatching {
                ZipFile(jar).use { zip ->
                    for (entry in zip.entries()) {
                        if (entry.isDirectory || !entry.name.endsWith(".class") || !loaded(entry.name)) continue
                        consider(
                            binaryNameOf(entry.name),
                            zip.getInputStream(entry).use { it.readNBytes(8) },
                        )
                    }
                }
            }.isSuccess
            if (!read) return null
        }
        return newest
    }

    // Anything unsettled (unlistable, over budget) answers true, which forces.
    private fun holdsClasses(directory: File): Boolean {
        var visited = 0
        val stack = ArrayDeque(listOf(directory))
        while (stack.isNotEmpty()) {
            val entries = stack.removeLast().listFiles() ?: return true
            visited += entries.size
            if (visited > MAX_FILES) return true
            for (entry in entries) {
                if (entry.isDirectory) stack.addLast(entry)
                else if (entry.name.endsWith(".class")) return true
            }
        }
        return false
    }

    private fun isOwnOutput(entry: File): Boolean = anyCase(entry.absolutePath).let { path -> ownPrefixes.any(path::startsWith) }

    private fun matches(inlined: Set<String>, prefixes: Collection<String>, exact: Boolean): Boolean =
        // Prefix, so `pkg.Inlined` matches `pkg.InlinedKt`; over-selecting is the safe direction.
        inlined.isNotEmpty() && inlined.any { name ->
            prefixes.any { if (exact) ownedBy(name, it) else name.startsWith(it) }
        }

    /** `pkg.Foo`, `pkg.FooKt` and their nested classes: what the file of [prefix] compiles to. */
    private fun ownedBy(name: String, prefix: String): Boolean =
        name == prefix || name == prefix + "Kt" || name.startsWith("$prefix$") || name.startsWith("${prefix}Kt$")

    /** Whether the SMAP signal exists in this build at all, from bytes already being read. */
    private class SmapEvidence {
        private var anyKotlin = false
        private var anySmap = false
        private var scanned = 0
        private var kotlin = 0

        /** False when this class could not be understood, which ends the scan. */
        fun accept(scan: InlinedSources.Scan): Boolean {
            if (scan.unknown) return false
            scanned++
            if (scan.kotlin) kotlin++
            anyKotlin = anyKotlin || scan.kotlin
            anySmap = anySmap || scan.carriesSmap
            return true
        }

        /** A Kotlin output that emitted no SMAP anywhere cannot answer this question. */
        fun usable(): Boolean = !anyKotlin || anySmap

        // The Kotlin share tells a Java project with a little Kotlin from a Kotlin build compiled
        // without the signal; the two want opposite remedies.
        fun census(): String =
            "$scanned classes scanned, $kotlin of them Kotlin, and none anywhere carries a " +
                "SourceDebugExtension"
    }

    // Memoised on path, size and mtime: every selecting task rescans the same classes in a
    // `doFirst` with the test JVM waiting.
    private fun scanOf(classFile: File): InlinedSources.Scan? {
        val key = classFile.absolutePath + "|" + classFile.length() + "|" + classFile.lastModified()
        scans[key]?.let { return it }
        val bytes = runCatching { classFile.readBytes() }.getOrNull() ?: return null
        return InlinedSources.scan(bytes).also { scans[key] = it }
    }

    private val scans = mutableMapOf<String, InlinedSources.Scan>()

    /** [InlineScan.Refused] when the jar could not be read, which is an unfinished scan. */
    private fun scanJar(
        jar: File,
        prefixes: Collection<String>,
        found: MutableSet<String>,
        evidence: SmapEvidence,
        exact: Boolean,
    ): InlineScan = runCatching {
        ZipFile(jar).use { zip ->
            for (entry in zip.entries()) {
                if (entry.isDirectory || !entry.name.endsWith(".class")) continue
                if (entry.size > MAX_RESOURCE_BYTES) {
                    return InlineScan.Refused(
                        "${jar.name}!${entry.name} is over the read cap",
                        InlineScan.Kind.INCOMPLETE,
                    )
                }
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                val scan = InlinedSources.scan(bytes)
                if (!evidence.accept(scan)) {
                    return InlineScan.Refused(
                        "${jar.name}!${entry.name} (class file v${ClassFileSupport.majorOf(bytes)})" +
                            " was not understood: ${InlinedSources.diagnose(bytes)}",
                        InlineScan.Kind.INCOMPLETE,
                    )
                }
                if (matches(scan.inlined, prefixes, exact)) {
                    found += entry.name.removeSuffix(".class").replace('/', '.')
                }
            }
        }
        InlineScan.Found(found)
    }.getOrElse { problem ->
        InlineScan.Refused(
            "${jar.absolutePath} could not be scanned: ${problem::class.java.name}" +
                (problem.message?.let { ": $it" } ?: " with no message"),
            InlineScan.Kind.INCOMPLETE,
        )
    }

    private fun classNameOf(root: File, classFile: File): String =
        classFile.absolutePath
            .removePrefix(root.absolutePath)
            .trimStart(File.separatorChar)
            .removeSuffix(".class")
            .replace(File.separatorChar, '.')
            .replace('/', '.')

    /** [classFile]'s binary name, a multi-release variant's (`META-INF/versions/<n>/a/B.class`) that of the class it overlays. */
    private fun binaryNameOf(root: File, classFile: File): String = binaryNameOf(relativePath(root, classFile))

    /** An own-root-relative or jar entry path's binary name, without a `META-INF/versions/<n>/` prefix. */
    private fun binaryNameOf(path: String): String = path.replace(VERSIONED_ENTRY, "").removeSuffix(".class").replace('/', '.')

    /**
     * The release a class file under [root] is a variant for, 0 for the base: from its
     * `META-INF/versions/<n>/` prefix, or [root]'s own when the versioned directory itself is the root.
     */
    private fun releaseOf(root: File, classFile: File): Int =
        releaseOf(relativePath(root, classFile)).takeIf { it > 0 }
            ?: VERSIONED_ROOT.find(root.absolutePath.replace(File.separatorChar, '/'))?.let { release(it.groupValues[1]) }
            ?: 0

    /** An own-root-relative or jar entry path's release, 0 when it is no versioned entry. */
    private fun releaseOf(path: String): Int = VERSIONED_ENTRY.find(path)?.let { release(it.groupValues[1]) } ?: 0

    private fun release(digits: String): Int = digits.toIntOrNull() ?: Int.MAX_VALUE

    private fun relativePath(root: File, classFile: File): String =
        classFile.absolutePath.removePrefix(root.absolutePath).trimStart(File.separatorChar).replace(File.separatorChar, '/')

    /** [packageDir] of [root] and of each of its `META-INF/versions/<n>/` directories. */
    private fun packageDirs(root: File, packageDir: String): List<File> =
        (listOf(root) + File(root, MULTI_RELEASE_DIR).listFiles().orEmpty().filter(File::isDirectory))
            .map { if (packageDir.isEmpty()) it else File(it, packageDir) }

    private companion object {
        /**
         * How deep below a module's build directory a class directory is looked for: Gradle's
         * `classes/<language>/<sourceSet>` is three, Maven's `test-classes` one.
         */
        const val CLASS_ROOT_DEPTH = 4

        /** A character a class name goes on with, `$` aside: a nested class's name mentions its outer one. */
        const val LETTER = "[\\p{L}\\p{N}_]"
        val WORD = Regex("$LETTER+")

        /** The tags of a constant pool's `CONSTANT_Utf8` and `CONSTANT_String` entries. */
        const val UTF8_ENTRY = 1
        const val STRING_ENTRY = 8

        /** The letters other than ASCII that [LetterCase.fold] writes in ASCII ones, such as `ß` and `ﬁ`: their UTF-8 bytes as one number, sorted. */
        val FOLDED_LETTERS: IntArray by lazy {
            (128..0xFFFF).asSequence().map(Int::toChar).filterNot(Char::isSurrogate).map(Char::toString)
                .filter { letter -> LetterCase.IGNORED.fold(letter).all { it.code < 128 } }
                .map { letter -> letter.toByteArray(Charsets.UTF_8).fold(0) { packed, byte -> (packed shl 8) or (byte.toInt() and 0xFF) } }
                .toList().sorted().toIntArray()
        }

        /** As [VERSIONED_ENTRY], for a package's directory: the default package's ends with the number. */
        val VERSIONED_PACKAGE = Regex("^META-INF/versions/([0-9]+)(/|$)")

        /** A multi-release jar's `META-INF/versions/<n>/` prefix. */
        val VERSIONED_ENTRY = Regex("^META-INF/versions/([0-9]+)/")

        /** A class root that is itself a multi-release directory, handed to a test JVM on its own. */
        val VERSIONED_ROOT = Regex("/META-INF/versions/([0-9]+)/?$")

        /** Gradle TestKit's jars, and those of the libraries a test uses to run a Maven build in its own JVM. */
        val UNOBSERVED_JVM_RUNNERS = listOf(
            "gradle-testkit", "maven-verifier", "maven-invoker", "takari-plugin-integration-testing", "itf-jupiter-extension",
        )

        /** Read as bytes, so a resource in any encoding is searched for an ASCII class name. */
        const val MAX_RESOURCE_BYTES = 4L * 1024 * 1024

        const val MAX_FILES = 200_000

        /** The encodings a path is searched in among this build's own resources. */
        val OWN_RESOURCE_CHARSETS = listOf(Charsets.ISO_8859_1, Charsets.UTF_16LE, Charsets.UTF_16BE)

        const val MULTI_RELEASE_DIR = "META-INF/versions/"

        val MULTI_RELEASE = Regex("""(?:^|/)META-INF/versions/(\d+)/""")

        /** Dependency-jar bytes read before forcing; class files are skipped, not counted. */
        const val MAX_SCAN_BYTES = 128L * 1024 * 1024
    }
}
