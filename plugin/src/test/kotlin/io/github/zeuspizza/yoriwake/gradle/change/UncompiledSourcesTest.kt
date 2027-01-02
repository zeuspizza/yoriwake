package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Files with set times stand for what an editor saved and a compiler wrote: the larger the number, the later. */
class UncompiledSourcesTest {

    @TempDir
    lateinit var root: File

    private val path = "lib/src/main/java/a/A.java"
    private val map get() = File(root, "map")
    private val build get() = File(root, "lib/build")
    private val classes get() = File(build, "classes/java/main")
    private var committed: String? = null

    private fun File.at(time: Int) = apply { Files.setLastModifiedTime(toPath(), FileTime.fromMillis(1_700_000_000_000 + time * 1000L)) }

    private fun saved(time: Int, text: String, path: String = this.path) =
        File(root, path).apply { parentFile.mkdirs(); writeText("package a;\n$text") }.at(time)

    private fun classOf(name: String, value: String, source: String) = ClassWriter(0).run {
        visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
        visitSource(source, null)
        visitField(Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "value", "Ljava/lang/String;", null, value).visitEnd()
        visitEnd()
        toByteArray()
    }

    private fun compiled(time: Int, value: String, vararg names: String = arrayOf("a/A"), source: String = "A.java", into: File = classes) =
        names.forEach { File(into, "$it.class").apply { parentFile.mkdirs(); writeBytes(classOf(it, value, source)) }.at(time) }

    private fun sha(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    /** A map recorded with the classes that are there, over [files] git does not pin. */
    private fun recorded(vararg files: Pair<String, WorkingTree.State>, time: Int = 0) {
        map.mkdirs()
        val digests = classes.walk().filter(File::isFile).associate {
            it.relativeTo(classes).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.') to Recordability.classDigest(it.readBytes()).value!!
        }
        CoverageDecoder.writeClasspathFilesTo(File(map, CoverageDecoder.CLASS_DIGESTS_FILE), digests)
        File(map, WorkingTree.SNAPSHOT_FILE).writeText(WorkingTree.render(WorkingTree.Snapshot(1_700_000_000_000 + time * 1000L, files.toMap())))
    }

    /** What a run names; git finds every source changed that does not hold what [committed] says. */
    private fun named(
        vararg changed: String = arrayOf(path), classpath: List<File> = listOf(classes), testOutputs: List<File> = emptyList(),
        buildDir: File = build, here: Boolean = false, classDirs: (String) -> List<File> = { listOf(classes) },
    ): List<String> {
        val asked = UncompiledSources.Asked(
            map, root, changed.toList(), "c0mm1t", classDirs, UncompiledSources.Loaded(classpath, testOutputs, listOf(buildDir)),
            git = { arguments -> if (arguments.first() == "diff") listOf(path) else listOf("") },
            raw = { arguments -> committed.takeIf { arguments == listOf("cat-file", "blob", "c0mm1t:./$path") } },
            recordedHere = { here },
        )
        return UncompiledSources.check(asked).also { assertEquals(it, UncompiledSources.named(map)) }
    }

    /** The first edit compiled and seen by a run. */
    @BeforeEach
    fun seen() {
        map.mkdirs()
        saved(10, "class A { int one; }")
        compiled(20, "one")
        assertEquals(emptyList(), named())
    }

    @Test
    fun `an edit after the one a run saw compiled is named until something compiles it`() {
        saved(30, "class A { int two; }")
        assertEquals(listOf(path), named())
        assertEquals(listOf(path), named(), "a second run says so again")

        compiled(40, "two")
        assertEquals(emptyList(), named())
        saved(50, "class A { int three; }")
        assertEquals(listOf(path), named())
    }

    @Test
    fun `an edit taken back is named though it is no change any more, and so is a source taken away`() {
        saved(30, "class A { }")
        assertEquals(listOf(path), named(changed = arrayOf()))
        File(root, path).delete()
        assertEquals(listOf(path), named(changed = arrayOf()))
        File(classes, "a/A.class").delete()
        assertEquals(emptyList(), named(changed = arrayOf()), "its class went with it")
        assertFalse(File(map, UncompiledSources.FILE).exists())
    }

    @Test
    fun `a source moved to another source directory is not named, and one that goes with its module is not either`() {
        val moved = "lib/src/main/extra/a/A.java"
        assertTrue(File(root, moved).parentFile.mkdirs())
        File(root, path).copyTo(File(root, moved)).at(10)
        File(root, path).delete()
        assertEquals(emptyList(), named(path, moved))
        assertEquals(emptyList(), named(path, moved), "nor by the note of its new place")
        // Moved by git, which writes it anew: the note goes with it.
        saved(10, "class A { int one; }")
        File(root, moved).delete()
        forgotten()
        assertEquals(emptyList(), named(path))
        File(root, path).delete()
        saved(25, "class A { int one; }", moved)
        assertEquals(emptyList(), named(path, moved))
        saved(30, "class A { int two; }", moved)
        assertEquals(listOf(moved), named(path, moved))

        // The directory the module left behind is no output of this build, though its new jar holds the same class.
        File(root, moved).delete()
        val asked = UncompiledSources.Asked(
            map, root, emptyList(), null, { emptyList() }, UncompiledSources.Loaded(listOf(jar("libs/lib/build/libs/lib.jar")), emptyList(), listOf(File(root, "libs/lib/build"))),
        )
        assertEquals(emptyList(), UncompiledSources.check(asked))
    }

    @Test
    fun `a source that came into place with an older time is named`() {
        saved(5, "class A { int two; }")
        assertEquals(listOf(path), named())
    }

    @Test
    fun `the same text saved again, or with other line ends, is not named`() {
        saved(30, "class A { int one; }")
        assertEquals(emptyList(), named())
        File(root, path).apply { writeText(readText().replace("\n", "\r\n")) }.at(40)
        assertEquals(emptyList(), named())

        // Compiled with line ends of both kinds, then with one.
        saved(50, "class A {\r\nint two; }")
        compiled(60, "two")
        assertEquals(emptyList(), named())
        saved(70, "class A {\nint two; }")
        assertEquals(emptyList(), named())
    }

    @Test
    fun `a note of classes in a directory the build has left gives way to one of those it makes now`() {
        val now = File(root, "lib/out")
        val there = File(now, "classes/java/main")
        compiled(20, "one", into = there)
        fun named() = named(classpath = listOf(there), buildDir = now) { listOf(there) }
        assertEquals(emptyList(), named())
        saved(30, "class A { int two; }")
        assertEquals(listOf(path), named())
    }

    @Test
    fun `a source back at the recorded text keeps no note, but where the run does not know the change`() {
        assertEquals(emptyList(), named(changed = arrayOf()))
        assertFalse(File(map, UncompiledSources.FILE).exists())
        seen()
        val asked = UncompiledSources.Asked(map, root, emptyList(), null, { emptyList() }, UncompiledSources.Loaded(listOf(classes), emptyList(), listOf(build)))
        assertEquals(emptyList(), UncompiledSources.check(asked))
        assertTrue(File(map, UncompiledSources.FILE).exists())
    }

    @Test
    fun `an edit a build compiled that no run saw is not named, whatever its classes look like`() {
        saved(30, "class A { int one; } // said")
        compiled(40, "one")
        assertEquals(emptyList(), named())
        // Compiled, then saved again with that text before a run looked: the note is of other class files.
        saved(50, "class A { int one; } // more")
        compiled(60, "one")
        saved(70, "class A { int one; } // more")
        assertEquals(emptyList(), named())
    }

    private fun forgotten() {
        File(map, UncompiledSources.FILE).delete()
    }

    @Test
    fun `the first edit after a recording is named where the classes are still the recorded ones`() {
        forgotten()
        recorded()
        committed = "package a;\nclass A { int one; }"
        saved(30, "class A { int two; }")
        assertEquals(listOf(path), named())

        saved(40, "class A { int one; }")
        assertEquals(emptyList(), named(), "back at the recorded text, which these classes are of")
        saved(50, "class A { int three; }")
        assertEquals(listOf(path), named())
    }

    @Test
    fun `classes the map holds no digest of are the recorded ones where this clone recorded it after they were written`() {
        committed = "package a;\nclass A { int one; }"
        fun missed(recordedAt: Int, here: Boolean): List<String> {
            forgotten()
            recorded(time = recordedAt)
            CoverageDecoder.writeClasspathFilesTo(File(map, CoverageDecoder.CLASS_DIGESTS_FILE), emptyMap())
            saved(30, "class A { int two; }")
            return named(here = here)
        }
        assertEquals(listOf(path), missed(recordedAt = 25, here = true))
        assertEquals(emptyList(), missed(recordedAt = 25, here = false), "another machine's clock, and its classes")
        assertEquals(emptyList(), missed(recordedAt = 15, here = true), "a build wrote them since")

        forgotten()
        recorded(time = 50)
        compiled(20, "of another build, put back with its time")
        assertEquals(emptyList(), named(here = true), "the map holds the digest, and it is another")
    }

    @Test
    fun `a source recorded as it is now is not named, saved again or not`() {
        forgotten()
        recorded()
        committed = "package a;\nclass A { int one; }"
        saved(30, "class A { int one; }")
        assertEquals(emptyList(), named())
        File(root, path).apply { writeText(readText().replace("\n", "\r\n")) }.at(40)
        assertEquals(emptyList(), named(), "git writes other line ends into the working tree")

        // Git alone would call it changed: it was not committed when the map was recorded.
        val text = saved(30, "class A { int two; }").readText()
        recorded(path to WorkingTree.Present("-", 1, sha(text)))
        assertEquals(emptyList(), named())
        saved(40, "class A { int three; }")
        assertEquals(listOf(path), named())
    }

    @Test
    fun `where the map does not know the text or the classes nothing is named`() {
        committed = "package a;\nclass A { int one; }"
        saved(30, "class A { int two; }")
        fun quiet(why: String) = assertEquals(emptyList(), named(), why)
        forgotten()
        quiet("no map")
        recorded(path to WorkingTree.Hidden("x"))
        quiet("a secret")
        recorded(path to WorkingTree.Unknown)
        quiet("unreadable then")
        recorded()
        compiled(25, "another")
        quiet("the classes are not the recorded ones")
        compiled(25, "one", "a/A", "a/B")
        quiet("one class the map does not hold")
        recorded()
        compiled(40, "one")
        quiet("one class written after the edit, and one before")
        compiled(30, "one", "a/A", "a/B")
        quiet("classes as old as their source")
        forgotten()
        compiled(20, "one", "a/A", "a/B")
        committed = null
        quiet("git cannot say what was committed")
        committed = "package a;\n// \uFFFD"
        quiet("a text that is not UTF-8")
        committed = "package a;\nclass A { int one; }"
        assertEquals(listOf(path), named())
    }

    @Test
    fun `a note that cannot be read is written anew`() {
        File(map, UncompiledSources.FILE).writeText("torn\t\n$path\tx\tdir\tfile\tnot-a-time\n")
        saved(30, "class A { int two; }")
        assertEquals(emptyList(), named())
        compiled(40, "two")
        assertEquals(emptyList(), named())
        saved(50, "class A { int three; }")
        assertEquals(listOf(path), named())
    }

    private fun jar(name: String, rewritten: Boolean = false) = File(root, name).apply {
        parentFile.mkdirs()
        ZipOutputStream(outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("a/A.class"))
            zip.write(if (rewritten) classOf("a/A", "woven", "A.java") else File(classes, "a/A.class").readBytes())
        }
    }

    @Test
    fun `a module's jar stands for its main classes, and for others only where it holds them`() {
        saved(30, "class A { int two; }")
        val own = jar("lib/build/libs/lib.jar", rewritten = true)
        assertEquals(listOf(path), named(classpath = listOf(own)), "a plugin may rewrite the classes in it")
        assertEquals(listOf(path), named(classpath = listOf(jar("home/transforms/1/transformed/lib.jar"))))
        assertEquals(emptyList(), named(classpath = listOf(jar("home/transforms/1/transformed/lib.jar", rewritten = true))), "another version of it")
        assertEquals(emptyList(), named(classpath = emptyList()), "a module this task does not load")

        val test = "lib/src/test/java/a/A.java"
        val testClasses = File(build, "classes/java/test")
        saved(10, "class A { int one; }", test)
        compiled(20, "of the tests", into = testClasses)
        fun sibling() = named(test, classpath = listOf(own), classDirs = { listOf(testClasses) })
        sibling()
        saved(30, "class A { int two; }", test)
        assertFalse(test in sibling(), "the jar holds another class of that name")
        assertContains(named(test, classpath = emptyList(), testOutputs = listOf(testClasses), classDirs = { listOf(testClasses) }), test)
    }

    @Test
    fun `no class source, and one whose source set nobody can tell, are not looked at`() {
        forgotten()
        recorded()
        committed = "package a;\nclass A { int one; }"
        saved(30, "class A { int two; }")
        assertEquals(emptyList(), named(classDirs = { emptyList() }))
        assertEquals(emptyList(), named("lib/src/main/resources/a.txt", "\"lib/\\303.java\""))
    }

    @Test
    fun `the line names a few of many`() {
        val line = UncompiledSources.line(":app:test", (1..7).map { "$it.java" })
        assertContains(line, "[yoriwake] :app:test: no test of this task ran a change that nothing has compiled: 1.java, 2.java, 3.java, 4.java, 5.java and 2 more. ")
        assertContains(UncompiledSources.line(":test", listOf("A.java")), "compiled: A.java. ")
    }
}
