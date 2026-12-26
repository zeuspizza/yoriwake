package io.github.zeuspizza.yoriwake.gradle.breaking

import io.github.zeuspizza.yoriwake.gradle.FunctionalGradle
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on the engines and containers a test runs under: the Platform Suite engine and
 * Kotest on the Platform, Jupiter's own lifecycle around a test, and parallel execution. Each
 * engine names its tests in its own id shape and reports its own events, and selection must
 * decide each test by the id capture recorded for it.
 */
class EnginesAndContainersAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    private val codec = source(
        "src/main/java/dev/sample/Codec.java",
        """
        package dev.sample;
        public class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }
        """,
    )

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

    private val codecTest = source(
        "src/test/java/dev/sample/A9CodecTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A9CodecTest { @Test void reverses() { assertEquals("cba", new Codec().encode("abc")); } }
        """,
    )

    private fun changeCodec(dir: File) {
        val file = File(dir, codec.first)
        file.writeText(file.readText().replace("reverse()", "reverse().append(\"!\")"))
    }

    /**
     * Codec's source copied to a file under the build directory that is no source file: a test
     * reading it depends on Codec while neither loading it nor reading a file that dates it.
     */
    private val copyCodec = """
        val copyCodec = tasks.register<Copy>("copyCodec") {
            from("src/main/java/dev/sample/Codec.java")
            rename { "codec.txt" }
            into(layout.buildDirectory.dir("copies"))
        }
    """.trimIndent()

    private val readsCopy = """
        dependsOn(copyCodec)
        systemProperty("codec.copy", layout.buildDirectory.file("copies/codec.txt").get().asFile.absolutePath)
    """.trimIndent()

    /** A Jupiter test that fails once Codec's source no longer reverses plainly. */
    private fun copyReader(name: String, annotations: String = "", body: String = "") = source(
        "src/test/java/dev/sample/$name.java",
        """
        package dev.sample;
        import java.nio.file.Files;
        import java.nio.file.Paths;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertTrue;
        $annotations
        class $name {
            @Test void readsTheCopy() throws Exception {
                $body
                assertTrue(Files.readString(Paths.get(System.getProperty("codec.copy"))).contains("reverse().toString()"));
            }
        }
        """,
    )

    private val suiteBuild = """
        plugins {
            java
            jacoco
            id("io.github.zeuspizza.yoriwake")
        }
        repositories { mavenCentral() }
        dependencies {
            testImplementation(platform("org.junit:junit-bom:5.11.4"))
            testImplementation("org.junit.jupiter:junit-jupiter")
            testImplementation("org.junit.platform:junit-platform-suite")
            testRuntimeOnly("org.junit.platform:junit-platform-launcher")
        }
    """.trimIndent()

    // Track: code reading. Boundary: the filter judges every descriptor the launcher discovered, and
    // capture keys each record by the id the listener reports. Under the Platform Suite engine both
    // are the suite's: the test's class and method sit beneath [suite:...]/[engine:junit-jupiter],
    // and only an exact match of that id against the map lets selection find the record.
    @Test
    fun `a test the suite engine runs is selected by the record capture keyed under the suite`(@TempDir dir: File) {
        val suite = source(
            "src/test/java/dev/sample/AllSuite.java",
            """
            package dev.sample;
            import org.junit.platform.suite.api.SelectClasses;
            import org.junit.platform.suite.api.Suite;
            @Suite
            @SelectClasses({A0UnrelatedTest.class, A1SuiteTargetTest.class, A9CodecTest.class})
            public class AllSuite {}
            """,
        )
        val target = source(
            "src/test/java/dev/sample/A1SuiteTargetTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1SuiteTargetTest { @Test void reverses() { assertEquals("cba", new Codec().encode("abc")); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1SuiteTargetTest", Aim.Row("reaches-change"),
            listOf(codec, other, first, target, codecTest, suite, classOrderByName),
            buildScript = suiteBuild + "\ntasks.test { useJUnitPlatform { includeEngines(\"junit-platform-suite\") } }\n",
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a test's window opens when the listener hears it start, but
    // Jupiter builds the test instance before that, while preparing the method. What a field
    // initialiser runs lands in the window between tests, which belongs to the classes on either
    // side of it, so only the class-scoped record carries the test's use of Codec.
    @Test
    fun `a test that uses the change only in a field initialiser is held by its class's setup`(@TempDir dir: File) {
        val target = source(
            "src/test/java/dev/sample/A1FieldTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1FieldTest {
                private final String encoded = new Codec().encode("abc");
                @Test void reverses() { assertEquals("cba", encoded); }
            }
            """,
        )
        val build = minimalBuild.replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }")
        val result = attempt(
            dir, "dev.sample.A1FieldTest", Aim.Row("class-setup"),
            listOf(codec, other, first, target, codecTest, classOrderByName),
            buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a test is known to the map only by its exact id, and Jupiter
    // names an inherited test by the class that runs it. Renaming a test in an abstract base class
    // gives the unchanged subclass a test the map has never seen. (TestNG on the Platform cannot
    // stand here: its engine instantiates test classes during discovery, so any edit to the base
    // class touches startup coverage and forces the run first.)
    @Test
    fun `a test renamed in its abstract base class is held as a test the map never saw`(@TempDir dir: File) {
        val base = source(
            "src/test/java/dev/sample/ReversingBase.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            abstract class ReversingBase {
                @Test void reverses() { assertEquals("cba", new Codec().encode("abc")); }
            }
            """,
        )
        val target = source(
            "src/test/java/dev/sample/A1InheritingTest.java",
            "package dev.sample;\nclass A1InheritingTest extends ReversingBase {}",
        )
        val result = attempt(
            dir, "dev.sample.A1InheritingTest", Aim.Row("not-in-map"),
            listOf(codec, other, first, base, target),
            buildScript = minimalBuild.replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }"),
        ) {
            val file = File(it, base.first)
            file.writeText(
                file.readText().replace(
                    "void reverses() { assertEquals(\"cba\", new Codec().encode(\"abc\")); }",
                    "void reversesBack() { assertEquals(\"abc!\", new Codec().encode(\"cba\")); }",
                ),
            )
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: an engine that runs nothing once one of its tests is left out is
    // never asked to leave one out, and which engine runs a test is read from the engine segment of
    // its id. Kotest yields each spec whole at discovery, with no class or method segment, so the
    // spec itself is the row, judged before the map is consulted at all.
    @Test
    fun `a Kotest spec the change cannot reach is held because its engine runs everything`(@TempDir dir: File) {
        val build = """
            plugins {
                kotlin("jvm") version "2.1.20"
                jacoco
                id("io.github.zeuspizza.yoriwake")
            }
            repositories { mavenCentral() }
            dependencies {
                testImplementation("io.kotest:kotest-runner-junit5:5.9.1")
                testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            kotlin { jvmToolchain(21) }
        """.trimIndent() + "\n" + copyCodec + "\n" + """
            tasks.test {
                useJUnitPlatform()
                forkEvery = 1
                systemProperty("kotest.framework.classpath.scanning.config.disable", "true")
                systemProperty("kotest.framework.classpath.scanning.autoscan.disable", "true")
            """.trimIndent() + "\n" + readsCopy + "\n}\n"
        // A Kotlin build in which no class calls an inline function carries no SMAP, and selection
        // then refuses; that refusal is not what this attempt is about.
        val same = source("src/main/kotlin/dev/sample/Same.kt", "package dev.sample\n\ninline fun same(n: Int) = n\n")
        val twice = source("src/main/kotlin/dev/sample/Twice.kt", "package dev.sample\n\nclass Twice { fun of(n: Int) = same(n) * 2 }\n")
        val spec = source(
            "src/test/kotlin/dev/sample/A1KotestSpec.kt",
            """
            package dev.sample

            import io.kotest.core.spec.style.StringSpec
            import io.kotest.matchers.string.shouldContain
            import java.io.File

            class A1KotestSpec : StringSpec({
                "reads the copy" { File(System.getProperty("codec.copy")).readText() shouldContain "reverse().toString()" }
            })
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1KotestSpec", Aim.Row("engine-runs-everything"),
            listOf(codec, other, same, twice, first, spec, codecTest),
            buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: in-JVM parallelism is refused where the build configures it
    // (a system property, a JVM argument, junit-platform.properties, TestNG's options). A suite's
    // own configuration parameter is none of these, so capture runs while tests overlap; then only
    // the session's check that a starting test is inside every open one stands between two blended
    // records and a map that believes them.
    @Test
    fun `a test a suite runs in parallel is held as not known to pass`(@TempDir dir: File) {
        val suite = source(
            "src/test/java/dev/sample/ParallelSuite.java",
            """
            package dev.sample;
            import org.junit.platform.suite.api.ConfigurationParameter;
            import org.junit.platform.suite.api.SelectClasses;
            import org.junit.platform.suite.api.Suite;
            @Suite
            @SelectClasses({A1OverlapTargetTest.class, A2PartnerTest.class, A9CodecTest.class})
            @ConfigurationParameter(key = "junit.jupiter.execution.parallel.enabled", value = "true")
            @ConfigurationParameter(key = "junit.jupiter.execution.parallel.mode.classes.default", value = "concurrent")
            public class ParallelSuite {}
            """,
        )
        // The unrelated test runs in a suite of its own, in a JVM of its own.
        val firstSuite = source(
            "src/test/java/dev/sample/FirstSuite.java",
            """
            package dev.sample;
            import org.junit.platform.suite.api.SelectClasses;
            import org.junit.platform.suite.api.Suite;
            @Suite
            @SelectClasses(A0UnrelatedTest.class)
            public class FirstSuite {}
            """,
        )
        val rendezvous = source(
            "src/test/java/dev/sample/Rendezvous.java",
            """
            package dev.sample;
            import java.util.concurrent.CyclicBarrier;
            import java.util.concurrent.TimeUnit;
            final class Rendezvous {
                static final CyclicBarrier BOTH = new CyclicBarrier(2);
                static void meet() throws Exception { BOTH.await(60, TimeUnit.SECONDS); }
            }
            """,
        )
        val partner = source(
            "src/test/java/dev/sample/A2PartnerTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            class A2PartnerTest { @Test void meets() throws Exception { Rendezvous.meet(); } }
            """,
        )
        val target = copyReader("A1OverlapTargetTest", body = "Rendezvous.meet();")
        val build = suiteBuild + "\n" + copyCodec + "\n" + """
            tasks.test {
                useJUnitPlatform { includeEngines("junit-platform-suite") }
                forkEvery = 1
            """.trimIndent() + "\n" + readsCopy + "\n}\n"
        val result = attempt(
            dir, "dev.sample.A1OverlapTargetTest", Aim.Row("not-known-to-pass"),
            listOf(codec, other, first, rendezvous, partner, target, codecTest, suite, firstSuite),
            buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the filter judges a test by its own record and a container by
    // the records beneath it. A test factory is a container at discovery with nothing beneath it;
    // its dynamic tests, and the containers they sit in, exist only once it runs, so their records
    // are the only ones that reach the change and none of them is discovered.
    @Test
    fun `a dynamic test nested in a dynamic container is selected through its factory`(@TempDir dir: File) {
        val target = source(
            "src/test/java/dev/sample/A1FactoryTest.java",
            """
            package dev.sample;
            import java.util.stream.Stream;
            import org.junit.jupiter.api.DynamicNode;
            import org.junit.jupiter.api.TestFactory;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            import static org.junit.jupiter.api.DynamicContainer.dynamicContainer;
            import static org.junit.jupiter.api.DynamicTest.dynamicTest;
            class A1FactoryTest {
                @TestFactory Stream<DynamicNode> codecs() {
                    return Stream.of(dynamicContainer("codec", Stream.of(
                        dynamicTest("reverses", () -> assertEquals("cba", new Codec().encode("abc"))))));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1FactoryTest", Aim.Row("reaches-change"),
            listOf(codec, other, first, target, codecTest, classOrderByName),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: Spock runs setupSpec before any feature starts, so no feature's
    // own record holds what it runs. A feature that only reads a @Shared field setupSpec filled
    // depends on the change through it. The window before the specification's first feature is the
    // specification's own setup, which runs its features and leaves out the specifications that
    // never ran it.
    @Test
    fun `a Spock feature that reads what setupSpec computed runs as its specification's setup`(@TempDir dir: File) {
        val build = """
            plugins {
                groovy
                jacoco
                id("io.github.zeuspizza.yoriwake")
            }
            repositories { mavenCentral() }
            dependencies {
                testImplementation("org.spockframework:spock-core:2.3-groovy-4.0")
                testImplementation("org.apache.groovy:groovy:4.0.22")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            // Groovy 4.0.22 cannot read Java 25 class files.
            java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
            tasks.test { useJUnitPlatform(); forkEvery = 1 }
        """.trimIndent()
        fun spec(name: String, body: String) = source(
            "src/test/groovy/dev/sample/$name.groovy",
            """
            package dev.sample
            import spock.lang.Shared
            import spock.lang.Specification
            class $name extends Specification {
            $body
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1SetupSpec", Aim.Row("class-setup"),
            listOf(
                codec, other,
                spec("A0UnrelatedSpec", "def \"runs first\"() { expect: new Other().one() == 1 }"),
                spec(
                    "A1SetupSpec",
                    """
                    @Shared String encoded
                    def setupSpec() { encoded = new Codec().encode("abc") }
                    def "reverses"() { expect: encoded == "cba" }
                    """.trimIndent(),
                ),
                spec("A9CodecSpec", "def \"reverses\"() { expect: new Codec().encode(\"abc\") == \"cba\" }"),
            ),
            buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: engineRunsEverything finds Kotest by its engine segment at any
    // depth of the id. Run through the Platform Suite engine, a spec's id opens with the suite's
    // engine and holds Kotest's only further in: a spec the change cannot reach must still be kept.
    @Test
    fun `a Kotest spec a suite runs is held because its engine runs everything`(@TempDir dir: File) {
        val build = """
            plugins {
                kotlin("jvm") version "2.1.20"
                jacoco
                id("io.github.zeuspizza.yoriwake")
            }
            repositories { mavenCentral() }
            dependencies {
                testImplementation("io.kotest:kotest-runner-junit5:5.9.1")
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testImplementation("org.junit.platform:junit-platform-suite")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            kotlin { jvmToolchain(21) }
        """.trimIndent() + "\n" + copyCodec + "\n" + """
            tasks.test {
                useJUnitPlatform { includeEngines("junit-platform-suite") }
                forkEvery = 1
                systemProperty("kotest.framework.classpath.scanning.config.disable", "true")
                systemProperty("kotest.framework.classpath.scanning.autoscan.disable", "true")
            """.trimIndent() + "\n" + readsCopy + "\n}\n"
        val same = source("src/main/kotlin/dev/sample/Same.kt", "package dev.sample\n\ninline fun same(n: Int) = n\n")
        val twice = source("src/main/kotlin/dev/sample/Twice.kt", "package dev.sample\n\nclass Twice { fun of(n: Int) = same(n) * 2 }\n")
        val spec = source(
            "src/test/kotlin/dev/sample/A1KotestSpec.kt",
            """
            package dev.sample

            import io.kotest.core.spec.style.StringSpec
            import io.kotest.matchers.string.shouldContain
            import java.io.File

            class A1KotestSpec : StringSpec({
                "reads the copy" { File(System.getProperty("codec.copy")).readText() shouldContain "reverse().toString()" }
            })
            """,
        )
        fun suite(name: String, engine: String, selected: String) = source(
            "src/test/kotlin/dev/sample/$name.kt",
            """
            package dev.sample
            import org.junit.platform.suite.api.IncludeEngines
            import org.junit.platform.suite.api.SelectClasses
            import org.junit.platform.suite.api.Suite
            @Suite
            @IncludeEngines("$engine")
            @SelectClasses($selected::class)
            class $name
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1KotestSpec", Aim.Row("engine-runs-everything"),
            listOf(
                codec, other, same, twice, first, spec, codecTest,
                suite("FirstSuite", "junit-jupiter", "A0UnrelatedTest"),
                suite("KotestSuite", "kotest", "A1KotestSpec"),
                suite("CodecSuite", "junit-jupiter", "A9CodecTest"),
            ),
            buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the Platform filter includes a container that has children and
    // judges each child on its own record; a leaf container is judged through the records beneath
    // it. A JUnit 4 runner on the vintage engine is a container whose children are the tests its
    // description lists at discovery, but a runner may report a test at run time its description
    // never listed (vintage registers it as dynamic). Only that test's record reaches the change.
    @Test
    fun `a test a vintage runner reports only at run time is selected through its runner`(@TempDir dir: File) {
        // Gradle 9 files the listed test under the runner's class beside the one it reports at run
        // time, and a target's result must hold one test case.
        assumeTrue(FunctionalGradle.version == "8.14", "runs in the 8.14 suite only")
        val runner = source(
            "src/test/java/dev/sample/GrowingRunner.java",
            """
            package dev.sample;
            import org.junit.runner.Description;
            import org.junit.runner.Runner;
            import org.junit.runner.manipulation.Filter;
            import org.junit.runner.manipulation.Filterable;
            import org.junit.runner.notification.Failure;
            import org.junit.runner.notification.RunNotifier;
            public class GrowingRunner extends Runner implements Filterable {
                private final Class<?> type;
                private final Description placeholder = Description.createTestDescription(Other.class, "placeholder");
                private boolean placeholderKept = true;
                public GrowingRunner(Class<?> type) { this.type = type; }
                @Override public Description getDescription() {
                    Description suite = Description.createSuiteDescription(type);
                    if (placeholderKept) suite.addChild(placeholder);
                    return suite;
                }
                @Override public void filter(Filter filter) { placeholderKept = filter.shouldRun(placeholder); }
                @Override public void run(RunNotifier notifier) {
                    if (placeholderKept) {
                        notifier.fireTestStarted(placeholder);
                        new Other().one();
                        notifier.fireTestFinished(placeholder);
                    }
                    Description grown = Description.createTestDescription(type, "reverses");
                    notifier.fireTestStarted(grown);
                    try {
                        if (!"cba".equals(new Codec().encode("abc"))) throw new AssertionError("not reversed");
                    } catch (Throwable failure) {
                        notifier.fireTestFailure(new Failure(grown, failure));
                    }
                    notifier.fireTestFinished(grown);
                }
            }
            """,
        )
        val target = source(
            "src/test/java/dev/sample/A1GrowingTest.java",
            "package dev.sample;\n@org.junit.runner.RunWith(GrowingRunner.class)\npublic class A1GrowingTest {}",
        )
        val build = minimalBuild.replace(
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n" +
                "testImplementation(\"junit:junit:4.13.2\")\ntestRuntimeOnly(\"org.junit.vintage:junit-vintage-engine\")",
        ).replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }")
        val result = attempt(
            dir, "dev.sample.A1GrowingTest", Aim.Row("CLASS_RUNS_WHOLE"),
            listOf(codec, other, first, runner, target, codecTest),
            buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a listed vintage test the change cannot reach runs whole when
    // the map recorded a run-time test under its runner. Vintage files a run-time test under the
    // listed suite description of the test's own class when the runner has one, not under the
    // runner, so the map names that suite. A listed test outside it may be the one that reports the
    // run-time test, and leaving it out stops the runner from reporting it.
    @Test
    fun `a test a vintage runner reports at run time under a suite of its class is selected through its runner`(@TempDir dir: File) {
        // Gradle 9 files the listed test under the runner's class beside the one it reports at run
        // time, and a target's result must hold one test case.
        assumeTrue(FunctionalGradle.version == "8.14", "runs in the 8.14 suite only")
        val runner = source(
            "src/test/java/dev/sample/GroupingRunner.java",
            """
            package dev.sample;
            import org.junit.runner.Description;
            import org.junit.runner.Runner;
            import org.junit.runner.manipulation.Filter;
            import org.junit.runner.manipulation.Filterable;
            import org.junit.runner.manipulation.NoTestsRemainException;
            import org.junit.runner.notification.Failure;
            import org.junit.runner.notification.RunNotifier;
            /** Groups listed tests under one suite per class; a feature reports its iterations as it runs them. */
            public class GroupingRunner extends Runner implements Filterable {
                private final Class<?> type;
                private final Description feature = Description.createTestDescription(Other.class, "feature");
                private final Description listed = Description.createTestDescription(Other.class, "listed");
                private boolean featureKept = true;
                private boolean listedKept = true;
                public GroupingRunner(Class<?> type) { this.type = type; }
                @Override public Description getDescription() {
                    Description root = Description.createSuiteDescription("grouped");
                    if (featureKept) root.addChild(feature);
                    Description group = Description.createSuiteDescription(type);
                    if (listedKept) group.addChild(listed);
                    root.addChild(group);
                    return root;
                }
                @Override public void filter(Filter filter) throws NoTestsRemainException {
                    featureKept &= filter.shouldRun(feature);
                    listedKept &= filter.shouldRun(listed);
                    if (!featureKept && !listedKept) throw new NoTestsRemainException();
                }
                @Override public void run(RunNotifier notifier) {
                    if (featureKept) {
                        notifier.fireTestStarted(feature);
                        new Other().one();
                        notifier.fireTestFinished(feature);
                        Description iteration = Description.createTestDescription(type, "reverses");
                        notifier.fireTestStarted(iteration);
                        try {
                            if (!"cba".equals(new Codec().encode("abc"))) throw new AssertionError("not reversed");
                        } catch (Throwable failure) {
                            notifier.fireTestFailure(new Failure(iteration, failure));
                        }
                        notifier.fireTestFinished(iteration);
                    }
                    if (listedKept) {
                        notifier.fireTestStarted(listed);
                        new Other().one();
                        notifier.fireTestFinished(listed);
                    }
                }
            }
            """,
        )
        val target = source(
            "src/test/java/dev/sample/A1GroupedTest.java",
            "package dev.sample;\n@org.junit.runner.RunWith(GroupingRunner.class)\npublic class A1GroupedTest {}",
        )
        val build = minimalBuild.replace(
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
            "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n" +
                "testImplementation(\"junit:junit:4.13.2\")\ntestRuntimeOnly(\"org.junit.vintage:junit-vintage-engine\")",
        ).replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }")
        val result = attempt(
            dir, "dev.sample.A1GroupedTest", Aim.Row("CLASS_RUNS_WHOLE"),
            listOf(codec, other, first, runner, target, codecTest),
            buildScript = build,
        ) { changeCodec(it) }

        // The listed test runs after the run-time one, in its JVM, so its own row is
        // SHARES_JVM_WITH_CHANGE; the feature that reports the run-time test is kept whole.
        assertOutcome(Outcome.OFF_TARGET, result)
        assertTrue("(CLASS_RUNS_WHOLE, [class-runs-whole])" in result.why, result.why)
    }

    private val vintageBuild = minimalBuild.replace(
        "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
        "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n" +
            "testImplementation(\"junit:junit:4.13.2\")\ntestRuntimeOnly(\"org.junit.vintage:junit-vintage-engine\")",
    )

    /** A JUnit 4 class whose one test runs Other, and whose @AfterClass alone runs Codec. */
    private val afterClassTarget = source(
        "src/test/java/dev/sample/A1AfterClassTest.java",
        """
        package dev.sample;
        import org.junit.AfterClass;
        import org.junit.Test;
        import static org.junit.Assert.assertEquals;
        public class A1AfterClassTest {
            @Test public void usesOther() { assertEquals(1, new Other().one()); }
            @AfterClass public static void checksCodec() {
                if (!"cba".equals(new Codec().encode("abc"))) throw new AssertionError("not reversed");
            }
        }
        """,
    )

    // Track: code reading. Boundary: a window between tests belongs to the classes on either side
    // of it, read from each test's id. A vintage id names no class, so a window after a vintage
    // test belongs to no test whatever follows it: a JUnit 4 class whose @AfterClass alone runs
    // the change, followed in its JVM by a Jupiter class, is not read as that Jupiter class's
    // setup, and every test of the JVM runs, the class whose teardown it was included.
    @Test
    fun `a vintage class whose @AfterClass alone runs the change before a Jupiter class still runs`(@TempDir dir: File) {
        val build = vintageBuild.replace(
            "testImplementation(\"junit:junit:4.13.2\")",
            "testImplementation(\"junit:junit:4.13.2\")\ntestImplementation(\"org.junit.platform:junit-platform-suite\")",
        ).replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform { includeEngines(\"junit-platform-suite\") } }")
        fun suite(name: String, engine: String, selected: String) = source(
            "src/test/java/dev/sample/$name.java",
            """
            package dev.sample;
            import org.junit.platform.suite.api.IncludeEngines;
            import org.junit.platform.suite.api.SelectClasses;
            import org.junit.platform.suite.api.Suite;
            @Suite
            @IncludeEngines("$engine")
            @SelectClasses($selected.class)
            public class $name {}
            """,
        )
        val jupiterAfter = source(
            "src/test/java/dev/sample/A2JupiterTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A2JupiterTest { @Test void usesOther() { assertEquals(1, new Other().one()); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1AfterClassTest", Aim.Forced("startup-coverage"),
            listOf(
                codec, other, first, afterClassTarget, jupiterAfter,
                suite("S0FirstSuite", "junit-jupiter", "A0UnrelatedTest"),
                suite("S1VintageSuite", "junit-vintage", "A1AfterClassTest"),
                suite("S2JupiterSuite", "junit-jupiter", "A2JupiterTest"),
            ),
            buildScript = build,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a window between tests belongs to the classes on either side
    // of it, read from each test's id; a vintage id carries no class segment, so a window between
    // two vintage classes, or after the last, belongs to no test. Startup coverage narrows only when
    // the touches date it to each JVM's start. An @AfterClass that alone runs the change runs after
    // its class's test, so the touch is undated, and the run forces: no window could select the
    // class whose teardown it was.
    @Test
    fun `a vintage class whose @AfterClass alone runs the change runs every test as startup coverage`(@TempDir dir: File) {
        val vintageFirst = source(
            "src/test/java/dev/sample/A0VintageTest.java",
            """
            package dev.sample;
            import org.junit.Test;
            import static org.junit.Assert.assertEquals;
            public class A0VintageTest { @Test public void runsFirst() { assertEquals(1, new Other().one()); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1AfterClassTest", Aim.Forced("startup-coverage"),
            listOf(codec, other, vintageFirst, afterClassTarget),
            buildScript = vintageBuild,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: Spock evaluates a feature's condition closure at discovery,
    // before any specification starts, so its coverage belongs to no test; a closure the map has no
    // annotation record of forces. Here the closure is added to another specification's feature,
    // a @Requires rather than an @IgnoreIf, and it sets state the target's feature reads.
    @Test
    fun `a Requires closure added to another specification that sets shared state forces`(@TempDir dir: File) {
        val build = """
            plugins {
                groovy
                jacoco
                id("io.github.zeuspizza.yoriwake")
            }
            repositories { mavenCentral() }
            dependencies {
                testImplementation("org.spockframework:spock-core:2.3-groovy-4.0")
                testImplementation("org.apache.groovy:groovy:4.0.22")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            // Groovy 4.0.22 cannot read Java 25 class files.
            java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
            tasks.test { useJUnitPlatform() }
        """.trimIndent()
        fun spec(name: String, body: String) = source(
            "src/test/groovy/dev/sample/$name.groovy",
            """
            package dev.sample
            import spock.lang.Specification
            class $name extends Specification {
            $body
            }
            """,
        )
        val flags = source("src/test/groovy/dev/sample/Flags.groovy", "package dev.sample\nclass Flags { static String mode = 'a' }")
        val result = attempt(
            dir, "dev.sample.A1ModeSpec", Aim.Forced("annotations-unrecorded"),
            listOf(
                other, flags,
                spec("A0UnrelatedSpec", "def \"runs first\"() { expect: new Other().one() == 1 }"),
                spec("A1ModeSpec", "def \"reads the mode\"() { expect: Flags.mode == 'a' }"),
                spec("A2OtherSpec", "def \"runs\"() { expect: new Other().one() == 1 }"),
            ),
            buildScript = build,
        ) {
            val file = File(it, "src/test/groovy/dev/sample/A2OtherSpec.groovy")
            file.writeText(file.readText().replace("def \"runs\"()", "@spock.lang.Requires({ Flags.mode = 'b'; true })\n    def \"runs\"()"))
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a suite whose runner cannot leave out one of its tests is told by
    // a `suite()` method, `AllTests` or a runner that is not Filterable. A custom runner that hands
    // JUnit 3's own class runner a suite with no name is none of them, yet dropping one test changes
    // that suite's description, so the test beside it, which reaches the change, may not run at all.
    @Test
    fun `a reached test of an unnamed JUnit 3 suite a custom runner builds runs`(@TempDir dir: File) {
        val suiteRunner = source(
            "src/test/java/dev/sample/UnnamedSuiteRunner.java",
            """
            package dev.sample;
            import junit.framework.TestSuite;
            import org.junit.internal.runners.JUnit38ClassRunner;
            public class UnnamedSuiteRunner extends JUnit38ClassRunner {
                public UnnamedSuiteRunner(Class<?> type) { super(cases()); }
                private static TestSuite cases() {
                    TestSuite all = new TestSuite();
                    all.addTest(new OtherCase("testOne"));
                    all.addTest(new CodecCase("testReverses"));
                    return all;
                }
            }
            """,
        )
        fun case(name: String, test: String, body: String) = source(
            "src/test/java/dev/sample/$name.java",
            """
            package dev.sample;
            public class $name extends junit.framework.TestCase {
                public $name(String name) { super(name); }
                public void $test() { $body }
            }
            """,
        )
        val suite = source(
            "src/test/java/dev/sample/A1UnnamedSuite.java",
            "package dev.sample;\n@org.junit.runner.RunWith(UnnamedSuiteRunner.class)\npublic class A1UnnamedSuite {}",
        )
        // Only the classes named `A...`, so nothing runs the suite's cases on their own; each in its own
        // JVM, or the unrelated class is selected when it runs after the suite.
        val build = vintageBuild.replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1; include(\"**/A*.class\") }")
        // Not through `attempt`: Gradle files both of the suite's tests under the suite's class, and a
        // target's result must hold one test case.
        build(
            dir, "build.gradle.kts" to build, codec, other, first, suiteRunner, suite, classOrderByName,
            case("OtherCase", "testOne", "assertEquals(1, new Other().one());"),
            case("CodecCase", "testReverses", "assertEquals(\"cba\", new Codec().encode(\"abc\"));"),
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "base")
        runner(dir, "test").build()
        val results = File(dir, "build/test-results/test/TEST-dev.sample.A1UnnamedSuite.xml")
        check("testReverses" in results.readText()) { "the suite's reached test did not run when the map was recorded" }
        File(dir, "build/test-results").deleteRecursively()
        changeCodec(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output

        assertTrue(results.isFile && "testReverses" in results.readText(), "the test reaching the change was lost:\n$output")
        assertTrue("<failure" in results.readText(), results.readText())
        assertTrue("dev.sample.A0UnrelatedTest" !in ranTests(dir), "nothing was left out:\n$output")
    }

    // Track: code reading. Boundary: a Filterable runner is taken to drop the test it is asked to and
    // run the one beside it. JUnitParams lists each parameterised method as a suite of its own and
    // filters by method, so one method left out must not cost the other its iterations.
    @Test
    fun `a parameterised method of a JUnitParams class runs beside one left out`(@TempDir dir: File) {
        val params = source(
            "src/test/java/dev/sample/A1ParamsTest.java",
            """
            package dev.sample;
            import static org.junit.Assert.assertEquals;
            @org.junit.runner.RunWith(junitparams.JUnitParamsRunner.class)
            public class A1ParamsTest {
                @org.junit.Test @junitparams.Parameters({"1", "2"}) public void aOther(int n) { assertEquals(1, new Other().one()); }
                @org.junit.Test @junitparams.Parameters({"abc", "xbc"}) public void reverses(String s) { assertEquals(3, new Codec().encode(s).length()); }
            }
            """,
        )
        val build = vintageBuild.replace("junit:junit:4.13.2\")", "junit:junit:4.13.2\")\ntestImplementation(\"pl.pragmatists:JUnitParams:1.1.1\")")
            .replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }")
        // As in the attempt on an unnamed suite: both methods are filed under one class.
        build(dir, "build.gradle.kts" to build, codec, other, first, params, classOrderByName)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "base")
        runner(dir, "test").build()
        val results = File(dir, "build/test-results/test/TEST-dev.sample.A1ParamsTest.xml")
        check("reverses" in results.readText()) { "the reached method did not run when the map was recorded" }
        File(dir, "build/test-results").deleteRecursively()
        changeCodec(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output

        assertTrue(results.isFile && Regex("<failure ").findAll(results.readText()).count() == 2, "the test reaching the change was lost:\n$output")
        assertTrue("dev.sample.A0UnrelatedTest" !in ranTests(dir), "nothing was left out:\n$output")
    }

    private val testNgBuild = minimalBuild.replace(
        "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")",
        "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")\n" +
            "testImplementation(\"org.testng:testng:7.10.2\")\ntestRuntimeOnly(\"org.junit.support:testng-engine:1.1.0\")",
    )

    private val login = source(
        "src/test/java/dev/sample/A1LoginTest.java",
        """
        package dev.sample;
        import org.testng.annotations.Test;
        import static org.testng.Assert.assertEquals;
        public class A1LoginTest { @Test(groups = "login") public void logsIn() { assertEquals(new Other().one(), 1); } }
        """,
    )

    /** A TestNG test the change does not reach and none depends on, run before any that loads the change. */
    private val aside = source(
        "src/test/java/dev/sample/A0AsideTest.java",
        """
        package dev.sample;
        import org.testng.annotations.Test;
        import static org.testng.Assert.assertEquals;
        public class A0AsideTest { @Test(priority = -1) public void standsAside() { assertEquals(new Other().one(), 1); } }
        """,
    )

    /** Codec written another way: a change that reaches its tests and fails none. */
    private fun rewriteCodec(dir: File) =
        File(dir, codec.first).writeText(codec.second.replace("new StringBuilder(s)", "new StringBuilder(\"\" + s)"))

    /**
     * A harmless change reaches only the test [dependsOn] is put on, in a class beside [login]'s: it runs
     * with the tests [kept] for it, `Class.method` each.
     */
    private fun dependent(
        dir: File, dependsOn: String, earlier: String = "", kept: Set<String> = setOf("A1LoginTest.logsIn"),
        others: List<Pair<String, String>> = listOf(login), build: String = testNgBuild,
    ) {
        val order = source(
            "src/test/java/dev/sample/B2OrderTest.java",
            """
            package dev.sample;
            import org.testng.annotations.Test;
            import static org.testng.Assert.assertEquals;
            public class B2OrderTest {
                $earlier
                @Test($dependsOn) public void orders() { assertEquals(new Codec().encode("abc"), "cba"); }
            }
            """,
        )
        val runs = selectingAndFull(dir, build, listOf(codec, other, aside, order) + others) { rewriteCodec(it) }

        assertTrue(!runs.fullFails, "the change fails a test")
        // TestNG orders the classes of one JVM as it likes: where the test aside came after the change was loaded, it runs for that alone.
        val sharing = runs.reasons.any { (id, reason) -> "A0AsideTest" in id && reason.startsWith("SHARES_JVM_WITH_CHANGE") }
        assertTrue("dev.sample.A0AsideTest" !in runs.ran || sharing, "nothing was left out: ${runs.ran}")
        assertTrue(!runs.selectingFails && "dev.sample.B2OrderTest" in runs.ran, "the dependent test did not run: ${runs.ran}\n${runs.output}")
        val dependedOn = runs.reasons.filterValues { it == "DEPENDED_ON:depended-on" }.keys
            .map { it.substringAfter("[class:dev.sample.").replace("]/[method:", ".").removeSuffix("()]") }.toSet()
        assertTrue(dependedOn == kept, "kept for the dependent test: ${runs.reasons}")
        assertTrue("depended-on=${kept.size}" in runs.output, runs.output)
    }

    // Track: code reading. Boundary: each TestNG test is judged alone, and TestNG refuses to run any
    // when one it runs depends on a group no test it holds is in.
    @Test
    fun `a TestNG test that depends on a group whose test is left out still runs`(@TempDir dir: File) {
        dependent(dir, "dependsOnGroups = \"login\"")
    }

    // Track: code reading. Boundary: as above, for a test that names a method of another class.
    @Test
    fun `a TestNG test that depends on another class's method that is left out still runs`(@TempDir dir: File) {
        dependent(dir, "dependsOnMethods = \"dev.sample.A1LoginTest.logsIn\"")
    }

    // Track: code reading. Boundary: as above within one class, by the name of the method it depends on.
    @Test
    fun `a TestNG test that depends on a method that is left out still runs`(@TempDir dir: File) {
        // A test JVM for each class: TestNG may run this one first, and the change would reach what follows.
        dependent(
            dir, "dependsOnMethods = \"opens\"", "@Test public void opens() { assertEquals(new Other().one(), 1); }",
            kept = setOf("B2OrderTest.opens"), build = "$testNgBuild\ntasks.test { setForkEvery(1) }",
        )
    }

    // Track: code reading. Boundary: what a kept test depends on may depend on a third, here by a group
    // whose test needs one of another class, itself one of its superclass's.
    @Test
    fun `a TestNG test at the end of a chain across classes that is left out still runs`(@TempDir dir: File) {
        fun ng(name: String, body: String, of: String = "") = source(
            "src/test/java/dev/sample/$name.java",
            """
            package dev.sample;
            import org.testng.annotations.Test;
            import static org.testng.Assert.assertEquals;
            public class $name $of { $body }
            """,
        )
        dependent(
            dir, "dependsOnGroups = \"log.*\"", kept = setOf("A1LoginTest.logsIn", "A2SeedTest.seeds", "A2SeedTest.creates"),
            others = listOf(
                ng("A1LoginTest", "@Test(groups = \"login\", dependsOnMethods = \"dev.sample.A2SeedTest.seeds\") public void logsIn() { assertEquals(new Other().one(), 1); }"),
                ng("SeedBase", "@Test public void creates() { assertEquals(new Other().one(), 1); }"),
                ng("A2SeedTest", "@Test(dependsOnMethods = \"creates\") public void seeds() { assertEquals(new Other().one(), 1); }", "extends SeedBase"),
            ),
        )
    }

    // Track: code reading. Boundary: TestNG calls a data provider before the invocation it feeds, and
    // here the provider alone runs the change, in a class of its own.
    @Test
    fun `a TestNG test whose data provider in another class runs the change runs`(@TempDir dir: File) {
        val rows = source(
            "src/test/java/dev/sample/Rows.java",
            """
            package dev.sample;
            import org.testng.annotations.DataProvider;
            public class Rows {
                @DataProvider(name = "words") public static Object[][] words() { return new Object[][] {{new Codec().encode("abc")}}; }
            }
            """,
        )
        val fed = source(
            "src/test/java/dev/sample/B2FedTest.java",
            """
            package dev.sample;
            import org.testng.annotations.Test;
            import static org.testng.Assert.assertEquals;
            public class B2FedTest {
                @Test(dataProvider = "words", dataProviderClass = Rows.class) public void reads(String word) { assertEquals(word, "cba"); }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.B2FedTest", Aim.Forced("startup-coverage"),
            listOf(codec, other, login, rows, fed), buildScript = testNgBuild,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** What a selecting run and a run of every test did after one change, for a failure no test class reports. */
    private class Runs(
        val selectingFails: Boolean,
        val fullFails: Boolean,
        val ran: Set<String>,
        val output: String,
        /** Each test's reason in the decision record, and the rules it names, by id. */
        val reasons: Map<String, String>,
    ) {
        /** What decided the one test whose id holds [part]. */
        fun reasonOf(part: String) = reasons.entries.single { part in it.key }.value
    }

    /** As [attempt], for a target that fails in its container, or did not pass when the map was recorded. */
    private fun selectingAndFull(
        dir: File,
        buildScript: String,
        sources: List<Pair<String, String>>,
        change: (File) -> Unit,
    ): Runs {
        build(dir, "build.gradle.kts" to buildScript, *sources.toTypedArray())
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "base")
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        change(dir)
        val selecting = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run()
        val ran = ranTests(dir)
        val reasons = reasonsAndRules(dir)
        File(dir, "build/test-results").deleteRecursively()
        val full = runner(dir, "test", "--rerun", "-Pyoriwake.disabled").run()
        fun failed(run: org.gradle.testkit.runner.BuildResult) =
            run.task(":test")?.outcome == org.gradle.testkit.runner.TaskOutcome.FAILED
        return Runs(failed(selecting), failed(full), ran, selecting.output, reasons)
    }

    private fun reasonsAndRules(dir: File): Map<String, String> {
        val lines = File(dir, ".gradle/yoriwake").walkTopDown().filter { it.isFile && it.name.startsWith("decisions.tsv") }
            .flatMap { it.readLines() }.toList()
        val prefix = io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RULES_LINE_PREFIX
        val rules = lines.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix).split("\t") }.associate { it[0] to it.drop(1).joinToString(",") }
        return lines.filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split("\t") }.filter { it.size >= 3 }
            .associate { it[0] to it[2] + rules[it[0]]?.let { named -> ":$named" }.orEmpty() }.also { println("DECIDED $it") }
    }

    private fun platformSuite(name: String, body: String = "", vararg selected: String) = source(
        "src/test/java/dev/sample/$name.java",
        """
        package dev.sample;
        import org.junit.platform.suite.api.AfterSuite;
        import org.junit.platform.suite.api.SelectClasses;
        import org.junit.platform.suite.api.Suite;
        @Suite
        @SelectClasses({${selected.joinToString { "$it.class" }}})
        public class $name { $body }
        """,
    )

    private fun usesOther(name: String) = source(
        "src/test/java/dev/sample/$name.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class $name { @Test void usesOther() { assertEquals(1, new Other().one()); } }
        """,
    )

    /** Only the suites run, and the inner ones only within an outer one. */
    private val suitesOnly = suiteBuild + "\n" +
        "tasks.test { useJUnitPlatform { includeEngines(\"junit-platform-suite\") }; exclude(\"**/Inner*\") }"

    private fun inspectsCodec() =
        "for (var m : Codec.class.getDeclaredMethods()) if (m.getName().equals(\"size\")) throw new IllegalStateException(\"another method\");"

    private fun addMethod(dir: File) {
        val file = File(dir, codec.first)
        file.writeText(file.readText().replace("public class Codec {", "public class Codec { public int size() { return 0; }"))
    }

    // Track: code reading. Boundary: a suite whose tests are all left out is removed with its
    // @AfterSuite, the inner one first and then the one around it. The outer suite's @AfterSuite alone
    // inspects the change, and its only test is the inner suite's.
    @Test
    fun `an outer suite whose @AfterSuite alone inspects the change is not removed with its inner suite`(@TempDir dir: File) {
        val runs = selectingAndFull(
            dir, suitesOnly,
            listOf(
                codec, other, first, usesOther("M1MemberTest"), usesOther("Z9LastTest"),
                platformSuite("S0FirstSuite", "", "A0UnrelatedTest"),
                platformSuite("InnerSuite", "", "M1MemberTest"),
                platformSuite("S1OuterSuite", "@AfterSuite static void after() { ${inspectsCodec()} }", "InnerSuite"),
                platformSuite("S2LastSuite", "", "Z9LastTest"),
            ),
        ) { addMethod(it) }

        assertTrue(runs.fullFails, "the change fails no suite")
        assertTrue("dev.sample.A0UnrelatedTest" !in runs.ran, "nothing was left out: ${runs.ran}")
        assertTrue(runs.selectingFails, "the outer suite was removed: ${runs.ran}")
        assertTrue("shares-jvm-changed-class" in runs.reasonOf("[suite:dev.sample.S1OuterSuite]"), runs.reasons.toString())
    }

    // Track: code reading. Boundary: a class with a JUnit 3 suite() runs not at all once every test in
    // it is left out, its TestSetup included. Here the TestSetup's teardown alone inspects the change.
    @Test
    fun `a JUnit 3 suite whose TestSetup alone inspects the change in its teardown still runs`(@TempDir dir: File) {
        val leaf = source(
            "src/test/java/dev/sample/LeafCase.java",
            """
            package dev.sample;
            public class LeafCase extends junit.framework.TestCase { public void testOther() { assertEquals(1, new Other().one()); } }
            """,
        )
        val decorated = source(
            "src/test/java/dev/sample/A1DecoratedSuite.java",
            """
            package dev.sample;
            import junit.extensions.TestSetup;
            import junit.framework.Test;
            import junit.framework.TestSuite;
            public class A1DecoratedSuite {
                public static Test suite() {
                    return new TestSetup(new TestSuite(LeafCase.class)) {
                        @Override protected void tearDown() { ${inspectsCodec()} }
                    };
                }
            }
            """,
        )
        val build = vintageBuild.replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); exclude(\"**/LeafCase*\") }")
        val runs = selectingAndFull(dir, build, listOf(codec, other, first, leaf, decorated, usesOther("Z9LastTest"))) { addMethod(it) }

        assertTrue(runs.fullFails, "the change fails no suite")
        assertTrue("dev.sample.A0UnrelatedTest" !in runs.ran || "full-run=" in runs.output, runs.output)
        assertTrue(runs.selectingFails, "the suite was left out: ${runs.ran}")
    }

    // Track: code reading. Boundary: a suite is removed when no container left in it may register a
    // test later. The inner suite's plain test is left out, and its factory registers the reached test
    // only as it runs.
    @Test
    fun `an inner suite left with only a test factory the change reaches still runs`(@TempDir dir: File) {
        val factory = source(
            "src/test/java/dev/sample/M2FactoryTest.java",
            """
            package dev.sample;
            import java.util.stream.Stream;
            import org.junit.jupiter.api.DynamicTest;
            import org.junit.jupiter.api.TestFactory;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class M2FactoryTest {
                @TestFactory Stream<DynamicTest> words() {
                    return Stream.of("abc").map(word -> DynamicTest.dynamicTest(word, () -> assertEquals("cba", new Codec().encode(word))));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.M2FactoryTest", Aim.Row("reaches-change"),
            listOf(
                codec, other, usesOther("M1MemberTest"), factory,
                platformSuite("InnerSuite", "", "M1MemberTest", "M2FactoryTest"),
                platformSuite("S1OuterSuite", "", "InnerSuite"),
            ),
            buildScript = suitesOnly,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a suite hides a class template's tests from selection, so none of
    // them holds the suite; the template must. Its constructor argument alone comes from the change.
    @Test
    fun `an inner suite left with only a parameterised class the change reaches still runs`(@TempDir dir: File) {
        val template = source(
            "src/test/java/dev/sample/M2ParamsTest.java",
            """
            package dev.sample;
            import java.util.stream.Stream;
            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.params.ParameterizedClass;
            import org.junit.jupiter.params.provider.MethodSource;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            @ParameterizedClass @MethodSource("words")
            class M2ParamsTest {
                static Stream<String> words() { return Stream.of(new Codec().encode("abc")); }
                private final String word;
                M2ParamsTest(String word) { this.word = word; }
                @Test void reads() { assertEquals("cba", word); }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.M2ParamsTest", Aim.Forced("startup-coverage"),
            listOf(
                codec, other, usesOther("M1MemberTest"), template,
                platformSuite("InnerSuite", "", "M1MemberTest", "M2ParamsTest"),
                platformSuite("S1OuterSuite", "", "InnerSuite"),
            ),
            buildScript = suitesOnly.replace("5.11.4", "5.13.4"),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the tests beneath a class an assumption skipped are recorded as
    // aborted, a parameterised one in a nested class by its template alone. The assumption then holds
    // for a reason no map sees, a file under the build directory, beside a change that reaches nothing.
    @Test
    fun `a parameterised nested test its class's assumption skipped at capture runs after any change`(@TempDir dir: File) {
        val gated = source(
            "src/test/java/dev/sample/A1GatedTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.*;
            import org.junit.jupiter.params.ParameterizedTest;
            import org.junit.jupiter.params.provider.ValueSource;
            class A1GatedTest {
                @BeforeAll static void gate() { Assumptions.assumeTrue(new java.io.File("build/gate").exists()); }
                @Nested class Inner {
                    @ParameterizedTest @ValueSource(strings = "abc") void reads(String word) { Assertions.assertEquals("cba", word); }
                }
            }
            """,
        )
        val build = minimalBuild.replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }")
        val runs = selectingAndFull(dir, build, listOf(codec, other, first, gated, codecTest)) {
            File(it, "build/gate").writeText("open")
            File(it, codec.first).writeText(codec.second.replace("new StringBuilder(s)", "new StringBuilder(\"\" + s)"))
        }

        assertTrue(runs.fullFails, "the change fails no test")
        assertTrue("dev.sample.A0UnrelatedTest" !in runs.ran, "nothing was left out: ${runs.ran}")
        assertTrue(runs.selectingFails, "the skipped test was left out: ${runs.ran}")
        assertTrue("NOT_KNOWN_TO_PASS" in runs.reasonOf("[class:dev.sample.A1GatedTest]"), runs.reasons.toString())
    }

    // Track: code reading. Boundary: JUnit 5.14.5 names an inherited nested class by the class that
    // declares it. The edited subclass holds no test of its own; only the class above the nested one in
    // the id tells its test from its sibling's.
    @Test
    fun `an inherited nested test runs when the subclass that holds no test is edited`(@TempDir dir: File) {
        val base = source(
            "src/test/java/dev/sample/BaseChecks.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Nested;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            abstract class BaseChecks {
                abstract String word();
                @Nested class Inner { @Test void reverses() { assertEquals("cba", new Codec().encode(word())); } }
            }
            """,
        )
        fun sub(name: String) = source(
            "src/test/java/dev/sample/$name.java",
            "package dev.sample;\nclass $name extends BaseChecks { @Override String word() { return \"abc\"; } }",
        )
        val build = minimalBuild.replace("5.11.4", "5.14.5")
            .replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }")
        val runs = selectingAndFull(dir, build, listOf(codec, other, first, base, sub("B1SubTest"), sub("B2SubTest"))) {
            File(it, "src/test/java/dev/sample/B2SubTest.java").apply { writeText(readText().replace("\"abc\"", "\"abd\"")) }
        }

        assertTrue(runs.fullFails, "the change fails no test")
        assertTrue("dev.sample.A0UnrelatedTest" !in runs.ran, "nothing was left out: ${runs.ran}")
        assertTrue(runs.selectingFails, "the inherited test was left out: ${runs.ran}")
        assertTrue("REACHES_CHANGE" in runs.reasonOf("[class:dev.sample.B2SubTest]"), runs.reasons.toString())
    }

    private fun pinnedSuite(annotation: String, member: String = "M1ReaderTest") = source(
        "src/test/java/dev/sample/S1PinnedSuite.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Tag;
        import org.junit.platform.suite.api.SelectClasses;
        import org.junit.platform.suite.api.Suite;
        @Suite $annotation
        @SelectClasses($member.class)
        public class S1PinnedSuite {}
        """,
    )

    // Track: code reading. Boundary: a pin by tag is read from each test's own tags, and the suite
    // engine gives a suite's tags to no test in it. The suite's test reads what the map cannot see.
    @Test
    fun `a Platform suite tagged as always run runs its tests`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.M1ReaderTest", Aim.Row("ALWAYS_RUN"),
            listOf(
                codec, other, first, copyReader("M1ReaderTest"), codecTest,
                platformSuite("S0FirstSuite", "", "A0UnrelatedTest"),
                pinnedSuite("@Tag(\"yoriwake-always-run\")"),
                platformSuite("S2LastSuite", "", "A9CodecTest"),
            ),
            buildScript = suiteBuildReading(),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: as above, for a tag that names the path the suite depends on.
    @Test
    fun `a Platform suite tagged with the changed path runs its tests`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.M1ReaderTest", Aim.Row("DECLARES_CHANGED_PATH"),
            listOf(
                codec, other, first, copyReader("M1ReaderTest"), codecTest,
                platformSuite("S0FirstSuite", "", "A0UnrelatedTest"),
                pinnedSuite("@Tag(\"yoriwake-depends-on:src/main/java/dev/sample/Codec.java\")"),
                platformSuite("S2LastSuite", "", "A9CodecTest"),
            ),
            buildScript = suiteBuildReading(),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a pin that names a JUnit 4 suite's class keeps the tests it holds,
    // and a Platform suite is a class the build runs as well.
    @Test
    fun `a Platform suite alwaysRun names runs its tests`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.M1ReaderTest", Aim.Row("ALWAYS_RUN"),
            listOf(
                codec, other, first, copyReader("M1ReaderTest"), codecTest,
                platformSuite("S0FirstSuite", "", "A0UnrelatedTest"),
                pinnedSuite(""),
                platformSuite("S2LastSuite", "", "A9CodecTest"),
            ),
            buildScript = suiteBuildReading("yoriwake { alwaysRun.add(\"dev.sample.S1PinnedSuite\") }"),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a suite holds another through the suite engine again, so the test's
    // nearest suite is not the tagged one.
    @Test
    fun `a Platform suite tagged as always run runs the tests of the suite inside it`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.M1ReaderTest", Aim.Row("ALWAYS_RUN"),
            listOf(
                codec, other, first, copyReader("M1ReaderTest"), codecTest,
                platformSuite("S0FirstSuite", "", "A0UnrelatedTest"),
                platformSuite("InnerSuite", "", "M1ReaderTest"),
                pinnedSuite("@Tag(\"yoriwake-always-run\")", member = "InnerSuite"),
                platformSuite("S2LastSuite", "", "A9CodecTest"),
            ),
            buildScript = suiteBuildReading(),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    private fun suiteBuildReading(settings: String = "") =
        suitesOnly.replace("tasks.test {", "$copyCodec\ntasks.test {\n$readsCopy\n") + "\n" + settings

    // Track: code reading. Boundary: a scoped dependsOn entry keeps the tests whose names it matches. A
    // JUnit 4 suite's class names all it holds; here the class is a Platform suite's.
    @Test
    fun `a Platform suite a scoped dependsOn entry names runs its tests`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.M1ReaderTest", Aim.Row("DECLARES_CHANGED_PATH"),
            listOf(
                codec, other, first, copyReader("M1ReaderTest"), codecTest,
                platformSuite("S0FirstSuite", "", "A0UnrelatedTest"),
                pinnedSuite(""),
                platformSuite("S2LastSuite", "", "A9CodecTest"),
            ),
            buildScript = suiteBuildReading("yoriwake { dependsOn(\"test\", \"src/main/java/dev/sample/Codec.java\", \"dev.sample.S1PinnedSuite\") }"),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /**
     * Two subclasses inherit a nested test that reads what the map cannot see; [setting] names it under
     * the first one only. What decided the first, once the second is seen left out.
     */
    private fun namedUnderItsSubclass(dir: File, setting: String): String {
        val base = source(
            "src/test/java/dev/sample/BaseReads.java",
            """
            package dev.sample;
            import java.nio.file.*;
            import org.junit.jupiter.api.*;
            abstract class BaseReads {
                @Nested class Inner {
                    @Test void readsTheCopy() throws Exception {
                        Assertions.assertTrue(Files.readString(Paths.get(System.getProperty("codec.copy"))).contains("reverse().toString()"));
                    }
                }
            }
            """,
        )
        fun sub(name: String) = source("src/test/java/dev/sample/$name.java", "package dev.sample;\nclass $name extends BaseReads {}")
        val build = minimalBuild.replace("5.11.4", "5.14.5")
            .replace("tasks.test { useJUnitPlatform() }", "$copyCodec\ntasks.test {\n$readsCopy\nuseJUnitPlatform()\nforkEvery = 1\n}\nyoriwake { $setting }")
        val runs = selectingAndFull(dir, build, listOf(codec, other, first, base, sub("B1SubTest"), sub("B2SubTest"), codecTest)) { changeCodec(it) }

        assertTrue(runs.fullFails && runs.selectingFails, runs.output)
        assertTrue("SKIPPED" in runs.reasonOf("[class:dev.sample.B2SubTest]"), "the other subclass's test was not left out: ${runs.reasons}")
        assertTrue("[fq-nested-class:" in runs.reasons.keys.first { "B1SubTest" in it }, runs.reasons.toString())
        return runs.reasonOf("[class:dev.sample.B1SubTest]")
    }

    // Track: code reading. Boundary: JUnit 5.14.5 writes an inherited nested class by the class that
    // declares it, so a pin naming it under the subclass matches the name built from both segments.
    @Test
    fun `a pin naming an inherited nested class under its subclass keeps its test`(@TempDir dir: File) {
        val reason = namedUnderItsSubclass(dir, "alwaysRun.add(\"dev.sample.B1SubTest\\\$Inner\")")
        assertTrue("ALWAYS_RUN" in reason, reason)
    }

    // Track: code reading. Boundary: as above, for a scoped dependsOn entry.
    @Test
    fun `a scoped dependsOn entry naming an inherited nested class under its subclass keeps its test`(@TempDir dir: File) {
        val reason = namedUnderItsSubclass(
            dir, "dependsOn(\"test\", \"src/main/java/dev/sample/Codec.java\", \"dev.sample.B1SubTest\\\$Inner*\")",
        )
        assertTrue("DECLARES_CHANGED_PATH" in reason, reason)
    }

    // Track: code reading. Boundary: under narrowPlainRunners a class is judged by the tests its runner
    // lists. One runner reports a test it never listed; another class's test failed when the map was
    // recorded, and its retry was skipped by an assumption that holds later.
    @Test
    fun `plain JUnit 4 classes run for an unlisted test and for one skipped on its retry`(@TempDir dir: File) {
        val build = minimalBuild.replace("plugins {", "plugins {\n    id(\"org.gradle.test-retry\") version \"1.6.6\"")
            .replace("testImplementation(platform(\"org.junit:junit-bom:5.11.4\"))", "testImplementation(\"junit:junit:4.13.2\")")
            .replace("testImplementation(\"org.junit.jupiter:junit-jupiter\")", "").replace("testRuntimeOnly(\"org.junit.platform:junit-platform-launcher\")", "")
            .replace("tasks.test { useJUnitPlatform() }", "tasks.test { useJUnit(); forkEvery = 1; retry { maxRetries.set(1) } }\nyoriwake { narrowPlainRunners.set(true) }")
        fun plain(name: String, body: String, annotation: String = "") = source(
            "src/test/java/dev/sample/$name.java",
            "package dev.sample;\nimport org.junit.*;\nimport static org.junit.Assert.*;\n$annotation public class $name { $body }",
        )
        val runner = source(
            "src/test/java/dev/sample/AddingRunner.java",
            """
            package dev.sample;
            import org.junit.runner.Description;
            import org.junit.runner.notification.*;
            import org.junit.runners.BlockJUnit4ClassRunner;
            public class AddingRunner extends BlockJUnit4ClassRunner {
                public AddingRunner(Class<?> type) throws Exception { super(type); }
                @Override public void run(RunNotifier notifier) {
                    super.run(notifier);
                    Description added = Description.createTestDescription(getTestClass().getJavaClass(), "added");
                    notifier.fireTestStarted(added);
                    if (!"cba".equals(new Codec().encode("abc"))) notifier.fireTestFailure(new Failure(added, new AssertionError("not reversed")));
                    notifier.fireTestFinished(added);
                }
            }
            """,
        )
        val usesOther = "@Test public void usesOther() { assertEquals(1, new Other().one()); }"
        build(
            dir, "build.gradle.kts" to build, codec, other, runner, plain("A0PlainTest", usesOther),
            plain("B1AddingTest", usesOther, "@org.junit.runner.RunWith(AddingRunner.class)"),
            plain(
                "C2GatedTest",
                "@Test public void gated() { new Other().one(); if (new java.io.File(\"build/armed\").delete()) fail(\"armed\"); " +
                    "Assume.assumeTrue(new java.io.File(\"build/gate\").exists()); assertEquals(2, new Other().one()); }",
            ),
        )
        File(dir, "build").mkdirs()
        File(dir, "build/armed").writeText("")
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "base")
        runner(dir, "test").run()
        assertTrue(!File(dir, "build/armed").exists(), "the first round did not fail")
        File(dir, "build/test-results").deleteRecursively()
        File(dir, "build/gate").writeText("")
        changeCodec(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output
        val ran = ranTests(dir)
        val reasons = reasonsAndRules(dir)
        File(dir, "build/test-results").deleteRecursively()
        val full = runner(dir, "test", "--rerun", "-Pyoriwake.disabled").run().output

        assertTrue("B1AddingTest > added FAILED" in full && "C2GatedTest > gated FAILED" in full, full)
        assertTrue("dev.sample.A0PlainTest" !in ran, "nothing was left out: $ran $reasons\n$output")
        assertTrue("B1AddingTest > added FAILED" in output && "C2GatedTest > gated FAILED" in output, "$ran $reasons\n$output")
    }

    // Track: code reading. Boundary: TestNG off the Platform is never narrowed, the plain runners'
    // setting included, so a test and the one its group depends on both run.
    @Test
    fun `plain TestNG runs a reached test and the one it depends on under narrowPlainRunners`(@TempDir dir: File) {
        val order = source(
            "src/test/java/dev/sample/B2OrderTest.java",
            """
            package dev.sample;
            import org.testng.annotations.Test;
            import static org.testng.Assert.assertEquals;
            public class B2OrderTest {
                @Test(dependsOnGroups = "login") public void orders() { assertEquals(new Codec().encode("abc"), "cba"); }
            }
            """,
        )
        val build = testNgBuild.replace("useJUnitPlatform()", "useTestNG()") + "\nyoriwake { narrowPlainRunners.set(true) }"
        val runs = selectingAndFull(dir, build, listOf(codec, other, login, order)) { changeCodec(it) }

        assertTrue(runs.fullFails && runs.selectingFails, runs.output)
        assertTrue(runs.ran.containsAll(setOf("dev.sample.A1LoginTest", "dev.sample.B2OrderTest")), "${runs.ran}\n${runs.output}")
    }

    // Track: code reading. Boundary: the pinned class is in no test's id: a JUnit 4 suite holds it, and its `suite()` returns one test,
    // which carries the name of the suite above it.
    @Test
    fun `a pin on a JUnit 3 suite class that returns one test inside a suite keeps that test`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.AllSuitesTest", Aim.Row("always-run"),
            listOf(
                other, first, classOrderByName,
                source(
                    "src/test/java/dev/sample/OneCase.java",
                    "package dev.sample;\npublic class OneCase extends junit.framework.TestCase { public void testAbsent() { assertFalse(new java.io.File(\"build/absent\").exists()); } }",
                ),
                source(
                    "src/test/java/dev/sample/OneSuite.java",
                    "package dev.sample;\npublic class OneSuite { public static junit.framework.Test suite() { return new OneCase() { { setName(\"testAbsent\"); } }; } }",
                ),
                source(
                    "src/test/java/dev/sample/AllSuitesTest.java",
                    "package dev.sample;\n@org.junit.runner.RunWith(org.junit.runners.Suite.class) @org.junit.runners.Suite.SuiteClasses(OneSuite.class) public class AllSuitesTest {}",
                ),
            ),
            buildScript = vintageBuild + "\ntasks.test { filter { includeTestsMatching(\"*Test\") } }\nyoriwake { alwaysRun.add(\"dev.sample.OneSuite\") }\n",
        ) {
            File(it, "build/absent").writeText("")
            File(it, "src/main/java/dev/sample/Beside.java").writeText("package dev.sample;\npublic class Beside {}\n")
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }
}
