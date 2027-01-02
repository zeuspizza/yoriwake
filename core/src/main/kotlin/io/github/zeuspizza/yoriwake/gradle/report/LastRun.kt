package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.agent.select.PathGlob
import io.github.zeuspizza.yoriwake.agent.select.Rule
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.DecisionParts
import io.github.zeuspizza.yoriwake.gradle.capture.JUnitXmlFailures
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSources
import io.github.zeuspizza.yoriwake.gradle.change.UncompiledSources
import io.github.zeuspizza.yoriwake.gradle.wiring.develocityRefusalMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.ranMarker
import java.io.File
import java.io.Writer
import java.util.EnumSet
import java.util.function.UnaryOperator

/**
 * `raw/last-run.json`: which tests of the last executed run failed, what each has to do with the
 * change, how it ended when the map was recorded, and whether a failure may be missing. Read from the
 * map as the run found it, so it is written before the decode changes anything. A report: nothing
 * reads it to decide what runs.
 */
internal object LastRun {

    /** What the decode knows of the run beside the files. */
    class Run(
        val taskPath: String,
        /** [RECORD], [SELECT], [OBSERVE] or [COMPLEMENT]. */
        val kind: String,
        /** HEAD as the run started, or now when that was not read. */
        val commit: String?,
        /** Whether the build tool counts the test task or execution as failed. */
        val taskFailed: Boolean,
        /**
         * What the build tool said, or could not say, of the run that failing tests do not explain, such
         * as a test process that never started; null when it is nothing.
         */
        val unaccounted: String?,
        /** What the build does with a failure. */
        val policy: Outcomes.Policy,
        /** The host's own report, which knows failures a journal lost. */
        val junitXml: File?,
        /** The filter the loaded-class union is read under, as the test JVMs read it. */
        val unionFilter: String?,
        /** Whether the build selects in optimistic mode. */
        val optimistic: Boolean = false,
        /** What narrowed this one run beside the build's own definition of the task; null when nothing did. */
        val filter: String? = null,
        /** Whether another build ran the task meanwhile. */
        val beside: Boolean = false,
        /** Whether `narrowPlainRunners` is on. */
        val narrowsPlainRunners: Boolean = false,
        /** Whether the build itself knows that nothing was left out of a run asked to. */
        val leftNothingOut: Boolean = false,
        /** The changed sources it ran without, as nothing had compiled them; see [UncompiledSources]. */
        val uncompiled: List<String> = emptyList(),
    )

    const val RECORD = "record"
    const val SELECT = "select"
    const val OBSERVE = "observe"
    const val COMPLEMENT = "complement"

    /** What [write] read of the run, and what it says of it; [whole] when no failure can be missing. */
    class Written(val run: Run, val outcomes: Outcomes, val status: RunStatus, val whole: Boolean, val decided: Decided)

    /** What the test JVMs' decision record says of the run. */
    class Decided(
        val notes: Map<String, String>,
        /** Every test left out, with the verdict that did; null when the record does not hold the whole task. */
        val leftOut: Map<String, Verdict>?,
    )

    /** What a failing test has to do with the change; the first that holds. */
    enum class Link(val token: String) {
        NOT_IN_MAP("not-in-map"),
        NO_CHANGE_SET("no-change-set"),
        COVERAGE("coverage"),
        CLASS("class"),
        DECLARES("declares"),
        SHARED_JVM("shared-jvm"),
        NONE("none"),
        UNKNOWN("unknown"),
    }

    /**
     * Why what a failing test has to do with the change could not be judged whole; the first that
     * holds. Told beside whatever link was found: the classes a test ran say nothing of a change
     * that no list holds. The changed files no test can be linked to are listed instead, for the run.
     */
    enum class Unjudged(val token: String) {
        NO_MAP("no-map"),
        NOT_IN_MAP("not-in-map"),
        MAP_UNREADABLE("map-unreadable"),
        NO_CHANGE_SET("no-change-set"),
        NO_CLASS_IN_ID("no-class-in-id"),
        RULES_NOT_COMPUTED("rules-not-computed"),
        CHANGE_INCOMPLETE("change-incomplete"),
        CLASS_NOT_NAMED("class-not-named"),
        CHANGED_CLASS_NOT_RECORDED("changed-class-not-recorded"),
        CHANGE_SET_EMPTY("change-set-empty"),
        DECLARATIONS_NOT_READ("declarations-not-read"),
    }

    /** The tests ran on the classes of an earlier version of a changed source, which [Outcomes.Incomplete.detail] names. */
    const val SOURCE_NOT_COMPILED = "source-not-compiled"

    private const val REPORTED_CLASS_MISSING = "reported-class-missing"
    private const val DEVELOCITY = "develocity"

    /** Where the decode leaves the file, cleared as the next run starts. */
    fun fileIn(mapDir: File) = File(CoverageDecoder.recordsDir(mapDir), AgentContract.LAST_RUN_FILE)

    /**
     * Writes the file for the run [mapDir] holds the journals and the decision record of, and answers
     * what it read of them.
     */
    fun write(mapDir: File, run: Run): Written {
        val file = fileIn(mapDir)
        file.parentFile.mkdirs()
        // Written as it is made: many failures over a large change are more than a build's heap holds.
        val recordsDir = CoverageDecoder.recordsDir(mapDir)
        val since = ranMarker(recordsDir).lastModified()
        val outcomes = Outcomes.read(recordsDir, since, ChangeSetFile.process, run.policy, run.taskFailed, run.unaccounted)
        val record = Record.of(mapDir)
        val incomplete = outcomes.incomplete + unseen(mapDir, run, outcomes, since)
        val status = statusOf(mapDir, run, outcomes, record, incomplete)
        writeAtomically(file) { json(mapDir, run, outcomes, record, incomplete, status, it) }
        return Written(run, outcomes, status, incomplete.isEmpty(), Decided(record.notes, wholeOf(mapDir, outcomes, record)?.filterValues { !it.included() }))
    }

    private fun statusOf(mapDir: File, run: Run, outcomes: Outcomes, record: Record, incomplete: List<Outcomes.Incomplete>): RunStatus {
        val framework = Audit.TaskFacts.read(mapDir).framework
        // Off the Platform a test JVM leaves out plain JUnit 4 classes alone, and only when asked to.
        val leftNothingOut = run.leftNothingOut || outcomes.jvms.isEmpty() && framework in HEARD &&
            !(framework == Audit.TaskFacts.JUNIT4 && run.narrowsPlainRunners)
        val plainLeftOut = record.notes[AgentContract.PLAIN_LEFT_OUT_NOTE]?.toIntOrNull()
        val whole = wholeOf(mapDir, outcomes, record) != null
        val notRun = record.decided?.takeIf { whole && plainLeftOut == null }?.let { verdicts ->
            val left = verdicts.values.mapNotNull(RunStatus.Reason::of).groupingBy { it }.eachCount()
            // A test the build's or the run's own filter drops is judged before that filter is asked.
            val filtered = run.unionFilter != null || run.filter != null
            RunStatus.NotRun(left, if (filtered) null else verdicts.count { (id, verdict) -> verdict.included() && id !in outcomes.started })
        }
        return RunStatus.ofRun(
            RunStatus.Run(
                run.kind, run.optimistic, run.filter, leftNothingOut, run.taskFailed, run.beside, outcomes.counts.executed, outcomes.counts.aborted,
                failures = outcomes.failures.count { !it.passedOnRetry }, incomplete.map { it.kind },
            ),
            RunStatus.Noted(
                record.notes[AgentContract.OUTCOME_NOTE].takeIf { whole }, record.notes[AgentContract.MODE_NOTE], notRun, plainLeftOut.takeIf { whole },
            ),
        )
    }

    /** What became of each test, or null when the record lacks one, or a test JVM that ran tests. */
    private fun wholeOf(mapDir: File, outcomes: Outcomes, record: Record): Map<String, Verdict>? {
        val ran = if (AgentContract.PLAIN_LEFT_OUT_NOTE in record.notes) outcomes.jvms + outcomes.plainJvms else outcomes.jvms
        val whole = record.decided != null && ran.all(DecisionParts.jvmsIn(mapDir)::contains)
        return record.decided.takeIf { whole }
    }

    private fun json(
        mapDir: File, run: Run, outcomes: Outcomes, record: Record, incomplete: List<Outcomes.Incomplete>, status: RunStatus, out: Writer,
    ) {
        val change = Change.of(mapDir, run.unionFilter)
        val judged = judge(mapDir, run, outcomes, change, record)
        out.apply {
            append("{\n")
            field("version", "1")
            field("task", Json.string(run.taskPath))
            field("kind", Json.string(run.kind))
            field("status", status.toJson())
            field("commit", Json.string(run.commit))
            field("mapCommit", Json.string(textOf(mapDir, AgentContract.CAPTURE_COMMIT_FILE)))
            field("mapDigest", Json.string(textOf(mapDir, AgentContract.MAP_DIGEST_FILE)))
            field("run", obj(RUN_NOTES.map { (name, note) -> name to Json.string(record.notes[note]) }))
            field("map", (!MapReader.noMap(mapDir)).toString())
            field("changeSet", (change != null).toString())
            field("complete", incomplete.isEmpty().toString())
            field("incomplete", list(incomplete.map { obj(listOf("kind" to Json.string(it.kind), "detail" to Json.string(it.detail))) }))
            field("counts", outcomes.counts.run {
                obj(listOf("executed" to executed, "passed" to passed, "failed" to failed, "aborted" to aborted, "passedOnRetry" to passedOnRetry))
            })
            field("alsoChangedUnlinked", Json.strings(change?.sources?.unlinked.orEmpty()))
            append("  \"failures\": [")
            var first = true
            for (failure in judged) {
                append(if (first) "\n    " else ",\n    ").append(failure)
                first = false
            }
            append(if (first) "]" else "\n  ]").append("\n}\n")
        }
    }

    private fun Writer.field(name: String, value: String) = append("  \"$name\": $value,\n")

    private fun obj(fields: List<Pair<String, Any>>) = fields.joinToString(", ", "{ ", " }") { (name, value) -> "\"$name\": $value" }

    private fun list(items: List<String>) =
        if (items.isEmpty()) "[]" else items.joinToString(",\n", "[\n", "\n  ]") { "    $it" }

    private fun textOf(mapDir: File, name: String): String? =
        runCatching { File(mapDir, name).takeIf(File::isFile)?.readText()?.trim()?.ifEmpty { null } }.getOrNull()

    /** The notes of the decision record that say how the run went, under their names in the file. */
    private val RUN_NOTES = listOf(
        "outcome" to AgentContract.OUTCOME_NOTE,
        "fullRunKind" to AgentContract.FULL_RUN_KIND_NOTE,
        "refusalKind" to AgentContract.REFUSAL_KIND_NOTE,
        "declines" to AgentContract.DECLINES_NOTE,
        "mode" to AgentContract.MODE_NOTE,
    )

    /** What may hide a failure from the journals, beside what they say themselves. */
    private fun unseen(mapDir: File, run: Run, outcomes: Outcomes, since: Long): List<Outcomes.Incomplete> = buildList {
        val develocity = develocityRefusalMarker(CoverageDecoder.recordsDir(mapDir)).isFile
        val framework = Audit.TaskFacts.read(mapDir).framework
        run.uncompiled.mapTo(this) { Outcomes.Incomplete(SOURCE_NOT_COMPILED, it) }
        if (develocity) add(Outcomes.Incomplete(DEVELOCITY, null))
        if (!develocity && framework != null && framework != Audit.TaskFacts.PLATFORM) {
            val reportedRuns = JUnitXmlFailures.anyRan(run.junitXml, since)
            // JUnit 3's own provider, an agent a test JVM could not hook, or a JVM that ended before its first test.
            val said = run.policy.everyJvmRuns || framework !in HEARD
            val unheard = !outcomes.anyRun && (outcomes.anyJournal && said || reportedRuns == true)
            // What the host reports by itself, as a class it could not load, only its report shows. One it did
            // not write for a test JVM that died is told already.
            val unreported = outcomes.anyRun && reportedRuns == null &&
                (outcomes.counts.executed > 0 || outcomes.failures.isNotEmpty() || run.taskFailed) &&
                outcomes.incomplete.none { it.kind == Outcomes.JVM_DID_NOT_FINISH }
            if (unheard || unreported) {
                add(Outcomes.Incomplete(Outcomes.RUNNER_NOT_JOURNALED, framework))
            }
        }
        val named = outcomes.failures.map { Outcomes.classesOf(it.id) }
        // Where an id names no class, as Cucumber's, the report's names are not classes either.
        if (named.none { it.isEmpty() }) {
            val journaled = named.flatten().toSet()
            val reported = runCatching { JUnitXmlFailures.counts(run.junitXml, since) }.getOrDefault(emptyMap())
            // The host reports what a plain runner throws by itself, which no notification tells of.
            val missing = reported.filter { (type, count) ->
                type !in journaled || outcomes.plainFailures != null && count > (outcomes.plainFailures[type] ?: 0)
            }.keys
            // A report may name a class by its display name, which a test wrote.
            missing.sorted().forEach { add(Outcomes.Incomplete(REPORTED_CLASS_MISSING, it.takeIf(CLASS_NAME::matches))) }
        }
    }

    /** The runners off the Platform that a test JVM listens to. */
    private val HEARD = setOf(Audit.TaskFacts.JUNIT4, Audit.TaskFacts.TESTNG)

    val CLASS_NAME = Regex("""[\p{L}_$][\p{L}\p{N}_$]*(\.[\p{L}_$][\p{L}\p{N}_$]*)*""")

    /** The run's own change set, or null when it computed none, or one for another map than [mapDir] holds. */
    private class Change(
        val properties: UnaryOperator<String>, val sources: ChangeSources.Read,
        /** Whether it holds the changed paths, though none. */
        val namesPaths: Boolean,
    ) {
        /** Whether something that may link a test is in none of its lists. */
        val listsEmptied = properties.apply(AgentContract.CHANGE_LISTS_EMPTIED_PROPERTY).toBoolean()

        companion object {
            fun of(mapDir: File, unionFilter: String?): Change? {
                val file = ChangeSetFile.of(mapDir).takeIf(File::isFile) ?: return null
                val read = runCatching { FilterRule.changeSetProperties(file) }.getOrNull() ?: return null
                if (read.getProperty(AgentContract.CHANGE_SET_MAP_PROPERTY) != FilterRule.mapIdentity(mapDir)) return null
                val properties = UnaryOperator<String> { name ->
                    if (name == AgentContract.UNION_FILTER_PROPERTY) unionFilter else read.getProperty(name)
                }
                return Change(properties, ChangeSources.read(FilterRule.escapedList(properties, AgentContract.CHANGE_SOURCES_PROPERTY)),
                    namesPaths = read.getProperty(AgentContract.CHANGED_PATHS_PROPERTY) != null)
            }
        }
    }

    /** What the run's decision record says: its notes, and each test's rules, which hold what only the test JVM sees. */
    private class Record(
        val notes: Map<String, String>, val rulesById: Map<String, Set<String>>,
        /** What became of each test, one that runs under any of its verdicts as run; null when the record does not hold the whole task. */
        val decided: Map<String, Verdict>?,
    ) {
        /** The classes a test of which declares a dependency on a changed file. */
        val declaring: Set<String> by lazy {
            rulesById.filterValues { AgentContract.RULE_DECLARES_CHANGED_PATH in it }.keys.mapNotNullTo(HashSet(), Outcomes::classPrefixOf)
        }

        private val rulesByClass by lazy { rulesById.entries.groupBy { Outcomes.classPrefixOf(it.key) } }

        /**
         * Whether the test JVM held what the tests of a class declare, by a tag or in the build, against
         * the change. It does so for each test it writes a rule line for, but not on a run that was
         * refused, nor for a test that always runs, which it settles first, nor for those of a class
         * template that lists none, whose own line stands for them.
         */
        fun readsDeclarationsOf(classPrefix: String): Boolean {
            if (AgentContract.REFUSAL_KIND_NOTE in notes) return false
            val lines = rulesByClass[classPrefix] ?: return false
            return lines.none { (id, rules) -> Rule.ALWAYS_RUN.token() in rules || TEMPLATE_ALONE.containsMatchIn(id) }
        }

        companion object {
            private val VERDICTS = Verdict.entries.associateBy { it.reasonToken() }

            /** An id whose last segment is a class template, so no test of it. */
            private val TEMPLATE_ALONE = Regex("""\[(fq-)?(nested-)?class-template:[^]]*]$""")

            fun of(mapDir: File): Record {
                val notes = HashMap<String, String>()
                val rules = HashMap<String, Set<String>>()
                val decided = HashMap<String, Verdict>()
                var judged = true
                val read = runCatching {
                    File(mapDir, AgentContract.DECISIONS_FILE).takeIf(File::isFile)?.forEachLine { line ->
                        if (line.startsWith(AgentContract.NOTE_PREFIX)) {
                            val fields = Tsv.split(line.removePrefix(AgentContract.NOTE_PREFIX))
                            fields.getOrNull(1)?.let { notes.putIfAbsent(fields[0], it) }
                        } else if (line.startsWith(AgentContract.RULES_LINE_PREFIX)) {
                            val fields = Tsv.split(line.removePrefix(AgentContract.RULES_LINE_PREFIX))
                            fields.getOrNull(1)?.let { rules[fields[0]] = it.split(',').toSet() }
                        } else if (line.isNotBlank() && !line.startsWith("#")) {
                            val fields = Tsv.split(line)
                            // A test judged again once its class or a dependent runs has a row for each verdict.
                            val verdict = VERDICTS[fields.getOrNull(2)]
                            if (verdict == null) judged = false
                            else decided.merge(fields[0], verdict) { one, other -> if (one.included()) one else other }
                        }
                    }
                }
                // Only what the build merged from every test JVM's names how many there were.
                val whole = read.isSuccess && judged && AgentContract.JVMS_NOTE in notes && AgentContract.PARTIAL_NOTE !in notes
                return Record(notes, rules, decided.takeIf { whole })
            }
        }
    }

    /**
     * What the build declares per test, held against the change for a plain runner: its test JVM does so
     * only for the classes `narrowPlainRunners` judges.
     */
    private class Declared(
        /** The classes a test of which declares a dependency on a changed file. */
        val classes: Set<String?>,
        /** Whether that is all of them: no entry on a changed file names, or may name, a suite, which no id shows. */
        val whole: Boolean,
    ) {
        fun judges(classPrefix: String) = whole || classPrefix in classes

        companion object {
            private const val JUNIT4_ENGINE = "[engine:${AgentContract.RUNNER_JUNIT4}]"

            /** Null where nothing says what the build declares, or the run was refused. */
            fun of(outcomes: Outcomes, change: Change?, record: Record, known: Known?): Declared? {
                if (outcomes.declared == null || change == null || AgentContract.REFUSAL_KIND_NOTE in record.notes) return null
                val entries = runCatching { DependsOn.Declared.from(outcomes.declared) }.getOrNull() ?: return null
                if (entries.isEmpty) return Declared(emptySet(), whole = true)
                if (!change.namesPaths) return null
                val paths = FilterRule.escapedList(change.properties, AgentContract.CHANGED_PATHS_PROPERTY)
                val classes = (outcomes.tests + known?.tests.orEmpty()).filter { id ->
                    val name = id.substringAfter("/[class:").replaceFirst("]/[method:", ".").removeSuffix("]")
                    // A run of a parameterized method too, which a pattern names without its parameters.
                    val method = if (id.startsWith(JUNIT4_ENGINE)) name.substringBefore('[') else name
                    entries.selects(paths, name, name.replace('$', '.'), method, method.replace('$', '.'))
                }.mapTo(HashSet(), Outcomes::classPrefixOf)
                val suites = outcomes.tests.any { it.startsWith(JUNIT4_ENGINE) }
                val whole = entries.outcomes().none { (glob, pattern, matched) ->
                    (matched == "0" || suites && '*' in pattern) && paths.any { PathGlob.matches(glob, it) }
                }
                return Declared(classes, whole)
            }
        }
    }

    private fun judge(mapDir: File, run: Run, outcomes: Outcomes, change: Change?, record: Record): Sequence<String> {
        val failures = outcomes.failures
        // A run in which nothing failed costs no read of the map.
        if (failures.isEmpty()) return emptySequence()
        val noMap = MapReader.noMap(mapDir)
        val known = if (noMap) null else runCatching {
            MapReader.read(mapDir, run.unionFilter).takeIf { it.isUsable }?.let(::Known)
        }.getOrNull()
        val rules = if (known == null || change == null) null else runCatching {
            // No refusal among them: a refused run's lists are judged as those of one that selects.
            Selector.rules(known.map, FilterRule.changeSetFrom(change.properties, null), true).takeIf { it.computed() }
        }.getOrNull()
        // The map does not say which test a changed class reached, so every test runs for it.
        val unlinked = rules != null && rules.forcingKinds().split(',').any(CANNOT_LINK::contains)
        // The selector runs everything then: no change cannot be told from one that was not seen.
        val emptyChange = rules != null && change?.sources?.unlinked.isNullOrEmpty() &&
            Selector.Decision.FullRunKind.EMPTY_CHANGE_SET.token() in rules.forcingKinds().split(',')
        val declared = Declared.of(outcomes, change, record, known)
        return failures.asSequence().map { failure ->
            val own = known?.standIns(failure.id)
            // Without one, such as a whole engine's, the id has the whole suite beneath it, which says
            // nothing of this failure.
            val classPrefix = Outcomes.classPrefixOf(failure.id)
            val named = classPrefix != null
            val changed = if (!named) emptySet() else own.orEmpty().flatMapTo(sortedSetOf<String>()) { rules?.classesFor(it).orEmpty() }
            val ofClass = classPrefix?.let { rules?.classesFor(it) }.orEmpty()
            val held = EnumSet.noneOf(Rule::class.java)
            if (named) own.orEmpty().forEach { held += rules?.rulesFor(it, null).orEmpty() }
            held += record.rulesById[failure.id].orEmpty().mapNotNull(BY_TOKEN::get)
            if (classPrefix in record.declaring || declared != null && classPrefix in declared.classes) held += Rule.DECLARES_CHANGED_PATH
            val unjudged = when {
                noMap -> Unjudged.NO_MAP
                own != null && own.isEmpty() -> Unjudged.NOT_IN_MAP
                known == null -> Unjudged.MAP_UNREADABLE
                change == null -> Unjudged.NO_CHANGE_SET
                !named -> Unjudged.NO_CLASS_IN_ID
                rules == null -> Unjudged.RULES_NOT_COMPUTED
                // Emptied lists, or a class that could not be named: a link may be there and not show.
                change.listsEmptied -> Unjudged.CHANGE_INCOMPLETE
                ofClass.isEmpty() && held.any { it in NAMES_CLASSES } -> Unjudged.CLASS_NOT_NAMED
                unlinked -> Unjudged.CHANGED_CLASS_NOT_RECORDED
                emptyChange -> Unjudged.CHANGE_SET_EMPTY
                !(declared?.judges(classPrefix) ?: record.readsDeclarationsOf(classPrefix)) -> Unjudged.DECLARATIONS_NOT_READ
                else -> null
            }
            val link = when {
                unjudged == Unjudged.NO_MAP || unjudged == Unjudged.NOT_IN_MAP -> Link.NOT_IN_MAP
                unjudged == Unjudged.NO_CHANGE_SET -> Link.NO_CHANGE_SET
                changed.isNotEmpty() -> Link.COVERAGE
                ofClass.isNotEmpty() -> Link.CLASS
                unjudged != null && unjudged !in WEAKER_THAN_A_RULE -> Link.UNKNOWN
                Rule.DECLARES_CHANGED_PATH in held -> Link.DECLARES
                held.any { it in SHARES_JVM } -> Link.SHARED_JVM
                unlinked -> Link.UNKNOWN
                else -> Link.NONE
            }
            fun classes(names: Collection<String>) = names.take(LISTED).joinToString(", ", "[", "]") {
                obj(listOf("name" to Json.string(it), "file" to Json.string(change?.sources?.fileOf(it))))
            }
            obj(
                listOf(
                    "id" to Json.string(failure.id),
                    "type" to Json.string(if (failure.test) "test" else "container"),
                    "outcome" to Json.string(if (failure.finished) Outcomes.FAILED else "DID_NOT_FINISH"),
                    "passedOnRetry" to failure.passedOnRetry,
                    "throwable" to Json.string(failure.throwable),
                    "inMap" to (if (noMap) "false" else own?.isNotEmpty() ?: "null"),
                    "outcomeAtCapture" to Json.string(own?.let { known?.outcomeOf(it, beneath = named) }),
                    "link" to Json.string(link.token),
                    "linkUnjudged" to Json.string(unjudged?.token),
                    "changedClasses" to classes(changed),
                    "changedClassCount" to changed.size,
                    "classChangedClasses" to classes(ofClass),
                    "classChangedClassCount" to ofClass.size,
                    "rules" to Json.strings(held.map { it.token() }),
                )
            )
        }
    }

    /** How many classes a list of one failure names; its count says how many there are. */
    private const val LISTED = 50

    /** The full runs made because a changed class cannot be told to reach a test, or not to. */
    private val CANNOT_LINK = listOf(
        Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED, Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED_BYTES,
        Selector.Decision.FullRunKind.STARTUP_COVERAGE,
    ).mapTo(HashSet()) { it.token() }

    /** What leaves the rules that did match to give the link. */
    private val WEAKER_THAN_A_RULE = EnumSet.of(Unjudged.CHANGED_CLASS_NOT_RECORDED, Unjudged.CHANGE_SET_EMPTY, Unjudged.DECLARATIONS_NOT_READ)

    /** The rules that match a changed class, whose names then say which. */
    private val NAMES_CLASSES = EnumSet.of(Rule.REACHES_CHANGE, Rule.OWN_CLASS_CHANGED, Rule.CHANGED_BYTES, Rule.CLASS_SETUP)

    private val SHARES_JVM = Rule.entries.filterTo(EnumSet.noneOf(Rule::class.java)) { it.name.startsWith("SHARES_JVM") }

    private val BY_TOKEN = Rule.entries.associateBy { it.token() }

    /** The tests of the map as the run found it. */
    private class Known(val map: MapReader.Result) {
        private val outcomes = HashMap<String, String>()
        /** Every id above a recorded one, as the rules match a subtree. */
        private val parents = HashSet<String>()

        init {
            for (entry in map.entries()) {
                val id = entry.testId()
                if (id == AgentContract.UNATTRIBUTED_RECORD_ID || id.startsWith(AgentContract.CLASS_SCOPED_RECORD_PREFIX)) continue
                outcomes.merge(id, entry.outcome(), ::better)
                var slash = id.indexOf('/')
                while (slash >= 0) {
                    parents += id.substring(0, slash)
                    slash = id.indexOf('/', slash + 1)
                }
            }
        }

        val tests: Set<String> get() = outcomes.keys

        private fun holds(id: String) = id in outcomes || id in parents

        /**
         * The ids of the map that speak for [id]: itself, a failed container included; for a new
         * invocation the template or factory above it; for one inside a class template's invocation, the
         * same test in the invocations recorded. Empty for a test the map does not know, which its class
         * never stands in for.
         */
        fun standIns(id: String): List<String> {
            for (candidate in listOfNotNull(id, templateAbove(id))) {
                if (holds(candidate)) return listOf(candidate)
                val others = inOtherInvocations(candidate)
                if (others.isNotEmpty()) return others
            }
            return emptyList()
        }

        private fun inOtherInvocations(id: String): List<String> {
            if (CLASS_INVOCATION !in id) return emptyList()
            return byTemplate[withoutInvocations(id)].orEmpty().sorted()
        }

        /** The ids inside a class template's invocations, by what they are without the invocation. */
        private val byTemplate: Map<String, List<String>> by lazy {
            (outcomes.keys + parents).filter { CLASS_INVOCATION in it }.groupBy(::withoutInvocations)
        }

        /**
         * How [ids] ended at the capture: the best where they stand for several tests, so one that
         * failed then does not explain a set-up that breaks now. Null when the map does not know, and
         * for an id only tests [beneath] could answer for, unless they may.
         */
        fun outcomeOf(ids: List<String>, beneath: Boolean): String? = ids.flatMap { id ->
            outcomes[id]?.let(::listOf) ?: if (beneath) outcomes.filterKeys { it.startsWith("$id/") }.values.toList() else emptyList()
        }.reduceOrNull(::better)?.takeIf { it != AgentContract.OUTCOME_UNKNOWN && it != AgentContract.OUTCOME_NOT_A_TEST }

        private fun better(a: String, b: String): String = if (rank(a) <= rank(b)) a else b

        private fun rank(outcome: String) = BEST.indexOf(outcome).let { if (it < 0) BEST.size else it }

        private companion object {
            val BEST = listOf(AgentContract.OUTCOME_SUCCESSFUL, AgentContract.OUTCOME_FLAKY, Outcomes.FAILED)

            const val CLASS_INVOCATION = "[class-template-invocation:"
        }
    }

    private val TEMPLATES = setOf("test-template", "test-factory")
    private val INVOCATION = Regex("""\[class-template-invocation:#\d+]""")

    /** The parameterized, repeated or dynamic test [id] is an invocation of; null for any other. */
    fun templateAbove(id: String): String? {
        var at = id
        while (true) {
            val slash = at.lastIndexOf("/[").takeIf { it > 0 } ?: return null
            at = at.substring(0, slash)
            val type = at.substring(at.lastIndexOf("/[") + 2).substringBefore(':')
            // A Spock feature holds its iterations; Cucumber's of that name holds scenarios of their own.
            if (type in TEMPLATES || type == "feature" && "[spec:" in at) return at
        }
    }

    /** [id] whatever invocation of a class template it is in. */
    fun withoutInvocations(id: String): String = INVOCATION.replace(id, "")
}
