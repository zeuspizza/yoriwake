package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** A retry runs a failed plain JUnit 4 test again, though selection kept it only for its class. */
class PlainRunnerRetryFunctionalTest : FunctionalTestSupport() {

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["org.gradle.test-retry", "Develocity"])
    fun `a plain JUnit 4 test kept only for its class runs again when it fails`(retrying: String, @TempDir dir: File) {
        val testRetry = retrying == "org.gradle.test-retry"
        val plugin = if (testRetry) "id(\"org.gradle.test-retry\") version \"1.6.6\"" else ""
        val retry = if (testRetry) "retry { maxRetries.set(1) }" else "develocity { testRetry { maxRetries.set(1) } }"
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
                dependencies { testImplementation("junit:junit:4.13.2") }
                tasks.test {
                    useJUnit()
                    systemProperty("script.dir", layout.buildDirectory.dir("script").get().asFile.absolutePath)
                    $retry
                }
            """.trimIndent(),
            oneClass, secondClass,
            "src/test/java/dev/sample/FlipTest.java" to """
                package dev.sample;
                import java.nio.file.*;
                import org.junit.*;
                import org.junit.runners.MethodSorters;
                @FixMethodOrder(MethodSorters.NAME_ASCENDING)
                public class FlipTest {
                    @Test public void flips() throws Exception {
                        Assert.assertEquals(2, new Alpha().twice(1));
                        Path dir = Paths.get(System.getProperty("script.dir"));
                        // Fails the first time it runs once armed.
                        if (Files.deleteIfExists(dir.resolve("armed"))) Assert.fail("armed");
                    }
                    @Test public void zSibling() { Assert.assertEquals(3, new Beta().thrice(1)); }
                }
            """.trimIndent(),
        )
        if (!testRetry) File(dir, "settings.gradle.kts").writeText(
            "plugins { id(\"com.gradle.develocity\") version \"4.6.0\" }\nrootProject.name = \"sample\"\n",
        )
        committed(dir)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        changeBeta(dir)
        File(dir, "build/script").mkdirs()
        File(dir, "build/script/armed").writeText("")

        // Green only if the retry ran it again: a retry plugin fails the build over a test it could not.
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.narrowPlainRunners").build().output

        val report = File(dir, "build/test-results/test/TEST-dev.sample.FlipTest.xml").readText()
        assertEquals(2, Regex("""<testcase name="flips"""").findAll(report).count(), output)
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertContains(decisionReasons(dir).entries.single { "flips" in it.key }.value, "CLASS_GRANULARITY", message = output)
    }
}
