package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.capture.StartOptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Where a build switches yoriwake's JUnit Platform listener off, told before the test JVM starts. */
class DeactivatedListenerTest {

    @TempDir
    lateinit var dir: File

    private val parameter = "junit.platform.execution.listeners.deactivate"

    private fun source(
        properties: Map<String, String?> = emptyMap(), arguments: List<String> = emptyList(),
        environment: Map<String, String?> = emptyMap(), files: List<File> = emptyList(),
    ) = DeactivatedListener.source(properties, StartOptions.of(arguments, environment, dir), files)

    private fun directory(at: String, value: String?) = File(dir, at).apply {
        mkdirs()
        File(this, "junit-platform.properties").writeText(if (value == null) "a=b\n" else "$parameter=$value\n")
    }

    private fun jar(at: String, value: String) = File(dir, at).also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("junit-platform.properties"))
            zip.write("$parameter=$value\n".toByteArray())
        }
    }

    @Test
    fun `the host's property stands over what the JVM starts with, and that over a file`() {
        val off = directory("off", "*")
        assertEquals("the system property $parameter=*", source(mapOf(parameter to "*"), listOf("-D$parameter=org.acme.*")))
        assertNull(source(mapOf(parameter to "org.acme.*"), listOf("-D$parameter=*"), files = listOf(off)))
        assertEquals("the system property $parameter=io.*", source(arguments = listOf("-D$parameter=x", "-D$parameter=io.*"), files = listOf(off)))
        assertNull(source(arguments = listOf("-D$parameter=x"), files = listOf(off)))
        assertEquals("the system property $parameter=* from JAVA_TOOL_OPTIONS", source(environment = mapOf("JAVA_TOOL_OPTIONS" to "-D$parameter=*")))
        assertNull(source(arguments = listOf("-D$parameter=x"), environment = mapOf("JAVA_TOOL_OPTIONS" to "-D$parameter=*")), "an argument stands over it")
    }

    @Test
    fun `only the first configuration file on the classpath is read, in a directory or a jar`() {
        val off = directory("off", "io.github.*")
        val jar = jar("shared.jar", "*")
        assertContains(assertNotNull(source(files = listOf(File(dir, "missing"), off))), File(off, "junit-platform.properties").path)
        assertContains(assertNotNull(source(files = listOf(jar, off))), "=* in junit-platform.properties of shared.jar")
        assertNull(source(files = listOf(directory("first", null), off, jar)), "a later one is not read")
        assertNull(source())
    }
}
