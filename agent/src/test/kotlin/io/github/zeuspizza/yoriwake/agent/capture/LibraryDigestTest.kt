package io.github.zeuspizza.yoriwake.agent.capture

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Robolectric's runtime from SDK 35 is a file of the same name in every SDK's jar, built from
 * different sources, and registers natives for the classes two properties name: it counts only
 * for a reviewed build's bytes and for names all reviewed.
 */
class LibraryDigestTest {

    private val bytes = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 1, 2, 3)
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private val lists = arrayOf("core_native_classes", "graphics_native_classes")
    private val reviewed = arrayOf("android.database.CursorWindow", "android.os.SystemProperties", "android.graphics.Paint")
    private val robolectric = mapOf(
        "core_native_classes" to "android.database.CursorWindow,android.os.SystemProperties",
        "graphics_native_classes" to "android.graphics.Paint",
    )

    private fun loaded(dir: File, content: ByteArray = bytes) =
        File(dir, "libandroid_runtime.so").apply { writeBytes(content) }.path

    private fun unmet(
        path: String,
        properties: Map<String, String> = robolectric,
        environment: (String) -> String? = { null },
    ): String? = LibraryDigest.unmet(path, arrayOf("0".repeat(64), digest), lists, reviewed,
        { environment(it) }, { properties[it] })

    @Test
    fun `a reviewed build registering reviewed classes counts`(@TempDir dir: File) {
        assertNull(unmet(loaded(dir)))
    }

    @Test
    fun `another build of the same name does not count`(@TempDir dir: File) {
        val why = unmet(loaded(dir, bytes + 0))
        assertTrue(why!!.startsWith("its SHA-256 ") && why.endsWith(" is not a build reviewed"), why)
    }

    @Test
    fun `a list naming a class nobody reviewed, or an empty name, does not count`(@TempDir dir: File) {
        assertEquals("core_native_classes names android.content.res.ApkAssets, whose natives were not reviewed",
            unmet(loaded(dir), robolectric + ("core_native_classes" to "android.os.SystemProperties,android.content.res.ApkAssets")))
        assertEquals("graphics_native_classes names , whose natives were not reviewed",
            unmet(loaded(dir), robolectric + ("graphics_native_classes" to "android.graphics.Paint,")))
    }

    @Test
    fun `a list that is not set does not count`(@TempDir dir: File) {
        assertEquals("graphics_native_classes is not set", unmet(loaded(dir), robolectric - "graphics_native_classes"))
    }

    @Test
    fun `a file that cannot be read or is not known does not count`(@TempDir dir: File) {
        assertTrue(unmet(File(dir, "missing.so").path)!!.startsWith("its bytes could not be read: "))
        assertEquals("the file the JDK loaded is not known, so its bytes cannot be checked", unmet("libandroid_runtime.so"))
    }

    @Test
    fun `on macOS a set DYLD variable leaves the library uncounted`(@TempDir dir: File) {
        val dyld = { name: String -> if (name == "DYLD_LIBRARY_PATH") "/opt/lib" else null }
        assertEquals("DYLD_LIBRARY_PATH is set, which can load another library than the file compared",
            unmet(loaded(dir), robolectric + ("os.name" to "Mac OS X"), dyld))
        // Elsewhere the variable does nothing.
        assertNull(unmet(loaded(dir), robolectric + ("os.name" to "Linux"), dyld))
    }

    @Test
    fun `the entry lists the classes Robolectric 4_16_1 names and the three builds of SDK 36`() {
        val entry = ReviewedLibraries.entry("org.robolectric.nativeruntime.DefaultNativeRuntimeLoader", "libandroid_runtime.so")!!
        val digests = entry[2].removePrefix("digest:").split(",")
        assertEquals(3, digests.toSet().size)
        assertTrue(digests.all { Regex("[0-9a-f]{64}").matches(it) }, digests.toString())
        assertEquals("core_native_classes,graphics_native_classes", entry[3])
        assertEquals(55, entry[4].split(",").toSet().size)
    }
}
