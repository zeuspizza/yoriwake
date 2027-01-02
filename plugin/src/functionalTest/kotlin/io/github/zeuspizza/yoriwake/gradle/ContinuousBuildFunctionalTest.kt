package io.github.zeuspizza.yoriwake.gradle

import org.gradle.tooling.BuildCancelledException
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * `gradle -t test -Pyoriwake.select`: each cycle a save starts selects what a selecting run started
 * by hand would at that moment. Gradle configures the build again for a cycle, or loads the
 * configuration cache entry a new build would load, so nothing of an earlier cycle's change set may
 * be left in a later one.
 *
 * Driven through the Tooling API, since TestKit cannot end a continuous build, with the plugin
 * resolved from the repository this build publishes to. These builds watch the files, as a continuous build
 * needs it: an edit the system reports late starts its cycle late, and one it never reports ends the wait, red.
 */
class ContinuousBuildFunctionalTest : FunctionalTestSupport() {

    /** Reads a file Gradle knows nothing of: no task declares it, so saving it starts no cycle. */
    private val fixtureTest = "src/test/java/dev/sample/AaFixtureTest.java" to """
        package dev.sample;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertFalse;
        class AaFixtureTest {
            @Test void passes() throws Exception { assertFalse(Files.readString(Path.of("data/fixture.txt")).isEmpty()); }
        }
    """.trimIndent()

    private val alpha = "dev.sample.AlphaTest"
    private val beta = "dev.sample.BetaTest"
    private val fixture = "dev.sample.AaFixtureTest"

    /** A committed sample whose classes run by name, so a change to Beta is seen by BetaTest alone. */
    private fun sample(dir: File) {
        build(
            dir,
            "build.gradle.kts" to PublishedPlugin.versioned(minimalBuild),
            "gradle.properties" to "org.gradle.continuous.quietperiod=500\n",
            "data/fixture.txt" to "one\n",
            oneClass, oneTest, secondClass, secondTest, fixtureTest, classOrderByName,
        )
        File(dir, "settings.gradle.kts").writeText(PublishedPlugin.settings)
        committed(dir)
    }

    /** One build of its own, which ends. */
    private fun byHand(dir: File, vararg args: String) {
        val connector = PublishedPlugin.connector(dir)
        try {
            connector.connect().use { it.newBuild().forTasks("test").withArguments("--stacktrace", *args).run() }
        } finally {
            connector.disconnect()
        }
    }

    private fun betaSource(dir: File) = File(dir, "src/main/java/dev/sample/Beta.java")

    private fun beta(body: String, comment: String = "") =
        "package dev.sample;\n${comment}public class Beta { public int thrice(int n) { return $body; } }\n"

    /** One continuous build, read cycle by cycle from its output. */
    private inner class Session(val dir: File, private val output: ByteArrayOutputStream, private val broken: () -> Throwable?) {
        private var seen = 0

        private fun ended() = output.toString().split(WAITING).dropLast(1)

        /** The next cycle's output, awaited on Gradle's own line and never on a pause. */
        private fun next(deadline: Long): String {
            while (ended().size <= seen) {
                broken()?.let { throw AssertionError("the continuous build ended:\n$output", it) }
                check(System.nanoTime() < deadline) { "the cycle did not end within four minutes:\n$output" }
                Thread.sleep(100)
            }
            return ended()[seen++]
        }

        /**
         * Waits until no cycle has run for several quiet periods. Where file events arrive late, a file
         * a cycle wrote starts one no edit asked for, and the next edit must not fall into it.
         */
        private fun settle(deadline: Long) {
            var length = -1
            while (length != output.size() || !output.toString().trimEnd().endsWith(WAITING_LINE)) {
                check(System.nanoTime() < deadline) { "cycles keep starting:\n$output" }
                length = output.size()
                Thread.sleep(2_000)
            }
            seen = ended().size
        }

        private fun deadline() = System.nanoTime() + Duration.ofMinutes(4).toNanos()

        /** The output of the cycle the session starts with. */
        fun first(): String = deadline().let { deadline -> next(deadline).also { settle(deadline) } }

        /** The output of the cycle that saving [saved] started. Gradle names the first three files alone. */
        fun awaitCycleOf(saved: File): String {
            val deadline = deadline()
            while (true) {
                val cycle = next(deadline)
                val started = cycle.substringBefore(STARTED, "")
                if (saved.name in started || MORE in started) return cycle.also { settle(deadline) }
            }
        }

        /** Saves [text] into [saved], or deletes it, and returns the output of the cycle that starts. */
        fun cycle(saved: File, text: String?): String {
            File(dir, "build/test-results").deleteRecursively()
            if (text == null) saved.delete() else save(saved, text)
            return awaitCycleOf(saved)
        }

        /** In one step, so no cycle starts on a file half written. */
        fun save(saved: File, text: String) {
            val whole = File(dir, ".gradle/saved").apply { writeText(text) }
            Files.move(whole.toPath(), saved.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun continuously(dir: File, vararg args: String, body: Session.() -> Unit) {
        // Records the map, as a user does before selecting. It also unpacks the agent's jar, an input of
        // the task, which a session that unpacked it can take for an edit.
        byHand(dir)
        val output = ByteArrayOutputStream()
        val connector = PublishedPlugin.connector(dir)
        val cancel = GradleConnector.newCancellationTokenSource()
        val failure = AtomicReference<Throwable?>(null)
        try {
            val connection: ProjectConnection = connector.connect()
            val running = thread(name = "continuous-build") {
                try {
                    connection.newBuild().forTasks("test")
                        .withArguments("--continuous", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "--stacktrace", *args)
                        .withCancellationToken(cancel.token())
                        .setStandardOutput(output)
                        .setStandardError(output)
                        .run()
                    failure.set(IllegalStateException("Gradle left continuous mode by itself"))
                } catch (_: BuildCancelledException) {
                    // How each session ends.
                } catch (broken: Throwable) {
                    failure.set(broken)
                }
            }
            try {
                Session(dir, output) { failure.get() }.body()
            } finally {
                cancel.cancel()
                running.join(Duration.ofMinutes(1).toMillis())
                connection.close()
            }
        } finally {
            connector.disconnect()
            print(output)
        }
    }

    private fun assertCycles(dir: File, cache: Boolean) {
        val args = if (cache) "--configuration-cache" else "--no-configuration-cache"
        sample(dir)
        val source = betaSource(dir)
        val added = File(dir, "src/test/resources/added.txt")
        continuously(dir, args) {
            // Nothing changed: a selecting run cannot tell that from having no change set.
            val first = first()
            assertEquals(setOf(fixture, alpha, beta), ranTests(dir), first)

            val narrowed = cycle(source, beta("n + n + n"))
            assertEquals(setOf(beta), ranTests(dir), narrowed)

            // Another edit of a file the change set holds already, for which Gradle reuses its entry.
            val again = cycle(source, beta("n * 2 + n"))
            assertEquals(setOf(beta), ranTests(dir), again)
            assertEquals(cache, "Reusing configuration cache" in again, again)

            // Every edit since the recording counts, not the last save alone.
            val both = cycle(
                File(dir, "src/main/java/dev/sample/Alpha.java"),
                "package dev.sample;\npublic class Alpha { public int twice(int n) { return n + n; } }\n",
            )
            assertEquals(setOf(alpha, beta), ranTests(dir), both)

            // Whatever forces a full run forces it in a later cycle too, and so does taking it back.
            val resource = cycle(added, "added\n")
            assertEquals(setOf(fixture, alpha, beta), ranTests(dir), resource)
            val removed = cycle(added, null)
            assertEquals(setOf(fixture, alpha, beta), ranTests(dir), removed)

            // The full runs' own state is gone from the task in the next cycle.
            val after = cycle(source, beta("3 * n"))
            assertEquals(setOf(alpha, beta), ranTests(dir), after)
        }
        val inTheLastCycle = ranTests(dir)
        File(dir, "build/test-results").deleteRecursively()
        byHand(dir, "-Pyoriwake.select", "-Pyoriwake.base=HEAD", args)
        assertEquals(ranTests(dir), inTheLastCycle, "a run by hand on the same tree runs other tests")
    }

    @Test
    fun `each cycle selects from the tree as it is, with the configuration cache`(@TempDir dir: File) =
        assertCycles(dir, cache = true)

    @Test
    fun `each cycle selects from the tree as it is, without the configuration cache`(@TempDir dir: File) =
        assertCycles(dir, cache = false)

    @Test
    fun `a file no task declares counts in the next cycle`(@TempDir dir: File) {
        sample(dir)
        continuously(dir, "--configuration-cache") {
            first()
            File(dir, "data/fixture.txt").writeText("two\n")

            // The compiled class stays as it was: only the fixture can move the task.
            val output = cycle(betaSource(dir), beta("n * 3", comment = "/** A comment. */ "))

            // Coverage does not see a file a test opens, so its edit runs every test.
            assertEquals(setOf(fixture, alpha, beta), ranTests(dir), output)
            assertContains(output, "data/fixture.txt")
        }
    }

    @Test
    fun `a file saved while the tests run is selected by the next cycle`(@TempDir dir: File) {
        sample(dir)
        val hold = File(dir, ".gradle/hold")
        val waiting = File(dir, ".gradle/waiting")
        // Holds a cycle in its last test until the edit is made.
        val holdTest = File(dir, "src/test/java/dev/sample/ZzHoldTest.java")
        holdTest.writeText(
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;
            class ZzHoldTest {
                @Test void passes() throws Exception {
                    if (!Files.exists(Path.of(".gradle/hold"))) return;
                    Files.createFile(Path.of(".gradle/waiting"));
                    while (Files.exists(Path.of(".gradle/hold"))) Thread.sleep(50);
                }
            }
            """.trimIndent(),
        )
        commit(dir, "a test that waits")
        continuously(dir, "--configuration-cache") {
            first()
            hold.createNewFile()
            // An edited test class runs. This one is the last by name, so its edit reaches no other.
            save(holdTest, holdTest.readText() + "\n// An edit.\n")
            val deadline = System.nanoTime() + Duration.ofMinutes(4).toNanos()
            while (!waiting.exists()) {
                check(System.nanoTime() < deadline) { "the cycle never reached its tests" }
                Thread.sleep(50)
            }
            // Broken, so a cycle that left BetaTest out would be green.
            val source = betaSource(dir)
            save(source, beta("0"))
            Thread.sleep(1_000)
            hold.delete()

            val output = awaitCycleOf(source)
            assertContains(output, "BetaTest > passes() FAILED")
            assertContains(ranTests(dir), beta, output)
            assertFalse(alpha in ranTests(dir), output)

            val fixed = cycle(source, beta("n * 3"))
            assertContains(ranTests(dir), beta, fixed)
            assertFalse(alpha in ranTests(dir), fixed)
            assertFalse("FAILED" in fixed, fixed)
        }
    }

    private companion object {
        /** What Gradle prints once a cycle is over. */
        const val WAITING = "Waiting for changes to input files"
        const val WAITING_LINE = "$WAITING..."

        /** What Gradle prints after the files that start a cycle. */
        const val STARTED = "Change detected, executing build"

        /** What Gradle prints for the files after the third. */
        const val MORE = "and some more changes"
    }
}
