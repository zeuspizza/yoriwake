package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A test runtime classpath that resolves a dependency to another jar than the capture's runs every
 * test, whatever changed it: a file `pathIgnore` leaves out, a property, or nothing in the tree.
 */
class ChangedDependenciesFunctionalTest : FunctionalTestSupport() {

    /** Runs first by name and passes on any version; loads nothing a change to Beta reaches. */
    private val versionTest = "src/test/java/dev/sample/AaVersionTest.java" to """
        package dev.sample;
        import org.apache.commons.lang3.StringUtils;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertNotNull;
        class AaVersionTest {
            @Test void loads() { assertNotNull(StringUtils.class.getPackage().getImplementationVersion()); }
        }
    """.trimIndent()

    /** commons-lang3 at the version [versionFrom] gives, and the two-class sample; committed and captured. */
    private fun captured(dir: File, versionFrom: String, vararg sources: Pair<String, String>, args: List<String> = emptyList()) {
        val buildScript = minimalBuild + "\n" + versionFrom +
            "\ndependencies { testImplementation(\"org.apache.commons:commons-lang3:${'$'}lang3\") }\n"
        build(dir, "build.gradle.kts" to buildScript, oneClass, oneTest, secondClass, secondTest, versionTest, classOrderByName, *sources)
        committed(dir)
        runner(dir, "test", *args.toTypedArray()).build()
    }

    private fun select(dir: File, vararg args: String): String {
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *args).build().output
    }

    private val fromProperties = """
        val lang3 = file("versions.properties").readLines().first { it.startsWith("commons-lang3=") }.substringAfter("=")
        yoriwake { pathIgnore.addAll("**") }
    """.trimIndent()

    private val fromProjectProperty = """val lang3 = providers.gradleProperty("lang3").getOrElse("3.17.0")"""

    private fun table(dir: File) =
        File(File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory), "resource-digests")

    private fun assertRanEverything(dir: File, output: String) {
        assertTrue("dev.sample.AaVersionTest" in ranTests(dir), output)
        assertEquals("dependencies-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertTrue(output.lines().any { it.startsWith("[yoriwake] :test: ") && "commons-lang3" in it }, output)
    }

    @Test
    fun `a dependency version bumped in a properties file the build loads runs every test`(@TempDir dir: File) {
        captured(dir, fromProperties, "versions.properties" to "commons-lang3=3.17.0\n")
        File(dir, "versions.properties").writeText("commons-lang3=3.16.0\n")

        assertRanEverything(dir, select(dir))
    }

    @Test
    fun `a dependency a project property resolves to another version runs every test`(@TempDir dir: File) {
        captured(dir, fromProjectProperty, args = listOf("-Plang3=3.17.0"))
        changeBeta(dir)

        assertRanEverything(dir, select(dir, "-Plang3=3.16.0"))
    }

    @Test
    fun `an unchanged classpath selects as before`(@TempDir dir: File) {
        captured(dir, fromProjectProperty)
        changeBeta(dir)

        repeat(2) {
            val output = select(dir)

            assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
            assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        }
    }

    @Test
    fun `a map without dependency rows runs every test once`(@TempDir dir: File) {
        captured(dir, fromProjectProperty)
        val rows = table(dir).readLines()
        assertTrue(rows.any { it.startsWith("dependency:") }, rows.joinToString("\n"))
        table(dir).writeText(rows.filterNot { it.startsWith("dependency:") }.joinToString("") { "$it\n" })
        changeBeta(dir)

        val forced = select(dir)

        assertTrue("dev.sample.AaVersionTest" in ranTests(dir), forced)
        assertEquals("classpath-files-unrecorded", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], forced)
        assertContains(forced, "records no dependencies")

        val narrowed = select(dir)

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), narrowed)
        assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], narrowed)
    }

    /** A jar of [entries], with [classPath] as its manifest's `Class-Path` when given. */
    private fun jar(target: File, classPath: String?, vararg entries: Pair<String, String>) {
        target.parentFile.mkdirs()
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            if (classPath != null) mainAttributes[Attributes.Name.CLASS_PATH] = classPath
        }
        JarOutputStream(target.outputStream(), manifest).use { out ->
            for ((name, content) in entries) {
                out.putNextEntry(JarEntry(name))
                out.write(content.toByteArray())
                out.closeEntry()
            }
        }
    }

    /** Before Beta by name; reads the resource only `vendor.jar`'s manifest puts on the class path. */
    private val vendorTest = "src/test/java/dev/sample/AbVendorTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertNotNull;
        class AbVendorTest {
            @Test void reads() { assertNotNull(getClass().getResource("/vendor.properties")); }
        }
    """.trimIndent()

    /** [name], outside the root, carries no files; its manifest names [named] beside it. */
    private fun vendorCaptured(dir: File, vendor: File, name: String = "vendor.jar", named: String = "lib/a.jar") {
        jar(File(vendor, name), named)
        jar(File(vendor, named), null, "vendor.properties" to "flavor=a\n")
        val onClasspath = "dependencies { testRuntimeOnly(files(\"${File(vendor, name).invariantSeparatorsPath}\")) }"
        captured(dir, fromProjectProperty + "\n" + onClasspath, vendorTest)
    }

    @Test
    fun `a file only a dependency's manifest names runs every test when it is replaced`(@TempDir dir: File, @TempDir vendor: File) {
        vendorCaptured(dir, vendor)
        jar(File(vendor, "lib/a.jar"), null, "vendor.properties" to "flavor=b\n")
        changeBeta(dir)

        val output = select(dir)

        assertTrue("dev.sample.AbVendorTest" in ranTests(dir), output)
        assertEquals("dependencies-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertContains(output, "vendor.jar Class-Path lib/a.jar")
    }

    @Test
    fun `a file an upper-case JAR dependency's manifest names runs every test when it is replaced`(
        @TempDir dir: File,
        @TempDir vendor: File,
    ) {
        vendorCaptured(dir, vendor, "VENDOR.JAR")
        jar(File(vendor, "lib/a.jar"), null, "vendor.properties" to "flavor=b\n")
        changeBeta(dir)

        val output = select(dir)

        assertTrue("dev.sample.AbVendorTest" in ranTests(dir), output)
        assertEquals("dependencies-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertContains(output, "VENDOR.JAR Class-Path lib/a.jar")
    }

    @Test
    fun `a dependency whose manifest names a file selects as before when nothing changed`(@TempDir dir: File, @TempDir vendor: File) {
        vendorCaptured(dir, vendor)
        changeBeta(dir)

        repeat(2) {
            val output = select(dir)

            assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
            assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        }
    }

    // The JDK's class loader opens a file whose name `java.net.URI` rejects.
    /**
     * `real/vendor.jar`, whose manifest names `lib/a.jar` beside it, is on the classpath through the
     * link `elsewhere/vendor.jar`: the test JVM opens the jar by its real path, so `real/lib/a.jar`.
     */
    private fun linkedVendorCaptured(dir: File, vendor: File) {
        // On Windows a JVM before 24 does not resolve a link when it canonicalises a class path
        // entry, so it reads the name beside the link, which the row of the path as given holds.
        assumeFalse(windows, "the test JVM opens a linked jar by its real path only off Windows")
        val target = File(vendor, "real/vendor.jar")
        jar(target, "lib/a.jar")
        jar(File(vendor, "real/lib/a.jar"), null, "vendor.properties" to "flavor=a\n")
        val link = File(vendor, "elsewhere/vendor.jar").apply { parentFile.mkdirs() }
        assumeTrue(
            runCatching { java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath()) }.isSuccess,
            "this file system or user cannot create a symbolic link",
        )
        val onClasspath = "dependencies { testRuntimeOnly(files(\"${link.invariantSeparatorsPath}\")) }"
        captured(dir, fromProjectProperty + "\n" + onClasspath, vendorTest)
    }

    @Test
    fun `a file a symlinked dependency's manifest names beside its target runs every test when it is replaced`(
        @TempDir dir: File,
        @TempDir vendor: File,
    ) {
        linkedVendorCaptured(dir, vendor)
        jar(File(vendor, "real/lib/a.jar"), null, "vendor.properties" to "flavor=b\n")
        changeBeta(dir)

        val output = select(dir)

        assertTrue("dev.sample.AbVendorTest" in ranTests(dir), output)
        assertEquals("dependencies-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertContains(output, "vendor.jar Class-Path lib/a.jar (real path) (changed)")
    }

    @Test
    fun `a symlinked dependency whose manifest names a file selects as before when nothing changed`(
        @TempDir dir: File,
        @TempDir vendor: File,
    ) {
        linkedVendorCaptured(dir, vendor)
        changeBeta(dir)

        repeat(2) {
            val output = select(dir)

            assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
            assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        }
    }

    @Test
    fun `a file a dependency's manifest names with brackets runs every test when it is replaced`(
        @TempDir dir: File,
        @TempDir vendor: File,
    ) {
        vendorCaptured(dir, vendor, named = "lib/a[1].jar")
        jar(File(vendor, "lib/a[1].jar"), null, "vendor.properties" to "flavor=b\n")
        changeBeta(dir)

        val output = select(dir)

        assertTrue("dev.sample.AbVendorTest" in ranTests(dir), output)
        assertEquals("dependencies-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertContains(output, "vendor.jar Class-Path lib/a[1].jar (changed)")
    }

    @Test
    fun `a dependency whose manifest names a bracketed file selects as before when nothing changed`(
        @TempDir dir: File,
        @TempDir vendor: File,
    ) {
        vendorCaptured(dir, vendor, named = "lib/a[1].jar")
        changeBeta(dir)

        repeat(2) {
            val output = select(dir)

            assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
            assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        }
    }

    /**
     * `dev.vendor:vendor:1.0` from a file repository in [repository], on the test runtime classpath
     * only through an artifact transform whose output carries the time it ran in its entries'
     * timestamps, as Android's `android.jar` does, and in `stamp.txt` what [repository]'s file of
     * that name holds, which the transform does not declare. The transform prints where it wrote.
     */
    private fun transformedBuild(repository: File): String = "import java.util.zip.*\n" + minimalBuild + "\n" + """
        val stamped = Attribute.of("stamped", Boolean::class.javaObjectType)
        abstract class Stamp : TransformAction<TransformParameters.None> {
            @get:InputArtifact abstract val input: Provider<FileSystemLocation>
            override fun transform(outputs: TransformOutputs) {
                val jar = input.get().asFile
                val out = outputs.file("stamped-" + jar.name)
                ZipOutputStream(out.outputStream()).use { zip ->
                    ZipFile(jar).use { from ->
                        for (entry in from.entries()) {
                            zip.putNextEntry(ZipEntry(entry.name))
                            from.getInputStream(entry).use { it.copyTo(zip) }
                            zip.closeEntry()
                        }
                    }
                    zip.putNextEntry(ZipEntry("stamp.txt"))
                    zip.write(File("${repository.invariantSeparatorsPath}/stamp.txt").readBytes())
                    zip.closeEntry()
                }
                println("[stamp] transformed into " + out.absolutePath)
            }
        }
        // dev.vendor exists only in this file repository: asking Central for it first made the suite
        // fail whenever Central rate-limited the runner.
        repositories {
            exclusiveContent {
                forRepository { maven { url = uri("${repository.invariantSeparatorsPath}") } }
                filter { includeGroup("dev.vendor") }
            }
        }
        val vendor by configurations.creating { isCanBeConsumed = false }
        dependencies {
            attributesSchema { attribute(stamped) }
            artifactTypes.getByName("jar").attributes.attribute(stamped, false)
            registerTransform(Stamp::class) {
                from.attribute(stamped, false).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
                to.attribute(stamped, true).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
            }
            vendor("dev.vendor:vendor:1.0")
            testRuntimeOnly(files(vendor.incoming.artifactView { attributes.attribute(stamped, true) }.files))
        }
    """.trimIndent()

    /** `dev.vendor:vendor:1.0` in a Maven layout under [repository], holding [content]. */
    private fun published(repository: File, content: String) {
        val version = File(repository, "dev/vendor/vendor/1.0")
        jar(File(version, "vendor-1.0.jar"), null, "vendor.properties" to content)
        File(version, "vendor-1.0.pom").writeText(
            """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>dev.vendor</groupId><artifactId>vendor</artifactId><version>1.0</version>
            </project>
            """.trimIndent()
        )
        File(repository, "stamp.txt").writeText("one\n")
    }

    /**
     * Where the transform's output lies once the build is done, from the path it printed in
     * [output]; null when it did not run. Gradle 8 runs a transform in `<hash>-<uuid>` and then
     * moves the workspace to `<hash>`.
     */
    private fun transformedInto(output: String): File? = output.lines()
        .firstOrNull { it.startsWith("[stamp] transformed into ") }?.substringAfter("into ")
        ?.replace(Regex("""([/\\]transforms[/\\][0-9a-f]+)-[0-9a-f-]{36}([/\\])"""), "$1$2")?.let(::File)

    /** A selecting run in a new Gradle user home and daemon, as on a fresh CI runner. */
    private fun selectOnAFreshMachine(dir: File, home: File): String {
        File(dir, "build/test-results").deleteRecursively()
        FunctionalCoverage.configure(home)
        return GradleRunner.create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withGradleVersion(FunctionalGradle.version)
            .withTestKitDir(home)
            .withArguments("test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "--configuration-cache", "--stacktrace", "--no-watch-fs")
            .forwardOutput()
            .build().output
    }

    /**
     * Captures with `dev.vendor:vendor:1.0` transformed, changes Beta, and selects on a fresh
     * machine, where the same transform writes the same path again with other bytes, [stamp] in its
     * `stamp.txt`. Returns the selecting run's output.
     */
    private fun writtenAgain(dir: File, repository: File, stamp: String): String {
        published(repository, "flavor=a\n")
        build(dir, "build.gradle.kts" to transformedBuild(repository), oneClass, oneTest, secondClass, secondTest, classOrderByName)
        committed(dir)
        val capture = runner(dir, "test").build().output
        val captured = assertNotNull(transformedInto(capture), capture)
        val capturedBytes = captured.readBytes()
        changeBeta(dir)
        File(repository, "stamp.txt").writeText(stamp)

        // Beside the task's shared TestKit home, not under a @TempDir: on Windows the new daemon keeps
        // files open in it, and JUnit could not delete it.
        val home = File(FunctionalGradle.testKitDir().parentFile, ".gradle-test-kit-fresh-${UUID.randomUUID()}")
        val output = selectOnAFreshMachine(dir, home)

        val selected = assertNotNull(transformedInto(output), "the transform did not run again\n$output")
        assertEquals(
            captured.invariantSeparatorsPath.substringAfter("/caches/"),
            selected.invariantSeparatorsPath.substringAfter("/caches/"),
        )
        assertTrue("/transforms/" in selected.invariantSeparatorsPath, selected.path)
        assertFalse(capturedBytes.contentEquals(selected.readBytes()), "the transform wrote the same bytes again")
        return output
    }

    @Test
    fun `a transformed dependency Gradle writes again with other timestamps selects as before`(
        @TempDir dir: File,
        @TempDir repository: File,
    ) {
        val output = writtenAgain(dir, repository, stamp = "one\n")

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
        assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    @Test
    fun `a transformed dependency Gradle writes again with other content runs every test`(
        @TempDir dir: File,
        @TempDir repository: File,
    ) {
        val output = writtenAgain(dir, repository, stamp = "two\n")

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
        assertEquals("dependencies-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertTrue(output.lines().any { it.startsWith("[yoriwake] :test: ") && "stamped-vendor-1.0.jar" in it }, output)
    }

    /** 0.11.0 named such a jar by its path in Gradle's transform cache, hash included, and never read it. */
    @Test
    fun `a map that names a transformed dependency by its cache path runs every test once`(@TempDir dir: File, @TempDir repository: File) {
        published(repository, "flavor=a\n")
        build(dir, "build.gradle.kts" to transformedBuild(repository), oneClass, oneTest, secondClass, secondTest, classOrderByName)
        committed(dir)
        val capture = runner(dir, "test").build().output
        val hash = assertNotNull(transformedInto(capture), capture).invariantSeparatorsPath
            .substringAfter("/transforms/").substringBefore('/')
        val rows = table(dir).readLines()
        assertEquals(1, rows.count { "/transforms/*/" in it }, rows.joinToString("\n"))
        table(dir).writeText(
            rows.joinToString("") { row ->
                val key = row.substringBefore('\t')
                when {
                    "/transforms/*/" in key -> key.replace("/transforms/*/", "/transforms/$hash/") + "\tnamed\n"
                    // Its order row was made of those keys.
                    key == "dependency:#order" -> "$key\t${"0".repeat(64)}\n"
                    else -> "$row\n"
                }
            },
        )
        changeBeta(dir)

        val forced = select(dir)

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), forced)
        assertEquals("dependencies-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], forced)
        assertTrue(forced.lines().any { it.startsWith("[yoriwake] :test: ") && "stamped-vendor-1.0.jar" in it }, forced)

        val narrowed = select(dir)

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), narrowed)
        assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], narrowed)
    }

    @Test
    fun `a transformed dependency whose input changed runs every test`(@TempDir dir: File, @TempDir repository: File) {
        published(repository, "flavor=a\n")
        build(dir, "build.gradle.kts" to transformedBuild(repository), oneClass, oneTest, secondClass, secondTest, classOrderByName)
        committed(dir)
        runner(dir, "test").build()
        published(repository, "flavor=b\n")
        changeBeta(dir)

        val output = select(dir)

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
        assertEquals("dependencies-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertTrue(output.lines().any { it.startsWith("[yoriwake] :test: ") && "/transforms/" in it }, output)
    }

    /**
     * A root project whose test runtime classpath takes `:lib`'s jar only through an artifact
     * transform that copies it, requested by the classpath's own attributes, with every project
     * ignoring `ignored.txt` in its runtime classpath normalization. The jar holds `ignored.txt`
     * from the git-ignored `lib/gen/` and a file named for this test alone, so no earlier build
     * of the suite left a workspace under its transform's hash. The transform prints where it
     * wrote; the test task prints each transformed artifact of its classpath with whether Gradle
     * reports a project for it.
     */
    private fun projectTransformedBuild(dir: File, ignored: String) {
        val script = "import java.nio.file.Files\n" + minimalBuild + "\n" + """
            allprojects { normalization { runtimeClasspath { ignore("ignored.txt") } } }
            val copied = Attribute.of("copied", Boolean::class.javaObjectType)
            abstract class CopyJar : TransformAction<TransformParameters.None> {
                @get:Classpath @get:InputArtifact abstract val input: Provider<FileSystemLocation>
                override fun transform(outputs: TransformOutputs) {
                    val jar = input.get().asFile
                    val out = outputs.file("copied-" + jar.name)
                    Files.copy(jar.toPath(), out.toPath())
                    println("[stamp] transformed into " + out.absolutePath)
                }
            }
            dependencies {
                attributesSchema { attribute(copied) }
                artifactTypes.getByName("jar").attributes.attribute(copied, false)
                registerTransform(CopyJar::class) {
                    from.attribute(copied, false).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
                    to.attribute(copied, true).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
                }
                testRuntimeOnly(project(":lib"))
            }
            configurations.testRuntimeClasspath { attributes.attribute(copied, true) }
            tasks.test {
                val artifacts = configurations.testRuntimeClasspath.get().incoming.artifacts
                doFirst {
                    artifacts.artifacts.filter { "/transforms/" in it.file.invariantSeparatorsPath }.forEach {
                        val project = it.id.componentIdentifier is org.gradle.api.artifacts.component.ProjectComponentIdentifier
                        println("[artifact] project=" + project + " " + it.file.absolutePath)
                    }
                }
            }
        """.trimIndent()
        val ignoredTest = "src/test/java/dev/sample/AaIgnoredTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertNotNull;
            class AaIgnoredTest {
                @Test void reads() { assertNotNull(getClass().getResource("/ignored.txt")); }
            }
        """.trimIndent()
        build(
            dir, "build.gradle.kts" to script, oneClass, oneTest, secondClass, secondTest, ignoredTest, classOrderByName,
            "lib/build.gradle.kts" to """
                plugins { java }
                tasks.jar {
                    from("gen")
                    isPreserveFileTimestamps = false
                    isReproducibleFileOrder = true
                }
            """.trimIndent(),
            "lib/src/main/resources/kept-${UUID.randomUUID()}.txt" to "kept\n",
            "lib/gen/ignored.txt" to ignored,
        )
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(\"lib\")\n")
        ignoreBuildOutputs(dir)
        File(dir, ".gitignore").appendText(System.lineSeparator() + "lib/gen/")
        git(dir, "init")
        commit(dir, "base")
    }

    /**
     * `:lib`'s transformed copy on the test task's classpath in [output], with whether Gradle reports
     * a project for it; null when the task did not run. Taken from the task, not from where the
     * transform printed it wrote: resolving the classpath while configuring may run the transform on
     * the jar from before the build into a workspace of its own.
     */
    private fun libArtifact(output: String): Pair<Boolean, File>? = output.lines()
        .firstOrNull { it.startsWith("[artifact] ") && it.endsWith("copied-lib.jar") }
        ?.removePrefix("[artifact] project=")?.let { it.substringBefore(' ').toBoolean() to File(it.substringAfter(' ')) }

    /** The table row of `:lib`'s transformed copy. */
    private fun libRow(dir: File): String? = table(dir).readLines()
        .firstOrNull { "/transforms/" in it && it.substringBefore('\t').endsWith("copied-lib.jar") }?.substringAfter('\t')

    private fun ignoredIn(jar: File): String = java.util.jar.JarFile(jar).use { zip ->
        zip.getInputStream(zip.getJarEntry("ignored.txt")).use { String(it.readBytes()) }
    }

    @Test
    fun `a transformed jar of the build's own project Gradle writes again with other content runs every test`(@TempDir dir: File) {
        projectTransformedBuild(dir, "X")
        val capture = runner(dir, "test").build().output
        val (project, captured) = assertNotNull(libArtifact(capture), capture)
        assertTrue(project, "Gradle reports no project for the transformed jar\n$capture")
        val capturedRow = assertNotNull(libRow(dir), table(dir).readText())
        assertTrue(capturedRow != "named", "the transformed project jar is named by its path: $capturedRow")
        // The same transform's output for each module jar is read by its content too.
        val moduleRows = table(dir).readLines().filter { "/transforms/" in it && !it.substringBefore('\t').endsWith("copied-lib.jar") }
        assertTrue(moduleRows.isNotEmpty() && moduleRows.none { it.substringAfter('\t') == "named" }, moduleRows.joinToString("\n"))

        changeBeta(dir)
        File(dir, "lib/gen/ignored.txt").writeText("Y")
        val atChange = select(dir)

        // The route: Gradle keeps the workspace of the jar with X, as the build's rule tells it to.
        assertEquals(captured, libArtifact(atChange)?.second, atChange)
        assertEquals("X", ignoredIn(captured), atChange)
        assertEquals(setOf("dev.sample.AaIgnoredTest", "dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), atChange)
        assertEquals(capturedRow, libRow(dir), atChange)

        val home = File(FunctionalGradle.testKitDir().parentFile, ".gradle-test-kit-fresh-${UUID.randomUUID()}")
        val output = selectOnAFreshMachine(dir, home)

        val refilled = assertNotNull(libArtifact(output), output).second
        assertEquals(
            captured.invariantSeparatorsPath.substringAfter("/caches/"),
            refilled.invariantSeparatorsPath.substringAfter("/caches/"),
        )
        assertEquals("Y", ignoredIn(refilled), output)
        assertEquals(setOf("dev.sample.AaIgnoredTest", "dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
        assertEquals("dependencies-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertTrue(output.lines().any { it.startsWith("[yoriwake] :test: ") && "/transforms/" in it && "copied-lib.jar" in it }, output)
        val refilledRow = assertNotNull(libRow(dir), table(dir).readText())
        assertTrue(refilledRow != "named" && refilledRow != capturedRow, "the row did not move with the content: $refilledRow")
    }

    @Test
    fun `a transformed jar of the build's own project selects as before when nothing changed`(@TempDir dir: File) {
        projectTransformedBuild(dir, "X")
        val capture = runner(dir, "test").build().output
        val row = assertNotNull(libRow(dir), capture)
        assertTrue(row != "named", "the transformed project jar is named by its path: $row")
        changeBeta(dir)

        val first = select(dir)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), first)
        val second = select(dir)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), second)
    }

    /** Before Beta by name; reads the resource only the jar under the Gradle user home holds. */
    private val homeJarTest = "src/test/java/dev/sample/AbHomeJarTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertNotNull;
        class AbHomeJarTest {
            @Test void reads() { assertNotNull(getClass().getResource("/home-jar.properties")); }
        }
    """.trimIndent()

    /**
     * A jar at [relative] under the TestKit Gradle user home, on the test runtime classpath, captured;
     * [test] then gets the jar and deletes [cleanup] (relative to that home) afterwards. Gradle writes
     * these layouts only on events a test cannot stage cheaply, so the jar is put there directly.
     */
    private fun withHomeJar(dir: File, relative: String, cleanup: String, test: (File) -> Unit) {
        val home = FunctionalGradle.testKitDir()
        val homeJar = File(home, relative)
        try {
            jar(homeJar, null, "home-jar.properties" to "flavor=a\n")
            val onClasspath = "dependencies { testRuntimeOnly(files(\"${homeJar.invariantSeparatorsPath}\")) }"
            captured(dir, fromProjectProperty + "\n" + onClasspath, homeJarTest)
            test(homeJar)
        } finally {
            File(home, cleanup).deleteRecursively()
        }
    }

    private fun assertHomeJarRanEverything(dir: File, output: String, name: String) {
        assertTrue("dev.sample.AbHomeJarTest" in ranTests(dir), output)
        assertEquals("dependencies-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertTrue(output.lines().any { it.startsWith("[yoriwake] :test: ") && name in it }, output)
    }

    @Test
    fun `a generated Gradle jar replaced in place runs every test`(@TempDir dir: File) {
        val version = "yoriwake-test-${System.nanoTime()}"
        withHomeJar(dir, "caches/$version/generated-gradle-jars/gradle-api-$version.jar", "caches/$version") { homeJar ->
            jar(homeJar, null, "home-jar.properties" to "flavor=b\n")
            changeBeta(dir)

            assertHomeJarRanEverything(dir, select(dir), "gradle-api-$version.jar")
        }
    }

    @Test
    fun `a wrapper distribution's jar replaced in place runs every test`(@TempDir dir: File) {
        val name = "yoriwake-test-${System.nanoTime()}"
        withHomeJar(dir, "wrapper/dists/$name-bin/abc123/$name/lib/gradle-core-$name.jar", "wrapper/dists/$name-bin") { homeJar ->
            jar(homeJar, null, "home-jar.properties" to "flavor=b\n")
            changeBeta(dir)

            assertHomeJarRanEverything(dir, select(dir), "gradle-core-$name.jar")
        }
    }

    @Test
    fun `a jar the build keeps under its project cache directory replaced in place runs every test`(@TempDir dir: File) {
        val tool = File(dir, ".gradle/tools/tool.jar")
        jar(tool, null, "home-jar.properties" to "flavor=a\n")
        val onClasspath = "dependencies { testRuntimeOnly(files(\".gradle/tools/tool.jar\")) }"
        captured(dir, fromProjectProperty + "\n" + onClasspath, homeJarTest)
        jar(tool, null, "home-jar.properties" to "flavor=b\n")
        changeBeta(dir)

        assertHomeJarRanEverything(dir, select(dir), "tool.jar")
    }

    @Test
    fun `a test task on the Gradle API selects as before when nothing changed`(@TempDir dir: File) {
        captured(dir, fromProjectProperty + "\ndependencies { testImplementation(gradleApi()) }")
        changeBeta(dir)

        repeat(2) {
            val output = select(dir)

            assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
            assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        }
    }
}
