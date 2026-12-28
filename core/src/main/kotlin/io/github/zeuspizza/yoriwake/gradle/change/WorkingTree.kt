package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * What the working tree held beyond what HEAD pins down when the map was captured, and which of it
 * has moved since.
 *
 * A capture commit says nothing about uncommitted, untracked or ignored files, so `git diff` from it
 * cannot see a reverted dirty edit or an edited ignored fixture. A capture hashes every path HEAD
 * does not pin; a selecting run adds every such path whose content moved or that the snapshot never
 * saw. It only ever adds paths. Hashes, not presence, because builds regenerate ignored files.
 *
 * Paths are relative to the build's root, like [ChangeDetection.changedPaths].
 */
internal object WorkingTree {

    /** Beside `capture-commit`, and written under the same gate: see [CoverageDecoder.decode]. */
    const val SNAPSHOT_FILE = "worktree-snapshot"

    /**
     * Every tracked path's stat token where a capture starts, once per build for every map. Beside
     * the maps' directory, not in it, which holds only maps.
     */
    const val STATS_PENDING_FILE = "yoriwake-capture-stats.pending"

    /** The untracked and ignored tree where a capture starts, once per build for every map; as [STATS_PENDING_FILE]. */
    const val SNAPSHOT_PENDING_FILE = "yoriwake-capture-snapshot.pending"

    private const val START_ID = "yoriwake-start"

    private const val HEADER = "yoriwake-worktree-snapshot 1"
    private const val STATS_HEADER = "yoriwake-capture-stats 1"
    private const val TOKEN_ABSENT = "-"
    private const val TOKEN_UNREADABLE = "?"

    /** Stands for the stat of a file in the worktree a map was copied from; no file's token. */
    private const val TOKEN_ELSEWHERE = "elsewhere"

    /** The last field of a Unix stat token: whether the file can be executed. */
    private const val EXECUTABLE = "x"
    private const val NOT_EXECUTABLE = "-"

    /** The size, the times of the last change of content and of anything, the inode and [EXECUTABLE] or not. */
    private const val UNIX_FIELDS = 5
    private const val FOOTER = "end"

    /**
     * How close to the snapshot a file's mtime may be before its stat is not trusted. git calls such
     * an entry "racily clean": an edit in the same timestamp tick as the hash, of the same size,
     * leaves the stat unchanged. Two seconds covers FAT's granularity and a little clock skew.
     */
    private const val RACY_MILLIS = 2_000L

    sealed interface State
    data class Present(val stat: String, val mtimeMillis: Long, val sha: String) : State
    /**
     * A present path whose content the map keeps keyed or withheld, as [ValueDigests] stores it.
     * Without its stat, whose size would tell how long a secret is.
     */
    data class Hidden(val form: String) : State
    /** A present path in a start file, readable by the process that wrote it alone; see [onceOf]. */
    data class Once(val mac: String) : State
    object Absent : State
    /** Could not be read as one regular file. Never equal to anything, so it always reports. */
    object Unknown : State

    class Snapshot(val takenMillis: Long, val entries: Map<String, State>)

    sealed interface Drift {
        /** Paths to add to the change set; empty means nothing moved. */
        data class Moved(val paths: Set<String>) : Drift
        /** git could not list the tree: no change set, exactly as a failed `git diff`. */
        object Unlisted : Drift
        /** The map exists and what it saw of the tree is unknown, so the run refuses. */
        data class Unknown(val kind: RefusalKind, val reason: String) : Drift
    }

    /**
     * Build output and Gradle's own state, as paths relative to [rootDir]: rewritten by every build
     * and never read by tests by path.
     */
    fun excluded(rootDir: File, buildDirs: Collection<String>): List<String> =
        // Empty would exclude the whole tree.
        buildDirs.mapNotNull { relative(rootDir, it) }.filter(String::isNotEmpty).distinct().sorted()

    /** [dir] relative to [rootDir], "" for the root itself, null for one outside what a listing of the root sees. */
    private fun relative(rootDir: File, dir: String): String? =
        File(dir).relativeToOrNull(rootDir)?.invariantSeparatorsPath?.trim('/')?.takeIf { it != ".." && !it.startsWith("../") }

    /**
     * Those of [excluded]'s directories whose untracked files are no change, ignored by git or not:
     * all but one that is or holds the directory of a module in [moduleDirs], that module's `src` or
     * one of [sourceDirs], where a new file may be a source.
     */
    fun buildOutput(
        rootDir: File,
        buildDirs: Collection<String>,
        moduleDirs: Collection<String>,
        sourceDirs: Collection<String> = emptyList(),
    ): List<String> {
        val holdSources = (moduleDirs.map { "$it/src" } + sourceDirs).mapNotNull { relative(rootDir, it) }.flatMapTo(HashSet()) { dir ->
            generateSequence(dir) { it.substringBeforeLast('/', "").ifEmpty { null } }
        }
        return excluded(rootDir, buildDirs).filterNot(holdSources::contains)
    }

    /** The pathspecs that leave [dirs], relative to where git runs, out of a listing. */
    fun leavingOut(dirs: Collection<String>): List<String> = dirs.map { ":(exclude,literal)$it" }

    private fun isExcluded(
        path: String,
        excluded: Set<String>,
        isGradleBuild: (String) -> Boolean,
        withIdeState: Boolean,
    ): Boolean {
        val directories = path.split('/').dropLast(1)
        // `.kotlin` is the Kotlin Gradle plugin's state beside `.gradle`: a marker per live
        // compiler session, so every run that starts a new daemon would otherwise force.
        // `.intellijPlatform` is the IntelliJ Platform Gradle Plugin's cache, written into the root
        // during the build, after the change set is taken, and read by no test by path.
        return ".gradle" in directories || ".kotlin" in directories || ".git" in directories ||
            ".intellijPlatform" in directories ||
            (withIdeState && NotRead.isIdeState(path)) ||
            isUnderExcluded(path, excluded) ||
            directories.indices.any { i ->
                directories[i] == "build" && isGradleBuild(directories.subList(0, i).joinToString("/"))
            }
    }

    /**
     * Whether [path] is one of [excluded] or below one: the path itself and each prefix ending at
     * a `/`, looked up. Its cost follows the path's depth, not the project count, which on a build
     * with hundreds of projects and a quarter of a million ignored files is minutes.
     */
    private fun isUnderExcluded(path: String, excluded: Set<String>): Boolean {
        if (path in excluded) return true
        var slash = path.indexOf('/')
        while (slash >= 0) {
            if (path.substring(0, slash) in excluded) return true
            slash = path.indexOf('/', slash + 1)
        }
        return false
    }

    /**
     * Whether a path is build output, Gradle's own state or, with [withIdeState], an IDE's, as the
     * listing below leaves out.
     */
    fun buildState(rootDir: File, excluded: Collection<String>, withIdeState: Boolean = true): (String) -> Boolean {
        val isGradleBuild = gradleBuildAt(rootDir)
        val excludedSet = excluded.toHashSet()
        return { path -> isExcluded(path, excludedSet, isGradleBuild, withIdeState) }
    }

    private val BUILD_SCRIPTS =
        listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")

    /**
     * Whether [dir], relative to [rootDir], holds a Gradle build script. Its `build/` is then build
     * output even when this build does not configure that project: `buildSrc`, an included build,
     * a TestKit project a test wrote. This build knows none of their build directories, and a test
     * suite that runs builds writes thousands of files there.
     */
    private fun gradleBuildAt(rootDir: File): (String) -> Boolean {
        val seen = HashMap<String, Boolean>()
        return { dir ->
            seen.getOrPut(dir) {
                val at = if (dir.isEmpty()) rootDir else File(rootDir, dir)
                BUILD_SCRIPTS.any { File(at, it).isFile }
            }
        }
    }

    /**
     * Every path HEAD does not pin: tracked files that differ from it (deleted ones included), those git
     * was told to take as unchanged, and every untracked file, ignored or not, except build output. Null
     * when git could not answer.
     *
     * Tracked paths are not excluded: a tracked file is never regenerated noise.
     */
    fun listing(
        rootDir: File,
        excluded: Collection<String>,
        git: (List<String>) -> String? = { ChangeDetection.rawGit(rootDir, it) },
    ): List<String>? = askGit(excluded, git)?.let { filter(rootDir, excluded, it) }

    /** git's answers [listing] is filtered from: two NUL-separated as git printed them, and what it was told to overlook. */
    class GitListing(val tracked: String, val untracked: String, val overlooked: List<String>)

    fun askGit(excluded: Collection<String>, git: (List<String>) -> String?): GitListing? {
        // As in ChangeDetection.trackedPaths: a submodule's `ignore` setting must not hide it.
        val tracked = git(
            listOf("diff", "--name-only", "--no-renames", "--ignore-submodules=none", "--relative", "-z", "HEAD")
        ) ?: return null
        // Those left out too: one that was there at the capture is gone for the tests that read it.
        val overlooked = ChangeDetection.overlookedIn(git(ChangeDetection.OVERLOOKED) ?: return null).map { it.path }
        // The pathspecs spare git the walk, and keep what the Kotlin Gradle plugin writes during a
        // build out of git's answer: the configuration cache re-checks that answer, and a build that
        // wrote `.kotlin` would cost the next one its stored entry. The filter below is what decides.
        val untracked = git(
            listOf("ls-files", "-z", "--others", "--", ".", ":(exclude,glob)**/.gradle/**", ":(exclude,glob)**/.kotlin/**") +
                leavingOut(excluded)
        ) ?: return null
        return GitListing(tracked, untracked, overlooked)
    }

    fun filter(rootDir: File, excluded: Collection<String>, said: GitListing): List<String>? {
        val isGradleBuild = gradleBuildAt(rootDir)
        val excludedSet = excluded.toHashSet()
        val paths = (said.tracked.split('\u0000') + said.overlooked +
            said.untracked.split('\u0000').filterNot { isExcluded(it, excludedSet, isGradleBuild, withIdeState = true) })
            .filter(String::isNotEmpty)
            .distinct()
        // A non-UTF-8 name decodes to U+FFFD and would read as a file that is always absent.
        return if (paths.any { '�' in it }) null else paths
    }

    /** Of this process: what it digests, no other can recompute, and none needs to. */
    private val onceKey = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }

    /** What tells [state] of [path] from any other that [untouched] would: its content and its stat but its ctime. */
    private fun onceOf(path: String, state: Present): String {
        val stat = state.stat.split(',').let { if (it.size == UNIX_FIELDS) it.filterIndexed { i, _ -> i != 2 } else it }
        return ValueDigests.hmac(onceKey, path, stat.joinToString(",") + "\u0000" + state.sha)
    }

    /**
     * The tree a capture's tests will see, from paths already [listing]ed, as a dated snapshot. One
     * that [hides] a path writes nothing of it another process could compare, for a host whose start
     * file lies where its maps' cache keeps it.
     */
    fun startSnapshot(rootDir: File, listed: List<String>, previousText: String?, hides: (String) -> Boolean = { false }): String {
        // Taken BEFORE anything is observed, so a file touched during the walk is racy, not trusted.
        val now = System.currentTimeMillis()
        val previous = previousText?.let(::parse)
        return render(Snapshot(now, listed.associateWith { path ->
            val state = observe(rootDir, path, previous)
            if (state is Present && hides(path)) Once(onceOf(path, state)) else state
        }))
    }

    /**
     * The stat token of every path HEAD pins, beside the directories left out of the listing, so the
     * end of a capture can see a tracked file that was rewritten and restored during it. The
     * maps of a build share this list, so it holds the tracked IDE files too; [reobserve] passes
     * them over for a map whose project does not count them.
     */
    fun startStats(rootDir: File, tracked: List<String>, excluded: Collection<String>): String {
        val isBuildState = buildState(rootDir, excluded, withIdeState = false)
        val kept = tracked.filterNot(isBuildState)
        return buildString {
            append(STATS_HEADER).append('\t').append(escape(excluded.joinToString("\u0000"))).append('\n')
            kept.forEach { path -> append(tokenOf(rootDir, path)).append('\t').append(escape(path)).append('\n') }
            append(FOOTER).append('\t').append(kept.size).append('\n')
        }
    }

    private fun parseStats(text: String): Pair<List<String>, Map<String, String>>? = runCatching {
        val lines = text.split('\n').dropLastWhile(String::isEmpty)
        val header = lines.first().split('\t')
        require(header.size == 2 && header[0] == STATS_HEADER)
        val footer = lines.last().split('\t')
        require(footer.size == 2 && footer[0] == FOOTER)
        val body = lines.subList(1, lines.size - 1)
        require(body.size == footer[1].toInt())
        val excluded = unescape(header[1]).split('\u0000').filter(String::isNotEmpty)
        excluded to body.associate { line ->
            val (token, path) = line.split('\t').also { require(it.size == 2) }
            unescape(path) to token
        }
    }.getOrNull()

    private fun tokenOf(rootDir: File, path: String): String =
        when (val stat = stat(File(rootDir, path).toPath())) {
            null -> TOKEN_ABSENT
            UNREADABLE -> TOKEN_UNREADABLE
            else -> stat.first
        }

    /**
     * The snapshot a dating capture writes once its tests have run, and its [MOVED_FILE] record;
     * see [reobserve].
     */
    class Reobserved(val undated: String, val moved: String)

    /**
     * The tree at the end of a capture, against [startText] and [statsText] read where it started:
     * every path whose stat token or content moved in between is written unknown, even when its
     * content returned, so later selecting runs keep it in their change set until the next capture.
     * A path whose token moved by its ctime alone is judged by its content: unknown only when that
     * moved.
     * The untracked and ignored ones among them are also recorded with how they moved; a path
     * unreadable at both ends is not. Null when either start file is missing or unreadable, or the
     * tree cannot be listed: the snapshot is then removed, and the next run refuses and captures.
     * Without [ideStateStrict] the stats of an IDE's files are passed over: naming one would change
     * what a later run finds changed. [hidden] gives what the map keeps of a path whose content digest
     * it may not hold, from that digest, and null for any other.
     */
    fun reobserve(
        rootDir: File,
        startText: String?,
        statsText: String?,
        git: (List<String>) -> String? = { ChangeDetection.rawGit(rootDir, it) },
        ideStateStrict: Boolean = false,
        hidden: (path: String, sha: String) -> String? = { _, _ -> null },
    ): Reobserved? {
        val start = startText?.let(::parse) ?: return null
        val (excluded, tracked) = statsText?.let(::parseStats) ?: return null
        val stats = if (ideStateStrict) tracked else tracked.filterKeys { !NotRead.isIdeState(it) }
        val said = askGit(excluded, git) ?: return null
        val listed = filter(rootDir, excluded, said) ?: return null
        val now = System.currentTimeMillis()
        val entries = HashMap<String, State>()
        val moves = HashMap<String, Move>()
        (start.entries.keys + listed).forEach { path ->
            val recorded = start.entries[path]
            val current = observe(rootDir, path, start)
            if (recorded != null && untouched(path, recorded, current)) {
                entries[path] = current
                return@forEach
            }
            entries[path] = Unknown
            // HEAD pins a tracked path, whatever happened to it during the capture.
            if (path in stats || (recorded === Unknown && current === Unknown)) return@forEach
            val absentAtStart = recorded == null || recorded === Absent
            moves[path] = when {
                absentAtStart && current !== Absent -> Move.CREATED
                !absentAtStart && current === Absent -> Move.DELETED
                else -> Move.CHANGED
            }
        }
        stats.forEach { (path, token) ->
            // Not in the listing, so git found its content equal to HEAD's: a ctime-only change
            // (a hard link added, as Maven 4 does to every POM it installs) left it as it was.
            if (path !in entries) {
                val now = tokenOf(rootDir, path)
                if (touched(token, now) && !onlyCtimeMoved(token, now)) entries[path] = Unknown
            }
        }
        // Git's own answer too: the stats leave out a tracked file below a build directory.
        val pinned = tracked.keys + said.tracked.split('\u0000') + said.overlooked
        val kept = entries.mapValues { (path, state) ->
            val form = (state as? Present)?.let { hidden(path, it.sha) }
            when {
                form == null -> state
                // A dirty edit git no longer reports once it is reverted: withheld, nothing would.
                path in pinned && !ValueDigests.isKeyed(form) -> Unknown
                else -> Hidden(form)
            }
        }
        return Reobserved(render(Snapshot(now, kept)), renderMoves(Moves(now, moves)))
    }

    /**
     * The untracked and ignored paths that moved during the map's last dating capture, written
     * beside [SNAPSHOT_FILE] and under the same gate. It only explains a forced run; selection
     * never reads it.
     */
    const val MOVED_FILE = "capture-moved"

    private const val MOVED_HEADER = "yoriwake-capture-moved 1"

    enum class Move(val token: String) { CREATED("created"), CHANGED("changed"), DELETED("deleted") }

    /** [paths] moved during the capture whose snapshot was taken at [takenMillis]. */
    class Moves(val takenMillis: Long, val paths: Map<String, Move>)

    /** One sorted line per path; the footer's count refuses a file cut short, as [render]'s does. */
    internal fun renderMoves(moves: Moves): String = buildString {
        append(MOVED_HEADER).append('\t').append(moves.takenMillis).append('\n')
        moves.paths.toSortedMap().forEach { (path, move) ->
            append(move.token).append('\t').append(escape(path)).append('\n')
        }
        append(FOOTER).append('\t').append(moves.paths.size).append('\n')
    }

    internal fun parseMoves(text: String): Moves? = runCatching {
        val lines = text.split('\n').dropLastWhile(String::isEmpty)
        val header = lines.first().split('\t')
        require(header.size == 2 && header[0] == MOVED_HEADER)
        val footer = lines.last().split('\t')
        require(footer.size == 2 && footer[0] == FOOTER)
        val body = lines.subList(1, lines.size - 1)
        require(body.size == footer[1].toInt())
        val paths = body.associate { line ->
            val fields = line.split('\t')
            require(fields.size == 2)
            unescape(fields[1]) to Move.entries.single { it.token == fields[0] }
        }
        require(paths.size == body.size)
        Moves(header[1].toLong(), paths)
    }.getOrNull()

    /**
     * The paths in [mapDir]'s [MOVED_FILE], if it was written with the snapshot taken at
     * [snapshotTakenMillis]; null when it is missing, unreadable or stale, or there is no snapshot.
     */
    fun capturedMoves(mapDir: File, snapshotTakenMillis: Long?): Map<String, Move>? {
        snapshotTakenMillis ?: return null
        val file = File(mapDir, MOVED_FILE)
        val moves = file.takeIf(File::isFile)?.let { runCatching { it.readText() }.getOrNull() }?.let(::parseMoves)
        return moves?.takeIf { it.takenMillis == snapshotTakenMillis }?.paths
    }

    /** As [same], and for a file present at both ends its stat token too: touched counts, not only changed. */
    private fun untouched(path: String, a: State, b: State): Boolean = when {
        a is Once -> b is Present && onceOf(path, b) == a.mac
        a is Present && b is Present -> (!touched(a.stat, b.stat) || onlyCtimeMoved(a.stat, b.stat)) && a.sha == b.sha
        else -> same(a, b)
    }

    /**
     * Whether two Unix stat tokens differ by ctime alone: size, mtime, inode and executable bit equal. Adding a hard
     * link moves only the ctime, and such a file is judged by its content. A rewrite restored with
     * its mtime (`cp -p`) looks the same and is then trusted when its content returned.
     */
    private fun onlyCtimeMoved(startToken: String, nowToken: String): Boolean {
        val start = startToken.split(',')
        val now = nowToken.split(',')
        return start.size == UNIX_FIELDS && now.size == UNIX_FIELDS &&
            start[0] == now[0] && start[1] == now[1] && start[3] == now[3] && start[4] == now[4] && start[2] != now[2]
    }

    /**
     * Whether a path was touched between two stat tokens: a write moves its mtime and ctime even when
     * the content returned. The one comparison for paths the snapshot lists and paths HEAD pins.
     */
    private fun touched(startToken: String, nowToken: String) = startToken != nowToken

    /**
     * Which start file this daemon last wrote at each path, by the id written into it. A daemon runs
     * one build at a time, so the test task reads here the id its own configuration wrote, and the
     * decode reads a start file only if it still carries that id: another build configuring the
     * same project meanwhile rewrites the file, and the capture is then not dated from it.
     */
    private val startIds = ConcurrentHashMap<String, String>()

    /** The id [file] was last written with by this daemon, or null. */
    fun startId(file: File): String? = startIds[file.path]

    /** Writes [text] to [file] as this daemon's latest start reading there. */
    fun writeStart(file: File, text: String) {
        val id = UUID.randomUUID().toString()
        startIds.remove(file.path)
        file.parentFile.mkdirs()
        writeAtomically(file, "$START_ID\t$id\n$text")
        startIds[file.path] = id
    }

    /**
     * The reading [file] holds from any earlier build, without its id, and then nothing: the file
     * and this daemon's id for it are gone, so a decode never dates from it unless rewritten.
     */
    fun takePreviousStart(file: File): String? {
        val previous = file.takeIf(File::isFile)?.let { runCatching { it.readText() }.getOrNull() }
            ?.takeIf { it.startsWith("$START_ID\t") }?.substringAfter('\n')
        startIds.remove(file.path)
        file.delete()
        return previous
    }

    /** [file]'s content if it was written with [id], else null. */
    fun readStart(file: File, id: String?): String? {
        id ?: return null
        val text = file.takeIf(File::isFile)?.let { runCatching { it.readText() }.getOrNull() } ?: return null
        val header = "$START_ID\t$id\n"
        return if (text.startsWith(header)) text.removePrefix(header) else null
    }

    /**
     * What a selecting run must add to its change set, against the map in [mapDir].
     *
     * A map with no readable snapshot has seen an unknown tree and refuses; the refused run then
     * captures one. No map at all needs nothing, since that run runs everything.
     */
    fun drift(
        rootDir: File,
        mapDir: File,
        excluded: Collection<String>,
        git: (List<String>) -> String? = { ChangeDetection.rawGit(rootDir, it) },
    ): Drift = driftOver(rootDir, mapDir, listing(rootDir, excluded, git))

    /** The same, over a tree already listed; null [listed] is a tree git could not list. */
    fun driftOver(rootDir: File, mapDir: File, listed: List<String>?, key: String? = ValueDigests.keyOrNull()): Drift {
        if (!File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).isFile) {
            return Drift.Moved(emptySet())
        }
        val file = File(mapDir, SNAPSHOT_FILE)
        val text = if (file.isFile) runCatching { file.readText() }.getOrNull() else null
        if (text == null) {
            return Drift.Unknown(
                RefusalKind.SNAPSHOT_ABSENT,
                "the map carries no working-tree snapshot, so what its records saw of uncommitted " +
                    "and ignored files cannot be established",
            )
        }
        val snapshot = parse(text) ?: return Drift.Unknown(
            RefusalKind.SNAPSHOT_ABSENT,
            "the map's working-tree snapshot cannot be read, so what its records saw of " +
                "uncommitted and ignored files cannot be established",
        )
        listed ?: return Drift.Unlisted
        val salt by lazy { EnvironmentFingerprint.readSalt(mapDir) }
        return Drift.Moved(moved(rootDir, snapshot, listed) { path, form, content ->
            salt?.let { ValueDigests.compareFile(form, it, key, HIDDEN_PATH + path, content) } == ValueDigests.Match.SAME
        })
    }

    private const val MOST_ASKED = 100

    /**
     * Whether each of [paths] was in the tree the map in [mapDir] was recorded on: as its snapshot says, or for one
     * the snapshot leaves to git, as the commit [stamp] holds it. Null when git cannot answer.
     */
    fun atCapture(
        rootDir: File,
        mapDir: File,
        stamp: String,
        paths: Collection<String>,
        git: (List<String>) -> String? = { ChangeDetection.rawGit(rootDir, it) },
    ): (String) -> Boolean? {
        val seen by lazy { File(mapDir, SNAPSHOT_FILE).takeIf(File::isFile)?.readText()?.let(::parse)?.entries.orEmpty() }
        // The whole tree for many: a path each could overrun the command line.
        val asked = if (paths.size <= MOST_ASKED) listOf("--") + paths else emptyList()
        val tracked by lazy { git(listOf("ls-tree", "-r", "-z", "--name-only", stamp) + asked)?.split('\u0000')?.toHashSet() }
        return { path -> seen[path]?.let { it !== Absent } ?: tracked?.contains(path) }
    }

    /**
     * [text], a snapshot, as a copy of its map in another worktree keeps it: [without] some paths, [unknown]
     * ones added, and no stat, which would vouch for a file of another tree: on Windows one is only a size
     * and a time. Null when [text] is no snapshot.
     */
    fun inAnotherPlace(text: String, without: Set<String>, unknown: Set<String>): String? {
        val snapshot = parse(text) ?: return null
        val entries = (snapshot.entries - without).mapValues { (_, state) -> if (state is Present) state.copy(stat = elsewhere(state.stat)) else state }
        return render(Snapshot(snapshot.takenMillis, entries + unknown.associateWith { Unknown }))
    }

    /** [TOKEN_ELSEWHERE] with what [token] says of the file rather than of the place it lies in. */
    private fun elsewhere(token: String): String =
        token.substringAfterLast(',').let { if (it == EXECUTABLE || it == NOT_EXECUTABLE) "$TOKEN_ELSEWHERE,$it" else TOKEN_ELSEWHERE }

    /** Whether an untracked file at [path] is tool state, no build output, that a listing leaves out: what a snapshot never holds. */
    fun isToolState(path: String): Boolean = isExcluded(path, emptySet(), { false }, withIdeState = true)

    /**
     * The untracked directories of [rootDir] that hold no file, as paths that end in `/`: git's listing of
     * files, which a snapshot is made from, names none. One of [excluded] or of a tool is left out, and a
     * directory too large to walk stands for all below it. Null when git could not answer.
     */
    fun emptyDirectories(
        rootDir: File,
        excluded: Collection<String>,
        most: Int = 200_000,
        git: (List<String>) -> String?,
    ): List<String>? {
        val listed = git(listOf("ls-files", "-z", "--others", "--directory", "--", ".") + leavingOut(excluded)) ?: return null
        val isBuildState = buildState(rootDir, excluded)
        val found = sortedSetOf<String>()
        var seen = 0
        for (top in listed.split('\u0000').filter { it.endsWith("/") }) {
            val pending = ArrayDeque(listOf(top))
            while (pending.isNotEmpty()) {
                val dir = pending.removeLast()
                // Another repository or worktree, which git lists as one path.
                if (File(rootDir, "$dir.git").exists()) continue
                // As a file in it is asked for.
                if (isBuildState(dir + "x")) continue
                val entries = File(rootDir, dir).listFiles()
                seen += entries?.size ?: 0
                if (entries == null || seen > most) { found += dir; continue }
                if (entries.isEmpty()) found += dir
                entries.filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }.forEach { pending += "$dir${it.name}/" }
            }
        }
        return found.toList()
    }

    /** What a [Hidden] path's component is named by, before the path. */
    private const val HIDDEN_PATH = "worktree:"

    /** What the map in [mapDir] keeps of [path]'s content digest [sha] under [protection]; null keeps it as it is. */
    fun hiddenForm(mapDir: File, protection: ValueDigests.Protection, path: String, sha: String): String? =
        if (protection.hidesFile(path)) protection.fileForm(EnvironmentFingerprint.saltOf(mapDir), HIDDEN_PATH + path, sha)
        else null.also { protection.left(listOf(path), file = true) }

    /**
     * Recorded paths whose state differs now, and listed paths the snapshot never saw. A hidden one
     * [sameHidden] cannot compare with its content, as without its key, counts as moved.
     */
    internal fun moved(
        rootDir: File,
        snapshot: Snapshot,
        listed: Collection<String>,
        sameHidden: (path: String, form: String, content: String) -> Boolean = { _, _, _ -> false },
    ): Set<String> {
        val moved = sortedSetOf<String>()
        snapshot.entries.forEach { (path, recorded) ->
            val now = observe(rootDir, path, snapshot)
            val same = if (recorded is Hidden) now is Present && sameHidden(path, recorded.form, now.sha) else same(recorded, now)
            if (!same) moved += path
        }
        listed.filterTo(moved) { it !in snapshot.entries }
        return moved
    }

    private fun same(a: State, b: State): Boolean = when {
        a is Present && b is Present -> a.sha == b.sha && sameExecutable(a.stat, b.stat)
        a === Absent && b === Absent -> true
        else -> false
    }

    /** Whether a program that starts both files finds them alike. A token without the bit, as on Windows and of an older map, tells nothing. */
    private fun sameExecutable(a: String, b: String): Boolean {
        val (before, now) = listOf(a, b).map { token -> token.substringAfterLast(',').takeIf { it == EXECUTABLE || it == NOT_EXECUTABLE } }
        return before == null || now == null || before == now
    }

    /**
     * One path's state, hashing only when the stat does not vouch for it. The stat is trusted only
     * for an entry the snapshot recorded well before it was taken -- see [RACY_MILLIS].
     */
    internal fun observe(rootDir: File, path: String, previous: Snapshot?): State {
        val file = File(rootDir, path).toPath()
        val before = stat(file) ?: return Absent
        // The empty directory of a submodule that is not checked out holds nothing a test could read.
        if (before === UNREADABLE) {
            val empty = Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS) && file.toFile().list()?.isEmpty() == true
            return if (empty) Absent else Unknown
        }
        val recorded = previous?.entries?.get(path) as? Present
        if (recorded != null && recorded.stat == before.first &&
            recorded.mtimeMillis + RACY_MILLIS < previous.takenMillis
        ) {
            return recorded
        }
        val sha = runCatching { sha256(file) }.getOrNull() ?: return Unknown
        // Changed while it was being read: whichever content the hash saw, it is not a state.
        if (stat(file) != before) return Unknown
        return Present(before.first, before.second, sha)
    }

    private val UNREADABLE = Pair("", 0L)

    /** [stat]'s token for one file, null when it is not a regular file or cannot be read. */
    internal fun statToken(file: Path): String? = stat(file)?.takeIf { it !== UNREADABLE }?.first

    /** (stat token, mtime in millis), null when absent, [UNREADABLE] for anything but a file. */
    private fun stat(file: Path): Pair<String, Long>? = try {
        // ctime and inode where the platform has them: `cp -p` can restore an mtime and a size,
        // not a ctime. Windows has neither and falls back to size and mtime.
        val unix = runCatching {
            Files.readAttributes(file, "unix:isRegularFile,size,lastModifiedTime,ctime,ino,mode")
        }.getOrNull()
        if (unix != null) {
            if (unix["isRegularFile"] != true) UNREADABLE else {
                val mtime = unix["lastModifiedTime"] as FileTime
                Pair(
                    "${unix["size"]},${mtime.to(TimeUnit.NANOSECONDS)}," +
                        "${(unix["ctime"] as FileTime).to(TimeUnit.NANOSECONDS)},${unix["ino"]}," +
                        // As git: the owner's bit.
                        (if ((unix["mode"] as Int) and 0b001_000_000 != 0) EXECUTABLE else NOT_EXECUTABLE),
                    mtime.toMillis(),
                )
            }
        } else {
            val basic = Files.readAttributes(file, BasicFileAttributes::class.java)
            if (!basic.isRegularFile) UNREADABLE else Pair(
                "${basic.size()},${basic.lastModifiedTime().to(TimeUnit.NANOSECONDS)}",
                basic.lastModifiedTime().toMillis(),
            )
        }
    } catch (_: NoSuchFileException) {
        null
    } catch (_: Exception) {
        UNREADABLE
    }

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * The footer carries the count, so a file cut short is refused rather than read as a tree with
     * fewer dirty paths.
     */
    internal fun render(snapshot: Snapshot): String = buildString {
        append(HEADER).append('\t').append(snapshot.takenMillis).append('\n')
        snapshot.entries.toSortedMap().forEach { (path, state) ->
            when (state) {
                is Present -> append("F\t").append(state.stat).append('\t').append(state.mtimeMillis)
                    .append('\t').append(state.sha)
                is Hidden -> append("H\t").append(state.form)
                is Once -> append("O\t").append(state.mac)
                Absent -> append("D")
                Unknown -> append("?")
            }
            append('\t').append(escape(path)).append('\n')
        }
        append(FOOTER).append('\t').append(snapshot.entries.size).append('\n')
    }

    internal fun parse(text: String): Snapshot? = runCatching {
        val lines = text.split('\n').dropLastWhile(String::isEmpty)
        val header = lines.first().split('\t')
        require(header.size == 2 && header[0] == HEADER)
        val footer = lines.last().split('\t')
        require(footer.size == 2 && footer[0] == FOOTER)
        val body = lines.subList(1, lines.size - 1)
        require(body.size == footer[1].toInt())
        val entries = body.associate { line ->
            val fields = line.split('\t')
            when (fields[0]) {
                "F" -> {
                    require(fields.size == 5 && fields[3].length == 64)
                    unescape(fields[4]) to Present(fields[1], fields[2].toLong(), fields[3])
                }
                "H" -> { require(fields.size == 3); unescape(fields[2]) to Hidden(fields[1]) }
                "O" -> { require(fields.size == 3); unescape(fields[2]) to Once(fields[1]) }
                "D" -> { require(fields.size == 2); unescape(fields[1]) to Absent }
                "?" -> { require(fields.size == 2); unescape(fields[1]) to Unknown }
                else -> error("unknown state ${fields[0]}")
            }
        }
        require(entries.size == body.size)
        Snapshot(header[1].toLong(), entries)
    }.getOrNull()

    private fun escape(path: String): String =
        path.replace("%", "%25").replace("\t", "%09").replace("\n", "%0A").replace("\r", "%0D")

    private fun unescape(path: String): String =
        path.replace("%0D", "\r").replace("%0A", "\n").replace("%09", "\t").replace("%25", "%")

    internal fun encode(drift: Drift): String = when (drift) {
        is Drift.Moved -> (listOf("moved") + drift.paths).joinToString("\u0000")
        Drift.Unlisted -> "unlisted"
        is Drift.Unknown -> listOf("unknown", drift.kind.token, drift.reason).joinToString("\u0000")
    }

    /** Anything this did not write reads as [Drift.Unlisted], which refuses. */
    internal fun decode(encoded: String?): Drift {
        val parts = encoded?.split('\u0000') ?: return Drift.Unlisted
        return when (parts.first()) {
            "moved" -> Drift.Moved(parts.drop(1).toSet())
            "unknown" -> parts.takeIf { it.size == 3 }
                ?.let { (_, kind, reason) -> RefusalKind.fromToken(kind)?.let { Drift.Unknown(it, reason) } }
                ?: Drift.Unlisted
            else -> Drift.Unlisted
        }
    }
}
