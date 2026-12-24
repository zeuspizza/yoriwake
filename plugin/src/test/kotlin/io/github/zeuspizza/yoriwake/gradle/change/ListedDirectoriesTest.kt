package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.bytecode.DigestScan
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.file.Files
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which directories a listing test must have seen otherwise, for a class that came or a source that went. */
class ListedDirectoriesTest {

    @TempDir
    lateinit var temp: File

    private val root get() = File(temp, "root").apply { mkdirs() }
    private var build = "build"
    private val main get() = File(root, "$build/main")
    private val test get() = File(root, "$build/test")
    private val aboveTest get() = setOf("./", "$build/", "$build/test/", "$build/test/a/")
    private val aboveSource = setOf("./", "src/", "src/test/", "src/test/java/", "src/test/java/a/")

    private val names = setOf("/NewTest.class", "/NewTest.java")

    private fun compile(name: String, into: File) = File(into, name.replace('.', '/') + ".class").apply { parentFile.mkdirs() }.writeBytes(
        ClassWriter(0).apply {
            visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null)
            visitEnd()
        }.toByteArray(),
    )

    private fun source(path: String) = File(root, path).apply { parentFile.mkdirs() }.writeText("")

    /** The answer for sources by path and the classes each names; a source is there when [source] wrote it. */
    private fun changed(vararg paths: Pair<String, String>, held: Set<String> = emptySet()): Set<String> {
        listOf(main, test).forEach(File::mkdirs)
        val change = ChangeDetection.Change(
            paths.mapTo(mutableSetOf()) { it.second }, emptyList(), prefixesByPath = paths.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() },
        )
        val artifacts = TaskArtifacts(setOf(test, main), listOf(File(root, build).path), setOf(test))
        val now = (artifacts.classDigests() as DigestScan.Found).digests.keys
        // The edited classes with the new and the gone ones, as the comparison answers.
        return ListedDirectories.changed(change, now + held, artifacts, root, held)
    }

    @Test
    fun `a new test class changes the directories above its class file and its source file`() {
        source("src/test/java/a/NewTest.java")
        compile("a.NewTest", test)

        assertEquals(aboveTest + aboveSource + names, changed("src/test/java/a/NewTest.java" to "a.NewTest"))
    }

    @Test
    fun `an edited class changes none, and a nested class new in a test class only those of the class files`() {
        source("src/test/java/a/HeldTest.java")
        source("src/main/java/a/Held.java")
        compile("a.HeldTest", test)
        compile("a.Held", main)
        val held = setOf("a.HeldTest", "a.Held")
        assertEquals(emptySet(), changed("src/test/java/a/HeldTest.java" to "a.HeldTest", "src/main/java/a/Held.java" to "a.Held", held = held))

        compile("a.Held\$New", main)
        assertEquals(emptySet(), changed("src/main/java/a/Held.java" to "a.Held", held = held))
        compile("a.HeldTest\$New", test)
        assertEquals(aboveTest + "/HeldTest\$New.class", changed("src/test/java/a/HeldTest.java" to "a.HeldTest", held = held))
    }

    @Test
    fun `a nested class gone from a test class changes the directories above its package`() {
        source("src/test/java/a/HeldTest.java")
        compile("a.HeldTest", test)

        assertEquals(
            aboveTest + setOf("build/main/", "build/main/a/"),
            changed("src/test/java/a/HeldTest.java" to "a.HeldTest", held = setOf("a.HeldTest", "a.HeldTest\$Gone")),
        )
    }

    @Test
    fun `an edited Kotlin test whose file class holds a lambda changes none`() {
        source("src/test/kotlin/a/HeldTest.kt")
        val held = setOf("a.HeldTest", "a.HeldTestKt", "a.HeldTestKt\$helper\$1").onEach { compile(it, test) }

        assertEquals(emptySet(), changed("src/test/kotlin/a/HeldTest.kt" to "a.HeldTest", held = held))
    }

    @Test
    fun `an anonymous class or a lambda added to a test class, or gone from it, changes none`() {
        source("src/test/java/a/HeldTest.java")
        listOf("a.HeldTest", "a.HeldTest\$1", "a.HeldTest\$foo\$1", "a.HeldTest\$\$inlined\$map\$1").forEach { compile(it, test) }

        assertEquals(emptySet(), changed("src/test/java/a/HeldTest.java" to "a.HeldTest", held = setOf("a.HeldTest", "a.HeldTest\$2")))
    }

    @Test
    fun `a named nested class and a local class added to a test class change the directories above it`() {
        source("src/test/java/a/HeldTest.java")
        for (added in listOf("HeldTest\$Named", "HeldTest\$1Local")) {
            test.deleteRecursively()
            compile("a.HeldTest", test)
            compile("a.$added", test)

            assertEquals(aboveTest + "/$added.class", changed("src/test/java/a/HeldTest.java" to "a.HeldTest", held = setOf("a.HeldTest")))
        }
    }

    @Test
    fun `a nested class judged under its own name leaves the source file as it was`() {
        source("src/test/java/a/HeldTest.java")
        compile("a.HeldTest", test)
        compile("a.HeldTest\$New", test)
        val file = "src/test/java/a/HeldTest.java"

        assertEquals(
            aboveTest + "/HeldTest\$New.class",
            changed(file to "a.HeldTest", file to "a.HeldTest\$New", held = setOf("a.HeldTest")),
        )
    }

    @Test
    fun `a second class gone from a file that stays, and one the build generates, change the directories above it`() {
        source("src/main/java/a/Held.java")
        compile("a.Held", main)
        compile("a.Generated", test)

        val path = "src/main/java/a/Held.java" to "a.Held"
        assertEquals(aboveTest + "/Generated.class", changed(path, held = setOf("a.Held")))
        assertEquals(
            aboveTest + setOf("build/main/", "build/main/a/"),
            changed(path, held = setOf("a.Held", "a.Generated", "a.Second")),
        )
    }

    @Test
    fun `classes that were not compared may have changed any directory`() {
        val artifacts = TaskArtifacts(setOf(test), listOf(File(root, build).path), setOf(test))

        assertEquals(setOf("*/"), ListedDirectories.changed(ChangeDetection.Change(emptySet(), emptyList()), null, artifacts, root, emptySet()))
    }

    @Test
    fun `a name no class carries changes nothing while its file is there`() {
        source("src/test/java/a/Rates.kt")

        assertEquals(emptySet(), changed("src/test/java/a/Rates.kt" to "a.Rates"))
    }

    @Test
    fun `a new class of the main output changes the directories above it too`() {
        source("src/main/java/a/New.java")
        compile("a.New", main)

        assertEquals(
            setOf("./", "build/", "build/main/", "build/main/a/", "src/", "src/main/", "src/main/java/", "src/main/java/a/", "/New.class", "/New.java"),
            changed("src/main/java/a/New.java" to "a.New"),
        )
    }

    @Test
    fun `a source file that went changes the directories above it, and its package in every output`() {
        assertEquals(
            aboveTest + aboveSource + setOf("build/main/", "build/main/a/"),
            changed("src/test/java/a/GoneTest.java" to "a.GoneTest", held = setOf("a.GoneTest")),
        )
    }

    @Test
    fun `a test class rewritten in another language changes the directories above both source files`() {
        source("src/test/kotlin/a/HeldTest.kt")
        compile("a.HeldTest", test)

        val found = changed("src/test/java/a/HeldTest.java" to "a.HeldTest", "src/test/kotlin/a/HeldTest.kt" to "a.HeldTest", held = setOf("a.HeldTest"))

        assertEquals(setOf("src/test/java/a/", "src/test/kotlin/a/"), found.filterTo(mutableSetOf()) { it.startsWith("src/") && it.endsWith("/a/") })
    }

    @Test
    fun `a directory reached through a link counts under both names, and one outside the root as any`() {
        File(root, "real").mkdirs()
        assumeTrue(runCatching { Files.createSymbolicLink(File(root, "linked").toPath(), File(root, "real").toPath()) }.isSuccess, "links can be made here")
        build = "linked"
        source("src/test/java/a/NewTest.java")
        compile("a.NewTest", test)
        assertEquals(aboveTest + aboveSource + setOf("real/", "real/test/", "real/test/a/") + names, changed("src/test/java/a/NewTest.java" to "a.NewTest"))

        File(temp, "outside").mkdirs()
        Files.createSymbolicLink(File(root, "away").toPath(), File(temp, "outside").toPath())
        build = "away"
        compile("a.NewTest", test)
        assertEquals(aboveTest + aboveSource + (AgentContract.FIRST_TOUCH_ANY + "/") + names, changed("src/test/java/a/NewTest.java" to "a.NewTest"))
    }

    @Test
    fun `the run says which listing or name runs the tests, or that none is recorded`() {
        val map = File(temp, "map").apply { mkdirs() }
        val changed = setOf("./", "src/", "/New.class")
        fun reason(vararg rows: String, directories: Set<String> = changed): String? {
            File(map, AgentContract.LISTING_TOUCH_FILE).writeText((listOf("j\t0\trecorded\t") + rows).joinToString("") { "$it\n" })
            return ListedDirectories.reason(map, directories, LetterCase.TOLD_APART)
        }

        assertContains(ListedDirectories.reason(map, changed, LetterCase.TOLD_APART).orEmpty(), "does not record what the test JVMs listed, so every test runs")
        assertNull(ListedDirectories.reason(map, emptySet(), LetterCase.TOLD_APART))
        assertNull(reason("j\t1\tdirectory\tother", "j\t1\tname\ta/Other.class"))
        assertContains(reason("j\t1\tdirectory\tsrc").orEmpty(), "a test JVM listed src,")
        assertContains(reason("j\t1\tdirectory\t*").orEmpty(), "a directory that could not be told")
        assertContains(reason("j\t1\tname\ta/new.class").orEmpty(), "asked for a/new.class")
        assertContains(reason(directories = setOf("*/")).orEmpty(), "outside the root project")
    }
}
