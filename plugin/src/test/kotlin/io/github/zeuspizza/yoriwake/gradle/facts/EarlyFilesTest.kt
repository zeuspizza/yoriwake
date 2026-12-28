package io.github.zeuspizza.yoriwake.gradle.facts

import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.util.PatternSet
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EarlyFilesTest {

    private fun file(dir: File, name: String) = File(dir, name).apply { parentFile.mkdirs(); writeText(name) }

    @Test
    fun `a collection with no artifact lists as Gradle lists it, filtered and subtracted ones too`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val (one, two) = file(dir, "one.jar") to file(dir, "two.txt")
        file(dir, "tree/deep/three.txt")
        val all = project.files(one, two) + project.fileTree("tree")

        for (collection in listOf<FileCollection>(all, all.asFileTree, all.asFileTree.matching { it.include("**/*.txt") }, all.filter { it.extension == "txt" }, all - project.files(one), project.files())) {
            val early = assertNotNull(earlyFiles(collection))
            assertEquals(collection.files, early.files)
            assertEquals(emptySet(), early.projects)
        }
    }

    @Test
    fun `a tree in a module counts for it whatever is there, one above modules for those that have a file`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        listOf("a/one.txt", "a/b/two.txt", "c/three.md").forEach { file(dir, it) }
        val modules = listOf("a", "a/b", "c", "gone", "gone/in").associateWith { it }
        val directories = ModuleDirectories(modules.keys.map(project::file).toSet())
        fun held(collection: FileCollection) = modulesHolding(assertNotNull(earlyFiles(collection, directories)).files, project.projectDir, modules)

        assertEquals(setOf("c"), held(project.fileTree("c/missing")))
        assertEquals(setOf("gone"), held(project.fileTree("gone")))
        assertEquals(setOf("c"), held(project.files("c/none.txt").asFileTree.filter { false }))
        assertEquals(setOf("c"), held(project.files("c/none.txt").filter { false }.asFileTree))
        assertEquals(setOf("c"), held((project.fileTree("c/missing") - project.files("c/none.txt")).asFileTree))
        assertEquals(setOf("gone"), held(project.files("gone").asFileTree.filter { false }))
        assertEquals(setOf("a", "a/b"), held(project.fileTree("a")))
        assertEquals(setOf("a", "a/b"), held(project.fileTree(".") { it.include("**/*.txt") }))
        assertEquals(modules.keys, held(project.fileTree(".") { it.include("**/*.txt"); it.exclude { each -> each.size == 0L } }))
    }

    @Test
    fun `a copy of files in the root alone counts for no module, one that may name a file of a module for each`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        listOf("LICENSE", "a/one.txt", "a/LICENSE", "b/docs/two.md").forEach { file(dir, it) }
        val modules = listOf("a", "b", "gone").associateWith { it }
        fun build() = ModuleDirectories(modules.keys.map(project::file).toSet())
        fun ModuleDirectories.held(collection: FileCollection) = modulesHolding(assertNotNull(earlyFiles(collection, this)).files, project.projectDir, modules)
        fun held(collection: FileCollection) = build().held(collection)
        fun copied(vararg names: String, from: Any = ".") = project.files(from).asFileTree.matching { it.include(*names) }

        assertEquals(emptySet(), held(copied("LICENSE")))
        assertEquals(emptySet(), held(copied("LICENSE").matching { it.include("a/*") }))
        assertEquals(emptySet(), held(project.files(".").asFileTree.matching { it.include("LICENSE"); it.exclude { each -> each.size == 0L } }))
        // What a task makes yet may be a link into a module.
        assertEquals(setOf("a", "b"), held(copied("LICENSE", "NOTICE")))
        assertEquals(setOf("a", "b"), held(copied("LICENSE", from = listOf(".", "b/docs"))))
        // Nor is it known which modules get a file of the name before the copy runs.
        listOf("LIC*", "LICENS?", "**/LICENSE", "a/", "a/LICENSE", "a\\LICENSE").forEach { assertEquals(setOf("a", "b"), held(copied(it)), it) }
        assertEquals(setOf("a", "b"), held(project.files(".").asFileTree.matching { it.exclude("a") }))
        assertEquals(modules.keys, held(project.files(".").asFileTree.matching { it.include("LICENSE"); it.include { each -> each.name == "one.txt" } }))
        // In a module already, whatever the names are.
        assertEquals(setOf("a"), held(copied("LICENSE", from = "a")))
        assertEquals(setOf("gone"), held(copied("LICENSE", from = "gone")))
        // Each file is a tree of its own here, so `LICENSE` may be one of a module.
        assertEquals(setOf("a", "b"), held(project.files(".").asFileTree.filter { true }.asFileTree.matching { it.include("LICENSE") }))

        val one = build()
        assertEquals(emptySet(), one.held(copied("LICENSE")))
        assertEquals(setOf("a", "b"), one.held(project.files(".").asFileTree))
    }

    @Test
    fun `a copy of every file counts for the modules below its root, though a file there has the pattern for its name`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        assumeTrue(runCatching { file(dir, "**") }.isSuccess, "no such name here")
        file(dir, "a/one.txt")
        val modules = listOf("a", "b").associateWith { it }
        val directories = ModuleDirectories(modules.keys.map(project::file).toSet())
        val copied = project.files(".").asFileTree.matching { it.include("**") }
        fun held() = modulesHolding(assertNotNull(earlyFiles(copied, directories)).files, project.projectDir, modules)

        assertEquals(setOf("a"), held())
        assertFalse(directories.moved())
        assertEquals(setOf("a"), held())
        file(dir, "b/two.txt")
        assertTrue(directories.moved())
        assertEquals(modules.keys, held())
    }

    @Test
    fun `a copy whose file the build takes away or makes a link after it was told is told again`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val license = file(dir, "LICENSE")
        file(dir, "a/LICENSE")
        val modules = listOf("a").associateWith { it }
        val directories = ModuleDirectories(setOf(project.file("a")))
        val copied = project.files(".").asFileTree.matching { it.include("LICENSE") }
        fun held() = modulesHolding(assertNotNull(earlyFiles(copied, directories)).files, project.projectDir, modules)
        assertEquals(emptySet(), held())
        file(dir, "beside.txt")
        assertFalse(directories.moved())
        assertEquals(emptySet(), held())

        assertTrue(license.delete())

        assertTrue(directories.moved())
        assertEquals(setOf("a"), held())
        assumeTrue(runCatching { Files.createSymbolicLink(license.toPath(), Path.of("a/LICENSE")) }.isSuccess, "no links here")
        assertEquals(setOf("a"), held())
    }

    @Test
    fun `a copy of a link in the root counts for the modules below it`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        listOf("a/one.txt", "b/LICENSE").forEach { file(dir, it) }
        assumeTrue(runCatching { Files.createSymbolicLink(dir.toPath().resolve("LICENSE"), Path.of("b/LICENSE")) }.isSuccess, "no links here")
        val modules = listOf("a", "b").associateWith { it }
        val copied = project.files(".").asFileTree.matching { it.include("LICENSE") }

        val early = assertNotNull(earlyFiles(copied, ModuleDirectories(modules.keys.map(project::file).toSet())))

        assertEquals(modules.keys, modulesHolding(early.files, project.projectDir, modules))
    }

    @Test
    fun `a copy whose names the build changes after it was told is told again`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        listOf("LICENSE", "a/one.txt").forEach { file(dir, it) }
        val modules = ModuleDirectories(setOf(project.file("a")))
        val copy = project.tasks.register("copied", Copy::class.java) { it.from("."); it.include("LICENSE") }.get()
        assertNotNull(earlyFiles(copy.inputs.files, modules))
        assertFalse(modules.moved())
        assertNotNull(earlyFiles(copy.inputs.files, modules))

        copy.include("a/**")

        assertTrue(modules.moved())
    }

    @Test
    fun `a tree in or above a module the build spells in another letter case counts for it`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        listOf("a/b/two.txt", "a/c/three.md").forEach { file(dir, it) }
        val modules = listOf("A/B", "A/C").associateWith { it }
        val directories = ModuleDirectories(modules.keys.map(project::file).toSet())
        fun held(collection: FileCollection) = modulesHolding(assertNotNull(earlyFiles(collection, directories)).files, project.projectDir, modules)

        assertEquals(setOf("A/B"), held(project.fileTree("a/b")))
        assertEquals(setOf("A/B"), held(project.fileTree(".") { it.include("**/*.txt") }))
        assertEquals(modules.keys, held(project.fileTree("a")))
    }

    @Test
    fun `a tree is read once for all of its names, and again for others, a condition and the next build`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val modules = listOf("a", "b", "c/in").associateWith { it }
        file(dir, "a/one.txt")
        var read = 0
        fun build() = ModuleDirectories(modules.keys.map(project::file).toSet()) { read++ }
        fun ModuleDirectories.held(collection: FileCollection) = modulesHolding(assertNotNull(earlyFiles(collection, this)).files, project.projectDir, modules)
        fun texts() = project.fileTree(".") { it.include("**/*.txt") }
        val first = build()
        val changing = texts()
        assertEquals(setOf("a"), first.held(changing))
        assertEquals(setOf("a"), first.held(texts()))
        assertEquals(1, read)

        // Two more modules have a file only now, which tells whether a tree is read again.
        listOf("b/two.txt", "c/in/two.txt").forEach { file(dir, it) }
        assertEquals(setOf("a"), first.held(texts()))
        assertEquals(1, read)
        listOf(
            project.fileTree("."),
            project.fileTree(".") { it.include("**/*.txt", "**/*.md") },
            project.fileTree(".") { it.include("**/*.txt"); it.exclude("**/*.md") },
            project.fileTree(".").matching(PatternSet().include("**/*.txt").apply { isCaseSensitive = false }),
            project.fileTree(".") { it.include("**/t*") },
            texts().matching { it.include("**/t*") },
            changing.apply { include("**/two.*") },
        ).forEach { assertEquals(setOf("b", "c/in"), first.held(it) - "a", "$it") }
        assertEquals(setOf("c/in"), first.held(project.fileTree("c") { it.include("**/*.txt") }))
        assertEquals(9, read)

        fun conditional() = texts().matching { it.exclude { each -> each.name == "one.txt" } }
        repeat(2) { first.held(conditional()) }
        assertEquals(11, read)

        assertEquals(modules.keys, build().held(texts()))
    }

    @Test
    fun `a tree told before is told again where it holds files of other modules, or its names have changed`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val modules = ModuleDirectories(listOf("a", "b").map(project::file).toSet())
        file(dir, "a/one.txt")
        val tree = project.fileTree(".") { it.include("**/*.txt") }
        fun ask() = assertNotNull(earlyFiles(tree, modules))
        ask()
        file(dir, "a/two.txt")
        assertFalse(modules.moved())
        ask()
        file(dir, "b/one.txt")
        assertTrue(modules.moved())
        ask()
        assertFalse(modules.moved())
        ask()
        // It finds the same, but what it stood for is asked for no more.
        tree.include("**/*.md")
        assertTrue(modules.moved())
        assertFalse(modules.moved())
    }

    @Test
    fun `an archive's tree is the archive, which a task may not have made yet`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()

        assertEquals(setOf(File(project.projectDir, "missing.zip")), assertNotNull(earlyFiles(project.zipTree("missing.zip"))).files)
    }

    @Test
    fun `which projects a transform rewrites is told without asking a provider for the machine's value`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val asked = mutableListOf<String>()
        val machine = project.providers.environmentVariable("PATH").map { asked += "machine"; file(dir, "machine") }
        // One Gradle cannot tell the source of, which it asks for itself.
        val unknown = project.provider { asked += "unknown"; file(dir, "unknown") }

        assertEquals(emptySet(), transformedProjects(project.files(machine, project.fileTree("tree"))))
        assertEquals(emptyList(), asked)
        assertEquals(emptySet(), transformedProjects(project.files(unknown)))
        assertEquals(setOf("unknown"), asked.toSet())
        assertEquals(setOf(File(dir, "machine")), assertNotNull(earlyFiles(project.files(machine))).files)
    }

    @Test
    fun `a collection that is not Gradle's own as this release knows it is unknown, and never listed`() {
        val foreign = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(FileCollection::class.java)) { _, method, _ ->
            error("asked for its ${method.name}")
        } as FileCollection

        assertNull(earlyFiles(foreign))
    }
}
