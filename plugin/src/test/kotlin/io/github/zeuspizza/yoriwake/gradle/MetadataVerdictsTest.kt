package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.change.MetadataVerdicts
import io.github.zeuspizza.yoriwake.gradle.change.metadataVerdicts
import io.github.zeuspizza.yoriwake.gradle.change.springAotEnabled
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which changed classes a metadata reader sees as the capture did, and when Spring runs in AOT mode. */
class MetadataVerdictsTest {

    @TempDir
    lateinit var dir: File

    private val classes by lazy { File(dir, "classes").apply { mkdirs() } }
    private val mapDir by lazy { File(dir, "map").apply { mkdirs() } }

    private fun compile(source: String) {
        val compiler = requireNotNull(javax.tools.ToolProvider.getSystemJavaCompiler()) {
            "no system Java compiler; this test needs a JDK, not a JRE"
        }
        val file = File(dir, "Owner.java").apply { writeText(source) }
        check(compiler.run(null, null, java.io.ByteArrayOutputStream(), "-d", classes.path, file.path) == 0) { "javac refused the fixture" }
    }

    private fun recordDigest() {
        val digest = Recordability.metadataDigest(File(classes, "Owner.class").readBytes()).value
        File(mapDir, "metadata-digests").writeText("Owner\t$digest\n")
    }

    private val facts = object : ClasspathView {
        override val rootDir get() = dir
        override val moduleDirs = emptyMap<String, String>()
        override val buildDirs = emptyMap<String, String>()
        override val dependencyHomes = emptyMap<String, File>()
        override val ownPath = ":"
        override fun classpathFiles() = setOf(classes)
        override fun testOutputFiles() = emptySet<File>()
        override fun compileTimeFiles() = emptySet<File>()
        override fun declaredModules() = emptySet<String>()
        override fun jacocoVersion(): String? = null
        override fun jacocoSetting() = ""
        override fun testJvm(): Int? = null
        override fun agentCeiling(): String? = null
    }

    @Test
    fun `a body edit leaves the class unchanged to the reader`() {
        compile("public class Owner { public int pets() { return 2; } }")
        recordDigest()
        compile("public class Owner { public int pets() { return Integer.parseInt(\"2\"); } }")

        assertEquals(setOf("Owner"), metadataVerdicts(mapDir, facts, listOf("Owner"), emptyList()).unchanged)
    }

    @Test
    fun `a method added is a change the reader sees`() {
        compile("public class Owner { public int pets() { return 2; } }")
        recordDigest()
        compile("public class Owner { public int pets() { return 2; } public int vets() { return 1; } }")

        assertEquals(emptySet(), metadataVerdicts(mapDir, facts, listOf("Owner"), emptyList()).unchanged)
    }

    @Test
    fun `a map without metadata digests tells nothing`() {
        compile("public class Owner { public int pets() { return 2; } }")

        assertEquals(MetadataVerdicts.NONE, metadataVerdicts(mapDir, facts, listOf("Owner"), emptyList()))
    }

    @Test
    fun `AOT mode is read from a JVM argument`() {
        assertTrue(springAotEnabled(listOf("-Xmx1g", "-Dspring.aot.enabled=true"), emptyList()))
        assertTrue(springAotEnabled(listOf("-Dspring.aot.enabled"), emptyList()))
        assertFalse(springAotEnabled(listOf("-Dspring.aot.enabledX=true", "-Dother=spring.aot.enabled"), emptyList()))
    }

    @Test
    fun `AOT mode is read from spring properties in a class path directory or jar`() {
        val resources = File(dir, "resources").apply { mkdirs() }
        assertFalse(springAotEnabled(emptyList(), listOf(classes, resources)))

        File(resources, "spring.properties").writeText("spring.aot.enabled=true\n")
        assertTrue(springAotEnabled(emptyList(), listOf(classes, resources)))

        val jar = File(dir, "app.jar")
        ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("spring.properties"))
            zip.write("spring.aot.enabled: false\n".toByteArray())
            zip.closeEntry()
        }
        assertTrue(springAotEnabled(emptyList(), listOf(jar)))
    }
}
