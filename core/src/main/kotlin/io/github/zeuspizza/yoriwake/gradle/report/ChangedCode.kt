package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.LineTable
import io.github.zeuspizza.yoriwake.gradle.capture.readCaptureStamp
import io.github.zeuspizza.yoriwake.gradle.change.SOURCE_SUFFIXES
import io.github.zeuspizza.yoriwake.gradle.change.SelectingStep
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.State
import io.github.zeuspizza.yoriwake.gradle.report.RecordedCode.ClassState
import io.github.zeuspizza.yoriwake.gradle.report.RecordedCode.Reason
import java.io.File

/**
 * Which changed production classes no recorded test executes, for a query's answer. [RecordedCode] says
 * what the map knows of a class and [QueryHtml.changed] what it does to the run, as for the
 * changed-coverage report and the query's page. Added here is what the report asks of a line: whether
 * the tests that ran the class changed, and whether its code is copied elsewhere.
 */
internal object ChangedCode {

    /** One changed class of a task's answer, the classes nested in it included. */
    class Entry(
        val className: String,
        /** The changed files behind it. */
        val sources: List<String>,
        val state: State,
        /** Why [state] is [State.UNJUDGED], or null. */
        val reason: Reason? = null,
        /** How many recorded tests of the task executed it, as of the map's commit. */
        val executingTests: Int = 0,
        val runEffect: QueryHtml.State,
        /** On a full run the check that made this class a reason for it, else the run's own kind; null otherwise. */
        val runEffectReason: String? = null,
    ) {
        fun toJson(): String = "{ \"class\": ${Json.string(className)}, \"sources\": ${Json.strings(sources)}, " +
            "\"state\": ${Json.string(state.token)}, \"reason\": ${Json.string(reason?.token)}, \"executingTests\": $executingTests, " +
            "\"runEffect\": ${Json.string(runEffect.token)}, \"runEffectReason\": ${Json.string(runEffectReason)} }"
    }

    /**
     * Judges each changed production class of a task by its map in [mapDir], from the change set [step]
     * made. Null when that failed, or when the task's own settings keep a class source out of its change:
     * a reader then knows that not every class was judged, and the answer stands without it.
     *
     * [changedSince] tells the paths changed since a commit. [runsEverything]: the run runs every test for
     * a reason [decision] does not know.
     */
    fun judge(
        task: String, mapDir: File, facts: ClasspathView, step: SelectingStep.Worked, decision: Selector.Decision, answer: QueryAnswer,
        modules: List<ChangedCoverage.Module>, changedSince: (String) -> List<String>?, runsEverything: Boolean = false,
    ): List<Entry>? = runCatching {
        val change = step.scoped.change
        val leftOut = step.scoped.ignore.ignored.map { it.path } +
            if (step.scoped.notReadByTests == 0) emptyList() else step.scoped.counted - change.prefixesByPath.keys - change.unmappablePaths.toSet()
        if (leftOut.any { path -> SOURCE_SUFFIXES.any(path::endsWith) }) return null
        val artifacts = TaskArtifacts(facts.classpathFiles(), facts.buildDirs.values, facts.testOutputFiles())
        val production = change.classPrefixes - step.established.testClasses - step.established.testClassRefusals.keys
        val compiled = production.filterNot { nestedInAnother(it, production) }.sorted().mapNotNull { name ->
            // With no class to be read anywhere, nothing is known of any: the check fails the whole judgement.
            val found = checkNotNull(artifacts.classesFor(name)) { "no compiled class could be read" }
            // None is left where the class is gone or holds no code, as an interface.
            found.filter { (each, bytes) -> isOf(each, name) && LineTable.analyze(bytes, each) != null }.ifEmpty { null }?.let { name to it }
        }
        if (compiled.isEmpty()) return emptyList()
        val places = ChangedCoverage.Places(modules)
        // As the report asks it: of any test of the build, since the map and not since the base.
        val changedTests = readCaptureStamp(mapDir)?.let(changedSince)?.filter(places::isTest)
        val code = RecordedCode.read(task, mapDir, atHead = { false }, testsChangedSince = { changedTests?.isNotEmpty() ?: true })
        val changedTestClasses = changedTests.orEmpty().flatMapTo(HashSet()) { path -> change.prefixesByPath[path] ?: setOfNotNull(places.className(facts.rootDir, path)) }
        val constants = CoverageDecoder.readConstants(mapDir)
        val effects = QueryHtml.changed(step.scoped, step.established, step.widening, decision, answer).associateBy { it.name }
        compiled.map { (name, classes) ->
            val (state, reason) = stateOf(code, classes, changedTestClasses, constants)
            val judgedAs = change.movedFrom(name)
            Entry(
                name, change.prefixesByPath.filterValues { name in it }.keys.sorted(), state, reason,
                testsOf(code, classes).size,
                if (runsEverything) QueryHtml.State.RUNS_EVERYTHING else effects[judgedAs]?.state ?: QueryHtml.State.NOT_COVERED,
                // The selector's own check of a class the map has no coverage for.
                if (answer.fullRun && !runsEverything) decision.uncovered()[judgedAs]?.token() ?: answer.refusalKind ?: answer.fullRunKind else null,
            )
        }
    }.getOrNull()

    /** Whether [each] is the class [name], Kotlin's class for its file, or nested in one: another class's nested one may end in the same name. */
    private fun isOf(each: String, name: String) = Selector.isChanged(each, setOf(name))

    private fun nestedInAnother(name: String, names: Set<String>) =
        generateSequence(name.substringBeforeLast('$', "")) { it.substringBeforeLast('$', "") }.takeWhile(String::isNotEmpty).any(names::contains)

    private fun testsOf(code: RecordedCode, classes: List<Pair<String, ByteArray>>) = classes.flatMap { code.testsOf(it.first) }.distinct()

    /**
     * What the map says of [classes], one source class with those nested in it. [changedTests] are the test
     * classes the change edits or deletes, [constants] the digests of each class's constants at the recording.
     */
    fun stateOf(
        code: RecordedCode, classes: List<Pair<String, ByteArray>>, changedTests: Set<String>, constants: Map<String, String> = emptyMap(),
    ): Pair<State, Reason?> {
        val said = classes.map { code.stateOf(it.first) }
        if (ClassState.Executed in said) {
            val tests = testsOf(code, classes)
            val moved = tests.isNotEmpty() && tests.all { id -> QueryAnswer.classOf(id)?.let { Selector.isChanged(it, changedTests) } == true }
            return if (moved) State.UNJUDGED to Reason.TESTS_CHANGED else State.EXECUTED to null
        }
        val unknown = said.filterIsInstance<ClassState.Unknown>().minOfOrNull { it.reason }
        return when {
            unknown != null -> State.UNJUDGED to unknown
            said.all { it == ClassState.Absent } -> State.UNJUDGED to Reason.NEW_SINCE_RECORDING
            // Copied to where it is used, as a Kotlin inline function is: a test may use the new value without the class.
            classes.any { (name, bytes) -> Recordability.constantDigest(bytes) != constants[name] } -> State.UNJUDGED to Reason.INLINED
            ChangedCoverage.inlineOf(classes).isNotEmpty() -> State.UNJUDGED to Reason.INLINED
            else -> State.CLASS_NOT_EXECUTED to null
        }
    }

    /**
     * The build's modules, so far as the source sets [facts] reports tell a test source from production
     * code. Which tasks run another module's source set is not known here, so that goes by its name.
     */
    fun modules(facts: ClasspathView): List<ChangedCoverage.Module> {
        val outputs = facts.testOutputFiles()
        val reported = facts.sourceSets()
        return facts.moduleDirs.map { (dir, path) ->
            val (testing, production) = reported[dir].orEmpty().partition { set -> set.outputDirs.any { it in outputs } || ChangedCoverage.looksLikeTests(set.name) }
            ChangedCoverage.Module(
                path, dir, facts.buildDirs[path].orEmpty(), production.flatMap { it.sourceDirs }, testing.flatMap { it.sourceDirs },
                byLayout = dir !in reported, threshold = null,
            )
        }
    }

    /** The changed classes no recorded test of the build executes, and what else a reader needs to act on it. */
    class Uncovered(
        val classes: List<Entry>,
        /** The commits the maps that say so were recorded at. */
        val commits: List<String>,
        /** What the change was compared with, for the report that names the lines. */
        val bases: List<String>,
        /** How many other changed classes no task executed and the maps cannot tell of, by why. */
        val untold: Map<String, Int>,
    )

    /**
     * What [answers], every one a build gave, say together: a class is uncovered where one says that no
     * test of its task executed it and no other speaks against it. Null for none. An answer that judged
     * nothing may hide a test that runs any of them. An answer without a class has it not on its
     * classpath, where its map is of the same commit. With a map of another commit it was made from another
     * change, and may know the class without saying so. The MCP server's jar holds the same rule, and both
     * are tested with the same cases.
     */
    fun uncovered(answers: List<QueryReport.Answer>): Uncovered? {
        if (answers.any { it.changedCode == null }) return null
        val byClass = answers.flatMap { answer -> answer.changedCode.orEmpty().map { it.className to (answer to it) } }.groupBy({ it.first }, { it.second })
        val named = byClass.filter { (name, said) ->
            val (negative, others) = said.partition { it.second.state == State.CLASS_NOT_EXECUTED }
            val commits = negative.map { it.first.mapCommit }.distinct()
            negative.isNotEmpty() && others.all { it.second.reason == Reason.NEW_SINCE_RECORDING } &&
                answers.all { answer -> answer.changedCode.orEmpty().any { it.className == name } || holdsNoTest(answer) || commits == listOf(answer.mapCommit) }
        }
        if (named.isEmpty()) return null
        // By name, so that the lines are in one order.
        val negatives = named.toSortedMap().values.map { said -> said.filter { it.second.state == State.CLASS_NOT_EXECUTED } }
        val untold = (byClass - named.keys).values.map { said -> said.map { it.second } }
            .filter { said -> said.none { it.state == State.EXECUTED } }
            .map { said -> said.mapNotNull { it.reason }.minOrNull()?.token ?: OTHER_MAPS }
        return Uncovered(
            negatives.map { it.first().second },
            negatives.flatten().mapNotNull { it.first.mapCommit }.distinct().sorted(),
            negatives.flatten().mapNotNull { it.first.base }.distinct().sorted(),
            untold.groupingBy { it }.eachCount().toSortedMap(),
        )
    }

    /** Why a class is not named that nothing but the age of another task's map speaks for. */
    private const val OTHER_MAPS = "maps of other commits"

    /** Whether the answer is of a task without a test: it has no map, and judged nothing for that alone. */
    private fun holdsNoTest(answer: QueryReport.Answer) = answer.mapCommit == null && answer.changedCode?.isEmpty() == true
}
