package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Attempts on a class that is new since the map was recorded. Nothing the map records names it, so
 * it leaves tests out only when no test JVM did anything that could have found it. Each attempt here
 * finds it in a way that search could miss: a name the JDK makes up, a name in serialized bytes, a
 * loader of the test's own, the compiler, or a caller compiled again to other code.
 *
 * Each proves first that a new class nothing asks for leaves the target out of the same map.
 */
class NewClassAttempts : BreakAttempt() {

    private fun main(name: String, body: String, extension: String = "java") =
        "src/main/$extension/dev/sample/$name.$extension" to "package dev.sample;\n${body.trimIndent()}\n"

    private fun test(name: String, body: String, imports: String = "", method: String = "holds") =
        "src/test/java/dev/sample/$name.java" to
            "package dev.sample;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.*;\n$imports\n" +
            "class $name {\n    @Test void $method() throws Exception {\n${body.trimIndent()}\n    }\n}\n"

    private val other = main("Other", "public class Other { public int one() { return 1; } }")
    private val first = test("A0UnrelatedTest", "assertEquals(1, new Other().one());")

    private fun select(dir: File): String {
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output
    }

    private fun result(dir: File, name: String) = passedIn(File(dir, "build/test-results/test/TEST-dev.sample.$name.xml"))

    private fun held(
        dir: File,
        target: String,
        sources: List<Pair<String, String>>,
        added: Pair<String, String>,
        script: String = minimalBuild,
        control: Boolean = true,
        fresh: Boolean = false,
        alsoRecorded: List<String> = emptyList(),
        /** The rule the target's row must record, or the kind that must force the run. */
        by: String = "shares-jvm-changed-class",
    ) {
        build(dir, "build.gradle.kts" to script, other, first, classOrderByName, *sources.toTypedArray())
        ignoreBuildOutputs(dir)
        File(dir, ".gitignore").appendText(System.lineSeparator() + ".kotlin/")
        git(dir, "init")
        commit(dir, "base")
        val recording = runner(dir, "test").run().output
        assertEquals(true, result(dir, target), recording)
        if (alsoRecorded.isNotEmpty()) runner(dir, *alsoRecorded.toTypedArray()).build()

        val harmless = File(dir, "src/main/java/dev/sample/NobodyAsks.java")
        harmless.writeText("package dev.sample;\npublic class NobodyAsks { public int two() { return 2; } }\n")
        val without = select(dir)
        if (control) assertEquals(null, result(dir, target), "a new class nothing asks for must leave $target out: $without")
        assertTrue(harmless.delete())

        File(dir, added.first).apply { parentFile.mkdirs() }.writeText(added.second)
        // As in a fresh checkout: Gradle does not compile a caller again for a class it did not name.
        if (fresh) File(dir, "build").deleteRecursively()
        val output = select(dir)
        val selected = result(dir, target)
        val (notes, rows) = decisions(File(dir, ".gradle/yoriwake"), "dev.sample.$target")
        File(dir, "build/test-results").deleteRecursively()
        val full = runner(dir, "test", "--rerun", "-Pyoriwake.disabled").run().output
        assertEquals(false, result(dir, target), "the new class must break $target when every test runs: $full")
        assertEquals(false, selected, "$target must run and fail: $output")
        assertTrue(by in forcedKinds(notes) || rows.isNotEmpty() && rows.all { by in it.second }, "held by ${forcedKinds(notes)} $rows, not by $by")
    }

    private val messages = main(
        "Messages",
        """
        public class Messages extends java.util.ListResourceBundle {
            protected Object[][] getContents() { return new Object[][] {{"hello", "Hello"}}; }
        }
        """,
    )

    private val greets = test(
        "A1BundleTest",
        """
        assertEquals("Hello", ResourceBundle.getBundle(getClass().getPackageName() + ".Messages", Locale.ITALIAN).getString("hello"));
        """,
        "import java.util.*;",
    )

    private val italian = "package dev.sample;\npublic class Messages_it extends java.util.ListResourceBundle {\n" +
        "    protected Object[][] getContents() { return new Object[][] {{\"hello\", \"Ciao\"}}; }\n}\n"

    // Track: code reading. Boundary: no class names the bundle's Italian class; the JDK makes its name up.
    @Test
    fun `a new bundle class for a language the test asked for`(@TempDir dir: File) =
        held(dir, "A1BundleTest", listOf(messages, greets), "src/main/java/dev/sample/Messages_it.java" to italian)

    // Track: code reading. Boundary: a class new in the test sources is taken for a test discovery runs.
    @Test
    fun `a new bundle class in the test sources`(@TempDir dir: File) =
        held(dir, "A1BundleTest", listOf(messages, greets), "src/test/java/dev/sample/Messages_it.java" to italian)

    private val person = main(
        "Person", "public class Person { public String getName() { return \"n\"; } public void setName(String n) {} }",
    )

    // Track: code reading. Boundary: the bean introspector looks for a class named after the bean.
    @Test
    fun `a new BeanInfo of a class the test introspects`(@TempDir dir: File) = held(
        dir, "A1BeanTest",
        listOf(
            person,
            test(
                "A1BeanTest", "assertEquals(1, java.beans.Introspector.getBeanInfo(Person.class, Object.class).getPropertyDescriptors().length);",
            ),
        ),
        main(
            "PersonBeanInfo",
            """
            public class PersonBeanInfo extends java.beans.SimpleBeanInfo {
                public java.beans.PropertyDescriptor[] getPropertyDescriptors() { return new java.beans.PropertyDescriptor[0]; }
            }
            """,
        ),
    )

    // Track: code reading. Boundary: the property editor search does the same with another name.
    @Test
    fun `a new property editor of a class the test converts`(@TempDir dir: File) = held(
        dir, "A1EditorTest",
        listOf(person, test("A1EditorTest", "assertNull(java.beans.PropertyEditorManager.findEditor(Person.class));")),
        main("PersonEditor", "public class PersonEditor extends java.beans.PropertyEditorSupport {}"),
    )

    // Track: code reading. Boundary: the name stands in bytes no search of the output reads.
    @Test
    fun `a new class named only in serialized bytes the test holds encoded`(@TempDir dir: File) {
        // A serialized dev.sample.Late without fields, serialVersionUID 1.
        val bytes = java.io.ByteArrayOutputStream().also { out ->
            java.io.DataOutputStream(out).run {
                writeShort(0xACED); writeShort(5); writeByte(0x73); writeByte(0x72)
                writeUTF("dev.sample.Late"); writeLong(1); writeByte(2); writeShort(0); writeByte(0x78); writeByte(0x70)
            }
        }.toByteArray()
        val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
        held(
            dir, "A1SerializedTest",
            listOf(
                test(
                    "A1SerializedTest",
                    """
                    byte[] bytes = java.util.Base64.getDecoder().decode("$encoded");
                    assertThrows(ClassNotFoundException.class,
                        () -> new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes)).readObject());
                    """,
                ),
            ),
            main("Late", "public class Late implements java.io.Serializable { private static final long serialVersionUID = 1; }"),
        )
    }

    // Track: code reading. Boundary: a loader without a parent finds the class in the class path's own directories.
    @Test
    fun `a new class a loader of the test's own looks for`(@TempDir dir: File) = held(
        dir, "A1LoaderTest",
        listOf(
            test(
                "A1LoaderTest",
                """
                List<URL> urls = new ArrayList<>();
                for (String entry : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) urls.add(new java.io.File(entry).toURI().toURL());
                try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), null)) {
                    assertThrows(ClassNotFoundException.class, () -> loader.loadClass(getClass().getPackageName() + "." + "La" + tail()));
                }
                """,
                "import java.net.*;\nimport java.util.*;",
            ).let { (path, text) -> path to text.replace("@Test void", "static String tail() { return \"te\"; }\n    @Test void") },
        ),
        main("Late", "public class Late {}"),
    )

    // Track: code reading. Boundary: a lookup object asks for the class without Class.forName.
    @Test
    fun `a new class a method handle lookup asks for`(@TempDir dir: File) = held(
        dir, "A1LookupTest",
        listOf(
            test(
                "A1LookupTest",
                """
                assertThrows(ClassNotFoundException.class,
                    () -> java.lang.invoke.MethodHandles.lookup().findClass(String.join(".", "dev", "sample", new StringBuilder("etaL").reverse())));
                """,
            ),
        ),
        main("Late", "public class Late {}"),
    )

    // Track: code reading. Boundary: javac finds the class by listing the class path, not by loading it.
    @Test
    fun `a new class the compiler a test runs would find`(@TempDir dir: File) = held(
        dir, "A1CompilerTest",
        listOf(
            test(
                "A1CompilerTest",
                """
                JavaFileObject unit = new SimpleJavaFileObject(java.net.URI.create("string:///X.java"), JavaFileObject.Kind.SOURCE) {
                    @Override public CharSequence getCharContent(boolean ignore) { return "class X { dev.sample.La" + "te".trim() + " field; }"; }
                };
                Path out = Files.createTempDirectory("out");
                assertFalse(ToolProvider.getSystemJavaCompiler().getTask(new java.io.StringWriter(), null, d -> {},
                    List.of("-proc:none", "-d", out.toString(), "-cp", System.getProperty("java.class.path")), null, List.of(unit)).call());
                """,
                "import java.nio.file.*;\nimport java.util.*;\nimport javax.tools.*;",
            ),
        ),
        main("Late", "public class Late {}"),
        // The compiler lists every directory, so no new class may leave this test out.
        control = false,
        by = "no-coverage-for-changed",
    )

    // Track: code reading. Boundary: the caller's source is as it was, and compiles to a call of the new class.
    @Test
    fun `a new class of the package that hides one a wildcard import named`(@TempDir dir: File) = held(
        dir, "A1ShadowTest",
        listOf(
            "src/main/java/dev/sample/tool/Joiner.java" to
                "package dev.sample.tool;\npublic class Joiner { public String join(String a, String b) { return a + b; } }\n",
            "src/main/java/dev/sample/Names.java" to
                "package dev.sample;\nimport dev.sample.tool.*;\npublic class Names { public String full() { return new Joiner().join(\"a\", \"b\"); } }\n",
            test("A1ShadowTest", "assertEquals(\"ab\", new Names().full());"),
        ),
        main("Joiner", "public class Joiner { public String join(String a, String b) { return b + a; } }"),
        fresh = true,
        by = "no-coverage-for-changed",
    )

    // Track: code reading. Boundary: the test's own class is the one compiled again.
    @Test
    fun `a new class of the package that hides one the test itself imports by wildcard`(@TempDir dir: File) = held(
        dir, "A1ShadowedTest",
        listOf(
            "src/main/java/dev/sample/tool/Joiner.java" to
                "package dev.sample.tool;\npublic class Joiner { public String join(String a, String b) { return a + b; } }\n",
            test("A1ShadowedTest", "assertEquals(\"ab\", new Joiner().join(\"a\", \"b\"));", "import dev.sample.tool.*;"),
        ),
        main("Joiner", "public class Joiner { public String join(String a, String b) { return b + a; } }"),
        fresh = true,
        by = "no-coverage-for-changed",
    )

    // Track: code reading. Boundary: the new class takes the place of a library's of the same name.
    @Test
    fun `a new class that hides a library's class the test asks for by a made-up name`(@TempDir dir: File) = held(
        dir, "A1LibraryTest",
        listOf(
            "src/main/java/org/opentest4j/Beside.java" to "package org.opentest4j;\npublic class Beside { public int one() { return 1; } }\n",
            test(
                "A1LibraryTest",
                """
                assertEquals(1, new org.opentest4j.Beside().one());
                Class<?> type = Class.forName("org.opentest4j." + new StringBuilder("reppar" + "WeulaV").reverse());
                assertTrue(type.getMethods().length > 10, type.toString());
                """,
            ),
        ),
        "src/main/java/org/opentest4j/ValueWrapper.java" to "package org.opentest4j;\npublic class ValueWrapper { }\n",
    )

    // Track: code reading. Boundary: a package's annotations lie in a class of a fixed name.
    @Test
    fun `a new package-info whose annotation the test asks for`(@TempDir dir: File) = held(
        dir, "A1PackageTest",
        listOf(test("A1PackageTest", "assertEquals(0, Other.class.getPackage().getAnnotations().length);")),
        "src/main/java/dev/sample/package-info.java" to "@Deprecated\npackage dev.sample;\n",
    )

    // Track: code reading. Boundary: a Kotlin caller whose source is as it was takes the closer overload.
    @Test
    fun `a new Kotlin file whose function is a closer match for a call`(@TempDir dir: File) = held(
        dir, "A1OverloadTest",
        listOf(
            "src/main/kotlin/dev/sample/Wide.kt" to "package dev.sample\n\nfun label(value: Any): String = \"any\"\n",
            "src/main/kotlin/dev/sample/Caller.kt" to "package dev.sample\n\nclass Caller { fun text(): String = label(\"x\") }\n",
            test("A1OverloadTest", "assertEquals(\"any\", new Caller().text());"),
        ),
        "src/main/kotlin/dev/sample/Narrow.kt" to "package dev.sample\n\nfun label(value: String): String = \"string\"\n",
        script = kotlinBuild,
        by = "no-coverage-for-changed",
    )

    // Track: code reading. Boundary: the second change meets the first one's configuration and its up-to-date task.
    @Test
    fun `a new class that breaks the test after one that did not, from the same configuration-cache entry`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, other, first, classOrderByName, messages, greets)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "base")
        runner(dir, "test", "--configuration-cache").build()
        fun selecting() = runner(dir, "test", "--configuration-cache", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output
        File(dir, "src/main/java/dev/sample/NobodyAsks.java").writeText("package dev.sample;\npublic class NobodyAsks {}\n")
        File(dir, "build/test-results").deleteRecursively()
        val without = selecting()
        assertEquals(null, result(dir, "A1BundleTest"), without)
        File(dir, "src/main/java/dev/sample/Messages_it.java").writeText(italian)

        val output = selecting()

        assertEquals(false, result(dir, "A1BundleTest"), output)
    }

    // Track: code reading. Boundary: the search is in one test JVM of several, the first of which asks for nothing.
    @Test
    fun `a new bundle class where each test class has a JVM of its own`(@TempDir dir: File) = held(
        dir, "A1BundleTest", listOf(messages, greets), "src/main/java/dev/sample/Messages_it.java" to italian,
        script = minimalBuild.replace("useJUnitPlatform()", "useJUnitPlatform(); forkEvery = 1; maxParallelForks = 2"),
    )

    // Track: code reading. Boundary: a later recording of one named test must keep what the other tests asked for.
    @Test
    fun `a new bundle class after a recording of another test alone`(@TempDir dir: File) = held(
        dir, "A1BundleTest", listOf(messages, greets), "src/main/java/dev/sample/Messages_it.java" to italian,
        alsoRecorded = listOf("test", "--tests", "*A0UnrelatedTest"),
    )

    // Track: code reading. Boundary: the class is added to a sibling's jar, not to a directory of this module.
    @Test
    fun `a new bundle class in a sibling module the test uses`(@TempDir dir: File) = held(
        dir, "A1BundleTest",
        listOf(
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"lib\")\n",
            "lib/build.gradle.kts" to "plugins { `java-library` }\n",
            "lib/" + messages.first to messages.second,
            greets,
        ),
        "lib/src/main/java/dev/sample/Messages_it.java" to italian,
        script = minimalBuild.replace("dependencies {", "dependencies {\n    implementation(project(\":lib\"))"),
    )
}
