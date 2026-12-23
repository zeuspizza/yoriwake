package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.makeReadable
import io.github.zeuspizza.yoriwake.gradle.makeUnreadable
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `selection.tsv`, the record a selecting run leaves of the tests that ran to an outcome. It exists
 * to let a later run leave those tests out, so every doubt about it removes it rather than writing it.
 */
class SelectionRecordTest {

    private val jvm = AgentContract.JVM_IDENTITY_PROPERTIES.split(",").associateWith { "value of $it" }

    private fun git(dir: File, vararg args: String): String {
        val process = ProcessBuilder("git", "-c", "user.email=t@example.com", "-c", "user.name=t", *args)
            .directory(dir).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), "git ${args.joinToString(" ")} failed: $output")
        return output.trim()
    }

    /** A repository with one commit, and a map directory beside it rather than inside it. */
    private fun repository(root: File): Pair<File, File> {
        val repo = File(root, "repo").apply { mkdirs() }
        git(repo, "init")
        git(repo, "commit", "--allow-empty", "-m", "base")
        return repo to File(root, "map").apply { mkdirs() }
    }

    private fun stamp(repo: File) = SelectionRecord.Stamp(
        commit = git(repo, "rev-parse", "HEAD"), clean = true, task = ":test", buildRoot = "",
        buildPath = ":", classpath = "c".repeat(64), configuration = "d".repeat(64),
    )

    private fun start(map: File, repo: File, token: String = "token-1", stamp: SelectionRecord.Stamp = stamp(repo)) =
        SelectionRecord.writeStart(map, SelectionRecord.Start(token, stamp))

    /** One test JVM's decision record, as the agent writes it. */
    private fun part(
        map: File,
        name: String,
        token: String?,
        rows: List<String>,
        ran: List<String> = rows,
        outcome: String = AgentContract.RUN_NARROWED,
        declaredRows: Int = rows.size,
        identity: Map<String, String> = jvm,
    ) {
        val lines = buildList {
            add("# test\tverdict\treason")
            add("#!${AgentContract.VERSION_NOTE}\t${AgentContract.DECISIONS_VERSION}")
            add("#!${AgentContract.ROWS_NOTE}\t$declaredRows")
            if (token != null) {
                add("#!${AgentContract.RUN_TOKEN_NOTE}\t$token")
                identity.forEach { (key, value) -> add("#!${AgentContract.JVM_NOTE_PREFIX}$key\t$value") }
            }
            add("#!${AgentContract.OUTCOME_NOTE}\t$outcome")
            rows.forEach { add("$it\tincluded\tREACHES_CHANGE") }
            ran.forEach { add("${AgentContract.RAN_LINE_PREFIX}$it\tSUCCESSFUL") }
        }
        File(map, "${AgentContract.DECISIONS_FILE}.$name${AgentContract.DECISIONS_PART_SUFFIX}")
            .writeText(lines.joinToString("\n", postfix = "\n"))
    }

    private fun record(map: File) = File(map, AgentContract.SELECTION_FILE)

    @Test
    fun `this run's parts are merged into one record of every test that ran, stamped`(@TempDir root: File) {
        val (repo, map) = repository(root)
        start(map, repo)
        part(map, "1-1", "token-1", listOf("a", "b"))
        part(map, "2-1", "token-1", listOf("c", "d"), ran = listOf("c"))

        val outcome = SelectionRecord.afterSelectingRun(map, repo, ranEverything = false)

        assertEquals(SelectionRecord.Outcome.Written(3), outcome)
        val read = SelectionRecord.read(record(map).readText())
        assertNull(read.failure())
        assertEquals(mapOf("a" to "SUCCESSFUL", "b" to "SUCCESSFUL", "c" to "SUCCESSFUL"), read.ran())
        assertEquals(stamp(repo), SelectionRecord.stampOf(read))
        assertEquals(jvm, SelectionRecord.identityOf(read))
        assertFalse(File(map, SelectionRecord.START_FILE).exists(), "the start reading outlived its decode")
    }

    @Test
    fun `a test JVM that wrote no part leaves its tests out, and the record is still written`(@TempDir root: File) {
        val (repo, map) = repository(root)
        start(map, repo)
        part(map, "1-1", "token-1", listOf("a"))

        assertEquals(SelectionRecord.Outcome.Written(1), SelectionRecord.afterSelectingRun(map, repo, false))
        assertEquals(setOf("a"), SelectionRecord.read(record(map).readText()).ran().keys)
    }

    @Test
    fun `a part another run left removes the record`(@TempDir root: File) {
        val (repo, map) = repository(root)
        record(map).writeText("an earlier run's record\n")
        start(map, repo)
        part(map, "1-1", "token-1", listOf("a"))
        part(map, "9-1", "token-0", listOf("b"))

        assertIs<SelectionRecord.Outcome.Removed>(SelectionRecord.afterSelectingRun(map, repo, false))
        assertFalse(record(map).exists())
    }

    @Test
    fun `a part with no token removes the record`(@TempDir root: File) {
        val (repo, map) = repository(root)
        start(map, repo)
        part(map, "1-1", "token-1", listOf("a"))
        part(map, "9-1", null, listOf("b"))

        assertIs<SelectionRecord.Outcome.Removed>(SelectionRecord.afterSelectingRun(map, repo, false))
        assertFalse(record(map).exists())
    }

    @Test
    fun `a part cut short removes the record`(@TempDir root: File) {
        val (repo, map) = repository(root)
        start(map, repo)
        part(map, "1-1", "token-1", listOf("a"))
        part(map, "2-1", "token-1", listOf("b"), declaredRows = 2)

        assertIs<SelectionRecord.Outcome.Removed>(SelectionRecord.afterSelectingRun(map, repo, false))
        assertFalse(record(map).exists())
    }

    @Test
    fun `parts from test JVMs on different runtimes remove the record`(@TempDir root: File) {
        val (repo, map) = repository(root)
        start(map, repo)
        part(map, "1-1", "token-1", listOf("a"))
        part(map, "2-1", "token-1", listOf("b"), identity = jvm + ("java.vendor" to "another vendor"))

        assertIs<SelectionRecord.Outcome.Removed>(SelectionRecord.afterSelectingRun(map, repo, false))
        assertFalse(record(map).exists())
    }

    @Test
    fun `HEAD moving during the run removes the record`(@TempDir root: File) {
        val (repo, map) = repository(root)
        record(map).writeText("an earlier run's record\n")
        start(map, repo)
        part(map, "1-1", "token-1", listOf("a"))
        git(repo, "commit", "--allow-empty", "-m", "during the run")

        assertIs<SelectionRecord.Outcome.Removed>(SelectionRecord.afterSelectingRun(map, repo, false))
        assertFalse(record(map).exists())
    }

    @Test
    fun `a tree not clean where the run started removes the record`(@TempDir root: File) {
        val (repo, map) = repository(root)
        record(map).writeText("an earlier run's record\n")
        start(map, repo, stamp = stamp(repo).copy(clean = false))
        part(map, "1-1", "token-1", listOf("a"))

        assertIs<SelectionRecord.Outcome.Removed>(SelectionRecord.afterSelectingRun(map, repo, false))
        assertFalse(record(map).exists())
    }

    @Test
    fun `a tree not clean where the run ended removes the record`(@TempDir root: File) {
        val (repo, map) = repository(root)
        record(map).writeText("an earlier run's record\n")
        start(map, repo)
        part(map, "1-1", "token-1", listOf("a"))
        File(repo, "untracked.txt").writeText("appeared during the run")

        assertIs<SelectionRecord.Outcome.Removed>(SelectionRecord.afterSelectingRun(map, repo, false))
        assertFalse(record(map).exists())
    }

    @Test
    fun `a selecting run that did not narrow removes the record`(@TempDir root: File) {
        val (repo, map) = repository(root)
        record(map).writeText("an earlier run's record\n")
        start(map, repo)
        part(map, "1-1", "token-1", listOf("a"), outcome = AgentContract.RUN_FULL)
        assertIs<SelectionRecord.Outcome.Removed>(SelectionRecord.afterSelectingRun(map, repo, false))
        assertFalse(record(map).exists())

        record(map).writeText("an earlier run's record\n")
        start(map, repo)
        part(map, "1-1", "token-1", listOf("a"))
        assertIs<SelectionRecord.Outcome.Removed>(SelectionRecord.afterSelectingRun(map, repo, ranEverything = true))
        assertFalse(record(map).exists())

        record(map).writeText("an earlier run's record\n")
        assertIs<SelectionRecord.Outcome.Removed>(SelectionRecord.afterDeclinedRun(map))
        assertFalse(record(map).exists())
    }

    @Test
    fun `a run with no start reading removes the record`(@TempDir root: File) {
        val (repo, map) = repository(root)
        record(map).writeText("an earlier run's record\n")
        part(map, "1-1", "token-1", listOf("a"))

        assertIs<SelectionRecord.Outcome.Removed>(SelectionRecord.afterSelectingRun(map, repo, false))
        assertFalse(record(map).exists())
    }

    @Test
    fun `a record whose rows were cut short reads as unusable`(@TempDir root: File) {
        val (repo, map) = repository(root)
        start(map, repo)
        part(map, "1-1", "token-1", listOf("a", "b"))
        SelectionRecord.afterSelectingRun(map, repo, false)
        val whole = record(map).readText()

        assertNull(SelectionRecord.read(whole).failure())
        assertTrue(SelectionRecord.read(whole.lines().dropLast(2).joinToString("\n")).failure() != null)
    }

    @Test
    fun `a start reading crosses to the decode intact, and one it did not write reads as none`() {
        val start = SelectionRecord.Start(
            "token", SelectionRecord.Stamp(null, false, ":a:test", "sub/dir", ":a", "c", "d"),
        )
        assertEquals(start.stamp, SelectionRecord.Start.decode(start.encode())?.stamp)
        assertEquals("token", SelectionRecord.Start.decode(start.encode())?.token)
        assertNull(SelectionRecord.Start.decode(start.encode())?.lateConfiguration)
        val late = SelectionRecord.Start(start.token, start.stamp, "late")
        assertEquals(start.stamp, SelectionRecord.Start.decode(late.encode())?.stamp)
        assertEquals("late", SelectionRecord.Start.decode(late.encode())?.lateConfiguration)
        val extended = start.stamp.copy(extended = ExtendedStamp("00ff", mapOf("workingDir" to "d", "file:a\tb" to "set")))
        for (each in listOf(SelectionRecord.Start("token", extended), SelectionRecord.Start("token", extended, "late"))) {
            assertEquals(extended, SelectionRecord.Start.decode(each.encode())?.stamp)
            assertEquals(each.lateConfiguration, SelectionRecord.Start.decode(each.encode())?.lateConfiguration)
        }
        listOf(null, "", "token", late.encode() + "\nextra", SelectionRecord.Start("token", extended).encode() + "\nextra").forEach {
            assertNull(SelectionRecord.Start.decode(it), "decoded ${it?.replace("\n", "|")}")
        }
    }
    @Test
    fun `the classpath digest follows each file, and names files under the build or the Gradle home portably`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val there = File(root, "there")
        val jar = { base: File, version: String -> File(base, "caches/modules-2/files-2.1/org.slf4j/slf4j-api/$version/x/slf4j-api-$version.jar") }
        val digest = { base: File, home: File, version: String ->
            SelectionRecord.classpathDigest(listOf(File(base, "build/classes/java/test"), jar(home, version)), base, home)
        }

        assertEquals(digest(here, home, "2.0.13"), digest(there, File(root, "elsewhere/.gradle"), "2.0.13"))
        assertNotEquals(digest(here, home, "2.0.13"), digest(here, home, "2.0.12"))
    }

    @Test
    fun `the classpath digest names a read-only dependency cache's jars as the Gradle home's, wherever it lies`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val module = "files-2.1/org.slf4j/slf4j-api/2.0.13/0a1b2c/slf4j-api-2.0.13.jar"
        fun cache(base: File, path: String = module, content: String = "a") =
            File(base, path).apply { parentFile.mkdirs(); writeText(content) }
        fun digest(jar: File, readOnly: File?) = SelectionRecord.classpathDigest(
            listOf(jar), here, home,
            readOnlyHomes = ClasspathFiles.readOnlyModuleCache(readOnly?.path)?.let { mapOf(it to "caches/modules-2") }.orEmpty(),
        )
        val first = File(root, "ro-first")
        val second = File(root, "ro-second")
        val atFirst = digest(cache(File(first, "modules-2")), first)

        assertEquals(atFirst, digest(cache(File(second, "modules-2")), second))
        assertEquals(atFirst, digest(cache(File(home, "caches/modules-2")), null))
        val other = module.replace("0a1b2c", "3d4e5f")
        assertNotEquals(atFirst, digest(cache(File(second, "modules-2"), other), second))
        // Only the module cache names its content; elsewhere in the read-only cache the content is read.
        val elsewhere = { content: String -> digest(cache(first, "transforms/x/lib.jar", content), first) }
        assertNotEquals(elsewhere("a"), elsewhere("b"))
        val moduleCacheItself = { content: String -> cache(File(first, "modules-2"), content = content); digest(File(first, "modules-2"), first) }
        assertNotEquals(moduleCacheItself("a"), moduleCacheItself("b"))
        assertEquals(ClasspathFiles.readOnlyModuleCache(""), null)
    }

    @Test
    fun `the classpath digest names a jar from a Maven tail repository as the local repository's, by its content`(@TempDir root: File) {
        val local = File(root, "m2/repository")
        val tail = File(root, "shared/repository")
        val here = File(root, "here")
        val path = "org/slf4j/slf4j-api/2.0.13/slf4j-api-2.0.13.jar"
        fun jar(base: File, content: String) = File(base, path).apply { parentFile.mkdirs(); writeText(content) }
        fun digest(jar: File) = SelectionRecord.classpathDigest(listOf(jar), here, local, readOnlyHomes = mapOf(tail to ""))

        assertEquals(digest(jar(local, "a")), digest(jar(tail, "a")))
        assertNotEquals(digest(jar(local, "a")), digest(jar(tail, "b")))
    }

    @Test
    fun `the classpath digest follows the content of a jar or directory outside the build, at the same path`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val snapshot = File(root, "m2/com/acme/lib/1.0-SNAPSHOT/lib-1.0-SNAPSHOT.jar").apply { parentFile.mkdirs(); writeText("a") }
        val included = File(root, "lib/build/classes/java/main").apply { mkdirs() }
        File(included, "com/acme/Lib.class").apply { parentFile.mkdirs(); writeText("a") }
        val digest = { SelectionRecord.classpathDigest(listOf(snapshot, included), here, home) }
        val before = digest()

        snapshot.writeText("b")
        val afterSnapshot = digest()
        assertNotEquals(before, afterSnapshot)
        File(included, "com/acme/Lib.class").writeText("b")
        assertNotEquals(afterSnapshot, digest())
    }

    @Test
    fun `the classpath digest follows a jar only a dependency's manifest names, at the same path`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val vendor = File(root, "vendor/vendor.jar").also { jar(it, "lib/a.jar lib/b.jar", "") }
        val named = File(root, "vendor/lib/a.jar").also { jar(it, null, "a") }
        val digest = { SelectionRecord.classpathDigest(listOf(vendor), here, home) }
        val before = digest()

        assertEquals(before, digest())
        jar(named, null, "b")
        val replaced = digest()
        assertNotEquals(before, replaced, "a named jar replaced in place is on the test JVM's class path")
        jar(File(root, "vendor/lib/b.jar"), null, "a")
        assertNotEquals(replaced, digest(), "so is a named jar that was missing and appears")
    }

    @Test
    fun `a jar a dependency's manifest names that cannot be read digests to a value no run matches`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val vendor = File(root, "vendor/vendor.jar").also { jar(it, "lib/a.jar", "") }
        val named = File(root, "vendor/lib/a.jar").also { jar(it, null, "a") }
        assumeTrue(makeUnreadable(named), "this user can read a file denied to it (root?)")
        try {
            val digest = { SelectionRecord.classpathDigest(listOf(vendor), here, home) }
            val recorded = SelectionRecord.Stamp("a".repeat(40), true, ":test", "", ":", digest(), "d")

            assertNotEquals(digest(), digest())
            assertContains(
                SelectionRecord.mismatch(recorded, recorded.copy(classpath = "c")).orEmpty(),
                "vendor.jar Class-Path lib/a.jar could not be read",
            )
        } finally {
            makeReadable(named)
        }
    }

    @Test
    fun `a classpath directory from outside the build over the file budget digests to a value no run matches`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val classes = File(root, "elsewhere/classes")
        listOf("a.txt", "deep/b.txt", "deep/c.txt").forEach { File(classes, it).apply { parentFile.mkdirs(); writeText(it) } }
        val digest = { maxFiles: Int, files: List<File> -> SelectionRecord.classpathDigest(files, here, home, maxFiles = maxFiles) }
        val over = digest(2, listOf(classes))
        val recorded = SelectionRecord.Stamp("a".repeat(40), true, ":test", "", ":", over, "d")

        assertNotEquals(over, digest(2, listOf(classes)))
        assertContains(
            SelectionRecord.mismatch(recorded, recorded.copy(classpath = "c")).orEmpty(),
            "the classpath directories from outside the build exceed the 2-file budget",
        )
        // Under the budget the digest is the one an unbounded read gives.
        assertEquals(SelectionRecord.classpathDigest(listOf(classes), here, home), digest(3, listOf(classes)))

        // One budget for the directories from outside and the build's own files.
        val resources = File(here, "build/resources/test")
        repeat(2) { File(resources, "r$it.txt").apply { parentFile.mkdirs(); writeText("$it") } }
        val shared = digest(4, listOf(classes, resources))
        assertNotEquals(shared, digest(4, listOf(classes, resources)), "the build-produced files spend what is left")
        assertEquals(digest(5, listOf(classes, resources)), digest(5, listOf(classes, resources)))
    }

    @Test
    fun `a directory that cannot be listed under a classpath directory from outside the build digests to a value no run matches`(
        @TempDir root: File,
    ) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val classes = File(root, "elsewhere/classes")
        File(classes, "a.txt").apply { parentFile.mkdirs(); writeText("a") }
        val hidden = File(classes, "deep").apply { mkdirs() }
        File(hidden, "b.txt").writeText("b")
        makeUnreadable(hidden)
        try {
            assumeTrue(hidden.listFiles() == null, "this user can list a directory denied to it (root?)")
            val digest = { SelectionRecord.classpathDigest(listOf(classes), here, home) }
            val recorded = SelectionRecord.Stamp("a".repeat(40), true, ":test", "", ":", digest(), "d")

            assertNotEquals(digest(), digest(), "what it holds may change unseen")
            assertContains(
                SelectionRecord.mismatch(recorded, recorded.copy(classpath = "c")).orEmpty(),
                "${classes.invariantSeparatorsPath} could not be read",
            )
        } finally {
            makeReadable(hidden)
        }
    }

    @Test
    fun `the classpath digest follows a jar a dependency's manifest names with brackets`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val vendor = File(root, "vendor/vendor.jar").also { jar(it, "lib/a[1].jar", "") }
        val named = File(root, "vendor/lib/a[1].jar").also { jar(it, null, "a") }
        val digest = { SelectionRecord.classpathDigest(listOf(vendor), here, home) }
        val before = digest()

        assertEquals(before, digest())
        jar(named, null, "b")
        assertNotEquals(before, digest(), "the class loader opens a file whose name java.net.URI rejects")
    }

    @Test
    fun `a token the class loader cannot turn into a file digests to a value no run matches`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val vendor = File(root, "vendor/vendor.jar").also { jar(it, "%zz", "") }
        val digest = { SelectionRecord.classpathDigest(listOf(vendor), here, home) }
        val recorded = SelectionRecord.Stamp("a".repeat(40), true, ":test", "", ":", digest(), "d")

        assertNotEquals(digest(), digest())
        assertContains(
            SelectionRecord.mismatch(recorded, recorded.copy(classpath = "c")).orEmpty(),
            "vendor.jar Class-Path %zz could not be read",
        )
    }

    /** Writes a jar at [target] whose manifest names [classPath], with one entry holding [flavor]. */
    private fun jar(target: File, classPath: String?, flavor: String) {
        target.parentFile.mkdirs()
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            if (classPath != null) mainAttributes[Attributes.Name.CLASS_PATH] = classPath
        }
        JarOutputStream(target.outputStream(), manifest).use { out ->
            out.putNextEntry(ZipEntry("vendor.properties"))
            out.write("flavor=$flavor".toByteArray())
            out.closeEntry()
        }
    }

    /** `a.jar` holding [flavor], written by the transform [hash] under [home]. */
    private fun transformed(home: File, hash: String, time: Long, flavor: String) =
        File(home, "caches/8.14/transforms/$hash/transformed/a.jar").apply { parentFile.mkdirs(); writeZip(this, time, flavor) }

    @Test
    fun `the classpath digest leaves out a transformed jar's workspace and entry timestamps`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val digest = { file: File -> SelectionRecord.classpathDigest(listOf(file), File(root, "here"), home) }

        assertEquals(
            digest(transformed(home, "abc", 1_000_000_000_000L, "a")), digest(transformed(home, "def", 1_500_000_000_000L, "a")),
        )
    }

    @Test
    fun `the classpath digest moves with a transformed jar's content at the same path, and with a jar's elsewhere under the Gradle home`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val digest = { file: File -> SelectionRecord.classpathDigest(listOf(file), here, home) }

        assertNotEquals(digest(transformed(home, "abc", 0L, "a")), digest(transformed(home, "abc", 0L, "b")))

        val accessors = File(home, "caches/8.14/kotlin-dsl/accessors/abc/a.jar").apply { parentFile.mkdirs(); writeText("a") }
        val read = digest(accessors)
        accessors.writeText("b")
        assertNotEquals(read, digest(accessors))
    }

    @Test
    fun `a transformed jar that cannot be read digests to a value no run matches`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val hidden = transformed(home, "abc", 0L, "a")
        makeUnreadable(hidden)
        try {
            assumeTrue(runCatching { hidden.readBytes() }.isFailure, "this user can read a file denied to it (root?)")
            val digest = { SelectionRecord.classpathDigest(listOf(hidden), File(root, "here"), home) }

            assertNotEquals(digest(), digest())
        } finally {
            makeReadable(hidden)
        }
    }

    @Test
    fun `the classpath digest moves with what a transform wrote beside its jar, and not with another file the jar's manifest names`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val transformed = File(home, "caches/8.14/transforms/abc/transformed/a.jar").also { jar(it, "lib/b.jar ../../../../vendor.jar", "") }
        val beside = File(transformed.parentFile, "lib/b.jar").also { jar(it, null, "a") }
        val elsewhere = File(home, "caches/vendor.jar").also { jar(it, null, "a") }
        val digest = { SelectionRecord.classpathDigest(listOf(transformed), here, home) }
        val before = digest()

        jar(elsewhere, null, "b")
        assertEquals(before, digest(), "what else it names is not compared")
        jar(beside, null, "b")
        assertNotEquals(before, digest())
    }

    @Test
    fun `the classpath digest reads a transformed jar in a Gradle user home inside the checkout by its entries`(@TempDir root: File) {
        val here = File(root, "here")
        val home = File(here, ".gradle")
        val transformed = File(home, "caches/8.14/transforms/abc/transformed/a.jar").apply { parentFile.mkdirs() }
        val digest = { SelectionRecord.classpathDigest(listOf(transformed), here, home) }
        writeZip(transformed, 1_000_000_000_000L, "a")
        val before = digest()

        writeZip(transformed, 1_500_000_000_000L, "a")
        assertEquals(before, digest())
        writeZip(transformed, 1_500_000_000_000L, "b")
        assertNotEquals(before, digest())

        val module = File(home, "caches/modules-2/files-2.1/dev.sample/lib/1.0/0a1b2c/lib-1.0.jar").apply { parentFile.mkdirs(); writeText("a") }
        val named = SelectionRecord.classpathDigest(listOf(module), here, home)
        module.writeText("b")
        assertEquals(named, SelectionRecord.classpathDigest(listOf(module), here, home), "the module cache's path names its content")
    }

    @Test
    fun `the classpath digest reads a jar elsewhere in a Gradle user home inside the checkout whole`(@TempDir root: File) {
        val here = File(root, "here")
        val home = File(here, ".gradle")
        val api = File(home, "caches/8.14/generated-gradle-jars/gradle-api-8.14.jar").apply { parentFile.mkdirs() }
        val digest = { SelectionRecord.classpathDigest(listOf(api), here, home) }
        writeZip(api, 1_000_000_000_000L, "a")
        val before = digest()

        writeZip(api, 1_000_000_000_000L, "b")
        assertNotEquals(before, digest())
        writeZip(api, 1_700_000_000_000L, "a")
        assertNotEquals(before, digest(), "read whole, as with the home outside the checkout")
    }

    @Test
    fun `the classpath digest follows the content of a jar under the root's gradle directory, not its timestamps`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val tool = File(here, ".gradle/tools/tool.jar").apply { parentFile.mkdirs() }
        val digest = { SelectionRecord.classpathDigest(listOf(tool), here, home) }
        writeZip(tool, 1_000_000_000_000L, "a")
        val before = digest()

        writeZip(tool, 1_700_000_000_000L, "a")
        assertEquals(before, digest(), "a jar fetched again keeps the digest of its entries")
        writeZip(tool, 1_700_000_000_000L, "b")
        assertNotEquals(before, digest())
    }

    @Test
    fun `the classpath digest follows what the manifest of a jar under the root's gradle directory names`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val tool = File(here, ".gradle/tools/tool.jar").also { jar(it, "helper.jar", "a") }
        val helper = File(here, ".gradle/tools/helper.jar").also { jar(it, null, "a") }
        val before = SelectionRecord.classpathDigest(listOf(tool), here, home)

        jar(helper, null, "b")

        assertNotEquals(before, SelectionRecord.classpathDigest(listOf(tool), here, home))
    }

    @Test
    fun `the classpath digest names the plugin's own agent jar under the root's gradle directory by its path`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val agent = File(here, ".gradle/yoriwake-agent/yoriwake-agent.jar").apply { parentFile.mkdirs(); writeText("a") }
        val digest = { SelectionRecord.classpathDigest(listOf(agent), here, home) }
        val before = digest()

        agent.writeText("b")

        assertEquals(before, digest())
    }

    @Test
    fun `the classpath digest follows the content of a build's jar under the root's gradle directory named like the plugin's agent`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val tool = File(here, ".gradle/tools/yoriwake-agent.jar").apply { parentFile.mkdirs(); writeText("a") }
        val digest = { SelectionRecord.classpathDigest(listOf(tool), here, home) }
        val before = digest()

        tool.writeText("b")

        assertNotEquals(before, digest())
    }

    /** Writes a zip at [target] with one entry stamped [time] holding [flavor]. */
    private fun writeZip(target: File, time: Long, flavor: String) {
        java.util.zip.ZipOutputStream(target.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("build-info.properties").apply { this.time = time })
            zip.write("flavor=$flavor".toByteArray())
            zip.closeEntry()
        }
    }

    @Test
    fun `the classpath digest follows what the build generated into a directory under it`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val generated = File(here, "build/generated/res/build-info.properties").apply { parentFile.mkdirs(); writeText("flavor=a") }
        val config = File(here, "build/classes/java/main/dev/BuildConfig.class").apply { parentFile.mkdirs(); writeText("a") }
        val digest = { SelectionRecord.classpathDigest(listOf(generated.parentFile, File(here, "build/classes/java/main")), here, home) }
        val before = digest()

        assertEquals(before, digest())
        generated.writeText("flavor=b")
        val afterResource = digest()
        assertNotEquals(before, afterResource, "a file generated from a property is not fixed by the commit")
        config.writeText("b")
        assertNotEquals(afterResource, digest(), "nor is a class compiled from a generated source")
    }

    @Test
    fun `the classpath digest follows the entries of a jar this build makes, not its timestamps`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val built = File(here, "lib/build/libs/lib.jar").apply { parentFile.mkdirs() }
        val write = { time: Long, flavor: String ->
            java.util.zip.ZipOutputStream(built.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("build-info.properties").apply { this.time = time })
                zip.write("flavor=$flavor".toByteArray())
                zip.closeEntry()
            }
        }
        val digest = { SelectionRecord.classpathDigest(listOf(built), here, home) }
        write(1_000_000_000_000L, "a")
        val before = digest()

        write(1_700_000_000_000L, "a")
        assertEquals(before, digest(), "a rebuilt jar keeps the digest of its entries")
        write(1_700_000_000_000L, "b")
        assertNotEquals(before, digest())
    }

    @Test
    fun `a classpath entry under the build that cannot be read digests to a value no run matches`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here")
        val broken = File(here, "build/libs/here.jar").apply { parentFile.mkdirs(); writeText("not a jar") }
        val digest = { SelectionRecord.classpathDigest(listOf(broken), here, home) }
        val recorded = SelectionRecord.Stamp("a".repeat(40), true, ":test", "", ":", digest(), "d")

        assertNotEquals(digest(), digest())
        assertContains(SelectionRecord.mismatch(recorded, recorded.copy(classpath = "c")).orEmpty(), "build/libs/here.jar could not be read")
    }

    @Test
    fun `the build's root directory on the classpath digests to a value no run matches, saying so`(@TempDir root: File) {
        val home = File(root, "home/.gradle")
        val here = File(root, "here").apply { mkdirs() }
        val digest = { SelectionRecord.classpathDigest(listOf(here), here, home) }
        val now = SelectionRecord.Stamp("a".repeat(40), true, ":test", "", ":", digest(), "d")

        assertNotEquals(digest(), digest())
        assertContains(SelectionRecord.mismatch(now.copy(classpath = "c"), now).orEmpty(), "root directory")
    }

    @Test
    fun `the configuration digest follows the task's own settings and not the plugin's`() {
        val base = SelectionRecord.configurationDigest(mapOf("mode" to "a", "yoriwake.select" to "true"), listOf("-Xmx1g"), listOf("include **/*Test*"), "includeTags=[fast]")

        assertEquals(base, SelectionRecord.configurationDigest(mapOf("mode" to "a"), listOf("-Xmx1g"), listOf("include **/*Test*"), "includeTags=[fast]"))
        assertNotEquals(base, SelectionRecord.configurationDigest(mapOf("mode" to "b"), listOf("-Xmx1g"), listOf("include **/*Test*"), "includeTags=[fast]"))
        assertNotEquals(base, SelectionRecord.configurationDigest(mapOf("mode" to "a"), listOf("-Xmx2g"), listOf("include **/*Test*"), "includeTags=[fast]"))
        assertNotEquals(base, SelectionRecord.configurationDigest(mapOf("mode" to "a"), listOf("-Xmx1g"), listOf("exclude **/*Test*"), "includeTags=[fast]"))
        assertNotEquals(base, SelectionRecord.configurationDigest(mapOf("mode" to "a"), listOf("-Xmx1g"), listOf("include **/*Test*"), null))
    }

    @Test
    fun `a record of another task never matches`() {
        val recorded = SelectionRecord.Stamp("a".repeat(40), true, ":test", "", ":", "c", "d")

        assertTrue("task" in SelectionRecord.mismatch(recorded, recorded.copy(task = ":other:test")).orEmpty())
    }

    @Test
    fun `a stamp names the first field it differs in, and a tree that is not clean never matches`() {
        val recorded = SelectionRecord.Stamp("a".repeat(40), true, ":test", "", ":", "c", "d")

        assertNull(SelectionRecord.mismatch(recorded, recorded))
        assertTrue("commit" in SelectionRecord.mismatch(recorded, recorded.copy(commit = "b".repeat(40))).orEmpty())
        assertTrue("working tree" in SelectionRecord.mismatch(recorded, recorded.copy(clean = false)).orEmpty())
        assertTrue("build" in SelectionRecord.mismatch(recorded, recorded.copy(buildRoot = "other")).orEmpty())
        assertTrue("build" in SelectionRecord.mismatch(recorded, recorded.copy(buildPath = ":included")).orEmpty())
        assertTrue("classpath" in SelectionRecord.mismatch(recorded, recorded.copy(classpath = "e")).orEmpty())
        assertTrue("configuration" in SelectionRecord.mismatch(recorded, recorded.copy(configuration = "e")).orEmpty())
        assertTrue("commit" in SelectionRecord.mismatch(recorded, recorded.copy(commit = null)).orEmpty())
    }

    /** A stamp reading whose classpath digest counts how often it was asked for. */
    private class Counted(val digest: String = "c") {
        var digests = 0
        fun reading(commit: String? = "a".repeat(40), clean: Boolean = true, task: String = ":test", configuration: String = "d") =
            SelectionRecord.Reading(commit, clean, task, "", ":", configuration) { digests++; digest }
    }

    @Test
    fun `a selecting run that starts on a tree that is not clean never digests its classpath, and its record is removed`(@TempDir root: File) {
        val (repo, map) = repository(root)
        val counted = Counted()
        val stamp = counted.reading(commit = git(repo, "rev-parse", "HEAD"), clean = false).forStart()
        start(map, repo, stamp = stamp)
        part(map, "1-1", "token-1", listOf("a"))

        val outcome = SelectionRecord.afterSelectingRun(map, repo, ranEverything = false)

        assertEquals(0, counted.digests)
        assertContains(stamp.classpath, "not digested: the tree was not clean where the run started")
        assertEquals(SelectionRecord.Outcome.Removed("the working tree was not clean when the run started"), outcome)
    }

    @Test
    fun `a selecting run that starts at an unknown commit never digests its classpath`() {
        val counted = Counted()

        val stamp = counted.reading(commit = null).forStart()

        assertEquals(0, counted.digests)
        assertContains(stamp.classpath, "not digested: HEAD could not be read")
    }

    @Test
    fun `a selecting run that starts clean digests its classpath once`() {
        val counted = Counted(digest = "e")

        val stamp = counted.reading().forStart()

        assertEquals(1, counted.digests)
        assertEquals("e", stamp.classpath)
    }

    @Test
    fun `a complement whose record differs before the classpath never digests it, and names that field`() {
        val recorded = SelectionRecord.Stamp("a".repeat(40), true, ":test", "", ":", "c", "d")
        val counted = Counted(digest = "other")

        assertContains(counted.reading(commit = "b".repeat(40)).mismatchWith(recorded).orEmpty(), "the commit")
        assertContains(counted.reading(clean = false).mismatchWith(recorded).orEmpty(), "working tree")
        assertContains(counted.reading(task = ":other:test").mismatchWith(recorded).orEmpty(), "the task")
        assertEquals(0, counted.digests)
    }

    @Test
    fun `a complement digests its classpath once the fields before it match, and reports what mismatch does`() {
        val recorded = SelectionRecord.Stamp("a".repeat(40), true, ":test", "", ":", "c", "d")

        assertNull(Counted(digest = "c").reading().mismatchWith(recorded))
        // The classpath comes before the configuration, whichever step reads it.
        val both = Counted(digest = "e")
        assertEquals(
            SelectionRecord.mismatch(recorded, recorded.copy(classpath = "e", configuration = "f")),
            both.reading(configuration = "f").mismatchWith(recorded),
        )
        assertEquals(1, both.digests)
        assertContains(Counted(digest = "c").reading(configuration = "f").mismatchWith(recorded).orEmpty(), "configuration")
    }

    @Test
    fun `a complement run its start or its task made run every test says so`(@TempDir dir: File) {
        fun complemented(kind: String): SelectionRecord.Complemented {
            File(dir, "${AgentContract.DECISIONS_FILE}.1-1${AgentContract.DECISIONS_PART_SUFFIX}").writeText(
                "${AgentContract.NOTE_PREFIX}${AgentContract.REFUSAL_KIND_NOTE}\t$kind\n" +
                    "${AgentContract.NOTE_PREFIX}${AgentContract.FULL_RUN_REASON_NOTE}\tbecause of $kind\n",
            )
            return SelectionRecord.complemented(dir)
        }

        for (kind in listOf("late-task-action", "java-agent", "listeners-deactivated", "wrapped-task-actions")) {
            assertEquals("because of $kind", complemented(kind).mismatch)
        }
        assertEquals(null, complemented("tests-named").mismatch)
    }

    @Test
    fun `the configuration holds a secret by its key or its presence, and as before when none is hidden`() {
        val key = "0123456789abcdef0123456789abcdef"
        fun digest(value: String, protection: ValueDigests.Protection? = null): String {
            val properties = mapOf("db.password" to value, "mode" to "a")
            val arguments = listOf("-Ddb.password=$value", "-javaagent:x.jar=token=$value")
            return if (protection == null) SelectionRecord.configurationDigest(properties, arguments, emptyList(), null)
            else SelectionRecord.configurationDigest(properties, arguments, emptyList(), null, protection)
        }
        val keyed = { ValueDigests.Protection(emptyList(), key) }
        val withheld = { ValueDigests.Protection(listOf("db.password", "token"), null) }
        assertEquals(digest("a"), digest("a", ValueDigests.Protection(emptyList(), null)))
        assertNotEquals(digest("a"), digest("a", keyed()))
        assertEquals(digest("a", keyed()), digest("a", keyed()))
        assertNotEquals(digest("a", keyed()), digest("b", keyed()))
        assertNotEquals(digest("a", keyed()), digest("a", withheld()))
        assertEquals(digest("a", withheld()), digest("b", withheld()))
        assertNotEquals(digest("a", withheld()), digest("", withheld()))
    }
}
