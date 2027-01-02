package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.bytecode.PartlyRecorded
import io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan
import java.io.File

/**
 * `query.json`: which tests a selecting run of this change would run, and why, for a coding agent or
 * a script. One file per test task (Gradle) or test execution (Maven). Never narrower than the run:
 * a full run carries no `tests` field at all, and whatever only the run itself can add is named in
 * `alsoRuns` with `complete: false`.
 */
internal object QueryReport {

    const val FILE = "query.json"

    /** Each of these reasons stands for a list of classes in [AlsoRuns]. */
    const val NOT_IN_MAP = "test output classes the map has never seen run as not in the map"
    const val CHANGED_TESTS = "changed test classes may hold tests the map has never seen"
    const val PARTLY_RECORDED = "known test classes declare tests the map does not hold, which run if the task runs them"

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
        /** The `dependsOn` entries scoped to tests, `glob{pattern,...}`: the run adds what they name. */
        val scopedDependsOn: List<String> = emptyList(),
        /** Map-known test classes that declare a test the map does not hold ([PartlyRecorded]): it runs as not in the map. */
        val partlyRecordedClasses: List<String> = emptyList(),
    )

    /**
     * A setting the query decides besides the build's own: the build's settings with these flags on,
     * and each setting of [closing] at the value that closes its gap. Named by its flags in [FLAGS]
     * order, joined by `+`, or [DEFAULT] for none.
     */
    class Variant(
        val name: String,
        val optimistic: Boolean,
        val narrowDependencies: Boolean,
        val narrowLineOnlyChanges: Boolean,
        val narrowPlainRunners: Boolean,
        val testWrittenPathsUnread: Boolean,
        val looseSourcesUnread: Boolean,
        /** The closing settings ([SettingsCatalog.Replay.CLOSING]) this variant sets, by name. */
        val closing: Set<String> = emptySet(),
    ) {
        /** Whether the variant's `pathIgnore` is not the build's own. */
        val setsPathIgnore: Boolean get() = closing.isNotEmpty() || testWrittenPathsUnread || looseSourcesUnread

        /** [base] with each setting of [closing] at its closing value, and `testWrittenPathsUnread` and `looseSourcesUnread` on when this variant sets them. */
        fun values(base: SettingValues): SettingValues = if (!setsPathIgnore) base else object : SettingValues {
            @Suppress("UNCHECKED_CAST")
            override fun <T> get(entry: SettingsCatalog.Entry<T>): T =
                if (entry.name in closing) entry.closes!!.value
                else if (testWrittenPathsUnread && entry.name == SettingsCatalog.testWrittenPathsUnread.name) true as T
                else if (looseSourcesUnread && entry.name == SettingsCatalog.looseSourcesUnread.name) true as T
                else base[entry]
        }

        companion object {
            const val DEFAULT = "default"

            /**
             * Every flag a variant may set, in the order a variant's name lists them: optimistic mode,
             * then each other setting the replay judges from the walk's maps, by name, then each
             * closing one, by name.
             */
            val FLAGS: List<String> = listOf(SettingsCatalog.OPTIMISTIC) +
                SettingsCatalog.ENTRIES.filter { it.replay == SettingsCatalog.Replay.SELECTION && it != SettingsCatalog.mode }
                    .map { it.replayName }.sorted() +
                SettingsCatalog.ENTRIES.filter { it.replay == SettingsCatalog.Replay.CLOSING }.map { it.replayName }.sorted()

            private val CLOSING: Set<String> =
                SettingsCatalog.ENTRIES.filter { it.replay == SettingsCatalog.Replay.CLOSING }.mapTo(mutableSetOf()) { it.replayName }

            /** `default,optimistic,narrowDependencies+narrowLineOnlyChanges`; refuses a flag it does not know. */
            fun parse(text: String): List<Variant> =
                text.split(',').map(String::trim).filter(String::isNotEmpty).map { one ->
                    val flags = if (one == DEFAULT) emptySet() else one.split('+').map(String::trim).toSet()
                    flags.firstOrNull { it !in FLAGS }?.let {
                        throw IllegalArgumentException("$it is not a setting a query decides; these are: ${FLAGS.joinToString()}")
                    }
                    Variant(
                        FLAGS.filter(flags::contains).joinToString("+").ifEmpty { DEFAULT },
                        optimistic = SettingsCatalog.OPTIMISTIC in flags,
                        narrowDependencies = SettingsCatalog.narrowDependencies.replayName in flags,
                        narrowLineOnlyChanges = SettingsCatalog.narrowLineOnlyChanges.replayName in flags,
                        narrowPlainRunners = SettingsCatalog.narrowPlainRunners.replayName in flags,
                        testWrittenPathsUnread = SettingsCatalog.testWrittenPathsUnread.replayName in flags,
                        looseSourcesUnread = SettingsCatalog.looseSourcesUnread.replayName in flags,
                        closing = flags.filterTo(mutableSetOf()) { it in CLOSING },
                    )
                }.distinctBy { it.name }
        }
    }

    /** A variant's decision: what [Answer] says of which tests run, without what only it carries. */
    class VariantAnswer(
        val fullRun: Boolean,
        val fullRunKind: String?,
        val reason: String?,
        val known: Int = 0,
        val tests: List<String> = emptyList(),
        val notInMapClasses: List<String> = emptyList(),
        val changedTestClasses: List<String> = emptyList(),
    ) {
        fun toJson(): String = buildString {
            append("{ \"fullRun\": $fullRun, \"fullRunKind\": ${Json.string(fullRunKind)}, \"reason\": ${Json.string(reason)}, ")
            append("\"known\": $known")
            // As in the answer itself: a full run has no list at all.
            if (!fullRun) {
                append(", \"selected\": ${tests.size}, \"tests\": ${Json.strings(tests)}, ")
                append("\"alsoRuns\": { \"notInMapClasses\": ${Json.strings(notInMapClasses)}, ")
                append("\"changedTestClasses\": ${Json.strings(changedTestClasses)} }")
            }
            append(" }")
        }

        companion object {
            /** Every test runs: [known] of them when the map was read, so a count of tests run counts them all. */
            fun everything(fullRunKind: String?, reason: String, known: Int = 0) = VariantAnswer(true, fullRunKind, reason, known)

            /**
             * As [decided] reads [answer], from the test classes [testClasses] the task's outputs hold.
             * With [wholeClasses] the tests listed are every one of [mapIds] in a class it keeps, as plain
             * JUnit 4 runs a class it keeps whole.
             */
            fun of(
                answer: io.github.zeuspizza.yoriwake.agent.select.QueryAnswer,
                scoped: io.github.zeuspizza.yoriwake.gradle.change.ScopedChange,
                testClasses: Collection<String>,
                wholeClasses: Boolean = false,
                mapIds: Collection<String> = emptyList(),
            ): VariantAnswer {
                if (answer.fullRun) return VariantAnswer(true, answer.fullRunKind, answer.reason, answer.known)
                val changed = scoped.change.classPrefixes
                // As the answer itself names them: a known test class whose source changed.
                val changedKnown = answer.knownClasses.filter { known -> changed.any { known == it || known.startsWith("$it$") } }
                return VariantAnswer(
                    fullRun = false, fullRunKind = null, reason = null, known = answer.known,
                    tests = if (!wholeClasses) answer.tests.map { it.id } else answer.tests.map { it.className }.toSet().let { kept ->
                        mapIds.filter { io.github.zeuspizza.yoriwake.agent.select.QueryAnswer.classOf(it) in kept }
                    },
                    notInMapClasses = (testClasses - answer.knownClasses).sorted(),
                    changedTestClasses = changedKnown,
                )
            }
        }
    }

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
        /** Each `--variants` setting's decision by its name; null when none was asked for. */
        val variants: Map<String, VariantAnswer>? = null,
        /** The module's own compiled main classes the change holds, which the listed tests are every recorded test of; null on a full run, or when it is not known where they are compiled. */
        val mutableClasses: List<String>? = null,
        /** Where [mutableClasses] were looked for. */
        val mainOutputs: List<String> = emptyList(),
        /** What breaks that promise: [SettingsCatalog.narrowings] in force. */
        val narrowings: List<String> = emptyList(),
        /** What the map says of each changed production class; null when that was not judged. */
        val changedCode: List<ChangedCode.Entry>? = null,
    ) {
        /** [tests] as far as [limit] lets them be listed. */
        val listedTests: List<QueryAnswer.Test> get() = if (limit == null) tests else tests.take(limit)

        val truncated get() = !fullRun && limit != null && tests.size > limit

        /** Why the selecting run may run more than this answer lists; empty means it lists all of it. */
        val incompleteReasons: List<String>
            get() = buildList {
                if (inputs.unresolved.isNotEmpty()) add("classes no project's sources hold: ${inputs.unresolved.joinToString()}")
                if (fullRun) return@buildList
                if (alsoRuns.notInMapClasses.isNotEmpty()) add(NOT_IN_MAP)
                if (alsoRuns.changedTestClasses.isNotEmpty()) add(CHANGED_TESTS)
                if (alsoRuns.partlyRecordedClasses.isNotEmpty()) add(PARTLY_RECORDED)
                if (alsoRuns.alwaysRunPatterns.isNotEmpty()) add("always-run patterns are matched when the tests run")
                alsoRuns.tags.forEach { add("tests tagged $it are judged when the tests run") }
                alsoRuns.scopedDependsOn.forEach { add("tests the dependsOn entry $it names are judged when the tests run") }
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

        /** [filter] is what narrows the run beside the build's own definition of the task, or null. */
        fun toJson(filter: String? = null): String = buildString {
            val everything = fullRun || !selectable
            append("{\n")
            field("version", "1")
            field("pluginVersion", Json.string(pluginVersion))
            field("task", Json.string(task))
            field("status", RunStatus.ofQuery(this@Answer, filter).toJson())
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
                val listed = listedTests
                append(listed.joinToString(",") { test ->
                    "\n    { \"id\": ${Json.string(test.id)}, \"className\": ${Json.string(test.className)}, " +
                        "\"verdict\": ${Json.string(test.verdict.reasonToken())}, \"rules\": ${Json.string(test.rules)} }"
                })
                append(if (listed.isEmpty()) "],\n" else "\n  ],\n")
                field("truncated", truncated.toString())
            }
            // Absent on a full run, as the list of tests is.
            if (!everything) mutableClasses?.let {
                field("mutableClasses", Json.strings(it))
                field("mainOutputs", Json.strings(mainOutputs))
            }
            field("narrowings", Json.strings(narrowings))
            // Absent when nothing was judged: none found is another answer.
            changedCode?.let { judged ->
                append("  \"changedCode\": [")
                append(judged.joinToString(",") { "\n    " + it.toJson() })
                append(if (judged.isEmpty()) "],\n" else "\n  ],\n")
            }
            field("runCommand", Json.string(runCommand))
            append("  \"alsoRuns\": { \"notInMapClasses\": ${Json.strings(alsoRuns.notInMapClasses)}, ")
            append("\"changedTestClasses\": ${Json.strings(alsoRuns.changedTestClasses)}, ")
            append("\"partlyRecordedClasses\": ${Json.strings(alsoRuns.partlyRecordedClasses)}, ")
            append("\"alwaysRunPatterns\": ${Json.strings(alsoRuns.alwaysRunPatterns)}, ")
            append("\"tags\": ${Json.strings(alsoRuns.tags)}, \"tagScanIncomplete\": ${Json.string(alsoRuns.tagScanIncomplete)}, ")
            append("\"scopedDependsOn\": ${Json.strings(alsoRuns.scopedDependsOn)} },\n")
            variants?.let { decided ->
                append("  \"variants\": {")
                append(decided.entries.joinToString(",") { (name, variant) -> "\n    ${Json.string(name)}: ${variant.toJson()}" })
                append(if (decided.isEmpty()) "},\n" else "\n  },\n")
            }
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
    fun write(file: File, answer: Answer, filter: String? = null) {
        file.parentFile.mkdirs()
        val partial = File(file.parentFile, file.name + ".part")
        partial.writeText(answer.toJson(filter))
        java.nio.file.Files.move(partial.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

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
        scopedDependsOn: List<String> = emptyList(),
        /** Every id of the map. */
        mapIds: Collection<String> = emptyList(),
        /** Where the module's own main classes are compiled, or null when that is not known. */
        mainOutputs: Collection<File>? = null,
    ): Answer {
        val changed = scoped.change.classPrefixes
        val head = Answer(
            task = common.task, pluginVersion = common.pluginVersion, runCommand = common.runCommand,
            base = common.base, mapCommit = common.mapCommit, mode = common.mode,
            fullRun = answer.fullRun, fullRunKind = answer.fullRunKind, refusalKind = answer.refusalKind, reason = answer.reason,
            inputs = common.inputs, changedClasses = changed.size, unmappablePathsSample = scoped.change.unmappablePaths.sorted(),
            known = answer.known, variants = common.variants, narrowings = common.narrowings, changedCode = common.changedCode,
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
                partlyRecordedClasses = PartlyRecorded.classes(answer.knownClasses, mapIds, testOutputs + classpath),
                alwaysRunPatterns = alwaysRun,
                tags = tags.found,
                tagScanIncomplete = tags.incomplete,
                scopedDependsOn = scopedDependsOn,
            ),
            openBecause = openBecause(platform, classGranularity, answer.tests),
            limit = limit,
            variants = common.variants,
            mutableClasses = mainOutputs?.let { ownChangedClasses(it, changed) },
            mainOutputs = mainOutputs.orEmpty().map { it.absolutePath },
            narrowings = common.narrowings,
            changedCode = common.changedCode,
        )
    }

    /** The classes compiled into [mainOutputs] that came from a source [changed] names, as the selector matches a covered class. */
    fun ownChangedClasses(mainOutputs: Collection<File>, changed: Collection<String>): List<String> =
        QueryScan.classes(mainOutputs).filter { Selector.isChanged(it, changed) }

    /** Why the run may run tests beside [tests], the listed ones, that no other field of the answer tells. */
    fun openBecause(platform: Boolean, classGranularity: Boolean, tests: List<QueryAnswer.Test>): List<String> = listOfNotNull(
        "the task does not run on the JUnit Platform, so its runner decides whole classes when the tests run"
            .takeUnless { platform },
        "selection is rounded up to whole classes when the tests run".takeIf { classGranularity },
        // A map holds no test's dependencies: TestNG's own discovery tells them.
        "the TestNG tests a listed one depends on (dependsOnMethods, dependsOnGroups) run too"
            .takeIf { platform && tests.any { "[engine:testng]/" in it.id } },
    )

    /** The console's line for [answer]. */
    fun summary(answer: Answer): String =
        if (answer.fullRun || !answer.selectable) "every test runs: ${answer.reason}"
        else "would run ${answer.tests.size} of ${answer.known} known tests" +
            (if (answer.incompleteReasons.isEmpty()) "" else ", and more when the tests run")

    /** What a project knows of the build that no test task's answer says, for the jar's done check; lists of names. */
    class Beside(
        /** The directories whose untracked files are no change, from the build's root. */
        val buildOutput: Collection<String> = emptyList(),
        /** The test tasks whose failures do not fail the build, of projects without the plugin too. */
        val failuresIgnored: Collection<String> = emptyList(),
        /** The test tasks that start no JVM tests, which yoriwake has no part in. */
        val otherTestTasks: Collection<String> = emptyList(),
        /** The JVM test tasks no project answers for, each with what a run's answer of it is called. */
        val unwatched: List<Pair<String, String>> = emptyList(),
        val includedBuilds: Collection<String> = emptyList(),
        /** The modules of the reactor this build was told to leave out. */
        val leftOut: Collection<String> = emptyList(),
        /** The modules only a Maven profile that is off adds to the reactor. */
        val profileModules: Collection<String> = emptyList(),
        /** The test executions `mvn verify` does not come to. */
        val unreached: Collection<String> = emptyList(),
        /** The test tasks Develocity runs or chooses the tests of, or may. */
        val chosenElsewhere: Collection<String> = emptyList(),
        /** Where each project of the build is. */
        val directories: Collection<File> = emptyList(),
        /** Where git runs, and what [buildOutput] is below. */
        val root: File? = null,
    )

    /**
     * The project file the MCP server reads to name what produced no answer: this project, every
     * project of the build, and each test task it answers for with its answer's file name, even none.
     * A project that does not apply the plugin writes none, and so is named unanswered.
     */
    fun writeProject(outputDir: File, sanitizedProject: String, project: String, projects: List<String>, answers: List<Pair<String, String>>, beside: Beside) {
        outputDir.mkdirs()
        val json = "{\n  \"version\": 1,\n  \"project\": ${Json.string(project)},\n" +
            "  \"projects\": ${Json.strings(projects)},\n  \"answers\": {" +
            answers.joinToString(",") { (task, file) -> " ${Json.string(task)}: ${Json.string(file)}" } + " },\n  \"unwatched\": {" +
            beside.unwatched.joinToString(",") { (task, file) -> " ${Json.string(task)}: ${Json.string(file)}" } + " }" +
            listOf(
                "buildOutput" to beside.buildOutput, "failuresIgnored" to beside.failuresIgnored, "otherTestTasks" to beside.otherTestTasks,
                "includedBuilds" to beside.includedBuilds, "leftOut" to beside.leftOut, "profileModules" to beside.profileModules, "unreached" to beside.unreached, "chosenElsewhere" to beside.chosenElsewhere,
                "directories" to beside.directories.map { it.absolutePath },
            ).joinToString("") { (name, names) -> ",\n  \"$name\": ${Json.strings(names.sorted())}" } +
            ",\n  \"root\": ${Json.string(beside.root?.absolutePath)}\n}\n"
        File(outputDir, "project-$sanitizedProject.json").writeText(json)
    }
}
