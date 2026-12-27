package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.report.CommitWindow
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import io.github.zeuspizza.yoriwake.gradle.report.DoctorHistory
import io.github.zeuspizza.yoriwake.gradle.report.DoctorReplay
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import io.github.zeuspizza.yoriwake.gradle.report.json
import io.github.zeuspizza.yoriwake.gradle.report.lines
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DoctorHistoryTest {

    @TempDir
    lateinit var root: File

    private val node = SettingsCatalog.pathIgnoreNodeStrict
    private val defaults = SettingsCatalog.pathIgnoreDefaults

    private fun close(entry: SettingsCatalog.Entry<*>) = Doctor.Finding(
        Doctor.Token.CLOSES_GAP.token, Doctor.Severity.INFO, "${entry.name} closes a gap", setting = entry.name, gap = entry.closes!!.token,
        line = "yoriwake { ${entry.name} = ${entry.closes!!.shown} }",
    )

    /** Six commits, newest first: c1 and c4 change the Node project, c3 only the README. */
    private fun window(replay: Boolean = false, history: Int? = null, size: Int = 6) = CommitWindow.Window(
        (0 until size).map { i ->
            CommitWindow.Commit(
                "c$i",
                when (i) {
                    1, 4 -> listOf("web-ui/src/a.js")
                    3 -> listOf("README.md")
                    else -> listOf("src/main/java/A.java")
                },
            )
        },
        replay = replay, asked = if (replay) size else CommitWindow.FALLBACK, history = history,
    )

    private fun step(commit: String, task: String = ":app:test", default: Long, closing: Map<String, Long>, fullDefault: Boolean = false,
        failures: List<Map<String, Boolean>> = emptyList()) =
        DoctorHistory.Step(
            commit,
            mapOf(
                task to DoctorHistory.TaskStep(
                    mapOf("walk/default" to default) + closing.mapKeys { "walk/${it.key}" },
                    mapOf("walk/default" to fullDefault),
                    failures,
                    known = 1000,
                ),
            ),
            millisPerTest = 60.0,
        )

    private fun history(
        entry: SettingsCatalog.Entry<*> = node,
        roots: List<String>? = listOf("web-ui"),
        window: CommitWindow.Window = window(),
        steps: List<DoctorHistory.Step>? = null,
        net: String = "none found",
    ) = DoctorHistory.of(close(entry), roots, window, steps, "no usable replay", setOf(":app:test"), net, Doctor.Host.GRADLE)

    @Test
    fun `every closing gap has a per-commit condition or the reason it has none, never both`() {
        val tokens = SettingsCatalog.ENTRIES.mapNotNull { it.closes?.token }.toSet()
        assertEquals(tokens, DoctorGaps.CONDITIONS.keys + DoctorGaps.NOT_PER_COMMIT.keys)
        assertTrue(DoctorGaps.CONDITIONS.keys.intersect(DoctorGaps.NOT_PER_COMMIT.keys).isEmpty())
    }

    @Test
    fun `a case that came up gives enable, with the window and no replay's cost`() {
        val h = history()
        assertEquals(setOf("c1", "c4"), h.cameUp)
        assertEquals(DoctorHistory.Advice.ENABLE, h.advice)
        assertEquals(
            listOf(
                "came up in 2 of 6 commits (last 6 commits; fewer than 50 in history): the changed files matched the case, which is not a caught failure",
                "cost not measured: no usable replay; run ${DoctorReplay.COMMAND}",
                "safety net: none found",
                "advice: enable: the case came up in 2 of 6 commits",
            ),
            h.lines(),
        )
    }

    @Test
    fun `a case that never came up in the whole history is optional, in a short replay window it cannot tell`() {
        val none = history(roots = listOf("other-ui"))
        assertEquals(DoctorHistory.Advice.OPTIONAL, none.advice)
        val short = history(roots = listOf("other-ui"), window = window(replay = true, history = 300))
        assertEquals(DoctorHistory.Advice.CANNOT_TELL, short.advice)
        assertTrue(short.reason.startsWith("0 of 6 commits, too few to rule it out; replay more commits: "), short.reason)
        assertTrue(short.reason.endsWith("--commits <N>"), short.reason)
        val whole = history(roots = listOf("other-ui"), window = window(replay = true, history = 6))
        assertEquals(DoctorHistory.Advice.OPTIONAL, whole.advice)
    }

    @Test
    fun `evidence whose place is not known cannot tell, unless a commit changed a place that is`() {
        val untold = history(roots = listOf("other-ui", DoctorGaps.UNTOLD_ROOT))
        assertNull(untold.cameUp)
        assertEquals(DoctorHistory.Advice.CANNOT_TELL, untold.advice)
        assertTrue("the build's own actions" in untold.reason, untold.reason)

        val known = history(roots = listOf("web-ui", DoctorGaps.UNTOLD_ROOT))
        assertEquals(DoctorHistory.Advice.ENABLE, known.advice)
    }

    @Test
    fun `a gap with no condition is not checked per commit and cannot tell, its cost not measured`() {
        val h = history(entry = SettingsCatalog.loadedClassesStrict, roots = null)
        assertNull(h.cameUp)
        assertEquals(DoctorHistory.Advice.CANNOT_TELL, h.advice)
        assertTrue(h.lines().first().startsWith("not checked per commit: "))
        assertTrue(h.costNotMeasured!!.startsWith("no replay decides loadedClassesStrict"))
    }

    @Test
    fun `the cost counts the extra tests over every judged commit and on those it came up in`() {
        val steps = listOf(
            step("c1", default = 10, closing = mapOf(node.name to 50)),
            step("c4", default = 10, closing = mapOf(node.name to 22)),
            step("c2", default = 10, closing = mapOf(node.name to 10)),
        )
        val h = history(steps = steps, window = window(replay = true, history = 6))
        assertEquals(52, h.cost!!.extra)
        assertEquals(listOf(40L, 12L), h.cost!!.cameUpExtra)
        assertEquals(
            "cost: 52 more tests over the 3 judged commits (about 3 s), 52 on the commits it came up in (median 26)",
            h.lines()[1],
        )
    }

    @Test
    fun `pathIgnoreDefaults off costs on a README commit too, outside the came-up subset`() {
        val steps = listOf(
            step("c3", default = 0, closing = mapOf(defaults.name to 300)),
            step("c1", default = 5, closing = mapOf(defaults.name to 5)),
        )
        val h = history(entry = defaults, roots = listOf("web-ui"), steps = steps)
        assertEquals(300, h.cost!!.extra)
        assertEquals(listOf(0L), h.cost!!.cameUpExtra)
        assertTrue(h.lines()[1].contains("; judged on 1 of the 2 commits it came up in"), h.lines()[1])
    }

    @Test
    fun `a full run under the default costs nothing more, a failure only the setting would run is named`() {
        val steps = listOf(
            step("c1", default = 1000, closing = mapOf(node.name to 1000), fullDefault = true),
            step(
                "c4", default = 10, closing = mapOf(node.name to 20),
                failures = listOf(mapOf("walk/default" to false, "walk/${node.name}" to true)),
            ),
        )
        val h = history(steps = steps)
        assertEquals(10, h.cost!!.extra)
        assertEquals(1, h.failureCommits)
        assertTrue(h.lines().any { it.startsWith("a failure the default skipped and the setting would have run came up in 1 commit") })
        assertFalse(history(steps = steps.take(1)).lines().any { it.startsWith("a failure") })
    }

    @Test
    fun `a replay that did not decide the setting for the task leaves its cost not measured`() {
        val h = history(steps = listOf(step("c1", task = ":other:test", default = 1, closing = mapOf(node.name to 3))))
        assertTrue(h.costNotMeasured!!.startsWith("the replay did not decide pathIgnoreNodeStrict"), h.costNotMeasured)
    }

    @Test
    fun `a scheduled CI run without selection is a safety net, unless selection is on everywhere`() {
        fun ci(text: String, name: String = "nightly.yml"): Doctor.CiFile {
            File(root, ".github/workflows").mkdirs()
            File(root, ".github/workflows/$name").writeText(text)
            return Doctor.ciFiles(root, Doctor.Host.GRADLE)!!.single { it.path.endsWith(name) }
        }
        val nightly = ci("on:\n  schedule:\n    - cron: '0 3 * * *'\njobs:\n  t:\n    steps:\n      - run: ./gradlew test\n")
        assertTrue(DoctorHistory.safetyNet(listOf(nightly), null).startsWith(".github/workflows/nightly.yml runs the build on a schedule without selecting"))
        val selecting = ci("on:\n  schedule:\n    - cron: '0 3 * * *'\njobs:\n  t:\n    steps:\n      - run: ./gradlew test -Pyoriwake.select\n", "sel.yml")
        assertTrue(DoctorHistory.safetyNet(listOf(selecting), null).startsWith("none found"))
        File(root, "gradle.properties").writeText("yoriwake.select=true\n")
        val on = DoctorHistory.selectionOn(root, Doctor.Host.GRADLE)
        assertEquals("gradle.properties", on)
        assertTrue(DoctorHistory.safetyNet(listOf(nightly), on).endsWith("but selection is on in gradle.properties: not a safety net"))
        val polled = ci("pipeline {\n  triggers { pollSCM('H/5 * * * *') }\n  stages { stage('t') { steps { sh './gradlew test' } } }\n}\n", "Jenkinsfile.yml")
        assertFalse(polled.scheduled)
        File(root, ".gitlab-ci.yml").writeText("test:\n  rules:\n    - if: '\$CI_PIPELINE_SOURCE == \"schedule\"'\n  script: ./gradlew test\n")
        assertTrue(Doctor.ciFiles(root, Doctor.Host.GRADLE)!!.single { it.path == ".gitlab-ci.yml" }.scheduled)
    }

    @Test
    fun `the replay's rows give each judged step's decisions and its time per known test`() {
        File(root, "replay.jsonl").writeText(
            """{"key": {}}
{"step": 0, "commit": "c0", "state": "judged", "tasks": []}
{"step": 1, "commit": "c1", "state": "judged", "millis": 6000, "tasks": [{"task": ":app:test", "state": "judged", "decisions": {"walk/default": {"fullRun": false, "selected": 3, "known": 100}, "walk/pathIgnoreNodeStrict": {"fullRun": false, "selected": 9, "known": 100}}, "failures": [{"id": "T", "selectedBy": {"walk/default": false, "walk/pathIgnoreNodeStrict": true}}]}]}
{"step": 2, "commit": "c2", "state": "unbuildable", "millis": 10}
""",
        )
        val steps = DoctorHistory.steps(root)!!
        assertEquals(listOf("c1"), steps.map { it.commit })
        assertEquals(60.0, steps.single().millisPerTest)
        assertEquals(9L, steps.single().tasks.getValue(":app:test").selected["walk/pathIgnoreNodeStrict"])
        assertEquals(true, steps.single().tasks.getValue(":app:test").failures.single()["walk/pathIgnoreNodeStrict"])
        assertNull(DoctorHistory.steps(File(root, "none")))
        // Rows of another chain than replay.json's, as a fresh replay that stopped leaves them, are not read.
        assertNull(DoctorHistory.steps(root, "c9" to 2))
    }

    @Test
    fun `the replay's window is its key's last commit and count, only for this plugin version and a commit in history`() {
        File(root, "replay.json").writeText("""{"key": {"chainLast": "c2", "commits": 2, "pluginVersion": "1.0"}}""")
        assertEquals("c2" to 2, DoctorReplay.window(root, "1.0") { true })
        assertNull(DoctorReplay.window(root, "1.1") { true })
        assertNull(DoctorReplay.window(root, "1.0") { false })
        File(root, "replay.json").writeText("""{"key": {"chainLast": "c2", "commits": 0, "pluginVersion": "1.0"}}""")
        assertNull(DoctorReplay.window(root, "1.0") { true })
        File(root, "replay.json").writeText("{not json")
        assertNull(DoctorReplay.window(root, "1.0") { true })
    }

    @Test
    fun `strict's history sums the counts of the gaps it covers, and the history is the close's last json key`() {
        val a = close(node).copy(history = history())
        val b = close(SettingsCatalog.editedTestClassStrict).copy(history = history(entry = SettingsCatalog.editedTestClassStrict, roots = listOf("web-ui/src")))
        val unchecked = close(SettingsCatalog.loadedClassesStrict).copy(history = history(entry = SettingsCatalog.loadedClassesStrict, roots = null))
        assertTrue(DoctorHistory.strictLine(listOf(a, unchecked))!!.endsWith("counts twice); 1 of them not checked per commit"))
        val line = DoctorHistory.strictLine(listOf(a, b))!!
        assertTrue(line.startsWith("history: the gaps it closes came up 4 times in 6 commits (last 6 commits; fewer than 50 in history; the sum"), line)
        val json = json(a)
        assertTrue(json.endsWith("}}"), json)
        assertTrue(json.substringAfter("\"gap\":").contains("\"history\": {\"window\": "), json)
        assertFalse(json(close(node)).contains("history"))
        val report = Doctor.Report(":app:test", emptyList(), emptyList(), emptyList(), listOf(a, b), "yoriwake.strict=true in x")
        val printed = Doctor.lines(report)
        assertTrue(printed.any { it.trim() == line }, printed.joinToString("\n"))
        assertTrue(printed.any { it.contains("history: advice: enable") }, printed.joinToString("\n"))
    }

    @Test
    fun `a closing setting parses as a query variant at its closing value, the narrowing names as before`() {
        val v = QueryReport.Variant.parse("default,pathIgnoreNodeStrict,pathIgnoreDefaults,narrowDependencies+narrowLineOnlyChanges")
        assertEquals(listOf("default", "pathIgnoreNodeStrict", "pathIgnoreDefaults", "narrowDependencies+narrowLineOnlyChanges"), v.map { it.name })
        val values = v[1].values(SettingSnapshot.DEFAULTS)
        assertEquals(true, values[node])
        assertEquals(true, values[defaults])
        assertEquals(false, v[2].values(SettingSnapshot.DEFAULTS)[defaults])
        assertTrue(v[3].closing.isEmpty())
        assertTrue(v[3].narrowDependencies && v[3].narrowLineOnlyChanges)
    }

    @Test
    fun `the doctor without a replay table lists no closing setting among those a replay would decide`() {
        val catalog = SettingsCatalog.replaySettings(SettingsCatalog.BuildFacts(plainJUnit4 = false, isolated = false, alreadyOn = emptySet()))
        assertTrue(catalog.any { it.replay == SettingsCatalog.Replay.CLOSING })
        val section = DoctorReplay.read(File(root, "none"), "1", { true }, catalog, defaultOutput = true)
        val sentence = section.findings.single().sentence
        assertFalse(sentence.contains(node.name) || sentence.contains(defaults.name), sentence)
        assertFalse(section.findings.single().details.any { it.startsWith(node.name) })
    }
}
