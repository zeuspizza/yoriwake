package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.report.Json
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CompletableFuture
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A build that repeats failed tests with Gradle's own `retry { }`, there from 9.10 on. It hands a later
 * round the failed tests alone and takes one in which nothing failed for a pass, so a failed test left out
 * there would end in a green build.
 */
class GradleRetryFunctionalTest : FunctionalTestSupport() {

    /** Driven by this class itself, in the 8.14 suite, until a suite runs on a Gradle that has the retry. */
    private val gradle = if (FunctionalGradle.atLeast(9, 10)) FunctionalGradle.version else "9.10.0-milestone-3"

    @BeforeEach
    fun once() = assumeTrue(FunctionalGradle.version == "8.14" || FunctionalGradle.atLeast(9, 10), "runs in the 8.14 suite only")

    private fun on(dir: File, vararg args: String): GradleRunner =
        runner(dir, *args).withGradleVersion(gradle).withTestKitDir(FunctionalGradle.testKitDir(gradle))

    private val select = arrayOf("-Pyoriwake.select", "-Pyoriwake.base=HEAD")

    private enum class Framework(val use: String, val dependencies: String, val imports: String) {
        JUPITER(
            "useJUnitPlatform()",
            "testImplementation(\"org.junit.jupiter:junit-jupiter:5.11.4\"); testRuntimeOnly(\"org.junit.platform:junit-platform-launcher:1.11.4\")",
            "import org.junit.jupiter.api.*;",
        ),
        VINTAGE(
            "useJUnitPlatform()",
            "testImplementation(\"junit:junit:4.13.2\"); testRuntimeOnly(\"org.junit.vintage:junit-vintage-engine:5.11.4\"); " +
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher:1.11.4\")",
            "import org.junit.*;",
        ),
        TESTNG_ENGINE(
            "useJUnitPlatform()",
            "testImplementation(\"org.testng:testng:7.10.2\"); testRuntimeOnly(\"org.junit.support:testng-engine:1.1.0\"); " +
                "testRuntimeOnly(\"org.junit.platform:junit-platform-launcher:1.11.4\")",
            "import org.testng.annotations.*;",
        ),
        JUNIT4("useJUnit()", "testImplementation(\"junit:junit:4.13.2\")", "import org.junit.*;"),
        TESTNG("useTestNG()", "testImplementation(\"org.testng:testng:7.10.2\")", "import org.testng.annotations.*;"),
    }

    /** `Script.fails("x")` prints that x ran, and fails it always or once, as [arm] has said since. */
    private val script = "src/test/java/dev/sample/Script.java" to """
        package dev.sample;
        import java.nio.file.*;
        final class Script {
            private Script() {}
            static void fails(String name) throws Exception {
                System.out.println("RAN " + name);
                Path dir = Path.of(System.getProperty("script.dir"));
                if (Files.exists(dir.resolve(name + ".always")) || Files.deleteIfExists(dir.resolve(name + ".once"))) {
                    throw new IllegalStateException(name + " fails");
                }
            }
        }
    """.trimIndent()

    private fun arm(dir: File, vararg names: String) = names.forEach {
        File(dir, "build/script/$it").apply { parentFile.mkdirs() }.writeText("")
    }

    /** A recorded and committed build of [tests], each a class and its body, that retries as [retry] says. */
    private fun recorded(
        dir: File, on: Framework, tests: Map<String, String>, retry: String = "retry { maxRetries.set(1) }",
        plugin: String = "", settings: String = "", more: String = "",
    ) {
        build(
            dir,
            "build.gradle.kts" to """
                plugins {
                    java
                    jacoco
                    $plugin
                    id("io.github.zeuspizza.yoriwake")
                }
                repositories { mavenCentral() }
                dependencies { ${on.dependencies} }
                tasks.test {
                    ${on.use}
                    testLogging.showStandardStreams = true
                    systemProperty("script.dir", layout.buildDirectory.dir("script").get().asFile.absolutePath)
                    $retry
                    $more
                }
            """.trimIndent(),
            oneClass, secondClass, script,
            *tests.map { (name, body) ->
                "src/test/java/dev/sample/$name.java" to "package dev.sample;\n${on.imports}\n$body\n"
            }.toTypedArray(),
        )
        File(dir, "settings.gradle.kts").writeText("$settings\nrootProject.name = \"sample\"\n")
        committed(dir)
        on(dir, "test").build()
    }

    private fun runs(output: String, name: String) = output.lines().count { it.trim() == "RAN $name" }

    @Suppress("UNCHECKED_CAST")
    private fun lastRun(dir: File): Map<String, Any?> =
        Json.parse(File(File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory), "raw/last-run.json").readText()) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun marks(dir: File): List<Any?> = (lastRun(dir)["failures"] as List<Map<String, Any?>>).map { it["passedOnRetry"] }

    /** `reached` covers Beta and depends on `init` of another class, which covers Alpha alone. */
    private val dependent = mapOf(
        "InitTest" to """
            public class InitTest {
                @BeforeClass public void setUp() throws Exception { Script.fails("setUp"); }
                @Test(groups = "init") public void init() throws Exception { new Alpha().twice(1); Script.fails("init"); }
            }
        """.trimIndent(),
        "ReachedTest" to """
            public class ReachedTest {
                @Test(dependsOnGroups = "init") public void reached() throws Exception { new Beta().thrice(1); Script.fails("reached"); }
            }
        """.trimIndent(),
    )

    @Test
    fun `a TestNG test that runs only as another class's test depends on it is repeated, and keeps the build red`(@TempDir dir: File) {
        recorded(dir, Framework.TESTNG_ENGINE, dependent)
        changeBeta(dir)
        arm(dir, "init.always")

        val output = on(dir, "test", *select).buildAndFail().output

        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertEquals("DEPENDED_ON", decisionReasons(dir).entries.single { "init()" in it.key }.value, output)
        assertEquals(2, runs(output, "init"), output)
    }

    /** Holds a build given `-Pheld=<name>` once its first test JVM has ended, before a retry's. */
    private fun holding(signals: File) = """
        if (providers.gradleProperty("beside").isPresent) {
            binaryResultsDirectory.set(layout.buildDirectory.dir("beside/binary"))
            reports.junitXml.outputLocation.set(layout.buildDirectory.dir("beside/xml"))
            reports.html.outputLocation.set(layout.buildDirectory.dir("beside/html"))
        }
        providers.gradleProperty("held").orNull?.let { held ->
            addTestListener(object : TestListener {
                private var done = false
                override fun beforeSuite(suite: TestDescriptor) {}
                override fun beforeTest(test: TestDescriptor) {}
                override fun afterTest(test: TestDescriptor, result: TestResult) {}
                override fun afterSuite(suite: TestDescriptor, result: TestResult) {
                    if (done || !suite.name.startsWith("Gradle Test Executor")) return
                    done = true
                    val signals = File("${signals.invariantSeparatorsPath}")
                    File(signals, held + "-reached").writeText("")
                    val until = System.nanoTime() + 300_000_000_000
                    while (!File(signals, held + "-go").exists()) { check(System.nanoTime() < until) { "never released" }; Thread.sleep(50) }
                }
            })
        }
    """.trimIndent()

    @Test
    fun `a failed test is repeated though another build of the task began before the retry`(@TempDir dir: File, @TempDir signals: File) {
        recorded(dir, Framework.TESTNG_ENGINE, dependent, more = holding(signals))
        changeBeta(dir)
        arm(dir, "init.always")
        val builds = mutableListOf<CompletableFuture<BuildResult>>()
        fun started(name: String, vararg more: String) {
            val build = CompletableFuture.supplyAsync { on(dir, "test", *select, "-Pheld=$name", *more).buildAndFail() }.also(builds::add)
            while (!File(signals, "$name-reached").exists()) {
                check(!build.isDone) { "the build ended before it was held: ${build.get().output}" }
                Thread.sleep(50)
            }
        }
        try {
            started("one")
            started("two", "-Pbeside")
            File(signals, "one-go").writeText("")
            val output = builds.first().get().output

            assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
            assertEquals(2, runs(output, "init"), output)
        } finally {
            // Both end before their directories go.
            listOf("one", "two").forEach { File(signals, "$it-go").writeText("") }
            builds.forEach { build -> build.handle { _, _ -> }.join() }
        }
    }

    @Test
    fun `the class of such a TestNG test is repeated when its set-up fails, and keeps the build red`(@TempDir dir: File) {
        recorded(dir, Framework.TESTNG_ENGINE, dependent)
        changeBeta(dir)
        arm(dir, "setUp.always")

        val output = on(dir, "test", *select).buildAndFail().output

        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertEquals(2, runs(output, "setUp"), output)
    }

    @Test
    fun `a test that runs only for its class, whose runner yoriwake does not know, is repeated and keeps the build red`(@TempDir dir: File) {
        val own = "public class Own extends org.junit.runners.BlockJUnit4ClassRunner { public Own(Class<?> c) throws Exception { super(c); } }"
        val test = """
            @org.junit.runner.RunWith(Own.class) @FixMethodOrder(org.junit.runners.MethodSorters.NAME_ASCENDING)
            public class OwnTest {
                @Test public void aOther() throws Exception { new Alpha().twice(1); Script.fails("aOther"); }
                @Test public void bReached() { new Beta().thrice(1); }
            }
        """.trimIndent()
        recorded(dir, Framework.VINTAGE, mapOf("Own" to own, "OwnTest" to test))
        changeBeta(dir)
        arm(dir, "aOther.always")

        val output = on(dir, "test", *select).buildAndFail().output

        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertEquals(2, runs(output, "aOther"), output)
    }

    private fun flips(type: String = "FlipsTest", static: String = "") =
        mapOf(type to "public class $type { @Test public $static void flips() throws Exception { new Alpha().twice(1); Script.fails(\"flips\"); } }")

    @Test
    fun `a test Gradle's retry passed says so in each framework, from a reused configuration too`(@TempDir top: File) {
        for (framework in listOf(Framework.JUPITER, Framework.JUNIT4, Framework.TESTNG)) {
            val dir = File(top, framework.name).apply { mkdirs() }
            recorded(dir, framework, flips())
            for (time in listOf("stored", "reused")) {
                arm(dir, "flips.once")
                val output = on(dir, "cleanTest", "test").build().output

                assertEquals(2, runs(output, "flips"), output)
                assertEquals(listOf<Any?>(true), marks(dir), "$framework, $time")
            }
        }
    }

    @Test
    fun `the plugin's block is Gradle's own, and a pass on retry is marked with it as well`(@TempDir dir: File) {
        recorded(dir, Framework.JUNIT4, flips(), plugin = "id(\"org.gradle.test-retry\") version \"1.6.6\"")
        arm(dir, "flips.once")

        val output = on(dir, "cleanTest", "test").build().output

        assertEquals(2, runs(output, "flips"), output)
        assertEquals(listOf<Any?>(true), marks(dir))
    }

    @Test
    fun `a pass on Gradle's retry that fails the build, or that a filter leaves in doubt, is not marked`(@TempDir top: File) {
        val fails = File(top, "fails").apply { mkdirs() }
        recorded(fails, Framework.JUPITER, flips(), retry = "retry { maxRetries.set(1); failOnPassedAfterRetry.set(true) }")
        arm(fails, "flips.once")
        on(fails, "cleanTest", "test").buildAndFail()
        assertEquals(listOf<Any?>(false), marks(fails))
        @Suppress("UNCHECKED_CAST")
        assertEquals(listOf("task-failed"), (lastRun(fails)["incomplete"] as List<Map<String, Any?>>).map { it["kind"] })

        val filtered = File(top, "filtered").apply { mkdirs() }
        recorded(
            filtered, Framework.JUNIT4, flips(),
            retry = "retry { maxRetries.set(1); filter { excludeClasses.add(\"dev.sample.NoneTest\") } }",
        )
        arm(filtered, "flips.once")
        on(filtered, "cleanTest", "test").build()
        assertEquals(listOf<Any?>(false), marks(filtered))
    }

    @Test
    fun `a plain JUnit 4 class is left out whole, and a test kept only for its class is repeated`(@TempDir dir: File) {
        val pair = """
            @FixMethodOrder(org.junit.runners.MethodSorters.NAME_ASCENDING)
            public class PairTest {
                @Test public void aOther() throws Exception { new Alpha().twice(1); Script.fails("aOther"); }
                @Test public void bReached() { new Beta().thrice(1); }
            }
        """.trimIndent()
        recorded(dir, Framework.JUNIT4, mapOf("PairTest" to pair) + flips("AloneTest"))
        changeBeta(dir)

        val green = on(dir, "test", *select, "-Pyoriwake.narrowPlainRunners").build().output
        assertEquals(listOf(0, 1), listOf(runs(green, "flips"), runs(green, "aOther")), green)

        arm(dir, "aOther.always")
        val red = on(dir, "cleanTest", "test", *select, "-Pyoriwake.narrowPlainRunners").buildAndFail().output
        assertEquals(listOf(0, 2), listOf(runs(red, "flips"), runs(red, "aOther")), red)
    }

    @Test
    fun `Develocity's retry beside Gradle's repeats a test once`(@TempDir dir: File) {
        recorded(
            dir, Framework.JUPITER, flips(), settings = "plugins { id(\"com.gradle.develocity\") version \"4.6.0\" }",
            retry = "retry { maxRetries.set(1) }\n develocity { testRetry { maxRetries.set(1) } }",
        )
        arm(dir, "flips.once")

        val output = on(dir, "cleanTest", "test").build().output

        assertEquals(2, runs(output, "flips"), output)
        assertEquals(listOf<Any?>(true), marks(dir))
    }
}
