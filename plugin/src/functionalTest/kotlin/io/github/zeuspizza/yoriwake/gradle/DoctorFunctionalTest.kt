package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `yoriwakeDoctor`: what a build needs before its first test, and after its first recording run. */
class DoctorFunctionalTest : FunctionalTestSupport() {

    private val parallelProperties = "src/test/resources/junit-platform.properties" to
        "junit.jupiter.execution.parallel.enabled=true\n"

    private fun committed(dir: File, vararg sources: Pair<String, String>) {
        build(dir, *sources)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
    }

    private fun doctorJson(dir: File) = File(dir, ".gradle/yoriwake").listFiles().orEmpty()
        .filter(File::isDirectory).map { File(it, "doctor.json") }.single(File::isFile).readText()

    @Test
    fun `a parallel suite is named before any test runs, its opt-in only among the opt-ins`(@TempDir dir: File) {
        committed(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, parallelProperties)

        val result = runner(dir, "yoriwakeDoctor").build()

        assertNull(result.task(":test"), "the doctor ran a test task")
        val output = result.output
        assertContains(output, "in-JVM parallel execution is enabled via")
        assertContains(output, "junit-platform.properties")
        val optIns = output.indexOf("Opt-ins that run fewer tests")
        assertTrue(optIns > 0, output)
        assertTrue(output.indexOf("recordSequentially") > optIns, "recordSequentially appears before the opt-ins block")
        assertTrue(
            output.indexOf("recordSequentially narrows") < output.indexOf("if you accept that: yoriwake { recordSequentially"),
        )
        // Nothing but doctor.json beside the map and the build's own at the root: no map was started.
        val root = File(dir, ".gradle/yoriwake")
        val written = root.walkTopDown().filter(File::isFile).map { it.relativeTo(root).invariantSeparatorsPath.substringAfter('/', "") }.toList()
        assertEquals(listOf("", "doctor.json"), written.sorted())
        val json = doctorJson(dir)
        assertContains(json, """"token": "in-jvm-parallelism", "severity": "blocks"""")
        assertContains(json, """"severity": "narrows"""")
    }

    @Test
    fun `after a recording run the doctor adds the map's findings and leaves the map as it was`(@TempDir dir: File) {
        committed(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest)
        runner(dir, "test").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        fun mapFiles() = mapDir.walkTopDown().filter(File::isFile).filter { it.name != "doctor.json" }
            .associate { it.relativeTo(mapDir).path to it.readBytes().toList() }
        val before = mapFiles()

        val result = runner(dir, "yoriwakeDoctor").build()

        assertNull(result.task(":test"))
        assertEquals(before, mapFiles(), "the doctor changed the map")
        assertContains(result.output, "a change to one class reaches a median")
        assertContains(result.output, "What widens selection")
        assertContains(File(mapDir, "doctor.json").readText(), """"token": "one-class-width"""")
    }

    /** Every `doctor.json` of the build, by its path. */
    private fun reports(dir: File): Map<String, String> = File(dir, ".gradle/yoriwake").walkTopDown()
        .filter { it.name == "doctor.json" }.associate { it.relativeTo(dir).invariantSeparatorsPath to it.readText() }

    @Test
    fun `the build section prints once, and a configuration-cache hit gives the same findings`(@TempDir dir: File) {
        build(
            dir,
            "settings.gradle.kts" to "include(\"a\", \"b\", \"empty\")",
            "a/build.gradle.kts" to minimalBuild + "\nval test = tasks.test.get()\ntasks.register<Test>(\"slowTest\") {\n" +
                "  useJUnitPlatform(); testClassesDirs = test.testClassesDirs; classpath = test.classpath\n}",
            "b/build.gradle.kts" to minimalBuild,
            "empty/build.gradle.kts" to minimalBuild,
            "a/" + oneClass.first to oneClass.second, "a/" + oneTest.first to oneTest.second,
            "b/" + oneClass.first to oneClass.second, "b/" + oneTest.first to oneTest.second,
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")

        val first = runner(dir, "yoriwakeDoctor").build().output
        // Tasks run in any order, so what each found is compared in its file, not in the output.
        val written = reports(dir)
        val second = runner(dir, "yoriwakeDoctor").build().output

        assertEquals(1, Regex("""\[yoriwake] Build$""", RegexOption.MULTILINE).findAll(first).count(), first)
        assertContains(second, "Reusing configuration cache")
        // Said for one of the three tasks alone, whichever ran first.
        for (output in listOf(first, second)) {
            assertEquals(1, Regex("ok +framework: junit-platform").findAll(output).count(), output)
            assertContains(output, "more checks, the same as for another task")
            assertContains(output, "it records and selects for it, whenever it runs (`./gradlew :a:slowTest`")
            assertContains(output, "ok      no test classes, so there is nothing to record or select")
        }
        fun sections(output: String): Map<String, List<String>> {
            val out = sortedMapOf<String, MutableList<String>>()
            var current: MutableList<String>? = null
            // The wizard's line comes where the first gap was found, before or after the replay's section.
            output.lines().filter { it.startsWith("[yoriwake]") && "To add the settings" !in it }.forEach { line ->
                if (!line.startsWith("[yoriwake]  ")) current = out.getOrPut(line) { mutableListOf() } else current?.add(line)
            }
            return out
        }
        assertEquals(
            setOf(
                "[yoriwake] Build", "[yoriwake] :a:slowTest", "[yoriwake] :a:test", "[yoriwake] :b:test", "[yoriwake] :empty:test",
                "[yoriwake] From a replay of this build's history",
            ),
            sections(first).keys,
        )
        assertEquals(sections(first).keys, sections(second).keys)
        // One per task, and the build's own.
        assertEquals(5, reports(dir).size)
        assertEquals(written, reports(dir))
    }

    @Test
    fun `an untracked file a selecting run would see as changed is named as forcing, an edited source as a tracked edit`(@TempDir dir: File) {
        committed(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)
        File(dir, "fixture-data.txt").writeText("read by no one\n")
        File(dir, oneClass.first).appendText("\n// edited\n")

        val output = runner(dir, "yoriwakeDoctor").build().output

        assertContains(output, "fixture-data.txt")
        val json = doctorJson(dir)
        assertContains(json, """"token": "forcing-path"""")
        assertContains(json, "1 tracked path differs from the base")
    }

    @Test
    fun `an untracked file of a module the task does not run with is not said to force it, and does not`(@TempDir dir: File) {
        committed(
            dir, "settings.gradle.kts" to "rootProject.name = \"two\"\ninclude(\"other\", \"compiled\")\n",
            "build.gradle.kts" to minimalBuild + "\ndependencies { compileOnly(project(\":compiled\")) }\n", oneClass, oneTest,
            "other/build.gradle.kts" to "plugins { java }\n", "compiled/build.gradle.kts" to "plugins { java }\n",
        )
        runner(dir, "test").build()
        File(dir, "other/readings.txt").writeText("read by no one\n")

        val doctor = runner(dir, "yoriwakeDoctorTest").build().output
        assertContains(doctor, "other/readings.txt is untracked or ignored and in a module :test does not run with: no change for it, unless")
        assertFalse("other/readings.txt is untracked or ignored and counts" in doctor, doctor)
        File(dir, "build/test-results").deleteRecursively()
        val selecting = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        assertEquals(emptySet(), ranTests(dir), selecting)

        // Off the runtime classpath only, which a selecting run counts as one it runs with.
        File(dir, "other/readings.txt").delete()
        File(dir, "compiled/readings.txt").writeText("read by no one\n")
        assertContains(runner(dir, "yoriwakeDoctorTest").build().output, "compiled/readings.txt is untracked or ignored and counts by content")
        File(dir, "build/test-results").deleteRecursively()
        val forced = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        assertEquals(setOf("dev.sample.AlphaTest"), ranTests(dir), forced)
    }

    @Test
    fun `a GitHub workflow that runs Gradle and caches no map is named, with the cache step recommended`(@TempDir dir: File) {
        committed(
            dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest,
            ".github/workflows/ci.yml" to "on: push\njobs:\n  test:\n    steps:\n      - run: ./gradlew test\n",
        )

        val output = runner(dir, "yoriwakeDoctor").build().output

        assertContains(output, ".github/workflows/ci.yml runs the build and no step caches .gradle/yoriwake")
        assertContains(output, "zeuspizza/yoriwake-action")
    }

    @Test
    fun `what the build ignores is not said to force a run, and strict set for the build is not offered again`(@TempDir dir: File) {
        committed(
            dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest,
            ".github/workflows/ci.yml" to "on: push\njobs:\n  test:\n    steps:\n      - run: ./gradlew test -Pyoriwake.complement=saved\n",
        )
        File(dir, "fixture-data.txt").writeText("read by no one\n")
        val before = runner(dir, "yoriwakeDoctor").build().output
        assertContains(before, "fixture-data.txt")
        assertContains(before, "complementStampStrict closes a gap")

        File(dir, "build.gradle.kts").appendText("\nyoriwake { pathIgnore.add(\"fixture-data.txt\") }\n")
        File(dir, "gradle.properties").appendText("\nyoriwake.strict=true\n")
        val after = runner(dir, "yoriwakeDoctor").build().output

        assertFalse("fixture-data.txt" in after, after)
        assertFalse("complementStampStrict closes a gap" in after, after)
        assertContains(after, "yoriwake configures :test")
    }

    private val nodeIdTest = "src/test/java/dev/sample/NodeTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class NodeTest {
            static final String nodeId = "n-1";
            @Test void named() { assertEquals("n-1", nodeId); }
        }
    """.trimIndent()

    private val gaps = arrayOf(
        "web-ui/package.json" to "{}\n", "web-ui/index.js" to "console.log(1)\n",
        "samples/demo/settings.gradle.kts" to "rootProject.name = \"demo\"\n",
        ".github/workflows/ci.yml" to "on: [push, pull_request]\njobs:\n  test:\n    steps:\n      - uses: actions/cache@v4\n" +
            "        with:\n          path: .gradle/yoriwake\n      - run: ./gradlew test\n",
    )

    @Test
    fun `the settings that close a gap the build shows are offered with their evidence, and only until set`(@TempDir dir: File) {
        committed(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, nodeIdTest, *gaps)

        val output = runner(dir, "yoriwakeDoctor", "--configuration-cache").build().output

        assertFalse("Whether a default of pathIgnore" in output, output)
        assertContains(output, "Settings that close a known gap (build)")
        assertContains(output, "trustedMaps closes a gap")
        assertContains(output, ".github/workflows/ci.yml restores the map on pull requests with no trusted list")
        val block = output.indexOf("  Settings that close a known gap")
        assertTrue(block > output.indexOf("Recommended settings") && block < output.indexOf("Opt-ins that run fewer tests"), output)
        assertContains(output, "web-ui/ is a Node project the defaults leave out")
        assertContains(output, "yoriwake { pathIgnoreNodeStrict = true }")
        assertContains(output, "samples/demo/ is a build this one neither includes nor builds")
        assertContains(output, "yoriwake { pathIgnoreDefaults = false }")
        assertContains(output, "To add the settings that close a gap one at a time:")
        assertContains(doctorJson(dir), "\"gap\": \"node-script-reads\"")
        val root = File(dir, ".gradle/yoriwake/doctor.json").readText()
        assertContains(root, "\"version\": 3")
        assertContains(root, "\"gap\": \"nested-build-run\"")
        assertContains(root, "\"gap\": \"restored-map-unvetted\"")
        // A configuration-cache hit reports the same.
        val again = runner(dir, "yoriwakeDoctor", "--configuration-cache").build().output
        assertContains(again, "Reusing configuration cache")
        assertContains(again, "yoriwake { pathIgnoreNodeStrict = true }")
        assertContains(again, "yoriwake { pathIgnoreDefaults = false }")

        File(dir, "build.gradle.kts").appendText("\nyoriwake { pathIgnoreNodeStrict = true }\n")
        val set = runner(dir, "yoriwakeDoctor").build().output
        assertFalse("pathIgnoreNodeStrict closes a gap" in set, set)
        assertContains(set, "pathIgnoreDefaults closes a gap")
    }

    @Test
    fun `ideStateStrict is offered once a map shows a test reading a committed IDE file`(@TempDir dir: File) {
        committed(
            dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, ".idea/codeStyles/Project.xml" to "<style/>\n",
            "src/test/java/dev/sample/StyleTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Path;
                import org.junit.jupiter.api.Test;
                class StyleTest { @Test void reads() throws Exception { Files.readString(Path.of(".idea/codeStyles/Project.xml")); } }
            """.trimIndent(),
        )

        val unrecorded = runner(dir, "yoriwakeDoctor").build().output
        assertContains(unrecorded, "Whether a test reads a committed IDE file (.idea/codeStyles/Project.xml)")
        assertFalse("ideStateStrict closes a gap" in unrecorded, unrecorded)

        runner(dir, "test").build()
        val recorded = runner(dir, "yoriwakeDoctor").build().output
        assertContains(recorded, "ideStateStrict closes a gap")
        assertContains(recorded, "yoriwake { ideStateStrict = true }")
    }

    @Test
    fun `the settings that widen the environment compared are each offered on what the build shows, and not once it is gone`(@TempDir dir: File) {
        val reads = "src/test/java/dev/sample/ModeTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            class ModeTest { @Test void reads() { System.getenv("DB_MODE"); } }
        """.trimIndent()
        committed(
            dir, "build.gradle.kts" to minimalBuild + """

                if (providers.gradleProperty("shown").isPresent) tasks.test {
                    jvmArgs("--add-opens", "java.base/java.lang=ALL-UNNAMED")
                    doFirst { this as Test; systemProperty("late", "1") }
                } else tasks.test { environment("TZ", "UTC") }
                yoriwake { if (!providers.gradleProperty("shown").isPresent) environmentInclude.add("DB_MODE") }
            """.trimIndent(), oneClass, oneTest, reads,
        )
        runner(dir, "test", "-Pshown").build()
        val settings = listOf("jvmArgumentsStrict", "zoneAndLocaleStrict", "environmentReadsStrict", "doFirstEnvironmentStrict")
        val untold = System.getenv() - setOf("TZ", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")

        val shown = runner(dir, "yoriwakeDoctor", "-Pshown").withEnvironment(untold).build().output
        settings.forEach { assertContains(shown, "$it closes a gap") }
        assertContains(shown, "--add-opens")
        val gone = runner(dir, "yoriwakeDoctor").withEnvironment(untold).build().output
        settings.forEach { assertFalse("$it closes a gap" in gone, gone) }
    }

    @Test
    fun `lineEndingsStrict is offered for the resources on the task's classpath git checks out with other line endings`(@TempDir dir: File) {
        build(
            dir,
            "settings.gradle.kts" to "include(\"app\", \"lib\", \"other\")",
            "app/build.gradle.kts" to "$minimalBuild\ndependencies { implementation(project(\":lib\")) }\n",
            "lib/build.gradle.kts" to "plugins { java }\n",
            "other/build.gradle.kts" to "plugins { java }\n",
            "app/" + oneClass.first to oneClass.second, "app/" + oneTest.first to oneTest.second,
            "app/src/test/resources/expected.txt" to "one\ntwo\n",
            "app/src/test/resources/pinned.txt" to "one\n",
            "lib/src/main/resources/shipped.txt" to "one\n",
            "other/src/main/resources/elsewhere.txt" to "one\n",
            ".gitattributes" to "pinned.txt text eol=lf\n",
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "config", "core.autocrlf", "false")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
        fun doctor() = runner(dir, ":app:yoriwakeDoctor").build().output

        val asCommitted = doctor()
        assertFalse("lineEndingsStrict closes a gap" in asCommitted, asCommitted)

        git(dir, "config", "core.autocrlf", "true")
        dir.walkTopDown().filter { it.extension == "txt" && "resources" in it.path && "build" !in it.relativeTo(dir).path.split(File.separator) }
            .toList().forEach(File::delete)
        git(dir, "checkout", "--", ".")
        val converted = doctor()
        assertContains(converted, "lineEndingsStrict closes a gap")
        assertContains(converted, "app/src/test/resources/expected.txt, lib/src/main/resources/shipped.txt")
        assertContains(converted, "yoriwake { lineEndingsStrict = true }")
        assertFalse("elsewhere.txt" in converted || "pinned.txt" in converted, converted)
    }

    /** Its test JVM is told a time zone: taken from the machine, it is a gap of its own. */
    private val zonedBuild = minimalBuild + "\ntasks.test { environment(\"TZ\", \"UTC\") }\n"

    /** Writes the checked-out commit into `git.properties` among the resources, as a plugin for it does. */
    private val stamping = """

        abstract class Stamp : DefaultTask() {
            @get:Internal abstract val root: DirectoryProperty
            @get:OutputDirectory abstract val into: DirectoryProperty
            @TaskAction fun write() {
                val git = ProcessBuilder("git", "rev-parse", "HEAD").directory(root.get().asFile).start()
                into.file("git.properties").get().asFile.writeText("git.commit.id=" + git.inputStream.bufferedReader().readText().trim() + "\n")
            }
        }
        val stamp = tasks.register<Stamp>("stamp") {
            root.set(layout.projectDirectory)
            into.set(layout.buildDirectory.dir("stamp"))
            outputs.upToDateWhen { false }
        }
        sourceSets.main { resources.srcDir(stamp) }
    """.trimIndent()

    @Test
    fun `a file and a system property that hold the commit are each offered with their line, the file after a new commit too`(@TempDir dir: File) {
        val given = "\nproviders.gradleProperty(\"given\").orNull?.let { id -> tasks.test { systemProperty(\"git.commit.id\", id) } }\n"
        committed(dir, "build.gradle.kts" to minimalBuild + stamping + given, oneClass, oneTest)
        val fileLine = "yoriwake { stampedFiles.add(\"build/resources/main/git.properties\") }"

        val file = runner(dir, "yoriwakeDoctor").build().output
        assertContains(file, fileLine)
        assertFalse("systemPropertyIgnore narrows" in file, file)

        File(dir, "README.md").writeText("x\n")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "next")
        val next = runner(dir, "yoriwakeDoctor").build().output
        assertContains(next, fileLine)

        val id = head(dir)
        val both = runner(dir, "yoriwakeDoctor", "-Pgiven=$id").build().output
        assertContains(both, fileLine)
        // Set by hand and alone, it stands for no plugin's prefix.
        assertContains(both, "yoriwake { systemPropertyIgnore.add(\"git.commit.id\") }")
        assertFalse(id in doctorJson(dir).substringAfter("\"optIns\":"), "the report holds the commit id")

        val script = File(dir, "build.gradle.kts")
        val asWritten = script.readText()
        script.appendText("\nnormalization { runtimeClasspath { ignore(\"git.properties\") } }\n")
        val normalized = runner(dir, "yoriwakeDoctor").build().output
        assertFalse("stampedFiles narrows" in normalized, normalized)

        script.writeText(asWritten + "\n$fileLine\nyoriwake { systemPropertyIgnore.add(\"git.commit.id\") }\n")
        val added = runner(dir, "yoriwakeDoctor", "-Pgiven=$id").build().output
        assertFalse("systemPropertyIgnore narrows" in added || "stampedFiles narrows" in added, added)
    }

    @Test
    fun `a build that shows no gap gets no block`(@TempDir dir: File) {
        committed(dir, "build.gradle.kts" to zonedBuild, oneClass, oneTest, "web-ui/package.json" to "{}\n", "README.md" to "x\n")

        val output = runner(dir, "yoriwakeDoctor").build().output

        assertFalse("Settings that close a known gap" in output, output)
        assertFalse("doctor --interactive" in output, output)
    }

    @Test
    fun `a copy before the tests that gets a sibling's files late is offered otherModulesStrict, by task`(@TempDir dir: File) {
        val action = "from(\"../LICENSE\")\ndoFirst { (this as Copy).from(\"../beta/src/main/java\") }"
        val listener = "from(\"..\")\ninclude(\"LICENSE\")\ngradle.taskGraph.whenReady { include(\"beta/src/**\") }"
        val named = ":app:copied: Execute doFirst {} action, from class Build_gradle"
        // On the test class path the copy runs before the doctor does.
        for ((index, shape) in listOf(
            Triple(action, "", named), Triple(action, "classpath += files(copied)", named),
            Triple(listener, "", ":app:copied may read :beta"), Triple("from(\"../LICENSE\")", "", null),
        ).withIndex()) {
            val (copy, test, told) = shape
            val sample = File(dir, "$index").apply { mkdirs() }
            build(
                sample, "settings.gradle.kts" to "include(\"app\", \"beta\")\n", "LICENSE" to "free\n",
                "beta/build.gradle.kts" to "plugins { java }\n",
                "beta/src/main/java/dev/beta/Kit.java" to "package dev.beta;\nclass Kit { }\n",
                "app/build.gradle.kts" to zonedBuild + "\nval copied = tasks.register<Copy>(\"copied\") {\n" +
                    "into(layout.buildDirectory.dir(\"copied\"))\n$copy\n}\ntasks.test { dependsOn(copied); $test }\n",
                "app/" + oneClass.first to oneClass.second, "app/" + oneTest.first to oneTest.second,
            )
            committed(sample)
            for (cache in listOf("--configuration-cache", "--no-configuration-cache")) {
                val run = runner(sample, ":app:yoriwakeDoctor")
                val output = run.withArguments(run.arguments.map { if (it == "--configuration-cache") cache else it }).build().output

                assertEquals(told != null, "otherModulesStrict = true" in output, "$cache\n$copy\n$output")
                told?.let { assertContains(output, it) }
                assertEquals(copy == listener, ":app:copied may read" in output, "$cache\n$copy\n$output")
                assertEquals(test.isNotEmpty(), "> Task :app:copied" in output, output)
                File(sample, "app/build").deleteRecursively()
            }
        }
    }

    @Test
    fun `a listener on a copy two modules share is told for both, and beside the tests themselves`(@TempDir dir: File) {
        val sharing = zonedBuild + "\ntasks.test { dependsOn(\":copied\") }\n"
        build(
            dir, "settings.gradle.kts" to "include(\"a\", \"b\", \"beta\")\n", "LICENSE" to "free\n",
            "build.gradle.kts" to "plugins { base }\ntasks.register<Copy>(\"copied\") {\n    from(\".\")\n    include(\"LICENSE\")\n" +
                "    into(layout.buildDirectory.dir(\"copied\"))\n    gradle.taskGraph.whenReady { include(\"beta/src/**\") }\n}\n",
            "a/build.gradle.kts" to sharing, "b/build.gradle.kts" to sharing, "beta/build.gradle.kts" to "plugins { java }\n",
            "beta/src/main/java/dev/beta/Kit.java" to "package dev.beta;\nclass Kit { }\n",
            "a/" + oneClass.first to oneClass.second, "a/" + oneTest.first to oneTest.second,
            "b/" + oneClass.first to oneClass.second, "b/" + oneTest.first to oneTest.second,
        )
        committed(dir)

        // Asked for first, the tests have the copy configured before any doctor task is.
        for ((cache, arguments) in listOf(
            "--configuration-cache" to arrayOf("yoriwakeDoctor"),
            "--configuration-cache" to arrayOf("test", "yoriwakeDoctor"),
            "--no-configuration-cache" to arrayOf("test", "yoriwakeDoctor", "--parallel"),
        )) {
            val run = runner(dir, *arguments)
            run.withArguments(run.arguments.map { if (it == "--configuration-cache") cache else it }).build()

            val root = File(dir, ".gradle/yoriwake/doctor.json").readText()
            // Patterns below the root may name a file of any module there.
            assertContains(root, "\":copied may read :b, :beta\"")
            assertContains(root, "\":copied may read :a, :beta\"")
        }
    }

    /** Both the wait of a doctor that looks a task up as it runs and the test would else last for ever. */
    private val bounded = "\nallprojects { tasks.configureEach { timeout.set(java.time.Duration.ofMinutes(2)) } }\n"

    @Test
    @org.junit.jupiter.api.Timeout(10, unit = java.util.concurrent.TimeUnit.MINUTES, threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD)
    fun `the doctor does not wait for a task of another project or build the tests depend on`(@TempDir dir: File) {
        build(
            dir, "settings.gradle.kts" to "includeBuild(\"kit\")\ninclude(\"app\", \"beta\")\n",
            "kit/settings.gradle.kts" to "include(\"lib\")\n",
            "kit/lib/build.gradle.kts" to "tasks.register<Exec>(\"serve\") { commandLine(\"true\") }\n",
            "build.gradle.kts" to "plugins { base }$bounded",
            "beta/build.gradle.kts" to "plugins { java }\ntasks.register<Exec>(\"serve\") { commandLine(\"true\") }\n",
            "app/build.gradle.kts" to zonedBuild +
                "\ntasks.test { dependsOn(\":beta:serve\", gradle.includedBuild(\"kit\").task(\":lib:serve\")) }\n",
            "app/" + oneClass.first to oneClass.second, "app/" + oneTest.first to oneTest.second,
        )
        committed(dir)

        for (cache in listOf("--no-configuration-cache", "--configuration-cache")) {
            val run = runner(dir, ":app:yoriwakeDoctor")
            val output = run.withArguments(run.arguments.map { if (it == "--configuration-cache") cache else it }).build().output

            assertContains(output, ":app:test depends on :beta:serve, which starts a process of its own", message = cache)
        }
    }

    @Test
    fun `the root doctor json lists every project's gap, whichever ran first`(@TempDir dir: File) {
        build(
            dir,
            "settings.gradle.kts" to "include(\"a\", \"b\")",
            "a/build.gradle.kts" to zonedBuild,
            "b/build.gradle.kts" to zonedBuild,
            "a/" + oneClass.first to oneClass.second, "a/" + nodeIdTest.first to nodeIdTest.second,
            "b/" + oneClass.first to oneClass.second, "b/" + oneTest.first to oneTest.second,
            "web-ui/package.json" to "{}\n", "web-ui/index.js" to "x\n",
            "samples/demo/settings.gradle.kts" to "\n",
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")

        val output = runner(dir, "yoriwakeDoctor").build().output

        assertEquals(1, Regex("doctor --interactive").findAll(output).count(), output)
        val root = File(dir, ".gradle/yoriwake/doctor.json").readText()
        assertContains(root, "\"gap\": \"node-script-reads\"")
        assertContains(root, "shown by :a:test, :b:test")
        // The Node project, the nested build, and the other module whose one-letter name a class holds.
        assertEquals(3, Regex("\"token\": \"closes-gap\"").findAll(root).count(), root)
        assertContains(root, "\"gap\": \"other-module-reads\"")
    }

    @Test
    fun `the root doctor json keeps a nested build's gap that ran before this build's doctor`(@TempDir dir: File) {
        // The nested build sees no plugin under test but through the init script, so both take it from there.
        val adopted = minimalBuild.lines().filterNot { "io.github.zeuspizza.yoriwake" in it }.joinToString("\n")
        build(
            dir,
            "settings.gradle.kts" to "include(\"a\", \"b\")",
            "build.gradle.kts" to """
                tasks.register<GradleBuild>("nested") {
                    dir = rootDir
                    tasks = listOf(":a:yoriwakeDoctor")
                    startParameter.initScripts = listOf(file("yoriwake-under-test.init.gradle.kts"))
                }
            """.trimIndent(),
            "a/build.gradle.kts" to adopted,
            "b/build.gradle.kts" to adopted + "\ntasks.matching { it.name.startsWith(\"yoriwakeDoctor\") }.configureEach { mustRunAfter(\":nested\") }\n",
            "a/" + oneClass.first to oneClass.second, "a/" + nodeIdTest.first to nodeIdTest.second,
            "b/" + oneClass.first to oneClass.second, "b/" + oneTest.first to oneTest.second,
            "web-ui/package.json" to "{}\n", "web-ui/index.js" to "x\n",
            "samples/demo/settings.gradle.kts" to "\n",
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
        val init = initScriptUnderTest(dir)

        runner(dir, "nested", ":b:yoriwakeDoctor", "-I", init.absolutePath).build()

        val root = File(dir, ".gradle/yoriwake/doctor.json").readText()
        assertContains(root, "\"gap\": \"node-script-reads\"")
        assertContains(root, "\"shownBy\": [\":a:test\"]")
    }

    private fun head(dir: File) =
        ProcessBuilder("git", "rev-parse", "HEAD").directory(dir).start().inputStream.bufferedReader().readText().trim()

    private val pluginVersion = requireNotNull(System.getProperty("yoriwake.pluginVersion")) {
        "yoriwake.pluginVersion is not set; run through the functionalTest task"
    }

    @Test
    fun `a replay's measured settings print once in a two-project build, among the opt-ins, and its trade-off as a question`(@TempDir dir: File) {
        build(
            dir,
            "settings.gradle.kts" to "include(\"a\", \"b\")",
            "a/build.gradle.kts" to minimalBuild, "b/build.gradle.kts" to minimalBuild,
            "a/" + oneClass.first to oneClass.second, "a/" + oneTest.first to oneTest.second,
            "b/" + oneClass.first to oneClass.second, "b/" + oneTest.first to oneTest.second,
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
        fun row(name: String, missed: Int, run: Int) =
            """{"name":"$name","missed":$missed,"inducedAtRisk":3,"testsRunMedian":$run,"shareMedian":${run / 200.0},""" +
                """"recordingCost":"no recording of its own"}"""
        val a = row("A", 0, 40).dropLast(1) + ""","settings":["narrowDependencies","narrowLineOnlyChanges"]}"""
        File(dir, "build/yoriwake-replay").mkdirs()
        File(dir, "build/yoriwake-replay/replay.json").writeText(
            """{"version":1,"key":{"chainLast":"${head(dir)}","commits":10,"pluginVersion":"$pluginVersion"},""" +
                """"settings":{"rows":[${row("default", 0, 120)},${row("optimistic", 1, 80)}],"combined":[$a],"notJudged":[]}}""",
        )

        val output = runner(dir, "yoriwakeDoctor").build().output

        assertEquals(1, Regex("""\[yoriwake] From a replay of this build's history$""", RegexOption.MULTILINE).findAll(output).count(), output)
        assertContains(output, "measured on 10 commits up to")
        assertContains(output, "missed 0 of 3 failures")
        val section = output.substringAfter("From a replay of this build's history")
        assertTrue(section.indexOf("narrowDependencies narrows") < section.indexOf("if you accept that: yoriwake { narrowDependencies = true }"))
        assertContains(section, "would you accept 1 missed of 3 failures for 33.3% fewer tests?")
        assertContains(section, "doctor --interactive")
        val root = File(dir, ".gradle/yoriwake/doctor.json").readText()
        assertContains(root, """"state": "recommended"""")
        assertContains(root, "-Pyoriwake.mode=optimistic")
        // A replay asked for and refused is not answered by the table an earlier one left.
        val refused = runner(dir, "yoriwakeDoctor", "--replay", "--commits", "201").build().output
        assertContains(refused, "the replay asked for did not finish")
        assertFalse("missed 0 of 3 failures" in refused, refused)
    }

    @Test
    fun `without a replay the doctor says what one would decide, and a commit count over 200 is refused after the quick checks`(@TempDir dir: File) {
        committed(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)

        val plain = runner(dir, "yoriwakeDoctor").build()
        val refused = runner(dir, "yoriwakeDoctor", "--replay", "--commits", "201").build()

        assertNull(plain.task(":test"))
        assertContains(plain.output, "no replay of this build's history was found")
        assertContains(plain.output, "11 full runs plus re-runs")
        assertContains(plain.output, "./gradlew yoriwakeDoctor --replay")
        assertNull(refused.task(":test"))
        assertContains(refused.output, "--commits takes 1 to 200, not 201; the replay did not start")
        assertContains(refused.output, "[yoriwake] :test")
        assertTrue(!File(dir, "build/yoriwake-replay").exists(), "a refused replay wrote its output")
    }

    @Test
    fun `recent commits name a tree outside the build and an action no rule trusts, alike from the configuration cache`(@TempDir dir: File) {
        committed(
            dir, "build.gradle.kts" to minimalBuild + "\ntasks.test { doFirst { println(\"x\") } }\n", oneClass, oneTest,
            "system-tests/pyproject.toml" to "", "system-tests/test_api.py" to "",
        )
        fun commit(path: String, text: String) {
            File(dir, path).appendText(text)
            git(dir, "add", ".")
            git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "edit")
        }
        commit("system-tests/test_api.py", "a = 1\n")
        commit("system-tests/test_api.py", "b = 2\n")
        commit("build.gradle.kts", "// edited\n")

        val first = runner(dir, "yoriwakeDoctor").build().output
        val second = runner(dir, "yoriwakeDoctor").build().output

        for (output in listOf(first, second)) {
            assertContains(output, "`system-tests/` (a Python project): changed in 3 of 4 commits (last 4 commits; fewer than 50 in history)")
            assertContains(output, "(`Execute doFirst {} action, from class Build_gradle`)")
            assertContains(output, "up to 2 of 4 commits (last 4 commits; fewer than 50 in history) changed one")
        }
        assertContains(second, "Reusing configuration cache")
        assertContains(doctorJson(dir), "\"token\": \"untrusted-test-action\"")
    }

    @Test
    fun `with gap history each offered setting says how often its case came up and what is not measured, and only then`(@TempDir dir: File) {
        committed(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, nodeIdTest, *gaps)
        fun commit(path: String) {
            File(dir, path).appendText("// edited\n")
            git(dir, "add", ".")
            git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "edit")
        }
        commit("web-ui/index.js")
        commit(oneClass.first)

        val plain = runner(dir, "yoriwakeDoctor").build().output
        assertFalse("came up in" in plain, plain)
        assertFalse("\"history\"" in File(dir, ".gradle/yoriwake/doctor.json").readText())
        val history = runner(dir, "yoriwakeDoctor", "--gap-history").build().output

        val node = history.substringAfter("pathIgnoreNodeStrict (node-script-reads)")
        assertContains(node, "came up in 2 of 3 commits (last 3 commits; fewer than 50 in history)")
        assertContains(node, "cost not measured: no usable replay")
        assertContains(node, "advice: enable")
        assertContains(history, "trustedMaps (restored-map-unvetted)")
        assertContains(history, "not checked per commit: every pull-request run restores the map")
        assertContains(doctorJson(dir), "\"history\": {\"window\": \"last 3 commits; fewer than 50 in history\"")
        assertContains(File(dir, ".gradle/yoriwake/doctor.json").readText(), "\"advice\": \"enable\"")
    }

    @Test
    fun `with gap history every project's task gets its history, whichever project's doctor runs first`(@TempDir dir: File) {
        build(
            dir,
            "settings.gradle.kts" to "include(\"a\", \"b\")",
            "a/build.gradle.kts" to minimalBuild,
            "b/build.gradle.kts" to minimalBuild,
            "a/" + oneClass.first to oneClass.second, "a/" + nodeIdTest.first to nodeIdTest.second,
            "b/" + oneClass.first to oneClass.second, "b/" + nodeIdTest.first to nodeIdTest.second,
            "web-ui/package.json" to "{}\n", "web-ui/index.js" to "x\n",
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
        File(dir, "web-ui/index.js").appendText("y\n")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "script")

        val output = runner(dir, "yoriwakeDoctor", "--gap-history").build().output

        assertContains(output, ":a:test: how often each gap's case came up recently")
        assertContains(output, ":b:test: how often each gap's case came up recently")
        val root = File(dir, ".gradle/yoriwake")
        val perTask = root.walkTopDown().filter { it.name == "doctor.json" && it.parentFile != root }.toList()
        assertEquals(2, perTask.size, perTask.toString())
        perTask.forEach { assertContains(it.readText(), "\"history\": {\"window\": \"last 2 commits; fewer than 50 in history\"") }
    }
}
