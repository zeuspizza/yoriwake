package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The files a test opens by path under a build directory, as a recording keeps them and a selecting run compares them. */
class ReadByPathTest {

    @TempDir
    lateinit var root: File

    @TempDir
    lateinit var map: File

    private val stamp = "build/fixture/stamp.txt"
    private val text by lazy { TrackedText(root) }

    private fun file(path: String, content: String) = File(root, path).apply { parentFile.mkdirs(); writeText(content) }

    private fun jar(path: String, vararg entries: Pair<String, String>) = File(root, path).apply {
        parentFile.mkdirs()
        ZipOutputStream(outputStream()).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
    }

    private fun touch(path: String, kind: String = AgentContract.RESOURCE_READ) = Tsv.join("jvm", "1", kind, path)

    private fun view(vararg classpath: File) = object : ClasspathView {
        override val rootDir = root
        override val moduleDirs = mapOf("" to ":")
        override val buildDirs = mapOf(":" to File(root, "build").absolutePath)
        override val dependencyHomes = emptyMap<String, File>()
        override val ownPath = ":"
        override fun classpathFiles() = classpath.toSet()
        override fun testOutputFiles() = emptySet<File>()
        override fun handedPaths(): Set<File>? = null
        override fun compileTimeFiles() = emptySet<File>()
        override fun declaredModules(): Set<String>? = null
        override fun jacocoVersion(): String? = null
        override fun jacocoSetting() = ""
        override fun testJvm(): Int? = null
        override fun agentCeiling(): String? = null
    }

    private fun table(vararg classpath: File) = assertIs<ClasspathFiles.Walk.Found>(
        ClasspathFiles.table(classpath.toList(), view().buildDirs.values, root, emptyMap())
    ).digests

    /** Starts a recording, runs [tests], and keeps what the map records of [reads]. */
    private fun record(vararg reads: String, classpath: List<File> = emptyList(), hides: (String) -> Boolean = { false }, tests: () -> Unit = {}): Map<String, String> {
        val started = ReadByPath.started(table(*classpath.toTypedArray()), map, view().buildDirs.values)
        tests()
        val kept = assertNotNull(ReadByPath.recorded(started, reads.map { touch(it) }, view().buildDirs.values, classpath, root, hides = hides))
        CoverageDecoder.writeClasspathFilesTo(File(map, CoverageDecoder.RESOURCE_DIGESTS_FILE), kept)
        File(map, AgentContract.RESOURCE_TOUCH_FILE).writeText(reads.joinToString("") { touch(it) + "\n" })
        return kept
    }

    /** [file] once the clock of the file system has moved on, so that a recording started now finds it older. */
    private fun aged(file: File) = file.also { Thread.sleep(30) }

    private fun recorded(kept: Map<String, String>) = assertNotNull(ReadByPath.of(kept))

    private fun rule(strict: Boolean = true, stamped: List<String> = emptyList(), written: (List<String>) -> Unit = {}, vararg classpath: File) =
        classpathFilesRule(map, view(*classpath), text, stamped = stamped, buildOutputStrict = strict, writtenByTests = written)

    @Test
    fun `a file read under a build directory gets a row, one elsewhere or on the classpath gets none`() {
        val resources = file("build/resources/test/a.txt", "a").parentFile
        val library = jar("build/libs/lib.jar", "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n\n", "x.txt" to "x")
        file("src/test/data.txt", "d")
        aged(file(stamp, "one"))

        val kept = record(
            stamp, "build/resources/test/a.txt", "build/resources/test/late.txt", "src/test/data.txt", "*",
            "build/libs/lib.jar", "build/libs/lib.jar!/x.txt", "build/fixture", classpath = listOf(resources, library),
        )

        assertEquals(setOf(stamp), recorded(kept).digests.keys)
        assertEquals(emptyList(), recorded(kept).written)
        assertEquals(table(resources, library), ReadByPath.without(kept), "the rest of the table is as without the setting")
    }

    @Test
    fun `a jar on the classpath read whole is the classpath's, known by its rows alone`() {
        val library = jar("build/libs/lib.jar", "x.txt" to "x")
        val started = ReadByPath.started(table(library), map, view().buildDirs.values)
        val kept = ReadByPath.recorded(started, listOf(touch("build/libs/lib.jar"), touch("build/libs/lib.jar!/late.txt")), view().buildDirs.values, emptyList(), root)
        assertTrue(recorded(kept!!).let { it.digests.isEmpty() && it.written.isEmpty() }, kept.toString())
    }

    @Test
    fun `a table no recording started keeps what it has`() {
        file(stamp, "one")
        val table = table()
        assertEquals(table, ReadByPath.recorded(table, listOf(touch(stamp)), view().buildDirs.values, emptyList(), root))
        assertNull(ReadByPath.of(table))
        assertNull(ReadByPath.recorded(null, listOf(touch(stamp)), view().buildDirs.values, emptyList(), root))
    }

    @Test
    fun `a changed file is handed to its readers, one the tests had found gone too once it is back, and one gone runs everything`() {
        aged(file(stamp, "one"))
        record(stamp, "build/fixture/absent.txt")
        assertEquals(ClasspathFilesVerdict.Unchanged, rule())

        file(stamp, "two")
        val handed = assertIs<ClasspathFilesVerdict.Handed>(rule())
        assertEquals(listOf(stamp), handed.files)
        assertEquals("build output this task's tests read", handed.moved.subject)

        File(root, stamp).delete()
        assertEquals(mapOf(stamp to "gone"), assertIs<ClasspathFilesVerdict.Moved>(rule()).moved.files)

        file(stamp, "one")
        file("build/fixture/absent.txt", "now")
        assertEquals(listOf("build/fixture/absent.txt"), assertIs<ClasspathFilesVerdict.Handed>(rule()).files)
    }

    @Test
    fun `without the setting the rows count for nothing, and with it a map without them runs everything`() {
        aged(file(stamp, "one"))
        record(stamp)
        file(stamp, "two")
        assertEquals(ClasspathFilesVerdict.Unchanged, rule(strict = false))

        CoverageDecoder.writeClasspathFilesTo(File(map, CoverageDecoder.RESOURCE_DIGESTS_FILE), table())
        assertEquals(ClasspathFilesVerdict.Unchanged, rule(strict = false))
        assertContains(assertIs<ClasspathFilesVerdict.Unrecorded>(rule()).why, "recorded without buildOutputStrict")
    }

    @Test
    fun `a file written while the tests ran is named for its readers on every run, unless stampedFiles lists it`() {
        aged(file("build/out/kept.txt", "old"))
        val kept = record("build/out/report.txt", "build/out/kept.txt") {
            file("build/out/report.txt", "r")
            file("build/out/kept.txt", "old")
        }
        assertEquals(listOf("build/out/kept.txt", "build/out/report.txt"), recorded(kept).written, "rewritten with the same bytes too")
        assertTrue(recorded(kept).digests.isEmpty())

        var written = emptyList<String>()
        assertEquals(ClasspathFilesVerdict.Unchanged, rule(written = { written = it }))
        assertEquals(listOf("build/out/kept.txt", "build/out/report.txt"), written)
        rule(stamped = listOf("build/out/*.txt"), written = { written = it })
        assertEquals(emptyList(), written)
        written = listOf("untouched")
        rule(strict = false, written = { written = it })
        assertEquals(listOf("untouched"), written)
    }

    @Test
    fun `a file named as secret leaves no digest, and its readers run on every run`() {
        val hidden = aged(file("build/env/.env", "PIN=1234"))
        aged(file(stamp, "one"))
        val open = record(stamp, "build/env/.env")
        val kept = record(stamp, "build/env/.env", hides = { it.endsWith(".env") })

        assertEquals(setOf(stamp), recorded(kept).digests.keys)
        assertEquals(listOf("build/env/.env"), recorded(kept).written)
        val digest = recorded(open).digests.getValue("build/env/.env")
        assertFalse(digest in kept.values, "$kept")
        var written = emptyList<String>()
        assertEquals(ClasspathFilesVerdict.Unchanged, rule(written = { written = it }))
        assertEquals(listOf("build/env/.env"), written)
        assertFalse(digest in ReadByPath.stamp(map, root, text, null) { false }, "the selection record")

        hidden.delete()
        assertEquals(emptyList(), recorded(record("build/env/.env", hides = { true })).written, "one that is not there holds nothing")
    }

    @Test
    fun `a file read through a link is hidden when the file it leads to is named as secret`() {
        val secret = aged(file("secrets/db.properties", "PIN=1234"))
        val link = File(root, "build/cfg/db.properties").apply { parentFile.mkdirs() }
        org.junit.jupiter.api.Assumptions.assumeTrue(runCatching { Files.createSymbolicLink(link.toPath(), secret.toPath()) }.isSuccess)
        val protection = ValueDigests.Protection(listOf("secrets/db.properties"), null)

        val kept = record("build/cfg/db.properties", hides = { protection.hidesRead(root, it) })

        assertTrue(recorded(kept).digests.isEmpty(), "$kept")
        assertEquals(listOf("build/cfg/db.properties"), recorded(kept).written)
    }

    @Test
    fun `a file copied in with an old time while the tests ran is written, where the file system keeps the change's own time`() {
        val old = file("elsewhere/old.txt", "x").apply { setLastModified(1_000_000_000_000) }
        org.junit.jupiter.api.Assumptions.assumeTrue(runCatching { Files.getAttribute(old.toPath(), "unix:ctime") }.isSuccess)
        Thread.sleep(30)
        val kept = record("build/out/copy.txt") {
            val copy = File(root, "build/out/copy.txt").apply { parentFile.mkdirs() }
            Files.copy(old.toPath(), copy.toPath(), StandardCopyOption.COPY_ATTRIBUTES)
        }
        assertEquals(listOf("build/out/copy.txt"), recorded(kept).written)
    }

    @Test
    fun `a file a test deletes again counts for nothing while it stays gone`() {
        val kept = record("build/tmp/scratch.txt") { file("build/tmp/scratch.txt", "x").delete() }
        assertEquals(emptyList(), recorded(kept).written)
        assertEquals(ClasspathFilesVerdict.Unchanged, rule())
    }

    @Test
    fun `an entry of a jar off the classpath counts by its content, the jar read whole by all of it`() {
        val plugin = "build/libs/plugin.jar"
        fun build(x: String, y: String) = jar(plugin, "x.txt" to x, "y.txt" to y)
        aged(build("1", "1"))
        record("$plugin!/x.txt")
        aged(build("1", "2"))
        assertEquals(ClasspathFilesVerdict.Unchanged, rule())
        aged(build("2", "2"))
        assertEquals(listOf("$plugin!/x.txt"), assertIs<ClasspathFilesVerdict.Handed>(rule()).files)

        record(plugin)
        assertEquals(ClasspathFilesVerdict.Unchanged, rule())
        build("2", "3")
        assertEquals(listOf(plugin), assertIs<ClasspathFilesVerdict.Handed>(rule()).files)
    }

    @Test
    fun `a source file and an archive of any name count for their readers, an archive built again alike does not`() {
        val war = "build/libs/app.war"
        val source = "build/generated/Foo.java"
        fun build(time: Long, content: String) = File(root, war).apply {
            parentFile.mkdirs()
            ZipOutputStream(outputStream()).use { it.putNextEntry(ZipEntry("x.txt").apply { this.time = time }); it.write(content.toByteArray()); it.closeEntry() }
        }
        build(1_000_000_000_000, "x")
        aged(file(source, "class Foo {}"))
        record(war, source)
        build(1_500_000_000_000, "x")
        assertEquals(ClasspathFilesVerdict.Unchanged, rule())
        build(1_500_000_000_000, "y")
        file(source, "class Foo { }")
        assertEquals(listOf(source, war), assertIs<ClasspathFilesVerdict.Handed>(rule()).files)
        assertTrue(ClasspathFiles.stamped(ClasspathFiles.Moved(mapOf(source to "changed"), setOf(source)), listOf("build/**"), root).isNotEmpty())
    }

    @Test
    fun `each file is digested as the walk of a classpath digests it`() {
        val resources = file("build/resources/test/a.txt", "a\r\n").parentFile
        val library = jar("build/libs/lib.jar", "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nBuild-Time: 1\n\n", "x.txt" to "x")
        val walked = assertIs<ClasspathFiles.Walk.Found>(ClasspathFiles.walk(listOf(resources, library), emptyList(), root)).digests
            .filterKeys { !it.endsWith(ClasspathFiles.ATTRIBUTES_SUFFIX) && !it.endsWith(ClasspathFiles.DIRECTORIES_SUFFIX) }
        assertEquals(4, walked.size, walked.keys.toString())
        assertEquals(walked, walked.mapValues { (path, _) -> ClasspathFiles.digestAt(root, path, TrackedText(root)) })
    }

    @Test
    fun `a manifest only the class loader read counts by the attributes it takes`() {
        val plugin = "build/libs/plugin.jar"
        fun build(attribute: String) = jar(plugin, "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n$attribute\n\n")
        aged(build("Build-Time: 1"))
        val started = ReadByPath.started(table(), map, view().buildDirs.values)
        val kept = assertNotNull(
            ReadByPath.recorded(
                started, listOf(touch("$plugin!/META-INF/MANIFEST.MF", AgentContract.RESOURCE_LOADER)), view().buildDirs.values, emptyList(), root,
            )
        )
        CoverageDecoder.writeClasspathFilesTo(File(map, CoverageDecoder.RESOURCE_DIGESTS_FILE), kept)
        build("Build-Time: 2")
        assertEquals(ClasspathFilesVerdict.Unchanged, rule())
        build("Class-Path: other.jar")
        assertIs<ClasspathFilesVerdict.Moved>(rule())
    }

    @Test
    fun `the files Surefire hands each fork and JaCoCo's agent are no read of a test's`() {
        val kept = record("build/surefire/surefire1234tmp", "build/surefire/surefire_0567tmp", "build/surefire/surefirebooter89.jar!/META-INF/MANIFEST.MF",
            "build/tmp/.cache/expanded/zip_1/jacocoagent.jar!/jacoco.properties") {
            file("build/surefire/surefire1234tmp", "x")
            file("build/surefire/surefire_0567tmp", "x")
        }
        assertTrue(recorded(kept).digests.isEmpty() && recorded(kept).written.isEmpty(), kept.toString())
    }

    @Test
    fun `more reads than a walk may read leave no table`() {
        aged(file(stamp, "one"))
        val started = ReadByPath.started(table(), map, view().buildDirs.values)
        assertNull(ReadByPath.recorded(started, listOf(touch(stamp)), view().buildDirs.values, emptyList(), root, maxFiles = 1))
    }

    @Test
    fun `a start that cannot be read leaves no table, and the doctor finds nothing without a map`() {
        file(stamp, "one")
        val garbled = ReadByPath.started(table(), map, emptyList()).mapValues { (key, value) -> if (key.endsWith("#started")) "soon" else value }
        assertNull(ReadByPath.recorded(garbled, listOf(touch(stamp)), view().buildDirs.values, emptyList(), root))
        assertEquals(emptyList(), ReadByPath.readsNow(map, view().buildDirs.values, emptyList(), root))
    }

    @Test
    fun `a complement compares the files its record names, whatever map it has, and none without the setting`() {
        aged(file(stamp, "one"))
        record(stamp)
        fun reading(strict: Boolean = true, map: File = this.map) = SelectionRecord.Reading(
            "c", true, ":test", "", ":", "conf", if (strict) { recorded -> ReadByPath.stamp(map, root, text, recorded) { false } } else null,
        ) { "classpath" }
        val recorded = reading().forStart()
        assertEquals(setOf(stamp), ReadByPath.stamped(recorded.readByPath).keys)
        val elsewhere = File(map, "none")
        assertNull(reading().mismatchWith(recorded))
        assertNull(reading(map = elsewhere).mismatchWith(recorded), "a job with the record alone")

        file(stamp, "two")
        assertContains(assertNotNull(reading(map = elsewhere).mismatchWith(recorded)), stamp)
        assertNull(reading(strict = false).mismatchWith(recorded))
        assertContains(assertNotNull(reading().mismatchWith(reading(strict = false).forStart())), "buildOutputStrict")

        val start = SelectionRecord.Start("token", recorded, "late")
        val decoded = assertNotNull(SelectionRecord.Start.decode(start.encode()))
        assertEquals(recorded, decoded.stamp)
        assertEquals("late", decoded.lateConfiguration)
        assertNull(SelectionRecord.Start.decode(SelectionRecord.Start("token", recorded).encode())!!.lateConfiguration)
    }

    @Test
    fun `a file named as secret since the recording leaves no digest in a selection record, and a complement leaves nothing out`() {
        aged(file(stamp, "PIN=1234"))
        record(stamp, "build/env/.env", "build/env/gone.env")
        fun reading(vararg secret: String, map: File = this.map) = SelectionRecord.Reading(
            "c", true, ":test", "", ":", "conf", { recorded -> ReadByPath.stamp(map, root, text, recorded) { it in secret } },
        ) { "classpath" }
        val digest = ReadByPath.stamped(reading().forStart().readByPath).getValue(stamp)

        val listed = reading(stamp, "build/env/gone.env").forStart()
        assertEquals(mapOf("build/env/.env" to "absent", "build/env/gone.env" to "absent", stamp to "hidden"), ReadByPath.stamped(listed.readByPath))
        assertFalse(digest in listed.readByPath)
        for (complement in listOf(reading(stamp), reading(), reading(map = File(map, "none")))) {
            val mismatch = assertNotNull(complement.mismatchWith(listed))
            assertContains(mismatch, "$stamp, named as secret")
            assertFalse(digest in mismatch)
        }
        // A record made before the file was listed holds its digest, which still tells.
        assertNull(reading(stamp).mismatchWith(reading().forStart()))

        // Gone at the recording and there again, whatever the map says of it.
        file("build/env/.env", "PIN=4711")
        assertEquals("hidden", ReadByPath.stamped(reading("build/env/.env").forStart().readByPath)["build/env/.env"])
    }

    @Test
    fun `a result stands in for a run only while the files hold what the tests read, and the build cache keeps none`() {
        fun upToDate(narrows: Boolean = false, stamped: List<String> = emptyList()) = ReadByPath.upToDate(map, root, text, stamped, narrows)
        assertFalse(ReadByPath.cacheable(map), "no map says what the tests read")
        assertTrue(upToDate(narrows = true), "with no map the task is as Gradle has it")
        File(map, AgentContract.COVERAGE_FILE).writeText("")
        File(map, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("another")
        CoverageDecoder.writeClasspathFilesTo(File(map, CoverageDecoder.RESOURCE_DIGESTS_FILE), table())
        assertTrue(upToDate(), "a recording")
        assertFalse(upToDate(narrows = true), "a map that does not say which files its tests read")
        aged(file(stamp, "one"))
        record()
        assertTrue(ReadByPath.cacheable(map) && upToDate(narrows = true))

        record(stamp)
        assertFalse(ReadByPath.cacheable(map))
        assertTrue(upToDate(narrows = true))
        file(stamp, "two")
        assertFalse(upToDate())

        record("build/out/report.txt") { file("build/out/report.txt", "r") }
        assertTrue(upToDate(), "a recording")
        assertFalse(upToDate(narrows = true))
        assertTrue(upToDate(narrows = true, stamped = listOf("build/out/*")))
    }
}
