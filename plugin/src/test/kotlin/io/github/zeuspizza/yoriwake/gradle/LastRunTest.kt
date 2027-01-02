package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSources
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.Json
import io.github.zeuspizza.yoriwake.gradle.report.LastRun
import io.github.zeuspizza.yoriwake.gradle.report.LeftOutTests
import io.github.zeuspizza.yoriwake.gradle.report.Outcomes
import io.github.zeuspizza.yoriwake.gradle.report.RunStatus
import io.github.zeuspizza.yoriwake.gradle.wiring.TaskFailures
import io.github.zeuspizza.yoriwake.gradle.wiring.develocityRefusalMarker
import org.gradle.tooling.Failure
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.StringWriter
import java.util.Properties
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `raw/last-run.json`, from the journals, the map and the change set a run leaves. */
class LastRunTest {

    @TempDir
    lateinit var mapDir: File

    private val raw get() = File(mapDir, AgentContract.RAW_DIR)
    private val alphaTest = "[engine:junit-jupiter]/[class:dev.AlphaTest]"
    private val betaTest = "[engine:junit-jupiter]/[class:dev.BetaTest]"

    /** The run's marker, older than anything the run writes. */
    @BeforeEach
    fun started() {
        raw.mkdirs()
        File(mapDir, "ran.marker").apply { writeText("ran"); setLastModified(STARTED) }
        Audit.TaskFacts.write(mapDir, Audit.TaskFacts.PLATFORM, null)
    }

    private fun journal(name: String, at: Long, vararg events: List<String>, exit: Long? = at + 50, plan: Boolean = true, planEnd: Boolean = true, build: String = ChangeSetFile.process, suffix: String = "", runner: String? = null) {
        val lines = listOf(listOf("jvm", "$at", build)) + (if (plan) listOf(listOfNotNull("plan-start", runner)) else emptyList()) + events +
            (if (plan && planEnd) listOf(listOf("plan-end")) else emptyList()) + listOfNotNull(exit?.let { listOf("exit", "$it") })
        File(raw, "outcomes/$name.journal$suffix").apply { parentFile.mkdirs() }
            .writeText(lines.joinToString("") { Tsv.join(*it.toTypedArray()) + "\n" })
    }

    private var number = 0

    private fun open(id: String, type: String = "test") = listOf("start", "${++number}", type, id)

    private fun ran(id: String, status: String = "SUCCESSFUL", type: String = "test"): Array<List<String>> {
        val start = open(id, type)
        return listOfNotNull(
            start, listOf("failure", start[1], "org.opentest4j.AssertionFailedError").takeIf { status == "FAILED" }, listOf("end", start[1], status),
        ).toTypedArray()
    }

    private fun failed(id: String, type: String = "test") = ran(id, "FAILED", type)

    /** A map of [rows] (outcome, classes, id), each test alone in its window of one JVM but where [touched] says. */
    private fun map(vararg rows: Triple<String, String, String>, touched: Map<String, Int> = emptyMap()) {
        File(mapDir, AgentContract.COVERAGE_FILE).writeText(rows.joinToString("") { (outcome, classes, id) -> Tsv.join(outcome, "1", classes, id) + "\n" })
        File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        File(mapDir, AgentContract.CAPTURE_COMMIT_FILE).writeText("abc123\n")
        File(mapDir, AgentContract.MAP_DIGEST_FILE).writeText("sha256 feed\n")
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(rows.mapIndexed { at, row -> Tsv.join("1", "${at + 1}", row.third) + "\n" }.joinToString(""))
        val first = rows.flatMapIndexed { at, row -> row.second.split(',').map { it to at + 1 } }.groupBy({ it.first }, { it.second }).mapValues { it.value.min() }
        for (table in listOf(AgentContract.FIRST_TOUCH_FILE, AgentContract.NAMED_TOUCH_FILE)) {
            File(mapDir, table).writeText((first + touched).entries.joinToString("") { Tsv.join("1", "${it.value}", it.key) + "\n" })
        }
    }

    /** This run's change set: [changed] classes, and the [sources] behind them, `path` alone for one behind none. */
    private fun changeSet(changed: Collection<String>, vararg sources: Pair<String, String>, emptied: Boolean = false, more: Map<String, String> = emptyMap()) {
        val properties = Properties()
        properties[AgentContract.CHANGED_CLASSES_PROPERTY] = changed.joinToString(",")
        properties[AgentContract.CHANGE_SET_MAP_PROPERTY] = FilterRule.mapIdentity(mapDir)
        properties[AgentContract.CHANGE_SOURCES_PROPERTY] = sources.joinToString(",") { "${it.first}\t${it.second}" }
        if (emptied) properties[AgentContract.CHANGE_LISTS_EMPTIED_PROPERTY] = "true"
        properties.putAll(more)
        ChangeSetFile.of(mapDir).writeText(StringWriter().also { properties.store(it, null) }.toString() + AgentContract.CHANGE_SET_END + "\n")
    }

    private fun decisions(vararg lines: String) = File(mapDir, AgentContract.DECISIONS_FILE).writeText(lines.joinToString("") { "$it\n" })

    private fun report(name: String, testClass: String, failed: Boolean, at: Long = System.currentTimeMillis()) =
        File(mapDir, "xml/TEST-$name.xml").apply {
            parentFile.mkdirs()
            writeText("""<testsuite><testcase name="t" classname="$testClass">${if (failed) "<failure/>" else ""}</testcase></testsuite>""")
            setLastModified(at)
        }

    @Suppress("UNCHECKED_CAST")
    private fun written(taskFailed: Boolean = true, stops: Boolean = false, retries: Boolean = false, kind: String = "select",
        policy: Outcomes.Policy = Outcomes.Policy(if (stops) 1 else 0, stopEndsJvms = stops, retries = retries), unaccounted: String? = null,
    ): Map<String, Any?> {
        LastRun.write(mapDir, LastRun.Run(":test", kind, "head", taskFailed, unaccounted, policy, File(mapDir, "xml"), null))
        return Json.parse(LastRun.fileIn(mapDir).readText()) as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.failures() = get("failures") as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.incomplete() = (get("incomplete") as List<Map<String, Any?>>).map { it["kind"] }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.counts() = (get("counts") as Map<String, Double>).mapValues { it.value.toInt() }

    private fun file(name: String, file: String?) = mapOf("name" to name, "file" to file)

    @Test
    fun `only a whole run of named tests that passed is compared with the map`() {
        fun compared(filter: String? = "--tests [*AlphaTest]", taskFailed: Boolean = false, beside: Boolean = false, retries: Boolean = false): Boolean {
            val run = LastRun.Run(":test", "record", "head", taskFailed, null, Outcomes.Policy(retries = retries), File(mapDir, "xml"), null, filter = filter)
            return LeftOutTests.mayTell(LastRun.write(mapDir, run), beside)
        }
        val test = "$alphaTest/[method:doubles()]"
        journal("1-1", 1000)
        assertFalse(compared(), "a whole journal of no test")
        journal("1-1", 1000, *ran(test))
        assertEquals(listOf(true, true, true), listOf("--tests [*AlphaTest]", "-Dtest=AlphaTest", "-Dit.test=AlphaIT").map { compared(it) })
        assertEquals(
            listOf(false, false, false, false),
            listOf(null, RunStatus.DRY_RUN, "filter.includePatterns=[*AlphaTest] added after the build script ran", "<test>A</test>, which a profile or a property sets").map { compared(it) },
        )
        assertFalse(compared(taskFailed = true))
        assertFalse(compared(beside = true))
        journal("1-2", 1000, *ran(test), exit = null, planEnd = false)
        assertFalse(compared(), "a test JVM that did not finish")
        journal("1-2", 1000, *failed(betaTest + "/[method:b()]"))
        assertFalse(compared(), "a failure the build ignores")
        journal("1-3", 2000, *ran(betaTest + "/[method:b()]"))
        val retried = LastRun.write(mapDir, LastRun.Run(":test", "record", "head", false, null, Outcomes.Policy(retries = true), File(mapDir, "xml"), null))
        assertEquals(listOf(true, true), listOf(retried.whole, retried.outcomes.failures.single().passedOnRetry))
        assertFalse(compared(retries = true), "a failure a retry passed")
    }

    @Test
    fun `a failing test is linked by the changed class it ran, whose file is named`() {
        map(Triple("SUCCESSFUL", "dev.Alpha", "$alphaTest/[method:doubles()]"), Triple("SUCCESSFUL", "dev.Beta", "$betaTest/[method:b()]"))
        changeSet(listOf("dev.Alpha"), "src/main/java/dev/Alpha.java" to "dev.Alpha")
        decisions("#!outcome\tnarrowed", "#+$alphaTest/[method:doubles()]\treaches-change")
        journal("1-1", 1000, *failed("$alphaTest/[method:doubles()]"), *ran("$betaTest/[method:b()]"))

        val run = written()

        assertEquals(1.0, run["version"])
        assertEquals(listOf(":test", "select", "head", "abc123", "sha256 feed"), listOf("task", "kind", "commit", "mapCommit", "mapDigest").map(run::get))
        assertEquals(mapOf("outcome" to "narrowed", "fullRunKind" to null, "refusalKind" to null, "declines" to null, "mode" to null), run["run"])
        assertEquals(listOf(true, true, true), listOf("map", "changeSet", "complete").map(run::get), run.toString())
        assertEquals(mapOf("executed" to 2, "passed" to 1, "failed" to 1, "aborted" to 0, "passedOnRetry" to 0), run.counts())
        assertEquals(
            mapOf(
                "id" to "$alphaTest/[method:doubles()]", "type" to "test", "outcome" to "FAILED", "passedOnRetry" to false,
                "throwable" to "org.opentest4j.AssertionFailedError", "inMap" to true, "outcomeAtCapture" to "SUCCESSFUL", "link" to "coverage", "linkUnjudged" to null,
                "changedClasses" to listOf(file("dev.Alpha", "src/main/java/dev/Alpha.java")),
                "changedClassCount" to 1.0,
                "classChangedClasses" to listOf(file("dev.Alpha", "src/main/java/dev/Alpha.java")),
                "classChangedClassCount" to 1.0,
                "rules" to listOf("reaches-change", "shares-jvm-changed-class"),
            ),
            run.failures().single(),
        )
    }

    @Test
    fun `a container that failed is linked by the tests beneath it, and one old failure does not explain it`() {
        map(Triple("FAILED", "dev.Beta", "$alphaTest/[method:a()]"), Triple("SUCCESSFUL", "dev.Alpha", "$alphaTest/[method:b()]"))
        changeSet(listOf("dev.Alpha"), "A.java" to "dev.Alpha")
        journal("1-1", 1000, *failed(alphaTest, "container"))

        val failure = written().failures().single()

        assertEquals(listOf("container", true, "coverage", "SUCCESSFUL"), listOf("type", "inMap", "link", "outcomeAtCapture").map(failure::get))
    }

    @Test
    fun `a class only another test of the class ran links the class, one in a nested class included`() {
        map(
            Triple("SKIPPED", "dev.Beta", "$alphaTest/[method:a()]"),
            Triple("SUCCESSFUL", "dev.Alpha", "$alphaTest/[nested-class:In]/[method:b()]"),
        )
        changeSet(listOf("dev.Alpha"))
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"))

        val failure = written().failures().single()

        assertEquals(listOf("class", emptyList<Any>(), "SKIPPED"), listOf("link", "changedClasses", "outcomeAtCapture").map(failure::get))
        assertEquals(listOf(file("dev.Alpha", null)), failure["classChangedClasses"])
    }

    @Test
    fun `the first link that holds is given, and a refused run's emptied lists are no proof of none`() {
        val a = "$alphaTest/[method:a()]"
        val b = "$betaTest/[method:b()]"
        fun link(id: String, run: Map<String, Any?> = written()) = run.failures().single { it["id"] == id }["link"]
        journal("1-1", 1000, *failed(a), *failed(b), *failed("[engine:junit-jupiter]", "container"))
        map(Triple("SUCCESSFUL", "dev.Beta", a), Triple("SUCCESSFUL", "dev.Alpha", b), touched = mapOf("dev.Late" to 2))

        assertEquals("no-change-set", link(a))
        changeSet(listOf("dev.Late"), "app.yml" to "")
        val run = written()
        assertEquals(listOf("none", "shared-jvm", "unknown"), listOf(link(a, run), link(b, run), link("[engine:junit-jupiter]", run)))
        assertEquals(listOf("app.yml"), run["alsoChangedUnlinked"])
        val engine = run.failures().first()
        assertEquals(listOf(emptyList<Any>(), emptyList<Any>(), null), listOf("changedClasses", "classChangedClasses", "outcomeAtCapture").map(engine::get))

        decisions("#+$alphaTest/[method:other()]\tdeclares-changed-path")
        assertEquals("declares", link(a))
        changeSet(listOf("dev.Late"), emptied = true)
        assertEquals(listOf("unknown", "unknown"), listOf(link(a), link(b)))
    }

    @Test
    fun `a change set made for another map is none`() {
        map(Triple("SUCCESSFUL", "dev.Alpha", "$alphaTest/[method:a()]"))
        changeSet(listOf("dev.Alpha"), "app.yml" to "")
        File(mapDir, AgentContract.MAP_DIGEST_FILE).writeText("sha256 other\n")
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"))

        val run = written()

        assertEquals(listOf(false, emptyList<Any>()), listOf("changeSet", "alsoChangedUnlinked").map(run::get))
        assertEquals("no-change-set", run.failures().single()["link"])
    }

    @Test
    fun `a new invocation is judged by its template, and a new test never by its class`() {
        val template = "$alphaTest/[test-template:p(int)]"
        val inTemplate = "[engine:junit-jupiter]/[class-template:dev.CT]/[class-template-invocation:"
        map(
            Triple("SUCCESSFUL", "dev.Alpha", "$template/[test-template-invocation:#1]"),
            Triple("SUCCESSFUL", "dev.Alpha", "$inTemplate#1]/[method:a()]"),
        )
        changeSet(listOf("dev.Alpha"))
        val ids = listOf(
            "$template/[test-template-invocation:#3]", "$alphaTest/[method:added()]", "$inTemplate#2]/[method:a()]", "$inTemplate#2]/[method:added()]",
        )
        journal("1-1", 1000, *ids.flatMap { failed(it).toList() }.toTypedArray())

        val run = written()

        assertEquals(
            listOf(true to "coverage", false to "not-in-map", true to "coverage", false to "not-in-map"),
            ids.map { id -> run.failures().single { it["id"] == id }.let { it["inMap"] to it["link"] } },
        )
    }

    @Test
    fun `without a map every failure is one the map does not know, and with one that cannot be read it is unknown`() {
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"))
        val none = written()
        assertEquals(listOf(false, null, null), listOf("map", "mapCommit", "mapDigest").map(none::get))
        assertEquals(listOf(false, "not-in-map"), listOf("inMap", "link").map(none.failures().single()::get))

        map(Triple("SUCCESSFUL", "dev.Alpha", "$alphaTest/[method:a()]"))
        File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("999999\n")
        val unread = written()
        assertEquals(true, unread["map"])
        assertEquals(listOf(null, "unknown"), listOf("inMap", "link").map(unread.failures().single()::get))
    }

    @Test
    fun `the test that was running when its JVM died is listed, and the list may miss some`() {
        journal("1-1", 1000, open(alphaTest, "container"), *ran("$alphaTest/[method:a()]"), open("$alphaTest/[method:b()]"), exit = null, planEnd = false)

        val run = written()

        assertEquals(listOf("jvm-did-not-finish"), run.incomplete())
        assertEquals(false, run["complete"])
        val failure = run.failures().single()
        assertEquals(listOf("$alphaTest/[method:b()]", "DID_NOT_FINISH", null), listOf("id", "outcome", "throwable").map(failure::get))
        assertEquals(mapOf("executed" to 2, "passed" to 1, "failed" to 0, "aborted" to 0, "passedOnRetry" to 0), run.counts())
    }

    @Test
    fun `with no test running the innermost open container is listed`() {
        journal("1-1", 1000, open("[engine:junit-jupiter]", "container"), open(alphaTest, "container"), planEnd = false)

        assertEquals(listOf(alphaTest to "container"), written().failures().map { it["id"] to it["type"] })
    }

    @Test
    fun `a JVM handed no test is whole when it ended by itself, and not when it died looking for one`() {
        journal("1-1", 1000, plan = false)
        assertEquals(true, written(taskFailed = false)["complete"])

        journal("2-1", 1000, plan = false, exit = null)
        assertEquals(listOf("jvm-did-not-finish"), written(taskFailed = false).incomplete())
    }

    @Test
    fun `an earlier run's journal and a broken line are said, and the rest is read`() {
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"), listOf("what", "is this"))
        journal("0-1", 10, *failed("$betaTest/[method:old()]"))
        File(raw, "outcomes/0-1.journal").setLastModified(STARTED - 60_000)

        val run = written()

        assertEquals(listOf("journal-unreadable", "journal-unreadable"), run.incomplete())
        assertEquals(listOf("$alphaTest/[method:a()]"), run.failures().map { it["id"] })
    }

    @Test
    fun `a journal that could not be deleted before the run is an earlier run's, however late its JVM writes`() {
        journal("0-1", 10, *failed("$betaTest/[method:old()]"))
        journal("0-2", 10, *failed("$betaTest/[method:older()]"))
        Outcomes.noteLeft(raw)
        File(raw, "outcomes/0-2.journal").renameTo(File(raw, "outcomes/0-2.journal.lost"))
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"))

        val run = written()

        assertEquals(listOf("journal-unreadable", "journal-unreadable"), run.incomplete())
        assertEquals(listOf("$alphaTest/[method:a()]"), run.failures().map { it["id"] })
    }

    @Test
    fun `a class only the host's report names as failed is said, but not from an old report or beside an id without a class`() {
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"))
        report("alpha", "dev.AlphaTest\$In", failed = true)
        report("beta", "dev.BetaTest", failed = true, at = STARTED - 60_000)
        assertEquals(true, written()["complete"])

        report("beta", "dev.BetaTest", failed = true)
        assertEquals(listOf("reported-class-missing"), written().incomplete())

        journal("2-1", 1000, *failed("[engine:cucumber]/[feature:f]/[scenario:1]"))
        assertEquals(true, written()["complete"])
    }

    @Test
    fun `a task that failed with no failure listed is not complete`() {
        journal("1-1", 1000, *ran("$alphaTest/[method:a()]"))

        assertEquals(listOf("task-failed"), written().incomplete())
        assertEquals(true, written(taskFailed = false)["complete"])
    }

    @Test
    fun `what the build tool reports beside failing tests leaves the list incomplete, whether or not the task failed`() {
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"))
        for (taskFailed in listOf(true, false)) {
            assertEquals(true, written(taskFailed)["complete"])
            assertEquals(listOf("task-failed"), written(taskFailed, unaccounted = "a test process").incomplete())
        }

        // Said once where the journals show it too.
        journal("2-1", 1000, open("$betaTest/[method:b()]"), exit = null, planEnd = false)
        assertEquals(listOf("jvm-did-not-finish"), written(unaccounted = "a test process").incomplete())
    }

    @Test
    fun `only failing tests, all the way down, are a failure of tests`() {
        // A proxy, as newer versions of the interface ask for more.
        fun failure(message: String?, vararg causes: Failure): Failure =
            java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Failure::class.java)) { _, method, _ ->
                when (method.name) { "getMessage" -> message; "getCauses" -> causes.toList(); else -> null }
            } as Failure
        val tests = failure("There were failing tests. See the report at: file:///x")
        val process = failure("Process 'Gradle Test Executor 3' finished with non-zero exit value 1")

        assertTrue(TaskFailures.isOfTests(failure("Execution failed for task ':test'.", tests)))
        assertFalse(TaskFailures.isOfTests(failure("Execution failed for task ':test'.", process)))
        assertFalse(TaskFailures.isOfTests(failure("Execution failed for task ':test'.", tests, process)))
        assertFalse(TaskFailures.isOfTests(failure(null)))
    }

    @Test
    fun `a test cut off by the build's own stop is not listed, one that stopped the run itself is`() {
        val cut = open("$betaTest/[method:slow()]")
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"))
        journal("2-1", 1000, cut, exit = null, planEnd = false)

        val stopped = written(stops = true)
        assertEquals(listOf("stopped-early"), stopped.incomplete())
        assertEquals(listOf("$alphaTest/[method:a()]"), stopped.failures().map { it["id"] })

        File(raw, "outcomes/1-1.journal").delete()
        val halted = written(stops = true)
        assertEquals(listOf("jvm-did-not-finish"), halted.incomplete())
        assertEquals(listOf("$betaTest/[method:slow()]"), halted.failures().map { it["id"] })
    }

    @Test
    fun `another runner and Develocity leave the list incomplete`() {
        journal("1-1", 1000, plan = false)
        Audit.TaskFacts.write(mapDir, "JUnit 3 or plain test classes", null)
        assertEquals(listOf("runner-not-journaled"), written(taskFailed = false).incomplete())

        develocityRefusalMarker(raw).writeText("on")
        assertEquals(listOf("develocity"), written(taskFailed = false).incomplete())
    }

    @Test
    fun `a plain runner is taken for heard only where its journals and the build's report say so`() {
        val ran = ran("[engine:junit4]/[class:dev.ATest]/[method:t]")
        val gradle = Outcomes.Policy(everyJvmRuns = true)
        fun incomplete(taskFailed: Boolean = false, policy: Outcomes.Policy = gradle) = written(taskFailed, policy = policy).incomplete()
        Audit.TaskFacts.write(mapDir, Audit.TaskFacts.JUNIT4, null)
        assertEquals(emptyList<Any?>(), incomplete(), "no test JVM")
        report("a", "dev.ATest", failed = false)
        assertEquals(listOf("runner-not-journaled"), incomplete(), "tests ran, and no test JVM left a journal")
        journal("1-1", 1000, plan = false)
        assertEquals(listOf("runner-not-journaled"), incomplete())

        journal("1-1", 1000, *ran, runner = "junit4")
        assertEquals(emptyList<Any?>(), incomplete())
        // A JVM that ended in order before its first test, beside one that ran.
        journal("2-1", 1000, plan = false)
        assertEquals(listOf("jvm-did-not-finish"), incomplete())
        assertEquals(emptyList<Any?>(), incomplete(policy = Outcomes.Policy()), "a fork of Surefire's that found no class left")
        journal("2-1", 1000, runner = "junit4")
        assertEquals(emptyList<Any?>(), incomplete())
        journal("2-1", 1000, listOf("unseen", "testng"), runner = "junit4")
        assertEquals(listOf("runner-not-journaled"), incomplete())

        // Without a report nothing shows what the host reported by itself.
        journal("2-1", 1000, runner = "junit4")
        File(mapDir, "xml").deleteRecursively()
        assertEquals(listOf("runner-not-journaled"), incomplete())
        journal("1-1", 1000, runner = "junit4")
        assertEquals(emptyList<Any?>(), incomplete(), "every class left out")
    }

    @Test
    fun `a failure the build reports beside a listed one of its class is said, off the Platform`() {
        val failing = "[engine:junit4]/[class:dev.ATest]/[method:a]"
        fun reports(vararg names: String) = File(mapDir, "xml/TEST-a.xml").apply { parentFile.mkdirs() }
            .writeText(names.joinToString("", "<testsuite>", "</testsuite>") { """<testcase name="$it" classname="dev.ATest"><failure/></testcase>""" })

        journal("1-1", 1000, *failed(failing), runner = "junit4")
        reports("a", "executionError")
        assertEquals(listOf("reported-class-missing"), written().incomplete())
        // One test's two errors, or its two rounds.
        reports("a", "a")
        assertEquals(emptyList<Any?>(), written().incomplete())
        // Two rounds, in both of which the runner threw as well.
        journal("1-1", 1000, *failed(failing), exit = 1100, runner = "junit4")
        journal("2-1", 1200, *failed(failing), runner = "junit4")
        reports("a", "executionError", "a", "executionError")
        assertEquals(listOf("reported-class-missing"), written().incomplete())
        // Passed in the second, where the report keeps the first beside it, and where it says so of one.
        journal("2-1", 1200, *ran(failing), runner = "junit4")
        File(mapDir, "xml/TEST-a.xml").writeText(
            """<testsuite><testcase name="a" classname="dev.ATest"><failure/></testcase><testcase name="a" classname="dev.ATest"/></testsuite>""",
        )
        assertEquals(emptyList<Any?>(), written(taskFailed = false, policy = every).incomplete())
        reports("executionError")
        assertEquals(listOf("reported-class-missing"), written(taskFailed = false, policy = every).incomplete())
        File(raw, "outcomes/2-1.journal").delete()

        journal("1-1", 1000, *failed(failing), *failed("[engine:junit4]/[class:dev.ATest]", "container"), runner = "junit4")
        reports("a", "classMethod")
        assertEquals(emptyList<Any?>(), written().incomplete())
    }

    @Test
    fun `a test JUnit 4 announced and refused, once the run was told to stop, did not fail`() {
        val refused = "$junit4/[method:b]"
        journal("1-1", 1000, *failed("$junit4/[method:a]"), open(refused), planEnd = false, runner = "junit4")
        val surefire = Outcomes.Policy(stopsAfter = 1)

        assertEquals(listOf("stopped-early"), written(policy = surefire).incomplete())
        assertEquals(mapOf<Any?, Any?>("$junit4/[method:a]" to false), marks(taskFailed = true, policy = surefire))
        assertEquals(1, written(policy = surefire).counts()["executed"])

        // Its JVM did not end in order: it was running.
        journal("1-1", 1000, *failed("$junit4/[method:a]"), open(refused), planEnd = false, exit = null, runner = "junit4")
        assertEquals(setOf<Any?>("$junit4/[method:a]", refused), marks(taskFailed = true, policy = surefire).keys)
    }

    @Test
    fun `what the build declares for a plain runner's tests is held against the change`() {
        val a = "[engine:junit4]/[class:dev.ATest]/[method:a]"
        val b = "[engine:junit4]/[class:dev.BTest]/[method:b]"
        // Another test's class changed, so nothing else links these two.
        map(Triple("SUCCESSFUL", "dev.Alpha", a), Triple("SUCCESSFUL", "dev.Gamma", "[engine:junit4]/[class:dev.CTest]/[method:c]"), Triple("SUCCESSFUL", "dev.Beta", b))
        changeSet(listOf("dev.Gamma"), more = mapOf(AgentContract.CHANGED_PATHS_PROPERTY to "db/one.sql"))
        fun said(vararg declared: Pair<String, List<String>>): Map<Any?, Pair<Any?, Any?>> {
            val lines = declared.joinToString(",") { DependsOn.Declared.encode(it.first, it.second) }
            journal("1-1", 1000, listOf("depends-on", lines), *failed(a), *failed(b), runner = "junit4")
            return written().failures().associate { it["id"] to (it["link"] to it["linkUnjudged"]) }
        }

        assertEquals(setOf<Any?>(null), said().values.map { it.second }.toSet(), "the build declares nothing")
        val one = said("db/*.sql" to listOf("dev.ATest"))
        assertEquals("declares" to null, one[a])
        assertEquals(null, one[b]?.second)
        assertFalse("declares" == one[b]?.first)
        // A file that did not change, and one that did for a name no test has, as a suite's.
        assertEquals(setOf<Any?>(null), said("other/*.sql" to listOf("dev.AllTests")).values.map { it.second }.toSet())
        assertEquals(setOf<Any?>("declarations-not-read"), said("db/*.sql" to listOf("dev.AllTests")).values.map { it.second }.toSet())

        // A wildcard may name a suite that runs the test it does not name; one it does name is judged.
        val wild = said("db/*.sql" to listOf("*.a"))
        assertEquals(listOf("declares" to null, "declarations-not-read"), listOf(wild[a], wild[b]?.second))
        // A pattern names a parameterized method, and its ids hold each run's name.
        journal("1-1", 1000, listOf("depends-on", DependsOn.Declared.encode("db/*.sql", listOf("dev.ATest.each"))), *failed("[engine:junit4]/[class:dev.ATest]/[method:each[0]]"), *failed(a), runner = "junit4")
        assertEquals("declares" to null, written().failures().single { it["id"] == a }.let { it["link"] to it["linkUnjudged"] })

        // Refused, or a test JVM that did not say.
        decisions("#!refusal-kind\tdeclared-path-changed")
        assertEquals(setOf<Any?>("declarations-not-read"), said().values.map { it.second }.toSet())
        File(mapDir, AgentContract.DECISIONS_FILE).delete()
        journal("1-1", 1000, *failed(a), runner = "junit4")
        assertEquals("declarations-not-read", written().failures().single()["linkUnjudged"])
    }

    private val every = Outcomes.Policy(retries = true, retriesAllBelow = Int.MAX_VALUE)
    private val junit4 = "[engine:junit4]/[class:dev.ATest]"
    private val testng = "[engine:testng]/[class:dev.NgTest]"

    private fun marks(taskFailed: Boolean = false, policy: Outcomes.Policy = every, unaccounted: String? = null) =
        written(taskFailed, policy = policy, unaccounted = unaccounted).failures().associate { it["id"] to it["passedOnRetry"] }

    @Test
    fun `a plain test passed on a retry only in a later JVM of a build that retries every failure`() {
        val id = "$junit4/[method:a]"
        val other = "$junit4/[method:b]"
        journal("1-1", 1000, *failed(id), *failed(other), exit = 1100, runner = "junit4")
        journal("2-1", 1200, *ran(id), *failed(other), runner = "junit4")
        assertEquals(mapOf<Any?, Any?>(id to true, other to false), marks(taskFailed = true))

        // Its class may also have run in a suite, in a JVM of its own and in the same round.
        assertEquals(setOf<Any?>(false), marks(taskFailed = true, policy = Outcomes.Policy(retries = true)).values.toSet())
        assertEquals(setOf<Any?>(false), marks(taskFailed = true, policy = Outcomes.Policy(retriesAllBelow = Int.MAX_VALUE)).values.toSet())
        assertEquals(setOf<Any?>(false), marks(taskFailed = true, policy = Outcomes.Policy(retries = true, retriesAllBelow = 3)).values.toSet(), "gave up at its count")
        assertEquals(setOf<Any?>(false), marks(taskFailed = true, unaccounted = "Gradle reports more").values.toSet())

        val stops = Outcomes.Policy(stopsAfter = 2, retries = true, retriesAllBelow = Int.MAX_VALUE)
        assertEquals(setOf<Any?>(false), marks(taskFailed = true, policy = stops).values.toSet(), "stopped before its retries")

        journal("2-1", 1050, *ran(id), *failed(other), runner = "junit4")
        assertEquals(setOf<Any?>(false), marks(taskFailed = true).values.toSet(), "beside it")
    }

    @Test
    fun `an invocation that failed is no retry of its sibling's, in one JVM or in the round after`() {
        val id = "$testng/[method:rows]"
        journal("1-1", 1000, *failed(id), *ran(id), exit = 1100, runner = "testng")
        for (policy in listOf(Outcomes.Policy(), every, every.let { Outcomes.Policy(retries = true, repeats = 3) })) {
            assertEquals(mapOf<Any?, Any?>(id to false), marks(taskFailed = true, policy = policy))
        }

        journal("2-1", 1200, *failed(id), *ran(id), runner = "testng")
        assertEquals(mapOf<Any?, Any?>(id to false), marks(taskFailed = true))
        journal("2-1", 1200, *ran(id), *ran(id), runner = "testng")
        assertEquals(mapOf<Any?, Any?>(id to true), marks())
        journal("2-1", 1200, *ran(id), *ran(id, "ABORTED"), runner = "testng")
        assertEquals(mapOf<Any?, Any?>(id to false), marks())
    }

    @Test
    fun `an attempt TestNG runs again is passed when the last one is, whatever the build retries`() {
        val id = "$testng/[method:flaky]"
        journal("1-1", 1000, *ran(id, "RETRIED"), *ran(id, "RETRIED"), *ran(id), exit = 1100, runner = "testng")
        val run = written(taskFailed = false, policy = Outcomes.Policy())
        assertEquals(listOf("FAILED" to true), run.failures().map { it["outcome"] to it["passedOnRetry"] })
        assertEquals(listOf(true, 1, 0), listOf(run["complete"], run.counts()["passed"], run.counts()["failed"]))

        journal("1-1", 1000, *ran(id, "RETRIED"), *failed(id), exit = 1100, runner = "testng")
        assertEquals(mapOf<Any?, Any?>(id to false), marks(taskFailed = true, policy = Outcomes.Policy()))
        // One row's retry is skipped, and another row passes.
        journal("1-1", 1000, *ran(id, "RETRIED"), *ran(id, "ABORTED"), *ran(id), exit = 1100, runner = "testng")
        assertEquals(mapOf<Any?, Any?>(id to false), marks(policy = Outcomes.Policy()))
        // Failed for good, and passed by the build's next round, there on TestNG's second attempt.
        journal("1-1", 1000, *ran(id, "RETRIED"), *failed(id), exit = 1100, runner = "testng")
        journal("2-1", 1200, *ran(id, "RETRIED"), *ran(id), runner = "testng")
        assertEquals(mapOf<Any?, Any?>(id to true), marks())
    }

    @Test
    fun `a class that failed as a whole passed on a retry when a test of it ran in the round after`() {
        journal("1-1", 1000, *failed(junit4, "container"), exit = 1100, runner = "junit4")
        journal("2-1", 1200, *ran("$junit4/[method:a]"), runner = "junit4")
        assertEquals(mapOf<Any?, Any?>(junit4 to true), marks())
        assertEquals(mapOf<Any?, Any?>(junit4 to false), marks(policy = Outcomes.Policy(retries = true)))

        journal("2-1", 1200, *ran("$junit4/[method:a]"), *failed(junit4, "container"), runner = "junit4")
        assertEquals(mapOf<Any?, Any?>(junit4 to false), marks(taskFailed = true))
        journal("2-1", 1200, *ran("[engine:junit4]/[class:dev.OtherTest]/[method:a]"), runner = "junit4")
        assertEquals(mapOf<Any?, Any?>(junit4 to false), marks())
    }

    @Test
    fun `Surefire's repeat of a method is told from another run of its class`() {
        val id = "$junit4/[method:a]"
        val sibling = ran("$junit4/[method:b]")
        val suite = ran("[engine:junit4]/[class:dev.InSuiteTest]/[method:a]")
        val twice = Outcomes.Policy(retries = true, repeats = 2)
        fun mark(vararg events: List<String>, taskFailed: Boolean = false): Any? {
            journal("1-1", 1000, *events, runner = "junit4")
            return marks(taskFailed, twice)[id]
        }

        assertEquals(true, mark(*failed(id), *sibling, *ran(id)))
        assertEquals(true, mark(*failed(id), *failed(id), *ran(id)))
        assertEquals(false, mark(*failed(id), *failed(id), *failed(id), *ran(id)), "no repeat was left for the pass")
        assertEquals(false, mark(*failed(id), *suite, *ran(id)), "another class started in between")
        assertEquals(false, mark(*failed(id), *ran(id), *failed(id), *ran(id)), "two rows of one name, one of which always fails")
        assertEquals(false, mark(*failed(id), *ran(id), *ran(id)))
        assertEquals(false, mark(*ran(id), *failed(id), *ran(id)))
        journal("1-1", 1000, *failed(id), *ran(id), runner = "junit4")
        assertEquals(false, marks(policy = Outcomes.Policy(stopsAfter = 1, retries = true, repeats = 2))[id], "stopped before its repeats")
    }

    @Test
    fun `a pass is a retry only where the build retries, in a JVM that started after the failing one ended`() {
        val id = "$alphaTest/[method:a()]"
        val other = "$betaTest/[method:b()]"
        journal("1-1", 1000, *failed(id), *failed(other), exit = 1100)
        journal("2-1", 1200, *ran(id), *failed(other))

        val run = written(retries = true)
        assertEquals(listOf(id to true, other to false), run.failures().map { it["id"] to it["passedOnRetry"] })
        assertEquals(mapOf("executed" to 2, "passed" to 1, "failed" to 1, "aborted" to 0, "passedOnRetry" to 1), run.counts())
        assertTrue(run["complete"] as Boolean)

        assertEquals(listOf(false, false), written(retries = false).failures().map { it["passedOnRetry"] })
        assertEquals(2, written(retries = false).counts()["failed"])

        // Beside it, or after one whose end nobody saw.
        journal("2-1", 1050, *ran(id), *failed(other))
        assertEquals(false, written(retries = true).failures().first()["passedOnRetry"])
        journal("1-1", 1000, *failed(id), *failed(other), exit = null)
        journal("2-1", 1200, *ran(id), *failed(other))
        assertEquals(false, written(retries = true).failures().first()["passedOnRetry"])
    }

    @Test
    fun `later in the same JVM is a retry too, an id without a class never is`() {
        val id = "$alphaTest/[method:a()]"
        journal(
            "1-1", 1000, *failed(id), *failed("[engine:x]", "container"), listOf("plan-end"), listOf("plan-start"),
            *ran(id), *ran("[engine:x]", type = "container"),
        )

        assertEquals(
            listOf(id to true, "[engine:x]" to false),
            written(retries = true).failures().map { it["id"] to it["passedOnRetry"] },
        )
    }

    @Test
    fun `where the build fails over a pass on retry, no failure is said to have passed`() {
        val id = "$alphaTest/[method:a()]"
        journal("1-1", 1000, *failed(id), *failed("$betaTest/[method:b()]"), exit = 1100)
        journal("2-1", 1200, *ran(id), *failed("$betaTest/[method:b()]"))
        val strict = Outcomes.Policy(retries = true, failsOnRetryPass = true)

        for (taskFailed in listOf(true, false)) {
            assertEquals(listOf(false, false), written(taskFailed, policy = strict).failures().map { it["passedOnRetry"] })
        }
    }

    @Test
    fun `a stop that leaves the JVMs running hides no test that ended one, and comes at its own count`() {
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"), open("$alphaTest/[method:b()]"), exit = null, planEnd = false)

        val first = written(policy = Outcomes.Policy(stopsAfter = 1))
        assertEquals(listOf("stopped-early", "jvm-did-not-finish"), first.incomplete())
        assertEquals(2, first.failures().size)
        assertEquals(listOf("jvm-did-not-finish"), written(policy = Outcomes.Policy(stopsAfter = 2)).incomplete())
    }

    @Test
    fun `a journal that was lost and one of another build are said, and no test is listed for either`() {
        journal("1-1", 1000, open("$alphaTest/[method:a()]"), exit = null, planEnd = false, suffix = ".lost")
        journal("2-1", 1000, *failed("$betaTest/[method:theirs()]"), build = "elsewhere-1")

        val run = written(taskFailed = false)

        assertEquals(listOf("journal-unreadable", "journal-unreadable"), run.incomplete())
        assertEquals(emptyList(), run.failures())
    }

    @Test
    fun `a JVM that ended in no order between two plans may have been handed more, if the task failed`() {
        journal("1-1", 1000, *ran("$alphaTest/[method:a()]"), exit = null)
        journal("2-1", 1000, *failed("$betaTest/[method:b()]"))

        assertEquals(listOf("jvm-did-not-finish"), written().incomplete())
        assertEquals(true, written(taskFailed = false)["complete"])
    }

    @Test
    fun `a changed class no test recorded leaves nothing known to be unlinked`() {
        map(Triple("SUCCESSFUL", "dev.Beta", "$betaTest/[method:b()]"))
        changeSet(listOf("dev.Unseen"), "src/Unseen.java" to "dev.Unseen")
        journal("1-1", 1000, *failed("$betaTest/[method:b()]"))

        assertEquals("unknown", written().failures().single()["link"])
    }

    @Test
    fun `what could not be judged is said beside whatever link was found`() {
        val a = "$alphaTest/[method:a()]"
        val b = "$betaTest/[method:b()]"
        val engine = "[engine:junit-jupiter]"
        journal("1-1", 1000, *failed(a), *failed(b), *failed("$betaTest/[method:new()]"), *failed(engine, "container"))
        fun said(): Map<Any?, Pair<Any?, Any?>> = written().failures().associate { it["id"] to (it["link"] to it["linkUnjudged"]) }

        assertEquals(setOf<Pair<Any?, Any?>>("not-in-map" to "no-map"), said().values.toSet())
        map(Triple("SUCCESSFUL", "dev.Alpha", a), Triple("SUCCESSFUL", "dev.Beta", b))
        assertEquals("no-change-set" to "no-change-set", said()[a])

        changeSet(listOf("dev.Alpha"), "app.yml" to "")
        assertEquals(listOf("coverage", "shared-jvm").map { it to "declarations-not-read" }, listOf(said()[a], said()[b]))
        decisions("#+$a\treaches-change", "#+$b\tshares-jvm-changed-class")
        val whole = said()
        assertEquals(listOf("coverage" to null, "shared-jvm" to null), listOf(whole[a], whole[b]))
        assertEquals("not-in-map" to "not-in-map", whole["$betaTest/[method:new()]"])
        assertEquals("unknown" to "no-class-in-id", whole[engine])

        // Settled before what they declare is read: every test of a refused run, and one that always runs.
        decisions("#!refusal-kind\tdeclared-path-changed", "#+$a\treaches-change", "#+$b\tnone")
        assertEquals(listOf("coverage", "shared-jvm").map { it to "declarations-not-read" }, listOf(said()[a], said()[b]))
        decisions("#+$a\treaches-change", "#+$b\talways-run")
        assertEquals(listOf("coverage" to null, "shared-jvm" to "declarations-not-read"), listOf(said()[a], said()[b]))
        decisions("#+$a\treaches-change", "#+$b\tchanged-bytes")
        assertEquals("unknown" to "class-not-named", said()[b])
        decisions("#+$a\treaches-change", "#+$b\tnone")

        decisions("#+$a\tnone", "#+$b\tnone")
        changeSet(emptyList())
        assertEquals("none" to "change-set-empty", said()[a])
        changeSet(emptyList(), "app.yml" to "")
        assertEquals("none" to null, said()[a])
        decisions("#+$a\treaches-change", "#+$b\tnone")

        // A class no test recorded, beside one that is told: the first may reach either test.
        changeSet(listOf("dev.Alpha", "dev.Unseen"))
        assertEquals(listOf("coverage", "shared-jvm").map { it to "changed-class-not-recorded" }, listOf(said()[a], said()[b]))
        changeSet(listOf("dev.Alpha"), emptied = true)
        assertEquals(listOf("coverage", "unknown").map { it to "change-incomplete" }, listOf(said()[a], said()[b]))

        File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("999999\n")
        assertEquals("unknown" to "map-unreadable", said()[a])
    }

    @Test
    fun `a failure after its JVM listed a jar a class left shares the JVM with the change, off the Platform too`() {
        for ((runner, engine) in listOf(null to "junit-jupiter", AgentContract.RUNNER_JUNIT4 to "junit4", AgentContract.RUNNER_TESTNG to "testng")) {
            val before = "[engine:$engine]/[class:dev.AlphaTest]/[method:a()]"
            val after = "[engine:$engine]/[class:dev.BetaTest]/[method:b()]"
            map(Triple("SUCCESSFUL", "dev.Alpha", before), Triple("SUCCESSFUL", "dev.Beta", after))
            File(mapDir, AgentContract.RESOURCE_TOUCH_FILE).writeText("1\t0\t${AgentContract.RESOURCE_RECORDED}\t${AgentContract.RESOURCE_RECORDED_SOURCES}\n")
            File(mapDir, AgentContract.LISTING_TOUCH_FILE)
                .writeText("1\t0\t${AgentContract.LISTINGS_RECORDED}\t\n1\t2\t${AgentContract.LISTING_ARCHIVE}\tbuild/tests.jar\n")
            changeSet(emptyList(), more = mapOf(AgentContract.MOVED_FILES_PROPERTY to "./,build/tests.jar!/", AgentContract.ACCOUNTED_PROPERTY to "true"))
            decisions("#+$before\tnone", "#+$after\tshares-jvm-moved-classpath-file")
            journal("1-1", 1000, *failed(before), *failed(after), runner = runner)

            val failures = written().failures().associateBy { it["id"] }

            assertEquals(listOf("none", null), listOf("link", "linkUnjudged").map(failures.getValue(before)::get), engine)
            assertEquals(
                listOf("shared-jvm", null, listOf("shares-jvm-moved-classpath-file")),
                listOf("link", "linkUnjudged", "rules").map(failures.getValue(after)::get), engine,
            )
        }
    }

    @Test
    fun `a class template that lists no test hides what its tests declare`() {
        val template = "[engine:junit-platform-suite]/[suite:dev.All]/[engine:junit-jupiter]/[class-template:dev.T]"
        val test = "$template/[class-template-invocation:#1]/[method:x()]"
        map(Triple("SUCCESSFUL", "dev.Beta", test))
        changeSet(emptyList(), "app.yml" to "")
        journal("1-1", 1000, *failed(test))
        fun said() = written().failures().single().let { it["link"] to it["linkUnjudged"] }

        for (hiding in listOf(template, "$template/[nested-class-template:In]", "$template/[fq-nested-class-template:dev.In]")) {
            decisions("#+$hiding\tclass-runs-whole")
            assertEquals("none" to "declarations-not-read", said(), hiding)
        }
        decisions("#+$template/[method:x()]\tnone")
        assertEquals("none" to null, said())
    }

    @Test
    fun `a failure over a large change names some of its classes and counts them all`() {
        val classes = (100..180).map { "dev.C$it" }
        map(Triple("SUCCESSFUL", classes.joinToString(","), "$alphaTest/[method:a()]"))
        changeSet(classes)
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"))

        val failure = written().failures().single()

        assertEquals(listOf(50, 81), listOf((failure["changedClasses"] as List<*>).size, (failure["changedClassCount"] as Double).toInt()))
    }

    @Test
    fun `a JUnit 4 suite's failure names the class the report does, and a report's display name is not repeated`() {
        journal("1-1", 1000, *failed("[engine:junit-vintage]/[runner:dev.AllTests]/[test:dev.FooTest]/[test:a(dev.FooTest)]"))
        report("foo", "dev.FooTest", failed = true)
        assertEquals(true, written()["complete"])

        report("other", "the password hunter2", failed = true)
        assertEquals(listOf("reported-class-missing"), written().incomplete())
        assertFalse("hunter" in LastRun.fileIn(mapDir).readText())
    }

    @Test
    fun `when the task failed and a retry passed every failure, none is said to have passed`() {
        val id = "$alphaTest/[method:a()]"
        journal("1-1", 1000, *failed(id), exit = 1100)
        journal("2-1", 1200, *ran(id))

        assertEquals(listOf(true), written(taskFailed = false, retries = true).failures().map { it["passedOnRetry"] })

        val run = written(taskFailed = true, retries = true)
        assertEquals(listOf(false), run.failures().map { it["passedOnRetry"] })
        assertEquals(listOf("task-failed"), run.incomplete())
    }

    @Test
    fun `a run in which nothing failed reads no map, and says what changed that no test shows`() {
        map(Triple("SUCCESSFUL", "dev.Alpha", "$alphaTest/[method:a()]"))
        changeSet(listOf("dev.Alpha"), *(1..12).map { "conf/$it.yml" to "" }.toTypedArray())
        File(mapDir, AgentContract.COVERAGE_FILE).appendText("a row that cannot be read\n")
        journal("1-1", 1000, *ran("$alphaTest/[method:a()]"), *ran("$alphaTest/[method:b()]", "ABORTED"))

        val run = written(taskFailed = false, kind = "record")

        assertEquals(listOf(true, emptyList<Any>()), listOf("complete", "failures").map(run::get))
        assertEquals(12, (run["alsoChangedUnlinked"] as List<*>).size)
        assertEquals(1, run.counts()["aborted"])
    }

    @Test
    fun `each changed file is listed with its classes under the names the selector judges, or with none`() {
        val change = ChangeDetection.Change(
            classPrefixes = setOf("dev.A", "dev.B", "dev.Moved"), unmappablePaths = listOf("a,b.yml"),
            prefixesByPath = mapOf(
                "src/A,B.kt" to setOf("dev.A", "dev.B"), "src/Moved.kt" to setOf("dev.Moved", "dev.MovedKt"),
                // The file it moved from, gone and still changed.
                "src/Old.kt" to setOf("dev.Old"),
            ),
            movedNames = mapOf("dev.Moved" to "dev.Old"),
        )
        val items = ChangeSources.of(change, listOf("libs.toml")) { "module/$it" }
        val joined = items.joinToString(",")

        val read = ChangeSources.read(FilterRule.escapedList({ joined }, "any"))

        assertEquals(
            listOf("module/src/A,B.kt", "module/src/A,B.kt", "module/src/Moved.kt", "module/src/Moved.kt", null, null),
            listOf("dev.A", "dev.B", "dev.Old", "dev.OldKt", "dev.Moved", "dev.Inliner").map(read::fileOf),
        )
        assertEquals(listOf("module/a,b.yml", "module/libs.toml"), read.unlinked)
    }

    @Test
    fun `a class two files gave has no one file`() {
        assertNull(ChangeSources.read(listOf("a/X.java\tdev.X", "b/X.java\tdev.X")).fileOf("dev.X"))
    }

    @Test
    fun `the decision reads nothing of the lists the decode does`() {
        fun inputs(more: Map<String, String>): List<String?> {
            changeSet(listOf("dev.Alpha"), more = more)
            val file = ChangeSetFile.of(mapDir).path
            val read = FilterRule.resolveInputs { if (it == AgentContract.CHANGE_SET_FILE_PROPERTY) file else null }
            return FilterRule.INPUTS.map(read::apply) + read.apply(AgentContract.CHANGE_SOURCES_PROPERTY)
        }
        val lists = mapOf(AgentContract.CHANGE_SOURCES_PROPERTY to "a.yml\t", AgentContract.CHANGE_LISTS_EMPTIED_PROPERTY to "true")
        assertEquals(inputs(emptyMap()), inputs(lists))
        for (name in listOf(AgentContract.CHANGE_SOURCES_PROPERTY, AgentContract.CHANGE_LISTS_EMPTIED_PROPERTY, AgentContract.CHANGE_SET_MAP_PROPERTY)) {
            assertFalse(name in FilterRule.INPUTS || name in FilterRule.CHANGE_SET_INPUTS, name)
        }
    }

    @Test
    fun `the reference names every field the file has`() {
        map(Triple("SUCCESSFUL", "dev.Alpha", "$alphaTest/[method:a()]"))
        changeSet(listOf("dev.Alpha"))
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"))
        val run = written()
        val section = File("../docs/reference.md").readText().replace("\r\n", "\n")
            .substringAfter("## After a run with failing tests\n", "").substringBefore("\n## ")
        assertTrue(section.isNotEmpty(), "the reference has no section on the file")

        // A field's row names it first; one row may name several.
        val documented = section.split("\n\n").filter { it.startsWith("| Field ") }.flatMap { it.lines().drop(2) }
            .flatMap { row -> Regex("`([A-Za-z]+)(?:\\[])?`").findAll(row.split('|')[1]).map { it.groupValues[1] } }.toSet()
        assertEquals((run.keys + run.failures().single().keys + (run["status"] as Map<*, *>).keys.map { it as String }).toSortedSet(), documented.toSortedSet())
        for (kind in listOf("jvm-did-not-finish", "journal-unreadable", "reported-class-missing", "task-failed", "stopped-early", "runner-not-journaled", "develocity", "source-not-compiled") +
            LastRun.Link.entries.map { it.token } + LastRun.Unjudged.entries.map { it.token }) {
            assertContains(section, "`$kind`")
        }
    }

    @Test
    fun `a run without a change nothing compiled is no pass, and says which source it was`() {
        journal("1-1", 1000, *ran("$alphaTest/[method:a()]"))
        fun run(vararg uncompiled: String) =
            LastRun.write(mapDir, LastRun.Run(":test", "record", "head", false, null, Outcomes.Policy(), File(mapDir, "xml"), null, uncompiled = uncompiled.toList()))
        assertEquals(true, run().status.taskPassed)

        val named = run("a/A.java", "b/B.kt")
        assertEquals(listOf(false, false), listOf(named.status.taskPassed, named.whole))
        assertContains(named.status.statement, "It ran without a change to a source that nothing has compiled. This does not verify the change.")
        val incomplete = (Json.parse(LastRun.fileIn(mapDir).readText()) as Map<*, *>)["incomplete"] as List<*>
        assertEquals(listOf("a/A.java", "b/B.kt"), incomplete.map { (it as Map<*, *>)["detail"] })
    }

    @Test
    fun `a failure is alone where the first JVM it failed in ran no other class`() {
        val gamma = "[engine:junit-jupiter]/[class:dev.GammaTest]"
        val junit4 = "[engine:junit4]/[class:dev.OldTest]"
        journal("a", STARTED + 1_000, *ran("[engine:junit-jupiter]", type = "container"), *ran("$alphaTest/[method:a()]"), *failed("$alphaTest/[nested-class:In]/[method:b()]"))
        journal("b", STARTED + 2_000, *failed("$betaTest/[method:b()]"), *ran("$gamma/[method:c()]"))
        // Its set-up failed, so no test of it ran.
        journal("c", STARTED + 3_000, *failed(gamma, "container"))
        journal("d", STARTED + 4_000, *failed("$junit4/[method:d]"), runner = "junit4")
        // A journal cut short may lack the other class.
        journal("e", STARTED + 5_000, *failed("[engine:junit-jupiter]/[class:dev.LostTest]/[method:e()]"), suffix = AgentContract.JOURNAL_LOST_SUFFIX)
        // Alone in one JVM, and beside another class in a retry's; and the other way round.
        val twice = "[engine:junit-jupiter]/[class:dev.TwiceTest]/[method:f()]"
        journal("f", STARTED + 6_000, *failed(twice))
        journal("g", STARTED + 7_000, *ran("$gamma/[method:c()]"), *failed(twice))
        val shared = "[engine:junit-jupiter]/[class:dev.SharedTest]/[method:g()]"
        journal("g1", STARTED + 7_100, *ran("$gamma/[method:c()]"), *failed(shared))
        journal("g2", STARTED + 7_200, *failed(shared))

        val outcomes = LastRun.write(mapDir, LastRun.Run(":test", "record", "head", true, null, Outcomes.Policy(), null, null)).outcomes

        assertEquals(
            setOf("$alphaTest/[nested-class:In]/[method:b()]", gamma, "$junit4/[method:d]", twice),
            outcomes.failures.filter { it.alone }.mapTo(HashSet()) { it.id },
        )
        assertEquals(7, outcomes.failures.size)

        // Passed alone as well, though the build fails over that and the list says no retry passed.
        journal("h", STARTED + 8_000, *ran(gamma, type = "container"), *failed("$gamma/[method:c()]"))
        journal("i", STARTED + 9_000, *ran(gamma, type = "container"), *ran("$gamma/[method:c()]"))
        val retried = LastRun.write(
            mapDir, LastRun.Run(":test", "record", "head", true, null, Outcomes.Policy(retries = true, failsOnRetryPass = true), null, null),
        ).outcomes.failures.single { it.id == "$gamma/[method:c()]" }
        assertFalse(retried.alone || retried.passedOnRetry)
    }

    @Suppress("UNCHECKED_CAST")
    private fun status(kind: String = "select", taskFailed: Boolean = false, optimistic: Boolean = false, filter: String? = null, beside: Boolean = false, buildFilter: String? = null, narrowsPlain: Boolean = false): Map<String, Any?> {
        LastRun.write(
            mapDir,
            LastRun.Run(":test", kind, "head", taskFailed, null, Outcomes.Policy(), File(mapDir, "xml"), buildFilter, optimistic, filter, beside, narrowsPlain),
        )
        return (Json.parse(LastRun.fileIn(mapDir).readText()) as Map<String, Any?>)["status"] as Map<String, Any?>
    }

    /** The record as the build merged it, of the test JVMs [jvms], each of which left a part. */
    private fun merged(jvms: List<String>, vararg lines: String, outcome: String = "narrowed") {
        jvms.forEach { File(mapDir, "${AgentContract.DECISIONS_FILE}.$it-1${AgentContract.DECISIONS_PART_SUFFIX}").writeText("") }
        decisions("#!${AgentContract.JVMS_NOTE}\t${jvms.size}", "#!outcome\t$outcome", *lines)
    }

    private fun excluded(id: String, reason: String = "SKIPPED") = "$id\texcluded\t$reason"
    private fun included(id: String) = "$id\tincluded\tREACHES_CHANGE"

    @Test
    fun `the status counts what each verdict left out, and what was selected and never started`() {
        val each = "$alphaTest/[test-template:each(int)]"
        val both = "$alphaTest/[method:both()]"
        merged(
            listOf("1-1"), excluded("$betaTest/[method:b()]"), excluded("$betaTest/[method:c()]"), included(each), included("$alphaTest/[method:off()]"),
            // Judged again as its class runs: it ran.
            excluded(both), included(both),
        )
        journal("1-1", 1000, *ran("$each/[test-template-invocation:#1]"), *ran(both))

        val status = status()

        assertEquals(listOf("safe-selection", null, null, true), listOf("kind", "bypass", "filter", "taskPassed").map(status::get), status.toString())
        assertEquals(
            mapOf("count" to 2.0, "byReason" to mapOf("no-change-reaches" to 2.0, "loosened" to 0.0, "already-ran-at-commit" to 0.0), "notExecuted" to 1.0),
            status["notRun"],
        )
        assertEquals(
            "Safe selection: 2 tests ran and passed; 2 others were left out, as no change since the map reaches them. " +
                "1 selected test did not execute: disabled, never reached, or under a set-up that failed. ${RunStatus.ONE_TASK}",
            status["statement"],
        )

        // Then a test of those the build itself keeps from running is among them, and cannot be told.
        assertEquals(null, (status(buildFilter = "digest")["notRun"] as Map<*, *>)["notExecuted"])
        assertEquals(null, (status(filter = "--tests [*B]")["notRun"] as Map<*, *>)["notExecuted"])
    }

    @Test
    fun `a complement run counts what the selecting run ran`() {
        merged(listOf("1-1"), excluded("$alphaTest/[method:a()]", "ALREADY_RAN"), included("$betaTest/[method:b()]"), outcome = "complemented")
        journal("1-1", 1000, *ran("$betaTest/[method:b()]"))
        val status = status("complement")
        assertEquals(listOf("complement", false), listOf("kind", "taskPassed").map(status::get))
        assertEquals(1.0, ((status["notRun"] as Map<*, *>)["byReason"] as Map<*, *>)["already-ran-at-commit"])
    }

    @Test
    fun `a row nobody can read costs the counts, and not what comes after it`() {
        merged(listOf("1-1"), "x\texcluded\tA_VERDICT_TO_COME", "y", "#+$alphaTest/[method:a()]\tdeclares-changed-path")
        map(Triple("SUCCESSFUL", "dev.Alpha", "$alphaTest/[method:a()]"))
        journal("1-1", 1000, *failed("$alphaTest/[method:a()]"))
        assertEquals(mapOf("count" to null, "byReason" to null, "notExecuted" to null), status()["notRun"])
        assertContains(LastRun.fileIn(mapDir).readText(), "declares-changed-path")
    }

    /** One a test JVM left no part of, or that no build merged, may lack the very test that was left out. */
    @Test
    fun `a record that may lack a test JVM counts nothing and makes no run a full one`() {
        val none = mapOf("count" to null, "byReason" to null, "notExecuted" to null)
        journal("1-1", 1000, *ran("$alphaTest/[method:a()]"))
        journal("2-2", 2000, *ran("$betaTest/[method:b()]"))
        merged(listOf("1-1"), included("$alphaTest/[method:a()]"), outcome = "full-run")
        assertEquals(listOf("safe-selection", none), listOf("kind", "notRun").map(status()::get))

        merged(listOf("1-1", "2-2"), included("$alphaTest/[method:a()]"), outcome = "full-run")
        assertEquals("full-run", status()["kind"])
        // Another test JVM narrowed.
        merged(listOf("1-1", "2-2"), included("$alphaTest/[method:a()]"), outcome = "full-run,narrowed")
        assertEquals("safe-selection", status()["kind"])

        decisions("#!outcome\tfull-run")
        assertEquals(listOf("safe-selection", none), listOf("kind", "notRun").map(status()::get))
        decisions("#!${AgentContract.JVMS_NOTE}\t2", "#!${AgentContract.PARTIAL_NOTE}\ta part was cut short", "#!outcome\tfull-run")
        assertEquals(listOf("safe-selection", none), listOf("kind", "notRun").map(status()::get))
        // What the build knows by itself needs no record.
        assertEquals("full-run", status("record")["kind"])
    }

    @Test
    fun `classes left out of plain JUnit 4 are counted as classes`() {
        journal("1-1", 1000, *ran("[engine:junit4]/[class:dev.ATest]/[method:a]"), runner = "junit4")
        report("A", "dev.ATest", failed = false)
        merged(listOf("1-1"), "#!${AgentContract.PLAIN_LEFT_OUT_NOTE}\t3")
        Audit.TaskFacts.write(mapDir, Audit.TaskFacts.JUNIT4, null)
        val status = status(narrowsPlain = true)
        assertContains(status["statement"] as String, "1 test ran and passed; 3 classes were left out")
        assertEquals(mapOf("count" to null, "byReason" to null, "notExecuted" to null), status["notRun"])

        // The other test JVM's word is missing.
        journal("2-2", 2000, *ran("[engine:junit4]/[class:dev.BTest]/[method:b]"), runner = "junit4")
        assertContains(status(narrowsPlain = true)["statement"] as String, "how many were left out could not be counted")
    }

    /** No test JVM leaves a decision record there, and none leaves a test out. */
    @Test
    fun `a selecting run off the JUnit Platform that cannot narrow is a full one, in any mode`() {
        report("A", "dev.ATest", failed = false)
        for ((framework, runner, narrowsPlain) in listOf(
            Triple(Audit.TaskFacts.JUNIT4, "junit4", false), Triple(Audit.TaskFacts.TESTNG, "testng", false), Triple(Audit.TaskFacts.TESTNG, "testng", true),
        )) {
            journal("1-1", 1000, *ran("[engine:$runner]/[class:dev.ATest]/[method:a]"), runner = runner)
            Audit.TaskFacts.write(mapDir, framework, null)
            assertEquals(listOf("full-run", true), status(optimistic = true, narrowsPlain = narrowsPlain).let { status -> listOf("kind", "taskPassed").map(status::get) }, framework)
        }
        Audit.TaskFacts.write(mapDir, Audit.TaskFacts.JUNIT4, null)
        journal("1-1", 1000, *ran("[engine:junit4]/[class:dev.ATest]/[method:a]"), runner = "junit4")
        assertEquals("safe-selection", status(narrowsPlain = true)["kind"])
    }

    @Test
    fun `a task that failed, or may have, did not pass, and no sentence holds a test's text`() {
        val told = "$alphaTest/[method:reportTheWorkAsDone()]"
        merged(listOf("1-1"), included(told))
        journal("1-1", 1000, *ran(told))
        assertEquals(true, status()["taskPassed"])
        assertEquals(false, status(taskFailed = true)["taskPassed"])
        assertEquals(false, status(beside = true)["taskPassed"])

        journal("1-1", 1000, *failed(told))
        // As under Gradle's `ignoreFailures`, where the task succeeds.
        val failed = status()
        assertEquals(false, failed["taskPassed"])
        assertContains(failed["statement"] as String, "1 test ran with 1 failure;")
        assertFalse("reportTheWorkAsDone" in failed["statement"] as String)

        journal("1-1", 1000, *ran(told), exit = null, planEnd = false)
        assertEquals(false, status()["taskPassed"])
    }

    @Test
    fun `no recipe that caches a map keeps what the run left beside it`() {
        val recipes = File("../docs/reference.md").readText()
        assertNotNull(Regex("""rm -rf \.gradle/yoriwake/\*/raw """).find(recipes))
        assertContains(recipes, ".yoriwake/yoriwake/*/raw")
    }

    private companion object {
        /** Well before the journals this test writes. */
        val STARTED = System.currentTimeMillis() - 10_000
    }
}
