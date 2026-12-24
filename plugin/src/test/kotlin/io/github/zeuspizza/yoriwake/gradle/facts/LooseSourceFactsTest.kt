package io.github.zeuspizza.yoriwake.gradle.facts

import org.gradle.api.tasks.SourceSetContainer
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Which directories of a build `looseSourcesUnread` takes for source directories, and where it cannot tell. */
class LooseSourceFactsTest {

    class Directories(private val dirs: Set<File>) { @Suppress("unused") fun getSrcDirs() = dirs }
    class SourceSet(private val dirs: Set<File>) { @Suppress("unused") fun getJava() = Directories(dirs) }
    class Android(private vararg val dirs: File) { @Suppress("unused") fun getSourceSets() = listOf(SourceSet(dirs.toSet())) }

    private fun root(dir: File) = ProjectBuilder.builder().withProjectDir(dir).build().also { File(dir, "settings.gradle").writeText("") }

    private fun child(root: org.gradle.api.Project, name: String): org.gradle.api.Project =
        ProjectBuilder.builder().withName(name).withParent(root).withProjectDir(File(root.projectDir, name).apply { mkdirs() }).build()

    @Test
    fun `a directory any source set of any project names holds no loose source`(@TempDir dir: File) {
        val root = root(dir)
        val app: org.gradle.api.Project = child(root, "app")
        app.pluginManager.apply("java")
        app.extensions.getByType(SourceSetContainer::class.java).getByName("test").java.srcDir(File(dir, "shared/tests"))

        val sources = assertNotNull(looseSources(root, emptyList(), null))

        assertEquals(
            mapOf("shared/tests/A.java" to false, "shared/other/A.java" to true, ".jbang/A.java" to true, "app/scripts/A.java" to true),
            listOf("shared/tests/A.java", "shared/other/A.java", ".jbang/A.java", "app/scripts/A.java").associateWith { sources.mayMatch(dir, it) },
        )
    }

    @Test
    fun `an Android project's files are not loose, nor what it compiles from elsewhere`(@TempDir dir: File) {
        val root = root(dir)
        child(root, "phone").extensions.add("android", Android(File(dir, "common/java")))

        val sources = assertNotNull(looseSources(root, emptyList(), null))

        assertEquals(
            mapOf("phone/scripts/A.java" to false, "common/java/A.java" to false, "scripts/A.java" to true),
            listOf("phone/scripts/A.java", "common/java/A.java", "scripts/A.java").associateWith { sources.mayMatch(dir, it) },
        )
    }

    @Test
    fun `no file is loose where a project's source directories cannot be told`(@TempDir dir: File) {
        val root = root(dir)
        child(root, "phone").extensions.add("android", Any())

        assertNull(looseSources(root, emptyList(), null))
    }
}
