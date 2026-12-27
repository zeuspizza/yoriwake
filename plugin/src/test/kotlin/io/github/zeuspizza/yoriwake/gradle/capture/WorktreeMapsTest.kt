package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.WorktreeMaps.Result
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which map of another git worktree a new one may start from, over real repositories: a copy that is whole, of a
 * finished recording, whose every fact holds here too. Anything else leaves the worktree as it was.
 */
class WorktreeMapsTest {

    @TempDir
    lateinit var dir: File

    private val main by lazy { File(dir, "main checkout").apply { mkdirs() } }
    private val place = MachineDefaults({ "Europe/Vienna" }, { "de-AT" }, { mapOf("os.version" to "27.0", "user.name" to "dev", "user.home" to "/home/dev") })
    private val task = ":test"

    @BeforeEach
    fun repository() {
        git(main, "init", "--initial-branch=main")
        File(main, ".gitignore").writeText("build/\n.gradle/\n*.local\nwork/\n.claude/\n")
        File(main, "src/A.java").apply { parentFile.mkdirs() }.writeText("class A {}\n")
        commit(main, "a")
    }

    private fun git(at: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false", "-c", "protocol.file.allow=always") + args)
            .directory(at).redirectErrorStream(true)
            // The machine's own settings would convert line endings or hide files.
            .apply { environment()["GIT_CONFIG_GLOBAL"] = if (File.separatorChar == '\\') "NUL" else "/dev/null"; environment()["GIT_CONFIG_NOSYSTEM"] = "1" }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "git ${args.joinToString(" ")}: $output")
        return output.trim()
    }

    private fun commit(at: File, message: String): String {
        git(at, "add", "."); git(at, "commit", "-q", "-m", message)
        return git(at, "rev-parse", "HEAD")
    }

    private fun worktree(name: String, at: File = File(dir, name)): File = at.also { git(main, "worktree", "add", "-q", "-b", name, it.path) }

    private fun view() = EnvironmentFingerprint.View("21.0.8+9", "Temurin", null, "Linux", "amd64", listOf("-Dfeature.x=on"), mapOf("LANG" to "C"))

    private open inner class Host(override val rootDir: File) : WorktreeMaps.Host {
        override fun mapIn(top: File, linked: Boolean) = MapLocation.forTask(File(top, ".gradle"), task)
        override val mapDir = mapIn(rootDir, true)
        override val excluded: Collection<String> = listOf("build")
        override fun environment() = view() to rules(rootDir)
        override fun ownClasses(): Pair<Collection<File>, Collection<File>> = listOf(classes(rootDir)) to emptyList()
        override val workingDir = rootDir
        override val runsTests = false
        override fun leavesOutNested(source: File, path: String, copy: File) = false
        override val testWrittenPathsUnread = false
    }

    private fun rules(root: File) = EnvironmentFingerprint.Rules(emptyList(), emptyList(), root.path, "/gradle", "/home/dev", "27.0")

    /** One class of the build's own, which names nothing outside the worktree. */
    private fun classes(root: File) = File(root, "build/classes").apply {
        mkdirs()
        val name = WorktreeMapsTest::class.java.name.replace('.', '/') + "\$Fixture.class"
        File(this, "Fixture.class").writeBytes(WorktreeMapsTest::class.java.classLoader.getResourceAsStream(name)!!.use { it.readBytes() })
    }

    private class Fixture

    /** A finished map of [root]'s tests at its HEAD; [reads] are the files its JVM opened. */
    private fun recorded(root: File, reads: List<String> = emptyList(), machine: MachineDefaults = place): File {
        val map = MapLocation.forTask(File(root, ".gradle"), task)
        map.deleteRecursively()
        map.mkdirs()
        val jvm = "run/worker-1"
        val test = "dev.T#t"
        File(map, AgentContract.COVERAGE_FILE).writeText("SUCCESSFUL\t1\tdev.T\t$test\n")
        for (table in listOf(AgentContract.FIRST_TOUCH_FILE, AgentContract.NAMED_TOUCH_FILE)) File(map, table).writeText("")
        File(map, AgentContract.POSITIONS_FILE).writeText(Tsv.join(jvm, "1", test) + "\n")
        File(map, AgentContract.RESOURCE_TOUCH_FILE).writeText(
            Tsv.join(jvm, "0", AgentContract.RESOURCE_RECORDED, "sources") + "\n" + reads.joinToString("") { Tsv.join(jvm, "1", AgentContract.RESOURCE_READ, it) + "\n" }
        )
        EnvironmentFingerprint.writePending(map, view(), rules(root), machine = machine)
        EnvironmentFingerprint.write(map, emptyList(), listOf(jvm), EnvironmentFingerprint.readPending(map))
        File(map, EnvironmentFingerprint.PENDING_FILE).delete()
        File(map, CoverageDecoder.CAPTURE_COMMIT_FILE).writeText(git(root, "rev-parse", "HEAD") + "\n")
        File(map, WorkingTree.SNAPSHOT_FILE).writeText(WorkingTree.startSnapshot(root, WorkingTree.listing(root, listOf("build"))!!, null))
        Schedule.record(map, fullRun = true)
        Schedule.record(map, fullRun = false)
        File(map, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        MapProvenance.writeDigest(map)
        return map
    }

    private fun fetch(host: WorktreeMaps.Host, machine: MachineDefaults = place, variables: Map<String, String> = emptyMap(), step: (String) -> Unit = {}) =
        WorktreeMaps.fetch(host, variables::get, machine, step)

    /** Refused with [result], a reason that holds [words], and nothing left here but the outcome's own file. */
    private fun refused(result: Result, words: String, host: WorktreeMaps.Host, machine: MachineDefaults = place, step: (String) -> Unit = {}) {
        val outcome = fetch(host, machine, step = step)
        assertEquals(result, outcome.result, outcome.reason)
        assertContains(outcome.reason, words)
        assertFalse(host.mapDir.exists(), "a map was installed: ${host.mapDir.list()?.toList()}")
        assertContains(WorktreeMaps.resultFile(host.mapDir).readText(), "\"${result.token}\"")
        assertEquals(emptyList(), File(host.rootDir, ".gradle").list()!!.filter { it.startsWith("yoriwake-fetch-") })
    }

    private fun bytes(map: File) = map.walk().filter(File::isFile).associate { it.name to (it.readBytes().toList() to it.lastModified()) }

    @Test
    fun `a sibling's map is copied, and the sibling's stays as it is`() {
        val source = recorded(main)
        val before = bytes(source)
        val here = worktree("y")
        val host = Host(here)

        val outcome = fetch(host)

        assertEquals(Result.COPIED, outcome.result, outcome.reason)
        assertEquals(main.canonicalFile, outcome.source?.canonicalFile)
        assertEquals(git(main, "rev-parse", "HEAD"), outcome.commit)
        assertEquals("sha256 ${MapProvenance.digest(host.mapDir)}\n", File(host.mapDir, AgentContract.MAP_DIGEST_FILE).readText())
        assertEquals(before, bytes(source))
        // What a run there had counted goes on here.
        assertEquals("1\n", File(host.mapDir, Schedule.COUNT_FILE).readText())
        assertEquals(File(source, Schedule.TIME_FILE).readText(), File(host.mapDir, Schedule.TIME_FILE).readText())
        // A failure the sibling saw is in the coverage, which is copied as it is.
        assertEquals(File(source, AgentContract.COVERAGE_FILE).readText(), File(host.mapDir, AgentContract.COVERAGE_FILE).readText())
    }

    @Test
    fun `a map another build is recording is not copied`() {
        val source = recorded(main)
        val host = Host(worktree("y"))
        File(source, AgentContract.MAP_SCHEMA_VERSION_FILE).delete()
        refused(Result.WORKTREE_WRITING, "being written", host)

        recorded(main)
        val running = ChangeSetFile.running(source).apply { writeText("begun") }
        refused(Result.WORKTREE_WRITING, "a build runs these tests now", host)
        assertTrue(running.delete())
        assertEquals(Result.COPIED, fetch(host).result)
    }

    @Test
    fun `a map written while it is copied is not installed`() {
        val source = recorded(main)
        val host = Host(worktree("y"))
        // Before the file is copied, and after: the copy differs from the digest, or the source does.
        for (at in listOf("copy ${AgentContract.COVERAGE_FILE}", "copy ${AgentContract.SCOPE_FILE}", "copied")) {
            recorded(main)
            File(source, AgentContract.SCOPE_FILE).writeText("dev.demo\n")
            MapProvenance.writeDigest(source)
            refused(Result.WORKTREE_WRITING, "being written", host) { step -> if (step == at) File(source, AgentContract.COVERAGE_FILE).appendText("more\n") }
        }
        // A whole recording that ends in between: both digests are sound, and not the same.
        recorded(main)
        refused(Result.WORKTREE_WRITING, "being written", host) { step ->
            if (step == "copied") { File(source, AgentContract.COVERAGE_FILE).appendText("more\n"); MapProvenance.writeDigest(source) }
        }
        recorded(main)
        val outcome = fetch(host) { step -> if (step == "copy ${AgentContract.COVERAGE_FILE}") source.deleteRecursively() }
        assertTrue(outcome.result != Result.COPIED, outcome.reason)
        assertFalse(host.mapDir.exists())
    }

    @Test
    fun `a full run that has not finished there does not reset the schedule here`() {
        val source = recorded(main)
        File(source, Schedule.TIME_FILE).setLastModified(File(source, AgentContract.MAP_DIGEST_FILE).lastModified() + 60_000)
        val host = Host(worktree("y"))
        assertEquals(Result.COPIED, fetch(host).result)
        assertFalse(File(host.mapDir, Schedule.TIME_FILE).exists() || File(host.mapDir, Schedule.COUNT_FILE).exists())
        assertNotNull(Schedule.dueIn(host.mapDir, builds = 100, days = null))
    }

    @Test
    fun `a task that ran here before keeps what it left, and a report is nothing it left`() {
        recorded(main)
        val host = Host(worktree("y"))
        File(host.mapDir, "raw").mkdirs()
        val outcome = fetch(host)
        assertEquals(Result.LOCAL_KEPT, outcome.result)
        assertContains(outcome.reason, "has run here before (raw")
        assertEquals(listOf("raw"), host.mapDir.list()!!.toList())

        host.mapDir.deleteRecursively()
        WorktreeMaps.REPORTS.forEach { File(host.mapDir.apply { mkdirs() }, it).writeText("{}") }
        assertEquals(Result.COPIED, fetch(host).result)
        assertFalse(WorktreeMaps.REPORTS.any { File(host.mapDir, it).exists() })
    }

    @Test
    fun `a build that starts while the copy is put in place keeps its own files and no map`() {
        recorded(main)
        val host = Host(worktree("y"))
        val wrote = fetch(host) { step -> if (step == "cleared") File(host.mapDir.apply { mkdirs() }, "ran.marker").writeText("") }
        assertEquals(Result.LOCAL_KEPT, wrote.result, wrote.reason)
        assertEquals(listOf("ran.marker"), host.mapDir.list()!!.toList())
        host.mapDir.deleteRecursively()

        // It made the directory, which a rename replaces while it is empty, and tells of itself after.
        val made = fetch(host) { step ->
            if (step == "cleared") host.mapDir.mkdirs()
            if (step == "installed") ChangeSetFile.running(host.mapDir).writeText("begun")
        }
        assertEquals(Result.LOCAL_KEPT, made.result, made.reason)
        assertFalse(File(host.mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).exists() || File(host.mapDir, AgentContract.MAP_DIGEST_FILE).exists())
    }

    @Test
    fun `nothing is copied in CI, beside the tests, or without another worktree's map`() {
        val host = Host(worktree("y"))
        refused(Result.NO_WORKTREE_MAP, "there is no map of this task", host)
        val source = recorded(main)
        val ci = fetch(host, variables = mapOf("CI" to "true"))
        assertEquals(Result.IN_CI, ci.result)
        assertFalse(host.mapDir.exists())
        refused(Result.TESTS_IN_BUILD, "a build of its own", object : Host(host.rootDir) { override val runsTests = true })
        File(source, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION - 1}\n")
        refused(Result.NO_WORKTREE_MAP, "schema", host)
        val alone = Host(File(dir, "no repository").apply { mkdirs() })
        refused(Result.NO_WORKTREE_MAP, "in no git worktree", alone)
        recorded(main)
        assertEquals(Result.COPIED, fetch(host, variables = mapOf("CI" to "false")).result)
    }

    @Test
    fun `a map recorded elsewhere is not copied`() {
        recorded(main)
        val host = Host(worktree("y"))
        val container = MachineDefaults({ "Etc/UTC" }, { "de-AT" }, place.facts)
        refused(Result.ENVIRONMENT_DIFFERS, "time zone", host, container)
        refused(Result.ENVIRONMENT_DIFFERS, "sys:feature.x", object : Host(host.rootDir) {
            override fun environment() = view().copy(jvmArgs = listOf("-Dfeature.x=off")) to rules(rootDir)
        })
        refused(Result.ENVIRONMENT_UNKNOWN, "could not be read", object : Host(host.rootDir) {
            override fun environment(): Pair<EnvironmentFingerprint.View, EnvironmentFingerprint.Rules> = error("no launcher")
        })
        File(MapLocation.forTask(File(main, ".gradle"), task), EnvironmentFingerprint.SALT_FILE).delete()
        MapProvenance.writeDigest(MapLocation.forTask(File(main, ".gradle"), task))
        refused(Result.ENVIRONMENT_UNKNOWN, "no readable environment fingerprint", host)
    }

    @Test
    fun `the secret a map's place is kept under lies in the clone's git directory and in no map`() {
        val source = recorded(main)
        val here = worktree("y")
        val file = File(main, ".git/${CloneSecret.FILE}")
        val secret = file.readText().trim()
        assertEquals(64, secret.length)
        assertEquals("", git(main, "status", "--porcelain"))
        assertEquals(File(main, ".git").canonicalFile, MapLocation.commonGitDirectory(File(here, "src")))
        assertTrue(CloneSecret.read(main).contentEquals(CloneSecret.read(here)))
        assertTrue(source.walk().filter(File::isFile).none { secret in it.readText() })
        if (File.separatorChar == '/') {
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
        }
        // Another recording keeps it; without it, or with another clone's, nobody can say that the place is the same.
        recorded(main)
        assertEquals(secret, file.readText().trim())
        assertTrue(file.delete())
        refused(Result.ENVIRONMENT_UNKNOWN, "no secret of yoriwake's", Host(here))
        file.writeText("0".repeat(64))
        refused(Result.ENVIRONMENT_DIFFERS, "time zone", Host(here))
    }

    @Test
    fun `a map whose tests read git's own directory or a tool's file that is not here is not copied`() {
        val host = Host(worktree("y"))
        recorded(main, reads = listOf(".git/HEAD"))
        refused(Result.CHECKOUT_DIFFERS, ".git/HEAD", host)
        File(main, ".vscode/settings.json").apply { parentFile.mkdirs() }.writeText("{}")
        recorded(main, reads = listOf(".vscode/settings.json"))
        refused(Result.CHECKOUT_DIFFERS, ".vscode/settings.json", host)
        File(host.rootDir, ".vscode/settings.json").apply { parentFile.mkdirs() }.writeText("{}")
        recorded(main, reads = listOf(".vscode/settings.json", ".gradle/yoriwake-agent/yoriwake-agent.jar", "src/A.java"))
        assertEquals(Result.COPIED, fetch(host).result)
    }

    @Test
    fun `a build whose classes name a place outside the worktree gets no copy`() {
        recorded(main)
        val nested = Host(worktree("deep", File(dir, "deeper/deep")))
        fun naming(name: String, root: File = nested.rootDir) = object : Host(root) {
            override fun ownClasses(): Pair<Collection<File>, Collection<File>> {
                val texts = File(rootDir, "build/texts").apply { mkdirs() }
                File(texts, "T.class").writeBytes(classNaming(name))
                return listOf(texts) to emptyList()
            }
        }
        refused(Result.CHECKOUT_DIFFERS, "'.git'", naming(".git"))
        refused(Result.CHECKOUT_DIFFERS, "'../shared.txt'", naming("../shared.txt"))
        // Beside the main checkout the same file is found.
        assertEquals(Result.COPIED, fetch(naming("../shared.txt", worktree("beside"))).result)
        refused(Result.CHECKOUT_DIFFERS, "could not all be searched", object : Host(nested.rootDir) {
            override fun ownClasses(): Pair<Collection<File>, Collection<File>> = emptyList<File>() to emptyList()
        })
    }

    /** A class file of one text and nothing else that would load. */
    private fun classNaming(text: String): ByteArray = java.io.ByteArrayOutputStream().also { out ->
        java.io.DataOutputStream(out).run { writeInt(0xCAFEBABE.toInt()); writeInt(65); writeShort(2); writeByte(1); writeUTF(text) }
    }.toByteArray()

    @Test
    fun `a build below the top of its repository gets no copy`() {
        File(main, "backend").mkdirs()
        File(main, "backend/B.java").writeText("class B {}\n")
        commit(main, "b")
        val here = worktree("y")
        refused(Result.CHECKOUT_DIFFERS, "backend", Host(File(here, "backend")))
    }

    @Test
    fun `what git hides keeps a map from being copied`() {
        recorded(main)
        val host = Host(worktree("y"))
        git(main, "update-index", "--skip-worktree", "src/A.java")
        refused(Result.CHECKOUT_DIFFERS, "src/A.java is marked", host)
        git(main, "update-index", "--no-skip-worktree", "src/A.java")
        git(host.rootDir, "update-index", "--assume-unchanged", "src/A.java")
        refused(Result.CHECKOUT_DIFFERS, "src/A.java is marked", host)
        git(host.rootDir, "update-index", "--no-assume-unchanged", "src/A.java")
        assertEquals(Result.COPIED, fetch(host).result)
    }

    @Test
    fun `a file a filter wrote otherwise keeps a map from being copied, and an unfiltered one does not`() {
        // As Git LFS does: the same content to git, a pointer or the file itself in the worktree.
        git(main, "config", "filter.shout.clean", "tr A-Z a-z")
        git(main, "config", "filter.shout.smudge", "tr a-z A-Z")
        File(main, ".gitattributes").writeText("*.big filter=shout\n")
        File(main, "data.big").writeText("DATA\n")
        commit(main, "a filtered file")
        recorded(main)
        val host = Host(worktree("y"))
        assertEquals("DATA\n", File(host.rootDir, "data.big").readText())
        File(host.rootDir, "data.big").writeText("data\n")
        assertEquals("", git(host.rootDir, "diff", "--name-only"))
        refused(Result.CHECKOUT_DIFFERS, "data.big goes through a git filter", host)
        File(host.rootDir, "data.big").writeText("DATA\n")
        // The sibling moved on: what the capture's tests read is not there any more.
        File(main, "data.big").writeText("OTHER\n")
        commit(main, "another content")
        refused(Result.CHECKOUT_DIFFERS, "data.big goes through a git filter", host)
        // It changed since the capture here too, so it is in the change set.
        git(host.rootDir, "merge", "-q", "main")
        assertEquals(Result.COPIED, fetch(host).result)
    }

    @Test
    fun `line endings converted in one worktree alone keep a map whose tests read the file from being copied`() {
        recorded(main, reads = listOf("build/resources/A.java"))
        val host = Host(worktree("y"))
        File(host.rootDir, "src/A.java").writeText("class A {}\r\n")
        git(main, "config", "core.autocrlf", "input")
        git(host.rootDir, "add", "src/A.java")
        assertEquals("", git(host.rootDir, "diff", "HEAD", "--name-only"))
        refused(Result.CHECKOUT_DIFFERS, "the line endings src/A.java has here", host)
        recorded(main, reads = listOf(AgentContract.FIRST_TOUCH_ANY))
        refused(Result.CHECKOUT_DIFFERS, "the line endings src/A.java has here", host)
        // What is compiled from it is compared, and nothing else of it reaches a test.
        recorded(main, reads = listOf("src/B.java"))
        assertEquals(Result.COPIED, fetch(host).result)
    }

    @Test
    fun `a file written again since the recording is not known to be what its tests saw`() {
        git(main, "config", "filter.shout.clean", "tr A-Z a-z")
        git(main, "config", "filter.shout.smudge", "tr a-z A-Z")
        File(main, ".gitattributes").writeText("*.big filter=shout\n")
        File(main, "data.big").writeText("DATA\n")
        commit(main, "a filtered file")
        // As before `git lfs pull`: the tests saw a pointer.
        File(main, "data.big").writeText("data\n")
        recorded(main)
        Thread.sleep(20)
        File(main, "data.big").delete()
        git(main, "checkout", "--", "data.big")
        assertEquals("DATA\n", File(main, "data.big").readText())
        refused(Result.CHECKOUT_DIFFERS, "data.big goes through a git filter", Host(worktree("y")))
    }

    @Test
    fun `line endings are not known to be alike once the sibling edited a file a test read`() {
        git(main, "config", "core.autocrlf", "true")
        // Written with `\\n`, it stays so here, and a new worktree gets `\\r\\n`.
        recorded(main, reads = listOf("src/A.java"))
        File(main, "src/A.java").writeText("class A { int edited; }\n")
        refused(Result.CHECKOUT_DIFFERS, "the line endings src/A.java has here", Host(worktree("y")))
    }

    @Test
    fun `a file git marks with its id keeps a map from being copied`() {
        File(main, ".gitattributes").writeText("*.v ident\n")
        File(main, "version.v").writeText("\$" + "Id\$\n")
        commit(main, "an id")
        recorded(main)
        refused(Result.CHECKOUT_DIFFERS, "version.v goes through", Host(worktree("y")))
    }

    @Test
    fun `another worktree answers for itself in a build a git hook started`() {
        val here = worktree("y")
        git(main, "update-index", "--skip-worktree", "src/A.java")
        val hook = mapOf("GIT_DIR" to git(here, "rev-parse", "--absolute-git-dir"))
        val said = io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.rawGitIn(main, listOf("ls-files", "-v", "src/A.java"), hook)
        assertEquals("S src/A.java", said?.trim())
    }

    @Test
    fun `worktrees git writes files in by other rules share no map`() {
        // The system config of the machine may set core.autocrlf (Git for Windows does), so the repository sets it.
        git(main, "config", "core.autocrlf", "false")
        recorded(main)
        val host = Host(worktree("y"))
        git(main, "config", "extensions.worktreeConfig", "true")
        for ((name, value, was) in listOf(Triple("core.autocrlf", "input", "false"), Triple("core.eol", "crlf", ""))) {
            git(host.rootDir, "config", "--worktree", name, value)
            refused(Result.CHECKOUT_DIFFERS, "$name is '$was' in", host)
            git(host.rootDir, "config", "--worktree", "--unset", name)
        }
        assumeTrue(File.separatorChar == '/')
        git(host.rootDir, "config", "--worktree", "core.fileMode", "false")
        refused(Result.CHECKOUT_DIFFERS, "core.fileMode is off", host)
        git(host.rootDir, "config", "--worktree", "core.fileMode", "true")
        assertEquals(Result.COPIED, fetch(host).result)
    }

    @Test
    fun `worktrees that both convert line endings share a map, whatever the sibling edited since`() {
        git(main, "config", "core.autocrlf", "true")
        File(main, "src/A.java").delete()
        git(main, "checkout", "--", "src/A.java")
        recorded(main)
        val host = Host(worktree("y"))
        assertEquals("class A {}\r\n", File(host.rootDir, "src/A.java").readText())
        File(main, "src/A.java").writeText("class A { int edited; }\n")
        assertEquals(Result.COPIED, fetch(host).result)
    }

    @Test
    fun `a checked-out submodule keeps a map from being copied`() {
        val library = File(dir, "library").apply { mkdirs() }
        git(library, "init", "--initial-branch=main")
        File(library, "L.java").writeText("class L {}\n")
        commit(library, "l")
        git(main, "submodule", "add", "-q", library.path, "lib")
        commit(main, "a submodule")
        recorded(main)
        refused(Result.CHECKOUT_DIFFERS, "the submodule lib is checked out", Host(worktree("y")))
    }

    @Test
    fun `the copy judges each local file by its content and names those that differ`() {
        File(main, "kept.local").writeText("same")
        File(main, "gone.local").writeText("x")
        val source = recorded(main)
        val host = Host(worktree("y"))
        File(host.rootDir, "kept.local").writeText("same")

        val outcome = fetch(host)

        assertEquals(Result.COPIED, outcome.result, outcome.reason)
        assertContains(outcome.notes.joinToString("\n"), "1 local file(s) are not what the map's worktree held: gone.local")
        assertContains(outcome.notes.joinToString("\n"), "testWrittenPathsUnread")
        val then = assertNotNull(WorkingTree.parse(File(source, WorkingTree.SNAPSHOT_FILE).readText()))
        val now = assertNotNull(WorkingTree.parse(File(host.mapDir, WorkingTree.SNAPSHOT_FILE).readText()))
        assertEquals(then.takenMillis, now.takenMillis)
        assertEquals(then.entries.keys, now.entries.keys)
        for ((path, state) in now.entries) {
            val was = assertIs<WorkingTree.Present>(then.entries[path])
            assertEquals(was.sha, assertIs<WorkingTree.Present>(state).sha)
            assertFalse(state.stat == was.stat, "$path keeps the stat of the file in the other worktree")
        }
    }

    @Test
    fun `an empty directory of the source that is not here is a change`() {
        File(main, "work").mkdirs()
        File(main, "kept.local.d/inner").mkdirs()
        File(main, "kept.local.d/f.local").writeText("x")
        recorded(main)
        val host = Host(worktree("y"))
        val outcome = fetch(host)
        assertEquals(Result.COPIED, outcome.result, outcome.reason)
        val moved = assertIs<WorkingTree.Drift.Moved>(WorkingTree.drift(host.rootDir, host.mapDir, listOf("build"))).paths
        assertEquals(setOf("work/", "kept.local.d/inner/", "kept.local.d/f.local"), moved)
    }

    @Test
    fun `another worktree inside the source is dropped from the copy only where a run there leaves it out`() {
        val host = Host(worktree("foo", File(main, ".claude/worktrees/foo")))
        // Empty directories of the other worktree are its own.
        File(host.rootDir, "lib/target/generated").mkdirs()
        recorded(main)
        assertEquals(emptyList(), WorkingTree.emptyDirectories(main, listOf("build")) { io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.rawGitIn(main, it) })
        val path = ".claude/worktrees/foo/"
        assertContains(assertNotNull(WorkingTree.parse(File(host.mapIn(main, false), WorkingTree.SNAPSHOT_FILE).readText())).entries.keys, path)
        fun entries() = assertNotNull(WorkingTree.parse(File(host.mapDir, WorkingTree.SNAPSHOT_FILE).readText())).entries.keys

        assertEquals(Result.COPIED, fetch(host).result)
        assertContains(entries(), path)

        val leaves = object : Host(host.rootDir) { override fun leavesOutNested(source: File, path: String, copy: File) = true }
        host.mapDir.deleteRecursively()
        assertEquals(Result.COPIED, fetch(leaves).result)
        assertFalse(path in entries())

        // A test read a file there.
        for (read in listOf(".claude/worktrees/foo/src/A.java", ".claude", AgentContract.FIRST_TOUCH_ANY)) {
            recorded(main, reads = listOf(read))
            host.mapDir.deleteRecursively()
            assertEquals(Result.COPIED, fetch(leaves).result)
            assertContains(entries(), path, read)
        }
    }

    @Test
    fun `of several siblings the one whose local files are here is taken, and the next when it cannot be`() {
        File(main, "one.local").writeText("x")
        recorded(main)
        val near = worktree("near")
        val source = recorded(near)
        val host = Host(worktree("y"))
        assertEquals(near.canonicalFile, fetch(host).source?.canonicalFile)

        host.mapDir.deleteRecursively()
        File(source, AgentContract.COVERAGE_FILE).appendText("\n")
        assertEquals(main.canonicalFile, fetch(host).source?.canonicalFile)

        host.mapDir.deleteRecursively()
        File(host.mapIn(main, false), AgentContract.COVERAGE_FILE).appendText("torn\n")
        val neither = fetch(host)
        assertEquals(Result.WORKTREE_WRITING, neither.result)
        assertContains(neither.reason, near.name)
        assertContains(neither.reason, main.name)
    }

    @Test
    fun `a map directory that is a link is not another worktree's own`() {
        assumeTrue(File.separatorChar == '/')
        val source = recorded(main)
        val aside = File(dir, "aside")
        assertTrue(source.renameTo(aside))
        Files.createSymbolicLink(source.toPath(), aside.toPath())
        refused(Result.NO_WORKTREE_MAP, "a link", Host(worktree("y")))
        Files.delete(source.toPath())
        assertTrue(aside.renameTo(source))
        val coverage = File(source, AgentContract.COVERAGE_FILE)
        val elsewhere = File(dir, "coverage")
        assertTrue(coverage.renameTo(elsewhere))
        Files.createSymbolicLink(coverage.toPath(), elsewhere.toPath())
        refused(Result.NO_WORKTREE_MAP, "is no file", Host(File(dir, "y")))
    }

    @Test
    fun `a map no run could use is not copied`() {
        val source = recorded(main)
        File(source, AgentContract.COVERAGE_FILE).writeText("torn")
        MapProvenance.writeDigest(source)
        refused(Result.NO_WORKTREE_MAP, "cannot be used", Host(worktree("y")))
    }

    @Test
    fun `a commit git does not know keeps a map from being copied`() {
        val source = recorded(main)
        File(source, CoverageDecoder.CAPTURE_COMMIT_FILE).writeText("0123456789012345678901234567890123456789\n")
        MapProvenance.writeDigest(source)
        refused(Result.FAILED, "does not know the commit", Host(worktree("y")))
    }

    @Test
    fun `a copy a stopped fetch left is no map and is removed later`() {
        recorded(main)
        val host = Host(worktree("y"))
        val left = File(host.rootDir, ".gradle/yoriwake-fetch-${host.mapDir.name}-other-1").apply { mkdirs() }
        File(left, "coverage.tsv").writeText("x")
        left.setLastModified(System.currentTimeMillis() - 48L * 60 * 60 * 1000)
        assertEquals(Result.COPIED, fetch(host).result)
        assertFalse(left.exists())
    }

    @Test
    fun `the variables nobody compares are named`() {
        val source = recorded(main)
        File(source, AgentContract.ENV_READS_FILE).writeText("DB_PORT\n")
        MapProvenance.writeDigest(source)
        val notes = fetch(Host(worktree("y"))).notes.joinToString("\n")
        assertContains(notes, "read by the tests and not compared: DB_PORT")
        assertContains(notes, "environmentInclude")
        assertContains(notes, "environmentReadsStrict")
    }

    @Test
    fun `a run without a map is told of the command while another worktree has one and no fetch answered`() {
        val host = Host(worktree("y"))
        assertNull(WorktreeMaps.hint(host.rootDir, host.mapDir, "fetch it"))
        recorded(main)
        assertContains(assertNotNull(WorktreeMaps.hint(host.rootDir, host.mapDir, "fetch it")), "`fetch it` before the first test run")
        assertNull(WorktreeMaps.hint(main, host.mapIn(main, false), "fetch it"))
        // A build below the top, whose map lies where the root build's own does.
        val below = File(host.rootDir, "samples/demo").apply { mkdirs() }
        assertNull(WorktreeMaps.hint(below, host.mapIn(below, true), "fetch it"))
        fetch(object : Host(host.rootDir) { override val runsTests = true })
        assertNull(WorktreeMaps.hint(host.rootDir, host.mapDir, "fetch it"))
    }

    @Test
    fun `a linked worktree keeps its maps apart in a cache directory outside it`() {
        val here = worktree("y")
        val shared = File(dir, "cache")
        assertFalse(MapLocation.isLinkedWorktree(main))
        assertTrue(MapLocation.isLinkedWorktree(here))
        assertTrue(MapLocation.isLinkedWorktree(File(here, "src")))
        assertEquals(shared, MapLocation.homeFor(main, shared, linked = false))
        val own = MapLocation.homeFor(here, shared, linked = true)
        assertTrue(own.startsWith(shared) && own != shared)
        assertFalse(own == MapLocation.homeFor(worktree("z"), shared, linked = true))
        // The main checkout's own directory, handed to a linked worktree.
        assertFalse(MapLocation.homeFor(here, File(main, ".gradle"), linked = true) == File(main, ".gradle"))
        assertEquals(File(here, ".cache"), MapLocation.homeFor(here, File(here, ".cache"), linked = true))
    }
}
