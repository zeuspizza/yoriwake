package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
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
        // Nothing but doctor.json beside the map: no map was started.
        val written = File(dir, ".gradle/yoriwake").walkTopDown().filter(File::isFile).map { it.name }.toList()
        assertEquals(listOf("doctor.json"), written)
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

    @Test
    fun `the build section prints once, and a configuration-cache hit gives the same findings`(@TempDir dir: File) {
        build(
            dir,
            "settings.gradle.kts" to "include(\"a\", \"b\")",
            "a/build.gradle.kts" to minimalBuild + "\ntasks.register<Test>(\"slowTest\") { useJUnitPlatform() }",
            "b/build.gradle.kts" to minimalBuild,
            "a/" + oneClass.first to oneClass.second, "a/" + oneTest.first to oneTest.second,
            "b/" + oneClass.first to oneClass.second, "b/" + oneTest.first to oneTest.second,
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")

        val first = runner(dir, "yoriwakeDoctor").build().output
        val second = runner(dir, "yoriwakeDoctor").build().output

        assertEquals(1, Regex("""\[yoriwake] Build$""", RegexOption.MULTILINE).findAll(first).count(), first)
        assertContains(second, "Reusing configuration cache")
        // Tasks run in any order, so compare each section on its own.
        fun sections(output: String): Map<String, List<String>> {
            val out = sortedMapOf<String, MutableList<String>>()
            var current: MutableList<String>? = null
            output.lines().filter { it.startsWith("[yoriwake]") }.forEach { line ->
                if (!line.startsWith("[yoriwake]  ")) current = out.getOrPut(line) { mutableListOf() } else current?.add(line)
            }
            return out
        }
        assertEquals(setOf("[yoriwake] Build", "[yoriwake] :a:slowTest", "[yoriwake] :a:test", "[yoriwake] :b:test"), sections(first).keys)
        assertEquals(sections(first), sections(second))
        val doctors = File(dir, ".gradle/yoriwake").walkTopDown().filter { it.name == "doctor.json" }.count()
        assertEquals(3, doctors)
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
    fun `a GitHub workflow that runs Gradle and caches no map is named, with the cache step recommended`(@TempDir dir: File) {
        committed(
            dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest,
            ".github/workflows/ci.yml" to "on: push\njobs:\n  test:\n    steps:\n      - run: ./gradlew test\n",
        )

        val output = runner(dir, "yoriwakeDoctor").build().output

        assertContains(output, ".github/workflows/ci.yml runs the build and no step caches .gradle/yoriwake")
        assertContains(output, "zeuspizza/yoriwake-action")
    }
}
