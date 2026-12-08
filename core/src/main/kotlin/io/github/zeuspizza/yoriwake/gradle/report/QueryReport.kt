package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import java.io.File

/**
 * `query.json`: which tests a selecting run of this change would run, and why, for a coding agent or
 * a script. One file per test task (Gradle) or test execution (Maven). Never narrower than the run:
 * a full run carries no `tests` field at all, and whatever only the run itself can add is named in
 * `alsoRuns` with `complete: false`.
 */
internal object QueryReport {

    const val FILE = "query.json"

    /** What the caller asked about beyond the pending change; each only adds to it. */
    class Inputs(
        val files: List<String> = emptyList(),
        val classes: List<String> = emptyList(),
        val patchPaths: List<String> = emptyList(),
        /** Classes no project's sources hold. */
        val unresolved: List<String> = emptyList(),
        /** Paths asked for that git does not report changed: not edited yet, so judged on the capture's bytes. */
        val unedited: List<String> = emptyList(),
    ) {
        fun withUnedited(paths: Collection<String>) = Inputs(files, classes, patchPaths, unresolved, paths.sorted())
    }

    /** What the run may run beyond [Answer.tests], which only its test JVM can name. */
    class AlsoRuns(
        /** Test output classes no map id names: new test classes among them, helpers too. */
        val notInMapClasses: List<String> = emptyList(),
        /** Map-known test classes whose source changed: a method the map never saw runs as not in the map. */
        val changedTestClasses: List<String> = emptyList(),
        val alwaysRunPatterns: List<String> = emptyList(),
        /** The pin and declared-dependency tags found on the test runtime classpath. */
        val tags: List<String> = emptyList(),
        /** Why the tag scan did not finish, or null; an unfinished scan cannot rule a tag out. */
        val tagScanIncomplete: String? = null,
    )

    /** One task's answer. */
    class Answer(
        val task: String,
        val pluginVersion: String,
        val runCommand: String,
        val base: String? = null,
        val mapCommit: String? = null,
        val mode: String = io.github.zeuspizza.yoriwake.agent.select.Strictness.SAFE.token(),
        /** False when the plugin does not select for this task at all. */
        val selectable: Boolean = true,
        val fullRun: Boolean,
        val fullRunKind: String? = null,
        val refusalKind: String? = null,
        val reason: String? = null,
        val inputs: Inputs = Inputs(),
        val changedClasses: Int = 0,
        val unmappablePathsSample: List<String> = emptyList(),
        val known: Int = 0,
        val tests: List<QueryAnswer.Test> = emptyList(),
        val alsoRuns: AlsoRuns = AlsoRuns(),
        /** Reasons the list is open that no other field states (a whole-class runner, class rounding). */
        val openBecause: List<String> = emptyList(),
        val limit: Int? = null,
    ) {
        val truncated get() = !fullRun && limit != null && tests.size > limit

        /** Why the selecting run may run more than this answer lists; empty means it lists all of it. */
        val incompleteReasons: List<String>
            get() = buildList {
                if (inputs.unresolved.isNotEmpty()) add("classes no project's sources hold: ${inputs.unresolved.joinToString()}")
                if (fullRun) return@buildList
                if (alsoRuns.notInMapClasses.isNotEmpty()) add("test output classes the map has never seen run as not in the map")
                if (alsoRuns.changedTestClasses.isNotEmpty()) add("changed test classes may hold tests the map has never seen")
                if (alsoRuns.alwaysRunPatterns.isNotEmpty()) add("always-run patterns are matched when the tests run")
                alsoRuns.tags.forEach { add("tests tagged $it are judged when the tests run") }
                if (inputs.unedited.isNotEmpty()) {
                    add("files named before they are edited are judged on their current bytes; an edit to a constant, an inline function or an annotation can widen the run")
                }
                alsoRuns.tagScanIncomplete?.let { add("the scan for pin tags did not finish: $it") }
                if (mode != io.github.zeuspizza.yoriwake.agent.select.Strictness.SAFE.token()) {
                    add("mode $mode leaves out tests the safe rule runs")
                }
                addAll(openBecause)
                if (truncated) add("the list is cut at $limit tests")
            }

        fun toJson(): String = buildString {
            val everything = fullRun || !selectable
            append("{\n")
            field("version", "1")
            field("pluginVersion", Json.string(pluginVersion))
            field("task", Json.string(task))
            field("base", Json.string(base))
            field("mapCommit", Json.string(mapCommit))
            field("mode", Json.string(mode))
            field("selectable", selectable.toString())
            field("fullRun", everything.toString())
            field("fullRunKind", Json.string(fullRunKind))
            field("refusalKind", Json.string(refusalKind))
            field("reason", Json.string(reason))
            append("  \"inputs\": { \"files\": ${Json.strings(inputs.files)}, \"classes\": ${Json.strings(inputs.classes)}, ")
            append("\"patchPaths\": ${Json.strings(inputs.patchPaths)}, \"unresolved\": ${Json.strings(inputs.unresolved)}, \"unedited\": ${Json.strings(inputs.unedited)} },\n")
            field("changedClasses", changedClasses.toString())
            field("unmappablePathsSample", Json.strings(unmappablePathsSample.take(UNMAPPABLE_SAMPLE)))
            field("known", known.toString())
            // A full run has no list at all, never an empty one: a consumer iterating it must fail,
            // not run nothing.
            field("run", Json.string(if (everything) "everything" else "selected"))
            if (!everything) {
                field("selected", tests.size.toString())
                append("  \"tests\": [")
                val listed = if (limit == null) tests else tests.take(limit)
                append(listed.joinToString(",") { test ->
                    "\n    { \"id\": ${Json.string(test.id)}, \"className\": ${Json.string(test.className)}, " +
                        "\"verdict\": ${Json.string(test.verdict.reasonToken())}, \"rules\": ${Json.string(test.rules)} }"
                })
                append(if (listed.isEmpty()) "],\n" else "\n  ],\n")
                field("truncated", truncated.toString())
            }
            field("runCommand", Json.string(runCommand))
            append("  \"alsoRuns\": { \"notInMapClasses\": ${Json.strings(alsoRuns.notInMapClasses)}, ")
            append("\"changedTestClasses\": ${Json.strings(alsoRuns.changedTestClasses)}, ")
            append("\"alwaysRunPatterns\": ${Json.strings(alsoRuns.alwaysRunPatterns)}, ")
            append("\"tags\": ${Json.strings(alsoRuns.tags)}, \"tagScanIncomplete\": ${Json.string(alsoRuns.tagScanIncomplete)} },\n")
            val reasons = incompleteReasons
            field("complete", reasons.isEmpty().toString())
            append("  \"incompleteReasons\": ${Json.strings(reasons)}\n")
            append("}\n")
        }

        private fun StringBuilder.field(name: String, value: String) {
            append("  \"").append(name).append("\": ").append(value).append(",\n")
        }
    }

    /**
     * Where a task's answer goes: `<outputDir>/<sanitized task>.json` when the caller named a
     * directory, else `query.json` beside the task's map.
     */
    fun fileFor(mapDir: File, outputDir: File?, sanitizedTask: String): File =
        if (outputDir == null) File(mapDir, FILE) else File(outputDir, "$sanitizedTask.json")

    /** Writes [answer] whole, so a reader never sees half of it. */
    fun write(file: File, answer: Answer) {
        file.parentFile.mkdirs()
        val partial = File(file.parentFile, file.name + ".part")
        partial.writeText(answer.toJson())
        java.nio.file.Files.move(partial.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    /**
     * The project file the MCP server reads to name what produced no answer: this project, every
     * project of the build, and each test task it answers for with its answer's file name, even none.
     * A project that does not apply the plugin writes none, and so is named unanswered.
     */
    /**
     * The answer for a decision, from [common] (task, command, base, inputs): a full run as it is,
     * else the listed tests and what only the run can add, read from the task's [testOutputs] and
     * test runtime [classpath] ([isAgent] names the agent's own jar, whose constants would match).
     */
    fun decided(
        common: Answer,
        answer: io.github.zeuspizza.yoriwake.agent.select.QueryAnswer,
        scoped: io.github.zeuspizza.yoriwake.gradle.change.ScopedChange,
        testOutputs: Collection<File>,
        classpath: Collection<File>,
        isAgent: (File) -> Boolean,
        alwaysRun: List<String>,
        platform: Boolean,
        classGranularity: Boolean,
        limit: Int?,
    ): Answer {
        val changed = scoped.change.classPrefixes
        val head = Answer(
            task = common.task, pluginVersion = common.pluginVersion, runCommand = common.runCommand,
            base = common.base, mapCommit = common.mapCommit, mode = common.mode,
            fullRun = answer.fullRun, fullRunKind = answer.fullRunKind, refusalKind = answer.refusalKind, reason = answer.reason,
            inputs = common.inputs, changedClasses = changed.size, unmappablePathsSample = scoped.change.unmappablePaths.sorted(),
            known = answer.known,
        )
        if (answer.fullRun) return head
        val tags = io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan.tags(classpath + testOutputs, isAgent)
        return Answer(
            task = head.task, pluginVersion = head.pluginVersion, runCommand = head.runCommand,
            base = head.base, mapCommit = head.mapCommit, mode = head.mode,
            fullRun = false, inputs = head.inputs, changedClasses = head.changedClasses,
            unmappablePathsSample = head.unmappablePathsSample, known = head.known,
            tests = answer.tests,
            alsoRuns = AlsoRuns(
                notInMapClasses = io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan.testClasses(testOutputs) - answer.knownClasses,
                // A known test class whose source changed may hold a test the map never saw.
                changedTestClasses = answer.knownClasses.filter { known -> changed.any { known == it || known.startsWith("$it$") } },
                alwaysRunPatterns = alwaysRun,
                tags = tags.found,
                tagScanIncomplete = tags.incomplete,
            ),
            openBecause = listOfNotNull(
                "the task does not run on the JUnit Platform, so its runner decides whole classes when the tests run"
                    .takeUnless { platform },
                "selection is rounded up to whole classes when the tests run".takeIf { classGranularity },
            ),
            limit = limit,
        )
    }

    /** The console's line for [answer]. */
    fun summary(answer: Answer): String =
        if (answer.fullRun || !answer.selectable) "every test runs: ${answer.reason}"
        else "would run ${answer.tests.size} of ${answer.known} known tests" +
            (if (answer.incompleteReasons.isEmpty()) "" else ", and more when the tests run")

    fun writeProject(outputDir: File, sanitizedProject: String, project: String, projects: List<String>, answers: List<Pair<String, String>>) {
        outputDir.mkdirs()
        val json = "{\n  \"version\": 1,\n  \"project\": ${Json.string(project)},\n" +
            "  \"projects\": ${Json.strings(projects)},\n  \"answers\": {" +
            answers.joinToString(",") { (task, file) -> " ${Json.string(task)}: ${Json.string(file)}" } + " }\n}\n"
        File(outputDir, "project-$sanitizedProject.json").writeText(json)
    }
}
