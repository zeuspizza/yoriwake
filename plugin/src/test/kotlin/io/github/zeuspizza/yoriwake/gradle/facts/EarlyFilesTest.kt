package io.github.zeuspizza.yoriwake.gradle.facts

import org.gradle.api.file.FileCollection
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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
