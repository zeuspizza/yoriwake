package io.github.zeuspizza.yoriwake.gradle.bytecode

import java.io.File
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipException
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/** Which class files may share a JVM in an isolated recording: those that surely hold no test. */
class TestHoldersTest {

    @TempDir
    lateinit var dir: File

    private val classes get() = File(dir, "classes")

    private val junit = listOf(
        "org.junit.jupiter.api.Test", "org.junit.jupiter.engine.JupiterTestEngine", "org.junit.jupiter.params.ParameterizedTest",
        "org.junit.platform.commons.annotation.Testable",
    ).map { File(Class.forName(it).protectionDomain.codeSource.location.toURI()) }

    /** Compiles [sources], each a whole file of package `p` named for its first public or only type, into [into]. */
    private fun compile(vararg sources: Pair<String, String>, into: File = classes, classpath: List<File> = junit) {
        val files = sources.map { (path, text) ->
            File(dir, "src-${into.name}/$path.java").apply {
                parentFile.mkdirs()
                writeText("package ${path.substringBeforeLast('/').replace('/', '.')};\n$text")
            }
        }
        into.mkdirs()
        val arguments = listOf("-d", into.path, "-cp", (classpath + into).joinToString(File.pathSeparator), "-proc:none") + files.map(File::getPath)
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *arguments.toTypedArray()))
    }

    private fun mayHoldTest(name: String, classpath: List<File> = listOf(classes) + junit, recorded: Set<String> = emptySet()): Boolean =
        TestHolders(classpath, recorded).use { it.mayHoldTest(name, File(classes, name.replace('.', '/') + ".class").readBytes()) }

    private fun assertOwn(vararg names: String) = names.forEach { assertTrue(mayHoldTest(it), "$it was taken for a class without a test") }
    private fun assertShared(vararg names: String) = names.forEach { assertFalse(mayHoldTest(it), "$it was taken for a class with a test") }

    @Test
    fun `a class with a test method of its own gets its own JVM`() {
        compile(
            "p/Plain" to "class Plain { @org.junit.jupiter.api.Test void t() {} }",
            "p/Param" to "class Param { @org.junit.jupiter.params.ParameterizedTest void t(int n) {} }",
            "p/Factory" to "class Factory { @org.junit.jupiter.api.TestFactory Object t() { return null; } }",
            "p/Field" to "class Field { @org.junit.platform.commons.annotation.Testable Object t; }",
            "p/OnClass" to "@org.junit.platform.commons.annotation.Testable class OnClass { }",
        )

        assertOwn("p.Plain", "p.Param", "p.Factory", "p.Field", "p.OnClass")
    }

    @Test
    fun `a test behind the project's own annotation gets its own JVM, through any number of them`() {
        compile(
            "p/Slow" to "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @org.junit.jupiter.api.Test @interface Slow {}",
            "p/Slower" to "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @Slow @interface Slower {}",
            "p/Composed" to "class Composed { @Slower void t() {} }",
        )

        assertOwn("p.Composed")
        assertShared("p.Slow", "p.Slower")
    }

    @Test
    fun `annotations that carry each other are told apart from a test's`() {
        val runtime = "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)"
        compile(
            "p/A" to "$runtime @B @interface A {}",
            "p/B" to "$runtime @A @C @interface B {}",
            "p/C" to "$runtime @D @interface C {}",
            "p/D" to "$runtime @C @interface D {}",
            "p/T" to "$runtime @U @interface T {}",
            "p/U" to "$runtime @T @org.junit.jupiter.api.Test @interface U {}",
            "p/None" to "@A class None { @B void t() {} @D void u() {} }",
            "p/Some" to "class Some { @T void t() {} }",
            "p/Both" to "class Both { @A @T void t() {} @U void u() {} }",
        )

        assertShared("p.None")
        assertOwn("p.Some", "p.Both")
    }

    @Test
    fun `an inherited test gets its class a JVM of its own, from a class directory or a jar`() {
        val library = File(dir, "library")
        compile("q/InJar" to "public abstract class InJar { @org.junit.jupiter.api.Test public void t() {} }", into = library)
        val jar = File(dir, "library.jar")
        JarOutputStream(jar.outputStream()).use { out ->
            out.putNextEntry(JarEntry("q/InJar.class"))
            out.write(File(library, "q/InJar.class").readBytes())
        }
        compile(
            "p/Base" to "abstract class Base { @org.junit.jupiter.api.Test void t() {} }",
            "p/Middle" to "abstract class Middle extends Base { }",
            "p/FromBase" to "class FromBase extends Middle { }",
            "p/Contract" to "interface Contract { @org.junit.jupiter.api.Test default void t() {} }",
            "p/FromInterface" to "class FromInterface implements Contract { }",
            "p/FromJar" to "class FromJar extends q.InJar { }",
            classpath = junit + library,
        )

        assertOwn("p.FromBase", "p.FromInterface")
        assertTrue(mayHoldTest("p.FromJar", listOf(classes, jar) + junit))
        assertShared("p.Base", "p.Middle", "p.Contract")
    }

    @Test
    fun `a class JUnit 4, JUnit 3 or TestNG runs gets its own JVM`() {
        val runtime = "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public"
        compile(
            "org/junit/Test" to "$runtime @interface Test {}",
            "org/junit/runner/RunWith" to "$runtime @interface RunWith {}",
            "org/testng/annotations/Test" to "$runtime @interface Test {}",
            "junit/framework/TestCase" to "public abstract class TestCase {}",
            "p/Four" to "public class Four { @org.junit.Test public void t() {} }",
            "p/Runner" to "@org.junit.runner.RunWith public class Runner { }",
            "p/Three" to "public class Three extends junit.framework.TestCase { public void testIt() {} }",
            "p/Suite" to "public class Suite { public static Object suite() { return null; } }",
            "org/junit/Ignore" to "$runtime @interface Ignore {}",
            "p/Ignored" to "@org.junit.Ignore public class Ignored { }",
            "p/Ng" to "@org.testng.annotations.Test public class Ng { public void t() {} }",
        )

        assertOwn("p.Four", "p.Runner", "p.Three", "p.Suite", "p.Ignored", "p.Ng")
    }

    @Test
    fun `a class whose tests are all in nested classes gets its own JVM, inherited ones included`() {
        compile(
            "p/Outer" to "class Outer { @org.junit.jupiter.api.Nested class In { @org.junit.jupiter.api.Test void t() {} } }",
            "p/Parent" to "abstract class Parent { @org.junit.jupiter.api.Nested class In { @org.junit.jupiter.api.Test void t() {} } }",
            "p/Heir" to "class Heir extends Parent { }",
            "p/Far" to "class Far { @org.junit.jupiter.api.Nested class In extends Elsewhere { } }",
            "p/Elsewhere" to "abstract class Elsewhere { @org.junit.jupiter.api.Test void t() {} }",
        )

        assertOwn("p.Outer", "p.Heir", "p.Far")
        // Gradle's test JVM runs these with their outer class alone.
        assertShared("p.Outer\$In", "p.Parent\$In", "p.Far\$In")
    }

    @Test
    fun `a static nested test class gets its own JVM, a static nested helper does not`() {
        compile(
            "p/Outer" to """
                class Outer {
                    static class Tests { @org.junit.jupiter.api.Test void t() {} }
                    static class Config { @Deprecated Object bean() { return new Object() {}; } }
                    enum Kind { ONE }
                }
            """,
        )

        assertOwn("p.Outer\$Tests")
        assertShared("p.Outer\$Config", "p.Outer\$Kind")
    }

    @Test
    fun `helpers, interfaces and abstract classes share a JVM`() {
        compile(
            "p/Helper" to "public class Helper extends java.util.ArrayList<String> implements java.io.Serializable { static void suite(int n) {} }",
            "p/Extension" to "class Extension implements org.junit.jupiter.api.extension.BeforeEachCallback { public void beforeEach(org.junit.jupiter.api.extension.ExtensionContext c) {} }",
            "p/Sax" to "class Sax extends org.xml.sax.helpers.DefaultHandler { }",
            "p/Face" to "interface Face { void t(); }",
            "p/Half" to "abstract class Half { @org.junit.jupiter.api.Test void t() {} }",
            "p/Local" to "class Local { Object t() { class Inside { @org.junit.jupiter.api.Test void t() {} } return new Inside(); } }",
        )

        assertShared("p.Helper", "p.Extension", "p.Sax", "p.Face", "p.Half", "p.Local\$1Inside")
    }

    @Test
    fun `a class that cannot be read to its end gets its own JVM`() {
        compile(
            "p/Gone" to "class Gone { }",
            "p/Mark" to "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Mark {}",
            "p/Heir" to "class Heir extends Gone { }",
            "p/Marked" to "class Marked { @Mark void t() {} }",
            "p/Whole" to "class Whole { void t() {} }",
        )
        assertShared("p.Heir", "p.Marked", "p.Whole")
        assertTrue(File(classes, "p/Gone.class").delete())
        assertTrue(File(classes, "p/Mark.class").delete())
        val whole = File(classes, "p/Whole.class")
        whole.writeBytes(whole.readBytes().copyOf(40))

        assertOwn("p.Heir", "p.Marked", "p.Whole")
    }

    @Test
    fun `a class the class path holds in another version, or not at all, gets its own JVM`() {
        compile("p/Helper" to "class Helper { }")
        val other = File(dir, "other")
        compile("p/Helper" to "class Helper { @org.junit.jupiter.api.Test void t() {} }", into = other)

        assertTrue(mayHoldTest("p.Helper", listOf(other, classes) + junit))
        assertTrue(mayHoldTest("p.Helper", junit))
    }

    @Test
    fun `with an engine whose rules are not known, or none, only what no engine is handed shares a JVM`() {
        compile(
            "p/Helper" to "class Helper { class In { } }",
            "p/Face" to "interface Face { }",
        )
        val engine = File(dir, "engine")
        File(engine, "META-INF/services").mkdirs()
        File(engine, "META-INF/services/org.junit.platform.engine.TestEngine").writeText("# finds tests by name\ncom.example.Engine\n")

        val unknown = listOf(classes, engine) + junit
        val none = listOf(classes) + junit.filter { "engine" !in it.name }
        for (classpath in listOf(unknown, none)) {
            assertTrue(mayHoldTest("p.Helper", classpath))
            assertTrue(mayHoldTest("p.Face", classpath))
            assertFalse(mayHoldTest("p.Helper\$In", classpath))
        }
    }

    @Test
    fun `an engine named by another jar's manifest or by a module alone is seen, and a file that is no jar is passed over`() {
        compile("p/Helper" to "class Helper { }")
        fun jar(name: String, vararg entries: Pair<String, ByteArray>, classPath: String? = null) = File(dir, name).also { file ->
            val manifest = Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                classPath?.let { mainAttributes[Attributes.Name.CLASS_PATH] = it }
            }
            JarOutputStream(file.outputStream(), manifest).use { out ->
                entries.forEach { (path, bytes) ->
                    out.putNextEntry(JarEntry(path))
                    out.write(bytes)
                }
            }
        }
        jar("an engine.jar", "META-INF/services/org.junit.platform.engine.TestEngine" to "com.example.Engine\n".toByteArray())
        val names = jar("names.jar", classPath = "an%20engine.jar missing.jar")
        val module = ClassWriter(0).run {
            visit(Opcodes.V11, Opcodes.ACC_MODULE, "module-info", null, null, null)
            visitModule("example", 0, null).run {
                visitProvide("org/junit/platform/engine/TestEngine", "com/example/Engine")
                visitEnd()
            }
            visitEnd()
            jar("module.jar", "module-info.class" to toByteArray())
        }
        val library = File(dir, "native.so").apply { writeText("no archive") }

        assertTrue(mayHoldTest("p.Helper", listOf(classes, names) + junit))
        assertTrue(mayHoldTest("p.Helper", listOf(classes, module) + junit))
        assertFalse(mayHoldTest("p.Helper", listOf(classes, library) + junit))
    }

    @Test
    fun `an archive that cannot be opened is not passed over`() {
        compile("p/Helper" to "class Helper { }")
        // The end record of an archive whose directory is not where it says.
        val broken = File(dir, "broken.jar")
        broken.writeBytes("before PK\u0005\u0006".toByteArray() + ByteArray(8) + byteArrayOf(99, 0, 0, 0, 99, 0, 0, 0, 0, 0))

        assertFailsWith<ZipException> { mayHoldTest("p.Helper", listOf(classes, broken) + junit) }
    }

    @Test
    fun `a class the last map holds a test for gets its own JVM, whatever its bytes show`() {
        compile("p/Helper" to "class Helper { }")

        assertTrue(mayHoldTest("p.Helper", recorded = setOf("p.Helper")))
        assertFalse(mayHoldTest("p.Helper", recorded = setOf("p.Other")))
    }
}
