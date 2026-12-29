package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.readGzip
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.BitSet
import java.util.UUID
import java.util.zip.GZIPOutputStream

/**
 * What each executed run of a test task left out, ran and saw fail, a file a run, for [Savings] to
 * compare later. Beside the maps, not among them: a CI cache of the maps carries no history from branch
 * to branch, and nothing that reads a map can come across it. A report's: nothing that decides what
 * runs, is recorded or dates the map reads it.
 */
internal object RunHistory {

    /** Beside the directory that holds the maps, a directory a map in it. */
    const val DIR = "yoriwake-runs"

    /** How long a run is kept, how many of one task, and how many bytes they may take together. */
    val KEPT: Duration = Duration.ofDays(90)
    const val MOST_RUNS = 1000
    const val MOST_BYTES = 50L * 1024 * 1024

    private const val VERSION = "1"
    private const val HEADER = "yoriwake-run"
    private const val OWNER = "owner"
    private const val END = "end"
    const val SUFFIX = ".tsv.gz"

    class Run(
        /** The file's name, by which one run read from two places counts once. */
        val name: String,
        /** Whose run it is; see [ownerOf]. */
        val owner: String,
        /** When the test task started, in milliseconds since the epoch. */
        val at: Long,
        /** As [LastRun.Run.kind]. */
        val kind: String,
        /** As [RunStatus.Kind.token]. */
        val status: String,
        val commit: String?,
        /** Whether nothing differed from [commit] where the run started; null when it is not known. */
        val clean: Boolean?,
        /** The system and the Java version the tests ran on; null when it is not known. */
        val platform: String?,
        /** On a selecting run that a complement run can complete: the digest of the record it left. */
        val selection: String?,
        /** On a complement run that left tests out: the digest of the record it completed. */
        val completes: String?,
        /** A complement run that found itself unlike the run it was to complete, and so ran everything. */
        val refused: Boolean,
        /** Whether a filter of the build's own may drop some of [leftOut] too. */
        val buildFilter: Boolean,
        /** Whether no failure can be missing from [failed]. */
        val heard: Boolean,
        /** Why a run asked to select ran everything, as the decision record's token; null on any other or when not said. */
        val fullRunCause: String?,
        /** Whether [leftOut] and [loosened] are all the run left out. */
        val whole: Boolean,
        /** How many plain JUnit 4 classes were left out, whose tests are in no list. */
        val plainClasses: Int,
        /** Tests no change reaches. */
        val leftOut: Set<String>,
        /** Tests a mode left out that the safe rule runs. */
        val loosened: Set<String>,
        /** Tests that passed or failed. */
        val ran: Set<String>,
        /** Tests and set-ups that failed, and passed on no retry. */
        val failed: Set<String>,
        /** Those that failed, and passed on a retry. */
        val failedOnce: Set<String> = emptySet(),
    ) {
        /** [ran] and every id above one: a parameterized test is left out by its own name, and runs as its invocations. */
        val reached: Set<String> by lazy { withParents(ran) }

        /** [leftOut] and every id above one. */
        val leftOutOrAbove: Set<String> by lazy { withParents(leftOut) }

        /** How many tests [ran] is, one that ran as several invocations counted once, as [leftOut] counts it. */
        val testsRun: Int by lazy { ran.mapTo(HashSet()) { LastRun.templateAbove(it) ?: it }.size }
    }

    private fun withParents(ids: Set<String>): Set<String> =
        if (ids is Listed) ids.withParents() else HashSet(ids).apply { ids.forEach { addAll(LeftOutTime.parentsOf(it)) } }

    /**
     * The run [last] tells of, which started [at]. [asked] is whether it was to select; [record] the
     * selection record it left, and [completed] the one it left tests out by.
     */
    fun of(last: LastRun.Written, owner: String, at: Long, asked: Boolean, startedClean: Boolean?, platform: String?, record: File?, completed: File?): Run {
        val notes = last.decided.notes
        // Another build's files cannot be told from this one's.
        val known = !last.run.beside
        val leftOut = last.decided.leftOut?.takeIf { known }
        val byReason = leftOut.orEmpty().entries.groupBy({ RunStatus.Reason.of(it.value) }, { it.key })
        val full = asked && last.status.kind == RunStatus.Kind.FULL_RUN
        return Run(
            name = "", owner, at, last.run.kind, last.status.kind.token, last.run.commit,
            // A selection record is left only by a run that started and ended on a clean tree.
            clean = if (!known) null else if (record != null) true else startedClean, platform, selection = record?.let(::digestOf), completes = completed?.let(::digestOf),
            refused = notes[AgentContract.REFUSAL_KIND_NOTE] == AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND, buildFilter = last.run.unionFilter != null, heard = known && last.whole,
            fullRunCause = if (!full) null else CAUSES.firstNotNullOfOrNull { notes[it]?.ifEmpty { null } } ?: CAUSE_NOT_NOTED,
            whole = leftOut != null, plainClasses = notes[AgentContract.PLAIN_LEFT_OUT_NOTE]?.toIntOrNull() ?: 0,
            leftOut = byReason[RunStatus.Reason.NO_CHANGE_REACHES].orEmpty().toSet(), loosened = byReason[RunStatus.Reason.LOOSENED].orEmpty().toSet(),
            ran = if (known) last.outcomes.settled else emptySet(),
            failed = if (known) last.outcomes.failures.filterNot { it.passedOnRetry }.mapTo(LinkedHashSet()) { it.id } else emptySet(),
            failedOnce = if (known) last.outcomes.failures.filter { it.passedOnRetry }.mapTo(LinkedHashSet()) { it.id } else emptySet(),
        )
    }

    const val CAUSE_NOT_NOTED = "not-noted"

    /** What says why a run asked to select ran everything, the most telling first. */
    private val CAUSES = listOf(AgentContract.REFUSAL_KIND_NOTE, AgentContract.DECLINES_NOTE, AgentContract.FULL_RUN_KIND_NOTE)

    private fun digestOf(file: File) =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    /**
     * Tells the task whose map is in [mapDir], of the build at [rootDir], from every other in any checkout of the
     * repository: two builds of one repository may each have a `:test`.
     */
    fun ownerOf(mapDir: File, rootDir: File): String {
        val root = rootDir.absoluteFile
        val top = generateSequence(root, File::getParentFile).firstOrNull { File(it, ".git").exists() } ?: root
        return "${root.toRelativeString(top).replace(File.separatorChar, '/')}/${mapDir.name}"
    }

    /** Where the runs of the task whose map is in [mapDir] are kept. */
    fun dirFor(mapDir: File) = File(File(mapDir.absoluteFile.parentFile.parentFile, DIR), mapDir.name)

    /** Adds [run] to [dir] and deletes what is kept no longer. [Run.name] is not read: the file gets a name of its own. */
    fun write(dir: File, run: Run) {
        dir.mkdirs()
        val name = "${run.at}-${UUID.randomUUID().toString().take(8)}$SUFFIX"
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).bufferedWriter().use { out ->
            var rows = 0
            fun row(key: String, value: String?) {
                if (value == null) return
                out.append(Tsv.join(key, value)).append('\n')
                rows++
            }
            row(HEADER, VERSION)
            row(OWNER, run.owner)
            row("at", run.at.toString())
            row("kind", run.kind)
            row("status", run.status)
            row("commit", run.commit)
            row("clean", run.clean?.toString())
            row("platform", run.platform)
            row("refused", run.refused.toString())
            row("buildFilter", run.buildFilter.toString())
            row("heard", run.heard.toString())
            row("selection", run.selection)
            row("completes", run.completes)
            row("cause", run.fullRunCause)
            row("whole", run.whole.toString())
            row("plain", run.plainClasses.toString())
            run.leftOut.forEach { row("x", it) }
            run.loosened.forEach { row("o", it) }
            run.ran.forEach { row("r", it) }
            run.failed.forEach { row("f", it) }
            run.failedOnce.forEach { row("p", it) }
            out.append(Tsv.join(END, rows.toString())).append('\n')
        }
        val part = File(dir, "$name.tmp")
        part.writeBytes(bytes.toByteArray())
        Files.move(part.toPath(), File(dir, name).toPath(), StandardCopyOption.REPLACE_EXISTING)
        prune(dir, System.currentTimeMillis())
    }

    /** The newest run is kept whatever its size. */
    fun prune(dir: File, now: Long) {
        val files = dir.listFiles().orEmpty()
        var bytes = 0L
        files.filter { startOf(it) != null }.sortedByDescending { startOf(it) }.forEachIndexed { index, file ->
            bytes += file.length()
            val old = startOf(file)!! < now - KEPT.toMillis()
            if (old || index >= MOST_RUNS || index > 0 && bytes > MOST_BYTES) file.delete()
        }
        // What a killed build was writing.
        files.filter { it.name.endsWith("$SUFFIX.tmp") && it.lastModified() < now - Duration.ofDays(1).toMillis() }.forEach(File::delete)
    }

    /** When the run in [file] started, by its name; null for any other file. */
    private fun startOf(file: File): Long? =
        if (!file.name.endsWith(SUFFIX)) null else file.name.substringBefore('-', "").toLongOrNull()

    /** [runs] by start; [unreadable] files looked like runs and were none this version reads. */
    class Read(
        val runs: List<Run>, val unreadable: Int,
        /** Those among [runs] of this checkout, whose order says which came after which. */
        val own: Set<Run>,
    )

    /** The [owner]'s runs that started at [since] or later, in [dir] and anywhere under [others]; one found twice counts once. */
    fun read(dir: File, others: Collection<File>, owner: String, since: Long): Read {
        val found = LinkedHashMap<String, File>()
        val everywhere = dir.listFiles().orEmpty().asSequence() + others.asSequence().flatMap { given ->
            // A link may lead back to where it is.
            given.walkTopDown().onEnter { it == given || !Files.isSymbolicLink(it.toPath()) }
        }
        everywhere.filter { file -> startOf(file)?.let { it >= since } == true && file.isFile }.forEach { found.putIfAbsent(it.name, it) }
        val names = Names()
        var unreadable = 0
        val own = HashSet<Run>()
        val runs = found.values.mapNotNull { file ->
            // A CI system's artifacts hold the runs of every task, and only this one's are read whole.
            val of = runCatching { ownerIn(file) }.getOrNull()
            if (of != null && of != owner) return@mapNotNull null
            val run = if (of == null) null else runCatching { parse(file, names) }.getOrNull()
            if (run == null) unreadable++
            run?.also { if (file.parentFile == dir) own += it }
        }
        return Read(runs.sortedWith(compareBy({ it.at }, { it.name })), unreadable, own)
    }

    /** Each test's name once: the lists of a large suite's runs hold the same ones a thousand times over. */
    private class Names {
        val all = ArrayList<String>()
        private val places = HashMap<String, Int>()
        private val above = HashMap<Int, IntArray>()

        fun parentsOf(place: Int): IntArray =
            above.getOrPut(place) { LeftOutTime.parentsOf(all[place]).map(::placeOf).toList().toIntArray() }

        fun placeOf(name: String): Int = places.getOrPut(name) { all += name; all.size - 1 }
        fun find(name: String): Int? = places[name]
    }

    private class Listed(private val names: Names) : AbstractSet<String>() {
        private val places = BitSet()

        fun withParents() = Listed(names).also { more ->
            more.places.or(places)
            var place = places.nextSetBit(0)
            while (place >= 0) {
                names.parentsOf(place).forEach(more.places::set)
                place = places.nextSetBit(place + 1)
            }
        }

        fun list(name: String) = places.set(names.placeOf(name))
        override val size: Int get() = places.cardinality()
        override fun contains(element: String): Boolean = names.find(element)?.let(places::get) ?: false
        override fun iterator(): Iterator<String> =
            generateSequence(places.nextSetBit(0)) { places.nextSetBit(it + 1) }.takeWhile { it >= 0 }.map { names.all[it] }.iterator()
    }

    /** Its second line's; null for no run this version reads. */
    private fun ownerIn(file: File): String? = readGzip(file.inputStream()) { input ->
        val lines = input.bufferedReader()
        if (lines.readLine() != Tsv.join(HEADER, VERSION)) return null
        Tsv.split(lines.readLine().orEmpty()).takeIf { it.size == 2 && it[0] == OWNER }?.get(1)
    }

    private fun parse(file: File, names: Names): Run? {
        val fields = HashMap<String, String>()
        val lists = listOf("x", "o", "r", "f", "p").associateWith { Listed(names) }
        var rows = 0
        var end: String? = null
        readGzip(file.inputStream()) { input ->
            for (line in input.bufferedReader().lineSequence()) {
                val (key, value) = Tsv.split(line).takeIf { it.size == 2 } ?: return null
                if (key == END) {
                    end = value
                    continue
                }
                rows++
                val list = lists[key]
                if (list != null) list.list(value) else fields[key] = value
            }
        }
        if (fields[HEADER] != VERSION || end != rows.toString()) return null
        return Run(
            file.name, fields[OWNER] ?: return null, fields["at"]?.toLongOrNull() ?: return null, fields["kind"] ?: return null,
            fields["status"] ?: return null, fields["commit"], fields["clean"]?.toBoolean(), fields["platform"],
            fields["selection"], fields["completes"], fields["refused"].toBoolean(), fields["buildFilter"].toBoolean(), fields["heard"].toBoolean(), fields["cause"],
            fields["whole"].toBoolean(), fields["plain"]?.toIntOrNull() ?: 0,
            lists.getValue("x"), lists.getValue("o"), lists.getValue("r"), lists.getValue("f"), lists.getValue("p"),
        )
    }
}
