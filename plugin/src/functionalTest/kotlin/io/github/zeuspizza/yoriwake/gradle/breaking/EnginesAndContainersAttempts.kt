package io.github.zeuspizza.yoriwake.gradle.breaking

import io.github.zeuspizza.yoriwake.gradle.FunctionalGradle
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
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
}
