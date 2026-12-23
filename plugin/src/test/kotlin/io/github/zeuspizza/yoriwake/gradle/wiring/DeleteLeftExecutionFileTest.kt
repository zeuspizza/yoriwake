package io.github.zeuspizza.yoriwake.gradle.wiring

import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What becomes of an earlier run's execution file as the tests of a run nothing instruments begin. */
class DeleteLeftExecutionFileTest {

    @TempDir
    lateinit var dir: File

    private val test by lazy {
        val project = ProjectBuilder.builder().build()
        project.pluginManager.apply("java")
        project.pluginManager.apply("jacoco")
        project.tasks.named("test", TestTask::class.java).get()
    }
    private val jacoco by lazy { test.extensions.getByType(JacocoTaskExtension::class.java) }

    private fun left() = File(dir, "elsewhere/shared.exec").apply {
        parentFile.mkdirs()
        writeText("an earlier run's")
        jacoco.setDestinationFile(this)
    }

    private fun begin(suite: TestDescriptor = Suite(null)) = DeleteLeftExecutionFile(test, jacoco).beforeSuite(suite)

    @Test
    fun `the execution file goes as the tests begin, and only then`() {
        val file = left()

        begin(Suite(Suite(null)))
        assertTrue(file.isFile)

        begin()
        assertFalse(file.exists())
    }

    @Test
    fun `an agent that writes no file keeps the execution file`() {
        val file = left()
        jacoco.output = JacocoTaskExtension.Output.TCP_SERVER

        begin()

        assertTrue(file.isFile)
    }

    @Test
    fun `no execution file, or one that cannot be deleted, does not fail the run`() {
        jacoco.setDestinationFile(File(dir, "none.exec"))
        begin()

        val file = left()
        try {
            // Windows, and a user no permission holds back, delete it all the same.
            assumeFalse(!file.parentFile.setWritable(false) || File(file.parentFile, "probe").let { runCatching { it.createNewFile() }.getOrDefault(false) })
            begin()
            assertTrue(file.isFile)
        } finally {
            file.parentFile.setWritable(true)
        }
    }

    private class Suite(private val parent: TestDescriptor?) : TestDescriptor {
        override fun getName() = "suite"
        override fun getDisplayName() = "suite"
        override fun getClassName(): String? = null
        override fun isComposite() = true
        override fun getParent() = parent
    }
}
