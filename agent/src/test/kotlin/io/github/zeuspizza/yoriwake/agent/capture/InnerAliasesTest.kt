package io.github.zeuspizza.yoriwake.agent.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A read through another name of a directory inside the project, kept under the project's own path. */
class InnerAliasesTest {

    @TempDir
    lateinit var root: File

    /** What a mount shows of the project; a test cannot mount, so [aliased] says which directory it is. */
    @TempDir
    lateinit var mount: File

    private val resources get() = File(root, "build/resources/test")

    private fun file(dir: File, path: String) = File(dir, path).apply { parentFile.mkdirs(); writeText("a") }

    private fun drained(recorder: TouchRecorder) = recorder.drain().filter { it[0] == AgentContract.TOUCH_RESOURCE }.map { it[1] }

    private fun real(file: File): Path = file.toPath().toRealPath()

    /** Keys as Linux and macOS give them, [mount] having the one of [aliased]. */
    private fun keys(aliased: File, asked: MutableList<Path> = mutableListOf()) = InnerAliases.FileKey { directory ->
        asked.add(directory)
        val shown = if (directory == real(mount)) aliased.toPath() else directory
        InnerAliases.FILE_KEY.of(shown) ?: shown.toRealPath().toString()
    }

    private fun recorder(inner: List<File>, keys: InnerAliases.FileKey, same: TouchRecorder.SameFile = TouchRecorder.SameFile { a, b -> java.nio.file.Files.isSameFile(a, b) }) =
        TouchRecorder(root.path, same, keys, inner.map(File::toPath))

    @Test
    fun `a file read through an alias of a directory inside the root is kept under the root's own path`() {
        resources.mkdirs()
        val recorder = recorder(listOf(resources), keys(resources))
        recorder.read(file(mount, "app.properties"))
        recorder.read(file(mount, "deep/er/x.txt"))

        assertEquals(listOf(File(resources, "app.properties").path, File(resources, "deep/er/x.txt").path), drained(recorder))
    }

    @Test
    fun `without the setting a read through such an alias is not recorded`() {
        resources.mkdirs()
        val recorder = TouchRecorder(root.path)
        recorder.read(file(mount, "app.properties"))
        assertEquals(emptyList(), drained(recorder))
    }

    @Test
    fun `an alias of a directory above or below the classpath's own places the read as deep as it lies`() {
        val fixtures = File(resources, "fixtures").apply { mkdirs() }
        val inner = listOf(resources, File(root, "build/resources"), File(root, "build"), fixtures)
        val below = recorder(inner, keys(fixtures))
        below.read(file(mount, "x.json"))
        assertEquals(listOf(File(fixtures, "x.json").path), drained(below))

        val above = recorder(inner, keys(File(root, "build")))
        above.read(file(mount, "resources/test/app.properties"))
        assertEquals(listOf(File(resources, "app.properties").path), drained(above))
    }

    @Test
    fun `an alias that lies beneath the root adds the file's own path to the one it was read by`() {
        resources.mkdirs()
        val inside = File(root, "mnt").apply { mkdirs() }
        val own = InnerAliases.FileKey { dir ->
            val shown = if (dir == real(inside)) resources.toPath() else dir
            InnerAliases.FILE_KEY.of(shown) ?: shown.toRealPath().toString()
        }
        val recorder = recorder(listOf(resources), own)
        val read = file(inside, "app.properties")
        recorder.read(read)
        // The path as opened, resolved too where a link lies above the root, and then the file's own.
        assertEquals(setOf(read.absolutePath, File(resources, "app.properties").path), drained(recorder).toSet())

        val direct = file(resources, "direct.properties")
        recorder.read(direct)
        assertEquals(listOf(direct.absolutePath), drained(recorder), "its own name says it already")
    }

    @Test
    fun `an entry of a jar opened through such an alias is kept under the jar's own path`() {
        val libs = File(root, "build/libs").apply { mkdirs() }
        val jar = File(mount, "lib.jar")
        ZipOutputStream(jar.outputStream()).use { it.putNextEntry(ZipEntry("x.properties")); it.closeEntry() }
        val recorder = recorder(listOf(libs), keys(libs))
        ZipFile(jar).use { zip -> recorder.read(arrayOf<Any>(zip, zip.getEntry("x.properties"))) }
        assertEquals(listOf(File(libs, "lib.jar").path + "!/x.properties"), drained(recorder))
    }

    @Test
    fun `a read elsewhere is not recorded, and each directory is asked about once`() {
        resources.mkdirs()
        val asked = mutableListOf<Path>()
        val recorder = recorder(listOf(resources), keys(File(root, "nothing"), asked).let { inner -> InnerAliases.FileKey { if (it == real(mount)) { asked.add(it); "elsewhere" } else inner.of(it) } })
        recorder.read(file(mount, "x.txt"))
        val first = asked.size
        recorder.read(file(mount, "y.txt"))
        assertEquals(emptyList(), drained(recorder))
        assertEquals(first, asked.size, asked.toString())
    }

    @Test
    fun `a failed open of a path below a file counts as the read of that path alone`() {
        resources.mkdirs()
        val below = File(file(root, "build/app.jar"), "x")
        val recorder = recorder(listOf(resources), keys(resources))
        recorder.read(below)
        assertEquals(listOf(below.absolutePath), drained(recorder))
    }

    @Test
    fun `a directory that cannot be told counts as a read of every file, one deleted since as none`() {
        resources.mkdirs()
        fun failing(failure: java.io.IOException) = recorder(listOf(resources), { directory ->
            if (directory == real(mount)) throw failure else directory.toString()
        }).also { it.read(file(mount, "x.txt")) }.let(::drained)
        assertEquals(listOf(File.separator), failing(java.io.IOException("unreadable")))
        assertEquals(emptyList(), failing(java.nio.file.NoSuchFileException("gone")))
    }

    @Test
    fun `where the platform gives no keys only the root of a path is compared`() {
        resources.mkdirs()
        val drive = real(mount).root
        val compared = mutableListOf<Path>()
        val same = TouchRecorder.SameFile { a, b ->
            if (b.startsWith(root.toPath().resolve("build"))) compared.add(a)
            a == drive && b == resources.toPath()
        }
        val recorder = recorder(listOf(File(root, "gone"), resources), { null }, same)
        val read = file(mount, "x.txt")
        recorder.read(read)
        assertEquals(listOf(resources.toPath().resolve(drive.relativize(real(read))).toString()), drained(recorder))
        assertEquals(setOf(drive), compared.toSet())
    }

    @Test
    fun `the directories the host lists are read back, and a list that is missing leaves the reads unknown`() {
        val list = File(mount, "inner.tsv").apply { writeText(Tsv.escape(File(root, "a b").path) + "\n" + File(root, "c").path + "\n") }
        assertEquals(listOf(File(root, "a b").toPath(), File(root, "c").toPath()), InnerAliases.listed(list.path))

        val recorder = TouchRecorder(root.path)
        assertNull(recorder.placeInnerAliases(null))
        assertNull(recorder.placeInnerAliases(list.path))
        assertContains(assertNotNull(recorder.placeInnerAliases(File(mount, "missing.tsv").path)), "aliasReadsStrict")
        assertTrue(drained(recorder).isEmpty())
    }
}
