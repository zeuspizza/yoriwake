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
    fun `an archive's tree is the archive, which a task may not have made yet`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()

        assertEquals(setOf(File(project.projectDir, "missing.zip")), assertNotNull(earlyFiles(project.zipTree("missing.zip"))).files)
    }

    @Test
    fun `a collection that is not Gradle's own as this release knows it is unknown, and never listed`() {
        val foreign = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(FileCollection::class.java)) { _, method, _ ->
            error("asked for its ${method.name}")
        } as FileCollection

        assertNull(earlyFiles(foreign))
    }
}
