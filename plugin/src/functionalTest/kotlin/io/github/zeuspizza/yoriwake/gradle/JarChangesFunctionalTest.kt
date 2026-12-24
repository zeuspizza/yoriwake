package io.github.zeuspizza.yoriwake.gradle

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A library jar's module descriptor, packages and directory entries decide what a test finds, beside its
 * files: a test that notices one that changed runs, and an ordinary bump keeps narrowing.
 */
class JarChangesFunctionalTest : FunctionalTestSupport() {

    private val group = "dev.g" + UUID.randomUUID().toString().take(8)
    private var server: HttpServer? = null

    @AfterEach
    fun stop() { server?.stop(0) }

    /** Serves [repo] over HTTP, so Gradle copies its jars into the module cache. */
    private fun serve(repo: File): String {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/") { exchange ->
            val file = File(repo, exchange.requestURI.path)
            if (file.isFile) {
                exchange.sendResponseHeaders(200, if (exchange.requestMethod == "HEAD") -1 else file.length())
                if (exchange.requestMethod != "HEAD") exchange.responseBody.use { it.write(file.readBytes()) }
            } else exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        http.start()
        server = http
        return "http://127.0.0.1:${http.address.port}/"
    }

    private fun zip(target: File, entries: List<Pair<String, ByteArray>>) {
        target.parentFile.mkdirs()
        ZipOutputStream(target.outputStream()).use { out ->
            for ((name, content) in entries) {
                out.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) out.write(content)
                out.closeEntry()
            }
        }
    }

    private fun publish(repo: File, name: String, version: String, entries: List<Pair<String, ByteArray>>) {
        val base = File(repo, "$group/".replace('.', '/') + "$name/$version")
        zip(File(base, "$name-$version.jar"), entries)
        File(base, "$name-$version.pom").writeText(
            "<project><modelVersion>4.0.0</modelVersion><groupId>$group</groupId><artifactId>$name</artifactId><version>$version</version></project>"
        )
    }

    /** `dev.tool`'s classes with [descriptor], compiled with [version] as the module's when given. */
    private fun toolJar(work: File, descriptor: String, version: String?): List<Pair<String, ByteArray>> {
        val src = File(work, "src-" + UUID.randomUUID()).apply { File(this, "dev/tool").mkdirs() }
        File(src, "module-info.java").writeText(descriptor)
        File(src, "dev/tool/Tool.java").writeText(
            """
            package dev.tool;
            public class Tool implements java.util.spi.ToolProvider {
                public String name() { return "dev-tool"; }
                public int run(java.io.PrintWriter out, java.io.PrintWriter err, String... args) { return 0; }
            }
            """.trimIndent()
        )
        val out = File(src, "out")
        val options = listOf("-d", out.path, "--release", "11") + (version?.let { listOf("--module-version", it) }.orEmpty()) +
            listOf(File(src, "module-info.java").path, File(src, "dev/tool/Tool.java").path)
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, *options.toTypedArray()))
        return listOf("module-info.class", "dev/tool/Tool.class").map { it to File(out, it).readBytes() }
    }

    private fun script(url: String, dependency: String) = minimalBuild.replace(
        "repositories { mavenCentral() }",
        "repositories { mavenCentral()\n exclusiveContent { forRepository { maven { url = uri(\"$url\"); isAllowInsecureProtocol = true } }; filter { includeGroup(\"$group\") } } }",
    ) + "\ndependencies {\n    testImplementation(\"$dependency\")\n}\ntasks.test { testLogging { showStandardStreams = true } }\n"

    private fun commitAll(dir: File) {
        if (!File(dir, ".git").exists()) { ignoreBuildOutputs(dir); git(dir, "init") }
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")
    }

    private fun toolBump(dir: File, repo: File) {
        val plain = "module dev.tool { exports dev.tool; }"
        val providing = "module dev.tool { exports dev.tool; provides java.util.spi.ToolProvider with dev.tool.Tool; }"
        publish(repo, "tool", "1.0", toolJar(repo, plain, "1.0"))
        publish(repo, "tool", "1.1", toolJar(repo, providing, "1.1"))
        val url = serve(repo)
        build(
            dir, "build.gradle.kts" to script(url, "$group:tool:1.0"), oneClass, secondClass, classOrderByName,
            "src/main/java/module-info.java" to "module dev.sample { exports dev.sample; }",
            "src/test/java/module-info.java" to "open module dev.sample.test { requires dev.sample; requires dev.tool; " +
                "requires org.junit.jupiter.api; uses java.util.spi.ToolProvider; }",
            "src/test/java/dev/sample/test/AaServicesTest.java" to """
                package dev.sample.test;
                import java.util.ServiceLoader;
                import java.util.spi.ToolProvider;
                class AaServicesTest {
                    @org.junit.jupiter.api.Test void noTool() {
                        org.junit.jupiter.api.Assertions.assertEquals(2, new dev.sample.Alpha().twice(1));
                        long tools = ServiceLoader.load(ToolProvider.class).stream().filter(p -> p.type().getName().startsWith("dev.tool")).count();
                        org.junit.jupiter.api.Assertions.assertEquals(0, tools);
                    }
                }
            """.trimIndent(),
            "src/test/java/dev/sample/test/BbPlainTest.java" to """
                package dev.sample.test;
                class BbPlainTest {
                    @org.junit.jupiter.api.Test void passes() { org.junit.jupiter.api.Assertions.assertEquals(3, new dev.sample.Beta().thrice(1)); }
                }
            """.trimIndent(),
            "src/test/java/dev/sample/test/ZzToolTest.java" to """
                package dev.sample.test;
                class ZzToolTest {
                    @org.junit.jupiter.api.Test void named() {
                        org.junit.jupiter.api.Assertions.assertEquals(2, new dev.sample.Alpha().twice(1));
                        org.junit.jupiter.api.Assertions.assertEquals("dev-tool", new dev.tool.Tool().name());
                    }
                }
            """.trimIndent(),
        )
        commitAll(dir)
        val captured = runner(dir, "test").build().output
        assertContains(captured, "map updated:")
        File(dir, "build.gradle.kts").writeText(script(url, "$group:tool:1.1"))
        commitAll(dir)
    }

    private fun checkToolBump(dir: File) {
        // First: the selecting run records when it runs every test, and the bump is then the recorded state.
        val explained = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD~1").build().output
        File(dir, "build/test-results").deleteRecursively()
        val selecting = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD~1").run().output
        val selected = ranTests(dir)
        val full = runner(dir, "test", "-Pyoriwake.disabled", "--rerun-tasks").buildAndFail().output
        assertContains(full, "AaServicesTest > noTool() FAILED")
        assertTrue("dev.sample.test.AaServicesTest" in selected, selecting)
        assertContains(selecting, "changed its module descriptor")
        assertContains(explained, "changed its module descriptor", message = "the explanation differs from the run")
    }

    @Test
    fun `a bumped module that gains a provider runs the test asking for one`(@TempDir dir: File, @TempDir repo: File) {
        toolBump(dir, repo)
        checkToolBump(dir)
    }

    private val scanTest = "src/test/java/dev/sample/AaScanTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        class AaScanTest {
            @Test void nothingToScan() {
                assertEquals(2, new Alpha().twice(1));
                assertNull(getClass().getClassLoader().getResource("lib/scan/"));
            }
        }
    """.trimIndent()

    private val dataTest = "src/test/java/dev/sample/ZzDataTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        class ZzDataTest {
            @Test void reads() { assertEquals(2, new Alpha().twice(1)); assertNotNull(getClass().getClassLoader().getResource("lib/scan/data.txt")); }
        }
    """.trimIndent()

    private val data = "lib/scan/data.txt" to "a".toByteArray()
    private val directories = listOf("lib/" to ByteArray(0), "lib/scan/" to ByteArray(0))

    @Test
    fun `a bumped library that gains directory entries runs the test that looked for the directory`(@TempDir dir: File, @TempDir repo: File) {
        publish(repo, "scan", "1.0", listOf(data))
        publish(repo, "scan", "1.1", directories + data)
        val url = serve(repo)
        build(dir, "build.gradle.kts" to script(url, "$group:scan:1.0"), oneClass, secondClass, secondTest, classOrderByName, scanTest, dataTest)
        commitAll(dir)
        assertContains(runner(dir, "test").build().output, "map updated:")
        File(dir, "build.gradle.kts").writeText(script(url, "$group:scan:1.1"))
        commitAll(dir)
        val selecting = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD~1").run().output
        val selected = ranTests(dir)
        val full = runner(dir, "test", "-Pyoriwake.disabled", "--rerun-tasks").buildAndFail().output
        assertContains(full, "AaScanTest > nothingToScan() FAILED")
        assertTrue("dev.sample.AaScanTest" in selected, selecting)
    }

    @Test
    fun `a jar outside the build that gains directory entries runs the test that looked for the directory`(@TempDir dir: File, @TempDir vendor: File) {
        val jar = File(vendor, "vendor.jar")
        zip(jar, listOf(data))
        build(
            dir, "build.gradle.kts" to minimalBuild + "\ndependencies { testImplementation(files(\"${jar.invariantSeparatorsPath}\")) }\n",
            oneClass, secondClass, secondTest, classOrderByName, scanTest, dataTest,
        )
        commitAll(dir)
        assertContains(runner(dir, "test").build().output, "map updated:")
        zip(jar, directories + data)
        changeBeta(dir)
        commitAll(dir)
        val selecting = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD~1").run().output
        val selected = ranTests(dir)
        val full = runner(dir, "test", "-Pyoriwake.disabled", "--rerun-tasks").buildAndFail().output
        assertContains(full, "AaScanTest > nothingToScan() FAILED")
        assertTrue("dev.sample.AaScanTest" in selected, selecting)
    }

    @Test
    fun `a bumped module that gains a package runs the test probing for a class of it`(@TempDir dir: File, @TempDir repo: File) = gainedPackage(dir, repo, modular = true)

    @Test
    fun `a library on the class path that gains a package runs only the tests that reached it or looked there`(@TempDir dir: File, @TempDir repo: File) = gainedPackage(dir, repo, modular = false)

    /** The probe looks for an optional class by name and expects none. */
    private fun gainedPackage(dir: File, repo: File, modular: Boolean) {
        val tool = toolJar(repo, "module dev.tool { exports dev.tool; }", null).filter { modular || it.first != "module-info.class" }
        val src = File(repo, "src-extra").apply { mkdirs() }
        File(src, "Fast.java").writeText("package dev.extra; public class Fast { }")
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", File(src, "out").path, "--release", "11", File(src, "Fast.java").path))
        publish(repo, "tool", "1.0", tool)
        publish(repo, "tool", "1.1", tool + ("dev/extra/Fast.class" to File(src, "out/dev/extra/Fast.class").readBytes()))
        val url = serve(repo)
        val probe = "src/test/java/dev/sample/test/AbProbeTest.java" to """
            package dev.sample.test;
            class AbProbeTest {
                @org.junit.jupiter.api.Test void noFast() {
                    org.junit.jupiter.api.Assertions.assertEquals(2, new dev.sample.Alpha().twice(1));
                    org.junit.jupiter.api.Assertions.assertThrows(ClassNotFoundException.class, () -> Class.forName("dev.extra.Fast"));
                }
            }
        """.trimIndent()
        val user = "src/test/java/dev/sample/test/ZzToolTest.java" to """
            package dev.sample.test;
            class ZzToolTest {
                @org.junit.jupiter.api.Test void named() {
                    org.junit.jupiter.api.Assertions.assertEquals(2, new dev.sample.Alpha().twice(1));
                    org.junit.jupiter.api.Assertions.assertEquals("dev-tool", new dev.tool.Tool().name());
                }
            }
        """.trimIndent()
        val plain = "src/test/java/dev/sample/test/AaPlainTest.java" to """
            package dev.sample.test;
            class AaPlainTest {
                @org.junit.jupiter.api.Test void passes() { org.junit.jupiter.api.Assertions.assertEquals(2, new dev.sample.Alpha().twice(1)); }
            }
        """.trimIndent()
        val modules = if (!modular) emptyArray() else arrayOf(
            "src/main/java/module-info.java" to "module dev.sample { exports dev.sample; }",
            "src/test/java/module-info.java" to "open module dev.sample.test { requires dev.sample; requires dev.tool; requires org.junit.jupiter.api; }",
        )
        build(dir, "build.gradle.kts" to script(url, "$group:tool:1.0"), oneClass, secondClass, classOrderByName, plain, probe, user, *modules)
        commitAll(dir)
        assertContains(runner(dir, "test").build().output, "map updated:")
        File(dir, "build.gradle.kts").writeText(script(url, "$group:tool:1.1"))
        commitAll(dir)
        File(dir, "build/test-results").deleteRecursively()
        val selecting = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD~1").run().output
        val selected = ranTests(dir)
        assertContains(runner(dir, "test", "-Pyoriwake.disabled", "--rerun-tasks").buildAndFail().output, "AbProbeTest > noFast() FAILED")
        assertTrue("dev.sample.test.AbProbeTest" in selected, selecting)
        assertEquals(modular, "dev.sample.test.AaPlainTest" in selected, selecting)
    }

    @Test
    fun `explain takes a library from the module path a variable names now, by a reused entry too`(@TempDir dir: File, @TempDir repo: File) {
        publish(repo, "tool", "1.0", toolJar(repo, "module dev.tool { exports dev.tool; }", "1.0"))
        publish(repo, "tool", "1.1", toolJar(repo, "module dev.tool { exports dev.tool; provides java.util.spi.ToolProvider with dev.tool.Tool; }", "1.1"))
        val url = serve(repo)
        build(dir, "build.gradle.kts" to script(url, "$group:tool:1.0"), oneClass, oneTest)
        commitAll(dir)
        assertContains(runner(dir, "test").build().output, "map updated:")
        File(dir, "build.gradle.kts").writeText(script(url, "$group:tool:1.1"))
        commitAll(dir)
        val plain = System.getenv() - setOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")
        fun explained(environment: Map<String, String>) = runner(dir, "yoriwakeExplainTest", "--configuration-cache", "-Pyoriwake.base=HEAD~1")
            .withEnvironment(environment).build().output

        val without = explained(plain)
        assertFalse("changed its module descriptor" in without, without)
        val with = explained(plain + ("JAVA_TOOL_OPTIONS" to "--module-path=${File(repo, "none").path}"))
        assertContains(with, "Configuration cache entry reused")
        assertContains(with, "changed its module descriptor")
    }
}
