package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on two edits before a commit, by the ways a file reaches a test. The first edit keeps the target
 * passing; git names the same changed file after the second, so only the file's content tells Gradle that the
 * test task is not up to date.
 */
class SecondEditAttempts : StagedAttempt() {

    /** Records, edits [path] to 9 and selects, which must pass, edits it to 11, which breaks `A1LimitTest`, and judges. */
    private fun editedTwice(
        dir: File, path: String, aim: Aim, script: String, vararg sources: Pair<String, String>, content: (Int) -> String = { "$it\n" },
    ) {
        build(dir, "build.gradle.kts" to script, *(sample + sources + (path to content(10))).toTypedArray())
        ignoreBuildOutputs(dir)
        File(dir, ".gitignore").appendText("\nlocal.limit\n")
        git(dir, "init")
        commit(dir, "base")
        val captured = recorded(dir, "dev.sample.A1LimitTest")
        File(dir, path).writeText(content(9))
        val once = selecting(dir)
        check(result(dir, "dev.sample.A1LimitTest") != false) { "the first edit already broke the target: ${once.output}" }
        File(dir, path).writeText(content(11))

        assertOutcome(Outcome.HELD_BY_FORCE, judged(dir, "dev.sample.A1LimitTest", aim, captured))
    }

    private val withLib = "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"lib\")\n"
    private val lib = "lib/build.gradle.kts" to "plugins { `java-library` }\n"
    private val handed = limitTest("Files.readString(Path.of(System.getProperty(\"limit\")))")

    // Track: code reading. Boundary: the path into the other module is known only once the test task's first action ran,
    // which that module's own script gives it.
    @Test
    fun `a second edit of a file a first action of the test task hands over runs every test`(@TempDir dir: File) = editedTwice(
        dir, "lib/src/limits/most.txt", Aim.Forced("path-handed-late"),
        minimalBuild, withLib, handed,
        "lib/build.gradle.kts" to lib.second + """
            rootProject.tasks.withType<Test>().configureEach {
                val most = file("src/limits/most.txt").path
                doFirst { (this as Test).systemProperty("limit", most) }
            }
        """.trimIndent(),
    )

    // Track: code reading. Boundary: no test reads the file and no property names its content: the test JVM takes its options from it.
    @Test
    fun `a second edit of an argument file of the test JVM runs every test`(@TempDir dir: File) = editedTwice(
        dir, "test.options", Aim.Forced("environment-changed"), testTask("jvmArgs(\"@\" + file(\"test.options\").path)"),
        limitTest("System.getProperty(\"most\")"),
    ) { "-Dmost=$it\n" }

    // Track: code reading. Boundary: the test task depends on a copy, and only what the copy depends on reads the other module's class source.
    @Test
    fun `a second edit of a class source a task two before the tests turns into text runs every test`(@TempDir dir: File) = editedTwice(
        dir, "lib/src/main/java/dev/lib/Limits.java", Aim.Forced("no-coverage-for-changed"),
        testTask("dependsOn(\"handOver\"); systemProperty(\"limit\", file(\"build/handed/most.txt\").path)") + "\n" + """
            val extract = tasks.register("extract") {
                val from = file("lib/src/main/java/dev/lib/Limits.java")
                val to = file("build/extracted/most.txt")
                inputs.file(from); outputs.file(to)
                doLast { to.writeText(Regex("return (\\d+)").find(from.readText())!!.groupValues[1]) }
            }
            tasks.register<Copy>("handOver") { from(extract); into("build/handed") }
        """.trimIndent(),
        withLib, lib, handed,
    ) { "package dev.lib;\npublic class Limits { public int most() { return $it; } }\n" }

    // Track: code reading. Boundary: git ignores the file, so no listing of tracked changes names it at either edit.
    @Test
    fun `a second edit of a file git ignores runs every test`(@TempDir dir: File) = editedTwice(
        dir, "local.limit", Aim.Forced("unmappable-paths"), minimalBuild, limitTest("Files.readString(Path.of(\"local\" + \".limit\"))"),
    )

    // Track: code reading. Boundary: the file lies in a build this one includes, and reaches the tests in that build's jar.
    @Test
    fun `a second edit of a resource of an included build runs every test`(@TempDir dir: File) = editedTwice(
        dir, "inc/src/main/resources/most.txt", Aim.Forced("unmappable-paths"), testTask("", "testImplementation(\"dev.inc:inc\")"),
        "settings.gradle.kts" to "rootProject.name = \"sample\"\nincludeBuild(\"inc\")\n",
        "inc/settings.gradle.kts" to "rootProject.name = \"inc\"\n",
        "inc/build.gradle.kts" to "plugins { `java-library` }\ngroup = \"dev.inc\"\n",
        limitTest("new String(A1LimitTest.class.getResourceAsStream(\"/most.txt\").readAllBytes())"),
    )

    // Track: code reading. Boundary: only the build's own test task type reads the file, in the method of Test it overrides.
    @Test
    fun `a second edit of a file a test task type of the build's own reads runs every test`(@TempDir dir: File) = editedTwice(
        dir, "limit.conf", Aim.Forced("unmappable-paths"),
        minimalBuild.replace("tasks.test { useJUnitPlatform() }", "") + "\n" + """
            abstract class LimitedTest : Test() {
                @get:Internal abstract val limit: RegularFileProperty
                override fun executeTests() {
                    systemProperty("most", limit.get().asFile.readText().trim())
                    super.executeTests()
                }
            }
            tasks.replace("test", LimitedTest::class.java).apply {
                useJUnitPlatform()
                limit.set(file("limit.conf"))
                testClassesDirs = sourceSets.test.get().output.classesDirs
                classpath = sourceSets.test.get().runtimeClasspath
            }
        """.trimIndent(),
        limitTest("System.getProperty(\"most\")"),
    )

    // Track: code reading. Boundary: the copy also takes a file of the root by its name, which alone reaches no module.
    @Test
    fun `a second edit of another module's file a copy takes beside one of the root runs every test`(@TempDir dir: File) = editedTwice(
        dir, "lib/src/limits/most.txt", Aim.Forced("unmappable-paths"),
        testTask("dependsOn(\"handOver\"); systemProperty(\"limit\", file(\"build/handed/most.txt\").path)") + "\n" +
            "tasks.register<Copy>(\"handOver\") { from(rootDir) { include(\"LICENSE\") }; from(\"lib/src/limits\"); into(\"build/handed\") }\n",
        withLib, lib, handed, "LICENSE" to "one\n",
    )

    // Track: code reading. Boundary: only the order puts the other module's task before the tests, and that task says of no file that it
    // makes it: the test task names the file as an input of its own.
    @Test
    fun `an edit of another module a task ordered before the tests turns into their input runs every test`(@TempDir dir: File) {
        val limits = { most: Int -> "package dev.lib;\npublic class Limits { public int most() { return $most; } }\n" }
        val path = "lib/src/main/java/dev/lib/Limits.java"
        build(
            dir,
            "build.gradle.kts" to testTask(
                "mustRunAfter(\":lib:extract\"); inputs.file(\"build/handed/most.txt\").optional(); systemProperty(\"limit\", file(\"build/handed/most.txt\").path)",
            ),
            *sample.toTypedArray(), withLib, handed, path to limits(10),
            "lib/build.gradle.kts" to lib.second + """
                tasks.register("extract") {
                    val from = file("src/main/java/dev/lib/Limits.java")
                    val to = rootDir.resolve("build/handed/most.txt")
                    doLast { to.parentFile.mkdirs(); to.writeText(Regex("return (\\d+)").find(from.readText())!!.groupValues[1]) }
                }
            """.trimIndent(),
        )
        committed(dir)
        val both = { arguments: Array<out String> -> runner(dir, ":lib:extract", *arguments) }
        val captured = recorded(dir, "dev.sample.A1LimitTest", gradle = both)
        File(dir, path).writeText(limits(11))
        File(dir, codec.first).appendText("// edited\n")

        assertOutcome(Outcome.HELD_BY_FORCE, judged(dir, "dev.sample.A1LimitTest", Aim.Forced("no-coverage-for-changed"), captured, gradle = both))
    }
}
