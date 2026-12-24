package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import kotlin.test.assertEquals

/**
 * A path a test JVM read, or asked for in vain, against a changed one that differs from it in letter
 * case alone: one file where the project's file system ignores case, two elsewhere. The file system is
 * handed in, so both are tried on every machine.
 */
class LetterCaseOfReadsTest {

    @TempDir
    lateinit var root: File

    private val map get() = File(root, ".maps/app")

    /** A map whose one test JVM did [reads] and touched the class names [touches]. */
    private fun map(reads: List<String> = emptyList(), touches: List<String> = emptyList()) {
        fun write(name: String, text: String) = File(map.apply { mkdirs() }, name).writeText(text)
        write(AgentContract.COVERAGE_FILE, "SUCCESSFUL\t1\tdev.Other\tdev.T#t\n")
        write(AgentContract.POSITIONS_FILE, "run/w1\t1\tdev.T#t\n")
        write(AgentContract.FIRST_TOUCH_FILE, (touches + "dev.Other").joinToString("") { "run/w1\t1\t$it\n" })
        write(AgentContract.NAMED_TOUCH_FILE, "")
        write(AgentContract.MAP_SCHEMA_VERSION_FILE, "${AgentContract.MAP_SCHEMA_VERSION}")
        write(AgentContract.RESOURCE_TOUCH_FILE, "run/w1\t0\trecorded\tsources\n" + reads.joinToString("") { "run/w1\t1\tread\t$it\n" })
    }

    private fun view(classes: File) = object : ClasspathView {
        override val rootDir = root
        override val moduleDirs = mapOf("" to ":")
        override val buildDirs = mapOf(":" to File(root, "build").absolutePath)
        override val dependencyHomes = emptyMap<String, File>()
        override val ownPath = ":"
        override fun classpathFiles() = setOf(classes)
        override fun testOutputFiles() = setOf(classes)
        override fun compileTimeFiles() = emptySet<File>()
        override fun declaredModules(): Set<String>? = null
        override fun jacocoVersion(): String? = null
        override fun jacocoSetting() = ""
        override fun testJvm(): Int? = null
        override fun agentCeiling(): String? = null
    }

    /** A test class that holds [text] as a literal. */
    private fun classHolding(text: String): File = File(root, "build/classes").also { output ->
        val bytes = ClassWriter(0).apply {
            visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "dev/T", null, "java/lang/Object", null)
            visitMethod(Opcodes.ACC_STATIC, "m", "()Ljava/lang/String;", null, null).run {
                visitCode()
                visitLdcInsn(text)
                visitInsn(Opcodes.ARETURN)
                visitMaxs(1, 0)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()
        File(output, "dev/T.class").apply { parentFile.mkdirs() }.writeBytes(bytes)
    }

    @Test
    fun `a location counts as read under another letter case, a directory's or an archive's too, where case is ignored`() {
        val locations = listOf("docs/news.md", "libs/a.jar!/x.txt", "other/news.md")
        for ((read, found) in listOf(
            "docs/NEWS.md" to "docs/news.md", "DOCS" to "docs/news.md", "libs/A.jar" to "libs/a.jar!/x.txt", "Libs/a.jar!/x.txt" to "libs/a.jar!/x.txt",
        )) {
            assertEquals(setOf(found), PathIgnore.readLocations(listOf(read), locations, LetterCase.IGNORED), read)
            assertEquals(emptySet(), PathIgnore.readLocations(listOf(read), locations, LetterCase.TOLD_APART), read)
        }
        assertEquals(emptySet(), PathIgnore.readLocations(listOf("libs/a.jar!/X.txt"), locations, LetterCase.IGNORED))
        map(reads = listOf("src/main/scala/a.scala"))
        val sources = listOf("src/main/scala/A.scala")
        assertEquals(sources.toSet(), PathIgnore.sourcesRead(map, sources, LetterCase.IGNORED))
        assertEquals(emptySet(), PathIgnore.sourcesRead(map, sources, LetterCase.TOLD_APART))
    }

    @Test
    fun `a file of inline functions whose class a test asked for in another letter case left a trace`() {
        map(touches = listOf("dev.t"))
        File(map, CoverageDecoder.CLASS_DIGESTS_FILE).writeText("dev.T\tabc\n")
        File(map, AgentContract.EFFECTIVE_SCOPE_FILE).writeText(EffectiveScope(listOf("dev.*"), emptyList()).serialize() + "\n")
        val change = ChangeDetection.Change(setOf("dev.T"), emptyList(), inlineOnly = setOf("dev.T"))
        fun inlinedAway(letterCase: LetterCase) = establish({}, map, change, view(classHolding("x")), letterCase = letterCase).inlinedAway
        assertEquals(setOf("dev.T"), inlinedAway(LetterCase.TOLD_APART))
        assertEquals(emptySet(), inlinedAway(LetterCase.IGNORED))
    }

    @Test
    fun `what the map says of a path left out counts a read under another letter case`() {
        map(reads = listOf("docs/NEWS.md"))
        fun evidence(letterCase: LetterCase) = PathIgnore.evidence(listOf("docs/news.md"), map, letterCase).values.single()
        assertEquals(PathIgnore.Evidence.READ, evidence(LetterCase.IGNORED))
        assertEquals(PathIgnore.Evidence.NOT_READ, evidence(LetterCase.TOLD_APART))
    }

    @Test
    fun `a file asked for in vain under a build directory spelled otherwise is kept as a read there`() {
        fun kept(letterCase: LetterCase, vararg reads: String) = ReadByPath.offClasspath(
            reads.toList(), emptyMap(), listOf(File(root, "build").path), listOf(File(root, "build/classes")), root, letterCase,
        )
        assertEquals(listOf("Build/late.txt"), kept(LetterCase.IGNORED, "Build/late.txt", "build/CLASSES/late.txt", "src/late.txt"))
        // Java's own File takes the two for one on Windows, whatever file system is handed in.
        if (File("a") != File("A")) assertEquals(emptyList(), kept(LetterCase.TOLD_APART, "Build/late.txt"))
    }

    @Test
    fun `a changed file a test class names in another letter case stays, where case is ignored`() {
        map()
        val defaults = PathIgnore.Declaration(emptyList(), root, emptyList(), emptyList(), emptySet(), PathIgnore.DEFAULTS)
        fun ignored(text: String, letterCase: LetterCase) =
            scopedChange(listOf("docs/news.md"), view(classHolding(text)), ignore = defaults, mapDir = map, letterCase = letterCase).ignore

        assertEquals(PathIgnore.Protection.NAMED_IN_CLASSES, ignored("docs/NEWS.md", LetterCase.IGNORED).notIgnored.single().protection)
        assertEquals(listOf("docs/news.md"), ignored("docs/NEWS.md", LetterCase.TOLD_APART).ignored.map { it.path })
        assertEquals(PathIgnore.Protection.NAMED_IN_CLASSES, ignored("news.md", LetterCase.TOLD_APART).notIgnored.single().protection)
        assertEquals(listOf("docs/news.md"), ignored("docs/old.md", LetterCase.IGNORED).ignored.map { it.path })
    }

    @Test
    fun `a file without a dot in its name is named by a whole constant or the end of a path, not by a name that holds it`() {
        map()
        val entry = PathIgnore.Declaration(listOf("VERSION"), root, emptyList(), emptyList(), emptySet())
        fun kept(text: String) = scopedChange(
            listOf("VERSION"), view(classHolding(text)), ignore = entry, mapDir = map, letterCase = LetterCase.IGNORED,
        ).ignore.notIgnored.map { it.protection }

        for (text in listOf("version", "../Version", "conf\\version")) assertEquals(listOf(PathIgnore.Protection.NAMED_IN_CLASSES), kept(text), text)
        for (text in listOf("getVersion", "acme/VersionOne", "version of it", "subversion")) assertEquals(emptyList(), kept(text), text)
        assertEquals(listOf(PathIgnore.Protection.NAMED_IN_CLASSES), kept("MY_VERSION"), "as written, wherever it stands")
    }

    @Test
    fun `an absent module's file a class names in another letter case stays, where case is ignored`() {
        File(root, "settings.gradle.kts").writeText("include(\"app\", \"lib\", \"lib:nested\")\n")
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        val modules = mapOf("app" to ":app", "lib" to ":lib", "lib/nested" to ":lib:nested")
        fun dropped(literal: String, path: String, letterCase: LetterCase): Int {
            val facts = ClasspathFacts(
                rootDir = root, moduleDirs = modules, buildDirs = modules.entries.associate { (dir, module) -> module to File(root, "$dir/build").absolutePath },
                declared = project.provider { setOf(":lib") }, compileTime = project.files(), ownPath = ":app", testOutputs = project.files(),
                classpath = project.files(classHolding(literal)), handed = project.provider { emptySet<File>() }, closure = project.provider { emptySet<String>() },
            )
            return scopedChange(listOf(path), facts, letterCase = letterCase).dropped
        }
        val source = "lib/nested/src/main/java/acme/rates.java"
        for ((literal, path) in listOf(
            "NEWS.txt" to "lib/nested/src/test/fixtures/news.txt", "Lib/nested/SRC" to "lib/nested/src/test/fixtures/news.txt", "acme/Rates.java" to source,
        )) {
            assertEquals(1, dropped(literal, path, LetterCase.TOLD_APART), literal)
            assertEquals(0, dropped(literal, path, LetterCase.IGNORED), literal)
        }
        // A class of a package named as the module is no path to the module's build directory.
        assertEquals(1, dropped("acme/nested/Building", source, LetterCase.IGNORED))
    }

    @Test
    fun `the change says which file system it was judged on`() {
        map()
        fun handed(letterCase: LetterCase?) = view(classHolding("x")).let {
            if (letterCase == null) scopedChange(listOf("docs/news.md"), it) else scopedChange(listOf("docs/news.md"), it, letterCase = letterCase)
        }.letterCase
        assertEquals(LetterCase.IGNORED, handed(LetterCase.IGNORED))
        assertEquals(LetterCase.TOLD_APART, handed(LetterCase.TOLD_APART))
        assertEquals(LetterCase.of(root), handed(null))
    }
}
