package io.github.zeuspizza.yoriwake.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A module a change reaches no test of comes from the build cache on a clean checkout, and one whose test the change can
 * fail does not.
 */
class UnreachedFromCacheFunctionalTest : CleanCheckoutSupport() {

    @Test
    fun `a module no change reaches comes from the build cache, whatever another push changed`(@TempDir root: File) {
        val dir = File(root, "build")
        recorded(dir, Shape("plain", "\"src\"", files = listOf(spare to "package dev.beta;\nclass Spare {}\n", "app/src/test/java/dev/sample/Helper.java" to "package dev.sample;\nclass Helper { static void check() {} }\n")))
        val first = push(dir, unread to other(2))
        assertEquals(TaskOutcome.SUCCESS, first.first, first.second)
        assertEquals(emptySet(), ran(dir))
        val same = listOf(
            "the same source again" to arrayOf(unread to other(3)),
            "another module's" to arrayOf(source to text(5)),
            "both" to arrayOf(source to text(5), unread to other(2)),
        ).mapNotNull { (name, edits) -> push(dir, *edits).let { (outcome, output) -> if (outcome == TaskOutcome.FROM_CACHE) null else "$name: $outcome\n$output" } }
        assertEquals(emptyList(), same)
        // A test may list the directories above a class that came or went, so such a change is a kind of its own.
        val added = "beta/src/main/java/dev/beta/More.java"
        val moved = listOf(
            push(dir, added to "package dev.beta;\nclass More {}\n"), push(dir, added to "package dev.beta;\nclass More { int n = 1; }\n", unread to other(2)),
        )
        assertEquals(listOf(TaskOutcome.SUCCESS, TaskOutcome.FROM_CACHE), moved.map { it.first }, moved[1].second)
        push(dir, source to text(5))
        val reused = push(dir, source to text(6))
        assertEquals(TaskOutcome.FROM_CACHE, reused.first, reused.second)
        assertContains(reused.second, "Reusing configuration cache.")
        val here = push(dir, unread to other(4), noted = true)
        assertEquals(TaskOutcome.FROM_CACHE, here.first, here.second)

        val own = push(dir, "app/${oneClass.first}" to oneClass.second.replace("n * 2", "n + n"), unread to other(2))
        assertEquals(TaskOutcome.SUCCESS, own.first, own.second)
        assertContains(ran(dir), "AlphaTest")
        // Over no change at all a selecting run runs every test.
        val empty = push(dir)
        assertEquals(TaskOutcome.SUCCESS, empty.first, empty.second)
        assertEquals(setOf("AlphaTest", "TextTest"), ran(dir), empty.second)
    }

    /** Gradle finds those results up to date by itself, without a look before every build. */
    @Test
    fun `a checkout that holds results is as it was, once the task ran over them`(@TempDir root: File) {
        val dir = File(root, "build")
        recorded(dir, Shape("plain", "\"src\""))
        push(dir, unread to other(2))
        val outcomes = listOf(push(dir, unread to other(3))) + (4..6).map { push(dir, unread to other(it), here = true) } + push(dir, unread to other(6), here = true)
        assertEquals(
            listOf(TaskOutcome.FROM_CACHE, TaskOutcome.SUCCESS, TaskOutcome.UP_TO_DATE, TaskOutcome.UP_TO_DATE, TaskOutcome.UP_TO_DATE),
            outcomes.map { it.first }, outcomes[1].second,
        )
        assertContains(outcomes[1].second, "this checkout holds results of an earlier run")
        // A report someone deleted is one result less, and no clean checkout.
        File(dir, "app/build/reports").deleteRecursively()
        assertContains(push(dir, unread to other(7), here = true).second, "this checkout holds results of an earlier run")
    }

    @Test
    fun `a test that is handed another module's sources, or names them, runs for each change of them`(@TempDir root: File) = assertNoneIsLost(
        root,
        Shape("handed over", handed, beta = byBeta("systemProperty(\"sources\", at)")),
        Shape("named by its class", "\"../beta/src/main/java/dev/beta\""),
        Shape(
            "a test source of a dependency", handed, own = "dependencies { testImplementation(project(\":beta\")) }\n", beta = byBeta("systemProperty(\"sources\", at)"),
            changed = "beta/src/test/java/dev/beta/MaxTest.java", content = { n -> "package dev.beta;\nclass MaxTest { int n = $n; }\n" },
        ),
        Shape("in a src of a directory of the module's", handed, beta = byBeta("systemProperty(\"sources\", file(\"tools\").path)"), changed = "beta/tools/src/main/java/dev/beta/Max.java"),
    )

    /** What such an action sets no look before the test JVM starts sees. */
    @Test
    fun `a test handed another module's sources by an action of the build's runs for each change of them`(@TempDir root: File) = assertNoneIsLost(
        root,
        Shape("by a doFirst", handed, beta = byBeta("doFirst { this as Test; systemProperty(\"sources\", at) }")),
        Shape(
            "by a doFirst added once the graph is ready", handed,
            beta = "gradle.taskGraph.whenReady { project(\":app\").tasks.withType<Test>().configureEach { val at = project(\":beta\").file(\"src\").path; doFirst { this as Test; systemProperty(\"sources\", at) } } }\n",
        ),
    )

    /** Gradle asks the build's own condition after yoriwake's, and it is no action of the task's. */
    @Test
    fun `a test handed another module's sources by a condition of the build's runs for each change of them`(@TempDir root: File) = assertNoneIsLost(
        root,
        Shape(
            "by a condition", handed,
            beta = "gradle.taskGraph.whenReady { project(\":app\").tasks.withType<Test>().configureEach { val at = project(\":beta\").file(\"src\").path; " +
                "onlyIf { this as Test; systemProperty(\"sources\", at); true } } }\n",
        ),
    )

    @Test
    fun `a test that finds another module's file by itself runs beside what makes every test count`(@TempDir root: File) = assertNoneIsLost(
        root,
        Shape("beside a change that runs every test", joined, beside = "app/notes.dat"),
        Shape("beside one every test is declared to depend on", joined, own = "yoriwake { dependsOn(\"test\", \"/docs/**\") }\n", beside = "docs/notes.txt"),
        Shape("a dependsOn entry of its own", joined, own = "yoriwake { dependsOn(\"test\", \"/beta/**\", \"*.TextTest\") }\n"),
        Shape("a tag of its own", joined, annotations = "@org.junit.jupiter.api.Tag(\"yoriwake-depends-on:/beta/**\") @org.junit.jupiter.api.Test"),
        Shape(
            "a comment in the settings it reads", "\"..\"", changed = "settings.gradle.kts",
            content = { n -> SETTINGS + "// n = $n\n" },
        ),
        Shape("in documentation it walks that pathIgnore leaves out", "\"..\" + \"/docs\"", own = "yoriwake { pathIgnore.add(\"docs/**\") }\n", changed = "docs/limits.md", content = { "n = $it\n" }),
    )

    @Test
    fun `a test that runs whatever changed runs for another module's source it reads`(@TempDir root: File) = assertNoneIsLost(
        root,
        Shape("by an alwaysRun pattern", joined, own = "yoriwake { alwaysRun.add(\"*.TextTest\") }\n", none = false),
        Shape("by an alwaysRun annotation", joined, own = "yoriwake { alwaysRun.add(\"@dev.sample.Pinned\") }\n", annotations = "@org.junit.jupiter.api.Test", none = false,
            test = null, files = listOf("app/src/test/java/dev/sample/Pinned.java" to "package dev.sample;\n@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Pinned {}\n",
                "app/src/test/java/dev/sample/TextTest.java" to pinnedTest())),
        Shape("by a tag", joined, annotations = "@org.junit.jupiter.api.Tag(\"yoriwake-always-run\") @org.junit.jupiter.api.Test", none = false),
        Shape(
            "as the map was recorded without it", joined, own = "tasks.test { useJUnitPlatform { if (!project.hasProperty(\"slow\")) excludeTags(\"slow\") } }\n",
            annotations = "@org.junit.jupiter.api.Tag(\"slow\") @org.junit.jupiter.api.Test", flags = listOf("-Pslow"), none = false,
        ),
        Shape("in a JUnit 4 task", joined, own = "dependencies { testImplementation(\"junit:junit:4.13.2\") }\ntasks.test { useJUnit() }\n", annotations = "@org.junit.Test", none = false),
    )

    private fun pinnedTest() = """
        package dev.sample;
        import java.nio.file.*;
        @Pinned class TextTest {
            @org.junit.jupiter.api.Test void isThree() throws Exception {
                if (Files.readString(Path.of($joined, "java", "dev", "beta", "Max.java")).contains("n = 4")) throw new AssertionError();
            }
        }
    """.trimIndent()

    @Test
    fun `a run its actions would refuse runs its tests, whatever the build cache holds`(@TempDir root: File) = assertNoneIsLost(
        root,
        Shape(
            "another environment", joined, own = "yoriwake { environmentInclude.add(\"PLACE\") }\ntasks.test { environment(\"PLACE\", if (project.hasProperty(\"there\")) \"there\" else \"here\") }\n",
            flags = listOf("-Pthere"), none = false,
        ),
        Shape(
            "a map directory the build overwrote", joined, flags = listOf("-Pelsewhere"), none = false,
            own = "if (project.hasProperty(\"elsewhere\")) gradle.taskGraph.whenReady { tasks.test { systemProperty(\"yoriwake.map.dir\", \"elsewhere\") } }\n",
        ),
        Shape(
            "an environment only a doFirst of the recording set", joined, recordedWith = listOf("-Pci"), none = false,
            own = "yoriwake { doFirstEnvironmentStrict.set(true); environmentInclude.add(\"PLACE\") }\nif (project.hasProperty(\"ci\")) tasks.test { doFirst { this as Test; environment(\"PLACE\", \"ci\") } }\n",
        ),
        Shape("a map no list vouches for", joined, flags = listOf("-Pyoriwake.trustedMaps=trusted.tsv"), none = false, files = listOf("trusted.tsv" to "")),
        Shape("a parallel run", joined, own = "tasks.test { if (project.hasProperty(\"parallel\")) systemProperty(\"junit.jupiter.execution.parallel.enabled\", \"true\") }\n", flags = listOf("-Pparallel"), none = false),
        Shape(
            "a tree a task changes", joined, flags = listOf("-Pwrites"), none = false,
            own = "val writes = tasks.register(\"writes\") { val written = rootProject.file(\"written.dat\"); doLast { written.writeText(\"2\\n\") } }\nif (project.hasProperty(\"writes\")) tasks.test { dependsOn(writes) }\n",
            files = listOf("written.dat" to "1\n"),
        ),
    )

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "a link needs a right there")
    fun `a test whose module a tracked link gives another module's sources runs for each change of them`(@TempDir root: File) {
        File(root, "linked/app/src/test").mkdirs()
        Files.createSymbolicLink(File(root, "linked/app/src/test/data").toPath(), Path.of("../../../beta/src/main/java"))
        assertNoneIsLost(root, Shape("linked", "\"src/test/data\""))
    }

    @Test
    fun `a test that lists the directories above its module runs for a class source added to another`(@TempDir root: File) {
        val dir = File(root, "build")
        recorded(dir, Shape("walks", "\"..\""))
        assertEquals(TaskOutcome.SUCCESS, push(dir, unread to other(2)).first)
        val more = "beta/src/main/java/dev/beta/More.java"
        val added = push(dir, more to "package dev.beta;\nclass More { int n = 4; }\n")
        assertEquals(TaskOutcome.FAILED, added.first, added.second)
        assertEquals(TaskOutcome.SUCCESS, push(dir, more to "package dev.beta;\nclass More { int n = 3; }\n").first)
        assertEquals(TaskOutcome.FAILED, push(dir, more to "package dev.beta;\nclass More { int n = 4; }\n").first)
    }
}
