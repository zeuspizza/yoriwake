package io.github.zeuspizza.yoriwake.gradle

import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import kotlin.test.assertEquals

/**
 * Pushes of a change to clean checkouts that share a map and a build cache. `:app` is tested; `:beta` and `:gamma` are
 * modules it does not depend on. Each build cache is the test's own.
 */
abstract class CleanCheckoutSupport : FunctionalTestSupport() {

    protected val source = "beta/src/main/java/dev/beta/Max.java"
    protected val unread = "gamma/src/main/java/dev/gamma/Other.java"

    protected val spare = "beta/src/main/java/dev/beta/Spare.java"

    protected fun text(n: Int, comment: String = "") = "package dev.beta;\nclass Max { int n = $n; }$comment\n"
    protected fun other(n: Int) = "package dev.gamma;\nclass Other { int n = $n; }\n"

    protected val handed = "System.getProperty(\"sources\")"
    protected val joined = "String.join(\"/\", \"..\", \"beta\", \"src\", \"main\")"
    protected fun byBeta(action: String) = "val app = project(\":app\")\napp.tasks.withType<Test>().configureEach { val at = file(\"src\").path; $action }\n"

    /** A build whose `TextTest` fails once a file below what [read] gives says `n = 4`. */
    protected class Shape(
        val name: String,
        val read: String,
        val own: String = "",
        val beta: String = "",
        val annotations: String = "@org.junit.jupiter.api.Test",
        /** The test class, where it is not the one [read] and [annotations] make. */
        val test: String? = null,
        val changed: String? = null,
        val content: ((Int) -> String)? = null,
        /** A second change of each push, and what it adds to the tests that run. */
        val beside: String? = null,
        val files: List<Pair<String, String>> = emptyList(),
        val flags: List<String> = emptyList(),
        /** Of the recording alone. */
        val recordedWith: List<String> = emptyList(),
        /** Whether a push that changes [unread] alone runs no test, so that its result is there to be taken. */
        val none: Boolean = true,
        /** A class whose factory gives no test: Gradle 9 reports the factory as a test that passed, Gradle 8 reports nothing. */
        val empty: String? = null,
        /** What the build says, at `--info`, of why the result of that push stands for no other. */
        val says: String? = null,
        /** Done to the recorded map before any push. */
        val map: (File) -> Unit = {},
    )

    protected fun recorded(dir: File, shape: Shape) {
        dir.mkdirs()
        build(
            dir, "app/build.gradle.kts" to minimalBuild + "\n" + shape.own, "beta/build.gradle.kts" to "plugins { java }\n${shape.beta}",
            "gamma/build.gradle.kts" to "plugins { java }\n", "app/${oneClass.first}" to oneClass.second, "app/${oneTest.first}" to oneTest.second,
            source to text(3), unread to other(1),
            "app/src/test/java/dev/sample/TextTest.java" to (shape.test ?: """
                package dev.sample;
                import java.nio.file.*;
                public class TextTest {
                    ${shape.annotations} public void isThree() throws Exception {
                        try (var files = Files.walk(Path.of(${shape.read}), FileVisitOption.FOLLOW_LINKS)) {
                            for (Path file : (Iterable<Path>) files.filter(f -> f.toString().matches(".*\\.(java|kts|md)"))::iterator)
                                if (Files.readString(file).contains("n = " + 4)) throw new AssertionError(file);
                        }
                    }
                }
            """.trimIndent()),
        )
        shape.changed?.let { File(dir, it).apply { parentFile.mkdirs() }.writeText(shape.content?.invoke(3) ?: text(3)) }
        shape.beside?.let { File(dir, it).apply { parentFile.mkdirs() }.writeText("1\n") }
        File(dir, "settings.gradle.kts").writeText(SETTINGS + if (shape.changed == "settings.gradle.kts") "// n = 3\n" else "")
        shape.files.forEach { (path, content) -> File(dir, path).apply { parentFile.mkdirs() }.writeText(content) }
        committed(dir)
        val recording = File(dir.path + "-recording").apply { writeText("") }
        val record = runner(dir, ":app:test", *shape.recordedWith.toTypedArray()).build()
        recording.delete()
        assertEquals(TaskOutcome.SUCCESS, record.task(":app:test")?.outcome, record.output)
        File(dir, ".gradle/yoriwake").listFiles().orEmpty().filter { it.name.startsWith("app-test") }.forEach(shape.map)
        File(dir, ".gradle/yoriwake").copyRecursively(File(dir.path + "-map"))
    }

    /** Selects over [edits] of the commit, null deleting a file, as a clean checkout with the map does, one with what an earlier run [noted], or this one as it is, [here]. */
    protected fun push(dir: File, vararg edits: Pair<String, String?>, flags: List<String> = emptyList(), noted: Boolean = false, here: Boolean = false): Pair<TaskOutcome?, String> {
        git(dir, "checkout", "-q", "--", ".")
        if (here) return built(dir, edits, flags)
        git(dir, "clean", "-q", "-d", "-f")
        listOf("app", "beta", "gamma").forEach { File(dir, "$it/build").deleteRecursively() }
        if (!noted) {
            listOf("yoriwake", "yoriwake-may-run").forEach { File(dir, ".gradle/$it").deleteRecursively() }
            File(dir.path + "-map").copyRecursively(File(dir, ".gradle/yoriwake"))
        }
        return built(dir, edits, flags)
    }

    private fun built(dir: File, edits: Array<out Pair<String, String?>>, flags: List<String>): Pair<TaskOutcome?, String> {
        edits.forEach { (path, content) -> File(dir, path).apply { parentFile.mkdirs() }.let { if (content == null) it.delete() else it.writeText(content) } }
        val run = runner(dir, ":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "--build-cache", "--info", *flags.toTypedArray()).run()
        return run.task(":app:test")?.outcome to run.output
    }

    protected fun ran(dir: File) = ranTests(File(dir, "app")).map { it.substringAfterLast('.') }.toSet()

    /**
     * Beside a result of no test in the build cache, the change that fails the test fails it: on the branch's first push, and
     * again after a push of the same file it passes, in a clean checkout and in one that holds that result.
     */
    protected fun assertNoneIsLost(root: File, vararg shapes: Shape) {
        val wrong = shapes.mapNotNull { shape ->
            val dir = File(root, shape.name.replace(Regex("[^a-z0-9]+"), "-"))
            recorded(dir, shape)
            val content = shape.content ?: { n: Int -> text(if (n == 5) 3 else n, if (n == 5) " // the same" else "") }
            fun pushed(n: Int, here: Boolean = false) =
                push(dir, (shape.changed ?: source) to content(n), *listOfNotNull(shape.beside?.let { it to "2\n" }).toTypedArray(), flags = shape.flags, here = here)
            val unrelated = push(dir, unread to other(2), flags = shape.flags)
            val left = ran(dir) - setOfNotNull(shape.empty)
            when {
                unrelated.first != TaskOutcome.SUCCESS || shape.none != left.isEmpty() -> "${shape.name}, the unrelated push: ${unrelated.first}, ran $left\n${unrelated.second}"
                shape.says != null && shape.says !in unrelated.second -> "${shape.name}, the unrelated push did not say: ${shape.says}\n${unrelated.second}"
                else -> listOf(4 to TaskOutcome.FAILED, 5 to TaskOutcome.SUCCESS, 4 to TaskOutcome.FAILED).withIndex().firstNotNullOfOrNull { (at, step) ->
                    pushed(step.first).let { (outcome, output) -> if (outcome == step.second) null else "${shape.name}, push ${at + 1}: $outcome\n$output" }
                } ?: push(dir, unread to other(2), flags = shape.flags).second.let { _ ->
                    // And in the checkout the unrelated push left its results in.
                    pushed(4, here = true).let { (outcome, output) -> if (outcome == TaskOutcome.FAILED) null else "${shape.name}, in the same checkout: $outcome\n$output" }
                }
            }
        }
        assertEquals(emptyList(), wrong)
    }

    protected companion object {
        const val SETTINGS = "rootProject.name = \"sample\"\ninclude(\"app\", \"beta\", \"gamma\")\n" +
            "buildCache { local { directory = rootDir.resolveSibling(rootDir.name + \"-cache\") } }\n"
    }
}
