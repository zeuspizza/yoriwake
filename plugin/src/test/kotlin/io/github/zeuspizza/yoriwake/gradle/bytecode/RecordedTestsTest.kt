package io.github.zeuspizza.yoriwake.gradle.bytecode

import java.io.File
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Which test classes hold a test the map has no row of, which a selecting run then runs. */
class RecordedTestsTest {

    @TempDir
    lateinit var dir: File

    private val classes get() = File(dir, "classes")

    private fun jarOf(vararg names: String) = names.map { File(Class.forName(it).protectionDomain.codeSource.location.toURI()) }

    private val junit = jarOf(
        "org.junit.jupiter.api.Test", "org.junit.jupiter.engine.JupiterTestEngine", "org.junit.jupiter.params.ParameterizedTest",
        "org.junit.platform.commons.annotation.Testable",
    )

    private fun compile(vararg sources: Pair<String, String>) {
        val files = sources.map { (name, text) ->
            File(dir, "src/${name.replace('.', '/')}.java").apply {
                parentFile.mkdirs()
                writeText("package ${name.substringBeforeLast('.')};\nimport org.junit.jupiter.api.*;\n$text")
            }
        }
        classes.mkdirs()
        val arguments = listOf("-d", classes.path, "-cp", (junit + classes).joinToString(File.pathSeparator), "-proc:none") + files.map(File::getPath)
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *arguments.toTypedArray()))
    }

    private fun unrecorded(vararg ids: String, classpath: List<File> = junit) =
        missing(ids.map { "[engine:junit-jupiter]/$it" }, classpath)

    private fun missing(ids: List<String>, classpath: List<File> = junit) =
        TestHolders(listOf(classes) + classpath, emptySet()).use { RecordedTests.unrecorded(listOf(classes), it, ids) }

    @Test
    fun `a class whose every test has a row is recorded, a helper needs none`() {
        compile(
            "p.A" to "class A { @Test void one() {} @Test void two(TestInfo i) {} void helper() {} @BeforeEach void before() {} }",
            "p.Helper" to "class Helper { static void check() {} Runnable r = new Runnable() { public void run() {} }; }",
            "p.Base" to "abstract class Base { @Test void inherited() {} }",
        )
        assertNull(unrecorded("[class:p.A]/[method:one()]", "[class:p.A]/[method:two(org.junit.jupiter.api.TestInfo)]"))
        assertEquals("p.A", unrecorded("[class:p.A]/[method:one()]"))
        assertEquals("p.A", unrecorded("[class:p.B]/[method:one()]", "[class:p.B]/[method:two()]"), "another class's")
    }

    @Test
    fun `each overload, each inherited test and each template needs a row of its own`() {
        compile(
            "p.Base" to "abstract class Base { @Test void inherited() {} @Test public void overridden() {} }",
            "p.Role" to "interface Role { @Test default void ofRole() {} }",
            "p.A" to "class A extends Base implements Role { @Test public void overridden() {} @Test void one() {} @Test void two(int[] a, String[][] b) {} @Test void one(TestInfo i) {} " +
                "@RepeatedTest(2) void again() {} @TestFactory Object made() { return null; } @org.junit.jupiter.params.ParameterizedTest void each(int n) {} }",
        )
        val all = listOf(
            "[method:inherited()]", "[method:overridden()]", "[method:ofRole()]", "[method:one()]", "[method:one(org.junit.jupiter.api.TestInfo)]", "[method:two([I, [[Ljava.lang.String;)]",
            "[test-template:again()]/[test-template-invocation:#1]", "[test-factory:made()]/[dynamic-test:#1]", "[test-template:each(int)]/[test-template-invocation:#1]",
        ).map { "[class:p.A]/$it" }
        assertNull(unrecorded(*all.toTypedArray()))
        all.forEach { one -> assertEquals("p.A", unrecorded(*(all - one).toTypedArray()), one) }
    }

    @Test
    fun `a package-private test of a class in another package is not the one a method of its name overrides`() {
        compile(
            "q.Base" to "public abstract class Base { @Test void same() {} }",
            "p.A" to "class A extends q.Base { @Test void same() {} }",
        )
        assertEquals("p.A", unrecorded("[class:p.A]/[method:same()]"))
    }

    /** The compiler gives the class a method of the same name that calls the other, with its annotations. */
    @Test
    fun `a test inherited through a method the compiler made needs a row`() {
        compile(
            "p.Base" to "abstract class Base { @Test public void inherited() {} }",
            "p.A" to "public class A extends Base { @Test void own() {} }",
        )
        assertEquals("p.A", unrecorded("[class:p.A]/[method:own()]"))
        assertNull(unrecorded("[class:p.A]/[method:own()]", "[class:p.A]/[method:inherited()]"))
    }

    @Test
    fun `a test inherited beside an interface that names its method needs a row`() {
        compile(
            "p.Base" to "public abstract class Base { @Test public void named() {} }",
            "p.Mid" to "public abstract class Mid extends Base {}",
            "p.Naming" to "public interface Naming { void named(); }",
            "p.A" to "public class A extends Mid implements Naming { @Test void own() {} }",
        )
        assertEquals("p.A", unrecorded("[class:p.A]/[method:own()]"))
    }

    @Test
    fun `a nested class's tests need rows, inherited ones too, under either of the names JUnit gives them`() {
        compile(
            "p.Base" to "abstract class Base { @Nested class Inner { @Test void deep() {} } }",
            "p.A" to "class A extends Base { @Nested class Own { @Test void own() {} @Nested class More { @Test void more() {} } } class Plain { @Test void never() {} } }",
        )
        val own = arrayOf("[class:p.A]/[nested-class:Own]/[method:own()]", "[class:p.A]/[nested-class:Own]/[nested-class:More]/[method:more()]")
        assertNull(unrecorded(*own, "[class:p.A]/[nested-class:Inner]/[method:deep()]"))
        assertNull(unrecorded(*own, "[class:p.A]/[fq-nested-class:p.Base\$Inner]/[method:deep()]"))
        assertEquals("p.A", unrecorded(*own))
        assertEquals("p.A", unrecorded(own[0], "[class:p.A]/[nested-class:Inner]/[method:deep()]"))
    }

    /** What its class sets up runs all the same, and a switch of Jupiter's turns it on. */
    @Test
    fun `a disabled test needs a row, as one a condition skips does`() {
        compile(
            "p.A" to "class A { @BeforeAll static void up() {} @Disabled @Test void off() {} @Test void on() {} }",
            "p.B" to "@Disabled class B { @Test void off() {} }",
        )
        val all = listOf("[class:p.A]/[method:on()]", "[class:p.A]/[method:off()]", "[class:p.B]/[method:off()]")
        assertNull(unrecorded(*all.toTypedArray()))
        assertEquals("p.A", unrecorded(all[0], all[2]))
        assertEquals("p.B", unrecorded(all[0], all[1]))
    }

    private val launcher = jarOf("org.junit.platform.launcher.TestExecutionListener", "org.junit.platform.engine.TestEngine")

    private fun runsUnstarted(classpath: List<File> = junit + launcher) = (listOf(classes) + classpath).let { files ->
        TestHolders(files, emptySet()).use { it.runsUnstarted(assertNotNull(QueryScan.declared(files)).junits) }
    }

    @Test
    fun `what the class path registers to run beside the tests is found, JUnit's own is not`() {
        compile("p.A" to "class A { }")
        assertNull(runsUnstarted())
        val services = File(classes, "META-INF/services").apply { mkdirs() }
        (JUnitTypes.REFUSED_SERVICES + JUnitTypes.REFUSED_JDK_SERVICES).forEach { service ->
            val file = File(services, service).apply { writeText("# ours\ndev.Own\n") }
            assertEquals("dev.Own runs as a $service", runsUnstarted())
            file.writeText("org.junit.platform.Own\n")
            assertNull(runsUnstarted(), service)
            // A package under org.junit is not JUnit's for that.
            file.writeText("org.junit.acme.Own\n")
            assertEquals("org.junit.acme.Own runs as a $service", runsUnstarted())
            file.delete()
        }
    }

    /** A JVM reads classes from any archive on its class path; the scan for tags and types from those named as one. */
    @Test
    fun `an archive whose classes were not looked at, and a JUnit that is not known, are told`() {
        compile("p.A" to "class A { }")
        val archive = File(dir, "classes.bin")
        java.util.jar.JarOutputStream(archive.outputStream()).use { it.putNextEntry(java.util.jar.JarEntry("a.txt")) }
        assertEquals("classes.bin is an archive whose classes were not looked at", runsUnstarted(junit + launcher + archive))
        assertNull(runsUnstarted(junit + launcher + File(dir, "a.so").apply { writeText("no archive") }))
        assertEquals("no junit-platform-launcher on its classpath says its version", TestHolders((junit + launcher).filterNot { "launcher" in it.name }, emptySet()).use { it.isNoKnownJUnit() })
        assertNull(TestHolders(junit + launcher, emptySet()).use { it.isNoKnownJUnit() })
    }

    /** The JVM loads the first copy, whichever jar says what it is. */
    @Test
    fun `classes in JUnit's packages that do not say which JUnit they are are told`() {
        compile("p.A" to "class A { }")
        val unnamed = File(dir, "fat.jar")
        fun pack(path: String) = java.util.jar.JarOutputStream(unnamed.outputStream()).use {
            it.putNextEntry(java.util.jar.JarEntry(path))
            it.write(File(classes, "p/A.class").readBytes())
        }
        listOf("org/junit/jupiter/engine/Any.class", "META-INF/versions/11/org/junit/platform/Any.class").forEach {
            pack(it)
            assertEquals("fat.jar holds classes in JUnit's packages and does not say which JUnit it is", runsUnstarted(listOf(unnamed) + junit + launcher), it)
        }
        pack("org/junit/Any.class")
        assertNull(runsUnstarted(listOf(unnamed) + junit + launcher), "JUnit 4 has that package")
        File(classes, "org/junit/platform").mkdirs()
        File(classes, "p/A.class").copyTo(File(classes, "org/junit/platform/Any.class"))
        assertEquals("classes holds classes in JUnit's packages and does not say which JUnit it is", runsUnstarted())
    }

    @Test
    fun `a class JUnit calls though no test starts is found wherever the class path holds it`() {
        compile(
            "p.Uses" to "@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class) @TestMethodOrder(MethodOrderer.MethodName.class) class Uses { @Test void a() {} }",
        )
        fun found(at: File = classes) = QueryScan.declared(listOf(at) + junit)?.unstarted
        assertNull(found())
        val types = mapOf(
            "Names" to "extends DisplayNameGenerator.Standard", "Order" to "extends MethodOrderer.Random",
            "Classes" to "implements ClassOrderer { public void orderClasses(ClassOrdererContext c) {} }",
        )
        compile("org.junit.acme.Names" to "public class Names extends DisplayNameGenerator.Standard {}")
        assertEquals("org/junit/acme/Names", found(), "no package of JUnit's")
        File(classes, "org/junit/acme/Names.class").delete()
        types.forEach { (name, head) ->
            compile("p.$name" to "public class $name $head" + if ('{' in head) "" else " {}")
            assertEquals("p/$name", found())
            File(classes, "p/$name.class").delete()
        }
        File(classes, "p/Torn.class").writeText("org/junit/jupiter/api/MethodOrderer")
        assertEquals(emptySet(), QueryScan.dependsOnGlobs(listOf(classes)), "the tags are read all the same")
        assertEquals("a class that cannot be read", found())
        File(classes, "p/Torn.class").delete()
        compile("p.Names" to "public class Names extends DisplayNameGenerator.Standard {}")
        val jar = File(dir, "own.jar")
        java.util.jar.JarOutputStream(jar.outputStream()).use {
            it.putNextEntry(java.util.jar.JarEntry("p/Names.class"))
            it.write(File(classes, "p/Names.class").readBytes())
        }
        assertEquals("p/Names", found(jar))
    }

    /** To read such an annotation is to initialise the enum, and JUnit reads each before it knows which tests run. */
    @Test
    fun `a test class whose annotations name an enum of the build's own is never told recorded`() {
        val enum = "p.Level" to "enum Level { HIGH; static { System.nanoTime(); } }"
        val mark = "p.Mark" to "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Mark { Level value() default Level.HIGH; }"
        val one = "[class:p.A]/[method:one()]"
        compile(enum, mark, "p.A" to "class A { @Test void one() {} }")
        assertNull(unrecorded(one))
        compile(enum, mark, "p.A" to "class A { @Test @Mark(Level.HIGH) void one() {} }")
        assertEquals("p.A", unrecorded(one), "named")
        compile(enum, mark, "p.A" to "@Mark class A { @Test void one() {} }")
        assertEquals("p.A", unrecorded(one), "by default")
        // JUnit reads those of an abstract class, and of each class in another, before it knows that it holds no test.
        val test = "class A { @Test void one() {} BESIDE }"
        mapOf(
            "on a static member" to listOf("p.A" to test.replace("BESIDE", "@Mark static class B {}")),
            "on an inner member" to listOf("p.A" to test.replace("BESIDE", "@Mark class B {}")),
            "on an abstract class" to listOf("p.A" to test.replace("BESIDE", ""), "p.C" to "@Mark abstract class C {}"),
            "on a supertype" to listOf("p.A" to test.replace("BESIDE", "").replace("class A", "class A extends C"), "p.C" to "@Mark abstract class C {}"),
            "held by another annotation" to listOf(
                "p.A" to "@Around(@Mark) " + test.replace("BESIDE", ""),
                "p.Around" to "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Around { Mark value(); }",
            ),
        ).forEach { (where, classes) ->
            this.classes.deleteRecursively()
            compile(enum, mark, *classes.toTypedArray())
            assertNotNull(unrecorded(one), where)
        }
        compile(enum, mark, "p.A" to "@TestInstance(TestInstance.Lifecycle.PER_CLASS) class A { @Test void one() {} }")
        assertNull(unrecorded(one), "one of JUnit's")
    }

    @Test
    fun `the files a jar's manifest names are among those of the class path`() {
        classes.mkdirs()
        val behind = File(dir, "lib/behind.jar").apply { parentFile.mkdirs() }
        java.util.jar.JarOutputStream(behind.outputStream()).use { it.putNextEntry(java.util.jar.JarEntry("a.txt")) }
        val manifest = java.util.jar.Manifest().apply {
            mainAttributes[java.util.jar.Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[java.util.jar.Attributes.Name.CLASS_PATH] = "behind.jar"
        }
        val front = File(dir, "lib/front.jar")
        java.util.jar.JarOutputStream(front.outputStream(), manifest).close()
        assertEquals(setOf("front.jar", "behind.jar"), TestHolders(listOf(front), emptySet()).use { held -> held.files.map { it.name }.toSet() })
    }

    @Test
    fun `what only an engine's own run finds is never told recorded`() {
        compile("p.A" to "class A { @Test void one() {} }")
        val one = "[engine:junit-jupiter]/[class:p.A]/[method:one()]"
        fun of(vararg ids: String, classpath: List<File> = junit) = missing(ids.toList(), classpath)
        assertNull(of(one, "class-level work"))
        assertNotNull(of(one, "[engine:junit-vintage]/[runner:p.S]/[test:t(p.S)]"))
        assertNotNull(of(one, "[engine:junit-jupiter]/[class-template:p.T]/[class-template-invocation:#1]/[method:t()]"))
        assertNotNull(of(one, "[engine:junit-platform-suite]/[suite:p.S]/[engine:junit-jupiter]/[class:p.A]/[method:one()]"))
        assertEquals("p.A", of(one, classpath = junit.filterNot { "engine" in it.name }), "no engine to be seen")
        File(classes, "META-INF/services").mkdirs()
        File(classes, "META-INF/services/org.junit.platform.engine.TestEngine").writeText("dev.OwnEngine\n")
        assertEquals("p.A", of(one), "an engine whose rules are not known")
    }

    @Test
    fun `a JUnit 3 suite, a test class of its own kind and a class that cannot be read count as unrecorded`() {
        val shapes = listOf(
            "class A { public static Object suite() { return null; } }",
            "@org.junit.platform.commons.annotation.Testable class A { }",
            "@org.junit.runner.RunWith(Object.class) class A { }",
        )
        File(dir, "src/org/junit/runner").mkdirs()
        for (shape in shapes) {
            File(classes, "p").deleteRecursively()
            val runWith = "org.junit.runner.RunWith" to "@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface RunWith { Class<?> value(); }"
            compile(runWith, "p.A" to shape)
            assertEquals("p.A", unrecorded(), shape)
        }
        File(classes, "p/A.class").writeText("no class")
        assertEquals("p.A", unrecorded())
    }
}
