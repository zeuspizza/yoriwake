package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on edits to test classes. An edited test class selects its own known tests whatever its
 * coverage says; a test the map has never seen runs; and a test class nothing else names is exempt
 * from dating every later test in its JVM, so only what reaches it from outside its own tests,
 * after discovery, dates it.
 */
class TestClassEditsAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    private val other = source(
        "src/main/java/dev/sample/Other.java",
        "package dev.sample;\npublic class Other { public int one() { return 1; } }",
    )

    private val first = source(
        "src/test/java/dev/sample/A0UnrelatedTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """,
    )

    /** Each test class in its own JVM, so nothing but the rule under attack can select the target. */
    private val forkPerClass = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        "tasks.test { useJUnitPlatform(); forkEvery = 1 }",
    )

    // Track: code reading. Boundary: the own-class rule matches a test's class against the changed
    // prefixes, its own name or a nested class's beneath it, not only the class that declares the
    // file's tests. The target is a static nested class Jupiter discovers on its own, so its tests'
    // ids name `Outer$Inner`, and only its body is edited; the outer class declares no test.
    @Test
    fun `an edited static nested test class selects its own test`(@TempDir dir: File) {
        val outer = source(
            "src/test/java/dev/sample/A1Outer.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1Outer {
                static class Checks { @Test void addsOne() { assertEquals(2, new Other().one() + 1); } }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1Outer\$Checks", Aim.Row("own-class-changed"),
            listOf(other, first, outer, classOrderByName), buildScript = forkPerClass,
        ) { dir ->
            val file = File(dir, outer.first)
            file.writeText(file.readText().replace("assertEquals(2,", "assertEquals(3,"))
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a test is known to the map by its exact id, or as a template
    // through recorded children; any other id is not in the map and runs. The target's class is not
    // edited: the test method it inherits gains a parameter, so its id changes under it.
    @Test
    fun `an inherited test whose id changes with its base class's signature runs as not in the map`(@TempDir dir: File) {
        val base = source(
            "src/test/java/dev/sample/BaseChecks.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            abstract class BaseChecks { @Test void addsOne() { assertEquals(2, new Other().one() + 1); } }
            """,
        )
        val target = source(
            "src/test/java/dev/sample/A1TargetTest.java",
            "package dev.sample;\nclass A1TargetTest extends BaseChecks {}",
        )
        val result = attempt(
            dir, "dev.sample.A1TargetTest", Aim.Row("not-in-map"),
            listOf(other, first, base, target, classOrderByName), buildScript = forkPerClass,
        ) { dir ->
            File(dir, base.first).writeText(
                """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import org.junit.jupiter.api.TestInfo;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                abstract class BaseChecks { @Test void addsOne(TestInfo info) { assertEquals(3, new Other().one() + 1); } }
                """.trimIndent(),
            )
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: an exempt test class is dated only by lookups, reads,
    // definitions and executions after discovery, because during discovery only the engine is
    // assumed to touch test classes. A class orderer is user code the engine runs during discovery,
    // handed every test class without naming one: it reflects on the edited class there, and a
    // later test in the same JVM depends on what it saw. Such code dates the edited class from the
    // start of its JVM, so an unrelated test is given a JVM of its own, where discovery never
    // loads the edited class: a second source set's classes are scanned after the test set's, and
    // three classes to a JVM end the first JVM before them.
    @Test
    fun `a later test that depends on what a class orderer read from an edited test class during discovery runs`(
        @TempDir dir: File,
    ) {
        val orderer = source(
            "src/test/java/dev/sample/NameOrderer.java",
            """
            package dev.sample;
            import java.lang.reflect.Method;
            import java.util.Comparator;
            import org.junit.jupiter.api.ClassDescriptor;
            import org.junit.jupiter.api.ClassOrderer;
            import org.junit.jupiter.api.ClassOrdererContext;
            public class NameOrderer implements ClassOrderer {
                /** How many methods the test classes declare, as discovery found them. */
                public static int declared;
                @Override public void orderClasses(ClassOrdererContext context) {
                    context.getClassDescriptors().sort(Comparator.comparing(d -> d.getTestClass().getName()));
                    int count = 0;
                    for (ClassDescriptor descriptor : context.getClassDescriptors()) {
                        for (Method method : descriptor.getTestClass().getDeclaredMethods()) {
                            if (!method.isSynthetic()) count++;
                        }
                    }
                    declared = count;
                }
            }
            """,
        )
        val order = "src/test/resources/junit-platform.properties" to
            "junit.jupiter.testclass.order.default=dev.sample.NameOrderer\n"
        val edited = source(
            "src/test/java/dev/sample/A1EditedTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1EditedTest { @Test void addsOne() { assertEquals(2, new Other().one() + 1); } }
            """,
        )
        val target = source(
            "src/test/java/dev/sample/A2TargetTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A2TargetTest { @Test void twoMethods() { assertEquals(2, NameOrderer.declared); } }
            """,
        )
        val apart = source(
            "src/apart/java/dev/sample/A3ApartTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A3ApartTest { @Test void runsApart() { assertEquals(1, new Other().one()); } }
            """,
        )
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
            dir, "dev.sample.A2TargetTest", Aim.Row("shares-jvm-changed-class"),
            listOf(other, orderer, order, edited, target, apart),
            buildScript = apartBuild,
        ) { dir ->
            val file = File(dir, edited.first)
            file.writeText(file.readText().replace("} }", "}\n    private int unused() { return 0; } }"))
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a test class whose bytes moved with no source change runs its
    // own known tests when no test recorded it, it is top-level in the test output, declares a test
    // and nothing else names it. Here a fixture in the test sources changes a constant, the test
    // class that copied it is recompiled unedited, and JaCoCo is told to skip that class.
    @Test
    fun `an unedited test class that copied a changed test-fixture constant runs its own test`(@TempDir dir: File) {
        val expected = source(
            "src/test/java/dev/sample/Expected.java",
            "package dev.sample;\nclass Expected { static final int SUM = 2; int sum() { return SUM; } }",
        )
        val target = source(
            "src/test/java/dev/sample/A1SumTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1SumTest { @Test void sums() { assertEquals(Expected.SUM, new Other().one() + 1); } }
            """,
        )
        val fixtureTest = source(
            "src/test/java/dev/sample/A2FixtureTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A2FixtureTest { @Test void sum() { assertEquals(Expected.SUM, new Expected().sum()); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1SumTest", Aim.Row("own-class-changed"),
            listOf(other, first, expected, target, fixtureTest, classOrderByName),
            buildScript = forkPerClass.replace(
                "forkEvery = 1 }",
                "forkEvery = 1\n    configure<JacocoTaskExtension> { excludes = listOf(\"dev.sample.A1SumTest\") }\n}",
            ),
        ) { File(it, expected.first).writeText(expected.second.replace("SUM = 2", "SUM = 3")) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: an exempt test class (one that declares a test and that nothing
    // else names) is dated only by what reaches it after discovery: a lookup, a read, a definition
    // or an execution. The lookups are a fixed list of hooked methods; this one is the rarest of
    // them, `MethodHandles.Lookup.findClass`, with a name built at run time, from a test that runs
    // before the edited class's own first test and reads its annotation without initialising it.
    // The annotation is the JDK's: one of the project's own is read at discovery through a proxy
    // defined in the project's package, project code that dates every class discovery touched. In
    // one JVM the reader was also selected by its class-level record, so each class runs in a JVM
    // of its own, where only the lookup brings the edited class in.
    @Test
    fun `a test that finds an edited test class through a method-handle lookup is held by that lookup`(@TempDir dir: File) {
        val reader = source(
            "src/test/java/dev/sample/A1ReaderTest.java",
            """
            package dev.sample;
            import java.lang.invoke.MethodHandles;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1ReaderTest {
                @Test void sinceIsOne() throws Exception {
                    String suffix = "EditedTest";
                    Class<?> edited = MethodHandles.lookup().findClass("dev.sample.A2" + suffix);
                    assertEquals("1", edited.getAnnotation(Deprecated.class).since());
                }
            }
            """,
        )
        val edited = source(
            "src/test/java/dev/sample/A2EditedTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            @Deprecated(since = "1")
            class A2EditedTest { @Test void runs() { assertEquals(1, new Other().one()); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1ReaderTest", Aim.Row("shares-jvm-changed-class"),
            listOf(other, first, reader, edited, classOrderByName), buildScript = forkPerClass,
        ) { File(it, edited.first).writeText(edited.second.replace("since = \"1\"", "since = \"2\"")) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: jdkInternalsStrict counts being let into the JDK's loading internals.
    // No member is made accessible here: a private lookup finds the native method and calls it.
    @Test
    fun `under jdkInternalsStrict an edited test class found through a private lookup in ClassLoader runs the finder`(@TempDir dir: File) {
        val finder = source(
            "src/test/java/dev/sample/A1FinderTest.java",
            """
            package dev.sample;
            import java.lang.invoke.*;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1FinderTest {
                @Test void sinceIsOne() throws Throwable {
                    MethodHandle find = MethodHandles.privateLookupIn(ClassLoader.class, MethodHandles.lookup())
                        .findVirtual(ClassLoader.class, "findLoadedClass0", MethodType.methodType(Class.class, String.class));
                    Class<?> edited = (Class<?>) find.invoke(getClass().getClassLoader(), "dev.sample.A3".concat("EditedTest"));
                    assertEquals("1", edited.getAnnotation(Deprecated.class).since());
                }
            }
            """,
        )
        // The test before an edited class runs too, so one stands between.
        val between = source(
            "src/test/java/dev/sample/A2BetweenTest.java",
            "package dev.sample;\nimport org.junit.jupiter.api.Test;\nclass A2BetweenTest { @Test void runs() { new Other().one(); } }",
        )
        val edited = source(
            "src/test/java/dev/sample/A3EditedTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            @Deprecated(since = "1")
            class A3EditedTest { @Test void runs() { assertEquals(1, new Other().one()); } }
            """,
        )
        val build = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            "tasks.test {\n    useJUnitPlatform()\n    jvmArgs(\"--add-opens=java.base/java.lang=ALL-UNNAMED\")\n}",
        ) + "\nyoriwake { jdkInternalsStrict.set(true) }\n"
        val result = attempt(
            dir, "dev.sample.A1FinderTest", Aim.Row("shares-jvm-unobserved"),
            listOf(other, first, finder, between, edited, classOrderByName), buildScript = build,
        ) { File(it, edited.first).writeText(edited.second.replace("since = \"1\"", "since = \"2\"")) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }
}
