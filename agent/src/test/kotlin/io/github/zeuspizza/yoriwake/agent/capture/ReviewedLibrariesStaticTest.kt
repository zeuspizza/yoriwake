package io.github.zeuspizza.yoriwake.agent.capture

import io.github.zeuspizza.yoriwake.agent.capture.ReviewedLibraries.Standing
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** How a native file found on a test classpath stands, read from that classpath alone. */
class ReviewedLibrariesStaticTest {

    private fun standing(file: String, present: Set<String>, texts: Map<String, String> = emptyMap()) =
        ReviewedLibraries.onClasspath(file, present::contains, texts::get).standing

    @Test
    fun `a library whose loading class is on the classpath is reviewed`() {
        assertEquals(
            Standing.REVIEWED,
            standing("libzstd-jni-1.5.6-4.so", setOf("com/github/luben/zstd/util/Native.class")),
        )
    }

    @Test
    fun `a shaded copy, the same file without its loading class, is not reviewed`() {
        assertEquals(Standing.UNREVIEWED, standing("libzstd-jni-1.5.6-4.so", setOf("shaded/zstd/util/Native.class")))
    }

    @Test
    fun `Netty's transport is reviewed through its loader in another jar of the classpath`() {
        assertEquals(
            Standing.REVIEWED,
            standing("libnetty_transport_native_epoll_x86_64.so", setOf("io/netty/util/internal/NativeLibraryUtil.class")),
        )
    }

    @Test
    fun `JNA is reviewed and left off`() {
        assertEquals(Standing.LEFT_OFF, standing("libjnidispatch.so", emptySet()))
    }

    @Test
    fun `JavaFX's renderer is reviewed, its Linux text library and its windows are left off`() {
        val javafx = setOf("com/sun/glass/utils/NativeLibLoader.class")
        for (file in listOf("libprism_sw.so", "libprism_sw.dylib", "libdecora_sse.so", "libdecora_sse.dylib",
            "libprism_common.so", "libprism_common.dylib", "libjavafx_iio.so", "libjavafx_iio.dylib",
            "libjavafx_font.dylib")) {
            assertEquals(Standing.REVIEWED, standing(file, javafx), file)
            assertEquals(Standing.UNREVIEWED, standing(file, emptySet()), file)
        }
        for (file in listOf("libjavafx_font.so", "libjavafx_font_pango.so", "libglass.so", "libglassgtk3.so",
            "libglass.dylib")) {
            assertEquals(Standing.LEFT_OFF, standing(file, javafx), file)
        }
        for (file in listOf("libprism_es2.so", "libprism_mtl.dylib", "prism_sw.dll")) {
            assertEquals(Standing.UNREVIEWED, standing(file, javafx), file)
        }
    }

    @Test
    fun `jkeychain is reviewed and left off, in its jar and extracted`() {
        val jkeychain = setOf("pt/davidafsilva/apple/OSXKeychain.class")
        assertEquals(Standing.LEFT_OFF, standing("osxkeychain.so", jkeychain))
        assertEquals(Standing.LEFT_OFF, standing("osxkeychain1234567890.so", jkeychain))
    }

    @Test
    fun `netty-tcnative without the BoringSSL artifact is the OpenSSL build, reviewed and left off`() {
        val netty = setOf("io/netty/util/internal/NativeLibraryUtil.class")
        assertEquals(Standing.LEFT_OFF, standing("libnetty_tcnative_linux_x86_64.so", netty))
        val pom = "META-INF/maven/io.netty/netty-tcnative-boringssl-static/pom.properties"
        for (version in listOf("2.0.84.Final", "2.0.85.Final", "2.0.86.Final", "2.0.87.Final")) {
            assertEquals(
                Standing.REVIEWED,
                standing("libnetty_tcnative_linux_x86_64.so", netty, mapOf(pom to "version=$version\n")),
                version,
            )
        }
        assertEquals(
            Standing.UNREVIEWED,
            standing("libnetty_tcnative_linux_x86_64.so", netty, mapOf(pom to "version=2.0.88.Final\n")),
        )
    }

    @Test
    fun `a conditional entry counts only at a reviewed version with its guard class`() {
        val sqlite = setOf("org/sqlite/SQLiteJDBCLoader.class", "org/sqlite/core/NativeDB.class")
        val pom = "META-INF/maven/org.xerial/sqlite-jdbc/pom.properties"
        for (version in listOf("3.53.4.0", "3.54.1.0", "3.55.0.0")) {
            assertEquals(Standing.REVIEWED, standing("libsqlitejdbc.so", sqlite, mapOf(pom to "version=$version")), version)
        }
        assertEquals(Standing.UNREVIEWED, standing("libsqlitejdbc.so", sqlite, mapOf(pom to "version=3.40.0.0")))
    }

    @Test
    fun `an entry decided by the loaded bytes cannot be checked from the classpath`() {
        assertEquals(
            Standing.UNCHECKED,
            standing("libandroid_runtime.so", setOf("org/robolectric/nativeruntime/DefaultNativeRuntimeLoader.class")),
        )
    }
}
