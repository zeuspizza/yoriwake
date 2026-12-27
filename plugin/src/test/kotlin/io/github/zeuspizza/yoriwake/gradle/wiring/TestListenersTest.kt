package io.github.zeuspizza.yoriwake.gradle.wiring

import groovy.lang.Closure
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestOutputListener
import org.gradle.api.tasks.testing.TestResult
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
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

    /** A listener whose class has the name [type], as one of a plugin's own jar. */
    private fun listenerNamed(type: String): TestListener {
        val bytes = ClassWriter(0).apply {
            val internal = type.replace('.', '/')
            visit(Opcodes.V11, Opcodes.ACC_PUBLIC, internal, null, "java/lang/Object", arrayOf("org/gradle/api/tasks/testing/TestListener"))
            visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).run {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(Opcodes.RETURN)
                visitMaxs(1, 1)
                visitEnd()
            }
            visitEnd()
        }.toByteArray()
        val loader = object : ClassLoader(TestListener::class.java.classLoader) {
            fun define() = defineClass(type, bytes, 0, bytes.size)
        }
        return loader.define().getDeclaredConstructor().newInstance() as TestListener
    }

    @Test
    fun `a plugin's listener counts whatever its package, but for the two whose code was read`(@TempDir root: File) {
        assertEquals("listener addTestListener(org.gradle.acme.Marker)", listenersOf(root) { addTestListener(listenerNamed("org.gradle.acme.Marker")) })
        assertNull(
            listenersOf(root) {
                addTestListener(listenerNamed("com.android.build.gradle.tasks.AndroidAnalyticsTestListener"))
                addTestListener(listenerNamed("org.jetbrains.kotlin.gradle.testing.internal.KotlinTestReport\$FailedTestListener"))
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
