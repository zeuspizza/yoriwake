package io.github.zeuspizza.yoriwake.agent.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a JVM is recorded as having listed: directories beneath the root, archives a class of the build
 * could be added to, and the class files it asked for as resources, found or not.
 */
class ListingTouchTest {

    private val directory = AgentContract.TOUCH_LISTED
    private val archive = AgentContract.TOUCH_LISTED_ARCHIVE
    private val name = AgentContract.TOUCH_RESOURCE_NAME

    private val handle: Any = object : java.nio.file.DirectoryStream<java.nio.file.Path> {
        override fun iterator() = mutableListOf<java.nio.file.Path>().iterator()
        override fun close() = Unit
    }

    private fun drained(recorder: TouchRecorder) = recorder.drain().map { it[0] to it[1] }

    private fun recorder(root: File, vararg modules: File) = TouchRecorder(root.path).also { recorder ->
        recorder.listings.record()
        if (modules.isNotEmpty()) recorder.recordJars(modules.associate { it.absolutePath to it.absolutePath })
        recorder.drain()
    }

    /** The rows' paths relative to [root]. */
    private fun below(root: File, rows: List<Pair<String, String>>) =
        rows.map { File(it.second).relativeTo(root.absoluteFile).invariantSeparatorsPath }.toSet()

    private fun jar(file: File, vararg entries: String) = file.apply {
        parentFile.mkdirs()
        ZipOutputStream(outputStream()).use { zip -> entries.forEach { zip.putNextEntry(ZipEntry(it)); zip.closeEntry() } }
    }

    @Test
    fun `a file opened by its name in a directory held open may be any, one opened by its whole path is that one`(@TempDir root: File) {
        val recorder = recorder(root)
        val whole = File(root, "docs/guide.md").apply { parentFile.mkdirs(); writeText("one") }

        recorder.reads.read(arrayOf(handle, whole.toPath()))
        assertEquals(listOf(AgentContract.TOUCH_RESOURCE to setOf("docs/guide.md")), drained(recorder).groupBy({ it.first }, { it }).map { (kind, rows) -> kind to below(root, rows) })
        recorder.reads.read(arrayOf(handle, java.nio.file.Paths.get("guide.md")))
        recorder.reads.read(arrayOf(handle, null))

        assertEquals(listOf(AgentContract.TOUCH_ALL to "a file was opened by its name in a directory held open"), drained(recorder))
    }

    @Test
    fun `a directory beneath the root is kept once, as a file or a path, and one elsewhere is not`(
        @TempDir root: File, @TempDir elsewhere: File,
    ) {
        val classes = File(root, "build/classes/a").apply { mkdirs() }
        val recorder = recorder(root)

        recorder.listings.listed(classes)
        recorder.listings.listed(classes.toPath())
        recorder.listings.listed(elsewhere)

        assertEquals(listOf(directory to classes.absolutePath), drained(recorder))
    }

    @Test
    fun `the root itself is kept, by its own name and through a link`(@TempDir dir: File) {
        val root = File(dir, "root").apply { mkdirs() }
        val link = Files.createSymbolicLink(File(dir, "link").toPath(), root.toPath())
        val recorder = recorder(root)

        recorder.listings.listed(root)
        recorder.listings.listed(link)

        assertEquals(listOf(directory to root.absolutePath), drained(recorder))
    }

    @Test
    fun `a directory that does not exist is kept by where it would be, never as every directory`(@TempDir dir: File) {
        val root = File(dir, "root").apply { mkdirs() }
        val link = Files.createSymbolicLink(File(dir, "link").toPath(), root.toPath())
        val recorder = recorder(root)

        recorder.listings.listed(File(root, "build/generated/a"))
        recorder.listings.listed(File(link.toFile(), "build/absent"))
        recorder.listings.listed(File(dir, "nowhere/a"))

        assertEquals(
            listOf(File(root, "build/generated/a"), File(root, "build/absent")).map { directory to it.absolutePath },
            drained(recorder),
        )
    }

    @Test
    fun `a directory behind a link inside the root is kept by both names, missing or not`(@TempDir root: File) {
        File(root, "real").mkdirs()
        Files.createSymbolicLink(File(root, "link").toPath(), File(root, "real").toPath())
        val recorder = recorder(root)

        recorder.listings.listed(File(root, "link/a"))
        assertEquals(setOf("link/a", "real/a"), below(root, drained(recorder)))

        recorder.listings.listed(File(root, "link"))
        assertEquals(setOf("link", "real"), below(root, drained(recorder)))
    }

    @Test
    fun `a directory answered once as missing, or as a link out of the root, is asked about again`(
        @TempDir root: File, @TempDir elsewhere: File,
    ) {
        File(root, "real").mkdirs()
        val missing = File(root, "missing").toPath()
        val outward = Files.createSymbolicLink(File(root, "outward").toPath(), elsewhere.toPath())
        val recorder = recorder(root)
        recorder.listings.listed(missing)
        recorder.listings.listed(outward)
        assertEquals(setOf("missing", "outward"), below(root, drained(recorder)))

        Files.createSymbolicLink(missing, File(root, "real").toPath())
        recorder.listings.listed(missing)
        assertEquals(setOf("real"), below(root, drained(recorder)))

        File(root, "other").mkdirs()
        Files.delete(outward)
        Files.createSymbolicLink(outward, File(root, "other").toPath())
        recorder.listings.listed(outward)
        assertEquals(setOf("other"), below(root, drained(recorder)))
    }

    @Test
    fun `a directory outside the root listed again is placed once, until a path may lead elsewhere`(@TempDir root: File, @TempDir elsewhere: File) {
        val real = File(root, "real").apply { mkdirs() }
        val outside = File(elsewhere, "outside").apply { mkdirs() }
        var placed = 0
        val recorder = TouchRecorder(root.path) { a, b -> placed++; Files.isSameFile(a, b) }.also { it.listings.record(); it.drain() }

        recorder.listings.listed(outside)
        val once = placed
        repeat(3) { recorder.listings.listed(outside) }
        assertEquals(once, placed)
        assertTrue(drained(recorder).isEmpty())

        // A plain file copied or moved leads nowhere.
        recorder.listings.listed(arrayOf<Any>(File(elsewhere, "plain").apply { writeText("x") }, File(elsewhere, "copy")))
        recorder.listings.listed(outside)
        assertEquals(once, placed)

        outside.delete()
        recorder.listings.listed(arrayOf<Any>(outside.toPath(), real.toPath()))
        // Another thread's listing, between the hook and the link it announces.
        recorder.listings.listed(outside)
        Files.createSymbolicLink(outside.toPath(), real.toPath())
        recorder.listings.listed(outside)
        assertEquals(listOf(directory to real.absolutePath), drained(recorder).filter { it.first == directory })
    }

    @Test
    fun `a directory behind a link that leads nowhere yet is kept by where the link leads`(@TempDir root: File, @TempDir elsewhere: File) {
        val link = Files.createSymbolicLink(File(elsewhere, "link").toPath(), File(root, "generated").toPath()).toFile()
        Files.createSymbolicLink(File(elsewhere, "chain").toPath(), java.nio.file.Paths.get("link"))
        val away = Files.createSymbolicLink(File(elsewhere, "away").toPath(), File(elsewhere, "later").toPath()).toFile()
        val recorder = recorder(root)

        recorder.listings.listed(File(link, "a"))
        recorder.listings.listed(File(elsewhere, "chain/b"))
        assertEquals(setOf("generated/a", "generated/b"), below(root, drained(recorder)))

        recorder.listings.listed(File(away, "a"))
        Files.createSymbolicLink(File(elsewhere, "later").toPath(), root.toPath())
        recorder.listings.listed(File(away, "a"))
        assertEquals(setOf("a"), below(root, drained(recorder)))

        val loop = Files.createSymbolicLink(File(elsewhere, "loop").toPath(), java.nio.file.Paths.get("loop")).toFile()
        recorder.listings.listed(File(loop, "a"))
        assertTrue(drained(recorder).isEmpty())
    }

    @Test
    fun `a directory of the root replaced by a link is asked about again`(@TempDir root: File) {
        val real = File(root, "real").apply { mkdirs() }
        val replaced = File(root, "replaced").apply { mkdirs() }
        val recorder = recorder(root)
        recorder.listings.listed(replaced)
        drained(recorder)

        val link = Files.createSymbolicLink(File(root, "link").toPath(), real.toPath()).toFile()
        replaced.delete()
        recorder.listings.listed(arrayOf<Any>(link, replaced))
        link.renameTo(replaced)
        recorder.listings.listed(replaced)

        assertEquals(setOf("real"), below(root, drained(recorder)))
    }

    @Test
    fun `an entry a class path search asks for is not kept beside the lookup, and one asked for by itself is`(@TempDir root: File) {
        val own = jar(File(root, "own.jar"), "a/A.class")
        val recorder = recorder(root)

        recorder.lookup("a.Searched")
        ZipFile(own).use {
            recorder.entry(arrayOf<Any?>(it, "a/Searched.class", null))
            recorder.entry(arrayOf<Any?>(it, "a/Asked.class", null))
        }

        assertEquals(listOf(AgentContract.TOUCH_LOOKUP to "a.Searched", name to "a/Asked.class"), drained(recorder))
    }

    @Test
    fun `a directory above the root, spelled through it, is not kept`(@TempDir dir: File) {
        val root = File(dir, "root").apply { mkdirs() }
        File(dir, "outside").mkdirs()
        val recorder = recorder(root)

        recorder.listings.listed(File(root, "../outside"))
        recorder.listings.listed(File(root, ".."))
        recorder.listings.listed(File(root, "../root/a"))

        assertEquals(listOf(directory to File(root, "a").absolutePath), drained(recorder))
    }

    @Test
    fun `a directory of the root under another name is kept beneath the root, and one that cannot be told is every directory`(
        @TempDir root: File, @TempDir mount: File,
    ) {
        File(mount, "a").mkdirs()
        val mounted = TouchRecorder(root.path) { a, _ -> a == mount.toPath().toRealPath() }.also { it.listings.record(); it.drain() }
        mounted.listings.listed(mount)
        mounted.listings.listed(File(mount, "a"))
        assertEquals(listOf(directory to root.absolutePath, directory to File(root, "a").absolutePath), drained(mounted))

        val untold = TouchRecorder(root.path) { _, _ -> throw java.io.IOException("denied") }.also { it.listings.record(); it.drain() }
        untold.listings.listed(mount)
        assertEquals(listOf(directory to AgentContract.FIRST_TOUCH_ANY), drained(untold))

        val deleted = TouchRecorder(root.path) { a, _ -> throw java.nio.file.NoSuchFileException(a.toString()) }
            .also { it.listings.record(); it.drain() }
        deleted.listings.listed(mount)
        assertTrue(drained(deleted).isEmpty(), "a temporary directory deleted meanwhile is not the root")
    }

    @Test
    fun `what the JDK is about to refuse is no listing, and says nothing was lost`(@TempDir root: File, @TempDir elsewhere: File) {
        val recorder = recorder(root)

        recorder.listings.listed(null)
        recorder.listings.listed(arrayOf(handle, null))
        recorder.listings.listed(arrayOf<Any?>(null, null))
        recorder.listings.listed(File(elsewhere, "a\u0000b"))

        assertTrue(drained(recorder).isEmpty())
    }

    @Test
    fun `a file whose toString says something else is kept by its path`(@TempDir root: File) {
        val recorder = recorder(root)

        recorder.listings.listed(object : File(root, "a") {
            override fun toString() = "somewhere else"
        })

        assertEquals(listOf(directory to File(root, "a").absolutePath), drained(recorder))
    }

    @Test
    fun `listings are recorded only with every hook that feeds them, and a root`(@TempDir root: File) {
        val installed = { entries: String?, listings: String? -> ReadHooks.Installed(null, null, null, true, entries, null, null, listings, null) }
        val started = { recorder: TouchRecorder, hooks: ReadHooks.Installed ->
            recorder.recordListings(hooks)
            drained(recorder) == listOf(AgentContract.TOUCH_LISTINGS_RECORDED to "")
        }

        assertTrue(started(TouchRecorder(root.path), installed(null, null)))
        assertTrue(!started(TouchRecorder(root.path), installed(null, "a listing hook is missing")))
        assertTrue(!started(TouchRecorder(root.path), installed("an entry hook is missing", null)))
        assertTrue(!started(TouchRecorder(), installed(null, null)))
    }

    @Test
    fun `a directory listed through a handle is every directory, unless its path is absolute`(@TempDir root: File) {
        val recorder = recorder(root)

        recorder.listings.listed(arrayOf(handle, File(root, "a").absoluteFile.toPath()))
        recorder.listings.listed(arrayOf(handle, Paths.get("a")))

        assertEquals(
            listOf(directory to File(root, "a").absolutePath, directory to AgentContract.FIRST_TOUCH_ANY),
            drained(recorder),
        )
    }

    @Test
    fun `an archive listed or counted is kept unless it is a library jar from outside the root`(
        @TempDir root: File, @TempDir elsewhere: File,
    ) {
        val library = jar(File(elsewhere, "library.jar"), "lib/L.class")
        // Maven names a module of the build among the library jars.
        val sibling = jar(File(root, "sibling/target/sibling.jar"), "a/A.class")
        val fat = jar(File(elsewhere, "fat.jar"), "a/A.class")
        val recorder = recorder(root, library, sibling)

        ZipFile(library).use { recorder.enumerated(it) }
        ZipFile(library).use { recorder.listings.listed(it) }
        ZipFile(sibling).use { recorder.enumerated(it) }
        ZipFile(fat).use { recorder.listings.listed(it) }

        assertEquals(
            listOf(archive to sibling.absolutePath, archive to fat.absolutePath),
            drained(recorder).filter { it.first == archive },
        )
    }

    @Test
    fun `where no library jar was named, every archive listed is kept`(@TempDir root: File, @TempDir elsewhere: File) {
        val library = jar(File(elsewhere, "library.jar"), "lib/L.class")
        val recorder = recorder(root)

        ZipFile(library).use { recorder.enumerated(it) }

        assertEquals(listOf(archive to library.absolutePath), drained(recorder))
    }

    @Test
    fun `a class or source file asked for as a resource is kept by name, once, and any other resource is not`(@TempDir root: File) {
        val recorder = recorder(root)

        for (asked in listOf("a/Absent.class", "a/Absent.class", "a/Script.groovy", "data.txt", "a/")) {
            recorder.listings.listed(asked)
        }

        assertEquals(listOf(name to "a/Absent.class", name to "a/Script.groovy"), drained(recorder))
    }

    @Test
    fun `a class looked for in the build's own jar is kept by name, and in a library jar is not`(
        @TempDir root: File, @TempDir elsewhere: File,
    ) {
        val library = jar(File(elsewhere, "library.jar"), "lib/L.class")
        val own = jar(File(root, "build/libs/own.jar"), "a/A.class")
        val recorder = recorder(root, library)

        ZipFile(library).use { recorder.entry(arrayOf<Any?>(it, "lib/Absent.class", null)) }
        ZipFile(own).use { recorder.entry(arrayOf<Any?>(it, "a/Absent.class", null)) }

        assertEquals(listOf(name to "a/Absent.class"), drained(recorder).filter { it.first == name })
    }

    @Test
    fun `a listing that cannot be recorded says so at every later drain, and leaves the reads as they were`(@TempDir root: File) {
        val recorder = recorder(root)
        val reads = recorder.incomplete()

        recorder.listings.listed(arrayOf(handle, "no path at all"))

        val lost = listOf(AgentContract.TOUCH_LISTINGS_LOST to "a listing could not be recorded")
        assertEquals(lost, drained(recorder))
        assertEquals(lost, drained(recorder))
        assertEquals(reads, recorder.incomplete())
    }

    @Test
    fun `nothing is kept before recording starts, or for the agent's own listings`(@TempDir root: File) {
        val unstarted = TouchRecorder(root.path)
        unstarted.listings.listed(root)
        assertTrue(drained(unstarted).isEmpty())

        val recorder = recorder(root)
        recorder.inside.set(true)
        recorder.listings.listed(root)
        assertTrue(drained(recorder).isEmpty())
    }

    @Test
    fun `a listing in another letter case is kept under the case on disk too`(@TempDir root: File) {
        val real = File(root, "Classes").apply { mkdirs() }
        val other = File(root, "classes")
        assumeTrue(other.isDirectory, "a case-insensitive file system")
        val recorder = recorder(root)

        recorder.listings.listed(other)

        assertTrue(drained(recorder).any { File(it.second).name == real.name })
    }
}
