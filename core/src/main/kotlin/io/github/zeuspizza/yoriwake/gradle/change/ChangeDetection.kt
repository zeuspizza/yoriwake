package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.bytecode.InlinedSources
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Turns changed file paths into class prefixes the selector can reason about, and paths it cannot
 * (build scripts, catalogs, resources), which are reported as unmappable rather than ignored.
 */
internal object ChangeDetection {

    const val SCALA = ".scala"

    // Any number of leading directories, including none: a single-project build has no module
    // segment before `src/`. A Groovy source directory compiles `.groovy` and, jointly, `.java`.
    private val SOURCE_ROOT = Regex(
        """^(?:[^/]+/)*?src/[^/]+/""" +
            """(?:(?:kotlin|java)/(?=.+\.(?:kt|java)$)|groovy/(?=.+\.(?:groovy|java)$))""" +
            """(?<fqn>.+)\.(?:kt|java|groovy)$"""
    )

    private val SCALA_ROOT = Regex("""^(?:[^/]+/)*?src/[^/]+/scala/(?<fqn>.+)\.(?:scala|java)$""")

    /** [inlinableSourceChanged] is false only when every mappable changed path is Java or Groovy. */
    data class Change(
        val classPrefixes: Set<String>,
        val unmappablePaths: List<String>,
        val inlinableSourceChanged: Boolean = true,
        /**
         * Of [classPrefixes], those of Kotlin files that declare nothing but `inline` functions:
         * every use of such a file is a copy in its caller, unless its own class ran.
         */
        val inlineOnly: Set<String> = emptySet(),
        /**
         * Each changed source path to the prefixes it contributed to [classPrefixes]: a prefix
         * leaves the change set as line-only only when every path behind it is.
         */
        val prefixesByPath: Map<String, Set<String>> = emptyMap(),
        /**
         * Of [unmappablePaths], the source files whose compiled classes decide them instead, at
         * execution time ([CompiledNames]): one that declares no executable code, with the prefixes
         * it would have contributed, and every Scala file, with its path name.
         */
        val codeLess: Map<String, Set<String>> = emptyMap(),
        /**
         * Kotlin path names [CompiledNames] dropped from [classPrefixes] because no compiled class
         * carries them, which an inliner's SMAP still names its source by.
         */
        val inlineSources: Set<String> = emptySet(),
        /**
         * The path name of each changed Kotlin file git pairs as moved, to the path name of the file
         * it moved from, when only the move created that name: no class of the file carries it, its
         * file class does. The selector judges it as the old file's ([movedFrom], [CompiledNames]).
         */
        val movedNames: Map<String, String> = emptyMap(),
    ) {
        /**
         * [name] as the selector judges it: a moved file's path name, file class or a class nested
         * in its file class, under the file it moved from; any other name as it is.
         */
        fun movedFrom(name: String): String {
            for ((moved, old) in movedNames) {
                if (name == moved) return old
                val fileClass = moved + "Kt"
                if (name == fileClass || name.startsWith("$fileClass$")) return old + "Kt" + name.removePrefix(fileClass)
            }
            return name
        }
    }

    // Only Kotlin `inline` bodies are copied into callers and erase the edge; Groovy has no
    // `inline`. Anything else counts as inlinable, the conservative direction.
    private val INLINABLE_SOURCE = Regex(""".*\.(?!(?:java|groovy)$)[A-Za-z0-9_]+$""")

    // An unrecognised path is unmappable, never dropped. Prefixes come from the path and the
    // file's declarations, since a Kotlin file need not be named after its classes. [compileRoots]
    // are further roots the build compiles (`src/main/java11`), root-relative.
    fun split(paths: Collection<String>, projectDir: File? = null, compileRoots: Collection<String> = emptyList()): Change {
        val prefixes = mutableSetOf<String>()
        val unmappable = mutableListOf<String>()
        var inlinable = false
        val inlineOnly = mutableSetOf<String>()
        val byPath = linkedMapOf<String, Set<String>>()
        val codeLess = linkedMapOf<String, Set<String>>()
        paths.map { it.replace('\\', '/') }.filter(String::isNotBlank).forEach { path ->
            val fqn = fqnOf(path, compileRoots)
            if (fqn == null) {
                unmappable += path
            } else if (path.endsWith(SCALA)) {
                // Never named from its text: many a Scala class is not named after its file, and a
                // declaration missed reads as a class no test loads.
                unmappable += path
                codeLess[path] = setOf(nameOf(path, fqn))
            } else if (declaresNoExecutableCode(projectDir, path)) {
                // Its constants are inlined into dependents and the holder may never be loaded, so
                // without its compiled classes no rule downstream can see the effect. With them, the
                // constant-holder refusal and the bytes comparison judge it as any changed class.
                unmappable += path
                codeLess[path] = setOf(nameOf(path, fqn)) + declaredTypes(projectDir, path)
            } else {
                val prefix = nameOf(path, fqn)
                val own = setOf(prefix) + declaredTypes(projectDir, path)
                prefixes += own
                byPath[path] = own
                inlinable = inlinable || INLINABLE_SOURCE.matches(path)
                if (path.endsWith(".kt") && declaresOnlyInlineFunctions(projectDir, path)) {
                    inlineOnly += prefix
                }
            }
        }
        return Change(prefixes, unmappable, inlinable, inlineOnly, byPath, codeLess)
    }

    /**
     * A class source's path below its root, without the extension: under a `src/<set>/<language>`
     * root, else under the longest of [compileRoots] holding it, for a `.java` or `.kt` file only.
     */
    private fun fqnOf(path: String, compileRoots: Collection<String>): String? {
        (SOURCE_ROOT.matchEntire(path) ?: SCALA_ROOT.matchEntire(path))?.let { return it.groups["fqn"]!!.value }
        if (!path.endsWith(".java") && !path.endsWith(".kt")) return null
        val root = compileRoots.map { it.trim('/') }.filter { it.isNotEmpty() && path.startsWith("$it/") }.maxByOrNull { it.length }
            ?: return null
        return path.removePrefix("$root/").substringBeforeLast('.').takeIf { it.isNotEmpty() }
    }

    private fun nameOf(path: String, fqn: String): String =
        if (path.endsWith(".kt")) InlinedSources.kotlinSourcePrefix(fqn) else fqn.replace('/', '.')

    /** The prefix a class source's path alone gives it, as [split] names it; null for a path that is not one. */
    fun pathName(path: String, compileRoots: Collection<String> = emptyList()): String? =
        fqnOf(path, compileRoots)?.let { nameOf(path, it) }

    /**
     * The names a test JVM's read of the source at [path] may be recorded under. A Scala file's
     * directories may start above its package (`src/test/scala/unit/kafka/Foo.scala` declares
     * `kafka`), so every suffix of its path is one; any other source's is its path name.
     */
    fun readNames(path: String, compileRoots: Collection<String> = emptyList()): Set<String> {
        val fqn = fqnOf(path, compileRoots) ?: return emptySet()
        if (!path.endsWith(SCALA)) return setOf(nameOf(path, fqn))
        val segments = fqn.split('/')
        return segments.indices.mapTo(linkedSetOf()) { segments.drop(it).joinToString(".") }
    }

    /** Whether a changed source at [path] could have been inlined into a caller. */
    fun inlinable(path: String): Boolean = INLINABLE_SOURCE.matches(path)

    /** The `package` a source file declares, "" for none; null when it cannot be read. */
    fun packageOf(projectDir: File?, path: String): String? {
        val file = projectDir?.resolve(path)?.takeIf(File::isFile) ?: return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        return packageIn(text, rawStringRanges(path, text))
    }

    /** The packages the Scala source at [path] declares classes in; null when they cannot be read. */
    fun scalaPackagesOf(projectDir: File?, path: String): Set<String>? {
        val file = projectDir?.resolve(path)?.takeIf(File::isFile) ?: return null
        return runCatching { ScalaPackages.of(file.readText()) }.getOrNull()
    }

    private fun packageIn(text: String, rawStrings: List<IntRange>): String =
        PACKAGE.findAll(text)
            .firstOrNull { match -> rawStrings.none { match.range.first in it } }
            ?.groups?.get("name")?.value?.trim().orEmpty()

    /**
     * Whether a Kotlin file holds only a package, imports, file annotations and `inline fun`
     * declarations, read line by line at the top level. An allowlist: anything else, or a file
     * that does not read cleanly, is false. Such a file has no state and no initializer, so
     * loading its class without executing it changes nothing a test can see.
     */
    private fun declaresOnlyInlineFunctions(projectDir: File?, path: String): Boolean {
        val file = projectDir?.resolve(path)?.takeIf(File::isFile) ?: return false
        val text = runCatching { file.readText() }.getOrNull() ?: return false
        val code = codeOnly(text) ?: return false
        var depth = 0
        var declaresOne = false
        for (line in code.lines()) {
            val trimmed = line.trim()
            if (depth == 0 && trimmed.isNotEmpty()) {
                when {
                    TOP_LEVEL_PREAMBLE.matches(trimmed) -> Unit
                    INLINE_FUNCTION.containsMatchIn(trimmed) -> declaresOne = true
                    else -> return false
                }
            }
            for (char in line) {
                when (char) {
                    '{', '(', '[' -> depth++
                    '}', ')', ']' -> depth--
                    // A second top-level statement on the line would go unread.
                    ';' -> if (depth == 0) return false
                }
                if (depth < 0) return false
            }
        }
        return declaresOne && depth == 0
    }

    // An annotation alone on its line belongs to the next declaration, which is read on its own.
    private val TOP_LEVEL_PREAMBLE = Regex("""(?:package|import)\s+[\w.*` ]+|@(?:file:)?[\w.]+(?:\([^)]*\))?""")

    private val INLINE_FUNCTION = Regex(
        """^(?:@[\w.]+(?:\([^)]*\))?\s+)*(?:(?:public|internal|private|suspend|operator|infix)\s+)*inline\s+""" +
            """(?:(?:public|internal|private|suspend|operator|infix)\s+)*fun\b"""
    )

    /**
     * [text] with its comments removed and every string or character literal emptied, line breaks
     * kept, so a code sample in either reads as no code. Null when a literal or comment is open.
     */
    private fun codeOnly(text: String): String? {
        val code = StringBuilder()
        var index = 0
        var blockCommentDepth = 0
        while (index < text.length) {
            val char = text[index]
            when {
                blockCommentDepth > 0 -> when {
                    text.startsWith("/*", index) -> { blockCommentDepth++; index += 2 }
                    text.startsWith("*/", index) -> { blockCommentDepth--; index += 2 }
                    else -> { if (char == '\n') code.append('\n'); index++ }
                }
                text.startsWith("//", index) -> {
                    val newline = text.indexOf('\n', index)
                    index = if (newline < 0) text.length else newline
                }
                text.startsWith("/*", index) -> { blockCommentDepth = 1; index += 2 }
                text.startsWith(RAW_STRING_DELIMITER, index) -> {
                    val literal = rawStringRanges(text.substring(index)).firstOrNull() ?: return null
                    if (literal.first != 0) return null
                    code.append("\"\"")
                    repeat(text.substring(index, index + literal.last + 1).count { it == '\n' }) { code.append('\n') }
                    index += literal.last + 1
                }
                char == '"' || char == '\'' -> {
                    val end = endOfLiteral(text, index, char)
                    if (end - index < 2 || text[end - 1] != char) return null
                    code.append("\"\"")
                    index = end
                }
                else -> { code.append(char); index++ }
            }
        }
        return if (blockCommentDepth == 0) code.toString() else null
    }

    // False when unreadable: such a file already falls back to a path-derived prefix.
    private fun declaresNoExecutableCode(projectDir: File?, path: String): Boolean {
        val file = projectDir?.resolve(path)?.takeIf(File::isFile) ?: return false
        val text = runCatching { file.readText() }.getOrNull() ?: return false

        val rawStrings = rawStringRanges(path, text)
        fun matchesOutsideSamples(regex: Regex) =
            regex.findAll(text).any { match -> rawStrings.none { match.range.first in it } }

        // A class, object, enum or record always has a constructor, so it is loaded when used. A
        // Groovy trait's members run in, and are read through, its helper classes; groovyc writes
        // no compile-time constant for its fields. Only a bare interface or annotation can be
        // inlined away entirely.
        if (matchesOutsideSamples(CONSTRUCTED_TYPE)) {
            return false
        }
        return matchesOutsideSamples(TYPE_DECLARATION) && !matchesOutsideSamples(EXECUTABLE_MEMBER)
    }

    private val CONSTRUCTED_TYPE = Regex(
        """(?m)^[^\S
]*(?:(?:public|private|internal|protected|abstract|final|open|sealed|data|value|inner|static|annotation|enum)\s+)*""" +
            """(?:class|object|record|enum|trait)\s+\w+"""
    )

    private fun declaredTypes(projectDir: File?, path: String): Set<String> {
        val file = projectDir?.resolve(path)?.takeIf(File::isFile) ?: return emptySet()
        val text = runCatching { file.readText() }.getOrNull() ?: return emptySet()

        val rawStrings = rawStringRanges(path, text)
        val packageName = packageIn(text, rawStrings)
        val prefix = if (packageName.isEmpty()) "" else "$packageName."
        return TYPE_DECLARATION.findAll(text)
            .filterNot { match -> rawStrings.any { match.range.first in it } }
            .mapNotNull { it.groups["name"]?.value }
            .map { prefix + it }
            .toSet()
    }

    // Groovy's `'''`, slashy and dollar-slashy strings are not lexed, and a `"""` inside one would
    // open a range that swallows the declarations after it. A Groovy file suppresses nothing.
    private fun rawStringRanges(path: String, text: String): List<IntRange> =
        if (path.endsWith(".groovy")) emptyList() else rawStringRanges(text)

    // Spans of raw string literals, whose code samples would otherwise yield phantom prefixes.
    // Walked rather than paired, because a `"""` inside a comment would shift the pairing and
    // swallow real declarations. Ambiguity always returns no ranges: an extra prefix forces a full
    // run, a dropped declaration skips a test.
    private fun rawStringRanges(text: String): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var index = 0
        var blockCommentDepth = 0
        while (index < text.length) {
            when {
                blockCommentDepth > 0 -> when {
                    // Kotlin nests block comments; Java does not. For a Java `/* /* */` this ends
                    // the file mid-comment, which trips the balance check and suppresses nothing.
                    text.startsWith("/*", index) -> { blockCommentDepth++; index += 2 }
                    text.startsWith("*/", index) -> { blockCommentDepth--; index += 2 }
                    else -> index++
                }
                text.startsWith("//", index) -> {
                    val newline = text.indexOf('\n', index)
                    index = if (newline < 0) text.length else newline
                }
                text.startsWith("/*", index) -> { blockCommentDepth = 1; index += 2 }
                text.startsWith(RAW_STRING_DELIMITER, index) -> {
                    val close = text.indexOf(RAW_STRING_DELIMITER, index + RAW_STRING_DELIMITER.length)
                    if (close < 0) {
                        return emptyList()
                    }
                    // A raw string may end in a quote: the terminator is the last three of a run.
                    var afterClose = close + RAW_STRING_DELIMITER.length
                    while (afterClose < text.length && text[afterClose] == '"') {
                        afterClose++
                    }
                    ranges += index..(afterClose - 1)
                    index = afterClose
                }
                text[index] == '"' -> index = endOfLiteral(text, index, '"')
                text[index] == '\'' -> index = endOfLiteral(text, index, '\'')
                else -> index++
            }
        }
        return if (blockCommentDepth == 0) ranges else emptyList()
    }

    /** The index just past a quoted string or character literal, honouring escapes. */
    private fun endOfLiteral(text: String, start: Int, quote: Char): Int {
        var index = start + 1
        while (index < text.length && text[index] != quote && text[index] != '\n') {
            index += if (text[index] == '\\') 2 else 1
        }
        return if (index < text.length && text[index] == quote) index + 1 else index
    }

    private const val RAW_STRING_DELIMITER = "\"\"\""


    private val PACKAGE = Regex("""^\s*package\s+(?<name>[\w.]+)""", RegexOption.MULTILINE)

    // Deliberately loose: a missed declaration can skip a test, because a name nothing matches
    // is read as "never loaded"; an extra one only forces a full run.
    private val TYPE_DECLARATION = Regex(
        """(?m)^[^\S\n]*(?:@\w[\w.]*(?:\([^)\n]*\))?\s+)*""" +
            """(?:(?:public|private|internal|protected|abstract|final|open|sealed|data|value|inner|static|annotation|enum|fun)\s+)*""" +
            """(?:class|interface|object|record|@interface|enum|typealias|trait)\s+(?<name>\w+)"""
    )

    // javac inlines `static final` primitives and Strings into dependents, so a file of only
    // constants or annotations may never be loaded; absence from the loaded union proves nothing.
    private val EXECUTABLE_MEMBER = Regex(
        """(?m)^[^\S\n]*(?:(?:public|private|internal|protected|abstract|final|open|override|suspend|operator|inline|static|synchronized|native|default)\s+)*""" +
            """(?:fun\s+\w+\s*\(|(?:[\w.<>\[\]?]+\s+)?\w+\s*\([^)]*\)\s*(?:throws [\w, .]+)?\{|init\s*\{|get\(\)|set\()"""
    )

    /** Where a base came from, so the report can say why this run selected what it did. */
    data class Base(val ref: String, val origin: String)

    /**
     * The merge base with the upstream or default branch, used when no base is named. Not `HEAD`,
     * where committed work would yield an empty change set. Null when none resolve.
     */
    fun defaultBase(git: Runner): Base? {
        mergeBase(git, "@{upstream}")?.let {
            return Base(it, "merge base with the branch upstream")
        }
        val originHead = git.run(listOf("symbolic-ref", "--short", "refs/remotes/origin/HEAD"))
            ?.firstOrNull()
        if (originHead != null) {
            mergeBase(git, originHead)?.let {
                return Base(it, "merge base with $originHead")
            }
        }
        for (candidate in listOf("origin/main", "origin/master", "main", "master")) {
            mergeBase(git, candidate)?.let {
                return Base(it, "merge base with $candidate")
            }
        }
        return null
    }

    private fun mergeBase(git: Runner, ref: String): String? =
        git.run(listOf("merge-base", "HEAD", ref))?.firstOrNull()?.takeIf(String::isNotBlank)

    /**
     * Paths changed against [against], including uncommitted and untracked work. Null when git
     * cannot answer, never empty: empty means "nothing changed", while null forces a full run.
     * Untracked files below [buildOutput], from [WorkingTree.buildOutput], and those [buildState]
     * holds are left out.
     */
    fun changedPaths(
        git: Runner,
        projectDir: File,
        against: String,
        buildOutput: Collection<String> = emptyList(),
        buildState: (String) -> Boolean = { false },
    ): List<String>? {
        requireSingleCommit(against)
        val tracked = trackedPaths(git, projectDir, against) ?: return null
        // A tracked path is never build state: only the untracked list is filtered.
        val untracked = untrackedPaths(git, buildOutput)?.filterNot(buildState) ?: return null
        return (tracked + untracked).distinct()
    }

    private fun requireSingleCommit(against: String) {
        // A leading dash would be read as a git option (`--output=<path>` writes files). Refused
        // rather than ignored, so a rejected base never silently becomes HEAD.
        if (against.startsWith("-")) {
            throw IllegalArgumentException(
                "[yoriwake] ${SettingNames.BASE} must be a git revision, but starts with a dash: " +
                    against
            )
        }
        if (against.contains("..")) {
            throw IllegalArgumentException(
                "[yoriwake] ${SettingNames.BASE} must name a single commit, not a range: $against. " +
                    "A range makes git compare two commits and ignore uncommitted work, so " +
                    "changes in the working tree would not be selected on."
            )
        }
    }

    /** A commit, by its full sha and its message's first line. */
    data class Commit(val sha: String, val subject: String)

    /** What the commit messages a run selects over say about running everything. */
    sealed interface CommitScan {
        /**
         * [marked] is the newest commit with a `yoriwake: full` line, or null; [hints] are the
         * commits with a `yoriwake:` line that is not one.
         */
        data class Read(val marked: Commit?, val hints: List<Commit>) : CommitScan

        /** git could not list the messages, so whether one asks for a full run is unknown. */
        data class Failed(val reason: String) : CommitScan
    }

    /**
     * Reads the message of every commit in `[since]..HEAD`, and HEAD's own when that range is
     * empty, for a line asking for a full run. One `git log`, parsed here: `--grep`'s regex dialect
     * depends on how git was built.
     */
    fun scanCommitMessages(git: (List<String>) -> String?, since: String): CommitScan {
        requireSingleCommit(since)
        // NUL-terminated records: git refuses a NUL in a commit message, while any other byte, a
        // separator a format could pick included, may be in one and would cut the message short.
        val format = "--format=%H %P%n%B"
        // The encoding is named, as a clone's configuration can have git write another one.
        val ranged = git(listOf("log", "-z", "--encoding=UTF-8", format, "--end-of-options", "$since..HEAD"))
            ?: return CommitScan.Failed("git log $since..HEAD could not answer")
        // A shallow clone ends some lines of history early, and says of the commit there that it has no parents.
        val endsEarly = ranged.split('\u0000').any { it.isNotBlank() && ' ' !in it.substringBefore('\n').trim() }
        if (endsEarly && git(listOf("rev-parse", "--is-shallow-repository"))?.trim() == "true") {
            return CommitScan.Failed("the clone is shallow and leaves out commits of $since..HEAD, whose messages are not known")
        }
        val raw = ranged.ifBlank {
            git(listOf("log", "-1", "-z", "--encoding=UTF-8", format, "--end-of-options", "HEAD"))
                ?: return CommitScan.Failed("git log HEAD could not answer")
        }
        val commits = raw.split('\u0000').mapNotNull { record ->
            val sha = record.substringBefore('\n').trim().substringBefore(' ').takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val lines = record.substringAfter('\n', "").lines()
            Commit(sha, lines.firstOrNull { it.isNotBlank() }.orEmpty().trim()) to lines
        }
        val marked = commits.firstOrNull { (_, lines) -> lines.any(::isFullRunMarker) }?.first
        val hints = commits.filter { (_, lines) -> lines.any { HINT.containsMatchIn(it) && !isFullRunMarker(it) } }
            .map { it.first }
        return CommitScan.Read(marked, hints)
    }

    /** A whole line of `yoriwake: full`, in any case, with any spacing around the colon and the line. */
    fun isFullRunMarker(line: String): Boolean = MARKER.matches(line.trim())

    private val MARKER = Regex("""yoriwake\s*:\s*full""", RegexOption.IGNORE_CASE)

    private val HINT = Regex("""^\s*yoriwake\s*:""", RegexOption.IGNORE_CASE)

    /** A local or remote-tracking branch: [shown] as a person writes it, [name] without its remote. */
    data class BranchRef(val shown: String, val name: String)

    /** What is checked out, as far as a branch policy needs to know. */
    sealed interface CheckedOut {
        data class Branch(val name: String) : CheckedOut

        /** [containing] lists every branch whose tip is HEAD or a descendant of it. */
        data class Detached(val containing: List<BranchRef>) : CheckedOut

        /** git could not say, so whether a listed branch is checked out is unknown. */
        data class Failed(val reason: String) : CheckedOut
    }

    /**
     * The checked-out branch or, on a detached HEAD, the branches that contain it. Every command
     * here exits 0 for every ordinary answer, so only git failing reads as [CheckedOut.Failed]. A
     * remote-tracking ref counts only under a remote `git remote` lists, so a pull request's
     * `refs/remotes/pull/<n>/merge` is not a branch. Tags are never read.
     */
    fun checkedOut(git: (List<String>) -> String?): CheckedOut {
        val symbolic = git(listOf("rev-parse", "--symbolic-full-name", "HEAD"))?.trim()
            ?: return CheckedOut.Failed("git rev-parse --symbolic-full-name HEAD could not answer")
        if (symbolic.startsWith(LOCAL)) return CheckedOut.Branch(symbolic.removePrefix(LOCAL))
        if (symbolic != "HEAD") {
            return CheckedOut.Failed("git rev-parse --symbolic-full-name HEAD answered '$symbolic'")
        }
        val refs = git(listOf("for-each-ref", "--contains", "HEAD", "--format=%(refname)", "refs/heads", "refs/remotes"))
            ?: return CheckedOut.Failed("git for-each-ref --contains HEAD could not answer")
        val remotes = git(listOf("remote"))?.lines()?.map(String::trim)?.filter(String::isNotEmpty)
            ?: return CheckedOut.Failed("git remote could not answer")
        val containing = refs.lines().map(String::trim).filter(String::isNotEmpty).flatMap { ref ->
            if (ref.startsWith(LOCAL)) {
                listOf(ref.removePrefix(LOCAL).let { BranchRef(it, it) })
            } else {
                remotes.filter { ref.startsWith("$REMOTE$it/") }.map { remote ->
                    BranchRef(ref.removePrefix(REMOTE), ref.removePrefix("$REMOTE$remote/"))
                }
            }
        }
        return CheckedOut.Detached(containing)
    }

    private const val LOCAL = "refs/heads/"

    private const val REMOTE = "refs/remotes/"

    /** The tracked side of [changedPaths]: what `git diff` from [against] reports. */
    fun trackedPaths(git: Runner, projectDir: File, against: String): List<String>? {
        val tracked = diff(git, against) ?: return null
        // Only the diff list is rebased: `git diff --name-only` prints repo-relative paths, while
        // `git ls-files --others` prints cwd-relative ones.
        return rebaseToProject(git, projectDir, tracked)
    }

    // --no-renames: with rename detection git reports only the destination, and tests of the class
    // that left the old path are never selected. --ignore-submodules=none: a submodule whose
    // `ignore` setting hides its changes is still reported, as its path. Untracked files in it count
    // too: `untracked` would hide them in a submodule that sets no `ignore` at all.
    private fun diff(git: Runner, against: String): List<String>? = git.run(
        listOf(
            "diff", "--name-only", "--no-renames", "--ignore-submodules=none",
            "--end-of-options", against,
        )
    )

    /**
     * Each Kotlin source git pairs as moved since [against], at any similarity its rename detection
     * accepts: its path to the path it moved from, both as [trackedPaths] names them. Empty when git
     * could not answer, which leaves every move unpaired.
     */
    fun movedKotlinSources(git: Runner, projectDir: File, against: String): Map<String, String> {
        val listed = git.run(
            listOf(
                "diff", "--name-status", "--find-renames", "--diff-filter=R", "--ignore-submodules=none",
                "--end-of-options", against,
            )
        ) ?: return emptyMap()
        val pairs = listed.mapNotNull { line ->
            val fields = line.split('\t')
            if (fields.size != 3 || !fields[0].startsWith("R")) return@mapNotNull null
            val (_, old, moved) = fields
            if (old.endsWith(".kt") && moved.endsWith(".kt")) listOf(moved, old) else null
        }
        if (pairs.isEmpty()) return emptyMap()
        return rebaseToProject(git, projectDir, pairs.flatten()).chunked(2).associate { (moved, old) -> moved to old }
    }

    /**
     * The paths [trackedPaths] reports for [against] that lie outside the build's root, which it
     * leaves verbatim: as strings they cannot be told from root-relative ones. Null when git could
     * not answer.
     */
    fun outsideRoot(git: Runner, projectDir: File, against: String): List<String>? {
        requireSingleCommit(against)
        val tracked = diff(git, against) ?: return null
        val prefix = when (val found = rootPrefix(git, projectDir)) {
            null -> return null
            "" -> return emptyList()
            else -> found
        }
        return tracked.filterNot { it.startsWith("$prefix/") }
    }

    /**
     * The build's root directory relative to the repository's top, "" when they are the same, null
     * when git or the file system could not say.
     */
    internal fun rootPrefix(git: Runner, projectDir: File): String? {
        val top = git.run(listOf("rev-parse", "--show-toplevel"))
            ?.firstOrNull()?.takeIf(String::isNotBlank) ?: return null
        val root = runCatching { File(top).canonicalFile }.getOrNull() ?: return null
        val here = runCatching { projectDir.canonicalFile }.getOrNull() ?: return null
        if (root == here) {
            return ""
        }
        return here.relativeToOrNull(root)?.invariantSeparatorsPath?.trim('/')
    }

    /** The untracked side of [changedPaths], without what lies below [buildOutput]. */
    fun untrackedPaths(git: Runner, buildOutput: Collection<String> = emptyList()): List<String>? =
        // Ignored files are left out on purpose; `WorkingTree.drift` covers the ones that moved.
        // Kotlin's own state is left out of git's answer, not only of the change set: asked while
        // configuring, the answer is re-checked by the configuration cache, and what the Kotlin
        // plugin writes into an unignored `.kotlin/` would cost the next build its stored entry.
        git.run(
            listOf("ls-files", "--others", "--exclude-standard", "--", ".", ":(exclude,glob)**/.kotlin/**") +
                WorkingTree.leavingOut(buildOutput)
        )

    /**
     * The untracked paths no diff from [against] reports: one a base tracked, since removed from the
     * index, is a change. What lies below [buildOutput] is left out as [untrackedPaths] does. Null when
     * git could not answer.
     */
    fun untrackedSince(
        git: Runner, projectDir: File, against: List<String>, buildOutput: Collection<String> = emptyList(),
    ): Set<String>? {
        val untracked = untrackedPaths(git, buildOutput)?.toSet() ?: return null
        return against.fold(untracked) { left, base -> left - (trackedPaths(git, projectDir, base) ?: return null).toSet() }
    }

    // Rebases repo-relative paths onto the build's root. Paths outside it stay verbatim, so they
    // remain unmappable and force.
    internal fun rebaseToProject(
        git: Runner,
        projectDir: File,
        paths: List<String>,
    ): List<String> {
        val prefix = rootPrefix(git, projectDir)?.takeIf { it.isNotEmpty() } ?: return paths
        return paths.map { path ->
            if (path.startsWith("$prefix/")) path.removePrefix("$prefix/") else path
        }
    }

    /**
     * Every path `git status` reports, untracked files included and ignored ones not, and each edit git was
     * told to overlook: empty for a clean tree, null when git could not answer. An untracked path [buildState]
     * holds is left out, and so is an untracked file of Kotlin's own state, as the change set leaves it out.
     */
    fun status(git: Runner, buildState: (String) -> Boolean = { false }): List<String>? {
        // A changed submodule is not clean, whatever its `ignore` setting says.
        val said = git.run(listOf("status", "--porcelain", "--untracked-files=all", "--ignore-submodules=none")) ?: return null
        val overlooked = git.run(OVERLOOKED)?.flatMap(::overlookedIn) ?: return null
        return said.filterNot { line ->
            line.startsWith("?? ") && line.removePrefix("?? ").let { buildState(it) || NotRead.isKotlinState(it) }
        } + overlooked.filterNot { it.leftOut }.map { " M ${it.path}" }
    }

    fun head(git: Runner): String? =
        git.run(listOf("rev-parse", "HEAD"))?.firstOrNull()?.takeIf(String::isNotBlank)

    /** The commit [name] stands for, or null where git names none. */
    fun commitOf(git: Runner, name: String): String? =
        git.run(listOf("rev-parse", "--verify", "--quiet", "$name^{commit}"))?.firstOrNull()?.takeIf(String::isNotBlank)

    /** One git command: memoised at configuration time by the front end, directly in a task action. */
    fun interface Runner {
        fun run(arguments: List<String>): List<String>?
    }

    /** Runs git directly in a task action; touches no configuration-time state. */
    fun directRunner(projectDir: File): Runner = Runner { arguments ->
        // Guarded: an InterruptedException on a cancelled build would otherwise fail the host's
        // build from inside the capture finalizer. Could-not-answer forces a full run.
        val output = runCatching { exec(projectDir, arguments) }.getOrDefault(FAILED)
        if (output == FAILED || output == TIMED_OUT) null
        else output.lines().filter(String::isNotBlank)
    }

    /**
     * [directRunner], with the answers that cannot move with HEAD or the work tree kept in [memo] and
     * given again: the repository's top level, a path git names, and the merge base of two commits
     * named by id. Every other command is asked afresh, as is one git could not answer. The list is
     * fixed here, so a new git call is asked afresh unless added to it.
     */
    fun memoisingRunner(
        projectDir: File,
        memo: java.util.concurrent.ConcurrentMap<String, List<String>>,
        direct: Runner = directRunner(projectDir),
    ): Runner {
        val root = projectDir.absolutePath
        return Runner { arguments ->
            if (!cannotMove(arguments)) return@Runner direct.run(arguments)
            val key = (listOf(root) + arguments).joinToString("\u0000")
            memo[key] ?: direct.run(arguments)?.also { memo.putIfAbsent(key, it) }
        }
    }

    private val COMMIT_ID = Regex("[0-9a-f]{40}|[0-9a-f]{64}")

    private fun cannotMove(arguments: List<String>): Boolean = when {
        arguments == listOf("rev-parse", "--show-toplevel") -> true
        arguments.size == 3 && arguments[0] == "rev-parse" && arguments[1] == "--git-path" -> true
        arguments.size == 4 && arguments[0] == "merge-base" && arguments[1] == "--end-of-options" ->
            COMMIT_ID.matches(arguments[2]) && COMMIT_ID.matches(arguments[3])
        else -> false
    }

    /** git's whole output, unsplit, for `-z` listings -- or null when it could not answer. */
    internal fun rawGit(workingDir: File, arguments: List<String>): String? {
        val output = runCatching { exec(workingDir, arguments) }.getOrDefault(FAILED)
        return if (output == FAILED || output == TIMED_OUT) null else output
    }

    /**
     * [rawGit] in [workingDir] whatever repository this build was started in: git hands a hook and an alias the
     * directory and index of the worktree they run in, which would answer for every other worktree too.
     */
    // From all of this build's variables but those: any other may say how git runs.
    internal fun rawGitIn(workingDir: File, arguments: List<String>, given: Map<String, String> = emptyMap()): String? {
        val output = runCatching { spawn(workingDir, arguments, ofItsOwn(given)) }.getOrDefault(FAILED)
        return if (output == FAILED || output == TIMED_OUT) null else output
    }

    private fun ofItsOwn(given: Map<String, String> = emptyMap()) = System.getenv() + given - OF_ONE_WORKTREE

    private val OF_ONE_WORKTREE = setOf(
        "GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR", "GIT_PREFIX", "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES",
    )

    /** Sentinel for "git could not answer", never to be confused with "git said nothing". */
    internal const val FAILED = "\u0000yoriwake-git-failed"

    /** Like [FAILED] to every caller, but lets the diagnostic report a hung git separately. */
    internal const val TIMED_OUT = "\u0000yoriwake-git-timed-out"

    internal const val TIMEOUT_SECONDS = 30L

    /**
     * What git is told beside each question, so that it answers for the commits and files that are there. A
     * clone a CI system uses again, and any developer's, keeps what an earlier build left in it, and each of
     * these can keep a change out of git's answer: objects that `git replace` shows in place of others, a
     * hook that says which files to look at (`core.fsmonitor`), a weaker look at a file's time and size, a
     * diff of the current directory alone, no word of a submodule's new files, names compared without letter
     * case where the file system tells it apart. As `-c` settings they hold in a submodule's own repository too.
     */
    internal fun settings(letterCase: LetterCase): List<String> = listOfNotNull(
        "core.useReplaceRefs=false",
        "core.fsmonitor=false",
        "core.trustctime=true",
        "core.checkStat=default",
        "diff.relative=false",
        "log.showSignature=false",
        "status.showUntrackedFiles=all",
        "advice.graftFileDeprecated=false",
        "core.ignoreCase=false".takeUnless { letterCase.ignored() },
    ).flatMap { listOf("-c", it) }

    /**
     * As [settings], for the file that gives commits other parents (`.git/info/grafts`), which no setting turns
     * off. git reads `/dev/null` as an empty file on Windows too.
     */
    private val NO_GRAFTS = "GIT_GRAFT_FILE" to "/dev/null"

    /** Which make git read a path it is given otherwise; one given to git itself (`git --literal-pathspecs`) reaches a hook. */
    private val PATHSPECS = setOf("GIT_LITERAL_PATHSPECS", "GIT_GLOB_PATHSPECS", "GIT_NOGLOB_PATHSPECS", "GIT_ICASE_PATHSPECS")

    /**
     * Asks for the files git was told to take as unchanged (`git update-index --assume-unchanged`,
     * `--skip-worktree`), whose edits no answer of its names. Not answered as git would: [exec] compares each with
     * the index and gives what [overlookedIn] reads, those of the whole repository, as a file beside the build's
     * own directory counts too.
     */
    internal val OVERLOOKED = listOf("ls-files", "-v", "--stage", "-z", "--", ":/")

    /**
     * What git overlooks, relative to where [OVERLOOKED] was asked: a marked file that holds something else than the
     * index says, or a submodule with one in it. [leftOut] is a file that is not there and marked skip-worktree, as
     * a sparse checkout does with all it leaves out, or a submodule that is not checked out: no edit, yet gone for a
     * test that reads it.
     */
    internal class Overlooked(val path: String, val leftOut: Boolean)

    /** What an answer to [OVERLOOKED] holds. */
    internal fun overlookedIn(answer: String): List<Overlooked> =
        answer.split('\u0000').filter(String::isNotEmpty).map { Overlooked(it.substring(1), leftOut = it[0] == LEFT_OUT) }

    private const val LEFT_OUT = '-'
    private const val EDITED = '+'

    /** One git invocation, or a sentinel; shared so configuration and execution ask alike. */
    internal fun exec(workingDir: File, arguments: List<String>): String {
        if (arguments == OVERLOOKED) return overlooked(workingDir)
        if ("--ignore-submodules=none" !in arguments) return spawn(workingDir, arguments)
        // The flag reaches only this repository's own `.gitmodules`: git learns whether a submodule
        // is dirty by running status inside it, where that submodule's `.gitmodules` still applies,
        // so a submodule nested in it with `ignore = all` hides an edit from every answer. Settings
        // given with -c reach those nested runs too.
        val overrides = nestedIgnoreOverrides(workingDir) ?: return FAILED
        return spawn(workingDir, overrides + arguments)
    }

    /**
     * `-c submodule.<name>.ignore=none` for every submodule the `.gitmodules` of the repository
     * holding [workingDir] names, and every one the `.gitmodules` of a checked-out submodule names,
     * at any depth; empty when there is none, null when git did not answer in time or a name cannot
     * be passed. Read from the files rather than with `git submodule foreach`, which fails outright
     * on a gitlink that `.gitmodules` does not name.
     */
    private fun nestedIgnoreOverrides(workingDir: File): List<String>? {
        val top = generateSequence(workingDir.absoluteFile) { it.parentFile }.firstOrNull { File(it, ".git").exists() }
            ?: return emptyList()
        val names = mutableListOf<String>()
        val seen = HashSet<File>()
        val pending = ArrayDeque(listOf(top))
        while (pending.isNotEmpty()) {
            val dir = pending.removeFirst()
            if (!File(dir, ".gitmodules").isFile || !seen.add(runCatching { dir.canonicalFile }.getOrDefault(dir))) continue
            val listed = spawn(dir, listOf("config", "-z", "--file", ".gitmodules", "--get-regexp", "^submodule\\..*\\.path$"))
            if (listed == TIMED_OUT) return null
            // One `submodule.<name>.path` NUL `<path>` record each, as a name or a path may hold a space;
            // nothing, or a file git cannot read, names none.
            if (listed == FAILED) continue
            for (record in listed.split('\u0000')) {
                val key = record.substringBefore('\n')
                if (!key.startsWith("submodule.") || !key.endsWith(".path") || '\n' !in record) continue
                names += key.removePrefix("submodule.").removeSuffix(".path")
                pending.addLast(File(dir, record.substringAfter('\n')))
            }
        }
        // -c splits its argument at the first `=`, so such a name cannot be overridden: answer as git
        // would when it cannot, which runs everything.
        if (names.any { '=' in it }) return null
        return names.distinct().flatMap { listOf("-c", "submodule.$it.ignore=none") }
    }

    private fun overlooked(workingDir: File): String {
        val root = workingDir.absoluteFile
        // Both the listing a map is dated by and the one a run selects on ask this, so neither has an answer then.
        if (looksElsewhere(root, System.getenv()) { top -> generateSequence(root.canonicalFile, File::getParentFile).any { Files.isSameFile(it.toPath(), top) } }) {
            return FAILED
        }
        return overlookedOf(root, System.getenv())?.joinToString("\u0000") { (if (it.leftOut) LEFT_OUT else EDITED) + it.path } ?: FAILED
    }

    /**
     * Whether what git takes for the top of the working tree at [directory] is a place that, by [holds], is not it, as
     * a `core.worktree` left in the clone's configuration makes it: git's answers are then of other files. git is asked
     * only where a configuration names one, so nearly every build starts no process for it.
     */
    private fun looksElsewhere(directory: File, variables: Map<String, String>, holds: (Path) -> Boolean): Boolean {
        if (!mayNameWorktree(directory)) return false
        val said = spawn(directory, listOf("rev-parse", "--show-toplevel"), variables)
        if (said == FAILED || said == TIMED_OUT) return true
        return runCatching { !holds(File(said.trimEnd('\n', '\r')).toPath()) }.getOrDefault(false)
    }

    /**
     * Whether a configuration of the repository that holds [directory] has the word: git takes a working tree's place
     * from the repository's own files alone, no file they include and none of the user's. True when one cannot be read.
     */
    private fun mayNameWorktree(directory: File): Boolean = runCatching {
        val git = generateSequence(directory) { it.parentFile }.map { File(it, ".git") }.firstOrNull(File::exists) ?: return false
        // A linked worktree's and a submodule's is a file that names the repository.
        val own = if (git.isDirectory) git else git.parentFile.resolve(git.readText().trim().removePrefix("gitdir:").trim())
        val common = File(own, "commondir").takeIf(File::isFile)?.let { own.resolve(it.readText().trim()) } ?: own
        listOf(File(common, "config"), File(own, "config.worktree")).any { it.isFile && it.readText().contains("worktree", ignoreCase = true) }
    }.getOrDefault(true)

    /** One entry of the index, as `ls-files -v --stage` prints it: `<tag> <mode> <blob> <stage>\t<path>`. */
    private class Entry(record: String) {
        private val fields = record.substringBefore('\t').split(' ')
        val path = record.substringAfter('\t')
        /** The tag is S for skip-worktree, and in lower case for assume-unchanged. */
        val marked = fields[0] == "S" || fields[0][0].isLowerCase()
        val skipped = fields[0].equals("S", ignoreCase = true)
        val mode = fields[1]
        val blob = fields[2]
    }

    /** Those of the repository checked out in [directory] and of its submodules; null when git did not answer. */
    private fun overlookedOf(directory: File, variables: Map<String, String>): List<Overlooked>? {
        val listed = spawn(directory, OVERLOOKED, variables)
        if (listed == FAILED || listed == TIMED_OUT) return null
        val entries = listed.splitToSequence('\u0000').filter(String::isNotEmpty).map(::Entry).filter { it.marked || it.mode == SUBMODULE }
            // One this JVM cannot name on this file system cannot be there, nor be read by a test.
            .mapNotNull { one -> runCatching { one to File(directory, one.path).toPath() }.getOrNull() }.toList()
        val (there, gone) = entries.partition { Files.exists(it.second, LinkOption.NOFOLLOW_LINKS) }
        val (submodules, marked) = there.partition { it.first.mode == SUBMODULE }
        // git says nothing of one whose directory is empty, and nothing again once its files are there.
        val notCheckedOut = submodules.filter { (_, path) -> !Files.exists(path.resolve(".git")) && path.toFile().list()?.isEmpty() == true }
        val inside = submodules.associate { (one, path) -> one to (overlookedInside(path) ?: return null) }
        val changed = submodules.filter { (one, path) ->
            one.marked && Files.exists(path.resolve(".git")) || inside.getValue(one).any { !it.leftOut }
        }.toMutableList()
        val other = marked.filterNot { (one, path) -> sameKind(one.mode, path) && runCatching { blobOf(path, one.blob.length) }.getOrNull() == one.blob }
        // git itself for the rest, as it may keep a file otherwise than it writes it: line endings, Git LFS.
        val (converted, others) = other.partition { (one, path) -> sameKind(one.mode, path) && Files.isRegularFile(path) }
        changed += others
        converted.chunked(MOST_HASHED).forEach { some ->
            val said = spawn(directory, listOf("hash-object", "--") + some.map { it.first.path }, variables).trim().lines()
            changed += some.filterIndexed { i, (one, _) -> said.size != some.size || said[i] != one.blob }
        }
        // git reports one that is gone and carries no mark.
        return gone.filter { it.first.marked }.map { Overlooked(it.first.path, leftOut = it.first.skipped) } +
            notCheckedOut.map { Overlooked(it.first.path, leftOut = true) } +
            // Named by itself, as the submodule that holds it would read as changed for ever.
            inside.flatMap { (one, found) -> found.filter { it.leftOut }.map { Overlooked("${one.path}/${it.path}", leftOut = true) } } +
            changed.map { Overlooked(it.first.path, leftOut = false) }
    }

    /**
     * What git overlooks in the submodule at [path]: its marked files, or all of it where its files stand
     * without a repository, of which git says nothing. Null when it cannot be told.
     */
    private fun overlookedInside(path: Path): List<Overlooked>? {
        val directory = path.toFile()
        if (!Files.exists(path.resolve(".git"))) return if (directory.list()?.isNotEmpty() == true) listOf(Overlooked("", leftOut = false)) else emptyList()
        // A hook's variables name the index of the repository it runs in, which is not this one's.
        if (looksElsewhere(directory, ofItsOwn()) { top -> Files.isSameFile(top, path) }) return null
        return overlookedOf(directory, ofItsOwn())
    }

    /**
     * Whether what is at [path] is of the kind [mode] says: a link or a file, one that can be executed or not.
     * Windows has neither, as git's own answers there.
     */
    private fun sameKind(mode: String, path: Path): Boolean =
        File.separatorChar == '\\' || if (Files.isSymbolicLink(path)) mode == "120000" else mode == (if (Files.isExecutable(path)) "100755" else "100644")

    /** The mode of a submodule in the index. */
    private const val SUBMODULE = "160000"

    /** Named on one command line. */
    private const val MOST_HASHED = 50

    /** The id git gives the content of [file] as it stands, by the hash whose ids have [length] digits. */
    private fun blobOf(file: Path, length: Int): String {
        val content = if (Files.isSymbolicLink(file)) Files.readSymbolicLink(file).toString().toByteArray() else Files.readAllBytes(file)
        val digest = MessageDigest.getInstance(if (length == 64) "SHA-256" else "SHA-1")
        digest.update("blob ${content.size}\u0000".toByteArray())
        return digest.digest(content).joinToString("") { "%02x".format(it) }
    }

    /**
     * The git this build's path names. A process started with variables of its own is looked up by the path
     * the daemon was started with, except on Windows.
     */
    private fun program(variables: Map<String, String>): String =
        if (File.separatorChar == '\\') "git"
        else variables["PATH"].orEmpty().split(File.pathSeparatorChar).filter { it.startsWith("/") }.map { File(it, "git") }
            .firstOrNull { it.isFile && it.canExecute() }?.path ?: "git"

    private fun spawn(workingDir: File, arguments: List<String>, variables: Map<String, String> = System.getenv()): String {
        val process = runCatching {
            ProcessBuilder(listOf(program(variables)) + settings(LetterCase.of(workingDir)) + arguments)
                .directory(workingDir)
                // stderr is discarded, not merged: git's advisory warnings (one CRLF notice per
                // file on Windows) would otherwise read as changed paths.
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                // All of this build's: with one set alone, a daemon's process would start with the others of
                // the build the daemon itself was started for.
                .apply { environment().run { clear(); putAll(variables - PATHSPECS + NO_GRAFTS) } }
                .start()
        }.getOrNull() ?: return FAILED

        // Read on another thread, so a git that blocks mid-output still hits the timeout. Read
        // whole, not by line: `-z` listings are NUL-separated and a path may contain '\r'.
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                output.append(process.inputStream.bufferedReader().readText())
            }
        }
        reader.isDaemon = true
        reader.start()

        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1_000)
            return TIMED_OUT
        }
        reader.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
        return if (process.exitValue() != 0) FAILED else output.toString()
    }
}
