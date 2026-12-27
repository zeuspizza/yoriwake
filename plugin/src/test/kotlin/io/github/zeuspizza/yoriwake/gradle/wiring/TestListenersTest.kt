package io.github.zeuspizza.yoriwake.gradle.wiring

import groovy.lang.Closure
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestOutputListener
import org.gradle.api.tasks.testing.TestResult
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.gradle.api.tasks.testing.Test as TestTask

/** Which of a test task's listeners are the build's or a plugin's own, as the running Gradle keeps them. */
class TestListenersTest {

    private fun closure() = object : Closure<Any?>(this) {
        @Suppress("unused")
        fun doCall(given: Any?) = given
    }

    private fun listenersOf(root: File, configure: TestTask.() -> Unit): String? {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply("java")
        return TestListeners.of(project.tasks.register("own", TestTask::class.java, configure).get())
    }

    /** Of no package of yoriwake's, as this class's own would be. */
    private fun proxied(type: Class<*>): Any = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(type)) { _, _, _ -> null }

    @Test
    fun `every way to add one counts, named as the build writes it`(@TempDir root: File) {
        assertEquals("listener beforeSuite {}", listenersOf(root) { beforeSuite(closure()) })
        assertEquals(
            "listeners addTestListener {}, addTestOutputListener {}, afterSuite {}, afterTest {}, beforeTest {}, onOutput {}",
            listenersOf(root) {
                onOutput(closure()); beforeTest(closure()); afterTest(closure()); afterSuite(closure()); afterSuite(closure())
                addTestListener(proxied(TestListener::class.java) as TestListener)
                addTestOutputListener(proxied(TestOutputListener::class.java) as TestOutputListener)
            },
        )
    }

    @Test
    fun `none, and yoriwake's own, count as none`(@TempDir root: File) {
        val own = object : TestListener {
            override fun beforeSuite(suite: TestDescriptor) = Unit
            override fun afterSuite(suite: TestDescriptor, result: TestResult) = Unit
            override fun beforeTest(testDescriptor: TestDescriptor) = Unit
            override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) = Unit
        }
        assertNull(listenersOf(root) {})
        assertNull(listenersOf(root) { addTestListener(own) })
    }
}
