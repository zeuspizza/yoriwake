package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.CommitWindow
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorFeatures
import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import io.github.zeuspizza.yoriwake.gradle.report.TrialReport
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DoctorFeaturesTest {

    @TempDir
    lateinit var root: File

    private fun file(path: String, text: String = "") = File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun declaration(moduleDirs: List<String> = listOf(""), sourceDirs: List<String> = listOf("src/main/java", "src/test/java")) =
        PathIgnore.Declaration(
            emptyList(), root, sourceDirs, emptyList(), emptySet(), PathIgnore.DEFAULTS,
            moduleDirs = moduleDirs, includedBuildDirs = emptyList(),
        )

    private fun window(vararg commits: List<String>) =
        CommitWindow.Window(commits.mapIndexed { i, paths -> CommitWindow.Commit("c$i", paths) }, replay = false, asked = CommitWindow.FALLBACK)

    private fun facts(
        window: CommitWindow.Window?,
        moduleDirs: Map<String, String> = mapOf("" to ":", "a" to ":a", "b" to ":b"),
        present: Set<String> = setOf(":a"),
        action: String? = null,
        settings: Map<String, Any?> = emptyMap(),
        taskPath: String = ":a:test",
    ) = Doctor.TaskFacts(
        taskPath = taskPath, captureTask = "test", scopeRefusal = null, testJava = 21,
        framework = Audit.TaskFacts.PLATFORM, parallelism = null, settings = SettingSnapshot(settings),
        scan = DoctorScan.Result(emptyList(), emptyList(), emptyList()), scanFailure = null, forcing = null,
        trackedEdits = null, forcingFailure = null,
        pathIgnore = declaration(moduleDirs.keys.toList(), listOf("a/src/main/java", "b/src/main/java")),
        window = window, moduleDirs = moduleDirs, presentModules = present, untrustedAction = action,
    )

    @Test
    fun `a Python tree outside the build is named with its kind and its share, documentation and sources are not`() {
        file("system-tests/pyproject.toml")
        val w = window(
            listOf("system-tests/test_api.py"), listOf("system-tests/test_api.py", "src/main/java/A.java"),
            listOf("system-tests/conftest.py"), listOf("README.md"), listOf("src/main/java/B.java"),
            listOf("docs/guide.md"), listOf("src/test/java/T.java"), listOf("build.gradle.kts"),
        )
        val found = DoctorFeatures.build(w, null, declaration()).single()
        assertEquals(Doctor.Token.OUTSIDE_BUILD_PATHS.token, found.token)
        assertEquals(Doctor.Severity.WIDENS, found.severity)
        assertTrue(found.sentence.startsWith("3 of 8 commits (last 8 commits; fewer than 50 in history) changed files outside"), found.sentence)
        assertEquals(listOf("`system-tests/` (a Python project): changed in 3 of 8 commits (last 8 commits; fewer than 50 in history)"), found.details)
    }

    @Test
    fun `a Node project the defaults leave out gives nothing`() {
        file("web-ui/package.json", "{}")
        assertEquals(emptyList(), DoctorFeatures.build(window(listOf("web-ui/src/a.js"), listOf("web-ui/package.json")), null, declaration()))
    }

    @Test
    fun `at most five trees are named, widest first, the rest counted`() {
        val trees = listOf("t1", "t2", "t3", "t4", "t5", "t6")
        val commits = trees.mapIndexed { i, t -> List(i + 1) { "$t/x$it.sh" } } + listOf(listOf("t6/y.sh"))
        val found = DoctorFeatures.build(window(*commits.toTypedArray()), null, declaration()).single()
        assertEquals(6, found.details.size)
        assertTrue(found.details.first().startsWith("`t6/` (files): changed in 2 of 7"), found.details.first())
        assertEquals("and 1 more tree", found.details.last())
    }

    @Test
    fun `a path in a module's scripts groups under it, a root file under the root's files`() {
        val d = declaration(listOf("", "module-a"))
        assertEquals("module-a/scripts/", DoctorFeatures.group("module-a/scripts/x.sh", d))
        assertEquals("*", DoctorFeatures.group("Dockerfile", d))
        assertEquals("module-a/*", DoctorFeatures.group("module-a/run.sh", d))
        val found = DoctorFeatures.build(window(listOf("Dockerfile"), listOf("README.md")), null, d).single()
        assertEquals(listOf("files at the root: changed in 1 of 2 commits (last 2 commits; fewer than 50 in history)"), found.details)
    }

    @Test
    fun `a tree in a project's own directory runs the tests of the tasks that reach it on Gradle, every test on Maven`() {
        val d = declaration(listOf("", "tools"))
        fun said(path: String, host: Doctor.Host) = DoctorFeatures.build(window(listOf(path), listOf("README.md")), null, d, host).single().sentence
        val everyTest = "a change there runs every test"
        assertTrue(said("tools/scripts/x.py", Doctor.Host.GRADLE).endsWith("$everyTest, and one in a project's own directory those of each test task that can reach the project or the file"))
        assertTrue(said("scripts/x.py", Doctor.Host.GRADLE).endsWith(everyTest))
        assertTrue(said("tools/scripts/x.py", Doctor.Host.MAVEN).endsWith(everyTest))
    }

    @Test
    fun `one commit or no window gives nothing, a window git could not list or no declaration one not-checked`() {
        assertEquals(emptyList(), DoctorFeatures.build(window(listOf("ci/run.sh")), null, declaration()))
        assertEquals(emptyList(), DoctorFeatures.build(null, null, declaration()))
        val undeclared = DoctorFeatures.build(window(listOf("ci/run.sh"), listOf("ci/a.sh")), null, null).single()
        assertEquals(Doctor.Token.NOT_CHECKED.token, undeclared.token)
        val unread = DoctorFeatures.build(null, "git could not list them", declaration()).single()
        assertEquals(Doctor.Token.NOT_CHECKED.token, unread.token)
    }

    @Test
    fun `commits wholly in a module off the classpath are counted up to, for that task only`() {
        val w = window(
            listOf("b/src/main/java/B.java"), listOf("b/src/main/java/C.java", "README.md"),
            listOf("a/src/main/java/A.java", "b/src/main/java/B.java"), listOf("README.md"),
            listOf("a/src/main/java/A.java"),
        )
        val forA = Doctor.task(facts(w), File(root, "map")).findings.single { it.token == Doctor.Token.COMMITS_OUTSIDE_CLASSPATH.token }
        assertEquals(
            "up to 2 of 5 commits (last 5 commits; fewer than 50 in history) change only modules :a:test does not run with; " +
                "selection can skip the task on those",
            forA.sentence,
        )
        val forB = Doctor.task(facts(w, present = setOf(":a", ":b"), taskPath = ":b:test"), File(root, "map")).findings
        assertTrue(forB.none { it.token == Doctor.Token.COMMITS_OUTSIDE_CLASSPATH.token })
    }

    @Test
    fun `with otherModulesStrict on, or the classpath untold, no classpath share`() {
        val w = window(listOf("b/src/main/java/B.java"), listOf("b/src/main/java/C.java"))
        val strict = Doctor.task(facts(w, settings = mapOf(SettingsCatalog.otherModulesStrict.name to true)), File(root, "map")).findings
        assertTrue(strict.none { it.token == Doctor.Token.COMMITS_OUTSIDE_CLASSPATH.token })
        val untold = Doctor.task(facts(w, present = emptySet()), File(root, "map")).findings
        assertTrue(untold.none { it.token == Doctor.Token.COMMITS_OUTSIDE_CLASSPATH.token })
    }

    @Test
    fun `an untrusted action is named with the build-file commits, even none`() {
        val w = window(listOf("build.gradle.kts"), listOf("a/build.gradle.kts", "a/src/main/java/A.java"), listOf("a/src/main/java/A.java"))
        val found = Doctor.task(facts(w, action = "Execute doFirst {} action"), File(root, "map")).findings
            .single { it.token == Doctor.Token.UNTRUSTED_TEST_ACTION.token }
        assertTrue(found.sentence.contains("(`Execute doFirst {} action`)"), found.sentence)
        assertTrue(found.sentence.endsWith("up to 2 of 3 commits (last 3 commits; fewer than 50 in history) changed one"), found.sentence)
        val none = Doctor.task(facts(window(listOf("a/src/main/java/A.java"), listOf("README.md")), action = "x"), File(root, "map")).findings
            .single { it.token == Doctor.Token.UNTRUSTED_TEST_ACTION.token }
        assertTrue(none.sentence.endsWith("up to 0 of 2 commits (last 2 commits; fewer than 50 in history) changed one"), none.sentence)
        assertTrue(Doctor.task(facts(w), File(root, "map")).findings.none { it.token == Doctor.Token.UNTRUSTED_TEST_ACTION.token })
    }

    @Test
    fun `the new task findings leave a trial verdict as it was`() {
        val w = window(listOf("b/src/main/java/B.java"), listOf("build.gradle.kts"))
        val withFeatures = Doctor.task(facts(w, action = "x"), File(root, "map")).findings
        val without = Doctor.task(facts(null), File(root, "map")).findings
        assertTrue(withFeatures.size > without.size)
        fun verdict(found: List<Doctor.Finding>) = TrialReport.doctorDecline(found.map { it.token to it.severity.token })
        assertEquals(verdict(without), verdict(withFeatures))
    }

    @Test
    fun `the window reads each commit's paths against its first parent, newest first`() {
        val git = ChangeDetection.directRunner(root)
        fun run(vararg args: String) = ProcessBuilder(listOf("git") + args).directory(root).redirectErrorStream(true).start().waitFor()
        run("init", "-q", "-b", "main")
        run("config", "user.email", "t@example.com"); run("config", "user.name", "t")
        file("a.txt", "1"); run("add", "."); run("commit", "-qm", "one")
        run("checkout", "-qb", "side"); file("b.txt", "1"); run("add", "."); run("commit", "-qm", "side")
        run("checkout", "-q", "main"); file("c.txt", "1"); run("add", "."); run("commit", "-qm", "two")
        run("merge", "-q", "--no-ff", "-m", "merge", "side")
        run("mv", "a.txt", "d.txt"); run("commit", "-qm", "rename")
        file("docs/\u00e9t\u00e9.md", "1"); run("add", "."); run("commit", "-qm", "accented")
        val w = CommitWindow.read(git)!!
        assertEquals(5, w.size)
        assertEquals(
            listOf(listOf("docs/\u00e9t\u00e9.md"), listOf("a.txt", "d.txt"), listOf("b.txt"), listOf("c.txt"), listOf("a.txt")),
            w.commits.map { it.paths.sorted() },
        )
        assertEquals("last 5 commits; fewer than 50 in history", w.label)
        val head = git.run(listOf("rev-parse", "HEAD~2"))!!.single()
        val replay = CommitWindow.read(git, head, 2)!!
        assertEquals(listOf(listOf("b.txt"), listOf("c.txt")), replay.commits.map { it.paths })
        assertEquals("replay window", replay.label)
        assertNull(CommitWindow.read(ChangeDetection.Runner { null }))
    }
}
