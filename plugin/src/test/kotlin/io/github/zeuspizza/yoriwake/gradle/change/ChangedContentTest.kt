package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.io.RandomAccessFile
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The two inputs of the test task that hold a changed path's content. */
class ChangedContentTest {

    @TempDir
    lateinit var root: File

    private fun write(path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun digest(vararg paths: String, repository: File? = null) = ChangedContentSource.digest(root, repository, paths.toList())

    @Test
    fun `a file's content, its absence and its name each move the digest, the order of the paths does not`() {
        val absent = digest("a.txt")
        write("a.txt", "one")
        val one = digest("a.txt")
        write("a.txt", "two")
        val two = digest("a.txt")
        write("b.txt", "two")

        assertEquals(4, setOf(absent, one, two, digest("b.txt")).size)
        assertEquals(two, digest("a.txt"))
        assertEquals(digest("a.txt", "b.txt"), digest("b.txt", "a.txt"))
    }

    @Test
    fun `a file that can no longer be executed is another state of it`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(File.separatorChar == '/', "Windows has no such bit")
        val script = write("run.sh", "#!/bin/sh")
        assertTrue(script.setExecutable(true))
        val before = digest("run.sh")

        assertTrue(script.setExecutable(false))

        assertNotEquals(before, digest("run.sh"))
    }

    @Test
    fun `an empty file, an empty directory and nothing at all are three states`() {
        val absent = digest("a")
        write("a", "")
        val file = digest("a")
        File(root, "a").delete()
        File(root, "a").mkdirs()

        assertEquals(3, setOf(absent, file, digest("a")).size)
    }

    @Test
    fun `a file too large to read counts by its size and time`() {
        val large = File(root, "dump.hprof")
        RandomAccessFile(large, "rw").use { it.setLength(65L * 1024 * 1024) }
        large.setLastModified(1_000_000_000_000)
        val before = digest("dump.hprof")
        assertEquals(before, digest("dump.hprof"))
        large.setLastModified(1_000_000_100_000)

        assertNotEquals(before, digest("dump.hprof"))
    }

    @Test
    fun `a path outside the build's root is read from the repository's top`() {
        val backend = File(root, "backend").apply { mkdirs() }
        write("deploy/app.json", "one")
        val one = ChangedContentSource.digest(backend, root, listOf("deploy/app.json"))
        write("deploy/app.json", "two")

        assertNotEquals(one, ChangedContentSource.digest(backend, root, listOf("deploy/app.json")))
    }

    @Test
    fun `a path git quotes is read under its own name`() {
        assertEquals("config/gr\u00f6\u00dfe.json", ChangedContentSource.unquoted("\"config/gr\\303\\266\\303\\237e.json\""))
        assertEquals("a\tb\"c\\d", ChangedContentSource.unquoted("\"a\\tb\\\"c\\\\d\""))
        assertEquals("\uD83D\uDE00\"", ChangedContentSource.unquoted("\"\uD83D\uDE00\\\"\""), "unescaped beside a quote")
        assertEquals("plain name", ChangedContentSource.unquoted("plain name"))

        write("config/gr\u00f6\u00dfe.json", "one")
        val one = digest("\"config/gr\\303\\266\\303\\237e.json\"")
        write("config/gr\u00f6\u00dfe.json", "two")

        assertNotEquals(one, digest("\"config/gr\\303\\266\\303\\237e.json\""))
    }

    @Test
    fun `a quoted path in another encoding than UTF-8 counts each time`() {
        val latin1 = "\"config/gr\\366e.json\""

        assertNull(ChangedContentSource.unquoted(latin1))
        assertNotEquals(digest(latin1), digest(latin1))
    }

    /** A class whose constant pool holds [constants]. */
    private fun classWith(vararg constants: String): ByteArray = ClassWriter(0).apply {
        visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "a/Tagged", null, "java/lang/Object", null)
        // A long takes two entries of the pool, the second of which holds nothing.
        visitField(Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "L", "J", null, 1234567890123L).visitEnd()
        constants.forEach { newUTF8(it) }
        visitEnd()
    }.toByteArray()

    private fun directory(name: String, bytes: ByteArray) =
        File(root, name).apply { File(this, "a/Tagged.class").apply { parentFile.mkdirs() }.writeBytes(bytes) }

    private fun jar(name: String, bytes: ByteArray) = File(root, name).apply {
        JarOutputStream(outputStream()).use { it.putNextEntry(JarEntry("a/Tagged.class")); it.write(bytes) }
    }

    private val paths = listOf("app/data/a.sql", "other/A.java")

    private fun named(vararg classes: File, budget: Long = QueryScan.TAG_BUDGET_BYTES) =
        TaggedContentSource.named(paths, classes.toList(), "app", budget)

    @Test
    fun `a tag in a class directory or a jar names its paths, relative to the test's project`() {
        assertEquals(listOf("app/data/a.sql"), named(directory("d", classWith("yoriwake-depends-on:data/**"))))
        assertEquals(listOf("other/A.java"), named(jar("j.jar", classWith("yoriwake-depends-on:/other/**"))))
        assertEquals(listOf("other/A.java"), named(directory("spaced", classWith(" yoriwake-depends-on:/other/** "))), "JUnit trims a tag")
        assertEquals(emptyList(), named(directory("none", classWith("a test"))))
        assertEquals(emptyList(), named(File(root, "never-built")))
    }

    @Test
    fun `a tag's glob is read as written, characters beyond ASCII included`() {
        val found = QueryScan.dependsOnGlobs(listOf(directory("d", classWith("yoriwake-depends-on:/dätä/\u0416/**"))))

        assertEquals(setOf("/dätä/\u0416/**"), found)
    }

    @Test
    fun `a rebuilt jar is read again`() {
        val file = jar("j.jar", classWith("yoriwake-depends-on:/other/**"))
        assertEquals(listOf("other/A.java"), named(file))
        file.delete()
        jar("j.jar", classWith("no tag"))
        file.setLastModified(file.lastModified() + 5_000)

        assertEquals(emptyList(), named(file))
    }

    @Test
    fun `tags that cannot be told name every path`() {
        assertEquals(paths, named(directory("malformed", classWith("yoriwake-depends-on:**"))), "a glob the tag grammar refuses")
        assertEquals(paths, named(directory("prefix", classWith("yoriwake-depends-on:"))), "a tag completed at run time")
        assertEquals(paths, named(directory("recipe", classWith("yoriwake-depends-on:/a/file-\u0001"))), "a concatenation's recipe")
        assertEquals(paths, named(File(root, "broken.jar").apply { writeText("not a zip") }), "a jar that cannot be read")
        assertEquals(paths, named(directory("cut", "..yoriwake-depends-on:x..".toByteArray())), "a class that cannot be read")
    }

    @Test
    fun `classes past the budget name every path, whether or not the jar was read before`() {
        val file = jar("j.jar", classWith("no tag"))
        assertEquals(emptyList(), named(file))

        assertNull(QueryScan.dependsOnGlobs(listOf(file), budget = 10))
        assertEquals(paths, named(directory("d", classWith("no tag")), budget = 10))
    }

    @Test
    fun `a downloaded library and the agent are not searched, a transformed artifact is`() {
        val home = File(root, "home")

        assertTrue(TaggedContentSource.isLibrary(File(home, "caches/modules-2/files-2.1/g/a/1/x/a.jar"), home))
        assertTrue(TaggedContentSource.isLibrary(File(root, ".gradle/yoriwake-agent/yoriwake-agent.jar"), home))
        assertFalse(TaggedContentSource.isLibrary(File(home, "caches/8.14.5/transforms/ab/transformed/a.jar"), home))
        assertFalse(TaggedContentSource.isLibrary(File(home, "checkout/build/classes/java/test"), home), "a checkout below the Gradle user home")
        assertFalse(TaggedContentSource.isLibrary(File(root, "support/build/libs/support.jar"), home))
    }
}
