package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the tool does on test engines it was not built against.
 *
 * The capture listener and the selection filter are both found by `ServiceLoader` from the JUnit
 * Platform. An engine that runs on the Platform gets both for free. An engine that does not — TestNG
 * — gets neither, and the tool then captures nothing, builds no map, and lets every run proceed
 * normally. Safe, and indistinguishable from working.
 *
 * These tests make that distinguishable: each asserts records reach the map.
 */
class EngineSupportTest {

    private fun runner(dir: File, vararg args: String) =
        GradleRunner.create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withGradleVersion(FunctionalGradle.version)
            .withTestKitDir(FunctionalGradle.testKitDir())
            .withArguments(*args, "--configuration-cache", "--stacktrace", "--no-watch-fs")
            .forwardOutput()

    private fun project(dir: File, dependencies: String, testConfig: String, vararg sources: Pair<String, String>) {
        File(dir, "settings.gradle.kts").writeText("""rootProject.name = "engine"""")
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                java
                jacoco
                id("io.github.zeuspizza.yoriwake")
            }
            repositories { mavenCentral() }
            dependencies {
            $dependencies
            }
            tasks.test { $testConfig }
            """.trimIndent()
        )
        sources.forEach { (path, content) ->
            File(dir, path).parentFile.mkdirs()
            File(dir, path).writeText(content)
        }
    }

    private val subject = "src/main/java/dev/engine/Subject.java" to """
        package dev.engine;
        public class Subject {
            public int twice(int n) { return n * 2; }
        }
    """.trimIndent()

    @Test
    fun `a JUnit 4 suite on the vintage engine is captured`(@TempDir dir: File) {
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("junit:junit:4.13.2")
                testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            "useJUnitPlatform()",
            subject,
            "src/test/java/dev/engine/SubjectTest.java" to """
                package dev.engine;
                import org.junit.Test;
                import static org.junit.Assert.assertEquals;
                public class SubjectTest {
                    @Test public void doubles() { assertEquals(2, new Subject().twice(1)); }
                }
            """.trimIndent(),
        )

        val output = runner(dir, "test").build().output

        assertContains(output, "map updated:")
        val map = File(dir, ".gradle/yoriwake").listFiles()?.singleOrNull(File::isDirectory)
        assertTrue(map != null && File(map, "coverage.tsv").readText().contains("dev.engine.Subject"))
    }

    private fun git(dir: File, vararg args: String) {
        val exit = ProcessBuilder("git", "-c", "user.email=t@example.com", "-c", "user.name=t", *args)
            .directory(dir).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
        assertEquals(0, exit, "git ${args.joinToString(" ")} failed")
    }

    private fun ranTests(dir: File): Set<String> =
        File(dir, "build/test-results/test").listFiles { f: File -> f.name.endsWith(".xml") }.orEmpty()
            .map { it.name.removePrefix("TEST-").removeSuffix(".xml") }.toSet()

    /**
     * Captures, asserts the map holds the subjects' coverage, then changes the subject only the
     * spec that ran last reaches, and asserts a selecting run judges every spec from the map and
     * runs that spec, plus [alsoRuns]. The last, because a change also selects every test that ran
     * after its class was first loaded in the same JVM, and an engine's spec order is its own.
     *
     * [changes] maps each spec's simple name to its subject's path and a changed source for it.
     */
    private fun assertCapturedAndSelected(
        dir: File,
        changes: Map<String, Pair<String, String>>,
        alsoRuns: Set<String> = emptySet(),
    ) {
        File(dir, ".gitignore").writeText("build/\n.gradle/\n.kotlin/\n")
        git(dir, "init")
        git(dir, "commit", "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")

        val output = runner(dir, "test").build().output

        val map = File(dir, ".gradle/yoriwake").listFiles()?.singleOrNull(File::isDirectory)
        assertTrue(
            map != null && File(map, "coverage.tsv").readText().contains("dev.engine.Alpha"),
            "coverage was not captured; output: $output",
        )
        val positions = File(map, AgentContract.POSITIONS_FILE).readLines().filter(String::isNotBlank)
            .map { it.split('\t') }
        val last = changes.keys.maxBy { spec ->
            positions.filter { it[2].contains(".$spec") }.maxOfOrNull { it[1].toInt() }
                ?: error("$spec has no position in the map: $positions")
        }
        val (path, changed) = changes.getValue(last)
        File(dir, path).writeText(changed)
        File(dir, "build/test-results").deleteRecursively()

        val selecting = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(selecting, "selecting against")
        val decisions = File(map, AgentContract.DECISIONS_FILE).readText()
        assertContains(decisions, "#!outcome\tnarrowed", message = "no spec was judged from the map")
        assertEquals(
            (alsoRuns + last).map { "dev.engine.$it" }.toSet(), ranTests(dir),
            "the selecting run ran another set of specs: $decisions",
        )
    }

    @Test
    fun `a Spock specification is captured and selected`(@TempDir dir: File) {
        // Spock 2 runs on the JUnit Platform, so ServiceLoader should find the listener and filter.
        File(dir, "settings.gradle.kts").writeText("""rootProject.name = "engine"""")
        File(dir, "build.gradle.kts").writeText(
            """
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
            // Groovy 4.0.22 cannot read Java 25 class files, so the fixture keeps to 21 on any daemon JDK.
            java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
            tasks.test { useJUnitPlatform() }
            """.trimIndent()
        )
        val subject = { name: String, body: String ->
            "src/main/java/dev/engine/$name.java" to """
                package dev.engine;
                public class $name {
                    public int twice(int n) { return $body; }
                }
            """.trimIndent()
        }
        for (name in listOf("Alpha", "Beta")) {
            val (path, source) = subject(name, "n * 2")
            File(dir, path).apply { parentFile.mkdirs() }.writeText(source)
            File(dir, "src/test/groovy/dev/engine/${name}Spec.groovy").apply { parentFile.mkdirs() }
                .writeText(
                    """
                    package dev.engine

                    import spock.lang.Specification

                    class ${name}Spec extends Specification {
                        def "doubles"() {
                            expect:
                            new $name().twice(1) == 2
                        }
                    }
                    """.trimIndent()
                )
        }

        assertCapturedAndSelected(dir, listOf("Alpha", "Beta").associate { "${it}Spec" to subject(it, "n + n") })
    }

    /**
     * The newest JUnit major, which the rest of the suite does not pin: 6 here, or the release
     * `-Pyoriwake.functional.junitVersion` names, to try one before it is out.
     */
    private val newestJUnit = System.getProperty("yoriwake.functional.junitVersion") ?: "6.1.3"

    /**
     * Two Jupiter test classes on [newestJUnit], each reaching its own subject, with [testConfig]
     * in the test task. Asserts the fixture resolves the JUnit that was asked for, so a try whose
     * version was not applied fails rather than passing on the default.
     */
    private fun newestJUnitProject(dir: File, testConfig: String) {
        // JUnit 6 needs Java 17, which every supported daemon JDK is above.
        val tests = listOf("Alpha", "Beta").map { name ->
            "src/test/java/dev/engine/${name}Test.java" to """
                package dev.engine;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class ${name}Test {
                    @Test void doubles() { assertEquals(2, new $name().twice(1)); }
                }
            """.trimIndent()
        }
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:$newestJUnit"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            testConfig,
            twice("Alpha", "n * 2"), twice("Beta", "n * 2"), *tests.toTypedArray(),
        )
        val insight = runner(
            dir, "dependencyInsight", "--configuration", "testRuntimeClasspath",
            "--dependency", "org.junit.jupiter:junit-jupiter-api",
        ).build().output
        assertContains(insight, "org.junit.jupiter:junit-jupiter-api:$newestJUnit")
        // What a try reads back: the property reached the test, not only the default.
        println("yoriwake-junit resolved=$newestJUnit")
    }

    private fun twice(name: String, body: String) = "src/main/java/dev/engine/$name.java" to """
        package dev.engine;
        public class $name {
            public int twice(int n) { return $body; }
        }
    """.trimIndent()

    @Test
    fun `a Jupiter suite on JUnit 6 is captured and selected`(@TempDir dir: File) {
        // The rest of the suite pins JUnit 5; the newest major is tested here so the reference can
        // name both.
        newestJUnitProject(dir, "useJUnitPlatform()")

        assertCapturedAndSelected(dir, listOf("Alpha", "Beta").associate { "${it}Test" to twice(it, "n + n") })
    }

    @Test
    fun `a pinned test of an unreached ParameterizedClass inside a Platform Suite runs`(@TempDir dir: File) {
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:$newestJUnit"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testImplementation("org.junit.platform:junit-platform-suite")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            // Only the suite, so nothing runs its members on their own.
            """useJUnitPlatform(); include("**/PlatformSuite.class")""",
            twice("Alpha", "n * 2"), twice("Beta", "n * 2"),
            "src/test/java/dev/engine/PlatformSuite.java" to """
                package dev.engine;
                import org.junit.platform.suite.api.*;
                @Suite
                @SelectClasses({TemplateTest.class, BetaTest.class})
                public class PlatformSuite {}
            """.trimIndent(),
            "src/test/java/dev/engine/TemplateTest.java" to """
                package dev.engine;
                import org.junit.jupiter.api.Tag;
                import org.junit.jupiter.api.Test;
                import org.junit.jupiter.params.*;
                import org.junit.jupiter.params.provider.ValueSource;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                @ParameterizedClass
                @ValueSource(ints = {1, 2})
                class TemplateTest {
                    @Parameter int n;
                    @Test void doubles() { assertEquals(2 * n, new Alpha().twice(n)); }
                    @Test @Tag("yoriwake-always-run") void pinned() { assertEquals(2 * n, new Alpha().twice(n)); }
                }
            """.trimIndent(),
            "src/test/java/dev/engine/BetaTest.java" to """
                package dev.engine;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class BetaTest {
                    @Test void reached() { assertEquals(2, new Beta().twice(1)); }
                }
            """.trimIndent(),
        )
        File(dir, ".gitignore").writeText("build/\n.gradle/\n")
        git(dir, "init")
        git(dir, "commit", "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        File(dir, "src/main/java/dev/engine/Beta.java").writeText(twice("Beta", "n + n").second)
        runner(dir, "test", "-Pyoriwake.select").build()

        // The suite keeps a reached test, so the build is green when the pinned one is lost.
        val ran = ranCases(dir).map { it.substringAfterLast(".").substringBefore("(") }.toSet()
        assertContains(ran, "reached")
        assertContains(ran, "pinned")
    }

    @Test
    fun `a pin or a scoped dependsOn naming an inherited nested class under its subclass runs its test on JUnit 5_14_5`(@TempDir dir: File) {
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:5.14.5"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            "useJUnitPlatform()",
            twice("Alpha", "n * 2"), twice("Beta", "n * 2"),
            "src/test/java/dev/engine/Contract.java" to """
                package dev.engine;
                import org.junit.jupiter.api.*;
                abstract class Contract {
                    @Nested class Save { @Test void inherited() { new Alpha().twice(1); } }
                }
            """.trimIndent(),
            "src/test/java/dev/engine/AlphaTest.java" to "package dev.engine;\nclass AlphaTest extends Contract {}\n",
            "src/test/java/dev/engine/BetaTest.java" to """
                package dev.engine;
                class BetaTest { @org.junit.jupiter.api.Test void reached() { new Beta().twice(1); } }
            """.trimIndent(),
            "fixtures/data.json" to "{}\n",
        )
        File(dir, "build.gradle.kts").appendText(
            """

            yoriwake {
                pathIgnore.add("fixtures/**")
                providers.gradleProperty("scoped").orNull?.let { dependsOn("test", "fixtures/**", it) }
            }
            """.trimIndent()
        )
        File(dir, ".gitignore").writeText("build/\n.gradle/\n")
        git(dir, "init")
        git(dir, "commit", "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")
        runner(dir, "test").build()
        File(dir, "src/main/java/dev/engine/Beta.java").writeText(twice("Beta", "n + n").second)
        File(dir, "fixtures/data.json").writeText("{ \"a\": 1 }\n")
        val ran = { naming: String ->
            File(dir, "build/test-results").deleteRecursively()
            runner(dir, "test", "-Pyoriwake.select", naming).build()
            ranCases(dir).map { it.substringAfterLast(".").substringBefore("(") }.toSet()
        }

        assertEquals(setOf("reached"), ran("-Pyoriwake.alwaysRun=dev.engine.NoSuchTest"))
        assertEquals(setOf("reached", "inherited"), ran("-Pyoriwake.alwaysRun=dev.engine.AlphaTest\$Save"))
        assertEquals(setOf("reached", "inherited"), ran("-Pscoped=dev.engine.AlphaTest\$Save"))
    }

    @Test
    fun `Jupiter's parallel mode switched on by a task action on JUnit 6 records nothing`(@TempDir dir: File) {
        // The plugin reads the build script before any task action runs, so only the agent, reading
        // the configuration through the JUnit Platform's API, sees the switch. A recording run, as a
        // narrowing run captures nothing and never asks.
        val switch = "junit.jupiter.execution.parallel.enabled"
        newestJUnitProject(
            dir,
            """
                useJUnitPlatform()
                if (providers.gradleProperty("late").isPresent) { doFirst { systemProperty("$switch", "true") } }
            """.trimIndent(),
        )
        File(dir, ".gitignore").writeText("build/\n.gradle/\n.kotlin/\n")
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")
        runner(dir, "test").build()
        File(dir, "src/main/java/dev/engine/Alpha.java").writeText(twice("Alpha", "n + n").second)
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Plate").build().output

        assertContains(output, "JUnit Jupiter's parallel execution is on in the test JVM")
        assertContains(output, "the map is left exactly as it was")
        assertEquals(setOf("dev.engine.AlphaTest", "dev.engine.BetaTest"), ranTests(dir), output)
    }

    @Test
    fun `a JUnit 4 suite on the vintage engine is captured and selected`(@TempDir dir: File) {
        val subject = { name: String, body: String ->
            "src/main/java/dev/engine/$name.java" to """
                package dev.engine;
                public class $name {
                    public int twice(int n) { return $body; }
                }
            """.trimIndent()
        }
        val tests = listOf("Alpha", "Beta").map { name ->
            "src/test/java/dev/engine/${name}Test.java" to """
                package dev.engine;
                import org.junit.Test;
                import static org.junit.Assert.assertEquals;
                public class ${name}Test {
                    @Test public void doubles() { assertEquals(2, new $name().twice(1)); }
                }
            """.trimIndent()
        }
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("junit:junit:4.13.2")
                testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            "useJUnitPlatform()",
            subject("Alpha", "n * 2"), subject("Beta", "n * 2"), *tests.toTypedArray(),
        )

        assertCapturedAndSelected(dir, listOf("Alpha", "Beta").associate { "${it}Test" to subject(it, "n + n") })
    }

    /**
     * A JUnit 4 runner on the vintage engine whose description lists one test, `listed`, reaching
     * `Other`, and which reports at run time one more test per name in the variable `GROWN`, each
     * reaching `Codec`. Vintage registers those as dynamic: no descriptor carries them at discovery.
     * Beside it, `PlainTest`, a plain JUnit 4 class reaching `Subject`. Captured with [grown] as
     * `GROWN`; returns the map directory.
     */
    private fun growingRunnerProject(dir: File, grown: String): File {
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("junit:junit:4.13.2")
                testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            // One JVM per class, so no test is selected for sharing a JVM with the change.
            "useJUnitPlatform(); forkEvery = 1",
            subject,
            "src/main/java/dev/engine/Codec.java" to """
                package dev.engine;
                public class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }
            """.trimIndent(),
            "src/main/java/dev/engine/Other.java" to """
                package dev.engine;
                public class Other { public int one() { return 1; } }
            """.trimIndent(),
            "src/test/java/dev/engine/GrowingRunner.java" to """
                package dev.engine;
                import org.junit.runner.Description;
                import org.junit.runner.Runner;
                import org.junit.runner.manipulation.Filter;
                import org.junit.runner.manipulation.Filterable;
                import org.junit.runner.notification.Failure;
                import org.junit.runner.notification.RunNotifier;
                public class GrowingRunner extends Runner implements Filterable {
                    private final Class<?> type;
                    private final Description listed;
                    private boolean listedKept = true;
                    public GrowingRunner(Class<?> type) {
                        this.type = type;
                        this.listed = Description.createTestDescription(type, "listed");
                    }
                    @Override public Description getDescription() {
                        Description suite = Description.createSuiteDescription(type);
                        if (listedKept) suite.addChild(listed);
                        return suite;
                    }
                    @Override public void filter(Filter filter) { listedKept = filter.shouldRun(listed); }
                    @Override public void run(RunNotifier notifier) {
                        if (listedKept) {
                            notifier.fireTestStarted(listed);
                            new Other().one();
                            notifier.fireTestFinished(listed);
                        }
                        String names = System.getenv("GROWN");
                        for (String name : names == null ? new String[0] : names.split(",")) {
                            if (name.isEmpty()) continue;
                            Description grown = Description.createTestDescription(type, name);
                            notifier.fireTestStarted(grown);
                            if (!"cba".equals(new Codec().encode("abc"))) {
                                notifier.fireTestFailure(new Failure(grown, new AssertionError("not reversed")));
                            }
                            notifier.fireTestFinished(grown);
                        }
                    }
                }
            """.trimIndent(),
            "src/test/java/dev/engine/GrowingTest.java" to """
                package dev.engine;
                @org.junit.runner.RunWith(GrowingRunner.class)
                public class GrowingTest {}
            """.trimIndent(),
            "src/test/java/dev/engine/PlainTest.java" to """
                package dev.engine;
                import org.junit.Test;
                import static org.junit.Assert.assertEquals;
                public class PlainTest {
                    @Test public void doubles() { assertEquals(2, new Subject().twice(1)); }
                }
            """.trimIndent(),
        )
        File(dir, ".gitignore").writeText("build/\n.gradle/\n")
        git(dir, "init")
        git(dir, "commit", "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")
        growing(dir, grown, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        return checkNotNull(File(dir, ".gradle/yoriwake").listFiles()?.singleOrNull(File::isDirectory))
    }

    // A variable no change set or environment fingerprint sees, so the runner can report a new test
    // at run time while the change stays where the test puts it.
    private fun growing(dir: File, grown: String, vararg args: String) =
        runner(dir, *args).withEnvironment(System.getenv() + ("GROWN" to grown))

    /** Every test JVM's decision record of the last selecting run; each fork writes its own part. */
    private fun decisionRecords(map: File): String =
        map.listFiles().orEmpty()
            .filter { it.name.startsWith("${AgentContract.DECISIONS_FILE}.") && it.name.endsWith(AgentContract.DECISIONS_PART_SUFFIX) }
            .ifEmpty { listOf(File(map, AgentContract.DECISIONS_FILE)) }
            .joinToString("") { it.readText() }

    /** Every test case the last run reported, as `class.name`. */
    private fun ranCases(dir: File): Set<String> =
        File(dir, "build/test-results/test").listFiles { f: File -> f.name.endsWith(".xml") }.orEmpty()
            .flatMap { xml ->
                Regex("<testcase name=\"([^\"]+)\" classname=\"([^\"]+)\"").findAll(xml.readText())
                    .map { "${it.groupValues[2]}.${it.groupValues[1]}" }.toList()
            }.toSet()

    private val listedId = "[engine:junit-vintage]/[runner:dev.engine.GrowingTest]/[test:listed(dev.engine.GrowingTest)]"
    private val plainId = "[engine:junit-vintage]/[runner:dev.engine.PlainTest]/[test:doubles(dev.engine.PlainTest)]"

    @Test
    fun `a test a vintage runner reports only at run time runs when it reaches the change`(@TempDir dir: File) {
        val map = growingRunnerProject(dir, "reverses")
        assertContains(File(map, "coverage.tsv").readText(), "[runner:dev.engine.GrowingTest]/[dynamic:")

        val codec = File(dir, "src/main/java/dev/engine/Codec.java")
        codec.writeText(codec.readText().replace("reverse()", "reverse().append(\"!\")"))
        val failing = growing(dir, "reverses", "test", "-Pyoriwake.select").buildAndFail().output

        val decisions = decisionRecords(map)
        assertContains(failing, "reverses", message = decisions)
        assertContains(decisions, "$listedId\tincluded\tCLASS_RUNS_WHOLE")
        assertContains(decisions, "$plainId\texcluded\tSKIPPED")
        assertEquals(setOf("dev.engine.GrowingTest.listed", "dev.engine.GrowingTest.reverses"), ranCases(dir), decisions)
    }

    @Test
    fun `a test a vintage runner reports at run time for the first time runs`(@TempDir dir: File) {
        val map = growingRunnerProject(dir, "first")

        val subject = File(dir, "src/main/java/dev/engine/Subject.java")
        subject.writeText(subject.readText().replace("n * 2", "n + n"))
        growing(dir, "first,second", "test", "-Pyoriwake.select").build()

        val decisions = decisionRecords(map)
        assertContains(decisions, "#!outcome\tnarrowed")
        assertEquals(
            setOf(
                "dev.engine.GrowingTest.listed", "dev.engine.GrowingTest.first", "dev.engine.GrowingTest.second",
                "dev.engine.PlainTest.doubles",
            ),
            ranCases(dir), decisions,
        )
    }

    @Test
    fun `a vintage runner that reports no test at run time is still narrowed`(@TempDir dir: File) {
        val map = growingRunnerProject(dir, "")

        val subject = File(dir, "src/main/java/dev/engine/Subject.java")
        subject.writeText(subject.readText().replace("n * 2", "n + n"))
        growing(dir, "", "test", "-Pyoriwake.select").build()

        val decisions = decisionRecords(map)
        assertContains(decisions, "$listedId\texcluded\tSKIPPED")
        assertEquals(setOf("dev.engine.PlainTest.doubles"), ranCases(dir), decisions)
    }

    /**
     * The rows of [map]'s record under each vintage runner, by its class's simple name, as
     * `inclusion reason` lines.
     */
    private fun rowsByRunner(map: File): Map<String, Set<String>> =
        decisionRecords(map).lines()
            .filter { it.startsWith("[engine:junit-vintage]/[runner:dev.engine.") }
            .map { it.split("\t") }
            .groupBy({ it[0].substringAfter("[runner:dev.engine.").substringBefore("]") }, { "${it[1]} ${it[2]}" })
            .mapValues { it.value.toSet() }

    @Test
    fun `a JUnit 3 suite the vintage engine runs whole is recorded so while a suite it narrows stays narrowed`(@TempDir dir: File) {
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("junit:junit:4.13.2")
                testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            // One JVM per class, so no test is selected for sharing a JVM with the change.
            "useJUnitPlatform(); forkEvery = 1",
            subject,
            "src/main/java/dev/engine/Other.java" to """
                package dev.engine;
                public class Other { public int one() { return 1; } }
            """.trimIndent(),
            "src/test/java/dev/engine/ReachedCase.java" to """
                package dev.engine;
                public class ReachedCase extends junit.framework.TestCase {
                    public void testOne() { assertEquals(1, new Other().one()); }
                }
            """.trimIndent(),
            // Its runner filters only the suite's top-level test, Sub, so testOne goes with the whole class.
            "src/test/java/dev/engine/NestedSuiteTest.java" to """
                package dev.engine;
                import junit.framework.TestSuite;
                public class NestedSuiteTest {
                    public static junit.framework.Test suite() {
                        TestSuite sub = new TestSuite("Sub");
                        sub.addTestSuite(ReachedCase.class);
                        TestSuite top = new TestSuite("Top");
                        top.addTest(sub);
                        return top;
                    }
                }
            """.trimIndent(),
            "src/test/java/dev/engine/Adapted.java" to """
                package dev.engine;
                import static org.junit.Assert.assertEquals;
                public class Adapted {
                    @org.junit.Test public void one() { assertEquals(1, new Other().one()); }
                }
            """.trimIndent(),
            // A suite() adapting a JUnit 4 class: kept too, as an adapter inside a suite runs whole.
            "src/test/java/dev/engine/AdapterSuiteTest.java" to """
                package dev.engine;
                public class AdapterSuiteTest {
                    public static junit.framework.Test suite() { return new junit.framework.JUnit4TestAdapter(Adapted.class); }
                }
            """.trimIndent(),
            "src/test/java/dev/engine/ControlSuiteTest.java" to """
                package dev.engine;
                @org.junit.runner.RunWith(org.junit.runners.Suite.class)
                @org.junit.runners.Suite.SuiteClasses(Adapted.class)
                public class ControlSuiteTest {}
            """.trimIndent(),
            "src/test/java/dev/engine/PlainTest.java" to """
                package dev.engine;
                import org.junit.Test;
                import static org.junit.Assert.assertEquals;
                public class PlainTest {
                    @Test public void doubles() { assertEquals(2, new Subject().twice(1)); }
                }
            """.trimIndent(),
        )
        File(dir, ".gitignore").writeText("build/\n.gradle/\n")
        git(dir, "init")
        git(dir, "commit", "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        val map = checkNotNull(File(dir, ".gradle/yoriwake").listFiles()?.singleOrNull(File::isDirectory))

        val source = File(dir, "src/main/java/dev/engine/Subject.java")
        source.writeText(source.readText().replace("n * 2", "n + n"))
        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        val rows = rowsByRunner(map)
        assertEquals(setOf("included CLASS_RUNS_WHOLE"), rows["AdapterSuiteTest"], rows.toString())
        for (leftOut in listOf("NestedSuiteTest", "ControlSuiteTest")) {
            assertEquals(setOf("excluded SKIPPED"), rows[leftOut], "$leftOut: $rows")
        }
        // Discovered on their own too when Gradle hands every class to the engine.
        for (narrowed in listOf("Adapted", "ReachedCase")) {
            rows[narrowed]?.let { assertEquals(setOf("excluded SKIPPED"), it, "$narrowed: $rows") }
        }
        assertEquals(
            setOf("dev.engine.PlainTest.doubles", "dev.engine.AdapterSuiteTest.one"), ranCases(dir), rows.toString(),
        )
        // The task's one line counts the suite kept whole, and not the one left out.
        assertContains(output, "${AgentContract.RULE_CLASS_RUNS_WHOLE}=1")
    }

    /**
     * Three JUnit 3 suites, each in its own JVM, captured: `SetupSuiteTest`, whose `TestSetup` alone
     * runs `Prepare` and leaves the file `setup-ran`; `UnnamedSuiteTest`, whose `suite()` alone runs
     * `Parts`; and `ReachedSuiteTest`, the only one with a test that reaches `Subject`.
     */
    private fun junit3Suites(dir: File): File {
        fun case(name: String, body: String) = "src/test/java/dev/engine/$name.java" to
            "package dev.engine;\npublic class $name extends junit.framework.TestCase { public void test$name() { $body } }\n"
        fun suite(name: String, body: String) = "src/test/java/dev/engine/$name.java" to """
            package dev.engine;
            import junit.extensions.TestSetup;
            import junit.framework.*;
            public class $name {
                public static Test suite() { $body }
            }
        """.trimIndent()
        fun main(name: String, body: String) = "src/main/java/dev/engine/$name.java" to
            "package dev.engine;\npublic class $name { public static int value() { return $body; } }\n"
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("junit:junit:4.13.2")
                testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            """useJUnitPlatform(); forkEvery = 1; include("**/*SuiteTest.class")""",
            subject,
            main("Other", "1"),
            main("Prepare", "3"),
            main("Parts", "5"),
            case("First", "assertEquals(1, Other.value());"),
            case("Second", "assertEquals(1, Other.value());"),
            case("Reached", "assertEquals(2, new Subject().twice(1));"),
            suite(
                "SetupSuiteTest",
                "return new TestSetup(new TestSuite(First.class)) { protected void setUp() throws Exception {" +
                    " Prepare.value(); new java.io.File(\"build/setup-ran\").createNewFile(); } };",
            ),
            suite(
                "UnnamedSuiteTest",
                "Parts.value(); TestSuite all = new TestSuite(); all.addTestSuite(First.class); all.addTestSuite(Second.class); return all;",
            ),
            suite(
                "ReachedSuiteTest",
                "TestSuite all = new TestSuite(); all.addTestSuite(Second.class); all.addTestSuite(Reached.class); return all;",
            ),
        )
        File(dir, ".gitignore").writeText("build/\n.gradle/\n")
        git(dir, "init")
        git(dir, "commit", "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")
        runner(dir, "test").build()
        assertTrue(File(dir, "build/setup-ran").delete())
        File(dir, "build/test-results").deleteRecursively()
        return checkNotNull(File(dir, ".gradle/yoriwake").listFiles()?.singleOrNull(File::isDirectory))
    }

    @Test
    fun `a JUnit 3 suite none of whose tests the change reaches does not run`(@TempDir dir: File) {
        val map = junit3Suites(dir)
        val source = File(dir, "src/main/java/dev/engine/Subject.java")
        source.writeText(source.readText().replace("n * 2", "n + n"))

        runner(dir, "test", "-Pyoriwake.select").build()

        val rows = rowsByRunner(map)
        assertEquals(setOf("testSecond", "testReached"), ranMethods(dir), rows.toString())
        assertFalse(File(dir, "build/setup-ran").exists(), "the suite's setup ran")
        assertEquals(setOf("included CLASS_RUNS_WHOLE", "included REACHES_CHANGE"), rows["ReachedSuiteTest"], rows.toString())
        for (leftOut in listOf("SetupSuiteTest", "UnnamedSuiteTest")) {
            assertEquals(setOf("excluded SKIPPED"), rows[leftOut], "$leftOut: $rows")
        }
    }

    @Test
    fun `a change only the setup of a JUnit 3 suite reaches runs the suite`(@TempDir dir: File) {
        val map = junit3Suites(dir)
        val source = File(dir, "src/main/java/dev/engine/Prepare.java")
        source.writeText(source.readText().replace("return 3", "return 4"))

        runner(dir, "test", "-Pyoriwake.select").build()

        assertTrue(File(dir, "build/setup-ran").exists(), "the suite's setup did not run: ${decisionRecords(map)}")
        assertContains(ranMethods(dir), "testFirst")
    }

    @Test
    fun `a change only the suite method of a JUnit 3 suite reaches runs the suite`(@TempDir dir: File) {
        val map = junit3Suites(dir)
        val source = File(dir, "src/main/java/dev/engine/Parts.java")
        source.writeText(source.readText().replace("return 5", "return 6"))

        runner(dir, "test", "-Pyoriwake.select").build()

        assertTrue(rowsByRunner(map)["UnnamedSuiteTest"].orEmpty().all { it.startsWith("included") }, decisionRecords(map))
        assertTrue(ranMethods(dir).containsAll(setOf("testFirst", "testSecond")), decisionRecords(map))
    }

    @Test
    fun `a reached test of an unnamed JUnit 3 suite inside a Platform Suite runs`(@TempDir dir: File) {
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("junit:junit:4.13.2")
                testImplementation("org.junit.platform:junit-platform-suite")
                testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            // Only the Platform suite, so nothing runs its members on their own.
            """useJUnitPlatform(); include("**/PlatformSuite.class")""",
            subject,
            "src/main/java/dev/engine/Other.java" to """
                package dev.engine;
                public class Other { public int one() { return 1; } }
            """.trimIndent(),
            "src/test/java/dev/engine/PlatformSuite.java" to """
                package dev.engine;
                import org.junit.platform.suite.api.*;
                @Suite
                @IncludeEngines("junit-vintage")
                @SelectClasses({AloneCase.class, UnnamedSuite.class, LastCase.class})
                public class PlatformSuite {}
            """.trimIndent(),
            "src/test/java/dev/engine/AloneCase.java" to """
                package dev.engine;
                public class AloneCase extends junit.framework.TestCase {
                    public void testAlone() { assertEquals(1, new Other().one()); }
                }
            """.trimIndent(),
            // Runs whatever happens to the suite, so the build is green when the suite's test is lost.
            "src/test/java/dev/engine/LastCase.java" to """
                package dev.engine;
                public class LastCase extends junit.framework.TestCase {
                    public void testLast() { assertEquals(2, new Subject().twice(1)); }
                }
            """.trimIndent(),
            // Having dropped one test, its runner no longer matches its own description and runs none.
            // The reached test is last: every test after the changed class was first loaded is reached too.
            "src/test/java/dev/engine/UnnamedSuite.java" to """
                package dev.engine;
                public class UnnamedSuite extends junit.framework.TestCase {
                    public UnnamedSuite(String name) { super(name); }
                    public void testOther() { assertEquals(1, new Other().one()); }
                    public void testReached() { assertEquals(2, new Subject().twice(1)); }
                    public static junit.framework.Test suite() {
                        junit.framework.TestSuite all = new junit.framework.TestSuite();
                        all.addTest(new UnnamedSuite("testOther"));
                        all.addTest(new UnnamedSuite("testReached"));
                        return all;
                    }
                }
            """.trimIndent(),
        )
        File(dir, ".gitignore").writeText("build/\n.gradle/\n")
        git(dir, "init")
        git(dir, "commit", "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        val map = checkNotNull(File(dir, ".gradle/yoriwake").listFiles()?.singleOrNull(File::isDirectory))

        val source = File(dir, "src/main/java/dev/engine/Subject.java")
        source.writeText(source.readText().replace("n * 2", "n + n"))
        runner(dir, "test", "-Pyoriwake.select").build()

        val record = decisionRecords(map)
        val rows = record.lines().filter { it.startsWith("[engine:junit-platform-suite]/") }.map { it.split("\t") }
            .associate { it[0].substringAfterLast("[test:").substringBefore("(") to "${it[1]} ${it[2]}" }
        assertEquals("included REACHES_CHANGE", rows["testReached"], record)
        val ran = ranCases(dir).map { it.substringAfterLast(".") }.toSet()
        assertEquals(setOf("testOther", "testReached", "testLast"), ran, record)
        assertEquals("included CLASS_RUNS_WHOLE", rows["testOther"], record)
        assertEquals("excluded SKIPPED", rows["testAlone"], record)
    }

    @Test
    fun `a class under a runner of the project's own runs whole or not at all`(@TempDir dir: File) {
        fun test(name: String, vararg methods: Pair<String, String>) = "src/test/java/dev/engine/$name.java" to
            "package dev.engine;\nimport org.junit.*;\n@org.junit.runner.RunWith(OwnRunner.class)\npublic class $name {\n" +
            methods.joinToString("") { (method, body) -> "    @Test public void $method() { $body }\n" } + "}\n"
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("junit:junit:4.13.2")
                testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            "useJUnitPlatform(); forkEvery = 1",
            subject,
            "src/main/java/dev/engine/Other.java" to
                "package dev.engine;\npublic class Other { public int one() { return 1; } }\n",
            "src/test/java/dev/engine/OwnRunner.java" to """
                package dev.engine;
                import org.junit.runners.BlockJUnit4ClassRunner;
                public class OwnRunner extends BlockJUnit4ClassRunner {
                    public OwnRunner(Class<?> type) throws Exception { super(type); }
                }
            """.trimIndent(),
            test("UnreachedTest", "one" to "Assert.assertEquals(1, new Other().one());", "two" to ""),
            test("ReachedTest", "beside" to "", "reached" to "Assert.assertEquals(2, new Subject().twice(1));"),
        )
        File(dir, ".gitignore").writeText("build/\n.gradle/\n")
        git(dir, "init")
        git(dir, "commit", "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        val source = File(dir, "src/main/java/dev/engine/Subject.java")
        source.writeText(source.readText().replace("n * 2", "n + n"))
        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(setOf("dev.engine.ReachedTest.beside", "dev.engine.ReachedTest.reached"), ranCases(dir), output)
    }

    @Test
    fun `a reached test two suites of a JUnit 4 suite hold runs`(@TempDir dir: File) {
        fun suite(name: String, members: String) = "src/test/java/dev/engine/$name.java" to """
            package dev.engine;
            import org.junit.runner.RunWith;
            import org.junit.runners.Suite;
            @RunWith(Suite.class) @Suite.SuiteClasses({$members})
            public class $name {}
        """.trimIndent()
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("junit:junit:4.13.2")
                testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            """useJUnitPlatform(); include("**/AllSuite.class")""",
            subject,
            suite("AllSuite", "FirstSuite.class, SecondSuite.class, LastTest.class"),
            suite("FirstSuite", "SharedTest.class"),
            suite("SecondSuite", "SharedTest.class"),
            // Reaches the subject only the second time: vintage cannot leave out the first run alone.
            "src/test/java/dev/engine/SharedTest.java" to """
                package dev.engine;
                import org.junit.Test;
                import static org.junit.Assert.assertEquals;
                public class SharedTest {
                    private static int runs;
                    @Test public void shared() { if (++runs == 2) assertEquals(2, new Subject().twice(1)); }
                }
            """.trimIndent(),
            // Runs whatever happens to the others, so the build is green when they are lost.
            "src/test/java/dev/engine/LastTest.java" to """
                package dev.engine;
                import org.junit.Test;
                import static org.junit.Assert.assertEquals;
                public class LastTest {
                    @Test public void last() { assertEquals(2, new Subject().twice(1)); }
                }
            """.trimIndent(),
        )
        File(dir, ".gitignore").writeText("build/\n.gradle/\n")
        git(dir, "init")
        git(dir, "commit", "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        val source = File(dir, "src/main/java/dev/engine/Subject.java")
        source.writeText(source.readText().replace("n * 2", "n + n"))
        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(setOf("shared", "last"), ranCases(dir).map { it.substringAfterLast(".") }.toSet(), output)
    }

    /**
     * A Platform `@Suite` whose tests reach only `Other`, beside a class that reaches only
     * `Subject`, each in its own JVM, captured. Only the suite's `@BeforeSuite` runs `Prepare`.
     */
    private fun platformSuiteProject(dir: File): File {
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testImplementation("org.junit.platform:junit-platform-suite")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            """useJUnitPlatform(); forkEvery = 1; include("**/PlatformSuite.class", "**/PlainTest.class")""",
            subject,
            "src/main/java/dev/engine/Other.java" to """
                package dev.engine;
                public class Other { public int one() { return 1; } }
            """.trimIndent(),
            "src/main/java/dev/engine/Prepare.java" to """
                package dev.engine;
                public class Prepare { public static int ready() { return 3; } }
            """.trimIndent(),
            "src/test/java/dev/engine/PlatformSuite.java" to """
                package dev.engine;
                import org.junit.platform.suite.api.*;
                @Suite
                @SelectClasses({MemberTest.class, SecondTest.class})
                public class PlatformSuite {
                    @BeforeSuite static void prepare() { Prepare.ready(); }
                }
            """.trimIndent(),
            "src/test/java/dev/engine/MemberTest.java" to """
                package dev.engine;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class MemberTest {
                    @Test void member() { assertEquals(1, new Other().one()); }
                }
            """.trimIndent(),
            "src/test/java/dev/engine/SecondTest.java" to """
                package dev.engine;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class SecondTest {
                    @Test void second() { assertEquals(1, new Other().one()); }
                }
            """.trimIndent(),
            "src/test/java/dev/engine/PlainTest.java" to """
                package dev.engine;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class PlainTest {
                    @Test void doubles() { assertEquals(2, new Subject().twice(1)); }
                }
            """.trimIndent(),
        )
        File(dir, ".gitignore").writeText("build/\n.gradle/\n")
        git(dir, "init")
        git(dir, "commit", "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        return checkNotNull(File(dir, ".gradle/yoriwake").listFiles()?.singleOrNull(File::isDirectory))
    }

    private fun ranMethods(dir: File) = ranCases(dir).map { it.substringAfterLast(".").removeSuffix("()") }.toSet()

    @Test
    fun `a Platform Suite whose tests are all left out does not run, and the build passes`(@TempDir dir: File) {
        val map = platformSuiteProject(dir)
        val source = File(dir, "src/main/java/dev/engine/Subject.java")
        source.writeText(source.readText().replace("n * 2", "n + n"))

        // On its own the suite would fail the build: it finds no test.
        runner(dir, "test", "-Pyoriwake.select").build()

        val record = decisionRecords(map)
        assertEquals(setOf("doubles"), ranMethods(dir), record)
        assertTrue(ranTests(dir).none { "PlatformSuite" in it }, ranTests(dir).toString())
        val rows = record.lines().filter { it.startsWith("[engine:junit-platform-suite]/") }.map { it.split("\t") }
        assertEquals(List(2) { "excluded SKIPPED" }, rows.map { "${it[1]} ${it[2]}" }, record)
    }

    @Test
    fun `a Platform Suite whose last test the build's own tag filter leaves out does not run either`(@TempDir dir: File) {
        platformSuiteProject(dir)
        File(dir, "src/test/java/dev/engine/SecondTest.java").run { writeText(readText().replace("@Test", "@org.junit.jupiter.api.Tag(\"slow\") @Test")) }
        File(dir, "build.gradle.kts").run { writeText(readText().replace("useJUnitPlatform()", "useJUnitPlatform { excludeTags(\"slow\") }")) }
        git(dir, "commit", "-am", "a slow test the build leaves out")
        runner(dir, "test").build()
        assertEquals(setOf("member", "doubles"), ranMethods(dir))
        File(dir, "build/test-results").deleteRecursively()
        val source = File(dir, "src/main/java/dev/engine/Subject.java")
        source.writeText(source.readText().replace("n * 2", "n + n"))

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(setOf("doubles"), ranMethods(dir), output)
    }

    @Test
    fun `a change only a Platform Suite's BeforeSuite method reaches runs the suite's tests`(@TempDir dir: File) {
        val map = platformSuiteProject(dir)
        val source = File(dir, "src/main/java/dev/engine/Prepare.java")
        source.writeText(source.readText().replace("return 3", "return 4"))

        runner(dir, "test", "-Pyoriwake.select").build()

        assertTrue(ranMethods(dir).containsAll(setOf("member", "second")), decisionRecords(map))
    }

    /** Two Kotest specs, each reaching only its own subject; returns a writer of a subject's source. */
    private fun kotestProject(dir: File, testConfig: String = "", kotest: String = "5.9.1"): (String, String) -> Pair<String, String> {
        // Kotest ships its own JUnit Platform engine rather than running on Jupiter.
        File(dir, "settings.gradle.kts").writeText("""rootProject.name = "engine"""")
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm") version "2.1.20"
                jacoco
                id("io.github.zeuspizza.yoriwake")
            }
            repositories { mavenCentral() }
            dependencies {
                testImplementation("io.kotest:kotest-runner-junit5:$kotest")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            kotlin { jvmToolchain(21) }
            tasks.test { useJUnitPlatform(); $testConfig }
            """.trimIndent()
        )
        val subject = { name: String, body: String ->
            "src/main/kotlin/dev/engine/$name.kt" to """
                package dev.engine

                class $name {
                    fun twice(n: Int) = same($body)
                }
            """.trimIndent()
        }
        // A Kotlin build in which no class calls an inline function carries no SMAP, and selection
        // then refuses; that refusal is not what this test is about.
        File(dir, "src/main/kotlin/dev/engine/Same.kt").apply { parentFile.mkdirs() }
            .writeText("package dev.engine\n\ninline fun same(n: Int) = n\n")
        for (name in listOf("Alpha", "Beta")) {
            val (path, source) = subject(name, "n * 2")
            File(dir, path).apply { parentFile.mkdirs() }.writeText(source)
            File(dir, "src/test/kotlin/dev/engine/${name}Spec.kt").apply { parentFile.mkdirs() }
                .writeText(
                    """
                    package dev.engine

                    import io.kotest.core.spec.style.StringSpec
                    import io.kotest.matchers.shouldBe

                    class ${name}Spec : StringSpec({
                        "doubles" { $name().twice(1) shouldBe 2 }
                    })
                    """.trimIndent()
                )
        }
        return subject
    }

    @Test
    fun `a Kotest test its container's timeout leaves unfinished does not discard the capture`(@TempDir dir: File) {
        // Kotest 5.9.1 reports neither the container nor the test here; the release the issue's
        // capture used starts the test and never finishes it.
        kotestProject(dir, kotest = "6.2.6")
        File(dir, "src/test/kotlin/dev/engine/TimeoutSpec.kt").writeText(
            """
            package dev.engine

            import io.kotest.core.spec.style.ShouldSpec
            import io.kotest.engine.test.TestResult
            import kotlinx.coroutines.CompletableDeferred
            import kotlinx.coroutines.async
            import kotlinx.coroutines.awaitCancellation
            import kotlinx.coroutines.coroutineScope
            import kotlinx.coroutines.selects.select
            import kotlin.time.Duration.Companion.milliseconds

            // As kotest's own timeout tests do: a timeout turned into a success, so the container
            // finishes successfully while the engine never finishes the test inside it. The
            // container times out only once the test inside it has started: a timer of a fixed
            // length could fire before a slow runner starts the test at all.
            class TimeoutSpec : ShouldSpec() {
                private val started = CompletableDeferred<Unit>()

                init {
                    extension { (testCase, execute) ->
                        if (testCase.parent == null) {
                            coroutineScope {
                                val container = async { execute(testCase) }
                                // A container that ends without starting the test leaves no row
                                // to find, which fails the test rather than hanging the build.
                                select {
                                    started.onAwait {}
                                    container.onJoin {}
                                }
                                container.cancel()
                                container.join()
                            }
                        } else {
                            execute(testCase)
                        }
                        TestResult.Success(0.milliseconds)
                    }
                    context("times out") {
                        should("never finish") {
                            started.complete(Unit)
                            awaitCancellation()
                        }
                    }
                }
            }
            """.trimIndent()
        )

        val output = runner(dir, "test").build().output

        kotlin.test.assertFalse("did not finish" in output, output)
        assertContains(output, "map updated:")
        val map = dir.walkTopDown().first { it.name == "coverage.tsv" }.readLines()
        val row = map.singleOrNull { "never finish" in it } ?: error(map.filter { "Timeout" in it }.joinToString("\n") + "\n" + output)
        assertTrue(row.startsWith("UNKNOWN\t"), row)
    }

    @Test
    fun `a Kotest spec is captured and selected`(@TempDir dir: File) {
        val subject = kotestProject(dir)

        // Both specs run: Kotest's discovery scans the test classpath, reading every class file,
        // which dates each class from the start of the JVM, so a change selects every spec after it.
        assertCapturedAndSelected(
            dir,
            listOf("Alpha", "Beta").associate { "${it}Spec" to subject(it, "n + n") },
            alsoRuns = setOf("AlphaSpec", "BetaSpec"),
        )
    }

    @Test
    fun `a Kotest suite with classpath scanning off still runs every spec under selection`(@TempDir dir: File) {
        // Without scanning, a change reaches one spec only. Kotest runs its own spec list rather
        // than the filtered plan, and runs nothing at all once one spec is excluded, green.
        val subject = kotestProject(
            dir,
            """systemProperty("kotest.framework.classpath.scanning.config.disable", "true"); """ +
                """systemProperty("kotest.framework.classpath.scanning.autoscan.disable", "true")""",
        )
        File(dir, ".gitignore").writeText("build/\n.gradle/\n.kotlin/\n")
        git(dir, "init")
        git(dir, "commit", "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "commit", "-m", "sample")
        runner(dir, "test").build()
        val map = checkNotNull(File(dir, ".gradle/yoriwake").listFiles()?.singleOrNull(File::isDirectory))

        val (path, changed) = subject("Beta", "n + n")
        File(dir, path).writeText(changed)
        File(dir, "build/test-results").deleteRecursively()
        val selected = runner(dir, "test", "-Pyoriwake.select").build().output

        val decisions = File(map, AgentContract.DECISIONS_FILE).readText()
        assertEquals(setOf("dev.engine.AlphaSpec", "dev.engine.BetaSpec"), ranTests(dir), decisions)
        assertContains(decisions, "[engine:kotest]/[spec:dev.engine.AlphaSpec]\tincluded\tENGINE_RUNS_EVERYTHING")
        assertContains(selected, "engine-runs-everything=2")

        // An observing run records the same verdict a selecting run gave each spec.
        runner(dir, "test", "-Pyoriwake.observe").build()
        assertContains(
            File(map, AgentContract.DECISIONS_FILE).readText(),
            "${AgentContract.OBSERVATION_LINE_PREFIX}[engine:kotest]/[spec:dev.engine.AlphaSpec]\tincluded\tENGINE_RUNS_EVERYTHING",
        )

        val (_, broken) = subject("Beta", "n * 3")
        File(dir, path).writeText(broken)
        val failing = runner(dir, "test", "-Pyoriwake.select").buildAndFail().output
        assertContains(failing, "BetaSpec")
    }

    @Test
    fun `plain JUnit 4, without the platform, is captured by the bytecode hook`(@TempDir dir: File) {
        // Gradle's own JUnit 4 runner never touches the JUnit Platform, so the ServiceLoader listener
        // is never found. Capture comes from the agent rewriting RunNotifier instead.
        project(
            dir,
            """
                testImplementation("junit:junit:4.13.2")
            """.trimIndent(),
            "useJUnit()",
            subject,
            "src/test/java/dev/engine/SubjectTest.java" to """
                package dev.engine;
                import org.junit.Test;
                import static org.junit.Assert.assertEquals;
                public class SubjectTest {
                    @Test public void doubles() { assertEquals(2, new Subject().twice(1)); }
                }
            """.trimIndent(),
        )

        val result = runner(dir, "test").build()

        assertContains(result.output, "map updated:")
        // On the id, not a count: an id nothing matches does no work. Windows between tests are
        // recorded too, so the count is not one per test.
        val map = dir.walkTopDown().first { it.name == "coverage.tsv" }.readText()
        assertContains(map, "[engine:junit4]/[class:dev.engine.SubjectTest]/[method:doubles]")
    }
    @Test
    fun `a JUnit 4 test that runs another test keeps that coverage`(@TempDir dir: File) {
        // A JUnit 4 test may drive a nested run through JUnitCore, which fires the same RunNotifier
        // events. Treating those as boundaries would file the outer test's coverage under the inner
        // id, and a change to a class the outer test exercises would not select it.
        project(
            dir,
            """
                testImplementation("junit:junit:4.13.2")
            """.trimIndent(),
            "useJUnit()",
            subject,
            "src/test/java/dev/engine/InnerCase.java" to """
                package dev.engine;
                import org.junit.Test;
                import static org.junit.Assert.assertEquals;
                public class InnerCase {
                    @Test public void uses_subject() { assertEquals(2, new Subject().twice(1)); }
                }
            """.trimIndent(),
            "src/test/java/dev/engine/RunnerTest.java" to """
                package dev.engine;
                import org.junit.Test;
                import org.junit.runner.JUnitCore;
                import org.junit.runner.Result;
                import static org.junit.Assert.assertTrue;
                public class RunnerTest {
                    @Test public void runs_the_inner_case() {
                        Result result = JUnitCore.runClasses(InnerCase.class);
                        assertTrue(result.wasSuccessful());
                    }
                }
            """.trimIndent(),
        )

        runner(dir, "test").build()

        val map = dir.walkTopDown().first { it.name == "coverage.tsv" }.readText()
        val outer = map.lineSequence().firstOrNull {
            it.endsWith("[engine:junit4]/[class:dev.engine.RunnerTest]/[method:runs_the_inner_case]")
        }
        assertTrue(outer != null, "no record for the outer test at all; map was:\n$map")
        // The class only the nested run touches must be on the outer test's record.
        assertTrue(
            "dev.engine.Subject" in outer.orEmpty(),
            "the outer test's record must carry what its nested run executed; record was: $outer",
        )
    }

    @Test
    fun `a TestNG suite is captured through ServiceLoader alone`(@TempDir dir: File) {
        // TestNG loads every ITestNGListener named in META-INF/services on the test classpath, so
        // no -javaagent is needed. An undiscovered listener leaves the build green, hence the map check.
        project(
            dir,
            """
                testImplementation("org.testng:testng:7.10.2")
            """.trimIndent(),
            "useTestNG()",
            subject,
            "src/test/java/dev/engine/SubjectTest.java" to """
                package dev.engine;
                import org.testng.annotations.Test;
                import static org.testng.Assert.assertEquals;
                public class SubjectTest {
                    @Test public void doubles() { assertEquals(new Subject().twice(1), 2); }
                    @Test public void triples() { assertEquals(new Subject().twice(3), 6); }
                }
            """.trimIndent(),
        )

        val result = runner(dir, "test").build()

        assertContains(result.output, "map updated:")
        val map = dir.walkTopDown().first { it.name == "coverage.tsv" }.readText()
        assertContains(map, "[engine:testng]/[class:dev.engine.SubjectTest]/[method:doubles]")
        assertContains(map, "[engine:testng]/[class:dev.engine.SubjectTest]/[method:triples]")
    }

    @Test
    fun `TestNG on the platform beside Jupiter and Vintage records every engine's tests`(@TempDir dir: File) {
        // The TestNG engine discovers by a TestNG dry run, which calls TestNG's listeners as if each
        // test ran. Taken for a real start, that handed TestNG's own listener the JVM's capture, and
        // the Platform's listener, the one that sees every engine, recorded nothing.
        project(
            dir,
            """
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testImplementation("junit:junit:4.13.2")
                testImplementation("org.testng:testng:7.10.2")
                testRuntimeOnly("org.junit.vintage:junit-vintage-engine")
                testRuntimeOnly("org.junit.support:testng-engine:1.1.0")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            """useJUnitPlatform { includeEngines("junit-jupiter", "junit-vintage", "testng") }""",
            subject,
            "src/test/java/dev/engine/JupiterTest.java" to """
                package dev.engine;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class JupiterTest {
                    @Test void doubles() { assertEquals(2, new Subject().twice(1)); }
                }
            """.trimIndent(),
            "src/test/java/dev/engine/VintageTest.java" to """
                package dev.engine;
                import org.junit.Test;
                import static org.junit.Assert.assertEquals;
                public class VintageTest {
                    @Test public void doubles() { assertEquals(2, new Subject().twice(1)); }
                }
            """.trimIndent(),
            "src/test/java/dev/engine/NgTest.java" to """
                package dev.engine;
                import org.testng.annotations.Test;
                import static org.testng.Assert.assertEquals;
                public class NgTest {
                    @Test public void doubles() { assertEquals(new Subject().twice(1), 2); }
                }
            """.trimIndent(),
        )

        runner(dir, "test").build()

        val map = dir.walkTopDown().first { it.name == "coverage.tsv" }.readText()
        listOf(
            "[engine:junit-jupiter]/[class:dev.engine.JupiterTest]/[method:doubles()]",
            "[engine:junit-vintage]/[runner:dev.engine.VintageTest]/[test:doubles(dev.engine.VintageTest)]",
            "[engine:testng]/[class:dev.engine.NgTest]/[method:doubles()]",
        ).forEach { id ->
            val record = map.lines().firstOrNull { it.endsWith("\t$id") }
            assertTrue(
                record != null && record.contains("dev.engine.Subject"),
                "no record covering the subject for $id: $map",
            )
        }
    }

    @Test
    fun `the vintage engine keeps its coverage when the agent is also attached`(@TempDir dir: File) {
        // The vintage engine drives RunNotifier, which the agent's hook also rewrites. If both
        // capture, each resets the other's window and a record comes back covering nothing. Such a
        // record is known to the map, so the unknown-test rule does not force it: a silent skip.
        project(
            dir,
            """
                testImplementation("junit:junit:4.13.2")
                testRuntimeOnly("org.junit.vintage:junit-vintage-engine:5.11.4")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            """.trimIndent(),
            "useJUnitPlatform()",
            subject,
            "src/test/java/dev/engine/SubjectTest.java" to """
                package dev.engine;
                import org.junit.Test;
                import static org.junit.Assert.assertEquals;
                public class SubjectTest {
                    @Test public void doubles() { assertEquals(2, new Subject().twice(1)); }
                    @Test public void triples() { assertEquals(6, new Subject().twice(3)); }
                }
            """.trimIndent(),
        )

        runner(dir, "test", "-Pyoriwake.internal.loaded").build()

        val map = dir.walkTopDown().first { it.name == "coverage.tsv" }.readText()
        val platformRecords = map.lines().filter { it.contains("[runner:dev.engine.SubjectTest]") }
        assertTrue(platformRecords.size >= 2, "expected a record per vintage test, got: $map")
        // Every Platform record must still name the classes it covered.
        platformRecords.forEach { record ->
            assertTrue(record.contains("dev.engine.Subject"), "a vintage record lost its coverage: $map")
        }
        // And the hook must not have run at all here; it is for runners with no Platform listener.
        assertTrue(
            !map.contains("[engine:junit4]"),
            "the JUnit 4 hook captured on a Platform task, which is what stole the coverage: $map",
        )
    }
}
