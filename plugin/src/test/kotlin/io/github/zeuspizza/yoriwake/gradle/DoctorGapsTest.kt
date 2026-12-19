package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.report.CLOSES_HEADING
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import io.github.zeuspizza.yoriwake.gradle.report.DoctorReplay
import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import io.github.zeuspizza.yoriwake.gradle.report.OPT_INS_HEADING
import io.github.zeuspizza.yoriwake.gradle.report.RECOMMENDED_HEADING
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.TrialReport
import io.github.zeuspizza.yoriwake.gradle.report.lines
import io.github.zeuspizza.yoriwake.gradle.report.write
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DoctorGapsTest {

    @TempDir
    lateinit var root: File

    private fun file(path: String, text: String = "") = File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun declaration(defaults: Boolean = true, nodeStrict: Boolean = false) = PathIgnore.Declaration(
        emptyList(), root, emptyList(), emptyList(), emptySet(),
        if (defaults) PathIgnore.DEFAULTS else emptyList(),
        moduleDirs = listOf(""),
        includedBuildDirs = if (defaults) emptyList() else null,
        nodeStrict = nodeStrict,
    )

    private fun facts(
        tracked: List<String>,
        named: Set<String> = emptySet(),
        settings: Map<String, Any?> = emptyMap(),
        taskInputs: List<String> = emptyList(),
        pathIgnore: PathIgnore.Declaration? = declaration(settings[SettingsCatalog.pathIgnoreDefaults.name] != false),
        pathIgnoreUnread: String? = null,
        host: Doctor.Host = Doctor.Host.GRADLE,
    ) = Doctor.TaskFacts(
        taskPath = ":app:test", captureTask = "test", scopeRefusal = null, testJava = 21,
        framework = Audit.TaskFacts.PLATFORM, parallelism = null, settings = SettingSnapshot(settings),
        scan = DoctorScan.Result(emptyList(), emptyList(), emptyList()), scanFailure = null, forcing = null,
        trackedEdits = null, forcingFailure = null, host = host,
        pathIgnore = pathIgnore, pathIgnoreUnread = pathIgnoreUnread, handed = emptySet(),
        namedInClasses = { candidates -> candidates.filterTo(mutableSetOf()) { it in named } },
        taskInputs = taskInputs, trackedDirs = DoctorGaps.perDirectory(tracked),
    )

    private fun closes(facts: Doctor.TaskFacts) = Doctor.task(facts, File(root, "map")).closes

    private fun nodeProject(): List<String> {
        file("web-ui/package.json", "{}")
        file("web-ui/src/index.js")
        file("web-ui/README.md")
        return listOf("web-ui/package.json", "web-ui/src/index.js", "web-ui/README.md", "README.md", "docs/guide.md")
    }

    private fun nestedBuild(): List<String> {
        file("samples/demo/settings.gradle.kts")
        file("samples/demo/build.gradle.kts")
        return listOf("samples/demo/settings.gradle.kts", "samples/demo/build.gradle.kts")
    }

    @Test
    fun `every closing entry has a detector of its level and every detector closes a gap`() {
        val closing = SettingsCatalog.ENTRIES.filter { it.closes != null }.toSet()
        assertEquals(closing, DoctorGaps.DETECTORS.keys)
        DoctorGaps.DETECTORS.forEach { (entry, detector) -> assertEquals(entry.closes!!.level, detector.level, entry.name) }
    }

    @Test
    fun `a Node project the defaults leave out is offered strict when a class names node and none names npm`() {
        val tracked = nodeProject()
        val offered = closes(facts(tracked, named = setOf("node"))).single()
        assertEquals(SettingsCatalog.pathIgnoreNodeStrict.name, offered.setting)
        assertEquals("node-script-reads", offered.gap)
        assertEquals("yoriwake { pathIgnoreNodeStrict = true }", offered.line)
        assertTrue(offered.details.first().startsWith("web-ui/ is a Node project"), offered.details.first())
        assertTrue(closes(facts(tracked, named = setOf("node"), settings = mapOf("pathIgnoreNodeStrict" to true))).isEmpty())
        assertTrue(closes(facts(tracked)).isEmpty(), "no class names node: strict keeps nothing more")
        assertTrue(closes(facts(tracked, named = setOf("node", "npm"))).isEmpty(), "npm already keeps the project")
    }

    @Test
    fun `a nested build the defaults leave out is offered the defaults off`() {
        val tracked = nestedBuild() + listOf("README.md", "docs/guide.md")
        val offered = closes(facts(tracked)).single()
        assertEquals(SettingsCatalog.pathIgnoreDefaults.name, offered.setting)
        assertEquals("yoriwake { pathIgnoreDefaults = false }", offered.line)
        assertTrue(offered.details.first().startsWith("samples/demo/ is a build"), offered.details.first())
        assertTrue(closes(facts(tracked, settings = mapOf("pathIgnoreDefaults" to false))).isEmpty())
        assertTrue(closes(facts(tracked, taskInputs = listOf("build/generated/x.txt"))).isEmpty(), "a task input puts the defaults back")
        assertTrue(closes(facts(tracked, named = setOf("samples/demo"))).isEmpty(), "a class names it")
        assertTrue(closes(facts(listOf("README.md", "docs/guide.md"))).isEmpty(), "only documentation is left out")
    }

    @Test
    fun `a build with both a Node project and a nested build gets both entries`() {
        val names = closes(facts(nodeProject() + nestedBuild(), named = setOf("node"))).mapNotNull { it.setting }
        assertEquals(listOf("pathIgnoreDefaults", "pathIgnoreNodeStrict"), names.sorted())
    }

    @Test
    fun `on Maven the line is the plugin's configuration element`() {
        val offered = closes(facts(nodeProject(), named = setOf("node"), host = Doctor.Host.MAVEN)).single()
        assertEquals("<pathIgnoreNodeStrict>true</pathIgnoreNodeStrict>  (in the yoriwake plugin's <configuration>)", offered.line)
    }

    @Test
    fun `an unread declaration is not checked rather than no gap`() {
        val report = Doctor.task(facts(nodeProject(), named = setOf("node"), pathIgnore = null, pathIgnoreUnread = "boom"), File(root, "map"))
        assertTrue(report.closes.isEmpty())
        assertEquals(1, report.findings.count { it.token == Doctor.Token.NOT_CHECKED.token && "pathIgnore" in it.sentence && "boom" in it.sentence })
    }

    @Test
    fun `a task without gap inputs offers nothing and reports nothing new`() {
        val bare = facts(nodeProject(), named = setOf("node")).copy(trackedDirs = null)
        val report = Doctor.task(bare, File(root, "map"))
        assertTrue(report.closes.isEmpty())
        assertTrue(report.findings.none { "pathIgnore" in it.sentence })
    }

    private fun workflow(text: String): Doctor.Build {
        file(".github/workflows/ci.yml", text)
        return Doctor.build(Doctor.Host.GRADLE, "9.1.0", "8.14", Doctor.Git.NotACheckout, Doctor.ciFiles(root, Doctor.Host.GRADLE), File(root, "none"))
    }

    @Test
    fun `a workflow that restores the map on pull requests without a trusted list is offered trustedMaps`() {
        val cached = "on: [push, pull_request]\njobs:\n  t:\n    steps:\n      - uses: actions/cache@v4\n        with:\n" +
            "          path: .gradle/yoriwake\n      - run: ./gradlew test\n"
        val offered = workflow(cached).closes.single()
        assertEquals("trustedMaps", offered.setting)
        assertEquals("restored-map-unvetted", offered.gap)
        assertNull(offered.line)
        assertTrue(offered.details.first().startsWith(".github/workflows/ci.yml"), offered.details.first())
        assertTrue(offered.details.any { "#who-can-write-the-map-you-restore" in it }, offered.details.toString())
        assertTrue(workflow(cached.replace("actions/cache@v4", "zeuspizza/yoriwake-action@v1")).closes.isEmpty(), "through the action")
        assertTrue(workflow(cached + "      - run: ./gradlew test -Pyoriwake.trustedMaps=trusted.txt\n").closes.isEmpty(), "trusted")
        assertTrue(workflow(cached.replace("[push, pull_request]", "[push]")).closes.isEmpty(), "no pull requests")
        assertTrue(workflow(cached.replace("pull_request", "pull_request_target")).closes.isNotEmpty())
    }

    @Test
    fun `a GitLab pipeline on merge requests counts as pull requests`() {
        file(".gitlab-ci.yml", "test:\n  rules:\n    - if: \$CI_PIPELINE_SOURCE == \"merge_request_event\"\n  cache:\n" +
            "    paths: [.gradle/yoriwake]\n  script: ./gradlew test\n")
        val build = Doctor.build(Doctor.Host.GRADLE, "9.1.0", "8.14", Doctor.Git.NotACheckout, Doctor.ciFiles(root, Doctor.Host.GRADLE), File(root, "none"))
        assertEquals(listOf("trustedMaps"), build.closes.map { it.setting })
    }

    @Test
    fun `the block prints between the recommended settings and the opt-ins, and not when empty`() {
        val report = Doctor.task(facts(nodeProject(), named = setOf("node")), File(root, "map"))
        val text = Doctor.lines(report).joinToString("\n")
        assertTrue(text.indexOf(RECOMMENDED_HEADING) < text.indexOf(CLOSES_HEADING), text)
        assertTrue(text.indexOf(CLOSES_HEADING) < text.indexOf(OPT_INS_HEADING), text)
        assertTrue(text.indexOf("pathIgnoreNodeStrict closes a gap") < text.indexOf("yoriwake { pathIgnoreNodeStrict = true }"))
        val none = Doctor.task(facts(emptyList()), File(root, "map"))
        assertTrue(CLOSES_HEADING !in Doctor.lines(none).joinToString("\n"))
    }

    @Test
    fun `doctor json keeps its keys in order and the trial reads the same findings as before`() {
        val report = Doctor.task(facts(nodeProject(), named = setOf("node")), File(root, "map"))
        val build = Doctor.Build(emptyList(), emptyList())
        val mapDir = File(root, "map")
        Doctor.write(mapDir, build, report)
        val text = File(mapDir, Doctor.DOCTOR_FILE).readText()
        val keys = listOf("\"version\": 2", "\"build\":", "\"buildRecommended\":", "\"buildCloses\":", "\"findings\":", "\"recommended\":", "\"closes\":", "\"optIns\":")
        assertEquals(keys.map { text.indexOf(it) }.sorted(), keys.map { text.indexOf(it) }, text)
        assertTrue("\"line\": \"yoriwake { pathIgnoreNodeStrict = true }\", \"setting\": \"pathIgnoreNodeStrict\", \"gap\": \"node-script-reads\"}" in text, text)
        Doctor.write(mapDir, build, report.copy(closes = emptyList()))
        val without = File(mapDir, Doctor.DOCTOR_FILE).readText()
        assertEquals(TrialReport.doctorFindings(without), TrialReport.doctorFindings(text))
        assertTrue(TrialReport.doctorFindings(text).none { it.first == Doctor.Token.CLOSES_GAP.token })
    }

    @Test
    fun `the root file merges every task's closes, in any order, and keeps the replay section`() {
        val file = File(root, "doctor.json")
        val rootFile = DoctorReplay.RootFile(file)
        val node = closes(facts(nodeProject(), named = setOf("node")))
        rootFile.add(":b:test", node)
        rootFile.write(DoctorReplay.Section(DoctorReplay.State.NO_TABLE, emptyList()))
        rootFile.add(":a:test", node)
        rootFile.add(":a:test", closes(facts(nestedBuild())))
        val text = file.readText()
        assertTrue("\"state\": \"no-table\"" in text, text)
        assertEquals(2, rootFile.closes.size)
        assertTrue(rootFile.closes.first().details.last() == "shown by :a:test, :b:test", rootFile.closes.first().details.toString())
        assertEquals(2, Regex("\"token\": \"closes-gap\"").findAll(text).count(), text)
    }

    @Test
    fun `two copies of the plugin in one build keep each other's closes in the root file, and a file another build left is replaced`() {
        val file = File(root, "doctor.json")
        val section = DoctorReplay.Section(DoctorReplay.State.NO_TABLE, emptyList())
        val node = closes(facts(nodeProject(), named = setOf("node")))
        val nested = closes(facts(nestedBuild()))
        try {
            val stale = DoctorReplay.RootFile(file, "earlier")
            stale.write(section)
            stale.add(":old:test", nested)
            val first = DoctorReplay.RootFile(file, "this")
            first.write(section)
            first.add(":a:test", node)
            assertTrue(":old:test" !in file.readText(), file.readText())
            val second = DoctorReplay.RootFile(file, "this")
            second.add(":b:test", nested)
            second.write(section)
            second.add(":c:test", node)
            val text = file.readText()
            assertEquals(2, Regex("\"token\": \"closes-gap\"").findAll(text).count(), text)
            assertTrue("shown by :a:test, :c:test" in text, text)
            assertTrue("shown by :b:test\"" in text, text)
            file.writeText(text.replaceFirst("\"severity\": \"info\"", "\"severity\": \"later\""))
            DoctorReplay.RootFile(file, "this").write(section)
            assertEquals(1, Regex("\"token\": \"closes-gap\"").findAll(file.readText()).count(), "only the close this copy cannot read is left out")
            DoctorReplay.RootFile.release(file, "other")
            DoctorReplay.RootFile(file, "this").write(section)
            assertTrue("closes-gap" in file.readText(), "another build's release leaves this one's file alone")
            DoctorReplay.RootFile.release(file, "this")
            DoctorReplay.RootFile(file, "this").write(section)
            assertTrue("closes-gap" !in file.readText(), "a released file is another build's")
        } finally {
            DoctorReplay.RootFile.release(file, "this")
        }
    }

    @Test
    fun `a detector that throws is reported not checked and offers nothing`() {
        val unreadable = object : AbstractList<Doctor.CiFile>() {
            override val size = 1
            override fun get(index: Int): Doctor.CiFile = throw IllegalStateException("unreadable")
        }
        val found = DoctorGaps.build(DoctorGaps.BuildGapFacts(unreadable, Doctor.Host.GRADLE))
        assertTrue(found.closes.isEmpty())
        assertEquals(listOf(Doctor.Token.NOT_CHECKED.token), found.notChecked.map { it.token })
        assertTrue(found.notChecked.single().sentence.startsWith(SettingsCatalog.trustedMaps.name), found.notChecked.single().sentence)
        assertTrue("unreadable" in found.notChecked.single().sentence, found.notChecked.single().sentence)
    }

    @Test
    fun `a gap is closed by its value and open at the default`() {
        SettingsCatalog.ENTRIES.forEach { entry ->
            @Suppress("UNCHECKED_CAST")
            val e = entry as SettingsCatalog.Entry<Any?>
            val gap = e.closes ?: return@forEach
            assertTrue(!e.narrowing && !e.bypass, e.name)
            assertTrue(!gap.closed(e.default), e.name)
            assertTrue(gap.closed(gap.value ?: "trusted.txt"), e.name)
        }
        val tokens = SettingsCatalog.ENTRIES.mapNotNull { it.closes?.token }
        assertEquals(tokens.toSet().size, tokens.size)
    }

    @Test
    fun `the wizard is named once, with the section or with the first closes after it`() {
        val section = DoctorReplay.Section(DoctorReplay.State.NO_TABLE, emptyList())
        val node = closes(facts(nodeProject(), named = setOf("node")))
        val early = DoctorReplay.RootFile(File(root, "early.json"))
        assertFalse(early.add(":a:test", node), "no section written yet")
        assertTrue(early.write(section))
        assertFalse(early.add(":b:test", node))
        val late = DoctorReplay.RootFile(File(root, "late.json"))
        assertFalse(late.write(section), "nothing to ask and no closes yet")
        assertFalse(late.add(":a:test", emptyList()))
        assertTrue(late.add(":a:test", node))
        assertFalse(late.add(":b:test", node))
    }

    @Test
    fun `a declined task offers nothing`() {
        val declined = facts(nodeProject(), named = setOf("node")).copy(runDecline = "some-decline" to "some-decline: declined")
        assertTrue(closes(declined).isEmpty())
    }

    @Test
    fun `a CI file whose triggers the doctor does not read is not checked rather than no gap`() {
        file("Jenkinsfile", "stage('t') { sh './gradlew test' }\n// cache .gradle/yoriwake\n")
        val build = Doctor.build(Doctor.Host.GRADLE, "9.1.0", "8.14", Doctor.Git.NotACheckout, Doctor.ciFiles(root, Doctor.Host.GRADLE), File(root, "none"))
        assertTrue(build.closes.isEmpty())
        assertTrue(build.findings.any { it.token == Doctor.Token.NOT_CHECKED.token && "Jenkinsfile" in it.sentence }, build.findings.toString())
    }

    @Test
    fun `the doctor reads every setting that closes a task-level gap`() {
        SettingsCatalog.ENTRIES.filter { it.closes?.level == SettingsCatalog.Level.TASK }
            .forEach { assertTrue(it in Doctor.SETTINGS, it.name) }
    }
}
