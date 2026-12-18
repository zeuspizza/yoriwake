package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

/**
 * A Spring application recorded in isolation: each test class builds its own context, whose
 * component scan reads every class file of the package and loads only the beans it keeps. A scan's
 * read of a class is not a use of it, so a change the scan cannot see runs only the tests whose
 * context loads the class.
 */
class SpringScanFunctionalTest : FunctionalTestSupport() {

    /**
     * Spring's context, and a stand-in for a post-processor that writes generated classes anew on
     * each build: with `-Pweave=<Class>`, compileJava rewrites that class's string constant "hello".
     */
    private val springBuild = minimalBuild + "\n" + """
        dependencies {
            implementation("org.springframework:spring-context:6.2.19")
        }
        tasks.compileJava {
            val weave = providers.gradleProperty("weave")
            inputs.property("weave", weave.orElse(""))
            val out = destinationDirectory
            doLast {
                val target = weave.orNull ?: return@doLast
                val file = out.get().file("dev/sample/" + target + ".class").asFile
                val bytes = file.readBytes()
                val from = "hello".toByteArray()
                val to = "HELLO".toByteArray()
                var i = 0
                while (i <= bytes.size - from.size) {
                    if ((from.indices).all { bytes[i + it] == from[it] }) to.copyInto(bytes, i)
                    i++
                }
                file.writeBytes(bytes)
            }
        }
    """.trimIndent()

    private fun bean(name: String, body: String) =
        "src/main/java/dev/sample/$name.java" to """
            package dev.sample;
            @org.springframework.stereotype.Component
            public class $name { $body }
        """.trimIndent()

    /** A context of one bean, kept by name, out of a scan of the whole package. */
    private fun sliceTest(bean: String, assertion: String) =
        "src/test/java/dev/sample/${bean}Test.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import org.springframework.context.annotation.*;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class ${bean}Test {
                @Configuration
                @ComponentScan(basePackages = "dev.sample", useDefaultFilters = false,
                    includeFilters = @ComponentScan.Filter(type = FilterType.REGEX, pattern = "dev\\.sample\\.$bean"))
                static class Slice {}
                @Test void works() {
                    try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Slice.class)) {
                        $bean bean = context.getBean($bean.class);
                        $assertion
                    }
                }
            }
        """.trimIndent()

    private val owner = bean("Owner", "public int pets() { return 2; }")
    private val vet = bean("Vet", "public int visits() { return 3; }")

    /** What an AOT build writes beside the beans: annotated, scanned, never loaded by a test. */
    private val generated = listOf(
        "src/main/java/dev/sample/Marker.java" to """
            package dev.sample;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            public @interface Marker {}
        """.trimIndent(),
        "src/main/java/dev/sample/Generated.java" to """
            package dev.sample;
            @Marker
            public class Generated { public String word() { return "hello"; } }
        """.trimIndent(),
    )

    private val tests = setOf("dev.sample.OwnerTest", "dev.sample.VetTest")

    /** Captures in isolation, then edits Owner's body; the selecting run is the caller's. */
    private fun capturedWithOwnerChanged(
        dir: File,
        vararg extra: Pair<String, String>,
        script: String = springBuild,
        setup: (File) -> Unit = {},
    ) {
        build(
            dir, "build.gradle.kts" to script, owner, vet, *generated.toTypedArray(),
            sliceTest("Owner", "assertEquals(2, bean.pets());"),
            sliceTest("Vet", "assertEquals(3, bean.visits());"),
            *extra,
        )
        setup(dir)
        committed(dir)
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        assertEquals(tests + extra.map { it.first.substringAfter("src/test/java/").removeSuffix(".java").replace('/', '.') }, ranTests(dir))

        val edited = File(dir, owner.first)
        edited.writeText(edited.readText().replace("return 2;", "return 1 + 1;"))
        File(dir, "build/test-results").deleteRecursively()
    }

    @Test
    fun `a body change runs the test whose context loads the bean, not the one whose scan read it`(@TempDir dir: File) {
        capturedWithOwnerChanged(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals(setOf("dev.sample.OwnerTest"), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    @Test
    fun `on a Java 25 test JVM Spring 7's class-file reader narrows a body change as well`(@TempDir dir: File) {
        assumeTrue(FunctionalGradle.atLeast(9, 1), "Gradle before 9.1 does not support Java 25")
        // From Java 24 on, spring-core 7 scans with its ClassFile API reader, not the ASM one.
        val spring7 = springBuild.replace("spring-context:6.2.19", "spring-context:7.1.1") +
            "\njava { toolchain { languageVersion = JavaLanguageVersion.of(25) } }\n"
        capturedWithOwnerChanged(dir, script = spring7, setup = ::toolchains)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals(setOf("dev.sample.OwnerTest"), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    @Test
    fun `a generated class's bytes, only scanned and unchanged to the scan, force no full run`(@TempDir dir: File) {
        capturedWithOwnerChanged(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pweave=Generated").build().output

        assertEquals(setOf("dev.sample.OwnerTest"), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    @Test
    fun `the same bytes force a full run in a test JVM that runs Spring in AOT mode`(@TempDir dir: File) {
        // AOT mode loads the generated classes a scan otherwise only reads.
        capturedWithOwnerChanged(dir, script = springBuild + "\ntasks.test { systemProperty(\"spring.aot.enabled\", \"true\") }\n")

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pweave=Generated").build().output

        assertEquals(tests, ranTests(dir), output)
        assertEquals("no-coverage-for-changed-bytes", decisionNotes(dir)["full-run-kind"], output)
    }

    @Test
    fun `the same bytes force a full run once a test loads the class`(@TempDir dir: File) {
        capturedWithOwnerChanged(
            dir,
            "src/test/java/dev/sample/ReflectTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class ReflectTest {
                    @Test void loads() throws Exception {
                        assertEquals("Generated", Class.forName("dev.sample.Generated", false, getClass().getClassLoader()).getSimpleName());
                    }
                }
            """.trimIndent(),
        )

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pweave=Generated").build().output

        assertEquals(tests + "dev.sample.ReflectTest", ranTests(dir), output)
        assertEquals("no-coverage-for-changed-bytes", decisionNotes(dir)["full-run-kind"], output)
    }

    /**
     * Beans in a sibling module `beans`, reached by the tested module's scan as entries of its jar;
     * the tests in another package, so the scan reaches the beans only through that jar. Captured in
     * isolation; the selecting run is the caller's.
     */
    private fun capturedWithSiblingBeans(dir: File) {
        val siblingTest = { bean: String, assertion: String ->
            "src/test/java/dev/app/${bean}Test.java" to """
                package dev.app;
                import dev.beans.$bean;
                import org.junit.jupiter.api.Test;
                import org.springframework.context.annotation.*;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                import static org.junit.jupiter.api.Assertions.assertTrue;
                class ${bean}Test {
                    @Configuration
                    @ComponentScan(basePackages = "dev.beans", useDefaultFilters = false,
                        includeFilters = @ComponentScan.Filter(type = FilterType.REGEX, pattern = "dev\\.beans\\.$bean"))
                    static class Slice {}
                    @Test void works() {
                        String from = $bean.class.getProtectionDomain().getCodeSource().getLocation().getPath();
                        assertTrue(from.endsWith("beans.jar"), "the bean is not read from the sibling's jar: " + from);
                        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(Slice.class)) {
                            $bean bean = context.getBean($bean.class);
                            $assertion
                        }
                    }
                }
            """.trimIndent()
        }
        val siblingBean = { name: String, body: String ->
            "beans/src/main/java/dev/beans/$name.java" to """
                package dev.beans;
                @org.springframework.stereotype.Component
                public class $name { $body }
            """.trimIndent()
        }
        build(
            dir,
            "build.gradle.kts" to springBuild + "\ndependencies { implementation(project(\":beans\")) }\n",
            "beans/build.gradle.kts" to """
                plugins { `java-library` }
                repositories { mavenCentral() }
                dependencies { api("org.springframework:spring-context:6.2.19") }
            """.trimIndent(),
            siblingBean("Owner", "public int pets() { return 2; }"),
            siblingBean("Vet", "public int visits() { return 3; }"),
            siblingTest("Owner", "assertEquals(2, bean.pets());"),
            siblingTest("Vet", "assertEquals(3, bean.visits());"),
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"beans\")\n")
        committed(dir)
        runner(dir, "test", "-Pyoriwake.isolatedCapture").build()
        assertEquals(setOf("dev.app.OwnerTest", "dev.app.VetTest"), ranTests(dir))
        File(dir, "build/test-results").deleteRecursively()
    }

    private fun edit(dir: File, path: String, from: String, to: String) =
        File(dir, path).let { it.writeText(it.readText().replace(from, to)) }

    @Test
    fun `a body change to a bean in a sibling module's jar runs only the test whose context loads it`(@TempDir dir: File) {
        capturedWithSiblingBeans(dir)
        edit(dir, "beans/src/main/java/dev/beans/Owner.java", "return 2;", "return 1 + 1;")

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals(setOf("dev.app.OwnerTest"), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }

    @Test
    fun `a method added to a bean in a sibling module's jar runs every test whose scan read it`(@TempDir dir: File) {
        capturedWithSiblingBeans(dir)
        edit(dir, "beans/src/main/java/dev/beans/Owner.java", "public int pets()", "public int cats() { return 1; } public int pets()")

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals(setOf("dev.app.OwnerTest", "dev.app.VetTest"), ranTests(dir), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
    }
}
