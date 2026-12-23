package io.github.zeuspizza.yoriwake.agent.capture

import org.junit.jupiter.api.Test
import java.lang.instrument.Instrumentation
import java.lang.reflect.Proxy
import java.util.function.Consumer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Where the read hooks cannot be installed, every kind they report says so, which turns the capture
 * conservative: everything counts as touched, never nothing.
 */
class ReadHooksInstallTest {

    private val calls = mutableListOf<String>()

    /** An Instrumentation that does nothing but answer whether it can retransform. */
    private fun instrumentation(canRetransform: Boolean) = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(Instrumentation::class.java),
    ) { _, method, _ ->
        calls += method.name
        when (method.returnType) {
            java.lang.Boolean.TYPE -> method.name == "isRetransformClassesSupported" && canRetransform
            else -> null
        }
    } as Instrumentation

    private val ignored = Consumer<Any> { }

    private fun install(instrumentation: Instrumentation) =
        ReadHooks.install(
            instrumentation, ignored, ignored, ignored, ignored, ignored, ignored, ignored, ignored, ignored, ignored, ignored,
            ignored, ignored, ignored, ignored, ignored,
        )

    @Test
    fun `a JVM that cannot retransform reports every kind incomplete, saying why`() {
        val installed = install(instrumentation(canRetransform = false))

        val why = "this JVM cannot retransform classes"
        assertEquals(listOf(why, why, why), listOf(installed.reads, installed.lookups, installed.environment))
        assertEquals(why, installed.entries, "without the entry hooks no library jar touch can be vouched for")
        assertEquals(why, installed.stacks, "without the stack hooks no class's lines can be vouched unseen")
        assertEquals(why, installed.properties, "without the property hooks no property read can be named")
        assertEquals(why, installed.listings, "without the listing hooks nothing can be vouched unlisted")
        assertEquals(why, installed.grants, "without the grant hooks the JDK's internals cannot be vouched unreached")
        assertFalse(installed.resolving)
        assertFalse("addTransformer" in calls)
    }

    /** Why each other public method of `File` and `Files` a test could learn an attribute by is not hooked. */
    private val noQuery = mapOf(
        "createNewFile" to "makes the file", "mkdir" to "makes a directory", "mkdirs" to "makes a directory",
        "delete" to "removes it", "renameTo" to "moves it", "setReadOnly" to "sets it", "setLastModified" to "sets it",
        "setWritable" to "sets it", "setReadable" to "sets it", "setExecutable" to "sets it", "isAbsolute" to "asks the name alone",
        "getTotalSpace" to "the volume's", "getFreeSpace" to "the volume's", "getUsableSpace" to "the volume's",
        "equals" to "asks the name alone", "hashCode" to "asks the name alone", "compareTo" to "asks the name alone",
        "isSameFile" to "compares places, and is documented as unseen", "mismatch" to "opens both files, hooked",
        "deleteIfExists" to "removes it",
    )

    @Test
    fun `every query File and Files offer of a file's attributes is hooked, or named with why not`() {
        val hooked = ReadHooks.ATTRIBUTES.map { it[0].substringAfterLast('/') + "." + it[1] }.toSet()
        val answers = setOf(
            java.lang.Boolean.TYPE, java.lang.Long.TYPE, Any::class.java, Map::class.java, Set::class.java,
            java.nio.file.attribute.FileTime::class.java, java.nio.file.attribute.UserPrincipal::class.java,
            java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.attribute.FileAttributeView::class.java,
        )
        val queries = (java.io.File::class.java.declaredMethods + java.nio.file.Files::class.java.declaredMethods)
            .filter { java.lang.reflect.Modifier.isPublic(it.modifiers) && !it.isSynthetic && it.returnType in answers && it.name !in noQuery }
            // What copies, or takes a stream, transfers content.
            .filterNot { it.name == "copy" }
            .map { it.declaringClass.simpleName + "." + it.name }.toSet()
        assertEquals(queries, hooked)
    }

    @Test
    fun `a holder that cannot be defined reports every kind incomplete, naming the failure`() {
        // Its redefineModule opens nothing, so the holder cannot be defined into java.lang.
        val installed = install(instrumentation(canRetransform = true))

        for (reason in listOf(installed.reads, installed.lookups, installed.environment)) {
            assertTrue(reason!!.startsWith("the hooks could not be installed: "), reason)
        }
        assertEquals(installed.reads, installed.lookups)
        assertEquals(installed.reads, installed.environment)
        assertEquals(installed.reads, installed.stacks)
        assertEquals(installed.reads, installed.properties)
        assertEquals(installed.reads, installed.listings)
        assertFalse(installed.resolving)
        assertTrue("redefineModule" in calls)
        assertFalse("addTransformer" in calls)
    }
}
