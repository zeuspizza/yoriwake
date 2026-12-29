package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.gradle.change.BuildsAtOnce
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.HiddenDifferences
import io.github.zeuspizza.yoriwake.gradle.change.NamedPlaces
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.EXPLANATION_FILE
import io.github.zeuspizza.yoriwake.gradle.report.Json
import io.github.zeuspizza.yoriwake.gradle.report.Payback
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * Gives a test task that never ran in this git worktree a private copy of the map another worktree of
 * the same clone holds for it, so its first selecting run selects.
 *
 * Whatever cannot be verified installs nothing and says why: the next run then runs every test and
 * records, as in any new worktree. Nothing in the other worktree is written, moved or locked. A copy is
 * an ordinary map from then on: each check of a selecting run applies to it.
 */
internal object WorktreeMaps {

    /** Every way a fetch ends, by its [token] in the output and in [resultFile]. */
    enum class Result(val token: String) {
        COPIED("fetch-copied"),
        LOCAL_KEPT("fetch-local-kept"),
        NO_WORKTREE_MAP("fetch-no-worktree-map"),
        WORKTREE_WRITING("fetch-worktree-writing"),
        ENVIRONMENT_DIFFERS("fetch-environment-differs"),
        ENVIRONMENT_UNKNOWN("fetch-environment-unknown"),
        CHECKOUT_DIFFERS("fetch-checkout-differs"),
        TESTS_IN_BUILD("fetch-tests-in-build"),
        IN_CI("fetch-in-ci"),
        FAILED("fetch-failed"),
    }

    /** What a fetch did: [result], [reason] in a sentence, where a copy came from, and what else to say of it. */
    class Outcome(
        val result: Result,
        val reason: String,
        val source: File? = null,
        val commit: String? = null,
        val notes: List<String> = emptyList(),
    )

    /** What one test task's fetch asks its build. */
    interface Host {
        /** The build's root, where git runs. */
        val rootDir: File

        /** This task's map directory here. */
        val mapDir: File

        /** This task's map directory in the worktree at [top]; [linked] unless that is the main one. */
        fun mapIn(top: File, linked: Boolean): File

        /** The build's own output directories below [rootDir], as [WorkingTree.excluded] gives them. */
        val excluded: Collection<String>

        /** How the task starts its test JVM, and what the build compares of it; throws when that cannot be told. */
        fun environment(): Pair<EnvironmentFingerprint.View, EnvironmentFingerprint.Rules>

        /** The directories and jars of the build's own compiled classes on the task's classpath, built by now. */
        fun ownClasses(): Pair<Collection<File>, Collection<File>>

        /** The directory the test JVM starts in. */
        val workingDir: File

        /** Whether this task runs its tests in the build that fetches. */
        val runsTests: Boolean

        /**
         * Whether a selecting run in [source] leaves out the untracked [path] there, another worktree's
         * directory, as another build's, by the map copied to [copy].
         */
        fun leavesOutNested(source: File, path: String, copy: File): Boolean

        /** Whether `testWrittenPathsUnread` is on. */
        val testWrittenPathsUnread: Boolean
    }

    /** One entry of `git worktree list`. */
    class Worktree(val top: File, val linked: Boolean)

    /** Where the next runs, the audit and a person find how the last fetch for [mapDir] ended: beside the map, no part of it. */
    fun resultFile(mapDir: File) = File(mapDir.parentFile, mapDir.name + ".fetch.json")

    /** The outcome of a fetch for [host], written to [resultFile] too. Throws only what an unusable key throws. */
    fun fetch(
        host: Host,
        variables: (String) -> String? = System::getenv,
        machine: MachineDefaults = MachineDefaults(),
        /** Between two steps of a copy, for a test to act there. */
        step: (String) -> Unit = {},
    ): Outcome {
        val outcome = try {
            decide(host, variables, machine, step)
        } catch (failed: IOException) {
            Outcome(Result.FAILED, "a file could not be read or written ($failed)")
        }
        // Only a report: the outcome is printed all the same.
        runCatching {
            host.mapDir.parentFile.mkdirs()
            writeAtomically(
                resultFile(host.mapDir),
                "{\n  \"outcome\": ${Json.string(outcome.result.token)},\n  \"reason\": ${Json.string(outcome.reason)},\n" +
                    "  \"worktree\": ${Json.string(outcome.source?.path)},\n  \"captureCommit\": ${Json.string(outcome.commit)}\n}\n",
            )
        }
        return outcome
    }

    private fun decide(host: Host, variables: (String) -> String?, machine: MachineDefaults, step: (String) -> Unit): Outcome {
        val mapDir = host.mapDir
        CI_VARIABLES.firstOrNull { name -> variables(name).let { !it.isNullOrEmpty() && !it.equals("false", ignoreCase = true) } }?.let {
            return Outcome(Result.IN_CI, "$it is set: on a CI machine another worktree can be a pull request's, and nobody reviewed its map")
        }
        if (host.runsTests) return Outcome(
            Result.TESTS_IN_BUILD, "this build runs the tests too, and was configured without the map; fetch in a build of its own, before the first test run"
        )
        leftBehind(mapDir)?.let {
            return Outcome(Result.LOCAL_KEPT, "this task has run here before ($it in $mapDir), and only what it left tells which tests failed here; the next recording run replaces it")
        }
        val git = ChangeDetection.directRunner(host.rootDir)
        val prefix = ChangeDetection.rootPrefix(git, host.rootDir)
            ?: return Outcome(Result.NO_WORKTREE_MAP, "${host.rootDir} is in no git worktree")
        if (prefix.isNotEmpty()) return Outcome(
            Result.CHECKOUT_DIFFERS, "the build lies in $prefix of its repository, and no map says what lay uncommitted or untracked beside it"
        )
        val worktrees = worktrees(host.rootDir) ?: return Outcome(Result.FAILED, "git could not list the clone's worktrees")
        val refused = mutableListOf<Pair<File, Refused>>()
        val candidates = worktrees.filter { !isSame(it.top, host.rootDir) }.mapNotNull { sibling ->
            val source = host.mapIn(sibling.top, sibling.linked)
            // A cache directory both share: there is no other map.
            if (isSame(source, mapDir)) return@mapNotNull null
            try {
                Candidate(sibling, source, quickly(source))
            } catch (no: Refused) {
                refused += sibling.top to no
                null
            }
        }
        for (candidate in ordered(candidates, host)) {
            try {
                return copy(host, candidate, worktrees, machine, step)
            } catch (no: Refused) {
                refused += candidate.worktree.top to no
            } catch (failed: IOException) {
                refused += candidate.worktree.top to Refused(Result.FAILED, "its map could not be copied ($failed)")
            }
        }
        // A worktree that has a map says more than one that has none.
        val told = refused.sortedBy { it.second.result == Result.NO_WORKTREE_MAP }
        val (top, first) = told.firstOrNull() ?: return Outcome(Result.NO_WORKTREE_MAP, "this clone has no other worktree")
        val others = told.drop(1).filter { it.second.result != Result.NO_WORKTREE_MAP }
        return Outcome(
            first.result, "in $top, ${first.message}" + others.joinToString("") { (where, no) -> "; in $where, ${no.message}" },
        )
    }

    private class Refused(val result: Result, message: String) : Exception(message) {
        override val message: String get() = super.message!!
    }

    private class Candidate(val worktree: Worktree, val map: File, val digest: String)

    /** The clone's worktrees whose directory is there, the main one first; null when git could not list them. */
    internal fun worktrees(rootDir: File, git: (List<String>) -> String? = { ChangeDetection.rawGitIn(rootDir, it) }): List<Worktree>? {
        // Without `-z`, before git 2.36, a line break in a path would read as another line, and none begins like this.
        val said = git(listOf("worktree", "list", "--porcelain", "-z"))?.split("\u0000\u0000")?.map { it.split('\u0000') }
            ?: git(listOf("worktree", "list", "--porcelain"))?.split(Regex("\\R\\R"))?.map(String::lines)
            ?: return null
        return said.mapIndexedNotNull { i, lines ->
            val top = lines.firstOrNull { it.startsWith("worktree ") }?.let { File(it.removePrefix("worktree ")) } ?: return@mapIndexedNotNull null
            Worktree(top, linked = i > 0).takeIf { "bare" !in lines && top.isDirectory && File(top, ".git").exists() }
        }
    }

    /** What an earlier run of the task left in [mapDir], or null: a report about no run is nothing. */
    private fun leftBehind(mapDir: File): String? = mapDir.list()?.sorted()?.firstOrNull { it !in REPORTS }

    /** The digest [source] names, when a finished map of this version lies there; throws [Refused]. */
    private fun quickly(source: File): String {
        val none = Refused(Result.NO_WORKTREE_MAP, "there is no map of this task")
        if (!source.isDirectory) throw none
        if (generateSequence(source, File::getParentFile).take(3).any { Files.isSymbolicLink(it.toPath()) }) {
            throw Refused(Result.NO_WORKTREE_MAP, "the map's directory is a link")
        }
        BuildsAtOnce.runningIn(source)?.let { throw Refused(Result.WORKTREE_WRITING, "a build runs these tests now, or was stopped before it wrote its map ($it)") }
        val version = text(source, AgentContract.MAP_SCHEMA_VERSION_FILE)
        if (version == null) throw if (File(source, AgentContract.COVERAGE_FILE).exists()) writing() else none
        if (version != "${AgentContract.MAP_SCHEMA_VERSION}") {
            throw Refused(Result.NO_WORKTREE_MAP, "the map is of schema $version, and this yoriwake reads ${AgentContract.MAP_SCHEMA_VERSION}")
        }
        return text(source, AgentContract.MAP_DIGEST_FILE) ?: throw writing()
    }

    private fun writing() = Refused(Result.WORKTREE_WRITING, "the map is being written, or a build that wrote it was stopped")

    /**
     * [candidates] with the best first: the fewest local files that differ here, since one that coverage
     * cannot place runs every test, then the latest capture. Only an order: the copy is judged on its own.
     */
    private fun ordered(candidates: List<Candidate>, host: Host): List<Candidate> {
        if (candidates.size < 2) return candidates
        val listed = WorkingTree.listing(host.rootDir, host.excluded)
        fun moved(map: File) = runCatching { (WorkingTree.driftOver(host.rootDir, map, listed) as? WorkingTree.Drift.Moved)?.paths?.size }.getOrNull() ?: Int.MAX_VALUE
        fun taken(map: File) = runCatching { WorkingTree.parse(File(map, WorkingTree.SNAPSHOT_FILE).readText())?.takenMillis }.getOrNull() ?: 0
        return candidates.map { Triple(it, moved(it.map), taken(it.map)) }.sortedWith(compareBy({ it.second }, { -it.third })).map { it.first }
    }

    private fun copy(host: Host, from: Candidate, worktrees: List<Worktree>, machine: MachineDefaults, step: (String) -> Unit): Outcome {
        val mapDir = host.mapDir
        // Beside the maps' directory, which holds only maps, and on its file system, so the move is one step.
        val home = mapDir.parentFile.parentFile
        home.mkdirs()
        removeStoppedCopies(home, mapDir)
        val copy = File(home, "$COPYING${mapDir.name}-${ChangeSetFile.process}")
        copy.deleteRecursively()
        try {
            Files.createDirectory(copy.toPath())
            val times = SCHEDULE.associateWith { text(from.map, it) }
            val scheduled = File(from.map, Schedule.TIME_FILE).lastModified() <= File(from.map, AgentContract.MAP_DIGEST_FILE).lastModified()
            val me = Files.getOwner(copy.toPath())
            for (name in COPIED) {
                // A run there that has not finished: the count and the time are ahead of the map.
                if (name in SCHEDULE && !scheduled) continue
                val file = File(from.map, name).toPath()
                if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) continue
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw Refused(Result.NO_WORKTREE_MAP, "the map's $name is no file")
                if (Files.getOwner(file, LinkOption.NOFOLLOW_LINKS) != me) throw Refused(Result.NO_WORKTREE_MAP, "the map is another user's")
                step("copy $name")
                Files.copy(file, File(copy, name).toPath(), LinkOption.NOFOLLOW_LINKS)
            }
            step("copied")
            // The copy is whole when it is what the source's digest names, and the source still is.
            if (digestLine(copy) != from.digest || digestLine(from.map) != from.digest || quickly(from.map) != from.digest ||
                SCHEDULE.any { text(from.map, it) != times[it] }
            ) throw writing()
            val stamp = judge(host, from, copy, machine)
            place(host, from, copy, worktrees)
            MapProvenance.writeDigest(copy)
            val moved = (WorkingTree.driftOver(host.rootDir, copy, WorkingTree.listing(host.rootDir, host.excluded)) as? WorkingTree.Drift.Moved)?.paths.orEmpty()
            val (_, rules) = host.environment()
            val notes = localFiles(moved, host) + EnvironmentFingerprint.uncomparedReads(copy, rules)
            step("verified")
            install(copy, mapDir, step)
            return Outcome(
                Result.COPIED, "copied the map of ${from.worktree.top}, captured at ${stamp.take(12)}", from.worktree.top, stamp, notes,
            )
        } finally {
            copy.deleteRecursively()
        }
    }

    /** Throws [Refused] unless the map in [copy] says of this worktree what it says of the one it was recorded in; answers its commit. */
    private fun judge(host: Host, from: Candidate, copy: File, machine: MachineDefaults): String {
        val stamp = readCaptureStamp(copy)
        val git = ChangeDetection.directRunner(host.rootDir)
        if (stamp == null || git.run(listOf("rev-parse", "--verify", "--quiet", "$stamp^{commit}")).isNullOrEmpty()) {
            throw Refused(Result.FAILED, "git does not know the commit the map was captured at")
        }
        MapReader.read(copy).takeUnless { it.isUsable }?.let { throw Refused(Result.NO_WORKTREE_MAP, "the map cannot be used: ${it.unusableReason()}") }
        val (view, rules) = runCatching { host.environment() }.getOrElse {
            throw Refused(Result.ENVIRONMENT_UNKNOWN, "how this task starts its test JVM could not be read ($it)")
        }
        for (verdict in listOf(EnvironmentFingerprint.check(copy, view, rules, machine = machine).verdict, EnvironmentFingerprint.checkPlace(copy, view, rules, machine))) {
            when (verdict) {
                is EnvironmentFingerprint.Verdict.Changed -> throw Refused(Result.ENVIRONMENT_DIFFERS, verdict.reason)
                is EnvironmentFingerprint.Verdict.Unrecorded -> throw Refused(Result.ENVIRONMENT_UNKNOWN, verdict.reason)
                EnvironmentFingerprint.Verdict.Matches -> Unit
            }
        }
        val top = from.worktree.top
        toolStateRead(copy, top, host.rootDir)?.let {
            throw Refused(Result.CHECKOUT_DIFFERS, "a test read $it, which this worktree does not hold alike, and git lists no difference of it")
        }
        val depth = depthOf(host)
        val found = try {
            val (roots, jars) = host.ownClasses()
            NamedPlaces.find(roots, jars, depth, neighbours = isSame(top.absoluteFile.parentFile, host.rootDir.absoluteFile.parentFile))
        } catch (unread: NamedPlaces.Unread) {
            throw Refused(Result.CHECKOUT_DIFFERS, "the build's classes could not all be searched for a path that differs between worktrees (${unread.why})")
        }
        if (found != null) throw Refused(
            Result.CHECKOUT_DIFFERS, "the class ${found.where} names '${found.text}', which is not the same in two worktrees"
        )
        when (val hidden = HiddenDifferences.between(top, host.rootDir, stamp, snapshotOf(copy).takenMillis, mayBeRead(copy))) {
            HiddenDifferences.Answer.None -> Unit
            HiddenDifferences.Answer.Unknown -> throw Refused(Result.FAILED, "git could not say how the two worktrees differ")
            is HiddenDifferences.Answer.Hidden -> throw Refused(Result.CHECKOUT_DIFFERS, hidden.what)
        }
        return stamp
    }

    /** How many directories below the worktree's top the tests start; 0 where that is not below it. */
    private fun depthOf(host: Host): Int {
        val top = canonical(host.rootDir).toPath()
        val at = canonical(host.workingDir).toPath()
        return if (at.startsWith(top)) at.nameCount - top.nameCount else 0
    }

    /**
     * A file under a directory git's listing leaves out for another reason than being build output (`.git`,
     * `.gradle`, an IDE's) that the map's tests opened by name, unless both worktrees hold it alike.
     */
    private fun toolStateRead(map: File, source: File, here: File): String? {
        val table = File(map, AgentContract.RESOURCE_TOUCH_FILE)
        if (!table.isFile) return null
        return table.readLines().map(Tsv::split).filter { it.size == 4 }.map { it[3].substringBefore("!/") }.distinct()
            .filter { path -> path == GIT || WorkingTree.isToolState(path) }
            .filterNot { path -> OWN_STATE.any(path::startsWith) }
            .firstOrNull { path -> path == GIT || path.startsWith("$GIT/") || !HiddenDifferences.sameBytes(File(source, path), File(here, path)) }
    }

    /**
     * Whether a test of the map in [copy] may have read a tracked file's bytes: one it opened by that name, in
     * place or where the build copied it, or any when some JVM may have read every file.
     */
    private fun mayBeRead(copy: File): (String) -> Boolean {
        val reads = PathIgnore.recordedReads(copy)
        if (reads == null || AgentContract.FIRST_TOUCH_ANY in reads) return { true }
        val names = reads.flatMapTo(hashSetOf()) { read -> read.split("!/").map { it.substringAfterLast('/').lowercase() } }
        return { path -> path.substringAfterLast('/').lowercase() in names }
    }

    private fun snapshotOf(copy: File) = runCatching { WorkingTree.parse(File(copy, WorkingTree.SNAPSHOT_FILE).readText()) }.getOrNull()
        ?: throw Refused(Result.FAILED, "the map does not say what its working tree held")

    /** Rewrites [copy]'s snapshot of the working tree for this worktree. */
    private fun place(host: Host, from: Candidate, copy: File, worktrees: List<Worktree>) {
        val file = File(copy, WorkingTree.SNAPSHOT_FILE)
        val text = file.readText()
        val snapshot = snapshotOf(copy)
        val top = from.worktree.top
        // git lists another worktree inside this one as one path. A selecting run in the source leaves it out
        // by the build in it, which is not there here.
        val nested = snapshot.entries.filter { (path, state) ->
            state === WorkingTree.Unknown && path.endsWith("/") && worktrees.any { isSame(it.top, File(top, path)) } &&
                PathIgnore.evidence(listOf(path), copy, LetterCase.of(host.rootDir))[path] == PathIgnore.Evidence.NOT_READ &&
                host.leavesOutNested(top, path, copy)
        }.keys
        val empty = WorkingTree.emptyDirectories(top, host.excluded) { ChangeDetection.rawGitIn(top, it) } ?: throw Refused(Result.FAILED, "git could not list the source's directories")
        val missing = empty.filterTo(mutableSetOf()) { !File(host.rootDir, it).isDirectory }
        writeAtomically(file, checkNotNull(WorkingTree.inAnotherPlace(text, nested, missing)))
    }

    /** Puts [copy] in [mapDir]'s place, where nothing but [REPORTS] may lie; throws [Refused] when a build came first. */
    private fun install(copy: File, mapDir: File, step: (String) -> Unit) {
        fun overtaken(cause: Any) = Refused(Result.LOCAL_KEPT, "a build ran this task here meanwhile ($cause)")
        mapDir.parentFile.mkdirs()
        REPORTS.forEach { File(mapDir, it).delete() }
        step("cleared")
        try {
            // Fails on a directory that holds anything.
            Files.deleteIfExists(mapDir.toPath())
            Files.move(copy.toPath(), mapDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (there: IOException) {
            throw overtaken(there)
        }
        step("installed")
        // A build that made the directory and wrote nothing yet: it knows no map here, and would take this one for its own.
        BuildsAtOnce.runningIn(mapDir)?.let { other ->
            File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).delete()
            File(mapDir, AgentContract.MAP_DIGEST_FILE).delete()
            throw overtaken(other)
        }
    }

    private fun localFiles(moved: Set<String>, host: Host): List<String> {
        if (moved.isEmpty()) return emptyList()
        return listOf(
            "${moved.size} local file(s) are not what the map's worktree held: ${moved.take(NAMED).joinToString()}" +
                (if (moved.size > NAMED) ", ..." else "") + ". A selecting run counts each as changed, and runs every test for one coverage cannot place" +
                if (host.testWrittenPathsUnread) "" else "; testWrittenPathsUnread leaves out those no test read"
        )
    }

    /**
     * Whether the default entry for another build leaves [path] out in the worktree [declaration] is rooted at, by
     * the map in [copy]: [handed] and [taskInputs] are this worktree's own, at [here], as the build there has them.
     */
    fun leavesOutNested(
        path: String, copy: File, here: File, declaration: PathIgnore.Declaration, handed: Collection<File>?, taskInputs: List<String>,
        namedInClasses: (Collection<String>) -> Set<String>?,
    ): Boolean {
        val root = here.absoluteFile.normalize()
        val there = handed?.map { file -> file.absoluteFile.normalize().let { if (it.startsWith(root)) File(declaration.rootDir, it.relativeTo(root).path) else it } }
        val applied = PathIgnore.apply(listOf(path), declaration, { there }, namedInClasses)
        return PathIgnore.gated(applied, { PathIgnore.recordsEveryJvm(copy) }, { taskInputs }).ignored.any { it.entry == PathIgnore.NESTED_BUILD }
    }

    /** Copies a fetch that was stopped left; another one's of now is younger. */
    private fun removeStoppedCopies(home: File, mapDir: File) {
        home.listFiles { file -> file.name.startsWith("$COPYING${mapDir.name}-") && file.lastModified() < System.currentTimeMillis() - LEFT_AFTER_MILLIS }
            ?.forEach(File::deleteRecursively)
    }

    /**
     * What a run that found no map in [mapDir] says of the command that gives a new worktree one, or null: when no
     * other worktree has a map of the task, or a fetch said already why it copied none.
     */
    fun hint(rootDir: File, mapDir: File, command: String): String? {
        // One kept elsewhere is where no rule of this run says another worktree's is.
        val place = canonical(mapDir).relativeToOrNull(canonical(rootDir))?.takeUnless { ".." in it.invariantSeparatorsPath.split('/') } ?: return null
        if (resultFile(mapDir).exists()) return null
        val worktrees = worktrees(rootDir).orEmpty()
        // Below the top of a worktree nothing is copied, and the place is another build's in the next.
        if (worktrees.none { isSame(it.top, rootDir) }) return null
        val sibling = worktrees.firstOrNull { worktree ->
            !isSame(worktree.top, rootDir) && File(worktree.top, "${place.path}/${AgentContract.MAP_SCHEMA_VERSION_FILE}").isFile
        } ?: return null
        return "the worktree ${sibling.top} has a map of these tests; in a new worktree, `$command` before the first test run copies it"
    }

    private fun digestLine(map: File) = "sha256 ${MapProvenance.digest(map)}"

    private fun text(map: File, name: String): String? = runCatching { File(map, name).takeIf(File::isFile)?.readText()?.trim() }.getOrNull()

    private fun canonical(file: File): File = runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)

    private fun isSame(a: File?, b: File?) = a != null && b != null && canonical(a) == canonical(b)

    private const val GIT = ".git"
    private const val COPYING = "yoriwake-fetch-"
    private const val NAMED = 5
    private const val LEFT_AFTER_MILLIS = 24L * 60 * 60 * 1000

    /** yoriwake's own directories, on either host. */
    private val OWN_STATE = listOf(".gradle/yoriwake", ".yoriwake/")

    private val SCHEDULE = listOf(Schedule.TIME_FILE, Schedule.COUNT_FILE)

    /** The map, and what later runs and reports read beside it; `map-digest` is written anew. */
    private val COPIED = MapProvenance.DIGESTED + SCHEDULE + listOf(
        WorkingTree.MOVED_FILE, AgentContract.PROPERTY_READS_FILE, CoverageDecoder.JVM_SECONDS_FILE, CoverageDecoder.DISCOVERY_TOUCH_FILE,
        CoverageDecoder.UNOBSERVED_CAUSE_FILE, CoverageDecoder.JDK_INTERNALS_FILE, IsolatedPick.STAMP_FILE,
        LineTable.TABLE_FILE, ProbeStore.FILE,
    )

    /** What a task that runs no test writes into a map's directory. */
    internal val REPORTS = setOf(EXPLANATION_FILE, QueryReport.FILE, Audit.AUDIT_FILE, Doctor.DOCTOR_FILE, Payback.TASK_FILE)

    /** Set by the CI systems yoriwake knows, or by a person who wants to be taken for one. */
    private val CI_VARIABLES = listOf(
        "CI", "GITHUB_ACTIONS", "GITLAB_CI", "JENKINS_URL", "TEAMCITY_VERSION", "BUILDKITE", "CIRCLECI", "TF_BUILD", "BITBUCKET_BUILD_NUMBER",
    )
}
