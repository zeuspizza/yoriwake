package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CompletableFuture
import kotlin.test.assertContains
import kotlin.test.assertFalse

/** Two builds that run one test execution in one checkout at the same time, each test JVM held as it starts. */
class BuildsAtOnceFunctionalTest : SelectionFunctionalFixture() {

    @TempDir
    lateinit var signals: File

    /** `lib`, a JVM per test class, whose first JVM waits while `pause-<the database>` is there; DatabaseTest reads one class or the other. */
    private fun project(dir: File) = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        intoPom(
            project, "lib",
            "<dependencies><dependency><groupId>org.junit.platform</groupId><artifactId>junit-platform-launcher</artifactId>" +
                "<scope>test</scope></dependency></dependencies>\n" +
                "  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                "<configuration><forkCount>1</forkCount><reuseForks>false</reuseForks></configuration></plugin></plugins></build>",
        )
        val tests = File(project, "lib/src/test/java/dev/demo/lib")
        File(tests, "DatabaseTest.java").writeText(
            """
            package dev.demo.lib;
            class DatabaseTest {
                @org.junit.jupiter.api.Test void reads() {
                    if ("pg".equals(System.getenv("DB"))) new Counter().twice(1); else new Greeter().greet("Ada");
                }
            }
            """.trimIndent()
        )
        val path = signals.invariantSeparatorsPath
        File(tests, "Pause.java").writeText(
            """
            package dev.demo.lib;
            import java.io.File;
            public class Pause implements org.junit.platform.launcher.LauncherSessionListener {
                @Override public void launcherSessionOpened(org.junit.platform.launcher.LauncherSession session) {
                    File pause = new File("$path/pause-" + System.getenv("DB"));
                    try {
                        if (pause.exists()) new File("$path/paused-" + System.getenv("DB")).createNewFile();
                        while (pause.exists()) Thread.sleep(50);
                    } catch (Exception e) { throw new IllegalStateException(e); }
                }
            }
            """.trimIndent()
        )
        File(project, "lib/src/test/resources/META-INF/services/org.junit.platform.launcher.LauncherSessionListener")
            .apply { parentFile.mkdirs() }.writeText("dev.demo.lib.Pause\n")
        File(project, ".gitignore").writeText("target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
    }

    private fun test(project: File, database: String, vararg arguments: String) =
        FunctionalMaven.run(maven, project, "test", "-pl", "lib", *arguments, environment = mapOf("DB" to database)).succeeded().output

    private fun held(project: File, database: String, vararg arguments: String): CompletableFuture<String> {
        File(signals, "pause-$database").writeText("")
        val build = CompletableFuture.supplyAsync { test(project, database, *arguments) }
        while (!File(signals, "paused-$database").exists()) {
            check(!build.isDone) { "the build ended before its test JVM was held: ${build.get()}" }
            Thread.sleep(50)
        }
        return build
    }

    @Test
    fun `a recording that ends while another runs is not taken for the other's environment`(@TempDir dir: File) {
        val project = project(dir)
        test(project, "pg")
        val builds = mutableListOf<CompletableFuture<String>>()
        try {
            val one = held(project, "h2").also(builds::add)
            val two = held(project, "pg").also(builds::add)
            File(signals, "pause-h2").delete()
            assertContains(one.get(), "another build ran this test task")
            File(signals, "pause-pg").delete()
            assertContains(two.get(), "another build ran this test task")
        } finally {
            signals.listFiles().orEmpty().forEach(File::delete)
            // Ended before the directories go, also where the block failed.
            builds.forEach { build -> build.handle { _, _ -> }.join() }
        }
        File(project, "lib/src/main/java/dev/demo/lib/Counter.java").edit { source -> source.replace("return ", "return 0 + ").also { check(it != source) } }

        val output = test(project, "pg", "-Dyoriwake.select", "-Dyoriwake.base=HEAD")

        assertContains(output, "Running dev.demo.lib.DatabaseTest")
        assertContains(output, "Running dev.demo.lib.CounterTest")
        assertFalse("Running dev.demo.lib.GreeterTest" in output, output)
    }

    /** Each is handed its own selecting run's record, and the second's lists one test more. */
    @Test
    fun `a complement run leaves out what its own record lists though another complement runs beside it`(@TempDir dir: File) {
        val project = project(dir)
        for ((name, from) in listOf("Counter" to "return ", "Greeter" to "return ")) {
            File(project, "lib/src/main/java/dev/demo/lib/$name.java").edit { source -> source.replace(from, "assert true; $from").also { check(it != source) } }
            git(project, "commit", "-q", "-am", name)
        }
        test(project, "h2")
        fun recorded(base: String): String {
            test(project, "h2", "-Dyoriwake.select", "-Dyoriwake.base=$base")
            val record = File(project, ".yoriwake/yoriwake").walkTopDown().single { it.name == "selection.tsv" }
            record.copyTo(File(dir, "$base/${record.parentFile.name}/selection.tsv"))
            return "-Dyoriwake.complement=" + File(dir, base).invariantSeparatorsPath
        }
        val narrow = recorded("HEAD~1")
        val wide = recorded("HEAD~2")
        val builds = mutableListOf<CompletableFuture<String>>()
        try {
            val one = held(project, "h2", narrow).also(builds::add)
            held(project, "pg", wide).also(builds::add)
            File(signals, "pause-h2").delete()
            val output = one.get()

            assertContains(output, "Running dev.demo.lib.CounterTest")
            assertFalse("Running dev.demo.lib.GreeterTest" in output, output)
        } finally {
            signals.listFiles().orEmpty().forEach(File::delete)
            builds.forEach { build -> build.handle { _, _ -> }.join() }
        }
    }
}
