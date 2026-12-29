package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import java.io.File
import java.io.IOException
import java.io.Writer

/** Writes one JSON object field by field: a large suite's lists are more than one text should hold. */
internal class JsonReport(private val out: Writer) {
    private var first = true

    fun field(name: String, value: String) {
        out.append(if (first) "{\n" else ",\n").append("  \"$name\": ").append(value)
        first = false
    }

    fun head(asked: MapReport, map: RecordedMap) {
        field("version", "$VERSION")
        field("task", Json.string(asked.task))
        field("status", Json.string(OK))
        field("reason", "null")
        field("map", map.json())
    }

    fun <T> rows(name: String, rows: List<T>, fields: (T) -> List<Pair<String, String>>) {
        field(name, "[")
        rows.forEachIndexed { index, row ->
            out.append(if (index == 0) "\n    " else ",\n    ")
                .append(fields(row).joinToString(", ", "{ ", " }") { (key, value) -> "\"$key\": $value" })
        }
        out.append(if (rows.isEmpty()) "]" else "\n  ]")
    }

    fun end() {
        out.append("\n}\n")
    }

    companion object {
        const val VERSION = 1

        /** The `status` of a report with lists; any other is why it has none. */
        const val OK = "ok"
    }
}

/** The files of one report of a task's map, a Markdown and a JSON one of the same name. */
internal object MapReportFiles {

    /** Where each report goes beneath a module's build directory. */
    const val DIR = "reports/yoriwake"

    /**
     * [name], a test task's or an execution's, as a file name on every system; told apart from those of
     * the module's [others] that would be the same file where letter case does not count.
     */
    fun nameOf(name: String, others: Collection<String>): String {
        fun plain(of: String) = of.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val taken = others.any { it != name && plain(it).equals(plain(name), ignoreCase = true) }
        return if (taken) MapLocation.sanitize(name) else plain(name)
    }

    /** What a report writes, made before either file is touched. */
    private class Made(val markdown: String, val json: (Writer) -> Unit)

    /** Writes the survey and answers the line to print. */
    fun survey(asked: MapReport, markdown: File, json: File): String = write(asked, markdown, json, "survey") { map ->
        val survey = Survey.of(map, asked.mapDir, asked.testClasses)
        Made(SurveyRender.markdown(asked, map, survey)) { SurveyRender.json(asked, map, survey, it) }
    }

    /** Writes the ranking and answers the line to print. */
    fun rank(asked: MapReport, markdown: File, json: File): String = write(asked, markdown, json, "ranking") { map ->
        val rank = Rank.of(map, asked.mapDir)
        Made(RankRender.markdown(asked, map, rank)) { RankRender.json(asked, map, rank, it) }
    }

    private fun write(asked: MapReport, markdown: File, json: File, report: String, make: (RecordedMap) -> Made): String {
        val before = RecordedMap.stampOf(asked.mapDir)
        var none = RecordedMap.None("", "")
        var made: Made? = null
        try {
            when (val read = RecordedMap.read(asked)) {
                is RecordedMap.None -> none = read
                is RecordedMap.Held -> made = make(read.map)
            }
        } catch (unreadable: IOException) {
            none = RecordedMap.None("map-unreadable", "the map could not be read ($unreadable). Run `${asked.recordWith}` to record it anew.")
        }
        // The map is many files, and a run beside this build replaces them one by one.
        if (made != null && RecordedMap.stampOf(asked.mapDir) != before) {
            made = null
            none = RecordedMap.None("map-replaced", "a run replaced the map while it was read. Ask for the report again.")
        }
        markdown.parentFile.mkdirs()
        if (made != null) {
            writeAtomically(markdown, made.markdown)
            writeAtomically(json) { made.json(it) }
            return "${asked.task}: $report written to $markdown"
        }
        writeAtomically(markdown, "# Nothing to list for ${Markdown.code(asked.task)}\n\n`${none.token}`: ${none.reason}\n")
        writeAtomically(json) { out ->
            JsonReport(out).run {
                field("version", "${JsonReport.VERSION}")
                field("task", Json.string(asked.task))
                field("status", Json.string(none.token))
                field("reason", Json.string(none.reason))
                end()
            }
        }
        return "${asked.task}: nothing to list, ${none.token}: ${none.reason}"
    }
}
