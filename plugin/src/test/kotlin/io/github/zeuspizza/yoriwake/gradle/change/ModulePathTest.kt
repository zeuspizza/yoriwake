package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModulePathTest {

    private fun jar(file: File, entry: String, module: String? = null) = file.also {
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            if (module != null) mainAttributes.putValue("Automatic-Module-Name", module)
        }
        JarOutputStream(file.outputStream(), manifest).use { it.putNextEntry(JarEntry(entry)); it.closeEntry() }
    }

    @Test
    fun `test classes that declare a module do, a directory, a jar and one that cannot be read`(@TempDir dir: File) {
        val plain = File(dir, "plain").apply { mkdirs() }
        val modular = File(dir, "modular").apply { mkdirs(); File(this, "module-info.class").writeText("x") }

        assertFalse(ModulePath.declares(listOf(plain, File(dir, "absent"))))
        assertTrue(ModulePath.declares(listOf(plain, modular)))
        assertFalse(ModulePath.declares(listOf(jar(File(dir, "a.jar"), "a/A.class"))))
        assertTrue(ModulePath.declares(listOf(jar(File(dir, "b.jar"), "module-info.class"))))
        assertTrue(ModulePath.declares(listOf(jar(File(dir, "c.jar"), "META-INF/versions/9/module-info.class"))))
        assertTrue(ModulePath.declares(listOf(File(dir, "d.jar").apply { writeText("no jar") })))
    }

    @Test
    fun `a jar whose manifest alone names a module declares one only where the build tool takes it for one`(@TempDir dir: File) {
        val named = jar(File(dir, "a.jar"), "a/A.class", module = "a")

        assertTrue(ModulePath.declares(listOf(named), automatic = true))
        assertFalse(ModulePath.declares(listOf(named)))
    }

    @Test
    fun `an option that hands the JVM a module path asks for it, and one that adds the JDK's modules does not`() {
        fun asked(vararg arguments: String) = ModulePath.asked(arguments.toList()) { null }

        assertTrue(asked("-Xmx1g", "--module-path", "/libs"))
        assertTrue(asked("--module-path=/libs"))
        assertTrue(asked("-p", "/libs"))
        assertTrue(asked("--upgrade-module-path=/libs"))
        assertTrue(asked("@/work/jvm.args"))
        assertTrue(asked("-XX:VMOptionsFile=/work/jvm.args"))
        assertFalse(asked("-Xmx1g", "-Dpath=--module-path", "--add-modules", "jdk.incubator.vector", "--add-opens=a/b=ALL-UNNAMED"))
    }

    @Test
    fun `each variable a JVM reads options from can ask for a module path`() {
        for (variable in listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
            assertTrue(ModulePath.asked(emptyList()) { name -> "-Xmx1g \"--module-path=/a b\"".takeIf { name == variable } }, variable)
        }
        assertFalse(ModulePath.asked(emptyList()) { "-Xmx1g" })
    }
}
