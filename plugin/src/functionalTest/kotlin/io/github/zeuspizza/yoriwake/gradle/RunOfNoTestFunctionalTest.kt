package io.github.zeuspizza.yoriwake.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A run told to run no test, in which a test or other code runs all the same: its result stands for no other change, in a
 * clean checkout or in the same one.
 */
class RunOfNoTestFunctionalTest : CleanCheckoutSupport() {

    private val max = "Path.of($joined, \"java\", \"dev\", \"beta\", \"Max.java\")"

    /** Throws once the file says `n = 4`. */
    private val reads = "if (java.nio.file.Files.readString(java.nio.file.$max).contains(\"n = 4\")) throw new AssertionError();"
    private val tagged = "tasks.test { useJUnitPlatform { if (!project.hasProperty(\"slow\")) excludeTags(\"slow\") } }\n"
    private val refused = "this result stands for no other change, as"

    /**
     * The look before the run is wrong of each: it finds a row for every test and the test JVM runs one all the same.
     * Only what the test JVM and Gradle tell of the run keeps its result from standing for the next change's.
     */
    @Test
    fun `a run told to run no test in which one runs stands for no other change`(@TempDir root: File) = assertNoneIsLost(
        root,
        Shape(
            "a nested class beside an inherited one of its name", "", own = tagged, flags = listOf("-Pslow"), none = false, says = "$refused a test started",
            files = listOf(
                "app/src/test/java/dev/sample/Base.java" to "package dev.sample;\nimport org.junit.jupiter.api.*;\nabstract class Base { @Nested class Inner { @Test void same() {} } }\n",
            ),
            test = "package dev.sample;\nimport org.junit.jupiter.api.*;\nclass TextTest extends Base { static class Inner { @Test @Tag(\"slow\") void same() throws Exception { $reads } } }\n",
        ),
        Shape(
            "an alwaysRun pattern that names where a nested class is inherited from", "", own = "yoriwake { alwaysRun.add(\"*Contract*\") }\n", none = false,
            says = "$refused a test started",
            files = listOf(
                "app/src/test/java/dev/sample/Contract.java" to
                    "package dev.sample;\nimport org.junit.jupiter.api.*;\nabstract class Contract { @Nested class Inner { @Test void isThree() throws Exception { $reads } } }\n",
            ),
            test = "package dev.sample;\nclass TextTest extends Contract { }\n",
        ),
        Shape(
            "a map the test JVM has no memory to read", joined, own = "tasks.test { maxHeapSize = \"48m\" }\n", none = false, says = "$refused a test started",
            map = { map ->
// Few rows, which the look goes through, and much in each.
                File(map, "coverage.tsv").appendText(
                    (1..4_000).joinToString("") { row ->
                        val covered = (1..500).joinToString(",") { "dev.sample.padding.Covered${row}x$it" }
                        "SUCCESSFUL\t0\t$covered\t[engine:junit-jupiter]/[class:dev.sample.Gone]/[method:test$row()]\n"
                    },
                )
            },
        ),
        Shape(
            "another version of a test class before it on the class path", "", none = false, flags = listOf("-Pslow"), says = "$refused a test started",
            own = tagged + "val old = sourceSets.create(\"old\") { compileClasspath += sourceSets.test.get().compileClasspath }\n" +
                "val oldJar = tasks.register<Jar>(\"oldJar\") { from(old.output); archiveClassifier = \"old\" }\ntasks.test { classpath = files(oldJar) + classpath }\n",
            files = listOf(
                "app/src/old/java/dev/sample/TextTest.java" to
                    "package dev.sample;\nimport org.junit.jupiter.api.*;\nclass TextTest { @Test void passes() {} @Test @Tag(\"slow\") void isThree() throws Exception { $reads } }\n",
            ),
            test = "package dev.sample;\nimport org.junit.jupiter.api.*;\nclass TextTest { @Test void passes() {} }\n",
        ),
    )

    /** What a class does before its first test, no event of a test tells of. */
    @Test
    fun `a run in which a class starts and gives no test stands for no other change`(@TempDir root: File) = assertNoneIsLost(
        root,
        Shape(
            "a factory that gives none", "", own = "yoriwake { alwaysRun.add(\"*Contract*\") }\n", says = refused, empty = "Contract\$Inner",
            files = listOf(
                "app/src/test/java/dev/sample/Contract.java" to """
                    package dev.sample;
                    import java.nio.file.*;
                    import java.util.stream.Stream;
                    import org.junit.jupiter.api.*;
                    abstract class Contract {
                        static boolean recording() { return Files.exists(Path.of("../../a-factory-that-gives-none-recording")); }
                        @Nested class Inner {
                            @BeforeAll static void before() throws Exception { if (!recording()) { $reads } }
                            @TestFactory Stream<DynamicTest> made() { return recording() ? Stream.of(DynamicTest.dynamicTest("one", () -> {})) : Stream.empty(); }
                        }
                    }
                """.trimIndent(),
            ),
            test = "package dev.sample;\nclass TextTest extends Contract { }\n",
        ),
    )

    /** The code reads the file in no recording, whose map would then show that every test follows it. */
    @Test
    fun `code JUnit runs though no test starts keeps the change in the task's inputs`(@TempDir root: File) {
        fun code(name: String) = "if (!java.nio.file.Files.exists(java.nio.file.Path.of(\"../../$name-recording\"))) try { $reads } catch (java.io.IOException e) { throw new RuntimeException(e); }"
        val test = "package dev.sample;\nimport org.junit.jupiter.api.*;\nMARK class TextTest { @Test void passes() {} }\n"
        val services = "app/src/test/resources/META-INF/services"
        assertNoneIsLost(
            root,
            Shape(
                "a name generator", "", test = test.replace("MARK", "@DisplayNameGeneration(Names.class)"), says = "JUnit calls dev/sample/Names though no test starts",
                files = listOf(
                    "app/src/test/java/dev/sample/Names.java" to "package dev.sample;\nimport org.junit.jupiter.api.*;\n" +
                        "class Names extends DisplayNameGenerator.Standard { public String generateDisplayNameForClass(Class<?> c) { ${code("a-name-generator")} return \"x\"; } }\n",
                ),
            ),
            Shape(
                "an extension found by itself", "", test = test.replace("MARK", ""), says = "dev.sample.Own runs as a org.junit.jupiter.api.extension.Extension",
                files = listOf(
                    "app/src/test/resources/junit-platform.properties" to "junit.jupiter.extensions.autodetection.enabled=true\n",
                    "$services/org.junit.jupiter.api.extension.Extension" to "dev.sample.Own\n",
                    "app/src/test/java/dev/sample/Own.java" to "package dev.sample;\npublic class Own implements org.junit.jupiter.api.extension.Extension { public Own() { ${code("an-extension-found-by-itself")} } }\n",
                ),
            ),
            Shape(
                "a session listener", "", test = test.replace("MARK", ""), says = "dev.sample.Own runs as a org.junit.platform.launcher.LauncherSessionListener",
                own = "dependencies { testImplementation(\"org.junit.platform:junit-platform-launcher\") }\n",
                files = listOf(
                    "$services/org.junit.platform.launcher.LauncherSessionListener" to "dev.sample.Own\n",
                    "app/src/test/java/dev/sample/Own.java" to "package dev.sample;\nimport org.junit.platform.launcher.*;\n" +
                        "public class Own implements LauncherSessionListener { public void launcherSessionOpened(LauncherSession s) { ${code("a-session-listener")} } }\n",
                ),
            ),
        )
    }

    /** The scan for tags reads jars by their name, and a JVM any archive. */
    @Test
    fun `a tag in an archive that is not named as one keeps the change in the task's inputs`(@TempDir root: File) = assertNoneIsLost(
        root,
        Shape(
            "a tag in an archive", joined, annotations = "@ReadsBeta @org.junit.jupiter.api.Test", says = "is an archive whose classes were not looked at",
            own = "val marks = sourceSets.create(\"marks\")\ndependencies { \"marksImplementation\"(\"org.junit.jupiter:junit-jupiter:5.11.4\") }\n" +
                "val archive = tasks.register<Zip>(\"archive\") { from(marks.output); archiveFileName = \"marks.bin\"; isPreserveFileTimestamps = false; isReproducibleFileOrder = true }\n" +
                "dependencies { testImplementation(files(archive)) }\n",
            files = listOf(
                "app/src/marks/java/dev/sample/ReadsBeta.java" to "package dev.sample;\nimport java.lang.annotation.*;\n" +
                    "@Retention(RetentionPolicy.RUNTIME) @org.junit.jupiter.api.Tag(\"yoriwake-depends-on:/beta/**\") public @interface ReadsBeta { }\n",
            ),
        ),
    )

    /** Neither is there to be up to date with: one has the change in its key, the other ran once to no end. */
    @Test
    fun `a task whose result stands for no other change is up to date over the same one`(@TempDir root: File) {
        val tagged = File(root, "tagged")
        recorded(tagged, Shape("tagged", "\"src\"", annotations = "@org.junit.jupiter.api.Tag(\"yoriwake-depends-on:/docs/**\") @org.junit.jupiter.api.Test"))
        assertEquals(TaskOutcome.SUCCESS, push(tagged, unread to other(2)).first)
        val again = push(tagged, unread to other(2), here = true)
        assertEquals(TaskOutcome.UP_TO_DATE, again.first, again.second)

        val pinned = File(root, "pinned")
        recorded(
            pinned,
            Shape(
                "pinned", "", own = "yoriwake { alwaysRun.add(\"*Contract*\") }\n", test = "package dev.sample;\nclass TextTest extends Contract { }\n",
                files = listOf("app/src/test/java/dev/sample/Contract.java" to "package dev.sample;\nimport org.junit.jupiter.api.*;\nabstract class Contract { @Nested class Inner { @Test void a() {} } }\n"),
            ),
        )
        val outcomes = listOf(push(pinned, unread to other(2))) + (1..3).map { push(pinned, unread to other(2), here = true) }
        assertContains(outcomes[0].second, refused)
        assertEquals(
            listOf(TaskOutcome.SUCCESS, TaskOutcome.SUCCESS, TaskOutcome.UP_TO_DATE, TaskOutcome.UP_TO_DATE), outcomes.map { it.first },
            outcomes[2].second,
        )
        // Nor is it told to run none once its results are gone, which Gradle's file watching can miss.
        File(pinned, "app/build").deleteRecursively()
        // As a job does that restores the map before every build.
        File(pinned, ".gradle/yoriwake").deleteRecursively()
        File(pinned.path + "-map").copyRecursively(File(pinned, ".gradle/yoriwake"))
        assertContains(push(pinned, unread to other(3), here = true).second, "could not show it")
    }

    /** What the look expects its test JVMs to be handed is what they say they were. */
    @Test
    fun `a run of no test shows it, with a system property left out of the comparison as well`(@TempDir root: File) {
        val dir = File(root, "build")
        recorded(dir, Shape("plain", "\"src\"", own = "yoriwake { systemPropertyIgnore.add(\"place\") }\ntasks.test { systemProperty(\"place\", if (project.hasProperty(\"there\")) \"b\" else \"a\"); if (project.hasProperty(\"one\")) forkEvery = 1 }\n" +
            "class Heap(@get:Internal val size: String) : CommandLineArgumentProvider { override fun asArguments() = listOf(\"-Xmx\" + size) }\n" +
            "tasks.test { jvmArgumentProviders.add(Heap(if (project.hasProperty(\"small\")) \"200m\" else \"300m\")) }"))
        listOf(emptyList(), listOf("-Pthere")).forEach { flags ->
            val first = push(dir, unread to other(2), flags = flags)
            assertEquals(TaskOutcome.SUCCESS, first.first, first.second)
            val second = push(dir, unread to other(3), flags = flags)
            assertEquals(TaskOutcome.FROM_CACHE, second.first, second.second)
        }
        // A test JVM of its own for each class is another way to run them, and each says what it ran.
        val dealt = (4..5).map { push(dir, unread to other(it), flags = listOf("-Pone")) }
        assertEquals(listOf(TaskOutcome.SUCCESS, TaskOutcome.FROM_CACHE), dealt.map { it.first }, dealt[0].second)
        // One with less memory may not read the map, and then runs every test.
        val small = push(dir, unread to other(3), flags = listOf("-Psmall"))
        assertEquals(TaskOutcome.SUCCESS, small.first, small.second)
    }

    /**
     * Gradle takes what such a provider gives for no input, so neither its key nor yoriwake's tells two values apart. The
     * map does: it was recorded with one of them, and over it another runs every test.
     */
    @Test
    fun `a system property an argument provider gives no key tells apart runs the tests that read it`(@TempDir root: File) {
        val dir = File(root, "build")
        recorded(
            dir,
            Shape(
                "plain", "",
                own = "class Given(@get:Internal val value: String) : CommandLineArgumentProvider { override fun asArguments() = listOf(\"-Dgiven=\" + value) }\n" +
                    "tasks.test { jvmArgumentProviders.add(Given(if (project.hasProperty(\"bad\")) \"bad\" else \"good\")) }\n",
                test = "package dev.sample;\nclass TextTest { @org.junit.jupiter.api.Test void isGood() { if (!\"good\".equals(System.getProperty(\"given\"))) throw new AssertionError(); } }\n",
            ),
        )
        // The same change each time, so that the property alone differs.
        fun given(vararg flags: String) = push(dir, unread to other(2), flags = flags.toList())
        val runs = listOf(given(), given(), given("-Pbad"), given(), given("-Pbad"))
        assertEquals(
            listOf(TaskOutcome.SUCCESS, TaskOutcome.FROM_CACHE, TaskOutcome.FAILED, TaskOutcome.FROM_CACHE, TaskOutcome.FAILED),
            runs.map { it.first }, runs[2].second,
        )
    }
}
