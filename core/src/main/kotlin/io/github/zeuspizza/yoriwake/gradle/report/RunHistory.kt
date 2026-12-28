package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.BitSet
import java.util.UUID
import java.util.zip.GZIPInputStream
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
    private const val END = "end"
    const val SUFFIX = ".tsv.gz"

    class Run(
        /** The file's name, by which one run read from two places counts once. */
        val name: String,
        val task: String,
        /** When the test task started, in milliseconds since the epoch. */
        val at: Long,
        /** As [LastRun.Run.kind]. */
        val kind: String,
        /** As [RunStatus.Kind.token]. */
        val status: String,
        val commit: String?,
        /** Whether nothing differed from [commit] where the run started. */
        val clean: Boolean,
        /** The system and the Java version the tests ran on; null when it is not known. */
        val platform: String?,
        /** On a selecting run that a complement run can complete: the digest of the record it left. */
        val selection: String?,
        /** On a complement run that left tests out: the digest of the record it completed. */
        val completes: String?,
        /** A complement run that found no record it matches, and so ran everything. */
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
    )

    /**
     * The run [last] tells of, which started [at]. [asked] is whether it was to select; [record] the
     * selection record it left, and [completed] the one it left tests out by.
     */
    fun of(last: LastRun.Written, at: Long, asked: Boolean, startedClean: Boolean, platform: String?, record: File?, completed: File?): Run {
        val notes = last.decided.notes
        // Another build's files cannot be told from this one's.
        val known = !last.run.beside
        val leftOut = last.decided.leftOut?.takeIf { known }
        val byReason = leftOut.orEmpty().entries.groupBy({ RunStatus.Reason.of(it.value) }, { it.key })
        val full = asked && last.status.kind == RunStatus.Kind.FULL_RUN
        return Run(
            name = "", last.run.taskPath, at, last.run.kind, last.status.kind.token, last.run.commit,
            // A selection record is left only by a run that started and ended on a clean tree.
            clean = known && (startedClean || record != null), platform, selection = record?.let(::digestOf), completes = completed?.let(::digestOf),
            refused = last.run.kind == LastRun.COMPLEMENT && completed == null, buildFilter = last.run.unionFilter != null, heard = known && last.whole,
            fullRunCause = if (!full) null else CAUSES.firstNotNullOfOrNull { notes[it]?.ifEmpty { null } } ?: CAUSE_NOT_NOTED,
            whole = leftOut != null, plainClasses = notes[AgentContract.PLAIN_LEFT_OUT_NOTE]?.toIntOrNull() ?: 0,
            leftOut = byReason[RunStatus.Reason.NO_CHANGE_REACHES].orEmpty().toSet(), loosened = byReason[RunStatus.Reason.LOOSENED].orEmpty().toSet(),
            ran = if (known) last.outcomes.settled else emptySet(),
            failed = if (known) last.outcomes.failures.filterNot { it.passedOnRetry }.mapTo(LinkedHashSet()) { it.id } else emptySet(),
        )
    }

    const val CAUSE_NOT_NOTED = "not-noted"

    /** What says why a run asked to select ran everything, the most telling first. */
    private val CAUSES = listOf(AgentContract.REFUSAL_KIND_NOTE, AgentContract.DECLINES_NOTE, AgentContract.FULL_RUN_KIND_NOTE)

    private fun digestOf(file: File) =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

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
            row("task", run.task)
            row("at", run.at.toString())
            row("kind", run.kind)
            row("status", run.status)
            row("commit", run.commit)
            row("clean", run.clean.toString())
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

    /** The [task]'s runs that started at [since] or later, in [dir] and anywhere under [others]; one found twice counts once. */
    fun read(dir: File, others: Collection<File>, task: String, since: Long): Read {
        val found = LinkedHashMap<String, File>()
        val everywhere = dir.listFiles().orEmpty().asSequence() + others.asSequence().flatMap { it.walkTopDown() }
        everywhere.filter { file -> startOf(file)?.let { it >= since } == true && file.isFile }.forEach { found.putIfAbsent(it.name, it) }
        val names = Names()
        var unreadable = 0
        val own = HashSet<Run>()
        val runs = found.values.mapNotNull { file ->
            val run = runCatching { parse(file, names) }.getOrNull()
            if (run == null) unreadable++
            run?.takeIf { it.task == task }?.also { if (file.parentFile == dir) own += it }
        }
        return Read(runs.sortedWith(compareBy({ it.at }, { it.name })), unreadable, own)
    }

    /** Each test's name once: the lists of a large suite's runs hold the same ones a thousand times over. */
    private class Names {
        val all = ArrayList<String>()
        private val places = HashMap<String, Int>()

        fun placeOf(name: String): Int = places.getOrPut(name) { all += name; all.size - 1 }
        fun find(name: String): Int? = places[name]
    }

    private class Listed(private val names: Names) : AbstractSet<String>() {
        private val places = BitSet()

        fun list(name: String) = places.set(names.placeOf(name))
        override val size: Int get() = places.cardinality()
        override fun contains(element: String): Boolean = names.find(element)?.let(places::get) ?: false
        override fun iterator(): Iterator<String> =
            generateSequence(places.nextSetBit(0)) { places.nextSetBit(it + 1) }.takeWhile { it >= 0 }.map { names.all[it] }.iterator()
    }

    private fun parse(file: File, names: Names): Run? {
        val fields = HashMap<String, String>()
        val lists = listOf("x", "o", "r", "f").associateWith { Listed(names) }
        var rows = 0
        var end: String? = null
        GZIPInputStream(file.inputStream()).bufferedReader().useLines { lines ->
            for (line in lines) {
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
            file.name, fields["task"] ?: return null, fields["at"]?.toLongOrNull() ?: return null, fields["kind"] ?: return null,
            fields["status"] ?: return null, fields["commit"], fields["clean"].toBoolean(), fields["platform"],
            fields["selection"], fields["completes"], fields["refused"].toBoolean(), fields["buildFilter"].toBoolean(), fields["heard"].toBoolean(), fields["cause"],
            fields["whole"].toBoolean(), fields["plain"]?.toIntOrNull() ?: 0,
            lists.getValue("x"), lists.getValue("o"), lists.getValue("r"), lists.getValue("f"),
        )
    }
}
