package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.change.KeptSources
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CountsSourcesOnStartTest {

    @TempDir
    lateinit var root: File

    private class Named(private val name: String, private val parent: TestDescriptor?, private val inClass: String? = null) : TestDescriptor {
        override fun getName() = name
        override fun getDisplayName() = name
        override fun getClassName() = inClass
        override fun isComposite() = true
        override fun getParent() = parent
    }

    /** Whether a second edit of a source the run left out moves the task's input after a run in which [happened]. */
    private fun counted(counts: Boolean = true, happened: TestListener.(TestDescriptor) -> Unit): Boolean {
        val path = "beta/src/main/java/Max.java"
        val map = File(root, "map")
        fun edit(text: String) = File(root, path).apply { parentFile.mkdirs() }.writeText(text)
        fun input() = KeptSources.input(map, root, listOf(path), listOf(path))
        KeptSources.forget(map)
        edit("one")
        val first = input()
        val run = Named("Gradle Test Run :test", null)
        val worker = Named("Gradle Test Executor 1", run)
        CountsSourcesOnStart(map, counts).run {
            KeptSources.write(map, root, listOf(path), listOf(path), counted = emptySet(), first)
            assertFalse(File(map, KeptSources.FILE).exists(), "the run has not started")
            beforeSuite(run)
            beforeSuite(worker)
            happened(worker)
            // As a second go of the same task.
            beforeSuite(run)
        }
        assertEquals(first, input(), "the same edit again")
        edit("two")
        return input() != first
    }

    @Test
    fun `a run counts each source once a class or a test of it starts, and none where nothing does`() {
        assertFalse(counted {}, "a test JVM alone")
        assertTrue(counted { beforeSuite(Named("A", it, "A")) }, "a class")
        assertTrue(counted { beforeTest(Named("a()", it, "A")) }, "a test")
        assertFalse(counted(counts = false) { beforeTest(Named("a()", it, "A")) }, "without the setting")
    }
}
