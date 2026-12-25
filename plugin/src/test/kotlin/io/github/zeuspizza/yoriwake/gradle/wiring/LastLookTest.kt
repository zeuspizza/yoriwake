package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.DigestMemo
import io.github.zeuspizza.yoriwake.gradle.change.ReadByPath
import io.github.zeuspizza.yoriwake.gradle.change.TrackedText
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LastLookTest {

    @Test
    fun `what a comparing action hands over reads back as written`(@TempDir dir: File) {
        val digests = mapOf("app/build/resources/test/a\tb.txt" to "d1", "lib/build/libs/x.jar!/new\nline" to "d2")

        LastLook.write(dir, File("/repo"), listOf("/out/app"), classes = true, digests, mapOf("<home>" to File("/gradle\thome")),
            leftOutUnder = mapOf("a\tb" to "a\tb/src/x\ny.txt"))
        val read = LastLook.read(LastLook.handOver(dir).readText())!!

        assertEquals(File("/repo").absolutePath, read.rootDir.absolutePath)
        assertEquals(mapOf("<home>" to File("/gradle\thome").absoluteFile), read.homes)
        assertEquals(listOf("/out/app"), read.buildDirs)
        assertEquals(true, read.classes)
        assertEquals(digests, read.digests)
        assertEquals(mapOf("a\tb" to "a\tb/src/x\ny.txt"), read.leftOutUnder)
        // Nothing of what the task hands its test JVM, whose variables may hold secrets.
        val kinds = LastLook.handOver(dir).readLines().map { it.substringBefore('\t') }.toSet()
        assertEquals(setOf("root", "classes", "build", "home", "file", "left-out-under", "end"), kinds)
    }

    @Test
    fun `a path handed over late forces only where the change set left a file out`(@TempDir root: File) {
        fun late(vararg handed: String, classpath: List<File> = emptyList()) = LastLook.handedLate(
            LastLook.Compared(root, emptyList(), classes = false, emptyMap(), leftOutUnder = mapOf("libs/beta" to "libs/beta/src/a.txt")), classpath,
        ) { handed.map { File(root, it) } }

        for (reaching in listOf("libs/beta", "libs/beta/src/other.txt", "libs")) {
            assertContains(assertNotNull(late("app", reaching), reaching), "libs/beta/src/a.txt")
        }
        for (elsewhere in listOf("", "..", "app", "libs/betamax", "libs/gamma")) assertNull(late(elsewhere), elsewhere)
        assertNull(late("libs/beta/build/classes", classpath = listOf(File(root, "libs/beta/build/classes"))))
        assertNull(LastLook.handedLate(LastLook.Compared(root, emptyList(), classes = false, emptyMap())) { error("read") })
        assertContains(
            assertNotNull(LastLook.handedLate(LastLook.Compared(root, emptyList(), false, emptyMap(), leftOutUnder = mapOf("b" to "b/x"))) { throw IOException("gone") }),
            "gone",
        )
    }

    @Test
    fun `a hand-over cut short or garbled reads as nothing`(@TempDir dir: File) {
        LastLook.write(dir, File("/repo"), emptyList(), classes = false, mapOf("a.txt" to "d1"))
        val text = LastLook.handOver(dir).readText()

        assertNull(LastLook.read(text.removeSuffix("end\n")))
        assertNull(LastLook.read("root\t/repo\nclasses\tmaybe\nend\n"))
        assertNull(LastLook.read("classes\tfalse\nend\n"))
        assertNull(LastLook.read("unknown\tx\n" + text))
    }

    @Test
    fun `a hand-over that could not be read forces without walking`() {
        val moved = LastLook.whatMoved(null) { error("walked") }

        assertContains(assertNotNull(moved), "could not be read back")
    }

    @Test
    fun `a walk that is refused or fails forces, naming why`() {
        val compared = LastLook.Compared(File("/repo"), emptyList(), classes = false, mapOf("a.txt" to "d1"))

        assertContains(assertNotNull(LastLook.whatMoved(compared) { ClasspathFiles.Walk.Refused("over budget") }), "over budget")
        assertContains(assertNotNull(LastLook.whatMoved(compared) { throw IOException("disk gone") }), "disk gone")
    }

    @Test
    fun `a classpath file rewritten since it was compared forces, one left alone does not`(@TempDir root: File) {
        val resources = File(root, "app/build/resources/test")
        val info = File(resources, "build-info.properties").apply { parentFile.mkdirs(); writeText("flavor=a\n") }
        val classpath = listOf(resources)
        val walk = { c: LastLook.Compared -> ClasspathFiles.walk(classpath, c.buildDirs, c.rootDir, classes = c.classes) }
        val digests = assertIs<ClasspathFiles.Walk.Found>(ClasspathFiles.walk(classpath, emptyList(), root)).digests
        val compared = LastLook.Compared(root, emptyList(), classes = false, digests)

        assertNull(LastLook.whatMoved(compared, walk = walk))

        info.writeText("flavor=b\n")

        assertContains(assertNotNull(LastLook.whatMoved(compared, walk = walk)), "build-info.properties")
    }

    @Test
    fun `a file read by path rewritten since it was compared forces, unless it is stamped or still absent`(@TempDir root: File) {
        val table = assertIs<ClasspathFiles.Walk.Found>(ClasspathFiles.table(emptyList(), emptyList(), root, emptyMap())).digests
        val read = File(root, "build/fixture/stamp.txt").apply { parentFile.mkdirs(); writeText("a") }
        val text = TrackedText(root)
        val paths = listOf("build/fixture/stamp.txt", "build/fixture/absent.txt")
        fun compared(stamped: List<String> = emptyList()) = LastLook.Compared(
            root, emptyList(), classes = false, table + ReadByPath.rows(ReadByPath.now(paths, root, text)), stamped = stamped,
        )
        val before = compared()
        val stamped = compared(listOf("build/fixture/*"))
        assertNull(LastLook.whatMoved(before) { LastLook.again(emptyList(), it) })

        read.writeText("b")

        assertContains(
            assertNotNull(LastLook.whatMoved(before) { LastLook.again(emptyList(), it) }),
            "build output this task's tests read changed after it was compared, while the task's own doFirst actions ran: build/fixture/stamp.txt (changed)",
        )
        assertNull(LastLook.whatMoved(stamped) { LastLook.again(emptyList(), it) })
    }

    @Test
    fun `a file the normalization ignores, rewritten since it was compared, does not force`(@TempDir root: File) {
        val resources = File(root, "app/build/resources/test")
        val receipt = File(resources, "org/build-receipt.properties").apply { parentFile.mkdirs(); writeText("time=1\n") }
        val info = File(resources, "build-info.properties").apply { writeText("flavor=a\n") }
        val classpath = listOf(resources)
        val walk = { c: LastLook.Compared -> ClasspathFiles.walk(classpath, c.buildDirs, c.rootDir, classes = c.classes) }
        val digests = assertIs<ClasspathFiles.Walk.Found>(ClasspathFiles.walk(classpath, emptyList(), root)).digests
        val normalization = RuntimeNormalization(listOf("org/build-receipt.properties"), listOf("bnd-lastmodified"))
        LastLook.write(File(root, "map").apply { mkdirs() }, root, emptyList(), classes = false, digests, normalization = normalization)
        val compared = assertNotNull(LastLook.read(LastLook.handOver(File(root, "map")).readText()))

        assertEquals(normalization, compared.normalization)
        receipt.writeText("time=2\n")
        assertNull(LastLook.whatMoved(compared, classpath, walk))
        // Without the classpath, no directory holds the file, so it is not taken as ignored.
        assertNotNull(LastLook.whatMoved(compared, walk = walk))

        info.writeText("flavor=b\n")
        assertContains(assertNotNull(LastLook.whatMoved(compared, classpath, walk)), "build-info.properties")
    }

    @Test
    fun `the last look digests a copy git converted as the comparing action did, under lineEndingsStrict or not`(@TempDir root: File) {
        fun git(vararg arguments: String) = assertEquals(
            0,
            ProcessBuilder(listOf("git", "-c", "user.email=t@e.com", "-c", "user.name=t", "-c", "commit.gpgsign=false") + arguments)
                .directory(root).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(),
        )
        val source = File(root, "src/a.txt").apply { parentFile.mkdirs(); writeText("one\n") }
        git("init", "-q")
        git("-c", "core.autocrlf=false", "add", ".")
        git("commit", "-q", "-m", "base")
        source.writeText("one\r\n")
        val resources = File(root, "build/resources/test").apply { mkdirs() }
        File(resources, "a.txt").writeText("one\r\n")
        val classpath = listOf(resources)

        // A selecting run's table, and a complement's, which holds the build's class files too.
        val homes = mapOf(ClasspathFiles.GRADLE_USER_HOME to File(root, "gradle-home"))
        for (classes in listOf(false, true)) {
            val digests = listOf(true, false).map { strict ->
                val text = TrackedText(root, byBytes = strict)
                val compared = assertIs<ClasspathFiles.Walk.Found>(
                    ClasspathFiles.table(classpath, emptyList(), root, homes, text = text, classes = classes)
                ).digests
                LastLook.write(File(root, "map").apply { mkdirs() }, root, emptyList(), classes, compared, homes, lineEndingsStrict = strict)
                val read = assertNotNull(LastLook.read(LastLook.handOver(File(root, "map")).readText()))

                assertEquals(strict, read.lineEndingsStrict)
                assertNull(LastLook.whatMoved(read, classpath) { LastLook.again(classpath, it) }, "strict $strict, classes $classes")
                compared
            }
            assertNotEquals(digests[0]["build/resources/test/a.txt"], digests[1]["build/resources/test/a.txt"])
        }
    }

    @Test
    fun `a stamped file rewritten since it was compared does not force, as the comparing action left it out`(@TempDir root: File) {
        val resources = File(root, "app/build/resources/test")
        val stamp = File(resources, "build-time.properties").apply { parentFile.mkdirs(); writeText("time=1\n") }
        val info = File(resources, "build-info.properties").apply { writeText("flavor=a\n") }
        val classpath = listOf(resources)
        val walk = { c: LastLook.Compared -> ClasspathFiles.walk(classpath, c.buildDirs, c.rootDir, classes = c.classes) }
        val digests = assertIs<ClasspathFiles.Walk.Found>(ClasspathFiles.walk(classpath, emptyList(), root)).digests
        LastLook.write(File(root, "map").apply { mkdirs() }, root, emptyList(), classes = false, digests, stamped = listOf("**/build-time.properties"))
        val compared = assertNotNull(LastLook.read(LastLook.handOver(File(root, "map")).readText()))

        assertEquals(listOf("**/build-time.properties"), compared.stamped)
        stamp.writeText("time=2\n")
        assertNull(LastLook.whatMoved(compared, walk = walk))

        info.writeText("flavor=b\n")
        assertContains(assertNotNull(LastLook.whatMoved(compared, walk = walk)), "build-info.properties")
    }

    @Test
    fun `a complement whose test JVM starts with another configuration than the record's forces, the same one does not`() {
        val record = record("late-a")

        assertNull(LastLook.configurationMoved(record) { "late-a" })
        assertContains(assertNotNull(LastLook.configurationMoved(record) { "late-b" }), "configuration")
    }

    @Test
    fun `a record copy that cannot be read, or names no late configuration, forces`() {
        assertNotNull(LastLook.configurationMoved(null) { "late-a" })
        assertNotNull(LastLook.configurationMoved(record(null)) { "late-a" })
        assertNotNull(LastLook.configurationMoved("garbled\n") { "late-a" })
        assertContains(assertNotNull(LastLook.configurationMoved(record("late-a")) { throw IOException("gone") }), "gone")
    }

    @Test
    fun `a selecting run's start gains the late configuration and keeps the early one`(@TempDir dir: File) {
        SelectionRecord.writeStart(dir, SelectionRecord.Start("token", stamp))

        assertNull(LastLook.addLateConfiguration(dir) { "late-a" })

        val start = assertNotNull(SelectionRecord.Start.decode(File(dir, SelectionRecord.START_FILE).readText()))
        assertEquals("token", start.token)
        assertEquals(stamp, start.stamp)
        assertEquals("late-a", start.lateConfiguration)
    }

    @Test
    fun `a start that cannot be completed is deleted`(@TempDir dir: File) {
        val file = File(dir, SelectionRecord.START_FILE)
        file.writeText("garbled")

        assertNotNull(LastLook.addLateConfiguration(dir) { "late-a" })
        assertFalse(file.exists())

        SelectionRecord.writeStart(dir, SelectionRecord.Start("token", stamp))

        assertNotNull(LastLook.addLateConfiguration(dir) { throw IOException("gone") })
        assertFalse(file.exists())
    }

    private val stamp = SelectionRecord.Stamp("c0ffee", true, ":test", "", ":", "classpath", "early")

    private fun record(late: String?): String = buildString {
        append("# test\toutcome\n")
        append("${AgentContract.NOTE_PREFIX}${AgentContract.VERSION_NOTE}\t${AgentContract.SELECTION_VERSION}\n")
        if (late != null) append("${AgentContract.NOTE_PREFIX}${AgentContract.STAMP_LATE_CONFIGURATION_NOTE}\t$late\n")
        append("${AgentContract.NOTE_PREFIX}${AgentContract.ROWS_NOTE}\t0\n")
    }

    @Test
    fun `a complement's hand-over names each file its doFirst moved, wherever the file lies`(@TempDir base: File) {
        val root = File(base, "repo")
        val home = File(base, "gradle-home")
        val user = File(base, "user")
        val classes = File(root, "app/build/classes").apply { mkdirs() }
        val own = File(classes, "A.class").apply { writeText("a") }
        val module = File(home, "caches/modules-2/files-2.1/g/a/1/sha/a-1.jar").apply { parentFile.mkdirs(); writeText("jar") }
        val transformed = File(home, "caches/8.14/transforms/abc/transformed/t.jar").apply { parentFile.mkdirs(); writeText("jar") }
        val local = File(user, ".m2/repository/g/l/1/l-1.jar").apply { parentFile.mkdirs(); writeText("jar") }
        val outside = File(base, "vendor/v.jar").apply { parentFile.mkdirs(); writeText("jar") }
        // Off the classpath, as `buildOutputStrict` has the selection record name it.
        val fixture = File(root, "app/build/fixtures/f.txt").apply { parentFile.mkdirs(); writeText("f") }
        val classpath = listOf(classes, module, transformed, local, outside)
        val homes = mapOf(ClasspathFiles.GRADLE_USER_HOME to home, ClasspathFiles.USER_HOME to user)
        val table = assertIs<ClasspathFiles.Walk.Found>(ClasspathFiles.table(classpath, emptyList(), root, homes, classes = true)).digests
        val byPath = ReadByPath.rows(ReadByPath.now(listOf("app/build/fixtures/f.txt"), root, TrackedText(root)))
        LastLook.write(base, root, emptyList(), classes = true, table + byPath, homes)
        val complement = LastLook.read(LastLook.handOver(base).readText())!!

        assertNull(LastLook.whatMoved(complement) { LastLook.again(classpath, it) })
        for (file in listOf(own, transformed, local, outside, fixture)) {
            val before = file.readText()
            file.writeText("other")
            assertContains(assertNotNull(LastLook.whatMoved(complement) { LastLook.again(classpath, it) }, "$file"), file.name)
            file.writeText(before)
        }
    }

    @Test
    fun `a transformed file rewritten after it was compared is seen, its length and time unchanged`(@TempDir base: File) {
        val root = File(base, "repo").apply { mkdirs() }
        val home = File(base, "gradle-home")
        val output = File(home, "caches/9.8.0/transforms/abc/transformed/classes")
        val inside = File(output, "dev/A.class").apply { parentFile.mkdirs(); writeText("one") }
        val classpath = listOf(output)
        val homes = mapOf(ClasspathFiles.GRADLE_USER_HOME to home)
        val table = assertIs<ClasspathFiles.Walk.Found>(
            ClasspathFiles.table(classpath, emptyList(), root, homes, digests = DigestMemo()),
        ).digests
        LastLook.write(base, root, emptyList(), classes = false, table, homes)
        val handed = LastLook.read(LastLook.handOver(base).readText())!!

        assertNull(LastLook.whatMoved(handed) { LastLook.again(classpath, it) })
        val time = java.nio.file.Files.getLastModifiedTime(inside.toPath())
        inside.writeText("two")
        java.nio.file.Files.setLastModifiedTime(inside.toPath(), time)
        assertNotNull(LastLook.whatMoved(handed) { LastLook.again(classpath, it) }, "its length and time are the ones compared")
    }

    @Test
    fun `the actions between the last look and the task's own are the ones the build placed there`() {
        val look = "Execute ${LastLook.NAME}"
        val own = "Execute executeTests"

        assertEquals(emptyList(), LastLook.afterLastLook(listOf("Execute doFirst", look, own, "Execute doLast")))
        assertEquals(
            listOf("Execute unnamed action", "an action without a name"),
            LastLook.afterLastLook(listOf(look, "Execute unnamed action", null, own, "Execute doLast")),
        )
    }

    @Test
    fun `every action after the last look counts when the task's own is not among them`() {
        val look = "Execute ${LastLook.NAME}"

        assertEquals(
            listOf("Execute unnamed action", "Execute doLast"),
            LastLook.afterLastLook(listOf("Execute doFirst", look, "Execute unnamed action", "Execute doLast")),
        )
    }

    @Test
    fun `no action counts as after the last look when it cannot be found or runs after the task's own`() {
        val look = "Execute ${LastLook.NAME}"

        assertEquals(emptyList(), LastLook.afterLastLook(listOf("Execute unnamed action", "Execute executeTests")))
        assertEquals(emptyList(), LastLook.afterLastLook(listOf("Execute executeTests", look, "Execute unnamed action")))
        assertEquals(emptyList(), LastLook.afterLastLook(List(3) { "Execute unnamed action" }))
        assertTrue(LastLook.isWrapped(List(3) { null }), "a build that wraps every action")
        assertFalse(LastLook.isWrapped(listOf("Execute doFirst", look, "Execute executeTests")))
    }
}
