package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What a metadata reader, such as Spring's component scan, can see of a class without its code. */
class MetadataDigestTest {

    private val base = """
        import java.util.Map;
        @Deprecated
        public class Subject implements Runnable {
            public void run() { System.out.println("a"); }
            public String name(int id) { return "n" + id; }
        }
    """.trimIndent()

    private fun digestOf(source: String): String {
        val compiler = requireNotNull(javax.tools.ToolProvider.getSystemJavaCompiler()) {
            "no system Java compiler; this test needs a JDK, not a JRE"
        }
        val directory = java.nio.file.Files.createTempDirectory("yoriwake-metadata")
        try {
            val file = directory.resolve("Subject.java")
            java.nio.file.Files.writeString(file, source)
            check(compiler.run(null, null, java.io.ByteArrayOutputStream(), file.toString()) == 0) { "javac refused the fixture" }
            val digest = Recordability.metadataDigest(java.nio.file.Files.readAllBytes(directory.resolve("Subject.class")))
            return assertNotNull(digest.value, "refused: ${digest.reason}")
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a body edit leaves it alone`() {
        assertEquals(digestOf(base), digestOf(base.replace("\"a\"", "\"b\" + Thread.currentThread()")))
    }

    @Test
    fun `a body that mentions another class's nested class leaves it alone`() {
        // javac lists Map.Entry among the class's inner classes; no reader reports it as the class's.
        val mentions = base.replace("System.out.println(\"a\");", "Map.Entry<String, String> e = null; System.out.println(e);")
        assertEquals(digestOf(base), digestOf(mentions))
    }

    @Test
    fun `a method added moves it`() {
        assertNotEquals(digestOf(base), digestOf(base.replace("public void run()", "public void stop() {}\n    public void run()")))
    }

    @Test
    fun `an interface added moves it`() {
        assertNotEquals(digestOf(base), digestOf(base.replace("implements Runnable", "implements Runnable, java.io.Serializable")))
    }

    @Test
    fun `an access flag moves it`() {
        assertNotEquals(digestOf(base), digestOf(base.replace("public String name", "protected String name")))
    }

    @Test
    fun `a method annotation moves it`() {
        assertNotEquals(digestOf(base), digestOf(base.replace("public String name", "@Deprecated public String name")))
    }

    @Test
    fun `a member class added moves it`() {
        assertNotEquals(digestOf(base), digestOf(base.replace("public void run()", "static class Part {}\n    public void run()")))
    }

    @Test
    fun `a member class made static moves it`() {
        // Spring tells an independent class, which it can instantiate on its own, by this flag.
        val inner = base.replace("public void run()", "class Part {}\n    public void run()")
        assertNotEquals(digestOf(inner), digestOf(inner.replace("class Part", "static class Part")))
    }

    @Test
    fun `methods moved past each other move it`() {
        // Spring registers a configuration class's bean methods in the order the file holds them.
        val swapped = """
            import java.util.Map;
            @Deprecated
            public class Subject implements Runnable {
                public String name(int id) { return "n" + id; }
                public void run() { System.out.println("a"); }
            }
        """.trimIndent()
        assertNotEquals(digestOf(base), digestOf(swapped))
    }

    @Test
    fun `bytes that are no class file are refused, never a digest`() {
        assertNull(Recordability.metadataDigest(byteArrayOf(1, 2, 3)).value)
    }
}
