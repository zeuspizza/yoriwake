package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.change.BuildsAtOnce
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RunningTasksTest {

    @Test
    fun `a build that ends without its decode no longer counts as running`(@TempDir dir: File) {
        val running = RunningTasks.of(ProjectBuilder.builder().withProjectDir(File(dir, "project").apply { mkdirs() }).build()).get()
        val maps = listOf("one", "two").map { File(dir, it) }
        maps.forEach(running::begin)
        assertTrue(maps.all(BuildsAtOnce::began))

        running.close()

        assertEquals(emptyList(), maps.flatMap { it.list().orEmpty().toList() })
    }
}
