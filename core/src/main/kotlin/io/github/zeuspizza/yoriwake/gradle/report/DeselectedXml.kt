package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.capture.DecisionParts
import io.github.zeuspizza.yoriwake.gradle.capture.readCaptureStamp
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * `reportDeselected`: adds the tests a run left out to the JUnit XML the build wrote, as skipped tests under
 * the names the build gives them when they run, so that whatever reads the report shows them and keeps
 * one history for each. What the build wrote stays as it is, byte for byte, but for its two counts.
 */
internal object DeselectedXml {

    /** How a left-out test's `skipped` message starts; what follows is its row's reason in `decisions.tsv`. */
    const val MESSAGE = "not selected: "

    /** The property of a report yoriwake wrote whole, for a class that ran nothing. */
    const val MARKER = "yoriwake.deselected"

    /** What the test JVM knew of a test it left out; see [AgentContract.LEFT_OUT_NAME_LINE_PREFIX]. */
    class Names(
        val id: String,
        val className: String,
        val classDisplayName: String,
        val classTitle: String,
        val displayName: String,
        val legacyName: String,
    ) {
        private val segments = FilterRule.segments(id)

        /** The engine that would run it: inside a suite, the one the suite runs. */
        val engine: String = segments.lastOrNull { it[0] == "engine" }?.get(1).orEmpty()

        /** The value of the id's last segment of [type]; null without one. */
        fun segment(type: String): String? = segments.lastOrNull { it[0] == type }?.get(1)
    }

    /** Where a report files a test: in the suite [suite], under [className] and [name]. */
    class Case(
        val suite: String,
        /** What the suite's file is named after. */
        val file: String,
        val className: String,
        val name: String,
    )

    class Run(
        val mapDir: File,
        val token: String?,
        /** Where the build writes its JUnit XML. */
        val reports: File,
        /** When the run began: an older file is an earlier run's, which Surefire leaves for a class it does not run. */
        val since: Long,
        /** The name the build's report gives a test, or null when that is not known. */
        val naming: (Names) -> Case?,
        /** Where the files of classes that ran nothing are listed, for [clear]. */
        val created: File,
    )

    /** What became of the tests a run left out. */
    class Outcome(
        val written: Int,
        val templates: Int,
        val unnamed: Int,
        val present: Int,
        val loosened: Int,
        val failed: Int,
        val partial: Boolean,
        val problem: String?,
    ) {
        /** What the run says of them; empty where it left out none. */
        fun lines(taskPath: String): List<String> {
            fun count(number: Int, one: String, more: String = one) = if (number == 0) null else "$number ${if (number == 1) one else more}"
            val not = listOfNotNull(
                count(templates, "named only as it runs, such as a parameterized test", "named only as they run, such as parameterized tests"),
                count(unnamed, "whose name in the report is not known"),
                count(present, "the report already has under the same name"),
                count(loosened, "left out by optimistic mode alone"),
                count(failed, "in a file that could not be written ($problem)"),
            )
            val told = written + templates + unnamed + present + loosened + failed
            return listOfNotNull(
                if (told == 0) null
                else "[yoriwake] $taskPath: added ${count(written, "left-out test", "left-out tests") ?: "no left-out test"} to the JUnit XML report as skipped" +
                    if (not.isEmpty()) "" else "; not added: ${not.joinToString(", ")}",
                if (!partial) null else "[yoriwake] $taskPath: the decision record is incomplete, so some left-out tests may be missing from the JUnit XML report",
            )
        }
    }

    /** Null when no test JVM left a decision record, as in a run that ran nothing. */
    fun write(run: Run): Outcome? {
        var unread = false
        val merged = DecisionParts.read(run.mapDir, run.token) { unread = true }
            ?: return if (unread) Outcome(0, 0, 0, 0, 0, 0, partial = true, problem = null) else null
        val ran = HashSet<String>()
        val left = LinkedHashMap<String, String>()
        val told = HashMap<String, List<String>>()
        merged.text.lineSequence().forEach { line ->
            when {
                line.startsWith(AgentContract.LEFT_OUT_NAME_LINE_PREFIX) ->
                    Tsv.split(line.removePrefix(AgentContract.LEFT_OUT_NAME_LINE_PREFIX)).let { told[it[0]] = it.drop(1) }
                line.isEmpty() || line.startsWith("#") -> Unit
                else -> Tsv.split(line).let { row ->
                    if (row.getOrNull(1) == Verdict.SKIPPED.inclusionToken()) left[row[0]] = row.getOrElse(2) { "" } else ran += row[0]
                }
            }
        }
        // A test two test JVMs decided differently ran in one of them.
        left.keys -= ran
        var templates = 0
        var unnamed = 0
        var loosened = 0
        val cases = ArrayList<Case>()
        for ((id, reason) in left) {
            val fields = told[id].orEmpty()
            when {
                fields.firstOrNull() == AgentContract.LEFT_OUT_NOT_REPORTED -> Unit
                // The safe rule's alone: a test only a looser mode left out may reach the change.
                reason != Verdict.SKIPPED.reasonToken() -> loosened++
                fields.firstOrNull() == AgentContract.LEFT_OUT_TEMPLATE -> templates++
                fields.firstOrNull() != AgentContract.LEFT_OUT_NAMED || fields.size < 6 -> unnamed++
                else -> run.naming(Names(id, fields[1], fields[2], fields[3], fields[4], fields[5]))?.let(cases::add) ?: run { unnamed++ }
            }
        }
        val added = if (cases.isEmpty()) Added(0, 0, 0, null) else add(run, cases)
        return Outcome(added.written, templates, unnamed, added.present, loosened, added.failed, merged.partial != null, added.problem)
    }

    private class Added(val written: Int, val present: Int, val failed: Int, val problem: String?)

    private fun add(run: Run, cases: List<Case>): Added {
        val ofThisRun = reportsIn(run.reports).filter { it.lastModified() >= run.since }
        val reports = ofThisRun.mapNotNull { file ->
            // One that is no report, or a broken one, is the build's own business.
            runCatching { file to JUnitXmlScan.of(file) }.getOrNull()
        }
        val seen = reports.flatMapTo(HashSet()) { (_, scan) -> scan.tests }
        val byClass = HashMap<String, Int>()
        val bySuite = HashMap<String, Int>()
        reports.forEachIndexed { index, (_, scan) ->
            scan.tests.forEach { byClass.putIfAbsent(it.first, index) }
            bySuite.putIfAbsent(scan.suite, index)
        }
        var present = 0
        val existing = LinkedHashMap<Int, MutableList<Case>>()
        val fresh = LinkedHashMap<String, MutableList<Case>>()
        for (case in cases) {
            if (!seen.add(clean(case.className) to clean(case.name))) {
                present++
                continue
            }
            val index = byClass[clean(case.className)] ?: bySuite[clean(case.suite)]
            if (index != null) existing.getOrPut(index, ::ArrayList) += case else fresh.getOrPut(case.file, ::ArrayList) += case
        }
        val text = explanation(run.mapDir)
        var written = 0
        var failed = 0
        var problem: String? = null
        fun attempt(of: List<Case>, body: () -> Unit) {
            try {
                body()
                written += of.size
            } catch (failure: Exception) {
                failed += of.size
                problem = problem ?: failure.toString()
            }
        }
        for ((index, of) in existing) attempt(of) {
            val (file, scan) = reports[index]
            replace(file) { target -> scan.copyWith(file, target, of.map { element(it, text) }) }
        }
        val taken = ofThisRun.mapTo(HashSet()) { it.name.lowercase() }
        val host = reports.firstNotNullOfOrNull { it.second.hostname } ?: "localhost"
        val created = ArrayList<String>()
        for ((name, of) in fresh) attempt(of) {
            // Two classes whose names differ only in letter case, or are cut to the same text.
            val file = (sequenceOf("") + generateSequence(1) { it + 1 }.map { "-$it" }).map { fileName(name, it) }.first { taken.add(it.lowercase()) }
            run.reports.mkdirs()
            created += file
            replace(File(run.reports, file)) { target -> target.writeText(whole(of, host, text)) }
        }
        if (created.isNotEmpty()) {
            run.created.parentFile.mkdirs()
            run.created.writeText(created.joinToString("") { File(run.reports, it).path + "\n" })
        }
        return Added(written, present, failed, problem)
    }

    /**
     * Removes the reports of classes that ran nothing which [created] lists, where they are still ours: the next
     * run's tests decide anew, and nothing of the build's own takes them away.
     */
    fun clear(created: File) {
        if (!created.isFile) return
        created.readLines().map(::File).filter(::isOurs).forEach { it.delete() }
        created.delete()
    }

    /** Whether yoriwake wrote [report] whole, for a class that ran nothing. */
    fun isOurs(report: File): Boolean = runCatching {
        report.inputStream().use { String(it.readNBytes(HEAD), Charsets.UTF_8) }.contains(MARKER_ELEMENT)
    }.getOrDefault(false)

    private fun reportsIn(dir: File): List<File> =
        dir.listFiles { file -> file.isFile && file.name.startsWith("TEST-") && file.name.endsWith(".xml") }.orEmpty().sortedBy(File::getName)

    /** `TEST-<name>.xml`, as both build tools name a class's file; a name too long for a file system is cut, with its hash. */
    private fun fileName(name: String, suffix: String): String {
        val safe = buildString { name.forEach { if (it.isLetterOrDigit() || it in " _.$-") append(it) else append('#').append(it.code.toString(16)) } }
        val short = if (safe.toByteArray().size <= LONGEST) safe else safe.take(LONGEST / 4) + "-" + Integer.toHexString(name.hashCode())
        return "TEST-$short$suffix.xml"
    }

    /** Written beside [file] and moved into its place, so that a reader never finds half a report. */
    private fun replace(file: File, content: (File) -> Unit) {
        val staging = File(file.parentFile, file.name + ".yoriwake")
        try {
            content(staging)
            Files.move(staging.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            staging.delete()
        }
    }

    private fun explanation(mapDir: File): String {
        val commit = readCaptureStamp(mapDir)?.let { ", at ${it.take(12)}" }.orEmpty()
        return "yoriwake left this test out of the run: the change reaches nothing it used when the map was recorded$commit."
    }

    private fun element(case: Case, text: String): String =
        "<testcase name=\"${escape(case.name)}\" classname=\"${escape(case.className)}\" time=\"0.0\">\n" +
            "    <skipped message=\"${escape(MESSAGE + Verdict.SKIPPED.reasonToken())}\">${escape(text)}</skipped>\n" +
            "  </testcase>"

    private fun whole(cases: List<Case>, hostname: String, text: String): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<testsuite name=\"${escape(cases.first().suite)}\" tests=\"${cases.size}\" skipped=\"${cases.size}\" failures=\"0\" errors=\"0\" ")
        append("timestamp=\"${Instant.now().truncatedTo(ChronoUnit.MILLIS)}\" hostname=\"${escape(hostname)}\" time=\"0.0\">\n")
        append("  <properties>\n    $MARKER_ELEMENT\n  </properties>\n")
        cases.forEach { append("  ").append(element(it, text)).append('\n') }
        append("  <system-out><![CDATA[]]></system-out>\n  <system-err><![CDATA[]]></system-err>\n</testsuite>\n")
    }

    /** [value] as a report can hold it: XML has no way to write some characters, which both build tools replace. */
    private fun clean(value: String): String {
        if (value.all { it.code in 0x20..0xD7FF }) return value
        return buildString {
            var index = 0
            while (index < value.length) {
                val point = value.codePointAt(index)
                val allowed = point == 0x9 || point == 0xA || point == 0xD || point in 0x20..0xD7FF || point in 0xE000..0xFFFD || point >= 0x10000
                if (allowed) appendCodePoint(point) else append('?')
                index += Character.charCount(point)
            }
        }
    }

    private fun escape(value: String): String = buildString {
        for (char in clean(value)) when (char) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\t', '\n', '\r' -> append("&#").append(char.code).append(';')
            else -> append(char)
        }
    }

    private const val MARKER_ELEMENT = "<property name=\"$MARKER\" value=\"true\"/>"
    private const val HEAD = 8192

    /** Below what file systems allow (255 bytes), with room for what is put around it. */
    private const val LONGEST = 200
}
