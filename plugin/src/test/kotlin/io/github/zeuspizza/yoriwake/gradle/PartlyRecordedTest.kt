package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.bytecode.PartlyRecorded
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import kotlin.test.assertEquals

/** A test the map does not hold, inside a class it knows, must name that class: nothing else says the test is there. */
class PartlyRecordedTest {

    @Suppress("unused")
    abstract class Inherited {
        @Test fun inherited() = Unit
    }

    @Suppress("unused")
    abstract class Sample : Inherited() {
        @BeforeEach fun before() = Unit
        @Test fun one() = Unit
        @ParameterizedTest fun many(n: Int) = Unit
        fun helper() = Unit
    }

    @Suppress("unused")
    abstract class Overloaded {
        @Test fun same() = Unit
        @Test fun same(@TempDir dir: File) = Unit
    }

    /** Its supertype is on no class path the scan is given. */
    abstract class Unreadable : ExtensionContext.Store.CloseableResource

    @TempDir
    lateinit var generated: File

    private val classes = File(Sample::class.java.protectionDomain.codeSource.location.toURI())

    private fun partly(type: String, vararg tests: String): List<String> =
        PartlyRecorded.classes(listOf(type), tests.map { "[engine:junit-jupiter]/[class:$type]/$it" }, listOf(generated, classes))

    private fun write(name: String, supertype: String, vararg methods: String) {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, supertype, null)
        methods.forEach { writer.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT, it, "()V", null, null).visitEnd() }
        writer.visitEnd()
        File(generated, "$name.class").apply { parentFile.mkdirs() }.writeBytes(writer.toByteArray())
    }

    private fun assertWhole(type: Class<*>, vararg tests: String) = assertEquals(emptyList(), partly(type.name, *tests))

    private fun assertPartly(type: Class<*>, vararg tests: String) = assertEquals(listOf(type.name), partly(type.name, *tests))

    @Test
    fun `a class is partly recorded while one of its tests, inherited or a template, is in no id`() {
        val sample = Sample::class.java
        assertWhole(sample, "[method:one()]", "[test-template:many(int)]/[test-template-invocation:#1]", "[method:inherited()]")
        assertPartly(sample, "[method:one()]", "[method:inherited()]")
        assertPartly(sample, "[method:one()]", "[test-template:many(int)]/[test-template-invocation:#1]")
    }

    @Test
    fun `each overload counts, and so does a JUnit 3 test, which nothing annotates`() {
        assertPartly(Overloaded::class.java, "[method:same()]")
        assertWhole(Overloaded::class.java, "[method:same()]", "[method:same(java.io.File)]")

        // JUnit 3 is not on this class path: a stand-in by its name.
        write("junit/framework/TestCase", "java/lang/Object")
        write("a/OldTest", "junit/framework/TestCase", "testOld")
        assertEquals(listOf("a.OldTest"), partly("a.OldTest", "[test:other(a.OldTest)]"))
        assertEquals(emptyList(), partly("a.OldTest", "[test:testOld(a.OldTest)]"))
    }

    @Test
    fun `a class or a supertype that cannot be read is partly recorded`() {
        assertPartly(Unreadable::class.java)
        assertEquals(listOf("a.Gone"), PartlyRecorded.classes(listOf("a.Gone"), emptyList(), listOf(classes)))
    }
}
