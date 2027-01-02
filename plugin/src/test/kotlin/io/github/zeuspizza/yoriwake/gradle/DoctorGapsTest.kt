package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.report.CLOSES_HEADING
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorConsole
import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import io.github.zeuspizza.yoriwake.gradle.report.DoctorReplay
import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import io.github.zeuspizza.yoriwake.gradle.report.OPT_INS_HEADING
import io.github.zeuspizza.yoriwake.gradle.report.RECOMMENDED_HEADING
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.TrialReport
import io.github.zeuspizza.yoriwake.gradle.report.lines
import io.github.zeuspizza.yoriwake.gradle.report.write
import io.github.zeuspizza.yoriwake.gradle.tasks.DoctorTask
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.MachineDefaults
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
    fun `a workflow that runs a complement without the strict stamp is offered complementStampStrict`() {
        val complement = "on: [push]\njobs:\n  t:\n    steps:\n      - run: ./gradlew test -Pyoriwake.complement=saved\n"
        val offered = workflow(complement).closes.single()
        assertEquals("complementStampStrict", offered.setting)
        assertEquals("complement-unstamped", offered.gap)
        assertTrue(offered.details.first().startsWith(".github/workflows/ci.yml runs a complement"), offered.details.first())
        assertTrue(offered.details.any { "pass -Pyoriwake.complementStampStrict to both" in it }, offered.details.toString())
        for (flag in listOf("-Pyoriwake.complementStampStrict", "-Pyoriwake.strict")) {
            assertTrue(workflow(complement.replace("=saved", "=saved $flag")).closes.isEmpty(), flag)
            assertTrue(workflow(complement.replace("=saved", "=saved $flag=false")).closes.isNotEmpty(), "$flag=false")
        }
        assertTrue(workflow(complement.replace("-Pyoriwake.complement=saved", "")).closes.isEmpty(), "no complement")
    }

    @Test
    fun `a build-wide setting the build has on is not offered`() {
        file(".github/workflows/ci.yml", "on: [push]\njobs:\n  t:\n    steps:\n      - run: ./gradlew test -Pyoriwake.complement=saved\n")
        fun offered(settings: SettingValues?) = Doctor.build(
            Doctor.Host.GRADLE, "9.1.0", "8.14", Doctor.Git.NotACheckout, Doctor.ciFiles(root, Doctor.Host.GRADLE), File(root, "none"),
            settings = settings,
        ).closes.map { it.setting }
        fun on(entry: SettingsCatalog.Entry<Boolean>) = SettingSnapshot(mapOf(entry.name to SettingsCatalog.unset(entry, strict = true)))

        assertEquals(listOf<String?>("complementStampStrict"), offered(null))
        assertEquals(listOf<String?>("complementStampStrict"), offered(SettingSnapshot.DEFAULTS))
        assertEquals(emptyList(), offered(on(SettingsCatalog.complementStampStrict)), "as strict turns it on")
        assertTrue(SettingsCatalog.complementStampStrict in Doctor.SETTINGS && SettingsCatalog.trustedMaps in Doctor.SETTINGS)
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
        val keys = listOf("\"version\": 3", "\"build\":", "\"buildRecommended\":", "\"buildCloses\":", "\"findings\":", "\"recommended\":", "\"closes\":", "\"optIns\":")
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
    fun `the root file lists what several tasks showed in the tasks' order, whichever ran first`() {
        val close = closes(facts(nodeProject(), named = setOf("node"))).first()
        val given = listOf(":a:test" to "alpha", ":b:test" to "beta", ":c:test" to "gamma")
        for (order in listOf(listOf(0, 1, 2), listOf(2, 0, 1), listOf(1, 2, 0))) {
            val rootFile = DoctorReplay.RootFile(File(root, "doctor-${order.joinToString("")}.json"))
            rootFile.write(DoctorReplay.Section(DoctorReplay.State.NO_TABLE, emptyList()))
            order.map(given::get).forEach { (task, detail) -> rootFile.add(task, listOf(close.copy(details = listOf("said by all", detail)))) }
            assertEquals(
                listOf("said by all", "alpha", "beta", "gamma", "shown by :a:test, :b:test, :c:test"),
                rootFile.closes.single().details, "tasks in the order $order",
            )
        }
    }

    private val closeCount = Regex("\"token\": \"closes-gap\"")

    private fun keys(file: File) = listOf("", ".mark", ".holders").map { "yoriwake.doctor.rootFile$it:${file.canonicalPath}" }

    @Test
    fun `two copies of the plugin in one build keep each other's closes in the root file, and a file another build left is replaced`() {
        val file = File(root, "doctor.json")
        val section = DoctorReplay.Section(DoctorReplay.State.NO_TABLE, emptyList())
        val node = closes(facts(nodeProject(), named = setOf("node")))
        val nested = closes(facts(nestedBuild()))
        val earlier = DoctorReplay.RootFile.join(file)
        DoctorReplay.RootFile(file, earlier.mark).apply { write(section); add(":old:test", nested) }
        earlier.leave()
        val build = DoctorReplay.RootFile.join(file)
        try {
            val first = DoctorReplay.RootFile(file, build.mark)
            first.write(section)
            first.add(":a:test", node)
            assertTrue(":old:test" !in file.readText(), file.readText())
            val second = DoctorReplay.RootFile(file, build.mark)
            second.add(":b:test", nested)
            second.write(section)
            second.add(":c:test", node)
            val text = file.readText()
            assertEquals(2, closeCount.findAll(text).count(), text)
            assertTrue("\"shownBy\": [\":a:test\", \":c:test\"]" in text, text)
            assertTrue("\"shownBy\": [\":b:test\"]" in text, text)
            file.writeText(text.replaceFirst("\"severity\": \"info\"", "\"severity\": \"later\""))
            DoctorReplay.RootFile(file, build.mark).write(section)
            assertEquals(1, closeCount.findAll(file.readText()).count(), "only the close this copy cannot read is left out")
        } finally {
            build.leave()
        }
    }

    @Test
    fun `a build nested in another shares its mark, and the mark is new once every build left`() {
        val file = File(root, "doctor.json")
        val section = DoctorReplay.Section(DoctorReplay.State.NO_TABLE, emptyList())
        val outer = DoctorReplay.RootFile.join(file)
        val outerFile = DoctorReplay.RootFile(file, outer.mark)
        val inner = DoctorReplay.RootFile.join(file)
        assertEquals(outer.mark, inner.mark)
        DoctorReplay.RootFile(file, inner.mark).apply { add(":inner:test", closes(facts(nestedBuild()))); write(section) }
        inner.leave()
        inner.leave()
        assertEquals("1", System.getProperty(keys(file)[2]), "leaving twice ends one hold")
        val third = DoctorReplay.RootFile.join(file)
        assertEquals(outer.mark, third.mark, "the outer build still holds the mark")
        third.leave()
        outerFile.add(":a:test", closes(facts(nodeProject(), named = setOf("node"))))
        outerFile.write(section)
        assertEquals(2, closeCount.findAll(file.readText()).count(), "the outer build keeps the nested one's close")
        outer.leave()
        assertEquals(listOf(null, null, null), keys(file).map { System.getProperty(it) }, "nothing is left once every build left")
        val next = DoctorReplay.RootFile.join(file)
        try {
            assertTrue(next.mark != outer.mark)
            DoctorReplay.RootFile(file, next.mark).write(section)
            assertTrue("closes-gap" !in file.readText(), "the next build replaces the file")
        } finally {
            next.leave()
        }
    }

    @Test
    fun `a detail that starts like the task list survives another copy's read, and a close without shownBy is kept`() {
        val file = File(root, "doctor.json")
        val section = DoctorReplay.Section(DoctorReplay.State.NO_TABLE, emptyList())
        val node = closes(facts(nodeProject(), named = setOf("node")))
        val build = DoctorReplay.RootFile.join(file)
        try {
            DoctorReplay.RootFile(file, build.mark).apply { write(section); add(null, node.map { it.copy(details = it.details + "shown by the CI file, twice") }) }
            val other = DoctorReplay.RootFile(file, build.mark)
            other.write(section)
            assertEquals("shown by the CI file, twice", other.closes.single().details.last())
            other.add(":b:test", node.map { it.copy(details = it.details + "shown by :b:test") })
            DoctorReplay.RootFile(file, build.mark).apply {
                write(section)
                val details = closes.single().details
                // What another copy wrote follows what this one's tasks showed; the last names the tasks.
                assertEquals(listOf("shown by :b:test", "shown by the CI file, twice", "shown by :b:test"), details.takeLast(3), details.toString())
            }
            file.writeText(file.readText().replace(Regex(""", "shownBy": \[[^\]]*\]"""), ""))
            DoctorReplay.RootFile(file, build.mark).apply {
                write(section)
                assertEquals(1, closes.size, "a close another release wrote without shownBy is kept")
            }
        } finally {
            build.leave()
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
        // One for each build-level gap.
        assertEquals(listOf(SettingsCatalog.trustedMaps.name, SettingsCatalog.complementStampStrict.name), found.notChecked.map { it.sentence.substringBefore(' ') })
        found.notChecked.forEach {
            assertEquals(Doctor.Token.NOT_CHECKED.token, it.token)
            assertTrue("unreadable" in it.sentence, it.sentence)
        }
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

    @Test
    fun `a task whose build starts a process before the tests, or with Testcontainers, is offered loadedClassesStrict`() {
        val token = SettingsCatalog.loadedClassesStrict.closes!!.token
        val started = facts(emptyList()).copy(hostEvidence = mapOf(token to listOf(":app:test depends on :app:startServer")))
        val offered = closes(started).single()
        assertEquals(SettingsCatalog.loadedClassesStrict.name, offered.setting)
        assertEquals("yoriwake { loadedClassesStrict = true }", offered.line)
        assertTrue(":app:startServer" in offered.details.joinToString(), offered.details.toString())

        val containers = facts(emptyList()).copy(scan = DoctorScan.Result(emptyList(), emptyList(), emptyList(), testcontainers = true))
        assertTrue(closes(containers).single().details.any { "Testcontainers" in it })

        assertTrue(closes(facts(emptyList())).isEmpty())
        assertTrue(closes(started.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.loadedClassesStrict.name to true)))).isEmpty())
    }

    @Test
    fun `tasks before the tests that could not be listed are told as such, unless one process is known anyway`() {
        val unread = facts(emptyList()).copy(tasksBeforeUnread = true)
        assertTrue("starts a process of its own" in DoctorGaps.task(unread).notChecked.single().sentence)
        val containers = unread.copy(scan = DoctorScan.Result(emptyList(), emptyList(), emptyList(), testcontainers = true))
        assertEquals(SettingsCatalog.loadedClassesStrict.name, closes(containers).single().setting)
    }

    @Test
    fun `the test task's dependencies that start a process, direct or not, are its outside processes`() {
        val project = org.gradle.testfixtures.ProjectBuilder.builder().withProjectDir(File(root, "p")).build()
        project.plugins.apply("java")
        val test = project.tasks.named("test", org.gradle.api.tasks.testing.Test::class.java).get()
        fun outside() = io.github.zeuspizza.yoriwake.gradle.tasks.outsideProcessTasks(test, io.github.zeuspizza.yoriwake.gradle.facts.tasksBefore(test))
        assertEquals(emptyList(), outside())

        val server = project.tasks.register("startServer", org.gradle.api.tasks.Exec::class.java)
        val app = project.tasks.register("app", org.gradle.api.tasks.JavaExec::class.java)
        val boot = project.tasks.register("bootRun")
        val jib = project.tasks.register("jibDockerBuild")
        val compose = project.tasks.register("composeUp")
        val ready = project.tasks.register("ready") { it.dependsOn(app, boot, jib, compose) }
        test.dependsOn(server, ready)

        assertEquals(
            listOf(":app", ":bootRun", ":composeUp", ":jibDockerBuild", ":startServer")
                .map { ":test depends on $it, which starts a process of its own" },
            outside(),
        )
    }

    @Test
    fun `a build whose runtime classpath normalization ignores a file is offered normalizationStrict`() {
        val token = SettingsCatalog.normalizationStrict.closes!!.token
        val declared = facts(emptyList()).copy(hostEvidence = mapOf(token to listOf("the build's runtime classpath normalization ignores build.properties")))
        val offered = closes(declared).single()
        assertEquals("yoriwake { normalizationStrict = true }", offered.line)
        assertTrue("build.properties" in offered.details.joinToString(), offered.details.toString())
        assertTrue(closes(declared.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.normalizationStrict.name to true)))).isEmpty())

        val project = org.gradle.testfixtures.ProjectBuilder.builder().withProjectDir(File(root, "n")).build()
        assertEquals(emptyList(), io.github.zeuspizza.yoriwake.gradle.tasks.normalizationIgnores(project))
        project.normalization.runtimeClasspath { it.ignore("build.properties") }
        assertEquals(
            listOf("the build's runtime classpath normalization ignores build.properties"),
            io.github.zeuspizza.yoriwake.gradle.tasks.normalizationIgnores(project),
        )
    }

    @Test
    fun `a classpath that ships a reviewed native library is offered nativeReviewedStrict, and one with an unreviewed one is not`() {
        fun withNative(standing: io.github.zeuspizza.yoriwake.agent.capture.ReviewedLibraries.Standing) = facts(emptyList()).copy(
            scan = DoctorScan.Result(
                emptyList(),
                listOf(DoctorScan.Native("libsnappyjava.so", "snappy-java.jar", io.github.zeuspizza.yoriwake.agent.capture.ReviewedLibraries.Verdict(standing, "why"))),
                emptyList(),
            ),
        )
        val reviewed = withNative(io.github.zeuspizza.yoriwake.agent.capture.ReviewedLibraries.Standing.REVIEWED)
        val offered = closes(reviewed).single()
        assertEquals("yoriwake { nativeReviewedStrict = true }", offered.line)
        assertTrue("libsnappyjava.so in snappy-java.jar" in offered.details, offered.details.toString())
        assertTrue(closes(reviewed.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.nativeReviewedStrict.name to true)))).isEmpty())
        assertTrue(closes(withNative(io.github.zeuspizza.yoriwake.agent.capture.ReviewedLibraries.Standing.UNREVIEWED)).isEmpty())
    }

    @Test
    fun `a jar that registers a discovery listener or class orderer is offered editedTestClassStrict, and yoriwake's own filter is not`() {
        val jar = File(root, "hooks.jar")
        java.util.zip.ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("META-INF/services/org.junit.platform.launcher.LauncherSessionListener"))
            zip.write("# a comment\ncom.acme.Session\n".toByteArray())
            zip.putNextEntry(java.util.zip.ZipEntry("META-INF/services/org.junit.platform.launcher.PostDiscoveryFilter"))
            zip.write("io.github.zeuspizza.yoriwake.agent.platform.SelectionFilter\n".toByteArray())
            zip.putNextEntry(java.util.zip.ZipEntry("junit-platform.properties"))
            zip.write("junit.jupiter.testclass.order.default=com.acme.Orderer\n".toByteArray())
            zip.putNextEntry(java.util.zip.ZipEntry("org/testcontainers/containers/GenericContainer.class"))
            zip.write(byteArrayOf(0))
        }
        // A directory entry too, such as a module's own resources, with a file that does not parse.
        val resources = File(root, "resources").apply { mkdirs() }
        File(resources, "META-INF/services").mkdirs()
        File(resources, "META-INF/services/org.junit.platform.launcher.LauncherDiscoveryListener").writeText("com.acme.Listener\n")
        File(resources, "junit-platform.properties").writeText("bad=\\u00zz\n")
        val scan = DoctorScan.scan(listOf(jar, resources))
        assertEquals(
            listOf(
                "hooks.jar registers com.acme.Session as a LauncherSessionListener", "hooks.jar sets com.acme.Orderer as the class orderer",
                "resources registers com.acme.Listener as a LauncherDiscoveryListener",
            ),
            scan.discoveryHooks,
        )
        assertTrue(scan.testcontainers)
        assertEquals(emptyList(), scan.unread)
        val offered = closes(facts(emptyList()).copy(scan = scan)).single { it.setting == SettingsCatalog.editedTestClassStrict.name }
        assertEquals("yoriwake { editedTestClassStrict = true }", offered.line)
        assertTrue(closes(facts(emptyList())).isEmpty())
    }

    @Test
    fun `a class naming another module's directory is offered otherModulesStrict, and other modules alone are not`() {
        val token = SettingsCatalog.otherModulesStrict.closes!!.token
        val modules = listOf("a", "b", "c", "d", "e", "f", "lib/core")
        val multi = facts(emptyList(), named = modules.toSet()).copy(hostEvidence = mapOf(token to modules))
        val offered = closes(multi).single()
        assertEquals("yoriwake { otherModulesStrict = true }", offered.line)
        assertTrue("a, b, c, d, e, and 2 more" in offered.details, offered.details.toString())
        assertTrue(closes(facts(emptyList()).copy(hostEvidence = mapOf(token to modules))).isEmpty(), "named by no class")
        assertTrue(closes(facts(emptyList())).isEmpty(), "a single module")
        assertTrue(closes(multi.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.otherModulesStrict.name to true)))).isEmpty())
    }

    @Test
    fun `a module of several with a test that runs whatever changed is offered secondEditStrict`() {
        val modules = mapOf("" to ":", "app" to ":app", "beta" to ":beta")
        val tracked = facts(listOf("beta/src/main/java/Max.java", "app/src/main/java/A.java"))
        val always = tracked.copy(moduleDirs = modules, runsWhateverChanged = { "T.t() runs whatever changed" })
        val offered = closes(always).single()
        assertEquals("yoriwake { secondEditStrict = true }", offered.line)
        assertTrue("T.t() runs whatever changed" in offered.details, "$offered")
        assertEquals(SettingsCatalog.secondEditStrict.closes!!.cost, offered.remedy, "the price")

        fun reading(vararg paths: String) = tracked.copy(moduleDirs = modules, mapReads = { paths.toList() })
        assertTrue("beta/src/main/java/Max.java" in closes(reading("beta/src/main/java/Max.java", "app/src/main/java/A.java")).single().details.last())
        assertTrue(closes(reading("app/src/main/java/A.java", "beta/notes.txt")).isEmpty(), "its own source, and a file each edit of which counts")

        assertTrue(closes(tracked.copy(moduleDirs = modules)).isEmpty(), "no such test")
        assertTrue(closes(always.copy(trackedDirs = listOf("app/src/main/java/A.java", "beta/build.gradle.kts"))).isEmpty(), "no source in another module")
        assertTrue(closes(always.copy(moduleDirs = mapOf("" to ":app"))).isEmpty(), "one module")
        assertTrue(closes(always.copy(host = Doctor.Host.MAVEN)).isEmpty())
        listOf(SettingsCatalog.secondEditStrict, SettingsCatalog.otherModulesStrict)
            .forEach { assertTrue(closes(always.copy(settings = SettingSnapshot(mapOf(it.name to true)))).isEmpty(), it.name) }
    }

    @Test
    fun `a task before the tests that gets another module's files late is offered otherModulesStrict`() {
        val token = SettingsCatalog.otherModulesStrict.closes!!.token
        val action = ":app:copied: Execute doFirst {} action, from class Build_gradle"
        fun late(inputs: DoctorGaps.LateInputs) = facts(emptyList()).copy(
            lateInputs = inputs, moduleDirs = mapOf("" to ":", "app" to ":app", "libs/beta" to ":beta"),
        )
        fun evidence(of: Doctor.TaskFacts) = DoctorGaps.task(of).evidence.getValue(token)
        val byAction = late(DoctorGaps.LateInputs(actions = listOf(action)))
        val byListener = late(DoctorGaps.LateInputs(modules = mapOf(":app:copied" to listOf(":beta"))))

        assertEquals("yoriwake { otherModulesStrict = true }", closes(byAction).single().line)
        assertTrue("doFirst" in evidence(byAction).sentence && action in evidence(byAction).details, "${evidence(byAction)}")
        assertEquals(listOf(DoctorGaps.UNTOLD_ROOT), evidence(byAction).roots, "the module the action reads is not known")
        assertTrue("whenReady" in evidence(byListener).sentence && ":app:copied may read :beta" in evidence(byListener).details, "${evidence(byListener)}")
        assertEquals(listOf("libs/beta"), evidence(byListener).roots)

        val named = facts(emptyList(), named = setOf("a")).copy(hostEvidence = mapOf(token to listOf("a")))
        val both = evidence(named.copy(lateInputs = byListener.lateInputs, moduleDirs = byListener.moduleDirs))
        assertEquals(listOf("a", "libs/beta"), both.roots)
        assertTrue("a" in both.details && ":app:copied may read :beta" in both.details, "$both")
        val unreadTasks = evidence(named.copy(lateInputs = DoctorGaps.LateInputs(unread = "no")))
        assertTrue("a" in unreadTasks.details && unreadTasks.details.any { it.endsWith("could not be checked: no") }, "$unreadTasks")
        val unreadClasses = byAction.copy(hostEvidence = named.hostEvidence, namedInClasses = { null })
        assertTrue(action in evidence(unreadClasses).details, "what was found counts though the classes cannot be read")

        assertTrue(closes(late(DoctorGaps.LateInputs())).isEmpty())
        val unread = DoctorGaps.task(late(DoctorGaps.LateInputs(unread = "no")))
        assertTrue(unread.closes.isEmpty() && unread.notChecked.size == 1, "${unread.notChecked}")
        val strict = SettingSnapshot(mapOf(SettingsCatalog.otherModulesStrict.name to true))
        assertTrue(closes(byAction.copy(settings = strict)).isEmpty())
    }

    @Test
    fun `on Maven only another module's POM and the files under its src are said to be left out`() {
        val token = SettingsCatalog.otherModulesStrict.closes!!.token
        fun found(host: Doctor.Host) =
            Doctor.task(facts(emptyList(), named = setOf("lib"), host = host).copy(hostEvidence = mapOf(token to listOf("lib"))), File(root, "map"))
        fun counted(host: Doctor.Host) = DoctorGaps.CONDITIONS.getValue(token)
            .matched(found(host).evidence.getValue(token), listOf("lib/README.md", "lib/pom.xml", "lib/src/main/java/A.java", "library/src/B.java"))

        val maven = found(Doctor.Host.MAVEN).closes.single()
        assertTrue("a change to that module's POM, or to a file under its `src/`, where" in maven.details.first(), maven.details.first())
        assertTrue("another module's POM, or a file under its `src/`, without naming" in maven.sentence, maven.sentence)
        assertEquals(listOf("lib/pom.xml", "lib/src/main/java/A.java"), counted(Doctor.Host.MAVEN))

        val gradle = found(Doctor.Host.GRADLE).closes.single()
        assertTrue("in and outside its `src/`" in gradle.details.first(), gradle.details.first())
        assertEquals(listOf("lib/README.md", "lib/pom.xml", "lib/src/main/java/A.java"), counted(Doctor.Host.GRADLE))
    }

    @Test
    fun `a committed IDE file the map records a read of is offered ideStateStrict, one no test read is not`() {
        val token = SettingsCatalog.ideStateStrict.closes!!.token
        val style = ".idea/codeStyles/Project.xml"
        val committed = facts(emptyList()).copy(hostEvidence = mapOf(token to listOf(style, "app.iml")))
        fun found(reads: List<String>?, facts: Doctor.TaskFacts = committed) = DoctorGaps.task(facts.copy(mapReads = { reads }))

        val offered = found(listOf(style, "config/x.xml")).closes.single()
        assertEquals("yoriwake { ideStateStrict = true }", offered.line)
        assertTrue(style in offered.details, offered.details.toString())
        assertEquals(listOf(style), found(listOf(".idea")).evidence.getValue(token).roots, "a directory above it read")
        assertTrue(found(listOf("config/x.xml")).closes.isEmpty(), "read by no test")
        assertTrue(found(listOf("*", style)).closes.isEmpty(), "every file read is no evidence")
        assertTrue(found(listOf(style), facts(emptyList())).closes.isEmpty(), "none committed")
        val set = committed.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.ideStateStrict.name to true)))
        assertTrue(found(listOf(style), set).closes.isEmpty())

        val unread = found(null)
        assertTrue(unread.closes.isEmpty())
        assertTrue(style in unread.notChecked.single().sentence, unread.notChecked.single().sentence)
        assertTrue(found(null, facts(emptyList())).notChecked.isEmpty())
    }

    @Test
    fun `the IDE files are told apart from the one path kept per directory`() {
        val tracked = DoctorGaps.tracked { listOf("app.iml", ".idea/a.xml", ".idea/b.xml", "src/A.java", "src/B.java") }!!
        assertEquals(listOf(".idea/a.xml", "src/A.java"), tracked.dirs)
        assertEquals(listOf("app.iml", ".idea/a.xml", ".idea/b.xml"), tracked.ideFiles)
    }

    @Test
    fun `the case of ideStateStrict comes up only in a commit that changed a file a test read`() {
        val condition = DoctorGaps.CONDITIONS.getValue(SettingsCatalog.ideStateStrict.closes!!.token)
        val evidence = DoctorGaps.Evidence("", roots = listOf(".idea/codeStyles/Project.xml"))
        assertEquals(
            listOf(".idea/codeStyles/Project.xml"),
            condition.matched(evidence, listOf(".idea/codeStyles/Project.xml", ".idea/misc.xml", "src/A.java")),
        )
    }

    private fun git(vararg arguments: String) = assertEquals(
        0,
        ProcessBuilder(listOf("git", "-c", "user.email=t@e.com", "-c", "user.name=t", "-c", "commit.gpgsign=false") + arguments)
            .directory(root).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(),
        arguments.joinToString(" "),
    )

    /** [paths] committed with `\n` under [attributes], then checked out under `core.autocrlf` as [autocrlf]. */
    private fun checkedOut(autocrlf: String, attributes: String, vararg paths: String) {
        git("init", "-q")
        git("config", "core.autocrlf", "false")
        file(".gitattributes", attributes)
        paths.forEach { file(it, "one\ntwo\n") }
        git("add", ".")
        git("commit", "-q", "-m", "base")
        git("config", "core.autocrlf", autocrlf)
        paths.forEach { File(root, it).delete() }
        git("checkout", "--", ".")
    }

    private fun converted(vararg roots: String) = DoctorGaps.convertedText(ChangeDetection.directRunner(root), roots.toList())

    @Test
    fun `the text git converts here is listed under the resource roots only, and none it pins or a build wrote`() {
        checkedOut(
            "true", "*.pin text eol=lf\n*.bin -text\n*.crlf text eol=crlf\n",
            "src/test/resources/expected.txt", "src/test/resources/a b/x.txt", "src/test/resources/x.pin", "src/test/resources/x.bin",
            "src/test/resources/x.crlf", "src/main/java/A.java",
        )
        file("src/test/resources/untracked.txt", "one\r\n")
        // Tracked, and saved by an editor with both line endings: git still sees no change in it.
        file("src/test/resources/a b/x.txt", "one\r\ntwo\n")
        file("src/test/resources/.gitattributes", "*.none text\n")
        git("add", "src/test/resources/.gitattributes")
        file("src/test/resources/.gitattributes", "*.none text\r\n")

        assertEquals(listOf("src/test/resources/a b/x.txt", "src/test/resources/expected.txt"), converted("src/test/resources", "src/missing"))
        assertEquals(emptyList(), converted(), "no root is not every file")
        assertTrue("src/main/java/A.java" in converted("")!!, "a resource root that is the build's root")
    }

    @Test
    fun `the resource directories are those whose files the classpath holds, as processed or in a jar`() {
        val dirs = mapOf("app" to ":app", "lib" to ":lib", "droid" to ":droid", "away" to ":away")
        val build = dirs.entries.associate { (dir, path) -> path to File(root, "$dir/build").absolutePath }
        val sets = listOf("app", "lib", "away").associate { dir ->
            ":$dir" to listOf("main", "test", "testFixtures").associateWith { listOf("$dir/src/$it/resources") }
        } + (":lib" to mapOf("main" to listOf("lib/res", "../outside"), "testFixtures" to listOf("lib/fixtures")))
        file("droid/src/commonMain/resources/x.txt")
        file("droid/src/main/java/A.java")
        fun of(vararg entries: String) = DoctorTask.resourceDirs(
            entries.map { File(root, it).absoluteFile }, root, dirs, build, sets, mapOf(File(root, "app/build/custom").absolutePath to "test"),
        )

        assertEquals(listOf("app/src/test/resources", "lib/res"), of("app/build/custom", "app/build/classes/java/test", "lib/build/libs/lib.jar"))
        assertEquals(listOf("app/src/main/resources"), of("app/build/libs/app-1.jar"), "its own main, as a suite takes it")
        assertEquals(listOf("lib/fixtures"), of("lib/build/libs/lib-1-test-fixtures.jar"))
        assertEquals(listOf("app/src/main/resources"), of("app/build/resources/main"))
        assertEquals(listOf("droid/src/commonMain/resources"), of("droid/build/libs/droid.jar"), "no source sets reported")
    }

    @Test
    fun `a checkout that converts nothing lists nothing, and git failing says so`() {
        checkedOut("false", "", "src/test/resources/expected.txt")

        assertEquals(emptyList(), converted("src/test/resources"))
        assertNull(DoctorGaps.convertedText({ null }, listOf("src/test/resources")))
    }

    @Test
    fun `a build that gives its test JVM options is offered jvmArgumentsStrict, by their names alone`() {
        assertEquals(
            listOf("-javaagent", "-XX:MaxHeapSize", "--add-opens", "-XX:+UseSerialGC", "JAVA_TOOL_OPTIONS"),
            DoctorGaps.jvmOptionsOf(
                listOf("-javaagent:/x/probe.jar=token=hunter2", "-XX:MaxHeapSize=1g", "--add-opens", "java.base/java.lang=ALL-UNNAMED", "-Da=b", "-XX:+UseSerialGC"),
                setOf("JAVA_TOOL_OPTIONS", "GRADLE_OPTS"),
            ),
        )
        assertTrue(DoctorGaps.jvmOptionsOf(listOf("-Da=b"), setOf("PATH")).isEmpty())
        val task = facts(emptyList()).copy(hostEvidence = mapOf(SettingsCatalog.jvmArgumentsStrict.closes!!.token to listOf("-Xmx")))
        val offered = DoctorGaps.task(task).closes.single { it.setting == "jvmArgumentsStrict" }
        assertEquals("yoriwake { jvmArgumentsStrict = true }", offered.line)
        assertTrue("-Xmx" in offered.details, "${offered.details}")
        val set = task.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.jvmArgumentsStrict.name to true)))
        assertTrue(DoctorGaps.task(set).closes.none { it.setting == "jvmArgumentsStrict" })
    }

    @Test
    fun `a test JVM that takes the machine's time zone is offered zoneAndLocaleStrict, one the build sets is not`() {
        val token = SettingsCatalog.zoneAndLocaleStrict.closes!!.token
        val offered = DoctorGaps.task(facts(emptyList()).copy(hostEvidence = mapOf(token to listOf("the time zone")))).closes.single()
        assertEquals("yoriwake { zoneAndLocaleStrict = true }", offered.line)
        assertTrue(offered.details.single().startsWith("the tests take the time zone of the machine"), "${offered.details}")
        assertTrue(DoctorGaps.task(facts(emptyList())).closes.isEmpty())

        val machine = MachineDefaults({ "UTC" }, { "en" })
        fun view(vararg arguments: String, environment: Map<String, String> = emptyMap()) =
            EnvironmentFingerprint.View("21", "v", null, "Linux", "amd64", arguments.toList(), environment, arguments = arguments.toList())
        assertEquals(listOf("the time zone", "the locale"), machine.taken(view()))
        assertEquals(emptyList(), machine.taken(view("-Duser.timezone=UTC", "-Duser.language=en", "-Duser.country=US")))
        assertEquals(listOf("the locale"), machine.taken(view("-Duser.timezone=UTC", "-Duser.language=en")))
        val gradles = view().copy(localeFrom = MachineDefaults.LocaleFrom.ARGUMENTS)
        assertEquals(listOf("the time zone"), machine.taken(gradles))
        assertEquals(emptyList(), machine.taken(gradles.copy(environment = mapOf("TZ" to "UTC"))))
    }

    @Test
    fun `a variable the map's tests read that nobody listed is offered environmentReadsStrict, by its name`() {
        val task = facts(emptyList()).copy(
            settings = SettingSnapshot(mapOf(SettingsCatalog.environmentInclude.name to listOf("CACHE_*"), SettingsCatalog.secretNames.name to listOf("PIN"))),
        )
        fun found(vararg reads: String) = DoctorGaps.task(task.copy(variableReads = { reads.toList() }))
        val offered = found("*", "DB_MODE", "CACHE_DIR", "TZ", "API_TOKEN", "PIN").closes.single()
        assertEquals("yoriwake { environmentReadsStrict = true }", offered.line)
        assertEquals("DB_MODE", offered.details.last())
        assertTrue(found("*", "CACHE_DIR", "TZ", "API_TOKEN", "PIN").closes.isEmpty())
        val unread = DoctorGaps.task(task.copy(variableReads = { null }))
        assertTrue(unread.closes.isEmpty())
        assertTrue("reads an environment variable" in unread.notChecked.single().sentence, "${unread.notChecked}")
    }

    @Test
    fun `a test task with an action before its tests is offered doFirstEnvironmentStrict, one with a later action is not`() {
        fun closes(action: String?, task: Doctor.TaskFacts = facts(emptyList())) = DoctorGaps.task(task.copy(untrustedAction = action)).closes
        val offered = closes("Execute doFirst {} action").single()
        assertEquals("yoriwake { doFirstEnvironmentStrict = true }", offered.line)
        assertTrue("`Execute doFirst {} action`" in offered.details.single(), "${offered.details}")
        assertTrue(closes("Execute doLast {} action").isEmpty())
        assertTrue(closes("Execute executeTests of the task type own.OwnTest, which overrides getClasspath").isEmpty())
        val forAType = closes("Execute executeTests of the task type own.OwnTest, which overrides executeTests").single()
        assertEquals(offered.line, forAType.line)
        assertTrue(forAType.remedy.orEmpty().startsWith("every selecting run of this task then runs every test, whatever its type sets"), "${forAType.remedy}")
        assertTrue("a value a doFirst action sets that differs" in offered.remedy.orEmpty(), "${offered.remedy}")
        assertTrue(closes(null).isEmpty())
        val set = facts(emptyList()).copy(settings = SettingSnapshot(mapOf(SettingsCatalog.doFirstEnvironmentStrict.name to true)))
        assertTrue(closes("Execute doFirst {} action", set).isEmpty())

        val listeners = mapOf(SettingsCatalog.doFirstEnvironmentStrict.closes!!.token to listOf("listener beforeSuite {}"))
        val listening = facts(emptyList()).copy(hostEvidence = listeners)
        val forAListener = closes(null, listening).single()
        assertEquals(offered.line, forAListener.line)
        assertEquals("listener beforeSuite {}", forAListener.details.last())
        assertTrue(forAListener.remedy.orEmpty().startsWith("a commit that changes a build file then runs every test"), "${forAListener.remedy}")
        assertEquals("listener beforeSuite {}", closes("Execute doFirst {} action", listening).single().details.last())
        assertTrue(closes("Execute doLast {} action", listening).single().details.last() == "listener beforeSuite {}")
        assertTrue(closes(null, set.copy(hostEvidence = listeners)).isEmpty())
    }

    @Test
    fun `a task whose resources git converts is offered lineEndingsStrict, and only until it is set`() {
        val expected = "src/test/resources/expected.txt"
        val task = facts(emptyList()).copy(convertedText = { listOf(expected) })
        val offered = closes(task).single()
        assertEquals("yoriwake { lineEndingsStrict = true }", offered.line)
        assertTrue(expected in offered.details, offered.details.toString())
        assertTrue("`\\r\\n`" in offered.details.first(), offered.details.first())
        assertTrue(closes(facts(emptyList())).isEmpty(), "nothing converted")
        val set = task.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.lineEndingsStrict.name to true)))
        assertTrue(closes(set).isEmpty())

        val unread = DoctorGaps.task(facts(emptyList()).copy(convertedText = { null }))
        assertTrue(unread.closes.isEmpty())
        assertTrue("line endings" in unread.notChecked.single().sentence, unread.notChecked.single().sentence)
    }

    @Test
    fun `a file under a build directory a test read by path is offered buildOutputStrict, and only until it is set`() {
        val fixture = "build/fixture/stamp.txt"
        val task = facts(emptyList()).copy(buildOutputReads = { listOf(fixture) })
        val offered = closes(task).single()
        assertEquals("yoriwake { buildOutputStrict = true }", offered.line)
        assertTrue(fixture in offered.details, offered.details.toString())
        assertTrue(closes(facts(emptyList())).isEmpty(), "none read")
        assertTrue(closes(task.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.buildOutputStrict.name to true)))).isEmpty())

        val unread = DoctorGaps.task(facts(emptyList()).copy(buildOutputReads = { null }))
        assertTrue(unread.closes.isEmpty())
        assertTrue("build directory" in unread.notChecked.single().sentence, unread.notChecked.single().sentence)
    }

    @Test
    fun `a mount or drive that shows a directory of the task's classpath is offered aliasReadsStrict, and only until it is set`() {
        val alias = "/mnt/res is build/resources/test"
        val task = facts(emptyList()).copy(innerAliases = { listOf(alias) })
        val offered = closes(task).single()
        assertEquals("yoriwake { aliasReadsStrict = true }", offered.line)
        assertTrue(alias in offered.details, offered.details.toString())
        assertTrue(closes(facts(emptyList())).isEmpty(), "none on this machine")
        assertTrue(closes(task.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.aliasReadsStrict.name to true)))).isEmpty())
    }

    @Test
    fun `a test class that asks after a class file is offered attributeReadsStrict, and only until it is set`() {
        val task = facts(emptyList()).copy(attributeQueries = { listOf("dev.acme.SizeTest") })
        val offered = closes(task).single()
        assertEquals("yoriwake { attributeReadsStrict = true }", offered.line)
        assertTrue("dev.acme.SizeTest" in offered.details, offered.details.toString())
        assertTrue(closes(facts(emptyList())).isEmpty())
        assertTrue(closes(task.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.attributeReadsStrict.name to true)))).isEmpty())
        assertTrue(Doctor.task(facts(emptyList()).copy(attributeQueries = { null }), File(root, "none")).findings.any { "size or existence" in it.sentence })
    }

    @Test
    fun `a map whose test JVMs were let into the JDK's internals is offered jdkInternalsStrict, and only until it is set`() {
        val map = File(root, "map").apply { mkdirs() }
        File(map, io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder.JDK_INTERNALS_FILE).writeText(
            "run/worker-1\tdev.acme.BTest\tjava.lang.ClassLoader.findClass\nrun/worker-1\tdev.acme.BTest\tjava.lang.Class.forName0\n" +
                (1..5).joinToString("") { "run/worker-2\tdev.acme.C${it}Test\tjava.lang.Class.forName0\n" },
        )
        val reached = io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder.jdkInternalsReached(map)
        val task = facts(emptyList()).copy(jdkInternals = { reached })
        val offered = closes(task).single()
        assertEquals("yoriwake { jdkInternalsStrict = true }", offered.line)
        assertTrue("java.lang.Class.forName0 (in dev.acme.BTest, or before it)" in offered.details, offered.details.toString())
        assertTrue("and 1 more test classes" in offered.details, offered.details.toString())
        assertTrue(io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder.jdkInternalsReached(File(root, "none"))!!.isEmpty())
        assertTrue(closes(task.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.jdkInternalsStrict.name to true)))).isEmpty())
    }

    @Test
    fun `a map recorded before the JDK's internals were is said not to tell`() {
        val map = File(root, "map").apply { mkdirs() }
        File(map, io.github.zeuspizza.yoriwake.agent.contract.AgentContract.COVERAGE_FILE).writeText("")
        fun reached() = io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder.jdkInternalsReached(map)
        fun unread() = Doctor.task(facts(emptyList()).copy(jdkInternals = ::reached), File(root, "none")).findings
            .filter { "library-loading internals could not be checked" in it.sentence }

        assertNull(reached())
        assertEquals(Doctor.Token.NOT_CHECKED.token, unread().single().token)
        File(map, io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder.JDK_INTERNALS_FILE).writeText("")
        assertEquals(emptyList(), reached())
        assertTrue(unread().isEmpty(), "none was let in")
    }

    @Test
    fun `strict is named by the first task that offers two settings it covers, whatever another task printed`() {
        val both = nodeProject() + nestedBuild()
        fun task(name: String, tracked: List<String>) =
            Doctor.task(facts(tracked, named = setOf("node")).copy(taskPath = name), File(root, "map"))
        fun strict(lines: List<String>) = lines.filter { "yoriwake.strict=true" in it }.joinToString("\n")

        val console = DoctorConsole()
        assertEquals("", strict(console.lines(task(":a:test", nodeProject()))), "one setting")
        val said = strict(console.lines(task(":b:test", both)))
        assertTrue("Or set yoriwake.strict=true" in said && "it turns on `pathIgnoreDefaults` and `pathIgnoreNodeStrict`" in said, said)
        assertEquals("", strict(console.lines(task(":c:test", both))), "named already")

        val apart = DoctorConsole()
        apart.lines(task(":a:test", nodeProject()))
        apart.lines(task(":b:test", nestedBuild()))
        val alone = apart.lines(task(":c:test", both))
        assertTrue("    Set yoriwake.strict=true" in strict(alone), strict(alone))
        assertTrue(alone.none { "closes a gap: " in it }, alone.toString())
    }

    @Test
    fun `strict is named once in the block when it offers two settings it covers, on each host`() {
        val both = nodeProject() + nestedBuild()
        val gradle = Doctor.task(facts(both, named = setOf("node")), File(root, "map"))
        assertEquals("yoriwake.strict=true in the root gradle.properties (an included build reads its own)", gradle.strict)
        val text = Doctor.lines(gradle).joinToString("\n")
        assertEquals(1, Regex("Or set yoriwake.strict=true").findAll(text).count(), text)
        assertTrue("it turns on `pathIgnoreDefaults` and `pathIgnoreNodeStrict` where the build does not set them itself" in text, text)
        assertTrue(text.indexOf(CLOSES_HEADING) < text.indexOf("Or set") && text.indexOf("Or set") < text.indexOf("closes a gap"), text)
        val maven = Doctor.task(facts(both, named = setOf("node"), host = Doctor.Host.MAVEN), File(root, "map"))
        assertTrue("Or set <strict>true</strict>" in Doctor.lines(maven).joinToString("\n"))

        assertNull(Doctor.task(facts(nodeProject(), named = setOf("node")), File(root, "map")).strict, "one covered setting")
        val strict = Doctor.task(
            facts(both, named = setOf("node"), settings = mapOf("pathIgnoreNodeStrict" to true, "pathIgnoreDefaults" to false)),
            File(root, "map"),
        )
        assertTrue(strict.closes.isEmpty() && strict.strict == null, strict.toString())
    }

    @Test
    fun `the root file names strict once two tasks offer two settings it covers, and not for one`() {
        val file = File(root, "strict.json")
        val rootFile = DoctorReplay.RootFile(file)
        rootFile.write(DoctorReplay.Section(DoctorReplay.State.NO_TABLE, emptyList()))
        rootFile.add(":a:test", closes(facts(nodeProject(), named = setOf("node"))))
        assertTrue("\"strict\": null" in file.readText(), file.readText())
        rootFile.add(":b:test", closes(facts(nestedBuild())))
        val text = file.readText()
        assertTrue(
            "\"strict\": {\"line\": \"yoriwake.strict=true\", \"place\": \"the root gradle.properties (an included build " +
                "reads its own)\", \"covers\": [\"pathIgnoreNodeStrict\", \"pathIgnoreDefaults\"]}" in text,
            text,
        )
        val maven = File(root, "maven.json")
        DoctorReplay.RootFile(maven, host = Doctor.Host.MAVEN).apply {
            write(DoctorReplay.Section(DoctorReplay.State.NO_TABLE, emptyList()))
            add(":a:test", closes(facts(nodeProject() + nestedBuild(), named = setOf("node"), host = Doctor.Host.MAVEN)))
        }
        assertTrue("<strict>true</strict>" in maven.readText(), maven.readText())
    }

    @Test
    fun `a task whose test JVM starts with another Java agent is offered javaAgentStrict, and only until it is set`() {
        val task = facts(emptyList()).copy(
            hostEvidence = mapOf(SettingsCatalog.javaAgentStrict.closes!!.token to listOf("mockito-core-5.14.2.jar")),
        )
        val offered = closes(task).single()
        assertEquals("yoriwake { javaAgentStrict = true }", offered.line)
        assertTrue("mockito-core-5.14.2.jar" in offered.details, offered.details.toString())
        assertTrue(closes(facts(emptyList())).isEmpty(), "no other agent")
        val unnamed = task.copy(hostEvidence = mapOf(SettingsCatalog.javaAgentStrict.closes!!.token to listOf("(no jar named)")))
        assertTrue(closes(unnamed).isEmpty(), "a jar only a later build phase names")
        assertTrue(closes(task.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.javaAgentStrict.name to true)))).isEmpty())
    }

    @Test
    fun `a Platform task whose build switches yoriwake's listener off is offered nestedLauncherStrict, and only until it is set`() {
        val task = facts(emptyList()).copy(
            hostEvidence = mapOf(SettingsCatalog.nestedLauncherStrict.closes!!.token to listOf("the system property x=*")),
        )
        val offered = closes(task).single()
        assertEquals("yoriwake { nestedLauncherStrict = true }", offered.line)
        assertTrue("the system property x=*" in offered.details, offered.details.toString())
        assertTrue(closes(facts(emptyList())).isEmpty(), "nothing switched off")
        assertTrue(closes(task.copy(framework = Audit.TaskFacts.JUNIT4)).isEmpty(), "no Platform listener there")
        assertTrue(closes(task.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.nestedLauncherStrict.name to true)))).isEmpty())
    }

    @Test
    fun `a task whose actions the build wraps is offered wrappedActionsStrict on Gradle, and only until it is set`() {
        val task = facts(emptyList()).copy(
            hostEvidence = mapOf(SettingsCatalog.wrappedActionsStrict.closes!!.token to listOf("the test task's actions are wrapped")),
        )
        val offered = closes(task).single()
        assertEquals("yoriwake { wrappedActionsStrict = true }", offered.line)
        assertTrue("wraps the test task's actions" in offered.details.first(), offered.details.toString())
        assertTrue(closes(facts(emptyList())).isEmpty(), "actions left as they are")
        assertTrue(closes(task.copy(settings = SettingSnapshot(mapOf(SettingsCatalog.wrappedActionsStrict.name to true)))).isEmpty())
    }
}
