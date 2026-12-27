package io.github.zeuspizza.yoriwake.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What executes the test task again over a change set whose names did not move. Each build's own
 * results are left in place: deleting them would run the task again by itself.
 */
class TestTaskKeyFunctionalTest : FunctionalTestSupport() {

    private val both = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest")

    /** `config/app.json`, which no class names, so that a change to it forces a full run. */
    private val config = "config/app.json" to "{\"rows\": 1}\n"

    /** [name]'s entries from the Gradle property [property], which is no changed file. */
    private fun listFrom(property: String, name: String) =
        "\nval ${property}Entries = providers.gradleProperty(\"$property\").orNull?.split(\",\").orEmpty()\n" +
            "yoriwake { ${property}Entries.forEach { $name } }\n"

    /** Records a single-project build's map. */
    private fun recorded(dir: File, buildScript: String, vararg sources: Pair<String, String>) {
        build(dir, "build.gradle.kts" to buildScript, config, oneClass, oneTest, secondClass, secondTest, classOrderByName, *sources)
        committed(dir)
        runner(dir, "test").build()
    }

    private fun select(dir: File, vararg args: String) =
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *args).build()

    private fun withoutConfigurationCache(dir: File, vararg args: String) =
        GradleRunner.create().withProjectDir(dir).withPluginClasspath()
            .withGradleVersion(FunctionalGradle.version).withTestKitDir(FunctionalGradle.testKitDir())
            .withArguments(*args, "--no-configuration-cache", "--stacktrace", "--no-watch-fs")
            .forwardOutput().build()

    @Test
    fun `a notReadByTests entry removed again runs the tests it had left out`(@TempDir dir: File) {
        recorded(dir, minimalBuild + listFrom("unread", "notReadByTests.add(it)"))
        File(dir, config.first).writeText("{\"rows\": 2}\n")
        val narrowed = select(dir, "-Punread=config/*")
        assertEquals(emptySet(), ranTests(dir), narrowed.output)

        val full = select(dir)

        assertEquals(TaskOutcome.SUCCESS, full.task(":test")?.outcome, full.output)
        assertEquals(both, ranTests(dir), full.output)
    }

    @Test
    fun `a new dependsOn entry runs the task in full over a change whose content already counted`(@TempDir dir: File) {
        // Beside an entry that stays: a first one also gives the task another action, which runs it again by itself.
        recorded(dir, minimalBuild + "\nyoriwake { pathIgnore.add(\"config/**\"); dependsOn(\"test\", \"/src/**/*.sql\") }\n" + listFrom("needs", "dependsOn(\"test\", it)"))
        File(dir, config.first).writeText("{\"rows\": 2}\n")
        val narrowed = select(dir)
        assertEquals(emptySet(), ranTests(dir), narrowed.output)

        val full = select(dir, "-Pneeds=/config/**")

        assertEquals(TaskOutcome.SUCCESS, full.task(":test")?.outcome, full.output)
        assertEquals(both, ranTests(dir), full.output)
    }

    /** Of the inputs that hold the change set, only its names' own has a path `pathIgnore` leaves out, and the test names none. */
    @Test
    fun `a change set that grows by a document a test read runs the task again`(@TempDir dir: File) {
        val notes = "docs/notes.md" to "one\n"
        val reader = "src/test/java/dev/sample/NotesTest.java" to """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class NotesTest {
                @Test void reads() throws Exception {
                    try (var files = Files.list(Paths.get("docs"))) { assertEquals(1, Files.readAllLines(files.findFirst().get()).size()); }
                }
            }
        """.trimIndent()
        recorded(dir, minimalBuild, notes, reader, "README.md" to "one\n")
        File(dir, "README.md").writeText("two\n")
        val narrowed = select(dir)
        assertEquals(emptySet(), ranTests(dir), narrowed.output)

        File(dir, notes.first).writeText("two\n")
        val grown = select(dir)

        assertEquals(TaskOutcome.SUCCESS, grown.task(":test")?.outcome, grown.output)
        assertEquals(setOf("dev.sample.NotesTest"), ranTests(dir), grown.output)
    }

    @Test
    fun `a second edit of a file that forces runs every test again, from the same configuration-cache entry`(@TempDir dir: File) {
        recorded(dir, minimalBuild)
        File(dir, config.first).writeText("{\"rows\": 2}\n")
        val first = select(dir)
        assertEquals(both, ranTests(dir), first.output)
        val repeated = select(dir)
        assertEquals(TaskOutcome.UP_TO_DATE, repeated.task(":test")?.outcome, repeated.output)

        File(dir, config.first).writeText("{\"rows\": 3}\n")
        val second = select(dir)

        assertEquals(TaskOutcome.SUCCESS, second.task(":test")?.outcome, second.output)
        assertContains(second.output, "Reusing configuration cache.")
    }

    @Test
    fun `a second edit of a file that forces is not answered from the build cache, the first content is`(@TempDir dir: File) {
        recorded(dir, minimalBuild)
        val file = File(dir, config.first)
        fun fresh(content: String): TaskOutcome? {
            file.writeText(content)
            File(dir, "build").deleteRecursively()
            return select(dir, "--build-cache").task(":test")?.outcome
        }

        assertEquals(TaskOutcome.SUCCESS, fresh("{\"rows\": 2}\n"))
        assertEquals(TaskOutcome.SUCCESS, fresh("{\"rows\": 3}\n"))
        assertEquals(TaskOutcome.FROM_CACHE, fresh("{\"rows\": 2}\n"))
    }

    private fun mapIn(dir: File) = File(dir, ".gradle/yoriwake").listFiles().orEmpty().any { File(it, "coverage.tsv").isFile }

    /** What a checkout holds before its first build; the build cache lies in Gradle's own home. */
    private fun fresh(dir: File) = listOf(".gradle", "build").forEach {
        assertTrue(File(dir, it).deleteRecursively(), "could not delete $it")
    }

    @Test
    fun `a recording with no map in place runs whatever the build cache holds, one with a map takes its result`(@TempDir dir: File) {
        recorded(dir, minimalBuild)
        for (cache in listOf("--configuration-cache", "--no-configuration-cache")) {
            fun build() = runner(dir).let { it.withArguments(it.arguments + listOf("test", "--build-cache", cache)) }.build()
            fresh(dir)
            build()
            File(dir, "build").deleteRecursively()
            // The cache does hold the result.
            val used = build()
            assertEquals(TaskOutcome.FROM_CACHE, used.task(":test")?.outcome, "$cache\n${used.output}")

            fresh(dir)
            val first = build()

            assertEquals(TaskOutcome.SUCCESS, first.task(":test")?.outcome, "$cache\n${first.output}")
            assertTrue(mapIn(dir), "$cache\n${first.output}")
        }
    }

    @Test
    fun `a recording whose map was deleted runs again, and so does one whose map another version wrote`(@TempDir dir: File) {
        recorded(dir, minimalBuild)
        assertTrue(File(dir, ".gradle/yoriwake").deleteRecursively())

        val again = runner(dir, "test").build()
        assertEquals(TaskOutcome.SUCCESS, again.task(":test")?.outcome, again.output)
        assertTrue(mapIn(dir), again.output)

        // As a restored cache entry of an older version holds it, with the task's result in the build cache.
        File(dir, "build").deleteRecursively()
        runner(dir, "test", "--build-cache").build()
        val version = File(dir, ".gradle/yoriwake").listFiles()!!.map { File(it, "schema-version") }.single(File::isFile)
        val current = version.readText()
        version.writeText("1\n")
        File(dir, "build").deleteRecursively()
        val replaced = runner(dir, "test", "--build-cache").build()
        assertEquals(TaskOutcome.SUCCESS, replaced.task(":test")?.outcome, replaced.output)
        assertEquals(current, version.readText())
    }

    @Test
    fun `a task that records nothing over parallel execution is up to date and from the build cache as before`(@TempDir dir: File) {
        recorded(dir, minimalBuild + "\ntasks.test { systemProperty(\"junit.jupiter.execution.parallel.enabled\", \"true\") }\n")
        val again = runner(dir, "test").build()
        assertEquals(TaskOutcome.UP_TO_DATE, again.task(":test")?.outcome, again.output)
        fresh(dir)
        assertEquals(TaskOutcome.SUCCESS, runner(dir, "test", "--build-cache").build().task(":test")?.outcome)
        fresh(dir)

        val cached = runner(dir, "test", "--build-cache").build()

        assertEquals(TaskOutcome.FROM_CACHE, cached.task(":test")?.outcome, cached.output)
        // Recorded one test at a time, it does leave a map, though Gradle takes the flag for no input.
        fresh(dir)
        runner(dir, "test").build()
        runner(dir, "test", "-Pyoriwake.recordSequentially").build()
        assertTrue(mapIn(dir))
        // The map in place is another version's, and nothing here replaces it.
        File(dir, ".gradle/yoriwake").listFiles()!!.map { File(it, "schema-version") }.single(File::isFile).writeText("1\n")
        repeat(2) { runner(dir, "test").build() }
        assertEquals(TaskOutcome.UP_TO_DATE, runner(dir, "test").build().task(":test")?.outcome)
    }

    @Test
    fun `a run of some tests is answered from the build cache with no map, and the whole suite after it records`(@TempDir dir: File) {
        recorded(dir, minimalBuild)
        fun some() = runner(dir, "test", "--tests", "*AlphaTest", "--build-cache").build()
        fresh(dir)
        some()
        fresh(dir)

        val cached = some()

        assertEquals(TaskOutcome.FROM_CACHE, cached.task(":test")?.outcome, cached.output)

        fresh(dir)
        // Gradle takes the option for no input either.
        runner(dir, "test", "--fail-fast").build()
        val whole = runner(dir, "test").build()
        assertEquals(TaskOutcome.SUCCESS, whole.task(":test")?.outcome, whole.output)
        assertTrue(mapIn(dir), whole.output)
    }

    @Test
    fun `a selecting run turned into a full run records where no map is in place`(@TempDir dir: File) {
        recorded(dir, minimalBuild)
        fun full() = select(dir, "-Pyoriwake.fullRun", "--build-cache")
        full()
        File(dir, "build").deleteRecursively()
        assertEquals(TaskOutcome.FROM_CACHE, full().task(":test")?.outcome)
        fresh(dir)

        val first = full()

        assertEquals(TaskOutcome.SUCCESS, first.task(":test")?.outcome, first.output)
        assertTrue(mapIn(dir), first.output)
    }

    @Test
    fun `a second edit of a buildSrc class source runs the task again`(@TempDir dir: File) {
        val helper = "buildSrc/src/main/java/Helper.java"
        // A comment only, which leaves the script classpath as it was.
        fun source(comment: String) = "public class Helper { public static int one() { return 1; } } // $comment\n"
        recorded(dir, minimalBuild, "buildSrc/build.gradle.kts" to "plugins { java }\n", helper to source("one"))
        File(dir, helper).writeText(source("two"))
        val first = select(dir)
        assertEquals(both, ranTests(dir), first.output)

        File(dir, helper).writeText(source("three"))
        val second = select(dir)

        assertEquals(TaskOutcome.SUCCESS, second.task(":test")?.outcome, second.output)
    }

    @Test
    fun `a second edit of a file above the build's root runs the task again`(@TempDir dir: File) {
        val backend = File(dir, "backend").apply { mkdirs() }
        // An entry that matches the path's name leaves out nothing above the root.
        build(backend, "build.gradle.kts" to minimalBuild + "\nyoriwake { pathIgnore.add(\"deploy/**\") }\n", oneClass, oneTest)
        File(dir, "deploy/app.json").apply { parentFile.mkdirs() }.writeText("{\"rows\": 1}\n")
        ignoreBuildOutputs(backend)
        git(dir, "init")
        commit(dir, "base")
        runner(backend, "test").build()
        File(dir, "deploy/app.json").writeText("{\"rows\": 2}\n")
        val first = select(backend)
        assertEquals(TaskOutcome.SUCCESS, first.task(":test")?.outcome, first.output)

        File(dir, "deploy/app.json").writeText("{\"rows\": 3}\n")
        val second = select(backend)

        assertEquals(TaskOutcome.SUCCESS, second.task(":test")?.outcome, second.output)
    }

    private val thing = "other/src/main/java/dev/other/Thing.java"

    private fun thing(value: Int) = "package dev.other;\npublic class Thing { public int n() { return $value; } }\n"

    /**
     * `:app` and `:other`, neither depending on the other, recorded from `:app`. [tag] is on `BetaTest`,
     * through an annotation of `:support`, a project on `:app`'s test classpath, when [inherited].
     */
    private fun twoModules(dir: File, tag: String? = null, inherited: Boolean = false, extra: String = "") {
        val beta = when {
            tag == null -> secondTest.second
            inherited -> secondTest.second.replace("class BetaTest", "@dev.support.NeedsOther class BetaTest")
            else -> secondTest.second.replace("class BetaTest", "@org.junit.jupiter.api.Tag(\"yoriwake-depends-on:$tag\") class BetaTest")
        }
        build(
            dir,
            "app/build.gradle.kts" to minimalBuild + "\ndependencies { testImplementation(project(\":support\")) }\n" + extra,
            *arrayOf(oneClass, oneTest, secondClass, secondTest.first to beta, classOrderByName)
                .map { (path, content) -> "app/$path" to content }.toTypedArray(),
            "other/build.gradle.kts" to "plugins { java }\n",
            thing to thing(1),
            "support/build.gradle.kts" to """
                plugins { `java-library` }
                repositories { mavenCentral() }
                dependencies { api("org.junit.jupiter:junit-jupiter-api:5.11.4") }
            """.trimIndent(),
            "support/src/main/java/dev/support/NeedsOther.java" to """
                package dev.support;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                ${if (inherited) "@org.junit.jupiter.api.Tag(\"yoriwake-depends-on:$tag\")" else ""}
                public @interface NeedsOther {}
            """.trimIndent(),
            "notes/plan.txt" to "one\n",
        )
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(\"app\", \"other\", \"support\")\n")
        committed(dir)
        runner(dir, ":app:test").build()
    }

    private fun selectApp(dir: File) = runner(dir, ":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()

    /** Selects after each of [edits] and says what the second run made of the task. */
    private fun secondEdit(dir: File, path: String, vararg edits: String, ran: Set<String>): TaskOutcome? {
        val file = File(dir, path).apply { parentFile.mkdirs() }
        file.writeText(edits[0])
        val first = selectApp(dir)
        assertEquals(ran, ranTests(File(dir, "app")), first.output)
        file.writeText(edits[1])
        val second = selectApp(dir)
        if (second.task(":app:test")?.outcome == TaskOutcome.SUCCESS) assertEquals(ran, ranTests(File(dir, "app")), second.output)
        return second.task(":app:test")?.outcome
    }

    private val beta = setOf("dev.sample.BetaTest")

    @Test
    fun `a second edit of an unrelated module's class source runs the test whose tag names it`(@TempDir dir: File) {
        twoModules(dir, tag = "/other/**")

        assertEquals(TaskOutcome.SUCCESS, secondEdit(dir, thing, thing(2), thing(3), ran = beta))
    }

    @Test
    fun `a second edit counts for a tag an annotation in another project's jar carries`(@TempDir dir: File) {
        twoModules(dir, tag = "/other/**", inherited = true)

        assertEquals(TaskOutcome.SUCCESS, secondEdit(dir, thing, thing(2), thing(3), ran = beta))
    }

    @Test
    fun `a second edit of a notReadByTests path runs the test whose tag names it`(@TempDir dir: File) {
        twoModules(dir, tag = "/notes/**", extra = "yoriwake { notReadByTests.add(\"notes/*\") }\n")

        assertEquals(TaskOutcome.SUCCESS, secondEdit(dir, "notes/plan.txt", "two\n", "three\n", ran = beta))
    }

    @Test
    fun `a notReadByTests entry removed again counts for a class source a tag had kept in the key`(@TempDir dir: File) {
        // The tag's glob names the module's directory, so without the entry the changed class counts for every test.
        twoModules(dir, tag = "/other/src/main/java/**", extra = listFrom("unread", "notReadByTests.add(it)"))
        File(dir, thing).writeText(thing(2))
        val narrowed = runner(dir, ":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Punread=other/*").build()
        assertEquals(beta, ranTests(File(dir, "app")), narrowed.output)

        val full = selectApp(dir)

        assertEquals(both, ranTests(File(dir, "app")), full.output)
    }

    @Test
    fun `a second edit of an unrelated module's class source runs the tests a dependsOn entry scopes to it`(@TempDir dir: File) {
        twoModules(dir, extra = "yoriwake { dependsOn(\"test\", \"/other/src/main/java/**\", \"*.BetaTest\") }\n")

        assertEquals(TaskOutcome.SUCCESS, secondEdit(dir, thing, thing(2), thing(3), ran = beta))
    }

    @Test
    fun `a second edit of an unrelated module's file coverage cannot see runs every test again`(@TempDir dir: File) {
        // Named by the build script, so it is a change although the task does not reach its module.
        twoModules(dir, extra = "val handed = file(\"../other/config/app.json\")\n")

        assertEquals(TaskOutcome.SUCCESS, secondEdit(dir, "other/config/app.json", "1\n", "2\n", ran = both))
    }

    @Test
    fun `a second edit of the project's own class source runs the task again when the class stays the same`(@TempDir dir: File) {
        twoModules(dir)
        val source = File(dir, "app/${secondClass.first}").readText()

        val outcome = secondEdit(dir, "app/${secondClass.first}", "$source // one\n", "$source // two\n", ran = beta)

        assertEquals(TaskOutcome.SUCCESS, outcome)
    }

    @Test
    fun `a second edit of what no test declares and no rule counts leaves the task up to date`(@TempDir dir: File) {
        twoModules(dir, extra = "yoriwake { notReadByTests.add(\"notes/*\") }\n")

        assertEquals(TaskOutcome.UP_TO_DATE, secondEdit(dir, thing, thing(2), thing(3), ran = emptySet()), "another module's class")
        assertEquals(TaskOutcome.UP_TO_DATE, secondEdit(dir, "notes/plan.txt", "two\n", "three\n", ran = emptySet()), "notReadByTests")
        assertEquals(TaskOutcome.UP_TO_DATE, secondEdit(dir, ".idea/workspace.xml", "<a/>\n", "<b/>\n", ran = emptySet()), "IDE state")
    }

    @Test
    fun `an observing run runs every test again on a second edit of an unrelated module's class source`(@TempDir dir: File) {
        twoModules(dir)
        fun observed(value: Int): TaskOutcome? {
            File(dir, thing).writeText(thing(value))
            return runner(dir, ":app:test", "-Pyoriwake.observe", "-Pyoriwake.base=HEAD").build().task(":app:test")?.outcome
        }

        assertEquals(TaskOutcome.SUCCESS, observed(2))
        assertEquals(TaskOutcome.UP_TO_DATE, observed(2))
        assertEquals(TaskOutcome.SUCCESS, observed(3))
    }

    @Test
    fun `with nothing edited the task is up to date, also when git does not ignore the build directory`(@TempDir dir: File) {
        recorded(dir, minimalBuild)
        File(dir, ".gitignore").writeText(".gradle/\n")
        File(dir, config.first).writeText("{\"rows\": 2}\n")
        // The configuration cache's report is a new file under build/ each time.
        fun select() = withoutConfigurationCache(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
        select()

        val again = select()

        assertEquals(TaskOutcome.UP_TO_DATE, again.task(":test")?.outcome, again.output)
    }

    @Test
    fun `without the pathIgnore defaults a second edit of an unrelated module's class source runs the task again`(@TempDir dir: File) {
        twoModules(dir, extra = "yoriwake { pathIgnoreDefaults.set(false) }\n")

        assertEquals(TaskOutcome.SUCCESS, secondEdit(dir, thing, thing(2), thing(3), ran = emptySet()))
    }

    /**
     * An untracked file below a build directory is no change, ignored by git or not, not even to
     * `otherModulesStrict`: `buildOutputStrict` is what compares the ones a test opened.
     */
    @Test
    fun `under buildOutputStrict a second edit of another module's build output runs the test that reads it`(@TempDir dir: File) {
        File(dir, "app/src/test/java/dev/sample/OutputTest.java").apply { parentFile.mkdirs() }.writeText(
            """
            package dev.sample;
            import java.nio.file.*;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class OutputTest {
                @Test void reads() throws Exception {
                    Path made = Paths.get("..", "other", "build", "made.txt");
                    assertFalse(Files.exists(made) && Files.readString(made).startsWith("bad"));
                }
            }
            """.trimIndent(),
        )
        twoModules(dir)
        File(dir, ".gitignore").writeText(".gradle/\n/build/\n/app/build/\n/support/build/\n")
        fun strict() = runner(dir, ":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.otherModulesStrict", "-Pyoriwake.buildOutputStrict")
        val made = File(dir, "other/build/made.txt").apply { parentFile.mkdirs() }
        made.writeText("fine\n")
        // The first records the map again, now with what the tests opened there, which the second is selected by.
        strict().build()
        strict().build()
        val same = strict().build()
        assertEquals(TaskOutcome.UP_TO_DATE, same.task(":app:test")?.outcome, same.output)

        made.writeText("bad\n")

        assertContains(strict().buildAndFail().output, "OutputTest > reads() FAILED")
    }

    @Test
    fun `a file a task rewrites between two test tasks counts for the second as it is then`(@TempDir dir: File) {
        val generated = "config/spec.json"
        build(
            dir, "a/build.gradle.kts" to minimalBuild,
            "b/build.gradle.kts" to minimalBuild + """

                val generate by tasks.registering {
                    val spec = rootProject.file("$generated")
                    val rows = providers.gradleProperty("rows").orElse("1")
                    mustRunAfter(":a:test")
                    doLast { spec.writeText(rows.get()) }
                }
                tasks.test { dependsOn(generate) }
            """.trimIndent(),
            generated to "0",
            *listOf("a", "b").flatMap { module -> listOf(oneClass, oneTest).map { (path, content) -> "$module/$path" to content } }
                .toTypedArray(),
        )
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(\"a\", \"b\")\n")
        committed(dir)
        // An entry of the configuration cache would give each task a provider of its own in any case.
        fun select(rows: Int) = withoutConfigurationCache(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Prows=$rows")
        runner(dir, "test").build()
        select(1)
        select(1)

        val moved = select(2)

        assertEquals(TaskOutcome.SUCCESS, moved.task(":b:test")?.outcome, moved.output)
    }
}
