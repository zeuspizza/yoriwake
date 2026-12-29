package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.DecisionParts
import io.github.zeuspizza.yoriwake.gradle.capture.LineTable
import io.github.zeuspizza.yoriwake.gradle.capture.ProbeStore
import io.github.zeuspizza.yoriwake.gradle.capture.readCaptureStamp
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.change.BuildsAtOnce
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.jacoco.core.data.ExecutionData
import org.jacoco.core.data.ExecutionDataStore
import org.jacoco.core.data.ExecutionDataWriter
import org.jacoco.core.data.SessionInfo

/**
 * Under `carryCoverage`, what the tests a selecting run left out covered when the map was recorded, in a
 * JaCoCo file of its own beside the run's, so that a report of both reads as a full run's would.
 *
 * Only what the safe rule left out counts, and of it only classes whose bytes are the recorded ones. The
 * run's own file never holds any of it: which part of a report was not measured now stays visible. Every
 * doubt about the whole run carries nothing, and every doubt about a piece leaves the piece out.
 */
internal object CarriedCoverage {

    const val EXEC_FILE = "carried.exec"
    const val LIST_FILE = "carried.tsv"

    /** Starts the name of the JaCoCo session, which JaCoCo's reports list, before the commit it was recorded at. */
    const val SESSION = "yoriwake-carried-"

    /** Why a whole run carries nothing. [text] completes "carried no coverage: ". */
    enum class Refusal(val token: String, val text: String) {
        NO_STORE("no-recorded-coverage", "the map holds no coverage to carry; a recording with carryCoverage on writes it, and a test task that is up to date or from the build cache records nothing"),
        ISOLATED("recorded-in-isolation", "the map was recorded with a test JVM per test class, where a test can cover code it never reaches beside the others"),
        JACOCO_CHANGED("jacoco-version-changed", "the map was recorded by another JaCoCo version than this run's"),
        FILTER_CHANGED("filter-changed", "the map was recorded under another test filter of the build than this run's"),
        DECISIONS_PARTIAL("decisions-partial", "which tests this run left out is not fully known"),
        NOT_MEASURED("not-measured", "JaCoCo left no execution file for the tests this run ran"),
        FORKING_CHANGED("forking-changed", "the map was recorded with test JVMs forked in another way than this run's"),
        SCOPE_UNKNOWN("scope-unknown", "which classes JaCoCo instruments in this run is not known"),
        EARLIER_COVERAGE("earlier-coverage", "JaCoCo's execution file already held an earlier build's coverage, which cannot be told from this run's; run with clean"),
        CLASSES_UNREADABLE("classes-unreadable", "the build's classes could not be read"),
        NOT_WRITTEN("not-written", "the file could not be written"),
    }

    /** Why one recorded test, or the code between two test classes, is not carried. */
    enum class LeftOut(val token: String) {
        /** The recording could not read what it covered. */
        NO_COVERAGE("no-coverage-recorded"),

        /** Tests of a class it belongs to ran now, and its setup with them. */
        CLASS_PARTLY_RUN("class-partly-run"),

        /** Code that ran before a test or between two, and that the engine names no class for. */
        NO_OWNER("no-owner"),

        /** This run neither ran it nor left it out, as a test that is gone. */
        NOT_DECIDED("not-decided"),
    }

    /** The class's bytes are not those the test ran. */
    const val CLASS_NOT_MATCHED = "class-not-matched"

    /** JaCoCo's includes and excludes leave the class out now, so a run of every test would cover none of it. */
    const val NOT_INSTRUMENTED = "not-instrumented"

    /** JaCoCo did not instrument the class when the map was recorded, so nothing tells what the left-out tests ran of it. */
    const val NOT_RECORDED = "not-recorded"

    sealed interface Outcome {
        /** The run ran every test: its own file says it all. */
        object NothingLeftOut : Outcome

        data class Refused(val refusal: Refusal) : Outcome

        data class Carried(val tests: Int, val classes: Int, val commit: String, val notCarried: Int, val classesNotCarried: Int) : Outcome
    }

    /** What the run says of itself. */
    class Run(
        val mapDir: File,
        /** The run's token, which its decision records name; null when unknown. */
        val token: String?,
        /** The build's own JaCoCo file for the run, null when it writes none. */
        val execution: File?,
        val jacocoVersion: String?,
        /** The digest of the build's own test filter, null without one. */
        val filter: String?,
        /** How the build forks its test JVMs, in the words the recording used. */
        val forking: String,
        /** What JaCoCo instruments in this run; null when unknown. */
        val scope: EffectiveScope?,
        /** Where the task's compiled test classes are. */
        val testOutputs: Collection<File>,
        /** Whether [execution] also holds what an earlier build wrote there. */
        val holdsEarlier: Boolean = false,
        /** Hands over every class of the build but the task's test output; false when it could not finish. */
        val classes: ((String, ByteArray) -> Unit) -> Boolean,
    )

    /** Whether the map in [mapDir] holds coverage a run could carry. */
    fun isRecorded(mapDir: File): Boolean = CoverageDecoder.hasProbeStore(mapDir) && CoverageDecoder.captureMode(mapDir) == AgentContract.MODE_SHARED

    fun clear(dir: File) {
        File(dir, EXEC_FILE).delete()
        File(dir, LIST_FILE).delete()
    }

    /** Writes [EXEC_FILE] and [LIST_FILE] into [dir] for [run], and neither unless something may be carried. */
    fun write(run: Run, dir: File): Outcome {
        clear(dir)
        // Another build of this checkout clears and writes the same records.
        if (BuildsAtOnce.other(run.mapDir) != null) return Outcome.Refused(Refusal.DECISIONS_PARTIAL)
        // What a missing or a cut record lacks may be what was left out.
        val decided = Decided.of(run)?.takeIf { it.whole } ?: return Outcome.Refused(Refusal.DECISIONS_PARTIAL)
        val store = CoverageDecoder.readProbeStore(run.mapDir)
        // Another suite: what ran before a test in its JVM, and so what it found built, may be other.
        val sameSuite = store == null || store.filter == run.filter.orEmpty()
        if (!sameSuite && decided.left.isNotEmpty()) return Outcome.Refused(Refusal.FILTER_CHANGED)
        // A test JVM that was killed leaves no decision at all, so a class as it was recorded that has none was lost.
        if (sameSuite && store != null) {
            val recorded = CoverageDecoder.readClassDigests(run.mapDir).orEmpty()
            if (store.windows.any { decided.lost(it.id) { name -> isAsRecorded(name, run.testOutputs, recorded) } }) return Outcome.Refused(Refusal.DECISIONS_PARTIAL)
        }
        if (decided.left.isEmpty()) return Outcome.NothingLeftOut
        if (!decided.byRules) return Outcome.Refused(Refusal.DECISIONS_PARTIAL)
        val commit = readCaptureStamp(run.mapDir) ?: return Outcome.Refused(Refusal.NO_STORE)
        store ?: return Outcome.Refused(Refusal.NO_STORE)
        if (CoverageDecoder.captureMode(run.mapDir) != AgentContract.MODE_SHARED) return Outcome.Refused(Refusal.ISOLATED)
        // It decides where the probes of a class sit, so another's would mark other code.
        if (store.jacocoVersion.isEmpty() || store.jacocoVersion != run.jacocoVersion) return Outcome.Refused(Refusal.JACOCO_CHANGED)
        // As a test alone in its JVM covers what it does not beside the others.
        if (store.forking != run.forking) return Outcome.Refused(Refusal.FORKING_CHANGED)
        if (run.execution?.isFile != true) return Outcome.Refused(Refusal.NOT_MEASURED)
        if (run.holdsEarlier) return Outcome.Refused(Refusal.EARLIER_COVERAGE)
        val instrumented = LineTable.instrumentedIn(run.scope ?: return Outcome.Refused(Refusal.SCOPE_UNKNOWN))
        val recorded = LineTable.instrumentedIn(
            File(run.mapDir, AgentContract.EFFECTIVE_SCOPE_FILE).takeIf(File::isFile)?.readText()?.let(EffectiveScope::parse)
                ?: return Outcome.Refused(Refusal.SCOPE_UNKNOWN),
        )
        val now = HashSet<Long>()
        val unrecorded = sortedSetOf<String>()
        val read = runCatching {
            run.classes { name, bytes ->
                now += LineTable.idOf(bytes)
                if (instrumented(name) && !recorded(name)) unrecorded += name
            }
        }
        if (!read.getOrDefault(false)) return Outcome.Refused(Refusal.CLASSES_UNREADABLE)
        return runCatching { carry(store, decided, now, instrumented, unrecorded, commit, dir) }.getOrElse {
            clear(dir)
            Outcome.Refused(Refusal.NOT_WRITTEN)
        }
    }

    /** Whether the build still has the test class [name], and not with other bytes: an edited one may have lost its tests. */
    private fun isAsRecorded(name: String, testOutputs: Collection<File>, recorded: Map<String, String>): Boolean {
        val file = testOutputs.map { File(it, name.replace('.', '/') + ".class") }.firstOrNull(File::isFile) ?: return false
        val digest = runCatching { Recordability.classDigest(file.readBytes()).value }.getOrNull()
        return digest == null || recorded[name].let { it == null || it == digest }
    }

    private fun carry(store: ProbeStore.Store, decided: Decided, now: Set<Long>, instrumented: (String) -> Boolean, unrecorded: Set<String>, commit: String, dir: File): Outcome {
        val carried = ExecutionDataStore()
        val rows = sortedSetOf<String>()
        var notCarried = 0
        fun leaveOut(record: String, reason: LeftOut) {
            if (rows.add(Tsv.join("test", record, "left-out", reason.token))) notCarried++
        }
        val tests = HashSet<String>()
        val unmatched = sortedMapOf<String, Int>()
        val outside = sortedMapOf<String, Int>()
        for (window in store.windows) {
            val verdict = decided.of(window.id) ?: continue
            if (verdict.test == null && window.probes.isEmpty()) continue
            val reason = verdict.leftOut
            if (reason != null) {
                leaveOut(window.id, reason)
                continue
            }
            verdict.test?.let(tests::add)
            rows += Tsv.join("test", window.id, "carried", "")
            for (each in window.probes) {
                if (!instrumented(each.name)) outside.merge(each.name, 1, Int::plus)
                else if (each.id in now) carried.put(ExecutionData(each.id, each.name.replace('.', '/'), each.hits.copyOf()))
                else unmatched.merge(each.name, 1, Int::plus)
            }
        }
        (decided.left - tests).forEach { leaveOut(it, LeftOut.NO_COVERAGE) }
        unrecorded.forEach { rows += Tsv.join("class", it, "left-out", NOT_RECORDED, "") }
        for ((reason, classes) in listOf(CLASS_NOT_MATCHED to unmatched, NOT_INSTRUMENTED to outside)) {
            classes.forEach { (name, records) -> rows += Tsv.join("class", name, "left-out", reason, records.toString()) }
        }

        dir.mkdirs()
        val classes = carried.contents.sortedBy { it.name }
        val temporary = File(dir, "$EXEC_FILE.tmp")
        temporary.outputStream().buffered().use { out ->
            val writer = ExecutionDataWriter(out)
            // When it was recorded, which JaCoCo's reports show beside the session's name.
            writer.visitSessionInfo(SessionInfo(SESSION + commit.take(12), store.recordedAt, store.recordedAt))
            classes.forEach(writer::visitClassExecution)
            writer.flush()
        }
        writeAtomically(File(dir, LIST_FILE), buildString {
            append("#!recorded-at\t$commit\n")
            append("#!Coverage of tests this run left out, as recorded at that commit. Not measured by this run. It holds as far as each test runs the same code again.\n")
            rows.forEach { append(it).append('\n') }
        })
        // Last: a report reads it once it is there.
        Files.move(temporary.toPath(), File(dir, EXEC_FILE).toPath(), StandardCopyOption.REPLACE_EXISTING)
        return Outcome.Carried(
            tests.size, classes.size, commit,
            notCarried, classesNotCarried = (unmatched.keys + outside.keys + unrecorded).size,
        )
    }

    /** One line for the console, or null when there is nothing to say. */
    fun line(taskPath: String, outcome: Outcome, dir: File): String? = when (outcome) {
        Outcome.NothingLeftOut -> null
        is Outcome.Refused -> "[yoriwake] $taskPath: carried no coverage (${outcome.refusal.token}): ${outcome.refusal.text}."
        is Outcome.Carried -> "[yoriwake] $taskPath: ${File(dir, EXEC_FILE)} holds what ${count(outcome.tests, "left-out test")} " +
            "covered of ${count(outcome.classes, "class")} when the map was recorded at ${outcome.commit.take(12)}, not measured by this run." +
            (if (outcome.notCarried + outcome.classesNotCarried == 0) ""
            else " Not carried: ${count(outcome.notCarried, "record")} and ${count(outcome.classesNotCarried, "class")}; $LIST_FILE beside it says why.")
    }

    private fun count(of: Int, what: String) = "$of $what" + if (of == 1) "" else if (what.endsWith("s")) "es" else "s"

    /** Which tests the run left out by the safe rule, and which it ran, from its test JVMs' decision records. */
    private class Decided(val left: Set<String>, ran: Set<String>, val whole: Boolean, val byRules: Boolean) {
        class Fate(val test: String?, val leftOut: LeftOut?)

        private val decided = left + ran
        private val above = decided.flatMapTo(HashSet(), ::containersOf)
        private val aboveRan = ran.flatMapTo(HashSet(), ::containersOf)

        /** The class or suite of each decided test, by name: an engine may have taken it over from another. */
        private val classes = decided.mapNotNullTo(HashSet(), ::classOf)

        /** Whether [id] is of a test class, or of a suite, that [exists] and that no decision of the run is of. */
        fun lost(id: String, exists: (String) -> Boolean): Boolean {
            if (id == AgentContract.UNATTRIBUTED_RECORD_ID) return false
            return id.removePrefix(AgentContract.CLASS_SCOPED_RECORD_PREFIX).split('|').filter(String::isNotEmpty).any { one ->
                val name = classOf(one)
                name != null && name !in classes && exists(name)
            }
        }

        /** What becomes of the record [id], or null when this run needs nothing of it: the test ran. */
        fun of(id: String): Fate? {
            if (id == AgentContract.UNATTRIBUTED_RECORD_ID) return Fate(null, LeftOut.NO_OWNER)
            if (id.startsWith(AgentContract.CLASS_SCOPED_RECORD_PREFIX)) {
                val scopes = id.removePrefix(AgentContract.CLASS_SCOPED_RECORD_PREFIX).split('|').filter(String::isNotEmpty)
                return when {
                    scopes.any { it in aboveRan } -> Fate(null, LeftOut.CLASS_PARTLY_RUN)
                    scopes.isEmpty() || scopes.any { it !in above } -> Fate(null, LeftOut.NOT_DECIDED)
                    else -> Fate(null, null)
                }
            }
            // A template's or a factory's invocations are recorded below the test that was decided.
            val test = (sequenceOf(id) + containersOf(id).asReversed()).firstOrNull { it in decided } ?: return Fate(null, LeftOut.NOT_DECIDED)
            return if (test in left) Fate(test, null) else null
        }

        companion object {
            /** Null when no test JVM left a record. */
            fun of(run: Run): Decided? {
                var unread = false
                val merged = DecisionParts.read(run.mapDir, run.token) { unread = true }
                    ?: return if (unread) Decided(emptySet(), emptySet(), whole = false, byRules = false) else null
                val left = HashSet<String>()
                val ran = HashSet<String>()
                val notes = HashMap<String, String>()
                merged.text.lineSequence().forEach { line ->
                    if (line.startsWith(AgentContract.NOTE_PREFIX)) {
                        Tsv.split(line.removePrefix(AgentContract.NOTE_PREFIX)).let { notes[it[0]] = it.getOrElse(1) { "" } }
                    } else if (line.isNotEmpty() && !line.startsWith("#")) {
                        val (test, verdict, reason) = Tsv.split(line).let { Triple(it[0], it.getOrNull(1), it.getOrNull(2)) }
                        // Not one only a looser mode left out, or that ran elsewhere: nothing says it is as recorded.
                        if (verdict == Verdict.SKIPPED.inclusionToken() && reason == Verdict.SKIPPED.reasonToken()) left += test else ran += test
                    }
                }
                // A test two test JVMs decided differently ran in one of them.
                left -= ran
                // Classes on a plain JUnit 4 runner are left out whole, and only counted.
                val named = notes[AgentContract.PLAIN_LEFT_OUT_NOTE].let { it == null || it == "0" }
                return Decided(left, ran, whole = merged.partial == null && named, byRules = notes[AgentContract.RULES_NOTE] == AgentContract.RULES_COMPLETE)
            }

            /** What the segment below the engine's own names, whatever the engine calls a class: `class`, `runner`, `spec`. */
            private fun classOf(id: String): String? =
                containersOf("$id/[").getOrNull(1)?.substringAfterLast("]/[")?.substringAfter(':')?.removeSuffix("]")

            private fun containersOf(id: String): List<String> = buildList {
                var end = id.indexOf("]/[")
                while (end >= 0) {
                    add(id.substring(0, end + 1))
                    end = id.indexOf("]/[", end + 1)
                }
            }
        }
    }
}
