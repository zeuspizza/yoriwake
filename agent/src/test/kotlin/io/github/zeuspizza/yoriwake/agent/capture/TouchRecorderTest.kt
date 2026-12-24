package io.github.zeuspizza.yoriwake.agent.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Paths
import java.util.function.Consumer
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What the read hooks' sink keeps: first touches of class and source files, nothing else. */
class TouchRecorderTest {

    private fun drained(recorder: TouchRecorder) = recorder.drain().map { it[0] to it[1] }

    /** [drained] without the calling class a foreign-function reason ends with. */
    private fun causes(recorder: TouchRecorder) = drained(recorder).map { it.first to it.second.substringBefore(": from ") }

    private val self = " from " + TouchRecorderTest::class.java.name

    /** Calls [hooked] at each level until the stack overflows, as a test that expects the overflow does. */
    private fun overflow(hooked: () -> Unit): Int {
        hooked()
        return overflow(hooked) + 1
    }

    /** Runs [work] [calls] frames down, so that a stack of one size overflows at another point of it. */
    private fun below(calls: Int, work: () -> Unit): Int = if (calls == 0) { work(); 0 } else below(calls - 1, work) + 1

    @Test
    fun `a stack that overflows in the recorder leaves the thread recording`(@TempDir root: File) {
        val lost = mutableListOf<String>()
        val sinks = mapOf<String, (TouchRecorder) -> Unit>(
            "lookup" to { it.lookup("java.util.ArrayList") },
            "read" to { it.read(File(root, "absent.txt")) },
            "stack" to { it.stack(StackTraceElement("dev.sample.A", "a", "A.java", 1)) },
            "listing" to { recorder -> recorder.listings.record(); recorder.listings.listed(root) },
            "database" to { it.guard(arrayOf<Any>(GuardHooks.DATABASE_SQL, "attach '${File(root, "a.db").path}' as a".toByteArray())) },
        )
        // A thread for each, its stack small so that it overflows soon.
        for ((name, sink) in sinks) for (round in 1..20) {
            // A database is looked up on disk at each call, some 10 ms on Windows, and a stack holds
            // thousands of them: called at every twentieth level, another one of the twenty in each round.
            val every = if (name == "database") 20 else 1
            val thread = Thread(null, {
                val recorder = TouchRecorder(root.path)
                recorder.incomplete = null
                val later = File(root, "later.txt").apply { writeText("a") }
                var level = round
                // The levels differ by round already, and calls above them would even that out.
                below(if (every == 1) round else 0) { runCatching { overflow { if (level++ % every == 0) sink(recorder) } } }
                recorder.read(later)
                if (recorder.incomplete() == null && drained(recorder).none { it.second == later.absolutePath }) lost += "$name $round"
            }, "overflow", 256L * 1024)
            thread.start()
            thread.join()
        }
        assertEquals(emptyList(), lost, "the read after the overflow is in the record, or the record says it is incomplete")
    }

    @Test
    fun `a class or source file read is kept once, and any other file is not`() {
        val recorder = TouchRecorder()
        recorder.read(File("build/classes/java/main/com/acme/Codec.class"))
        recorder.read(Paths.get("src/main/kotlin/com/acme/Utils.kt"))
        recorder.read(File("build/classes/java/main/com/acme/Codec.class"))
        recorder.read(File("src/test/resources/registry.yaml"))

        assertEquals(
            listOf(
                AgentContract.TOUCH_READ to File("build/classes/java/main/com/acme/Codec.class").path,
                AgentContract.TOUCH_READ to Paths.get("src/main/kotlin/com/acme/Utils.kt").toString(),
            ),
            drained(recorder),
        )
        assertEquals(emptyList(), drained(recorder), "a drain empties")
    }

    @Test
    fun `a file read beneath the root is kept once by its absolute path, and one elsewhere is not`(
        @TempDir root: File,
        @TempDir elsewhere: File,
    ) {
        val stamp = File(root, "build/resources/test/info.properties").apply { parentFile.mkdirs(); writeText("a") }
        val outside = File(elsewhere, "scratch.txt").apply { writeText("b") }
        val recorder = TouchRecorder(root.path)
        recorder.read(stamp)
        recorder.read(Paths.get(stamp.path))
        recorder.read(outside)
        recorder.read(File(root, "build/classes/java/main/com/acme/Codec.class"))

        assertEquals(
            listOf(
                AgentContract.TOUCH_RESOURCE to stamp.absolutePath,
                AgentContract.TOUCH_READ to File(root, "build/classes/java/main/com/acme/Codec.class").path,
            ),
            drained(recorder),
        )
    }

    @Test
    fun `a file read through a link to the root is kept`(@TempDir dir: File) {
        val root = File(dir, "root").apply { mkdirs() }
        val link = java.nio.file.Files.createSymbolicLink(File(dir, "link").toPath(), root.toPath()).toFile()
        File(root, "info.properties").writeText("a")
        val recorder = TouchRecorder(root.path)
        recorder.read(File(link, "info.properties"))

        assertEquals(
            listOf(
                AgentContract.TOUCH_RESOURCE to File(link, "info.properties").absolutePath,
                AgentContract.TOUCH_RESOURCE to File(root, "info.properties").toPath().toRealPath().toString(),
            ),
            drained(recorder),
        )
    }

    /** Whether [dir]'s file system finds a name in another letter case, as macOS and Windows do. */
    private fun caseInsensitive(dir: File): Boolean {
        val probe = File(dir, "case-probe").apply { writeText("") }
        return File(dir, "CASE-PROBE").exists().also { probe.delete() }
    }

    @Test
    fun `a file read in another letter case below the root is kept under its case on disk too`(@TempDir root: File) {
        assumeTrue(caseInsensitive(root), "the file system tells letter cases apart")
        val file = File(root, "app/info.properties").apply { parentFile.mkdirs(); writeText("a") }
        val recorder = TouchRecorder(root.path)
        recorder.read(File(root, "APP/info.properties"))

        assertEquals(
            listOf(
                AgentContract.TOUCH_RESOURCE to File(root, "APP/info.properties").absolutePath,
                AgentContract.TOUCH_RESOURCE to file.toPath().toRealPath().toString(),
            ),
            drained(recorder),
        )
    }

    @Test
    fun `a file read through a link inside the root is kept under the file it reached, after the link is gone`(
        @TempDir root: File,
    ) {
        val file = File(root, "app/info.properties").apply { parentFile.mkdirs(); writeText("a") }
        val link = java.nio.file.Files.createSymbolicLink(File(root, "alias").toPath(), File(root, "app").toPath())
        val recorder = TouchRecorder(root.path)
        recorder.read(File(link.toFile(), "info.properties"))
        java.nio.file.Files.delete(link)

        assertEquals(
            listOf(
                AgentContract.TOUCH_RESOURCE to File(link.toFile(), "info.properties").absolutePath,
                AgentContract.TOUCH_RESOURCE to file.toPath().toRealPath().toString(),
            ),
            drained(recorder),
        )
    }

    @Test
    fun `a jar entry read through another letter case of the jar's path is kept under its case on disk too`(
        @TempDir root: File,
    ) {
        assumeTrue(caseInsensitive(root), "the file system tells letter cases apart")
        val jar = File(root, "lib.jar")
        ZipOutputStream(jar.outputStream()).use { it.putNextEntry(ZipEntry("x.properties")); it.closeEntry() }
        val recorder = TouchRecorder(root.path)
        ZipFile(File(root, "LIB.jar")).use { zip -> recorder.read(arrayOf<Any>(zip, zip.getEntry("x.properties"))) }

        assertEquals(
            listOf(
                AgentContract.TOUCH_RESOURCE to "${File(root, "LIB.jar").absolutePath}!/x.properties",
                AgentContract.TOUCH_RESOURCE to "${jar.toPath().toRealPath()}!/x.properties",
            ),
            drained(recorder),
        )
    }

    /** A same-file check that takes [alias] for the root, standing in for a bind mount or a drive alias. */
    private fun aliasOf(root: File, alias: File) = TouchRecorder.SameFile { a, b ->
        (a == alias.toPath().toRealPath() && b == java.nio.file.Paths.get(root.absolutePath + File.separator)) ||
            java.nio.file.Files.isSameFile(a, b)
    }

    @Test
    fun `a file read through another name for the root is kept beneath the root`(
        @TempDir root: File,
        @TempDir mount: File,
    ) {
        File(mount, "build/x.properties").apply { parentFile.mkdirs(); writeText("a") }
        val recorder = TouchRecorder(root.path, aliasOf(root, mount))
        recorder.read(File(mount, "build/x.properties"))

        assertEquals(
            listOf(AgentContract.TOUCH_RESOURCE to File(root, "build/x.properties").absolutePath),
            drained(recorder),
        )
    }

    @Test
    fun `a file read through a link outside the root into another name for the root is kept beneath the root`(
        @TempDir root: File,
        @TempDir mount: File,
        @TempDir elsewhere: File,
    ) {
        val file = File(mount, "build/x.properties").apply { parentFile.mkdirs(); writeText("a") }
        val link = java.nio.file.Files.createSymbolicLink(File(elsewhere, "x.properties").toPath(), file.toPath())
        val recorder = TouchRecorder(root.path, aliasOf(root, mount))
        recorder.read(link.toFile())

        assertEquals(
            listOf(AgentContract.TOUCH_RESOURCE to File(root, "build/x.properties").absolutePath),
            drained(recorder),
        )
    }

    @Test
    fun `a link inside the root pointed elsewhere between two reads is followed both times`(@TempDir root: File) {
        File(root, "a/info.properties").apply { parentFile.mkdirs(); writeText("a") }
        File(root, "b/info.properties").apply { parentFile.mkdirs(); writeText("b") }
        val link = File(root, "alias").toPath()
        val recorder = TouchRecorder(root.path)
        java.nio.file.Files.createSymbolicLink(link, File(root, "a").toPath())
        recorder.read(File(link.toFile(), "info.properties"))
        java.nio.file.Files.delete(link)
        java.nio.file.Files.createSymbolicLink(link, File(root, "b").toPath())
        recorder.read(File(link.toFile(), "info.properties"))

        assertTrue(File(root, "b/info.properties").toPath().toRealPath().toString() in drained(recorder).map { it.second })
    }

    /** A recorder whose listing hooks are in place, so it is told of each link the JVM makes. */
    private fun linkWatching(root: File) =
        TouchRecorder(root.path).apply { recordListings(ReadHooks.Installed(null, null, null)) }

    /** Links [link] to [target], as the JVM's own call of `createSymbolicLink` reports it. */
    private fun TouchRecorder.linked(link: File, target: String) {
        listings.listed(arrayOf<Any>(link.toPath(), Paths.get(target)))
        java.nio.file.Files.createSymbolicLink(link.toPath(), Paths.get(target))
    }

    private fun resolved(file: File) = AgentContract.TOUCH_RESOURCE to file.toPath().toRealPath().toString()

    @Test
    fun `a file read through a link made where an earlier read found nothing is kept`(@TempDir root: File) {
        val guide = File(root, "docs/guide.md").apply { parentFile.mkdirs(); writeText("a") }
        val latest = File(root, "docs/latest.md")
        // Not told of the link: a file that was missing is asked about again whoever makes it.
        val recorder = TouchRecorder(root.path)
        recorder.read(latest)
        java.nio.file.Files.createSymbolicLink(latest.toPath(), Paths.get("guide.md"))
        recorder.read(latest)

        assertTrue(resolved(guide) in drained(recorder))
    }

    @Test
    fun `a file read through a link that led out of the root before is kept`(@TempDir root: File, @TempDir elsewhere: File) {
        val guide = File(root, "docs/guide.md").apply { parentFile.mkdirs(); writeText("a") }
        val outside = File(elsewhere, "guide.md").apply { writeText("b") }
        val latest = File(root, "docs/latest.md")
        val recorder = TouchRecorder(root.path)
        java.nio.file.Files.createSymbolicLink(latest.toPath(), outside.toPath())
        recorder.read(latest)
        java.nio.file.Files.delete(latest.toPath())
        java.nio.file.Files.createSymbolicLink(latest.toPath(), Paths.get("guide.md"))
        recorder.read(latest)

        assertTrue(resolved(guide) in drained(recorder))
    }

    @Test
    fun `a file read through a link that took a plain file's place is kept`(@TempDir root: File) {
        val guide = File(root, "docs/guide.md").apply { parentFile.mkdirs(); writeText("a") }
        val latest = File(root, "docs/latest.md").apply { writeText("b") }
        val recorder = linkWatching(root)
        recorder.read(latest)
        latest.delete()
        recorder.linked(latest, "guide.md")
        recorder.read(latest)

        assertTrue(resolved(guide) in drained(recorder))
    }

    @Test
    fun `without the listing hooks no path is remembered, since a link goes unseen`(@TempDir root: File) {
        val guide = File(root, "docs/guide.md").apply { parentFile.mkdirs(); writeText("a") }
        val latest = File(root, "docs/latest.md").apply { writeText("b") }
        val recorder = TouchRecorder(root.path).apply { recordListings(ReadHooks.Installed("missing", null, null)) }
        recorder.read(latest)
        latest.delete()
        java.nio.file.Files.createSymbolicLink(latest.toPath(), Paths.get("guide.md"))
        recorder.read(latest)

        assertTrue(resolved(guide) in drained(recorder))
    }

    /** Asks [recorder] after [file] as this test's own code. */
    private fun ask(recorder: TouchRecorder, vararg files: Any) = files.forEach(recorder.reads::attribute)

    @Test
    fun `a query of a class, source or other file beneath the root is a read of it, there or not`(@TempDir root: File, @TempDir elsewhere: File) {
        val recorder = TouchRecorder(root.path)
        val type = File(root, "build/classes/com/acme/Codec.class").apply { parentFile.mkdirs(); writeText("a") }
        val source = File(root, "src/Codec.java").apply { parentFile.mkdirs(); writeText("a") }
        val guide = File(root, "docs/guide.md").apply { parentFile.mkdirs(); writeText("a") }
        val missing = File(root, "docs/missing.md")
        ask(recorder, type, source.toPath(), guide, missing, File(elsewhere, "scratch.txt").apply { writeText("a") })

        assertEquals(
            listOf(
                AgentContract.TOUCH_READ to type.path, AgentContract.TOUCH_READ to source.path,
                AgentContract.TOUCH_RESOURCE to source.path, AgentContract.TOUCH_RESOURCE to guide.path,
                AgentContract.TOUCH_RESOURCE to missing.path,
            ),
            drained(recorder),
        )
    }

    @Test
    fun `a query of a directory or an archive is no read`(@TempDir root: File) {
        val recorder = TouchRecorder(root.path)
        val archive = { name: String ->
            File(root, name).also { jar -> ZipOutputStream(jar.outputStream()).use { it.putNextEntry(ZipEntry("a/A.class")); it.closeEntry() } }
        }
        ask(recorder, File(root, "docs").apply { mkdirs() }, archive("lib.jar"), archive("lib.zip"), File(root, "missing.jar"))
        // As code that looks for the top of a repository does.
        ask(recorder, File(root, "../.git-absent"), File(root, "docs/../../settings-absent.gradle"))

        assertEquals(emptyList(), drained(recorder))
    }

    @Test
    fun `a path queried in discovery is a read again once the plan started, and through a link made since`(@TempDir root: File) {
        val guide = File(root, "docs/guide.md").apply { parentFile.mkdirs(); writeText("a") }
        val latest = File(root, "docs/latest.md")
        val recorder = linkWatching(root)
        ask(recorder, latest)
        recorder.drain()
        recorder.planStarted()
        ask(recorder, latest)
        assertEquals(listOf(AgentContract.TOUCH_RESOURCE to latest.path), drained(recorder))
        recorder.linked(latest, "guide.md")
        ask(recorder, latest)

        assertTrue(resolved(guide) in drained(recorder))
    }

    @Test
    fun `a query the JDK makes for itself is no read`(@TempDir root: File) {
        val guide = File(root, "docs/guide.md").apply { parentFile.mkdirs(); writeText("a") }
        val recorder = TouchRecorder(root.path)
        // The first frame past the agent's stands for the hooked method: here the list, whose caller is the JDK's stream.
        java.util.stream.Stream.of<Any>(guide).forEach(recorder.reads::attribute)

        assertEquals(emptyList(), drained(recorder))
    }

    @Test
    fun `a file looked for in vain through a link is kept where the link leads too`(@TempDir root: File, @TempDir elsewhere: File) {
        val real = File(root, "real").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(File(root, "alias").toPath(), Paths.get("real"))
        java.nio.file.Files.createSymbolicLink(File(root, "dangling.md").toPath(), Paths.get("real/later.md"))
        java.nio.file.Files.createSymbolicLink(File(elsewhere, "project").toPath(), root.toPath())
        val recorder = TouchRecorder(root.path)
        listOf(File(root, "alias/new.md"), File(root, "dangling.md"), File(elsewhere, "project/real/third.md")).forEach(recorder::read)

        val kept = drained(recorder).map { it.second }
        for (name in listOf("new.md", "later.md", "third.md")) assertTrue(File(real, name).path in kept, "$name: $kept")
    }

    @Test
    fun `a class file read through a link named as another class is a read of both`(@TempDir root: File) {
        val codec = File(root, "Codec.class").apply { writeText("a") }
        val link = java.nio.file.Files.createSymbolicLink(File(root, "Alias.class").toPath(), Paths.get("Codec.class")).toFile()
        val recorder = TouchRecorder(root.path)
        recorder.read(link)

        assertEquals(
            listOf(AgentContract.TOUCH_READ to link.path, AgentContract.TOUCH_READ to codec.toPath().toRealPath().toString()),
            drained(recorder),
        )
    }

    @Test
    fun `a class file read through a link to its directory is a read of the class by its own place`(@TempDir root: File) {
        val codec = File(root, "build/classes/com/acme/Codec.class").apply { parentFile.mkdirs(); writeText("a") }
        java.nio.file.Files.createSymbolicLink(File(root, "short").toPath(), codec.parentFile.toPath())
        val recorder = TouchRecorder(root.path)
        recorder.read(File(root, "short/Codec.class"))

        assertTrue(AgentContract.TOUCH_READ to codec.toPath().toRealPath().toString() in drained(recorder))
    }

    @Test
    fun `a file read by a path that climbs out of the root is not kept, and one that comes back is`(@TempDir dir: File) {
        val root = File(dir, "root").apply { mkdirs() }
        File(root, "docs").mkdirs()
        File(dir, "outside.md").writeText("a")
        val inside = File(root, "inside.md").apply { writeText("a") }
        val recorder = TouchRecorder(root.path)
        recorder.read(File(root, "../outside.md"))
        recorder.read(File(root, "docs/../../outside.md"))
        recorder.read(File(root, "docs/../../missing.md"))
        assertEquals(emptyList(), drained(recorder))

        val back = File(root, "docs/../inside.md")
        recorder.read(back)
        assertTrue(drained(recorder).any { File(it.second).toPath().normalize() == inside.toPath() })
    }

    @Test
    fun `a file is kept by its name where the file system refuses to resolve it`(@TempDir root: File, @TempDir elsewhere: File) {
        val file = File(root, "data.txt").apply { writeText("a") }
        val listed = File(root, "docs").apply { mkdirs() }
        val refusals = listOf(java.nio.file.FileSystemException("Incorrect function"), SecurityException("not asked"))
        for (refusal in refusals) {
            val recorder = TouchRecorder(root.path)
            recorder.incomplete = null
            recorder.reads.realPaths = ResourceReads.RealPath { throw refusal }
            recorder.read(file)
            recorder.read(File(elsewhere, "other.txt"))

            assertEquals(listOf(AgentContract.TOUCH_RESOURCE to file.absolutePath), drained(recorder), "$refusal")
            assertEquals(null, recorder.incomplete, "$refusal")
        }
        val reads = TouchRecorder(root.path).reads.apply { realPaths = ResourceReads.RealPath { throw refusals.first() } }
        assertEquals(listOf(listed.path), reads.directoryRecordedAs(listed.path))
    }

    @Test
    fun `a file looked for in vain by the root's resolved path is kept beneath the root as given alone`(@TempDir dir: File) {
        val real = File(dir, "real/root").apply { mkdirs() }.toPath().toRealPath().toFile()
        val given = File(java.nio.file.Files.createSymbolicLink(File(dir, "way").toPath(), real.parentFile.toPath()).toFile(), "root")
        val recorder = TouchRecorder(given.path)
        recorder.read(File(real, "absent.txt"))

        // The other form would name no file the decoder can place, which counts as every file.
        assertEquals(listOf(AgentContract.TOUCH_RESOURCE to File(given, "absent.txt").path), drained(recorder))
    }

    @Test
    fun `a directory outside the root is asked about again until it is there`(@TempDir root: File, @TempDir elsewhere: File) {
        val config = File(root, "config").apply { mkdirs() }
        val linked = File(elsewhere, "cfg")
        val recorder = linkWatching(root)
        recorder.read(File(linked, "absent.txt"))
        // By another process: this JVM is told of no link.
        java.nio.file.Files.createSymbolicLink(linked.toPath(), config.toPath())
        recorder.read(File(linked, "absent.txt"))

        assertTrue(AgentContract.TOUCH_RESOURCE to File(config, "absent.txt").path in drained(recorder))
    }

    @Test
    fun `a file whose name no Path takes is kept by it`(@TempDir root: File) {
        val name = File(root, "a\u0000b.txt")
        val recorder = TouchRecorder(root.path)
        recorder.read(name)

        assertEquals(listOf(AgentContract.TOUCH_RESOURCE to name.absolutePath), drained(recorder))
    }

    @Test
    fun `a file that is no class, read through a link named as one, is a read of the file`(@TempDir root: File) {
        val data = File(root, "data.bin").apply { writeText("a") }
        val link = java.nio.file.Files.createSymbolicLink(File(root, "Data.class").toPath(), Paths.get("data.bin")).toFile()
        val recorder = TouchRecorder(root.path)
        recorder.read(link)

        assertTrue(resolved(data) in drained(recorder))
    }

    @Test
    fun `a file looked for in vain again and again places its directory once`(@TempDir root: File) {
        File(root, "docs").mkdirs()
        val recorder = linkWatching(root)
        val asked = mutableListOf<String>()
        recorder.reads.realPaths = ResourceReads.RealPath { asked += it.toString(); it.toRealPath() }
        repeat(5) { recorder.read(File(root, "docs/absent-$it.txt")) }

        assertEquals(1, asked.count { it == File(root, "docs").path }, asked.toString())
    }

    @Test
    fun `a class file read through a link under another name is a read of the class`(@TempDir root: File) {
        val codec = File(root, "build/classes/com/acme/Codec.class").apply { parentFile.mkdirs(); writeText("a") }
        val link = File(codec.parentFile, "codec.bin")
        java.nio.file.Files.createSymbolicLink(link.toPath(), Paths.get("Codec.class"))
        val recorder = TouchRecorder(root.path)
        recorder.read(link)

        assertTrue(AgentContract.TOUCH_READ to codec.toPath().toRealPath().toString() in drained(recorder))

        val asked = TouchRecorder(root.path)
        ask(asked, link)
        assertTrue(AgentContract.TOUCH_READ to codec.toPath().toRealPath().toString() in drained(asked), "asked after")
    }

    @Test
    fun `a jar entry read through another name for the root is kept beneath the root`(
        @TempDir root: File,
        @TempDir mount: File,
    ) {
        val jar = File(mount, "lib.jar")
        ZipOutputStream(jar.outputStream()).use { it.putNextEntry(ZipEntry("x.properties")); it.closeEntry() }
        val recorder = TouchRecorder(root.path, aliasOf(root, mount))
        ZipFile(jar).use { zip -> recorder.read(arrayOf<Any>(zip, zip.getEntry("x.properties"))) }

        assertEquals(
            listOf(AgentContract.TOUCH_RESOURCE to "${File(root, "lib.jar").absolutePath}!/x.properties"),
            drained(recorder),
        )
    }

    @Test
    fun `a read whose place cannot be told is kept as given, which counts as a read of every file`(
        @TempDir root: File,
        @TempDir elsewhere: File,
    ) {
        val file = File(elsewhere, "x.properties").apply { writeText("a") }
        val recorder = TouchRecorder(root.path) { _, _ -> throw java.io.IOException("cannot tell") }
        recorder.read(file)

        assertEquals(listOf(AgentContract.TOUCH_RESOURCE to file.absolutePath), drained(recorder))
    }

    @Test
    fun `a read of a file that is not there, outside the root, is not kept`(@TempDir root: File, @TempDir elsewhere: File) {
        val recorder = TouchRecorder(root.path) { _, _ -> throw java.io.IOException("cannot tell") }
        recorder.read(File(elsewhere, "missing.properties"))

        assertEquals(emptyList(), drained(recorder))
    }

    private val windows = System.getProperty("os.name").startsWith("Windows")

    @Test
    fun `a file read through a short name below the root is kept under its long name too`(@TempDir root: File) {
        assumeTrue(windows, "short names are Windows'")
        val file = File(root, "longdirectoryname/info.properties").apply { parentFile.mkdirs(); writeText("a") }
        val short = ProcessBuilder("cmd", "/c", "for %I in (\"${file.parentFile.absolutePath}\") do @echo %~sI")
            .redirectErrorStream(true).start().inputStream.bufferedReader().readText().trim()
        assumeTrue(short.isNotEmpty() && !short.endsWith("longdirectoryname", ignoreCase = true),
            "this volume keeps no short names: $short")
        val recorder = TouchRecorder(root.path)
        recorder.read(File(short, "info.properties"))

        val recorded = drained(recorder).map { it.second }
        val long = file.canonicalPath
        assertTrue(long in recorded, "read as $short\\info.properties, recorded $recorded, not $long")
    }

    @Test
    fun `a file read through a drive letter given to a directory above the root is kept`(@TempDir dir: File) {
        assumeTrue(windows, "drive letters are Windows'")
        val root = File(dir, "root").apply { mkdirs() }
        File(root, "info.properties").writeText("a")
        val letter = ('P'..'Z').firstOrNull { !File("$it:\\").exists() }
        assumeTrue(letter != null, "no free drive letter")
        assertEquals(0, ProcessBuilder("subst", "$letter:", dir.absolutePath).start().waitFor())
        try {
            val recorder = TouchRecorder(root.path)
            recorder.read(File("$letter:\\root\\info.properties"))

            // Kept beneath the root, or as given when the drive resolves to it: never widened.
            val given = File("$letter:\\root\\info.properties").absolutePath
            assertTrue(drained(recorder).map { it.second } in setOf(listOf(given), listOf(File(root, "info.properties").absolutePath)))
        } finally {
            ProcessBuilder("subst", "$letter:", "/d").start().waitFor()
        }
    }

    @Test
    fun `a jar entry read beneath the root is kept by the jar's path and the entry's name`(@TempDir root: File) {
        val jar = File(root, "lib/build/libs/lib.jar").apply { parentFile.mkdirs() }
        ZipOutputStream(jar.outputStream()).use {
            it.putNextEntry(ZipEntry("META-INF/MANIFEST.MF")); it.closeEntry()
            it.putNextEntry(ZipEntry("build-info.properties")); it.closeEntry()
        }
        val recorder = TouchRecorder(root.path)
        ZipFile(jar).use { zip ->
            recorder.read(arrayOf<Any>(zip, zip.getEntry("build-info.properties")))
            // Read by a test, not by the JDK's class loader.
            recorder.read(arrayOf<Any>(zip, zip.getEntry("META-INF/MANIFEST.MF")))
        }

        assertEquals(
            listOf(
                AgentContract.TOUCH_RESOURCE to "${jar.absolutePath}!/build-info.properties",
                AgentContract.TOUCH_RESOURCE to "${jar.absolutePath}!/META-INF/MANIFEST.MF",
            ),
            drained(recorder),
        )
    }

    @Test
    fun `a jar read whole beneath the root is a jar touch and a read of the jar`(@TempDir root: File) {
        val jar = File(root, "lib.jar")
        ZipOutputStream(jar.outputStream()).use { it.putNextEntry(ZipEntry("x.properties")); it.closeEntry() }
        val recorder = TouchRecorder(root.path)
        recorder.read(jar)

        assertEquals(
            listOf(AgentContract.TOUCH_JAR to jar.absolutePath, AgentContract.TOUCH_RESOURCE to jar.absolutePath),
            drained(recorder),
        )
    }

    @Test
    fun `a source file read beneath the root is kept by its path too, and a class file only as a read`(
        @TempDir root: File,
    ) {
        val snippet = File(root, "docs/snippets/Example.kt").apply { parentFile.mkdirs(); writeText("fun main() {}") }
        val compiled = File(root, "build/classes/Codec.class").apply { parentFile.mkdirs(); writeText("x") }
        val recorder = TouchRecorder(root.path)
        recorder.read(snippet)
        recorder.read(compiled)

        assertEquals(
            listOf(
                AgentContract.TOUCH_READ to snippet.path,
                AgentContract.TOUCH_RESOURCE to snippet.absolutePath,
                AgentContract.TOUCH_READ to compiled.path,
            ),
            drained(recorder),
        )
    }

    @Test
    fun `a source file read outside the root is kept only as a read`(@TempDir root: File, @TempDir elsewhere: File) {
        val snippet = File(elsewhere, "Example.kt").apply { writeText("fun main() {}") }
        val recorder = TouchRecorder(root.path)
        recorder.read(snippet)

        assertEquals(listOf(AgentContract.TOUCH_READ to snippet.path), drained(recorder))
    }

    @Test
    fun `a manifest read from project code is not the class loader's`() {
        assertFalse(TouchRecorder.loaderReadingManifest())
    }

    @Test
    fun `without a root no file but a class or source file is kept`(@TempDir root: File) {
        val recorder = TouchRecorder()
        recorder.read(File(root, "info.properties").apply { writeText("a") })

        assertEquals(emptyList(), drained(recorder))
    }

    @Test
    fun `a jar entry read is kept by its entry name`(@TempDir dir: File) {
        val jar = File(dir, "lib.jar")
        ZipOutputStream(jar.outputStream()).use { it.putNextEntry(ZipEntry("com/acme/A.class")); it.closeEntry() }
        val recorder = TouchRecorder()
        ZipFile(jar).use { zip -> recorder.read(arrayOf<Any>(zip, zip.getEntry("com/acme/A.class"))) }

        assertEquals(listOf(AgentContract.TOUCH_READ to "com/acme/A.class"), drained(recorder))
    }

    @Test
    fun `a class file read by project code running inside a class definition is a read`(@TempDir dir: File) {
        File(dir, "com/acme/Other.class").apply { parentFile.mkdirs() }.writeBytes(classBytes("com/acme/Other"))
        val recorder = TouchRecorder()
        var ran = false
        standin.PermissionsReader(dir) {
            recorder.read(File("build/classes/java/main/com/acme/Codec.class"))
            ran = true
        }.use { it.loadClass("com.acme.Other") }

        assertTrue(ran, "the loader's getPermissions ran while it defined the class")
        assertEquals(listOf(AgentContract.TOUCH_READ to File("build/classes/java/main/com/acme/Codec.class").path), drained(recorder))
    }

    /**
     * A loader that reads the class file it is defining from its `getPermissions`. Declared in the
     * agent's own package, so its frame is passed over with the agent's and only the JDK's frames
     * stand between the read and the definition, as when the JDK reads a class file to define it.
     */
    private class JdkOnlyReader(private val dir: File, private val recorder: TouchRecorder) :
        java.net.URLClassLoader(arrayOf(dir.toURI().toURL()), null) {
        var ran = false

        override fun getPermissions(codesource: java.security.CodeSource?): java.security.PermissionCollection {
            recorder.read(File(dir, "com/acme/Other.class"))
            ran = true
            return super.getPermissions(codesource)
        }
    }

    @Test
    fun `a class file read with only the JDK's frames between it and the definition is not a read`(@TempDir dir: File) {
        File(dir, "com/acme/Other.class").apply { parentFile.mkdirs() }.writeBytes(classBytes("com/acme/Other"))
        val recorder = TouchRecorder()
        val loader = JdkOnlyReader(dir, recorder)
        loader.use { it.loadClass("com.acme.Other") }

        assertTrue(loader.ran, "the loader's getPermissions ran while it defined the class")
        assertEquals(emptyList(), drained(recorder))
    }

    @Test
    fun `a jar opened by something other than the JDK's zip code counts as every class in it`(@TempDir dir: File) {
        val recorder = TouchRecorder()
        recorder.read(File(dir, "scanned.jar"))

        assertEquals(listOf(AgentContract.TOUCH_JAR to File(dir, "scanned.jar").absolutePath), drained(recorder))
    }

    private fun zipOf(file: File, vararg entries: Pair<String, ByteArray>): File {
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
        }
        return file
    }

    @Test
    fun `an archive of any name, or none, opened by something other than the JDK's zip code counts by its content`(
        @TempDir dir: File,
    ) {
        val recorder = TouchRecorder()
        val archives = listOf("app.war", "app.ear", "lib.aar", "classes.zip", "bundle")
            .map { zipOf(File(dir, it), "com/acme/A.class" to ByteArray(1)) }
        // A launch script ahead of the archive, as a fully executable jar carries.
        val scripted = File(dir, "app.run").apply {
            writeBytes("#!/bin/sh\nexit 0\n".toByteArray() + zipOf(File(dir, "plain"), "com/acme/B.class" to ByteArray(1)).readBytes())
        }
        val text = File(dir, "notes.bin").apply { writeText("PK is not enough on its own, a zip needs its signature") }
        // A zip of data names no class, so a temporary one gone before the records are read cannot
        // count as every class.
        val sheet = zipOf(File(dir, "report.xlsx"), "xl/workbook.xml" to "<workbook/>".toByteArray())
        val nested = zipOf(File(dir, "dist.tar"), "lib/inner.jar" to zipOf(File(dir, "inner"), "a.txt" to ByteArray(1)).readBytes())
        (archives + scripted + text + sheet).forEach(recorder::read)
        recorder.read(nested)

        assertEquals(
            (archives + scripted + nested).map { AgentContract.TOUCH_JAR to it.absolutePath },
            drained(recorder),
        )
    }

    @Test
    fun `an archive entry that is an archive itself counts as every class in the outer archive`(@TempDir dir: File) {
        val inner = zipOf(File(dir, "inner"), "com/acme/A.class" to ByteArray(1)).readBytes()
        val outer = zipOf(File(dir, "outer.war"), "WEB-INF/lib/inner.jar" to inner, "index.html" to "<p>".toByteArray())
        val recorder = TouchRecorder()
        ZipFile(outer).use { zip ->
            recorder.read(arrayOf<Any>(zip, zip.getEntry("index.html")))
            recorder.read(arrayOf<Any>(zip, zip.getEntry("WEB-INF/lib/inner.jar")))
        }

        assertEquals(listOf(AgentContract.TOUCH_JAR to outer.absolutePath), drained(recorder))
    }

    @Test
    fun `a recorder the agent never installed says it observed nothing`() {
        assertNotNull(TouchRecorder().incomplete())
    }

    @Test
    fun `a recorder the agent never installed reports no environment reads, and a read touches no class`() {
        val recorder = TouchRecorder()
        recorder.environmentRead("DB_MODE")
        recorder.environmentRead("DB_MODE")
        recorder.environmentRead(null)
        recorder.environmentRead(true)

        // Not installed, so its reads were not all observed: none is reported, never a partial list.
        assertEquals(null, recorder.environmentReads())
        assertTrue(drained(recorder).isEmpty(), "a read of the environment is no touch of a class")
    }

    @Test
    fun `what starts the tests reads the environment for itself, the project's code before them for the tests`() {
        for (runner in listOf("worker.org.gradle.process.Main", "org.gradle.api.Test", "org.apache.maven.surefire.booter.ForkedBooter", "org.junit.platform.Launcher")) {
            assertTrue(TouchRecorder.runsTheTests(runner), runner)
        }
        for (project in listOf("dev.sample.ReadsTheMode", "org.gradlex.Tool", "junitparams.Runner")) assertFalse(TouchRecorder.runsTheTests(project), project)
    }

    @Test
    fun `another agent's class is told by the jar this JVM was given as an agent`(@TempDir dir: File) {
        val name = AgentLikeClass::class.java.name
        val bytes = javaClass.classLoader.getResourceAsStream(name.replace('.', '/') + ".class")!!.use { it.readBytes() }
        fun loadedFrom(jarName: String, premain: String?): Class<*> {
            val manifest = java.util.jar.Manifest().apply {
                mainAttributes[java.util.jar.Attributes.Name.MANIFEST_VERSION] = "1.0"
                premain?.let { mainAttributes.putValue("Premain-Class", it) }
            }
            val jar = File(dir, jarName)
            java.util.jar.JarOutputStream(jar.outputStream(), manifest).use { out ->
                out.putNextEntry(java.util.zip.ZipEntry(name.replace('.', '/') + ".class"))
                out.write(bytes)
            }
            // Closed at once: Windows deletes no jar a loader still holds open.
            return java.net.URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { it.loadClass(name) }
        }
        val given = java.util.function.Supplier { listOf("-Xmx1g", "-javaagent:${File(dir, "agent.jar").path}=mode=x") }
        assertTrue(TouchRecorder.ofAnAgent(loadedFrom("agent.jar", "a.Premain"), given))
        assertFalse(TouchRecorder.ofAnAgent(loadedFrom("built-here.jar", "a.Premain"), given), "an agent the project builds, on the class path")
        assertFalse(TouchRecorder.ofAnAgent(loadedFrom("library.jar", null)))
        assertFalse(TouchRecorder.ofAnAgent(javaClass), "a directory of classes")
        assertTrue(TouchRecorder.ofAnAgent(String::class.java), "on the boot class path")
    }

    @Test
    fun `a recorder the agent never installed reports no property reads, and a read touches no class`() {
        val recorder = TouchRecorder()
        recorder.planStarted()
        recorder.propertyRead("a.b")
        recorder.propertyRead(null)
        recorder.parsedPropertyRead("n")
        recorder.propertyRead(true)

        // Not installed, so its reads were not all observed: none is reported, never "no reads".
        assertEquals(null, recorder.propertyReads())
        assertTrue(drained(recorder).isEmpty(), "a read of a system property is no touch of a class")
    }

    @Test
    fun `a class definition is a first touch, and a redefinition of a loaded class is not`() {
        val recorder = TouchRecorder()
        val observer = TouchRecorder.LoadObserver(recorder)
        val loader = javaClass.classLoader
        observer.transform(loader, "com/acme/Generated\$\$Proxy", null, null, ByteArray(0))
        observer.transform(loader, "java/lang/String", String::class.java, null, ByteArray(0))

        assertEquals(listOf(AgentContract.TOUCH_LOADED to "com.acme.Generated\$\$Proxy"), drained(recorder))
    }

    @Test
    fun `a lookup is kept by name, and again after the plan starts even if discovery made it`() {
        val recorder = TouchRecorder()
        recorder.lookup("com.acme.ATest")
        recorder.lookup("com.acme.ATest")
        recorder.planStarted()
        recorder.lookup("com.acme.ATest")

        assertEquals(
            listOf(AgentContract.TOUCH_LOOKUP to "com.acme.ATest", AgentContract.TOUCH_LOOKUP to "com.acme.ATest"),
            drained(recorder),
        )
    }

    @Test
    fun `the same value under two kinds is two touches`() {
        val recorder = TouchRecorder()
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")
        recorder.touchNamed(AgentContract.TOUCH_LOADED, "com.acme.A")

        assertEquals(
            listOf(AgentContract.TOUCH_LOOKUP to "com.acme.A", AgentContract.TOUCH_LOADED to "com.acme.A"),
            drained(recorder),
        )
    }

    @Test
    fun `a named touch is kept once in discovery, once more after the plan starts, then never again`() {
        val recorder = TouchRecorder()
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")
        recorder.planStarted()
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")

        assertEquals(List(2) { AgentContract.TOUCH_LOOKUP to "com.acme.A" }, drained(recorder))
    }

    @Test
    fun `a named touch first made after the plan starts is kept once`() {
        val recorder = TouchRecorder()
        recorder.planStarted()
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")

        assertEquals(listOf(AgentContract.TOUCH_LOOKUP to "com.acme.A"), drained(recorder))
    }

    @Test
    fun `an unnamed touch seen in discovery is not kept again after the plan starts`() {
        val recorder = TouchRecorder()
        recorder.touch(AgentContract.TOUCH_JAR_REACHED, "lib.jar")
        recorder.planStarted()
        recorder.touch(AgentContract.TOUCH_JAR_REACHED, "lib.jar")

        assertEquals(listOf(AgentContract.TOUCH_JAR_REACHED to "lib.jar"), drained(recorder))
    }

    @Test
    fun `an unnamed touch neither hides a named one after the plan starts nor brings it back`() {
        val recorder = TouchRecorder()
        recorder.touch(AgentContract.TOUCH_LOOKUP, "com.acme.A")
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")
        recorder.planStarted()
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")
        recorder.touch(AgentContract.TOUCH_LOOKUP, "com.acme.A")
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")

        assertEquals(
            listOf(AgentContract.TOUCH_LOOKUP to "com.acme.A", AgentContract.TOUCH_LOOKUP to "com.acme.A"),
            drained(recorder),
        )
    }

    @Test
    fun `a touch drained once is not kept in a later drain`() {
        val recorder = TouchRecorder()
        recorder.planStarted()
        recorder.touch(AgentContract.TOUCH_JAR_REACHED, "lib.jar")
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")
        assertEquals(2, drained(recorder).size)
        recorder.touch(AgentContract.TOUCH_JAR_REACHED, "lib.jar")
        recorder.touchNamed(AgentContract.TOUCH_LOOKUP, "com.acme.A")

        assertEquals(emptyList(), drained(recorder))
    }

    @Test
    fun `a call that can reach any class, such as the whole loaded set, counts as a lookup of every class`() {
        val recorder = TouchRecorder()
        recorder.lookup(Any())

        assertEquals(listOf(AgentContract.TOUCH_LOOKUP to AgentContract.FIRST_TOUCH_ANY), drained(recorder))
    }

    /** A class of that name, defined by a loader of its own, standing in for a library's loader. */
    private fun classNamed(name: String): Class<*> {
        val bytes = classBytes(name.replace('.', '/'))
        return object : ClassLoader(javaClass.classLoader) {
            val defined: Class<*> = defineClass(name, bytes, 0, bytes.size)
        }.defined
    }

    private val any = AgentContract.TOUCH_LOOKUP to AgentContract.FIRST_TOUCH_ANY

    @Test
    fun `a native library that is not on the reviewed list touches every class from its load`() {
        val recorder = TouchRecorder()
        recorder.library(arrayOf<Any>(TouchRecorderTest::class.java, "/opt/acme/lib/libacme.so"))
        recorder.library(arrayOf<Any>(TouchRecorderTest::class.java, "codec"))

        val why = "a native library that is not on the reviewed list was loaded: "
        assertEquals(
            listOf(AgentContract.TOUCH_ALL to why + "libacme.so" + self,
                AgentContract.TOUCH_ALL to why + System.mapLibraryName("codec") + self),
            drained(recorder),
        )
    }

    @Test
    fun `once the JDK's resolution is hooked, an attempt is not a load and only a library it opened counts`() {
        val recorder = TouchRecorder().apply { resolving = true }
        // Netty tries names until one is found: the attempts that found nothing reach only here.
        recorder.library(arrayOf<Any>(TouchRecorderTest::class.java, "netty_transport_native_epoll_aarch_64"))
        assertEquals(emptyList(), drained(recorder))

        recorder.resolved(arrayOf<Any>(TouchRecorderTest::class.java, "/opt/acme/lib/libacme.so"))
        assertEquals(AgentContract.TOUCH_ALL, drained(recorder).single().first)
    }

    @Test
    fun `without the JDK's resolution hooked, every attempt is judged as a load`() {
        val recorder = TouchRecorder()
        recorder.library(arrayOf<Any>(TouchRecorderTest::class.java, "acme"))

        assertEquals(AgentContract.TOUCH_ALL, drained(recorder).single().first)
    }

    @Test
    fun `a library loaded by path is named by its file, with either of Windows' separators`() {
        // Windows' System.load takes '/' as readily as '\', so '/' may not be read as a bare name.
        val recorder = TouchRecorder()
        val back = "C:\\acme\\lib\\back.dll"
        recorder.library(arrayOf<Any>(TouchRecorderTest::class.java, "C:/acme/lib/forward.dll"))
        recorder.library(arrayOf<Any>(TouchRecorderTest::class.java, back))

        val why = "a native library that is not on the reviewed list was loaded: "
        // Off Windows a backslash is part of a name, so the whole name is the library's.
        val backFile = if (File.separatorChar == '\\') "back.dll" else System.mapLibraryName(back)
        assertEquals(
            listOf(AgentContract.TOUCH_ALL to why + "forward.dll" + self, AgentContract.TOUCH_ALL to why + backFile + self),
            drained(recorder),
        )
    }

    @Test
    fun `a backslash off Windows cannot make an unreviewed file read as a reviewed one`() {
        // On Linux and macOS this loads a file named `x\libzstd-...so`, which nobody reviewed;
        // cutting at the backslash would match the reviewed zstd-jni name and narrow.
        val recorder = TouchRecorder()
        recorder.library(arrayOf<Any>(classNamed("com.github.luben.zstd.util.Native"),
            "/tmp/x\\libzstd-jni-1.5.7-201234567890.so"))

        // On Windows the backslash is a separator and the file really is zstd-jni's.
        val expected = if (File.separatorChar == '\\') AgentContract.TOUCH_LOOKUP else AgentContract.TOUCH_ALL
        assertEquals(expected, drained(recorder).single().first)
    }

    @Test
    fun `a native library the JDK loads for itself is not recorded`() {
        val recorder = TouchRecorder()
        recorder.library(arrayOf<Any>(String::class.java, "/jdk/lib/libnio.so"))
        recorder.library(arrayOf<Any>(Class.forName("java.sql.Driver"), "net"))

        assertEquals(emptyList(), drained(recorder))
    }

    @Test
    fun `a native library a class on the boot class path loads touches every class`() {
        val recorder = TouchRecorder()
        recorder.library(arrayOf<Any>(standin.boot.BootCaller::class.java, "codec"))

        assertEquals(
            listOf(AgentContract.TOUCH_ALL to
                "a native library that is not on the reviewed list was loaded: " + System.mapLibraryName("codec")
                    + " from " + standin.boot.BootCaller::class.java.name),
            drained(recorder),
        )
    }

    @Test
    fun `a native library a JDK module on the platform loader loads is not recorded`() {
        // jdk.security.auth's class that loads libjaas, which the platform loader defines.
        val jaas = Class.forName(
            if (System.getProperty("os.name").startsWith("Windows")) "com.sun.security.auth.module.NTSystem"
            else "com.sun.security.auth.module.UnixSystem"
        )
        assertSame(ClassLoader.getPlatformClassLoader(), jaas.classLoader)
        val recorder = TouchRecorder()
        recorder.library(arrayOf<Any>(jaas, "jaas"))

        assertEquals(emptyList(), drained(recorder))
    }

    @Test
    fun `a reviewed library loaded by its own class counts as a lookup of every class, extracted name and all`() {
        val recorder = TouchRecorder()
        val snappy = classNamed("org.xerial.snappy.SnappyLoader")
        recorder.library(arrayOf<Any>(snappy,
            "/tmp/snappy-1.1.10.8-2f9b1c3a-5d4e-4f60-9a7b-0c1d2e3f4a5b-libsnappyjava.dylib"))
        // zstd-jni loads from an anonymous class nested in its loader.
        recorder.library(arrayOf<Any>(classNamed("com.github.luben.zstd.util.Native\$2"),
            "/tmp/libzstd-jni-1.5.7-201234567890.so"))

        assertEquals(listOf(any), drained(recorder))
    }

    @Test
    fun `a reviewed library loaded by name is reviewed only under the names its review covered`() {
        // loadLibrary's name becomes the platform's file name. The review covered the Linux and
        // macOS builds, so on Windows the same call names a .dll nobody reviewed, and runs wide.
        val recorder = TouchRecorder()
        recorder.library(arrayOf<Any>(classNamed("net.jpountz.util.Native"), "lz4-java"))

        // The Windows name is checked on every platform, not only where it arises.
        kotlin.test.assertFalse(ReviewedLibraries.reviewed("net.jpountz.util.Native", "lz4-java.dll"))
        val file = System.mapLibraryName("lz4-java")
        val expected = if (file.endsWith(".dll")) {
            listOf(AgentContract.TOUCH_ALL to "a native library that is not on the reviewed list was loaded: $file from net.jpountz.util.Native")
        } else {
            listOf(any)
        }
        assertEquals(expected, drained(recorder))
    }

    @Test
    fun `a reviewed library's file loaded by any other class touches every class`() {
        val recorder = TouchRecorder()
        recorder.library(arrayOf<Any>(TouchRecorderTest::class.java,
            "/tmp/snappy-1.1.10.8-2f9b1c3a-5d4e-4f60-9a7b-0c1d2e3f4a5b-libsnappyjava.so"))

        assertEquals(AgentContract.TOUCH_ALL, drained(recorder).single().first)
    }

    @Test
    fun `JNA's dispatch library touches every class, whatever loads it`() {
        for (file in listOf("/tmp/jna123456.tmp", "/usr/lib/jni/libjnidispatch.so")) {
            val recorder = TouchRecorder()
            recorder.library(arrayOf<Any>(classNamed("com.sun.jna.Native"), file))

            assertEquals(AgentContract.TOUCH_ALL, drained(recorder).single().first, file)
        }
    }

    @Test
    fun `every reviewed entry matches the names its loader gives the file, and nothing else`() {
        // Pairs, not a map: a second entry of one class must not replace the first.
        val reviewed = listOf(
            "io.netty.util.internal.NativeLibraryUtil" to listOf(
                "libnetty_transport_native_epoll_x86_64.so", "libnetty_transport_native_epoll_aarch_64123456789.so",
                "libnetty_transport_native_kqueue_aarch_648123456.dylib", "libnetty_transport_native_kqueue_x86_64.jnilib",
                "libnetty_transport_native_io_uring_x86_64998877.so",
                "libnetty_resolver_dns_native_macos_aarch_64.jnilib", "libnetty_resolver_dns_native_macos_x86_64123456.dylib",
                "libnetty_resolver_dns_native_macos.dylib",
            ),
            "com.amazon.corretto.crypto.provider.Loader" to listOf(
                "libamazonCorrettoCryptoProvider.so", "libamazonCorrettoCryptoProvider.dylib",
            ),
            "org.xerial.snappy.SnappyLoader" to listOf(
                "snappy-1.1.10.8-2f9b1c3a-5d4e-4f60-9a7b-0c1d2e3f4a5b-libsnappyjava.so", "libsnappyjava.jnilib",
            ),
            "com.github.luben.zstd.util.Native\$1" to listOf("libzstd-jni-1.5.7-20.so"),
            "net.jpountz.util.Native" to listOf("liblz4-java-1727000000000.so", "liblz4-java.dylib"),
            "org.conscrypt.NativeLibraryUtil" to listOf(
                "libconscrypt_openjdk_jni-linux-x86_6417590000000000000.so", "libconscrypt_openjdk_jni.dylib",
            ),
            "org.rocksdb.NativeLibraryLoader" to listOf(
                "librocksdbjni-linux64.so", "librocksdbjni-osx-arm64.jnilib", "librocksdbjni8765432.so",
            ),
            // Conditional: these name the entry, whose guard then decides.
            "io.netty.util.internal.NativeLibraryUtil" to listOf(
                "libnetty_transport_native_io_uring42_x86_64.so", "libnetty_transport_native_io_uring42123.so",
            ),
            "org.sqlite.SQLiteJDBCLoader" to listOf(
                "sqlite-3.53.4.0-2f9b1c3a-5d4e-4f60-9a7b-0c1d2e3f4a5b-libsqlitejdbc.so",
                "sqlite-unknown-2f9b1c3a-5d4e-4f60-9a7b-0c1d2e3f4a5b-libsqlitejdbc.dylib", "libsqlitejdbc.jnilib",
            ),
            "net.rubygrapefruit.platform.internal.NativeLibraryLoader" to listOf(
                "libnative-platform.dylib", "libnative-platform.so",
            ),
            "org.gradle.fileevents.FileEvents" to listOf(
                "libgradle-fileevents.dylib", "libgradle-fileevents.so",
            ),
            "com.sun.glass.utils.NativeLibLoader" to listOf(
                "libprism_sw.so", "libprism_sw.dylib", "libdecora_sse.so", "libdecora_sse.dylib",
                "libprism_common.so", "libprism_common.dylib", "libjavafx_iio.so", "libjavafx_iio.dylib",
                "libjavafx_font.dylib",
            ),
            "org.robolectric.nativeruntime.DefaultNativeRuntimeLoader" to listOf(
                "librobolectric-nativeruntime.so", "librobolectric-nativeruntime.dylib",
                // Conditional: its bytes and the classes it registers then decide.
                "libandroid_runtime.so", "libandroid_runtime.dylib",
            ),
        )
        for ((loader, files) in reviewed) {
            for (file in files) {
                assertTrue(ReviewedLibraries.reviewed(loader, file), "$loader $file")
                assertFalse(ReviewedLibraries.reviewed("com.acme.Loader", file), file)
            }
        }
        for (file in listOf(
            "libacme.so", "libshaded_netty_transport_native_epoll_x86_64.so",
            "libnetty_resolver_dns_native_macos_evil.dylib", "libshaded_netty_resolver_dns_native_macos_aarch_64.jnilib",
        )) {
            assertFalse(ReviewedLibraries.reviewed("io.netty.util.internal.NativeLibraryUtil", file), file)
        }
        for (file in listOf("libamazonCorrettoCryptoProvider123.so", "amazonCorrettoCryptoProvider.dll", "libshaded_amazonCorrettoCryptoProvider.so")) {
            assertFalse(ReviewedLibraries.reviewed("com.amazon.corretto.crypto.provider.Loader", file), file)
        }
        // A system library of that bare name need not be the build that was reviewed.
        assertFalse(ReviewedLibraries.reviewed("org.conscrypt.NativeLibraryUtil", "libconscrypt.so"))
        // Only the Linux and macOS builds were reviewed, and a name org.sqlite.lib.name chose is not the library's.
        for (file in listOf("sqlite-3.53.4.0-2f9b1c3a-5d4e-4f60-9a7b-0c1d2e3f4a5b-sqlitejdbc.dll", "libacme.so")) {
            assertFalse(ReviewedLibraries.reviewed("org.sqlite.SQLiteJDBCLoader", file), file)
        }
        // Nor its Windows build, nor the curses library, which reads whatever terminal database the
        // environment names.
        for (file in listOf("native-platform.dll", "libnative-platform-curses.dylib", "libnative-platform-curses.so")) {
            assertFalse(ReviewedLibraries.reviewed("net.rubygrapefruit.platform.internal.NativeLibraryLoader", file), file)
        }
        // The file-events library loads itself; the native-platform loader handing it out is not reviewed.
        assertFalse(ReviewedLibraries.reviewed("net.rubygrapefruit.platform.internal.NativeLibraryLoader",
            "libgradle-fileevents.dylib"))
        assertFalse(ReviewedLibraries.reviewed("org.gradle.fileevents.FileEvents", "gradle-fileevents.dll"))
        // JavaFX's text library on Linux, its windows and its GPU renderers can read or load what the
        // environment names, or were not reviewed; neither was any Windows build.
        for (file in listOf("libjavafx_font.so", "libjavafx_font_pango.so", "libjavafx_font_freetype.so",
            "libglass.so", "libglassgtk3.so", "libglass.dylib", "libprism_es2.so", "libprism_es2.dylib",
            "libprism_mtl.dylib", "libjfxwebkit.dylib", "libjfxmedia.dylib", "prism_sw.dll", "javafx_font.dll",
            "libprism_sw2.dylib", "libshaded_prism_sw.so", "libjavafx_fontXdylib",
            "libprism_swXso", "libjavafx_iioXdylib", "prism_sw.so", "decora_sse.dylib")) {
            assertFalse(ReviewedLibraries.reviewed("com.sun.glass.utils.NativeLibLoader", file), file)
        }
        assertFalse(ReviewedLibraries.reviewed("pt.davidafsilva.apple.OSXKeychain", "osxkeychain123456.so"))
        // Neither runtime's Windows build was reviewed, and a renamed copy is not the library.
        for (file in listOf("robolectric-nativeruntime.dll", "librobolectric-nativeruntime123.so",
            "libshaded_robolectric-nativeruntime.so", "libandroid_runtime.dll", "android_runtime.dll",
            "libandroid_runtime123.so", "libshaded_android_runtime.dylib")) {
            assertFalse(ReviewedLibraries.reviewed("org.robolectric.nativeruntime.DefaultNativeRuntimeLoader", file), file)
        }
    }

    @Test
    fun `Robolectric's SDK 35 and later runtime of bytes nobody reviewed touches every class from its load`(
        @TempDir dir: File,
    ) {
        val recorder = TouchRecorder()
        // Another SDK's build: the same name from the same class, other bytes.
        val file = File(dir, "libandroid_runtime.so").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        recorder.library(arrayOf<Any>(classNamed("org.robolectric.nativeruntime.DefaultNativeRuntimeLoader"), file.path))

        val (kind, why) = drained(recorder).single()
        assertEquals(AgentContract.TOUCH_ALL, kind)
        assertTrue(why.startsWith("a reviewed native library was loaded without its condition: libandroid_runtime.so, "
            + "since its SHA-256 "), why)
    }

    @Test
    fun `the incubator's static-name fallback with digits is taken for the in-tree transport, guard and all`() {
        val entry = ReviewedLibraries.entry("io.netty.util.internal.NativeLibraryUtil",
            "libnetty_transport_native_io_uring4217.so")!!
        assertEquals("io/netty/channel/uring/SubmissionQueue", entry[2])
        assertEquals(2, ReviewedLibraries.entry("io.netty.util.internal.NativeLibraryUtil",
            "libnetty_transport_native_io_uring_x86_64.so")!!.size)
    }

    /** Netty's loading helper and SubmissionQueue, the guard class, in a loader over [dir] with the jar's version file. */
    private class IoUringStandIn(dir: File, version: String) :
        java.net.URLClassLoader(arrayOf(dir.toURI().toURL()), TouchRecorderTest::class.java.classLoader) {
        init {
            val queue = org.objectweb.asm.ClassWriter(0).run {
                visit(org.objectweb.asm.Opcodes.V1_8, 0, "io/netty/channel/uring/SubmissionQueue", null,
                    "java/lang/Object", null)
                visitMethod(0, "enqueueSqe", "(BBSIJJIIJSSIJ)J", null, null).apply {
                    visitCode()
                    visitInsn(org.objectweb.asm.Opcodes.LCONST_0)
                    visitInsn(org.objectweb.asm.Opcodes.LRETURN)
                    visitMaxs(2, 18)
                    visitEnd()
                }
                visitEnd()
                toByteArray()
            }
            File(dir, "io/netty/channel/uring/SubmissionQueue.class").apply { parentFile.mkdirs() }.writeBytes(queue)
            File(dir, "META-INF/maven/io.netty/netty-transport-classes-io_uring/pom.properties")
                .apply { parentFile.mkdirs() }.writeText("version=$version\n")
        }

        val caller: Class<*> by lazy {
            val bytes = org.objectweb.asm.ClassWriter(0).run {
                visit(org.objectweb.asm.Opcodes.V11, org.objectweb.asm.Opcodes.ACC_PUBLIC,
                    "io/netty/util/internal/NativeLibraryUtil", null, "java/lang/Object", null)
                visitEnd()
                toByteArray()
            }
            defineClass("io.netty.util.internal.NativeLibraryUtil", bytes, 0, bytes.size)
        }
    }

    private val ioUringFile = "/tmp/libnetty_transport_native_io_uring42_x86_64123456.so"
    private val outsideNetty = "Netty io_uring was given an operation outside its own: opcode "

    @Test
    fun `Netty's io_uring with its guard armed counts as a lookup of every class, until it is given an open`(
        @TempDir dir: File,
    ) {
        for (version in listOf("4.2.18.Final", "4.2.19.Final", "4.2.20.Final", "4.2.21.Final", "4.2.22.Final")) {
            val recorder = TouchRecorder().apply { guards = GuardHooks(null) }
            recorder.library(arrayOf<Any>(IoUringStandIn(File(dir, version).apply { mkdirs() }, version).caller, ioUringFile))
            assertEquals(listOf(any), drained(recorder), version)

            recorder.guard(arrayOf<Any>(outsideNetty, true, 18))
            assertEquals(listOf(AgentContract.TOUCH_ALL to outsideNetty + "18"), drained(recorder), version)
        }
    }

    @Test
    fun `Netty's io_uring at a version nobody reviewed touches every class from its load`(@TempDir dir: File) {
        val recorder = TouchRecorder().apply { guards = GuardHooks(null) }
        recorder.library(arrayOf<Any>(IoUringStandIn(dir, "4.2.17.Final").caller, ioUringFile))

        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "a reviewed native library was loaded without its condition: "
                + ioUringFile.substringAfterLast('/') + ", since its version 4.2.17.Final is not one reviewed"),
            drained(recorder),
        )
    }

    @Test
    fun `netty-tcnative not identified as the BoringSSL build by its bytes touches every class from its load`() {
        val recorder = TouchRecorder()
        // Its BoringSSL and OpenSSL builds share this name; only the jar holding the bytes can tell.
        recorder.library(arrayOf<Any>(classNamed("io.netty.util.internal.NativeLibraryUtil"),
            "/tmp/libnetty_tcnative_osx_aarch_648123456789.jnilib"))

        val (kind, why) = drained(recorder).single()
        assertEquals(AgentContract.TOUCH_ALL, kind)
        kotlin.test.assertTrue(why.startsWith("a reviewed native library was loaded without its condition: " +
            "libnetty_tcnative_osx_aarch_648123456789.jnilib, since "), why)
    }

    @Test
    fun `the host's compression libraries RocksDB loads count only at a version reviewed, by RocksDB itself`() {
        val reviewed = listOf(
            "libz.so.1.2.11", "libz.so.1.3", "libsnappy.so.1.1.8", "libsnappy.so.1.1.10", "liblz4.so.1.9.3",
            "liblz4.so.1.9.4", "libzstd.so.1.4.8", "libzstd.so.1.5.5",
            "libz.1.3.2.dylib", "libsnappy.1.3.1.dylib", "liblz4.1.10.0.dylib", "libzstd.1.5.7.dylib",
        )
        for (file in reviewed) {
            assertTrue(ReviewedLibraries.reviewed("org.rocksdb.RocksDB", file), file)
            assertFalse(ReviewedLibraries.reviewed("com.acme.Loader", file), file)
        }
        // Another version, no version, a name only the -dev package links, bzip2, RocksDB's other codecs.
        for (file in listOf("libz.so.1.3.1", "libz.so.1", "libz.so", "libz.dylib", "libz.1.dylib", "libsnappy.so.1",
            "libzstd.so.1.5.6", "libbz2.so.1.0.4", "libbzip2.so", "liblz4hc.so", "libxpress.so", "libzjni.so",
            "libz-evil.so", "libz.so.1.3.so")) {
            assertFalse(ReviewedLibraries.reviewed("org.rocksdb.RocksDB", file), file)
        }
    }

    /**
     * sqlite-jdbc's loading class and NativeDB, the guard class, in a loader of their own over [dir],
     * with the version file the driver's jar carries. NativeDB lacks the native named [without].
     */
    private class SqliteStandIn(dir: File, version: String, without: String? = null) :
        java.net.URLClassLoader(arrayOf(dir.toURI().toURL()), TouchRecorderTest::class.java.classLoader) {
        init {
            val nativeDb = org.objectweb.asm.ClassWriter(0).run {
                visit(org.objectweb.asm.Opcodes.V1_8, org.objectweb.asm.Opcodes.ACC_PUBLIC, "org/sqlite/core/NativeDB",
                    null, "java/lang/Object", null)
                for (native in GuardHooks.wrapsFor("org/sqlite/core/NativeDB").filter { it[1] != without }) {
                    visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC or org.objectweb.asm.Opcodes.ACC_NATIVE,
                        native[1], native[2], null, null).visitEnd()
                }
                visitEnd()
                toByteArray()
            }
            File(dir, "org/sqlite/core/NativeDB.class").apply { parentFile.mkdirs() }.writeBytes(nativeDb)
            File(dir, "META-INF/maven/org.xerial/sqlite-jdbc/pom.properties").apply { parentFile.mkdirs() }
                .writeText("version=$version\n")
        }

        val caller: Class<*> by lazy {
            val bytes = org.objectweb.asm.ClassWriter(0).run {
                visit(org.objectweb.asm.Opcodes.V11, org.objectweb.asm.Opcodes.ACC_PUBLIC, "org/sqlite/SQLiteJDBCLoader",
                    null, "java/lang/Object", null)
                visitEnd()
                toByteArray()
            }
            defineClass("org.sqlite.SQLiteJDBCLoader", bytes, 0, bytes.size)
        }
    }

    private val sqliteFile = "/tmp/sqlite-3.53.4.0-2f9b1c3a-5d4e-4f60-9a7b-0c1d2e3f4a5b-libsqlitejdbc.dylib"
    private val extensions = "SQLite extension loading was enabled on a connection"

    @Test
    fun `SQLite loaded with its guard armed counts as a lookup of every class, until a connection enables extensions`(
        @TempDir dir: File,
    ) {
        val recorder = TouchRecorder().apply { guards = GuardHooks(null) }
        recorder.library(arrayOf<Any>(SqliteStandIn(dir, "3.53.4.0").caller, sqliteFile))
        recorder.guard(arrayOf<Any>(extensions, false))
        assertEquals(listOf(any), drained(recorder))

        recorder.guard(arrayOf<Any>(extensions, true))
        assertEquals(listOf(AgentContract.TOUCH_ALL to extensions), drained(recorder))
    }

    /** The rows for the database at [path]: the file, its journal and its log. */
    private fun database(path: String) = listOf("", "-journal", "-wal").map { AgentContract.TOUCH_RESOURCE to path + it }

    private fun TouchRecorder.opens(name: String) = apply { guard(arrayOf<Any>(GuardHooks.DATABASE_NAME, name.toByteArray())) }

    private fun TouchRecorder.runs(sql: String) = apply { guard(arrayOf<Any>(GuardHooks.DATABASE_SQL, sql.toByteArray())) }

    @Test
    fun `a database SQLite opens or attaches is read with its journal and its log, there or not, and one outside the root is not`(
        @TempDir root: File, @TempDir elsewhere: File,
    ) {
        val real = root.toPath().toRealPath().toFile()
        val catalog = File(real, "catalog.db").apply { writeText("a") }

        assertEquals(database(catalog.path), drained(TouchRecorder(real.path).opens(catalog.path)))
        assertEquals(database(catalog.path), drained(TouchRecorder(real.path).runs("attach '${catalog.path}' as c")))
        assertEquals(database(File(real, "absent.db").path), drained(TouchRecorder(real.path).opens(File(real, "absent.db").path)))
        assertEquals(emptyList(), drained(TouchRecorder(real.path).opens(File(elsewhere, "x.db").path).opens(":memory:").runs("select 1").runs("select 'attach', 4711, 'as'")))
    }

    @Test
    fun `a database opened through a link is read with the journal beside the file it leads to`(@TempDir root: File) {
        val real = root.toPath().toRealPath().toFile()
        val catalog = File(real, "data/catalog.db").apply { parentFile.mkdirs(); writeText("a") }
        val link = File(real, "link.db")
        assumeTrue(runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), catalog.toPath()) }.isSuccess, "links can be made")

        val rows = drained(TouchRecorder(real.path).opens(link.path))

        assertEquals((database(link.path) + database(catalog.path)).toSet(), rows.toSet())
    }

    @Test
    fun `a database that cannot be told is a read of every file, and no SQL is kept`(@TempDir root: File) {
        val every = listOf(AgentContract.TOUCH_RESOURCE to AgentContract.FIRST_TOUCH_ANY)

        assertEquals(every, drained(TouchRecorder(root.path).runs("attach ? as c key 'hidden'")))
        assertEquals(every, drained(TouchRecorder(root.path).opens("file:a%zz.db")))
    }

    @Test
    fun `recording a database opens no file`(@TempDir root: File) {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows"), "named pipes are made with mkfifo")
        val pipe = File(root.toPath().toRealPath().toFile(), "pipe.db")
        assertEquals(0, ProcessBuilder("mkfifo", pipe.path).start().waitFor())

        // Opening a pipe nobody writes to does not return.
        val rows = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), org.junit.jupiter.api.function.ThrowingSupplier {
            drained(TouchRecorder(pipe.parent).opens(pipe.path))
        })

        assertEquals(database(pipe.path), rows)
    }

    @Test
    fun `a query of an open database or its lock file does not look into it`(@TempDir root: File) {
        val real = root.toPath().toRealPath().toFile()
        // Archives by their content, which is what such a query looks for, and then records nothing.
        val files = listOf("a.db", "a.db-shm").map { name ->
            File(real, name).also { file -> ZipOutputStream(file.outputStream()).use { it.putNextEntry(ZipEntry("a.txt")); it.closeEntry() } }
        }
        val recorder = TouchRecorder(real.path).opens(files[0].path)
        recorder.drain()
        recorder.planStarted()
        ask(recorder, files[0], files[1])
        val spelled = File(real, "x/../a.db").also { File(real, "x").mkdirs() }
        ask(recorder, spelled)

        assertEquals((files + spelled).map { AgentContract.TOUCH_RESOURCE to it.path }, drained(recorder))
    }

    @Test
    fun `a query of a database SQLite created does not look into it, by the project's own name or a link's`(@TempDir dir: File) {
        val real = File(dir.toPath().toRealPath().toFile(), "real").apply { mkdirs() }
        val link = File(real.parentFile, "link")
        assumeTrue(runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), real.toPath()) }.isSuccess, "links can be made")
        for (opened in listOf(real, link)) for (asked in listOf(real, link)) {
            val name = "${opened.name}-${asked.name}.db"
            val recorder = TouchRecorder(link.path).opens(File(opened, name).path)
            recorder.drain()
            recorder.planStarted()
            for (file in listOf(name, "$name-shm")) {
                ZipOutputStream(File(real, file).outputStream()).use { it.putNextEntry(ZipEntry("a.txt")); it.closeEntry() }
                ask(recorder, File(asked, file))
                // An archive by its content, which it is only found to be by a look into it, records nothing.
                assertTrue(drained(recorder).isNotEmpty(), "$opened $asked $file")
            }
        }
    }

    @Test
    fun `SQLite whose guard cannot be armed touches every class from its load`(@TempDir dir: File) {
        val recorder = TouchRecorder().apply { guards = GuardHooks.none("this JVM cannot wrap a native method") }
        recorder.library(arrayOf<Any>(SqliteStandIn(dir, "3.53.4.0").caller, sqliteFile))

        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "a reviewed native library was loaded without its condition: "
                + sqliteFile.substringAfterLast('/') + ", since this JVM cannot wrap a native method"),
            drained(recorder),
        )
    }

    @Test
    fun `SQLite without one of the natives that name a file touches every class from its load`(@TempDir dir: File) {
        val recorder = TouchRecorder().apply { guards = GuardHooks(null) }
        recorder.library(arrayOf<Any>(SqliteStandIn(dir, "3.53.4.0", without = "_exec_utf8").caller, sqliteFile))

        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "a reviewed native library was loaded without its condition: "
                + sqliteFile.substringAfterLast('/') + ", since org.sqlite.core.NativeDB declares no native _exec_utf8([B)I"),
            drained(recorder),
        )
    }

    @Test
    fun `SQLite at a version nobody reviewed touches every class from its load`(@TempDir dir: File) {
        val recorder = TouchRecorder().apply { guards = GuardHooks(null) }
        recorder.library(arrayOf<Any>(SqliteStandIn(dir, "3.53.5.0").caller, sqliteFile))

        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "a reviewed native library was loaded without its condition: "
                + sqliteFile.substringAfterLast('/') + ", since its version 3.53.5.0 is not one reviewed"),
            drained(recorder),
        )
    }

    /**
     * native-platform's loading class, its two guard classes, with [withWorkingDirectory] saying
     * whether the second declares its native, and its natives' hash, in a loader over [dir].
     */
    private class NativePlatformStandIn(dir: File, withWorkingDirectory: Boolean, version: String) :
        java.net.URLClassLoader(arrayOf(dir.toURI().toURL()), TouchRecorderTest::class.java.classLoader) {
        init {
            val jni = "net/rubygrapefruit/platform/internal/jni/"
            fun write(name: String, native: Pair<String, String>?, constant: String? = null) {
                val bytes = org.objectweb.asm.ClassWriter(0).run {
                    visit(org.objectweb.asm.Opcodes.V1_8, org.objectweb.asm.Opcodes.ACC_PUBLIC, jni + name, null,
                        "java/lang/Object", null)
                    native?.let {
                        visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC or org.objectweb.asm.Opcodes.ACC_STATIC
                            or org.objectweb.asm.Opcodes.ACC_NATIVE, it.first, it.second, null, null).visitEnd()
                    }
                    constant?.let {
                        visitField(org.objectweb.asm.Opcodes.ACC_PUBLIC or org.objectweb.asm.Opcodes.ACC_STATIC
                            or org.objectweb.asm.Opcodes.ACC_FINAL, "VERSION", "Ljava/lang/String;", null, it).visitEnd()
                    }
                    visitEnd()
                    toByteArray()
                }
                File(dir, "$jni$name.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
            }
            val symlink = GuardHooks.wrapsFor(jni + "PosixFileFunctions").single()
            val workingDirectory = GuardHooks.wrapsFor(jni + "PosixProcessFunctions").single()
            write("PosixFileFunctions", symlink[1] to symlink[2])
            write("PosixProcessFunctions", if (withWorkingDirectory) workingDirectory[1] to workingDirectory[2] else null)
            write("NativeVersion", null, version)
        }

        val caller: Class<*> by lazy {
            val bytes = org.objectweb.asm.ClassWriter(0).run {
                visit(org.objectweb.asm.Opcodes.V11, org.objectweb.asm.Opcodes.ACC_PUBLIC,
                    "net/rubygrapefruit/platform/internal/NativeLibraryLoader", null, "java/lang/Object", null)
                visitEnd()
                toByteArray()
            }
            defineClass("net.rubygrapefruit.platform.internal.NativeLibraryLoader", bytes, 0, bytes.size)
        }
    }

    private val milestone30 = "6f2b8059d26491bb262815fb44547f418c8258d5d0a14091d1a14ff26d0373f0"

    @Test
    fun `native-platform counts as reviewed only while both its link and its working-directory natives are guarded`(
        @TempDir dir: File,
    ) {
        val file = "/tmp/native/$milestone30/osx-aarch64/libnative-platform.dylib"
        val armed = TouchRecorder().apply { guards = GuardHooks(null) }
        armed.library(arrayOf<Any>(NativePlatformStandIn(File(dir, "both").apply { mkdirs() }, true, milestone30).caller, file))
        assertEquals(listOf(any), drained(armed))
        // 0.22-milestone-29's natives, which Gradle 9.8 ships.
        val older = TouchRecorder().apply { guards = GuardHooks(null) }
        older.library(arrayOf<Any>(NativePlatformStandIn(File(dir, "older").apply { mkdirs() }, true,
            "660c5614fbf4a5f2a75b1949f50a0caf5cd603558e7d8a26e50b933a0cfb79d1").caller, file))
        assertEquals(listOf(any), drained(older))

        val unarmed = TouchRecorder().apply { guards = GuardHooks(null) }
        unarmed.library(arrayOf<Any>(NativePlatformStandIn(File(dir, "one").apply { mkdirs() }, false, milestone30).caller, file))
        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "a reviewed native library was loaded without its condition: "
                + "libnative-platform.dylib, since net.rubygrapefruit.platform.internal.jni.PosixProcessFunctions "
                + "declares no native setWorkingDirectory"
                + GuardHooks.wrapsFor("net/rubygrapefruit/platform/internal/jni/PosixProcessFunctions").single()[2]),
            drained(unarmed),
        )

        val other = TouchRecorder().apply { guards = GuardHooks(null) }
        other.library(arrayOf<Any>(NativePlatformStandIn(File(dir, "other").apply { mkdirs() }, true, "1def14").caller, file))
        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "a reviewed native library was loaded without its condition: "
                + "libnative-platform.dylib, since its version 1def14 is not one reviewed"),
            drained(other),
        )
    }

    @Test
    fun `a guarded call that turns its feature on touches every class even inside another sink`() {
        val recorder = TouchRecorder()
        // A read the agent makes itself sets the re-entry guard; the library's call still counts.
        val inside = TouchRecorder::class.java.getDeclaredField("inside").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (inside.get(recorder) as ThreadLocal<Boolean>).set(true)
        recorder.guard(arrayOf<Any>(extensions, true))

        assertEquals(listOf(AgentContract.TOUCH_ALL to extensions), drained(recorder))
    }

    @Test
    fun `a guard class defined without its guard touches every class`() {
        val recorder = TouchRecorder()
        recorder.guardLost("org.sqlite.core.NativeDB was defined without its guard: x")

        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "org.sqlite.core.NativeDB was defined without its guard: x"),
            drained(recorder),
        )
    }

    /** The bytes of an empty class named [internalName]. */
    private fun classBytes(internalName: String): ByteArray {
        val writer = org.objectweb.asm.ClassWriter(0)
        writer.visit(org.objectweb.asm.Opcodes.V11, org.objectweb.asm.Opcodes.ACC_PUBLIC, internalName, null,
            "java/lang/Object", null)
        writer.visitEnd()
        return writer.toByteArray()
    }

    @Test
    fun `a class another loader defines is a named touch, and one defined with no name is named by its bytes`() {
        val recorder = TouchRecorder()
        val observer = TouchRecorder.LoadObserver(recorder)
        val own = object : ClassLoader(javaClass.classLoader) {}
        recorder.planStarted()
        observer.transform(own, "com/acme/ATest", null, null, ByteArray(0))
        observer.transform(own, null, null, null, classBytes("com/acme/BTest"))
        observer.transform(ClassLoader.getSystemClassLoader(), null, null, null, classBytes("com/acme/C"))

        assertEquals(
            listOf(
                AgentContract.TOUCH_DEFINED to "com.acme.ATest",
                AgentContract.TOUCH_DEFINED to "com.acme.BTest",
                AgentContract.TOUCH_LOADED to "com.acme.C",
            ),
            drained(recorder),
        )
    }

    @Test
    fun `a class defined from bytes no name can be read from touches every class`() {
        val recorder = TouchRecorder()
        TouchRecorder.LoadObserver(recorder).transform(javaClass.classLoader, null, null, null, byteArrayOf(1, 2, 3))

        assertEquals(AgentContract.TOUCH_ALL, drained(recorder).single().first)
    }

    @Test
    fun `a hidden class defined from outside the JDK is kept by the name in its bytes, and the JDK's own are not`() {
        val recorder = TouchRecorder()
        // Called through the JDK's own stream code, which then stands where the JDK's hooked
        // method would, with more JDK code as its caller.
        java.util.stream.Stream.of<Any>(classBytes("com/acme/Generated")).forEach(recorder::defined)
        assertEquals(emptyList(), drained(recorder), "a JDK caller defined it")

        recorder.defined(classBytes("com/acme/ATest"))
        recorder.defined(byteArrayOf(1, 2, 3))

        assertEquals(
            listOf(AgentContract.TOUCH_DEFINED to "com.acme.ATest", AgentContract.TOUCH_ALL to
                "a class was defined from bytes whose name could not be read"),
            drained(recorder),
        )
    }

    @Test
    fun `a child process touches every class, once`() {
        val recorder = TouchRecorder()
        recorder.childProcess(null)
        recorder.childProcess(null)

        assertEquals(listOf(AgentContract.TOUCH_ALL to "a child process was started"), drained(recorder))
    }

    @Test
    fun `native code reached through the foreign-function API from outside the JDK touches every class`() {
        val recorder = TouchRecorder()
        java.util.stream.Stream.of<Any?>(null).forEach(recorder::nativeCode)
        assertEquals(emptyList(), drained(recorder), "a JDK caller linked it")

        recorder.nativeCode(null)

        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "native code was reached through the foreign-function API"),
            causes(recorder),
        )
    }

    @Test
    fun `native code reached through the foreign-function API names the class that called the hooked method`() {
        val recorder = TouchRecorder()
        standin.Hooked.call { recorder.nativeCode(null) }

        assertEquals(
            listOf(AgentContract.TOUCH_ALL to
                "native code was reached through the foreign-function API: from " + TouchRecorderTest::class.java.name),
            drained(recorder),
        )
    }

    @Test
    fun `a hooked method called through reflection or a method handle is judged by who called it`() {
        val native = TouchRecorder()
        val call = standin.Hooked::class.java.getMethod("call", Runnable::class.java)
        call.invoke(null, Runnable { native.nativeCode(null) })
        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "native code was reached through the foreign-function API"),
            causes(native),
            "Method.invoke is not the caller",
        )

        val handled = TouchRecorder()
        java.lang.invoke.MethodHandles.lookup().unreflect(call)
            .invokeWithArguments(Runnable { handled.nativeCode(null) })
        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "native code was reached through the foreign-function API"),
            causes(handled),
            "MethodHandle.invokeWithArguments is not the caller",
        )

        val referenced = TouchRecorder()
        standin.Hooked.referencedThroughTheJdk { referenced.nativeCode(null) }
        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "native code was reached through the foreign-function API"),
            causes(referenced),
            "a method reference handed to JDK code belongs to the class that wrote it",
        )

        for ((route, through) in listOf<Pair<String, (Runnable) -> Unit>>(
            "invokeExact" to standin.Hooked.Caller::invokeExact,
            "a varargs handle" to standin.Hooked.Caller::varargs,
            "an interface proxy" to standin.Hooked.Caller::throughAnInterfaceProxy,
        )) {
            val recorder = TouchRecorder()
            through(Runnable { recorder.nativeCode(null) })
            assertEquals(
                listOf(AgentContract.TOUCH_ALL to "native code was reached through the foreign-function API"),
                causes(recorder),
                "$route is not the caller",
            )
        }

        val defined = TouchRecorder()
        call.invoke(null, Runnable { defined.defined(classBytes("com/acme/Generated")) })
        assertEquals(listOf(AgentContract.TOUCH_DEFINED to "com.acme.Generated"), drained(defined))
    }

    @Test
    fun `a hooked method reached through an interface proxy that JDK code calls is judged as the project's`() {
        val native = TouchRecorder()
        standin.Hooked.Caller.throughAnInterfaceProxyTheJdkCalls { native.nativeCode(null) }
        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "native code was reached through the foreign-function API"),
            causes(native),
            "JDK code that calls a proxy did not choose what the proxy calls",
        )

        val defined = TouchRecorder()
        standin.Hooked.Caller.throughAnInterfaceProxyTheJdkCalls { defined.defined(classBytes("com/acme/Generated")) }
        assertEquals(listOf(AgentContract.TOUCH_DEFINED to "com.acme.Generated"), drained(defined))

        // Reflection frames with no proxy among them still leave the JDK code beyond them the caller.
        val constructed = TouchRecorder()
        var ran = false
        standin.Hooked.Caller.constructedByTheJdk {
            constructed.nativeCode(null)
            constructed.defined(classBytes("com/acme/Generated"))
            ran = true
        }
        assertTrue(ran, "the service loader constructed the provider")
        assertEquals(emptyList(), drained(constructed), "the JDK's service loader constructed it")
    }

    @Test
    fun `native code and hidden classes a class on the boot class path reaches are recorded`() {
        val native = TouchRecorder()
        standin.boot.BootCaller.call(Consumer { native.nativeCode(null) }, "value")
        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "native code was reached through the foreign-function API"),
            causes(native),
        )

        val defined = TouchRecorder()
        standin.boot.BootCaller.call(Consumer { defined.defined(it) }, classBytes("com/acme/Generated"))
        assertEquals(listOf(AgentContract.TOUCH_DEFINED to "com.acme.Generated"), drained(defined))
    }

    @Test
    fun `a class that only carries a proxy's name is judged as the caller`() {
        // JDK code calls the spoof, so passing the spoof over would judge that JDK code instead.
        val recorder = TouchRecorder()
        java.util.stream.Stream.of<Any>("value").forEach(com.sun.proxy.`Spoof$1`(Consumer { recorder.nativeCode(null) }))

        assertEquals(
            listOf(AgentContract.TOUCH_ALL to "native code was reached through the foreign-function API"),
            causes(recorder),
        )
    }
}

/** Loaded again from a jar of its own. */
internal class AgentLikeClass
