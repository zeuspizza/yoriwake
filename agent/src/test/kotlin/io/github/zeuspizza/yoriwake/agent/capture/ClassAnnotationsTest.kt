package io.github.zeuspizza.yoriwake.agent.capture

import annotated.Fixtures
import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun
import org.junit.jupiter.api.Test
import java.net.URLClassLoader
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The annotations a test class carries, as an always-run annotation entry sees them: read from class
 * files, through supertypes, enclosing classes and meta-annotations, loading nothing.
 */
class ClassAnnotationsTest {

    private val home = Fixtures::class.java.protectionDomain.codeSource.location

    /** A loader that has loaded nothing, so a class it loads shows. */
    private class Fresh(url: java.net.URL) : URLClassLoader(arrayOf(url), null) {
        fun loaded(name: String): Class<*>? = findLoadedClass(name)
    }

    private fun reader(loader: ClassLoader = Fresh(home)) =
        ClassAnnotations { name -> loader.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() } }

    private fun carried(type: Class<*>) = reader().of(type.name)

    private val container = Fixtures.Container::class.java.name

    @Test
    fun `a class's own annotation is listed`() {
        assertEquals(setOf(container), carried(Fixtures.Direct::class.java))
    }

    @Test
    fun `meta-annotations are followed two levels deep`() {
        assertEquals(
            setOf(Fixtures.IntegrationTest::class.java.name, Fixtures.ContainerTest::class.java.name, container),
            carried(Fixtures.MetaTwoDeep::class.java),
        )
    }

    @Test
    fun `a superclass's annotation counts without @Inherited, as do an interface's and an enclosing class's`() {
        assertEquals(setOf(Fixtures.NotInherited::class.java.name), carried(Fixtures.Derived::class.java))
        assertEquals(setOf(container), carried(Fixtures.Implementor::class.java))
        assertEquals(setOf(container), carried(Fixtures.Outer.Inner::class.java))
    }

    @Test
    fun `a class-retention annotation is listed`() {
        assertEquals(setOf(Fixtures.Compiled::class.java.name), carried(Fixtures.ClassRetained::class.java))
    }

    @Test
    fun `cycles of meta-annotations end`() {
        assertEquals(
            setOf(Fixtures.Looped::class.java.name, Fixtures.PingA::class.java.name, Fixtures.PingB::class.java.name),
            carried(Fixtures.Cyclic::class.java),
        )
    }

    @Test
    fun `a repeatable annotation used twice is carried, not only its container`() {
        assertEquals(
            setOf(Fixtures.Slows::class.java.name, Fixtures.Slow::class.java.name),
            carried(Fixtures.Repeated::class.java),
        )
    }

    @Test
    fun `a supertype that cannot be read is marked, an annotation type that cannot be read is not`() {
        val withoutBase = ClassAnnotations { name ->
            if (name == Fixtures.Base::class.java.name) null
            else Fixtures::class.java.classLoader.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }
        }
        assertEquals(setOf(AlwaysRun.UNREAD_SUPERTYPE), withoutBase.of(Fixtures.Derived::class.java.name))

        val withoutContainer = ClassAnnotations { name ->
            if (name == container) null
            else Fixtures::class.java.classLoader.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }
        }
        assertEquals(setOf(container), withoutContainer.of(Fixtures.Direct::class.java.name))
    }

    @Test
    fun `a class with none carries none`() {
        assertEquals(emptySet(), carried(Fixtures.Plain::class.java))
    }

    @Test
    fun `reading loads neither the class, its supertypes nor its annotation types`() {
        val loader = Fresh(home)
        reader(loader).of(Fixtures.MetaTwoDeep::class.java.name)
        reader(loader).of(Fixtures.Derived::class.java.name)

        for (type in listOf(
            Fixtures.MetaTwoDeep::class.java, Fixtures.IntegrationTest::class.java, Fixtures.ContainerTest::class.java,
            Fixtures.Container::class.java, Fixtures.Derived::class.java, Fixtures.Base::class.java,
            Fixtures.NotInherited::class.java,
        )) {
            assertNull(loader.loaded(type.name), "${type.name} was loaded")
        }
    }

    @Test
    fun `an unknown class and one newer than the agent reads are unreadable`() {
        assertNull(reader().of("dev.sample.Missing"))

        val bytes = Fixtures.Direct::class.java.getResourceAsStream("Fixtures\$Direct.class")!!.use { it.readBytes() }
        val major = ClassFileSupport.asmCeiling() + 1
        bytes[6] = (major ushr 8).toByte()
        bytes[7] = major.toByte()
        assertNull(ClassAnnotations { bytes }.of("annotated.Fixtures\$Direct"))
    }

    private fun tags(type: Class<*>) = reader().tagsOf(type.name)

    @Test
    fun `a class's tags are read by value, one or several, through a supertype and an annotation`() {
        assertEquals(setOf("yoriwake-always-run"), tags(Fixtures.PinnedSuite::class.java))
        assertEquals(setOf("slow", "yoriwake-depends-on:/db/**"), tags(Fixtures.DeclaringSuite::class.java))
        assertEquals(setOf("yoriwake-always-run"), tags(Fixtures.MetaPinnedSuite::class.java))
        assertEquals(setOf("yoriwake-always-run"), tags(Fixtures.InheritingSuite::class.java))
        // JUnit gives neither a static nested class nor the user of a nested annotation the enclosing class's.
        assertEquals(emptySet(), tags(Fixtures.TaggedHolder.NestedSuite::class.java))
        assertEquals(emptySet(), tags(Fixtures.FastSuite::class.java))
        // Another annotation's value is no tag.
        assertEquals(emptySet(), tags(Fixtures.Repeated::class.java))
    }

    @Test
    fun `tags are unknown when the class or a supertype cannot be read`() {
        assertNull(reader().tagsOf("dev.sample.Missing"))
        val withoutBase = ClassAnnotations { name ->
            if (name == Fixtures.PinnedSuite::class.java.name) null
            else Fixtures::class.java.classLoader.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }
        }
        repeat(2) { assertNull(withoutBase.tagsOf(Fixtures.InheritingSuite::class.java.name)) }
    }

    @Test
    fun `a class file that cannot be read may hold any text`() {
        val absent = ClassAnnotations(java.util.function.Function { null })

        assertTrue(absent.mayHold("com.acme.Absent", "dependsOn"))
        assertTrue(ClassAnnotations.JVM.mayHold("testngtrees.UnheardDeclaring", "dependsOn"))
        assertFalse(ClassAnnotations.JVM.mayHold("testngtrees.Unheard", "dependsOn"))
    }

    @Test
    fun `this JVM's reader finds a class through the context class loader`() {
        assertTrue(container in ClassAnnotations.JVM.of(Fixtures.Direct::class.java.name)!!)
    }
}
