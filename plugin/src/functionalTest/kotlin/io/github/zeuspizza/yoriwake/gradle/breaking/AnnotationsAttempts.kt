package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertTrue

/**
 * Attempts on annotations. A framework's scan, condition or qualifier reads a class's annotations
 * without executing it, so coverage holds no edge: a changed annotation selects the tests whose
 * JVM loaded the class or read its class file, a new annotated class forces, and a new test class
 * this task runs that declares a test is exempt because its own tests run anyway.
 */
class AnnotationsAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    private fun testClass(name: String, body: String, annotations: String = "") = source(
        "src/test/java/dev/sample/$name.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        $annotations
        class $name { $body }
        """,
    )

    private val level = source(
        "src/main/java/dev/sample/Level.java",
        """
        package dev.sample;
        import java.lang.annotation.*;
        @Retention(RetentionPolicy.RUNTIME)
        @Target({ElementType.PACKAGE, ElementType.TYPE})
        public @interface Level { int value(); }
        """,
    )

    private val third = source("src/main/java/dev/sample/Third.java", "package dev.sample;\npublic class Third { public int three() { return 3; } }")
    private val thirdTest = testClass("A3ThirdTest", "@Test void three() { assertEquals(3, new Third().three()); }")

    /** Each test class in its own JVM, so a window one opens reaches no other. */
    private val forkingBuild = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        "tasks.test { useJUnitPlatform(); forkEvery = 1 }",
    )

    // Track: code reading. Boundary: the classes judged for a changed file are the ones its name
    // compiles to. A `package-info.java` declares no type, yet compiles to `package-info.class`,
    // and a framework reads a package's annotations without executing anything: no test can hold
    // coverage of a class with no code. The read loads `package-info`, which dates the change in the
    // JVM that read it; each test class runs in its own JVM, so the others are left out.
    @Test
    fun `a changed package annotation selects the tests from the first that read it`(@TempDir dir: File) {
        val packageInfo = source("src/main/java/dev/sample/package-info.java", "@Level(3)\npackage dev.sample;")
        val target = testClass(
            "A1PackageTest",
            "@Test void level() { assertEquals(3, Alpha.class.getPackage().getAnnotation(Level.class).value()); }",
        )
        val result = attempt(
            dir, "dev.sample.A1PackageTest", Aim.Row("shares-jvm-changed-class"),
            listOf(level, packageInfo, oneClass, oneTest, target, third, thirdTest, classOrderByName),
            buildScript = forkingBuild,
        ) { File(it, packageInfo.first).writeText("@Level(4)\npackage dev.sample;") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a class the annotation table lacks is new, and forces only if
    // it carries an annotation someone wrote. The new class here carries one only as a type use on
    // a field, the kind a nullness checker or a binding library reads.
    @Test
    fun `a new nested class whose only annotation is a type use forces`(@TempDir dir: File) {
        val nullable = source(
            "src/main/java/dev/sample/Nullable.java",
            """
            package dev.sample;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.TYPE_USE)
            public @interface Nullable { }
            """,
        )
        val service = source("src/main/java/dev/sample/Service.java", "package dev.sample;\npublic class Service { public int twice(int n) { return n * 2; } }")
        val target = testClass("A1ShapeTest", "@Test void noNestedTypes() { assertEquals(0, Service.class.getDeclaredClasses().length); }")
        val result = attempt(
            dir, "dev.sample.A1ShapeTest", Aim.Forced("annotations-unrecorded"),
            listOf(nullable, service, target, third, thirdTest, classOrderByName),
        ) {
            File(it, service.first).writeText(
                "package dev.sample;\npublic class Service { public int twice(int n) { return n * 2; } " +
                    "static class Extra { @Nullable String name; } }",
            )
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a changed class only in the test output is spared the force
    // for a class the map never recorded, because discovery runs it; that holds only for a class
    // the absence rule could vouch for. An annotated helper that declares no test, which nothing
    // executes, is not one, and its body-only change keeps its annotations identical. The test that
    // reads its class file dates it; each test class runs in its own JVM, so the others are left out.
    @Test
    fun `a body change to an annotated test helper nothing executes selects the tests whose JVM read it`(
        @TempDir dir: File,
    ) {
        val helper = source(
            "src/test/java/dev/sample/TestConfig.java",
            """
            package dev.sample;
            @Level(1)
            class TestConfig { String greeting() { return "hello"; } }
            """,
        )
        val target = testClass(
            "A1ConfigTest",
            """
            @Test void greetsHello() throws Exception {
                try (java.io.InputStream in = getClass().getClassLoader().getResourceAsStream("dev/sample/TestConfig.class")) {
                    assertTrue(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1).contains("hello"));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1ConfigTest", Aim.Row("shares-jvm-changed-class"),
            listOf(level, helper, target, third, thirdTest, classOrderByName),
            buildScript = forkingBuild,
        ) { File(it, helper.first).writeText(helper.second.replace("\"hello\"", "\"howdy\"")) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: annotations inside method bodies are left out of the annotation
    // digest, since no reflective read reaches them. A change that adds a type annotation on a cast
    // and edits the body must still narrow to the test that executes the body.
    @Test
    fun `a type annotation added inside a method body narrows to the test that executes it`(@TempDir dir: File) {
        val tag = source(
            "src/main/java/dev/sample/Tag.java",
            """
            package dev.sample;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.TYPE_USE)
            public @interface Tag { }
            """,
        )
        val service = source(
            "src/main/java/dev/sample/Service.java",
            "package dev.sample;\n@Level(1)\npublic class Service { public int twice(int n) { Object o = n; return ((Integer) o) * 2; } }",
        )
        val target = testClass("A1ServiceTest", "@Test void doubles() { assertEquals(2, new Service().twice(1)); }")
        val result = attempt(
            dir, "dev.sample.A1ServiceTest", Aim.Row("reaches-change"),
            listOf(level, tag, service, target, third, thirdTest),
            buildScript = forkingBuild,
        ) {
            File(it, service.first).writeText(service.second.replace("((Integer) o) * 2", "((@Tag Integer) o) * 2 + 1"))
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a test class this task runs that declares a test is exempt
    // from the annotation refusal, on the ground that its own tests run anyway; when nothing else
    // names it, the shared-JVM rule dates it by a lookup, a copy, a file read or an execution from
    // another test class, and by its own first test. Another test that reads its annotations through
    // a Class object the class left in shared state does none of the others, and depends on the
    // annotation alone. Discovery loads the edited class before a JVM's first test, so an unrelated
    // test is given a JVM of its own, where it is left out: a second source set's classes are scanned
    // after the test set's, and three classes to a JVM end the first JVM before them.
    @Test
    fun `a test that reads another test class's annotation through shared state is held by the change`(
        @TempDir dir: File,
    ) {
        val seen = source(
            "src/test/java/dev/sample/Seen.java",
            "package dev.sample;\nfinal class Seen { static final java.util.List<Class<?>> CLASSES = new java.util.ArrayList<>(); }",
        )
        val levelled = testClass(
            "A1LevelledTest",
            "@Test void registers() { Seen.CLASSES.add(getClass()); assertEquals(2, new Alpha().twice(1)); }",
            annotations = "@Level(3)",
        )
        val auditor = testClass(
            "A2AuditTest",
            """
            @Test void everyRegisteredClassIsLevelThree() {
                for (Class<?> c : Seen.CLASSES) assertEquals(3, c.getAnnotation(Level.class).value());
            }
            """,
        )
        val apartTest = thirdTest.first.replace("src/test/", "src/apart/") to thirdTest.second
        val apartBuild = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            """
            val apart = sourceSets.create("apart") {
                compileClasspath += sourceSets.main.get().output
                runtimeClasspath += sourceSets.main.get().output
            }
            configurations["apartImplementation"].extendsFrom(configurations.testImplementation.get())
            configurations["apartRuntimeOnly"].extendsFrom(configurations.testRuntimeOnly.get())
            tasks.test {
                useJUnitPlatform()
                testClassesDirs += apart.output.classesDirs
                classpath += apart.output
                forkEvery = 3
            }
            """.trimIndent(),
        )
        val result = attempt(
            dir, "dev.sample.A2AuditTest", Aim.Row("shares-jvm-changed-class"),
            listOf(level, oneClass, seen, levelled, auditor, third, apartTest, classOrderByName),
            buildScript = apartBuild,
        ) { File(it, levelled.first).writeText(levelled.second.replace("@Level(3)", "@Level(4)")) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /** As [thirdTest], but first by name. */
    private val firstTest = testClass("A0ThirdTest", "@Test void three() { assertEquals(3, new Third().three()); }")

    // Track: code reading. Boundary: a class the annotation table lacks forces only when it carries
    // an annotation someone wrote; an annotation interface's element default counts as one. The new
    // class here is a nested annotation type with no annotation of its own (no `@Retention`, no
    // `@Target`), only a default value, which reflection reads whatever the retention.
    @Test
    fun `a new nested annotation type carrying only an element default forces`(@TempDir dir: File) {
        val roles = source(
            "src/main/java/dev/sample/Roles.java",
            "package dev.sample;\npublic class Roles { public String admin() { return \"admin\"; } }",
        )
        val target = testClass(
            "A1RolesTest",
            """
            @Test void noNestedDefaultIsAdmin() throws Exception {
                assertEquals("admin", new Roles().admin());
                for (Class<?> c : Roles.class.getDeclaredClasses()) {
                    if (c.isAnnotation()) assertNotEquals("admin", c.getMethod("value").getDefaultValue());
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1RolesTest", Aim.Forced("annotations-unrecorded"),
            listOf(roles, target, third, thirdTest, classOrderByName),
        ) {
            File(it, roles.first).writeText(
                roles.second.replace("public class Roles {", "public class Roles { public @interface Role { String value() default \"admin\"; }"),
            )
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: an edited test class's own known tests run, matched by their
    // ids; the engine builds an id from the annotation that declares the test. Turning `@Test` into
    // `@RepeatedTest(1)` moves the target to a template id the map never held, so neither its
    // coverage nor its class's own known tests name it: only its absence from the map runs it.
    @Test
    fun `a test whose declaring annotation changes runs as not in the map`(@TempDir dir: File) {
        val target = source(
            "src/test/java/dev/sample/A1RepeatTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.TestInfo;
            import static org.junit.jupiter.api.Assertions.*;
            class A1RepeatTest {
                @Test void once(TestInfo info) { assertFalse(info.getDisplayName().startsWith("repetition")); }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1RepeatTest", Aim.Row("not-in-map"),
            listOf(target, third, firstTest, thirdTest),
            buildScript = forkingBuild,
        ) {
            File(it, target.first).writeText(
                target.second.replace("@Test void once", "@org.junit.jupiter.api.RepeatedTest(1) void once"),
            )
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a changed annotation on a class the map holds never forces, on
    // the ground that an annotation acts only through a class someone loaded or a class file someone
    // read, both recorded per test. The target never names the changed interface: the JVM loads it
    // as a superinterface of the class the test constructs, and the test reaches it through
    // `getInterfaces()`. That implicit load must date it.
    @Test
    fun `an annotation on a superinterface the JVM loads implicitly is held by that load`(@TempDir dir: File) {
        val marker = source(
            "src/main/java/dev/sample/Marker.java",
            // The nested class keeps the file a class source: a file of only an interface could be
            // nothing but constants, which no class prefix stands for.
            "package dev.sample;\n@Level(3)\npublic interface Marker {\n" +
                "    default int weight() { return Weights.one(); }\n" +
                "    final class Weights { static int one() { return 1; } }\n}",
        )
        val impl = source(
            "src/main/java/dev/sample/Impl.java",
            "package dev.sample;\npublic class Impl implements Marker { public String name() { return \"impl\"; } }",
        )
        val target = testClass(
            "A1ImplTest",
            """
            @Test void levelIsThree() {
                assertEquals("impl", new Impl().name());
                assertEquals(3, Impl.class.getInterfaces()[0].getAnnotation(Level.class).value());
            }
            """,
        )
        val weightTest = testClass("A2WeightTest", "@Test void weight() { assertEquals(1, new Impl().weight()); }")
        val result = attempt(
            dir, "dev.sample.A1ImplTest", Aim.Row("shares-jvm-changed-class"),
            listOf(level, marker, impl, target, weightTest, third, firstTest),
            buildScript = forkingBuild,
        ) { File(it, marker.first).writeText(marker.second.replace("@Level(3)", "@Level(4)")) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /** `Kept` carries an annotation of the class file only, and no test runs it: [reader] looks at its class file. */
    private fun keptInTheClassFile(dir: File, reader: String): Result = attempt(
        dir, "dev.sample.A1ReaderTest", Aim.Row("shares-jvm-changed-class"),
        listOf(
            source("src/main/java/dev/sample/Internal.java", "package dev.sample;\npublic @interface Internal {}"),
            source("src/main/java/dev/sample/Kept.java", "package dev.sample;\n@Internal public class Kept { public int two() { return 2; } }"),
            source("src/test/java/dev/sample/A0FirstTest.java", "package dev.sample;\nclass A0FirstTest { @org.junit.jupiter.api.Test void runs() {} }"),
            source(
                "src/test/java/dev/sample/A1ReaderTest.java",
                "package dev.sample;\nimport java.nio.ByteBuffer;\nimport java.nio.channels.*;\nimport java.nio.file.*;\nclass A1ReaderTest { @org.junit.jupiter.api.Test void plain() throws Exception {\n" +
                    "Path file = Path.of(\"build/classes/java/main/dev/sample/Kept.class\");\nbyte[] bytes;\n" + reader +
                    "\norg.junit.jupiter.api.Assertions.assertFalse(new String(bytes, \"ISO-8859-1\").contains(\"strict\")); } }",
            ),
            classOrderByName,
        ),
        buildScript = forkingBuild,
    ) {
        File(it, "src/main/java/dev/sample/Kept.java").run { writeText(readText().replace("public int two()", "public int strict() { return 3; } public int two()")) }
    }

    // Track: code reading. Boundary: the edit passes unless the class file was read, and this read goes through no stream.
    @Test
    fun `a class file read through an asynchronous channel runs its reader`(@TempDir dir: File) {
        val result = keptInTheClassFile(
            dir, "try (var channel = AsynchronousFileChannel.open(file)) { var buffer = ByteBuffer.allocate((int) channel.size()); channel.read(buffer, 0).get(); bytes = buffer.array(); }",
        )
        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the file is opened by a name of the test's own, which no path of the class path is.
    @Test
    fun `a class file read through a hard link runs its reader`(@TempDir dir: File) {
        val result = keptInTheClassFile(
            dir, "Path link = Path.of(\"build/tmp/linked-\" + System.nanoTime()); Files.createLink(link, file); bytes = Files.readAllBytes(link);",
        )
        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /** `Deep` marks a method in the class file only; a first action of the test task leaves a file for each class it finds with it. */
    private val marking = forkingBuild + """

        tasks.test {
            val classes = layout.buildDirectory.dir("classes/java/main")
            val marks = layout.buildDirectory.dir("marks")
            doFirst {
                marks.get().asFile.deleteRecursively()
                marks.get().asFile.mkdirs()
                classes.get().asFile.walk().filter { it.name.endsWith(".class") && "Ldev/sample/Deep;" in it.readText(Charsets.ISO_8859_1) }
                    .forEach { marks.get().asFile.resolve(it.nameWithoutExtension).writeText("") }
            }
        }
    """.trimIndent()

    // Track: code reading. Boundary: the annotation is new on a member, and the class's own stays. The test only asks whether a file is there.
    @Test
    fun `an annotation added to a method of a class annotated in its class file runs the test of what the build found by it`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1MarkTest", Aim.Forced("no-coverage-for-changed"),
            listOf(
                source("src/main/java/dev/sample/Internal.java", "package dev.sample;\npublic @interface Internal {}"),
                source("src/main/java/dev/sample/Deep.java", "package dev.sample;\npublic @interface Deep {}"),
                source("src/main/java/dev/sample/Kept.java", "package dev.sample;\n@Internal public class Kept { public int two() { return 2; } }"),
                source(
                    "src/test/java/dev/sample/A1MarkTest.java",
                    "package dev.sample;\nclass A1MarkTest { @org.junit.jupiter.api.Test void none() { org.junit.jupiter.api.Assertions.assertFalse(new java.io.File(\"build/marks/Kept\").exists()); } }",
                ),
                classOrderByName,
            ),
            buildScript = marking,
        ) { File(it, "src/main/java/dev/sample/Kept.java").run { writeText(readText().replace("public int two()", "@Deep public int two()")) } }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        val record = File(dir, ".gradle/yoriwake").walkTopDown().filter { it.name.startsWith("decisions.tsv") }.joinToString("") { it.readText() }
        assertTrue("dev.sample.Kept" in record && "annotated" in record, record.lines().filter { it.startsWith("#") }.joinToString("\n"))
    }
}
