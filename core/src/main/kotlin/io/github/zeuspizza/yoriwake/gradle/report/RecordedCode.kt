package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.LineTable
import io.github.zeuspizza.yoriwake.gradle.capture.readCaptureStamp
import java.io.File

/**
 * What one test task's map says of a class: whether any test it recorded executes it, and whether it
 * can tell. The one definition of "code no recorded test executes". Every reason that takes the
 * claim back comes first, so the claim is what is left, never the default.
 */
internal class RecordedCode(
    val task: String,
    /** The commit the map was recorded at, null when it has none. */
    val commit: String?,
    /** Whether the map was recorded at the checked-out commit and no source changed since. */
    val atHead: Boolean,
    /** Why the map answers nothing, or null. */
    val problem: Reason?,
    /** Each class a record names, with the tests that executed it. Code run beside the tests names none. */
    private val tests: Map<String, List<String>>,
    private val table: LineTable.Table?,
    /** Whether a test source changed since the map was recorded. */
    testsChanged: Boolean,
    /** Whether the report was told to judge by this task, so a filter of the build's is no doubt. */
    chosen: Boolean = false,
    /** Whether the build leaves some of the task's test classes out by their files, which no map says. */
    filtered: Boolean = false,
) {

    /** Why a line or a class has no answer. [token] is public, in the report's JSON. */
    enum class Reason(val token: String, val text: String) {
        NO_MAP("no-map", "a test task has no recorded map"),
        MAP_AGE_UNKNOWN("map-age-unknown", "a map does not say which commit it was recorded at"),
        NO_LINE_TABLE("no-line-table", "a map holds no line coverage; the next recording writes it"),
        TESTS_CHANGED("tests-changed", "a test source changed since the recording, so a test may run them now"),
        RECORDS_WITHOUT_COVERAGE("records-without-coverage", "some recorded tests ran code the map cannot name"),
        UNOBSERVED_JVM("unobserved-jvm", "some tests run code in a JVM of their own, which is not recorded"),
        OUTSIDE_SCOPE("outside-scope", "the recording did not watch the class"),
        TESTS_FILTERED("tests-filtered", "a test task runs under a filter of the build, so tests it leaves out may run elsewhere; name the test tasks to judge by"),
        INTEGRATION_TESTS("integration-tests", "integration tests commonly drive an application in another process; name the test tasks to judge by"),
        CLASS_LOADED("class-loaded", "a test loaded the class, and nothing shows whether it ran any of it"),
        MAY_HAVE_THROWN("may-have-thrown", "not seen to run, but a call there may have thrown, which leaves no mark"),
        CLASS_NOT_MATCHED("class-not-matched", "the compiled class is not the one the tests ran"),
        METHOD_ENTERED("method-entered", "a recorded test ran the method, but the method changed since"),
        GENERATED_METHOD("generated-method", "a lambda or another generated method, whose name moves with the code"),
        INLINED("inlined", "a Kotlin inline function, whose code runs where it is called"),
        NEW_SINCE_RECORDING("new-since-recording", "the class or method is newer than the recording"),
    }

    sealed interface ClassState {
        /** Some recorded test, or code beside the tests, ran some of it. */
        object Executed : ClassState

        /** No recorded test runs any of it. */
        object NotExecuted : ClassState

        /** The task's classpath did not hold it when the map was recorded. */
        object Absent : ClassState

        data class Unknown(val reason: Reason) : ClassState
    }

    /** What takes back every claim that no recorded test ran something. */
    val withheld: Reason? = when {
        table == null -> null
        table.withoutCoverage > 0 -> Reason.RECORDS_WITHOUT_COVERAGE
        table.unobservedJvm != null -> Reason.UNOBSERVED_JVM
        testsChanged && !atHead -> Reason.TESTS_CHANGED
        chosen -> null
        filtered || table.partial == LineTable.FILTERED -> Reason.TESTS_FILTERED
        table.partial != null -> Reason.INTEGRATION_TESTS
        else -> null
    }

    /** The recorded tests that executed [className], by id. */
    fun testsOf(className: String): List<String> = tests[className].orEmpty()

    fun rowsOf(className: String): List<LineTable.Row> = table?.rows?.get(className).orEmpty()

    fun stateOf(className: String): ClassState {
        problem?.let { return ClassState.Unknown(it) }
        val rows = rowsOf(className)
        return when {
            rows.any { it is LineTable.Executed } -> ClassState.Executed
            className in tests || LineTable.Unread in rows -> ClassState.Unknown(Reason.CLASS_NOT_MATCHED)
            rows.isEmpty() -> ClassState.Absent
            LineTable.Outside in rows -> ClassState.Unknown(Reason.OUTSIDE_SCOPE)
            LineTable.Loaded in rows -> ClassState.Unknown(withheld ?: Reason.CLASS_LOADED)
            else -> withheld?.let { ClassState.Unknown(it) } ?: ClassState.NotExecuted
        }
    }

    companion object {

        /**
         * Reads [task]'s map in [mapDir]. [atHead] and [testsChangedSince] are asked with the commit it
         * was recorded at.
         */
        fun read(
            task: String, mapDir: File, atHead: (String) -> Boolean, testsChangedSince: (String) -> Boolean,
            chosen: Boolean = false, filtered: Boolean = false,
        ): RecordedCode {
            fun without(reason: Reason, commit: String? = null) = RecordedCode(task, commit, false, reason, emptyMap(), null, false)
            val coverage = File(mapDir, AgentContract.COVERAGE_FILE)
            if (!SettingsTable.currentSchema(mapDir) || !coverage.isFile) return without(Reason.NO_MAP)
            val commit = readCaptureStamp(mapDir) ?: return without(Reason.MAP_AGE_UNKNOWN)
            val tests = HashMap<String, MutableList<String>>()
            coverage.forEachLine { line ->
                // outcome, nanoseconds, classes, id
                val parts = Tsv.split(line)
                if (parts.size < 4) return@forEachLine
                val id = parts[3]
                val isTest = id != AgentContract.UNATTRIBUTED_RECORD_ID && !id.startsWith(AgentContract.CLASS_SCOPED_RECORD_PREFIX)
                parts[2].split(',').filter(String::isNotEmpty).forEach { name ->
                    tests.getOrPut(name) { mutableListOf() }.let { if (isTest) it += id }
                }
            }
            val table = CoverageDecoder.readLineTable(mapDir)
            val current = atHead(commit)
            return RecordedCode(
                task, commit, current, if (table == null) Reason.NO_LINE_TABLE else null,
                tests.mapValues { (_, ids) -> ids.distinct().sorted() }, table, !current && testsChangedSince(commit), chosen, filtered,
            )
        }
    }
}
