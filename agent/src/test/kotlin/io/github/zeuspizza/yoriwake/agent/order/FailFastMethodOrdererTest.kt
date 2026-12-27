package io.github.zeuspizza.yoriwake.agent.order

import org.junit.jupiter.api.ClassOrdererContext
import org.junit.jupiter.api.MethodDescriptor
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.MethodOrdererContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ExecutionMode
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.URLClassLoader
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What JUnit Jupiter reads from the orderers besides the order, which the functional tests check. */
class FailFastMethodOrdererTest {

    @Suppress("unused")
    private fun takes(count: Int, names: Array<String>) = Unit

    @Test
    fun `methods that run in parallel still do`() {
        // Without an answer of its own the interface says SAME_THREAD, for every class.
        assertTrue(FailFastMethodOrderer().defaultExecutionMode.isEmpty)
    }

    @Test
    fun `a method is named as Jupiter's unique ids name it`() {
        val method = javaClass.getDeclaredMethod("takes", Int::class.javaPrimitiveType, Array<String>::class.java)

        assertEquals("takes(int, [Ljava.lang.String;)", FailFastMethodOrderer.named(method))
    }

    private inline fun <reified T> answering(crossinline answer: (String) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, _ -> answer(method.name) } as T

    @Test
    fun `an order that cannot be worked out leaves the tests as they were and fails nothing`() {
        FailFastClassOrderer().orderClasses(answering<ClassOrdererContext> { error("no classes") })
        FailFastMethodOrderer().orderMethods(answering<MethodOrdererContext> { error("no methods") })
    }

    /** Where the suite's file is out of the agent's sight as the JVM starts, as in a loader of its own. */
    @Test
    fun `the orderer the suite's own file names orders the methods, and says how they run`(@TempDir dir: File) {
        File(dir, "junit-platform.properties")
            .writeText("junit.jupiter.testmethod.order.default=${MethodOrderer.MethodName::class.java.name}\n")
        val methods = listOf("zuluToRun", "alphaToRun").mapTo(mutableListOf()) { name ->
            val method: Method = javaClass.getDeclaredMethod(name)
            answering<MethodDescriptor> { if (it == "getMethod") method else error(it) }
        }
        val orderer = FailFastMethodOrderer()
        val thread = Thread.currentThread()
        val before = thread.contextClassLoader

        URLClassLoader(arrayOf(dir.toURI().toURL()), before).use { loader ->
            thread.contextClassLoader = object : ClassLoader(before) {
                override fun getResource(name: String) = loader.findResource(name) ?: super.getResource(name)
            }
            try {
                orderer.orderMethods(answering { if (it == "getMethodDescriptors") methods else error(it) })
            } finally {
                thread.contextClassLoader = before
            }
        }

        assertEquals(listOf("alphaToRun", "zuluToRun"), methods.map { it.method.name })
        assertEquals(ExecutionMode.SAME_THREAD, orderer.defaultExecutionMode.get())
    }

    @Suppress("unused")
    private fun zuluToRun() = Unit

    @Suppress("unused")
    private fun alphaToRun() = Unit
}
