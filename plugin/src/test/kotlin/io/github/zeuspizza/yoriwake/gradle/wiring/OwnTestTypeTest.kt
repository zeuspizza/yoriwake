package io.github.zeuspizza.yoriwake.gradle.wiring

import org.gradle.api.tasks.Input
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.gradle.api.tasks.testing.Test as TestTask

class OwnTestTypeTest {

    abstract class Overriding : TestTask() {
        override fun executeTests() = super.executeTests()
    }

    abstract class Below : Overriding()

    abstract class OtherParameters : TestTask() {
        open fun executeTests(changes: org.gradle.work.InputChanges) = check(changes.isIncremental)
    }

    abstract class Several : TestTask() {
        override fun createTestExecuter() = super.createTestExecuter()
        override fun executeTests() = super.executeTests()
    }

    abstract class Adding : TestTask() {
        open fun mode() = "a"
    }

    abstract class OverridingItsParent : Adding() {
        override fun mode() = "b"
    }

    abstract class OnlyAdding : TestTask() {
        @get:Input
        var label = "a"

        @get:Input
        abstract val mode: org.gradle.api.provider.Property<String>

        fun describe() = label
    }

    private fun <T : TestTask> actionOf(root: File, type: Class<T>): String? {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply("java")
        return OwnTestType.action(project.tasks.register("own", type).get())
    }

    @Test
    fun `a type that overrides a method of Test's, itself or through the one it extends, has code of its own`(@TempDir root: File) {
        assertEquals("Execute executeTests of the task type ${Overriding::class.java.name}, which overrides executeTests", actionOf(root, Overriding::class.java))
        assertEquals("Execute executeTests of the task type ${Below::class.java.name}, which overrides executeTests", actionOf(root, Below::class.java))
        assertEquals("Execute executeTests of the task type ${OtherParameters::class.java.name}, which overrides executeTests", actionOf(root, OtherParameters::class.java))
        assertEquals("Execute executeTests of the task type ${Several::class.java.name}, which overrides executeTests", actionOf(root, Several::class.java))
    }

    @Test
    fun `a type that overrides nothing of Test's, whatever else it declares, is judged as a plain one`(@TempDir root: File) {
        assertNull(actionOf(root, OnlyAdding::class.java))
        assertNull(actionOf(root, OverridingItsParent::class.java))
        assertNull(actionOf(root, TestTask::class.java))
    }
}
