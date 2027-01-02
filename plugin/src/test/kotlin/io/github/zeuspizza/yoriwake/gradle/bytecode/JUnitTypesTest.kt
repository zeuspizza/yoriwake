package io.github.zeuspizza.yoriwake.gradle.bytecode

import java.io.File
import java.util.zip.ZipFile
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

class JUnitTypesTest {

    private val jars = System.getProperty("yoriwake.test.junitReleases").split(File.pathSeparator).map(::File)

    /** Those of [jar] a build's own class can implement or extend, by name. */
    private fun open(jar: File): List<String> = ZipFile(jar).use { zip ->
        val classes = zip.entries().asSequence().filter { it.name.startsWith("org/junit/") && it.name.endsWith(".class") && "/shadow/" !in it.name }
            .associate { it.name.removeSuffix(".class") to Type(zip.getInputStream(it).readBytes()) }
        classes.filter { (name, type) ->
            type.extensible && generateSequence(name) { it.substringBeforeLast('$', "").ifEmpty { null } }.all { classes[it]?.public ?: true }
        }.keys.map { it.replace('/', '.') }
    }

    private class Type(bytes: ByteArray) {
        var public = false
        private var abstract = false
        private var closed = false
        private var constructor = false
        val extensible get() = abstract && !closed && constructor

        init {
            ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<String>?) {
                    public = access and Opcodes.ACC_PUBLIC != 0
                    abstract = access and Opcodes.ACC_ABSTRACT != 0
                    closed = access and (Opcodes.ACC_ANNOTATION or Opcodes.ACC_ENUM) != 0
                    constructor = access and Opcodes.ACC_INTERFACE != 0
                }

                override fun visitInnerClass(name: String, outerName: String?, innerName: String?, access: Int) {
                    if (name == ClassReader(bytes).className) public = access and Opcodes.ACC_PUBLIC != 0
                }

                override fun visitPermittedSubclass(permittedSubclass: String) {
                    closed = true
                }

                override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?): MethodVisitor? {
                    if (name == "<init>" && access and (Opcodes.ACC_PUBLIC or Opcodes.ACC_PROTECTED) != 0) constructor = true
                    return null
                }
            }, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG)
        }
    }

    /**
     * A type JUnit calls before it reports a test or a container runs code no event tells of: unseen here, the result
     * of a run in which it did stands for every other. A release joins [JUnitTypes.RELEASES] once each of its types is
     * in the one list or the other.
     */
    @Test
    fun `every type a build can extend is refused, or called only where a test or container is reported`() {
        val refused = (JUnitTypes.REFUSED.map { it.replace('/', '.') } + JUnitTypes.REFUSED_SERVICES).toSet()
        val lines = assertNotNull(javaClass.getResource("/junit-types.txt")).readText().lines().filter(String::isNotBlank)
        val reported = lines.filterNot { it.startsWith("#") }
        assertEquals(reported.size, reported.toSet().size)
        assertEquals(emptySet(), refused intersect reported.toSet())
        val found = jars.flatMap(::open).toSet()
        assertEquals(emptySet(), found - refused - reported.toSet(), "of neither list")
        assertEquals(emptySet(), refused + reported - found, "of no release")
    }

    @Test
    fun `the releases walked are those a result is kept under`() {
        fun versions(name: String) = jars.mapNotNull { Regex("$name-(.+)\\.jar").matchEntire(it.name)?.groupValues?.get(1) }
        assertEquals(JUnitTypes.RELEASES, versions("junit-jupiter-engine").zip(versions("junit-platform-launcher")).toMap())
    }

    @Test
    fun `a class path of one such release is known, and any other is not`() {
        fun named(jupiter: String, platform: String) =
            listOf("commons", "engine", "launcher").map { "junit-platform-$it" to platform } + listOf("api", "engine").map { "junit-jupiter-$it" to jupiter }
        JUnitTypes.RELEASES.forEach { (jupiter, platform) -> assertNull(JUnitTypes.unknown(named(jupiter, platform)), jupiter) }
        assertContains(JUnitTypes.unknown(named("5.11.3", "1.11.3")).orEmpty(), "5.11.3")
        assertContains(JUnitTypes.unknown(named("5.11.4", "1.10.2")).orEmpty(), "1.10.2")
        assertContains(JUnitTypes.unknown(named("5.11.4", "1.11.4") + ("junit-platform-launcher" to "1.8.2")).orEmpty(), "1.8.2")
        assertContains(JUnitTypes.unknown(named("5.11.4", "1.11.4") + ("junit-jupiter-params" to "5.10.0")).orEmpty(), "5.10.0")
        named("5.11.4", "1.11.4").forEach { assertContains(JUnitTypes.unknown(named("5.11.4", "1.11.4") - it).orEmpty(), it.first) }
    }
}
