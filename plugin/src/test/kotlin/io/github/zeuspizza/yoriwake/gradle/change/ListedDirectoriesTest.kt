package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.gradle.bytecode.DigestScan
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.facts.SourceSetLayout
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which listings of the capture answer otherwise, for a class or a class source that came, went or moved. */
class ListedDirectoriesTest {

    @TempDir
    lateinit var temp: File

    private val root get() = File(temp, "root").apply { mkdirs() }
    private val map get() = File(temp, "map").apply { mkdirs() }
    private var build = "build"
    private val main get() = File(root, "$build/classes/java/main")
    private var testOutput: String? = null

    /** lib's directory as the build names it. */
    private var lib = "lib"
    private val test get() = File(root, testOutput ?: "$build/classes/java/test")
    private val libJar get() = File(root, "lib/build/libs/lib.jar")
    private val classpath = mutableSetOf<File>()
    private var outputs = emptyMap<String, String>()

    private val testClasses = listOf(".", "build", "build/classes/java/test", "build/classes/java/test/a")
    private val mainClasses = listOf("build/classes/java/main", "build/classes/java/main/a")
    private val testSources = listOf("src", "src/test/java", "src/test/java/a")

    private fun classBytes(internalName: String): ByteArray = ClassWriter(0).apply {
        visit(Opcodes.V11, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null)
        visitEnd()
    }.toByteArray()

    private fun compile(name: String, into: File) = name.replace('.', '/').let { path ->
        File(into, "$path.class").apply { parentFile.mkdirs() }.writeBytes(classBytes(path))
    }

    private fun source(path: String) = File(root, path).apply { parentFile.mkdirs() }.writeText("package a;\n")

    private fun jar(file: File, vararg entries: String) {
        file.parentFile.mkdirs()
        ZipOutputStream(file.outputStream()).use { zip -> entries.forEach { zip.putNextEntry(ZipEntry(it)); zip.write(classBytes(it.removeSuffix(".class"))); zip.closeEntry() } }
    }

    private val facts = object : ClasspathView {
        override val rootDir get() = root
        override val moduleDirs get() = mapOf("" to ":", lib to ":lib")
        override val buildDirs get() = mapOf(":" to File(root, build).path, ":lib" to File(root, "lib/build").path) + outputs
        override val dependencyHomes = emptyMap<String, File>()
        override val ownPath = ":"
        override fun classpathFiles() = setOf(test, main) + classpath
        override fun testOutputFiles() = setOf(test)
        override fun compileTimeFiles() = emptySet<File>()
        override fun declaredModules() = emptySet<String>()
        override fun jacocoVersion(): String? = null
        override fun jacocoSetting() = ""
        override fun testJvm(): Int? = null
        override fun agentCeiling(): String? = null
        override fun sourceSets() = mapOf(
            "lib" to listOf("main", "more").map { SourceSetLayout(it, listOf("lib/src/$it/java"), listOf(File(root, "lib/build/classes/java/$it"))) },
        )
    }

    private fun listings(directories: List<String>, archives: List<String> = emptyList()): MapReader.Listings? {
        val rows = directories.map { "j\t1\tdirectory\t$it" } + archives.map { "j\t1\tarchive\t$it" }
        File(map, AgentContract.LISTING_TOUCH_FILE).writeText((listOf("j\t0\trecorded\t") + rows).joinToString("") { "$it\n" })
        return MapReader.listingsOf(map)
    }

    /**
     * The answer for sources by path and the classes each names: a source is there now when [source] wrote it,
     * and was when the map was recorded when [before] has it.
     */
    private fun changed(
        listed: MapReader.Listings?,
        vararg paths: Pair<String, String>,
        held: Set<String> = emptySet(),
        before: Set<String> = emptySet(),
        offClasspath: List<String> = emptyList(),
        wasThere: (String) -> Boolean? = before::contains,
    ): Set<String> {
        listOf(main, test).forEach(File::mkdirs)
        val change = ChangeDetection.Change(
            paths.mapTo(mutableSetOf()) { it.second }, emptyList(), prefixesByPath = paths.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() },
        )
        val artifacts = TaskArtifacts(facts.classpathFiles(), facts.buildDirs.values, facts.testOutputFiles())
        val now = (artifacts.classDigests() as DigestScan.Found).digests.keys
        // The edited classes with the new and the gone ones, as the comparison answers.
        val compared = DigestWidening(added = now + held, gone = held - now)
        return ListedDirectories.changed(ListedDirectories.Changes(change, offClasspath, compared, held, wasThere), facts, artifacts, listed)
    }

    /** Of [changed], the listings, without the `/` that ends each. */
    private fun Set<String>.listed(): Set<String> = filterNot { it.startsWith("/") }.mapTo(mutableSetOf()) { it.removeSuffix("/") }

    private val everywhere = testClasses + mainClasses + testSources + listOf("src/test/resources/a", "docs")

    @Test
    fun `a new test class changes the listings of its sources and of its package in every output, and its two files`() {
        source("src/test/java/a/NewTest.java")
        compile("a.NewTest", test)

        val found = changed(listings(everywhere), "src/test/java/a/NewTest.java" to "a.NewTest")

        assertEquals((testClasses + mainClasses + testSources).toSet(), found.listed())
        assertEquals(setOf("/NewTest.class", "/NewTest.java"), found.filterTo(mutableSetOf()) { it.startsWith("/") })
    }

    @Test
    fun `a new test class changes the listings of a test output that is in no build directory`() {
        testOutput = "out/test"
        compile("a.NewTest", test)

        assertEquals(setOf(".", "out", "out/test/a"), changed(listings(listOf("out", "out/test/a", "out/other/a"))).listed())
    }

    @Test
    fun `an edit changes no listing`() {
        source("src/test/java/a/HeldTest.java")
        source("src/main/java/a/Held.java")
        val held = setOf("a.HeldTest", "a.HeldTest\$Nested").onEach { compile(it, test) } + "a.Held".also { compile(it, main) }
        val paths = arrayOf("src/test/java/a/HeldTest.java" to "a.HeldTest", "src/main/java/a/Held.java" to "a.Held")

        assertEquals(emptySet(), changed(listings(everywhere), *paths, held = held, before = paths.mapTo(mutableSetOf()) { it.first }))
    }

    @Test
    fun `an anonymous class, a lambda or a closure that came or went changes no listing`() {
        source("src/test/java/a/HeldTest.java")
        listOf("a.HeldTest", "a.HeldTest\$1", "a.HeldTest\$foo\$1", "a.HeldTest\$\$inlined\$map\$1", "a.HeldTest\$_run_closure2", "a.HeldTest\$_run_lambda1", "a.HeldTest\$WhenMappings", "a.HeldTest\$EntriesMappings")
            .forEach { compile(it, test) }
        val path = "src/test/java/a/HeldTest.java"

        assertEquals(emptySet(), changed(listings(everywhere), path to "a.HeldTest", held = setOf("a.HeldTest", "a.HeldTest\$2"), before = setOf(path)))
    }

    @Test
    fun `a named class nested in a test class that came or went changes the class listings alone, and one in a main class none`() {
        val paths = arrayOf("src/test/java/a/HeldTest.java" to "a.HeldTest", "src/main/java/a/Held.java" to "a.Held")
        paths.forEach { source(it.first) }
        val before = paths.mapTo(mutableSetOf()) { it.first }
        compile("a.HeldTest", test)
        compile("a.Held", main)
        val held = setOf("a.HeldTest", "a.Held")

        val gone = changed(listings(everywhere), *paths, held = held + "a.HeldTest\$Gone", before = before)
        assertEquals((testClasses + mainClasses).toSet(), gone.listed())
        assertContains(gone, "/HeldTest\$Gone.class")

        assertEquals(emptySet(), changed(listings(everywhere), *paths, held = held + "a.Held\$Gone", before = before))
        compile("a.Held\$New", main)
        assertEquals(emptySet(), changed(listings(everywhere), *paths, held = held, before = before))

        compile("a.HeldTest\$1Local", test)
        assertEquals((testClasses + mainClasses).toSet(), changed(listings(everywhere), *paths, held = held, before = before).listed())
    }

    @Test
    fun `a class moved to another output changes the listings of the one it left`() {
        source("src/test/java/a/Moved.java")
        compile("a.Moved", test)

        val found = changed(
            listings(everywhere + "src/main/java/a"), "src/main/java/a/Moved.java" to "a.Moved", "src/test/java/a/Moved.java" to "a.Moved",
            held = setOf("a.Moved"), before = setOf("src/main/java/a/Moved.java"),
        ).listed()

        assertTrue(found.containsAll(mainClasses + testSources + "src/main/java/a"), found.toString())
    }

    @Test
    fun `a held class in a new file of its own changes the listings of the sources`() {
        listOf("src/test/java/a/PairTest.java", "src/test/java/a/Second.java").forEach(::source)
        val held = setOf("a.PairTest", "a.Second").onEach { compile(it, test) }
        val paths = arrayOf("src/test/java/a/PairTest.java" to "a.PairTest", "src/test/java/a/Second.java" to "a.Second")

        assertEquals((testClasses + mainClasses + testSources).toSet(), changed(listings(everywhere), *paths, held = held, before = setOf(paths[0].first)).listed())
        assertEquals(emptySet(), changed(listings(everywhere), *paths, held = held, before = paths.mapTo(mutableSetOf()) { it.first }))
        // Where nobody can say what was there, every changed source may have come.
        assertTrue(changed(listings(everywhere), *paths, held = held, wasThere = { null }).listed().containsAll(testSources))
    }

    @Test
    fun `a class that went changes the listings of its package, of its sources, and the names of its two files`() {
        val path = "src/test/java/a/GoneTest.java"

        val found = changed(listings(everywhere), path to "a.GoneTest", held = setOf("a.GoneTest"), before = setOf(path))

        assertEquals((testClasses + mainClasses + testSources).toSet(), found.listed())
        assertTrue(found.containsAll(setOf("/GoneTest.class", "/GoneTest.java")), found.toString())
        assertEquals(emptySet(), changed(listings(everywhere), path to "a.GoneTest"), "one that had gone before the map was recorded")
    }

    @Test
    fun `a class changes the listings of its package in a module that is a jar here, and in a copy`() {
        jar(libJar, "a/Kept.class")
        classpath += libJar
        File(root, "build/copied/a").mkdirs()
        val copies = listOf("lib/build/classes", "lib/build/classes/java/main/a", "build/copied", "build/copied/a", "build/gone/a")
        val never = listOf("build/tmp/test/junit1/a", "lib/src/main/resources/a", "build/classes/java/main/b")
        // Whether these are copies too, only one that lost a class leaves to doubt.
        val doubtful = listOf("build/other", "build/copied/b")
        val all = listings(copies + never + doubtful)

        val gone = changed(all, "lib/src/main/java/a/Gone.java" to "a.Gone", held = setOf("a.Gone", "a.Kept"), before = setOf("lib/src/main/java/a/Gone.java"))
        assertEquals((copies + doubtful).toSet() + ".", gone.listed())
        compile("a.NewTest", test)
        assertEquals(copies.toSet() + ".", changed(all, held = setOf("a.Kept")).listed())
    }

    @Test
    fun `a class directory below the build's temporary files is no temporary directory`() {
        testOutput = "build/tmp/kotlin-classes/test"

        val found = changed(listings(listOf("build/tmp/kotlin-classes/test/a", "build/tmp/test/junit1/a")), held = setOf("a.Gone"))

        assertEquals(setOf(".", "build/tmp/kotlin-classes/test/a"), found.listed())
    }

    @Test
    fun `a walk that shows a class of a new package had listed a directory leading to it`() {
        compile("a.b.c.NewTest", test)

        assertEquals(
            setOf(".", "build/copied/a", "build/copied/a/b"),
            changed(listings(listOf("build/copied/a", "build/copied/a/b", "build/copied/b", "build/copied/aa"))).listed(),
        )
    }

    @Test
    fun `a class of the default package changes the listings of directories with class files`() {
        compile("NewTest", test)
        compile("Other", File(root, "build/copied"))
        File(root, "build/empty").mkdirs()

        assertEquals(setOf(".", "build/classes/java/test", "build/copied"), changed(listings(listOf("build/classes/java/test", "build/copied", "build/empty"))).listed())
    }

    @Test
    fun `a class changes the archives that hold its package, or may have`() {
        compile("a.NewTest", test)
        jar(File(root, "build/tests.jar"), "a/NewTest.class")
        jar(File(root, "build/boot.jar"), "BOOT-INF/classes/a/Held.class")
        jar(File(root, "build/fat.jar"), "BOOT-INF/lib/lib.jar")
        jar(File(root, "build/other.jar"), "b/Other.class")
        val archives = listOf("build/tests.jar", "build/boot.jar", "build/fat.jar", "build/other.jar", "build/gone.jar", "tools/a.jar")

        assertEquals(
            setOf("./", "build/tests.jar!/", "build/boot.jar!/", "build/fat.jar!/", "build/gone.jar!/", "/NewTest.class"),
            changed(listings(emptyList(), archives)),
        )
        // No archive says any more whether it held the one that left.
        assertContains(changed(listings(emptyList(), archives), held = setOf("a.NewTest", "a.Gone")), "build/other.jar!/")
    }

    @Test
    fun `a source off the class path changes the listings of its own module, and none of the class path`() {
        jar(libJar, "a/Kept.class")
        classpath += libJar
        source("lib/src/more/java/a/New.java")
        val its = listOf(".", "lib/src/more/java", "lib/build/classes/java/more", "lib/build/classes/java/more/a")

        val found = changed(listings(its + testClasses.drop(1) + mainClasses, listOf("lib/build/libs/lib.jar", "lib/build/more.jar")), held = setOf("a.Kept"), offClasspath = listOf("lib/src/more/java/a/New.java"))

        assertEquals(its.toSet() + "lib/build/more.jar!", found.listed())
        assertEquals(setOf("/New.class", "/New.java"), found.filterTo(mutableSetOf()) { it.startsWith("/") })
        assertEquals(emptySet(), changed(listings(its), held = setOf("a.Kept"), offClasspath = listOf("lib/src/more/java/a/New.java"), before = setOf("lib/src/more/java/a/New.java")))
    }

    @Test
    fun `a name no class carries changes nothing while its file stays`() {
        source("src/test/java/a/Rates.kt")

        assertEquals(emptySet(), changed(listings(everywhere), "src/test/java/a/Rates.kt" to "a.Rates", before = setOf("src/test/java/a/Rates.kt")))
    }

    @Test
    fun `classes that were not compared may have changed any listing`() {
        val nothing = ListedDirectories.Changes(ChangeDetection.Change(emptySet(), emptyList()), emptyList(), null, emptySet()) { true }

        assertEquals(setOf("*/"), ListedDirectories.changed(nothing, facts, TaskArtifacts(facts.classpathFiles(), facts.buildDirs.values), listings(everywhere)))
    }

    @Test
    fun `a source off the class path changes the listings of a module the build spells in another letter case`() {
        jar(libJar, "a/Kept.class")
        classpath += libJar
        source("lib/src/more/java/a/New.java")
        assumeTrue(LetterCase.of(root).ignored(), "the file system tells letter cases apart")
        lib = "Lib"
        val output = "lib/build/classes/java/more/a"

        assertContains(changed(listings(listOf(output)), held = setOf("a.Kept"), offClasspath = listOf("lib/src/more/java/a/New.java")).listed(), output)
    }

    @Test
    fun `a map without listings still learns that something came`() {
        compile("a.NewTest", test)

        assertEquals(setOf("./", "/NewTest.class"), changed(null))
    }

    @Test
    fun `a listing counts in another letter case`() {
        compile("a.NewTest", test)

        assertEquals(setOf(".", "Build/Classes/java/test/A"), changed(listings(listOf("Build/Classes/java/test/A"))).listed())
    }

    @Test
    fun `an output reached through a link counts under both names, and one outside the root as any`() {
        File(root, "real").mkdirs()
        assumeTrue(runCatching { Files.createSymbolicLink(File(root, "linked").toPath(), File(root, "real").toPath()) }.isSuccess, "links can be made here")
        build = "linked"
        compile("a.NewTest", test)
        val both = listOf("linked/classes/java/test/a", "real/classes/java/test/a", "real")
        assertEquals(both.toSet() + ".", changed(listings(both)).listed())

        File(temp, "outside").mkdirs()
        Files.createSymbolicLink(File(root, "away").toPath(), File(temp, "outside").toPath())
        build = "away"
        compile("a.NewTest", test)
        assertContains(changed(listings(emptyList())), "*/")
        assertFalse("*/" in changed(listings(emptyList()), offClasspath = listOf("lib/src/more/java/a/New.java"), held = setOf("a.NewTest"), before = setOf("lib/src/more/java/a/New.java")))
    }

    @Test
    fun `a source reached through a link out of the root changes any listing`() {
        File(temp, "outside").mkdirs()
        assumeTrue(runCatching { Files.createSymbolicLink(File(root, "src").toPath(), File(temp, "outside").toPath()) }.isSuccess, "links can be made here")

        assertContains(changed(listings(emptyList()), "src/test/java/a/Gone.java" to "a.Gone", before = setOf("src/test/java/a/Gone.java")), "*/")
    }

    @Test
    fun `a new test class asks nothing of another module's output outside the root`() {
        File(temp, "outside").mkdirs()
        assumeTrue(runCatching { Files.createSymbolicLink(File(root, "away").toPath(), File(temp, "outside").toPath()) }.isSuccess, "links can be made here")
        val away = File(root, "away/classes").apply { mkdirs() }
        outputs = mapOf(":away" to File(root, "away").path)
        classpath += away
        compile("a.NewTest", test)

        assertFalse("*/" in changed(listings(emptyList())))
        assertContains(changed(listings(emptyList()), held = setOf("a.Gone")), "*/")
    }

    @Test
    fun `a path that cannot be asked after changes any listing`() {
        assertEquals(setOf("*/"), changed(listings(everywhere), "src/test/java/a/HeldTest.java" to "a.HeldTest", wasThere = { error("no answer") }))
    }

    @Test
    fun `the run says which listing or name runs the tests, or that none is recorded`() {
        val changed = setOf("./", "src/", "tests.jar!/", "/New.class")
        fun reason(vararg rows: String, directories: Set<String> = changed): String? {
            File(map, AgentContract.LISTING_TOUCH_FILE).writeText((listOf("j\t0\trecorded\t") + rows).joinToString("") { "$it\n" })
            return ListedDirectories.reason(map, directories)
        }

        assertContains(ListedDirectories.reason(map, changed).orEmpty(), "does not record what the test JVMs listed, so every test runs")
        assertNull(ListedDirectories.reason(map, emptySet()))
        assertNull(reason("j\t1\tdirectory\tother", "j\t1\tarchive\tother.jar", "j\t1\tname\ta/Other.class"))
        assertContains(reason("j\t1\tdirectory\tsrc").orEmpty(), "a test JVM listed src,")
        assertContains(reason("j\t1\tarchive\ttests.jar").orEmpty(), "a test JVM listed tests.jar,")
        assertContains(reason("j\t1\tdirectory\t*").orEmpty(), "a directory that could not be told")
        assertContains(reason("j\t1\tarchive\t*").orEmpty(), "an archive that could not be told")
        assertContains(reason("j\t1\tname\ta/new.class").orEmpty(), "asked for a/new.class")
        assertContains(reason(directories = setOf("*/")).orEmpty(), "outside the root project")
    }
}
