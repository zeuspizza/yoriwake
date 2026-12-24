package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A changed Scala source stands for the classes scalac compiled from it, whatever they are named
 * and wherever the file lies. Every test class runs in its own JVM, so an edit's selection is what
 * the changed classes reach and nothing a shared JVM adds.
 */
class ScalaSourcesFunctionalTest : FunctionalTestSupport() {

    private fun scalaBuild(library: String = "org.scala-lang:scala-library:2.13.18", extra: String = "") = """
        plugins {
            scala
            jacoco
            id("io.github.zeuspizza.yoriwake")
        }
        repositories { mavenCentral() }
        dependencies {
            implementation("$library")
            testImplementation(platform("org.junit:junit-bom:5.11.4"))
            testImplementation("org.junit.jupiter:junit-jupiter")
            testRuntimeOnly("org.junit.platform:junit-platform-launcher")
        }
        tasks.test { useJUnitPlatform(); forkEvery = 1 }
        $extra
    """.trimIndent()

    private fun main(name: String, body: String) = "src/main/scala/dev/sample/$name.scala" to "package dev.sample\n\n${body.trimIndent()}\n"

    /** A Scala test class, one directory above its package as well as in it. */
    private fun test(name: String, body: String) = "src/test/scala/unit/dev/sample/$name.scala" to """
        package dev.sample

        import org.junit.jupiter.api.Test
        import org.junit.jupiter.api.Assertions.assertTrue

        class $name {
          @Test def passes(): Unit = { $body }
        }
    """.trimIndent() + "\n"

    private val alpha = main("Alpha", "class Alpha { def twice(n: Int): Int = n * 2 }")
    private val alphaTest = test("AlphaTest", "assertTrue(new Alpha().twice(1) == 2)")

    private fun captured(dir: File, vararg sources: Pair<String, String>, script: String = scalaBuild()) {
        build(dir, "build.gradle.kts" to script, alpha, alphaTest, *sources)
        committed(dir)
        runner(dir, "test").build()
    }

    private fun edit(dir: File, path: String, from: String, to: String) {
        val file = File(dir, path)
        val text = file.readText()
        assertContains(text, from)
        file.writeText(text.replace(from, to))
    }

    /** The test classes a selecting run of `:test` ran, and its output. */
    private fun selected(dir: File, vararg args: String): Pair<Set<String>, String> {
        File(dir, "build/test-results").deleteRecursively()
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *args).build().output
        return ranTests(dir) to output
    }

    private fun assertSelected(dir: File, vararg names: String) {
        val (ran, output) = selected(dir)
        assertEquals(names.mapTo(mutableSetOf()) { "dev.sample.$it" }, ran, output)
    }

    @Test
    fun `an edited Scala test in a directory above its package runs alone`(@TempDir dir: File) {
        val beta = test("BetaTest", "assertTrue(1 + 1 == 2)")
        captured(dir, beta)

        edit(dir, beta.first, "1 + 1 == 2", "2 + 1 == 3")

        assertSelected(dir, "BetaTest")
    }

    @Test
    fun `a new Scala test runs beside the tests an edit reaches, not every test`(@TempDir dir: File) {
        captured(dir)

        val beta = test("BetaTest", "assertTrue(1 + 1 == 2)")
        File(dir, beta.first).writeText(beta.second)

        assertSelected(dir, "BetaTest")
    }

    private val rates = main("Rates", "object Rates { def rate: Int = 2 }\nclass Rates { def own: Int = 3 }")
    private val ratesTests = arrayOf(
        test("ObjectTest", "assertTrue(Rates.rate > 0)"),
        test("CompanionTest", "assertTrue(new Rates().own > 0)"),
    )

    @Test
    fun `a method of an object runs the tests of its file's classes`(@TempDir dir: File) {
        captured(dir, rates, *ratesTests)

        edit(dir, rates.first, "rate: Int = 2", "rate: Int = 4")

        assertSelected(dir, "ObjectTest", "CompanionTest")
    }

    @Test
    fun `a method of an object's companion class runs the tests of its file's classes`(@TempDir dir: File) {
        captured(dir, rates, *ratesTests)

        edit(dir, rates.first, "own: Int = 3", "own: Int = 5")

        assertSelected(dir, "ObjectTest", "CompanionTest")
    }

    @Test
    fun `a trait's method runs the test that reached it through a class`(@TempDir dir: File) {
        val shape = main("Shape", "trait Shape { def sides: Int = 4 }")
        captured(dir, shape, main("Square", "class Square extends Shape"), test("SquareTest", "assertTrue(new Square().sides > 0)"))

        edit(dir, shape.first, "= 4", "= 5")

        assertSelected(dir, "SquareTest")
    }

    @Test
    fun `a class declared in a file of another name runs its own test`(@TempDir dir: File) {
        val pair = main("Pair", "class First { def one: Int = 1 }\nclass Second { def two: Int = 2 }")
        captured(dir, pair, test("SecondTest", "assertTrue(new Second().two > 0)"), test("FirstTest", "assertTrue(new First().one > 0)"))

        edit(dir, pair.first, "two: Int = 2", "two: Int = 3")

        val (ran, output) = selected(dir)
        assertContains(ran, "dev.sample.SecondTest", output)
        assertEquals(false, "dev.sample.AlphaTest" in ran, output)
    }

    @Test
    fun `a package object's function runs the test that called it`(@TempDir dir: File) {
        val shared = "src/main/scala/dev/sample/package.scala" to "package dev\n\npackage object sample {\n  def helper(n: Int): Int = n + 1\n}\n"
        captured(dir, shared, test("HelperTest", "assertTrue(helper(1) > 0)"))

        edit(dir, shared.first, "n + 1", "n + 2")

        assertSelected(dir, "HelperTest")
    }

    /** scalac folds a `final val` with no type into its users, which then hold no reference to it. */
    @Test
    fun `a constant another class copied runs that class's test`(@TempDir dir: File) {
        val limits = main("Limits", "object Limits {\n  final val Max = 7\n  def scale: Int = 1\n}")
        captured(
            dir, limits, main("User", "class User { def max: Int = Limits.Max }"),
            test("UserTest", "assertTrue(new User().max > 0)"), test("LimitsTest", "assertTrue(Limits.scale > 0)"),
        )

        edit(dir, limits.first, "Max = 7", "Max = 8")

        assertSelected(dir, "UserTest", "LimitsTest")
    }

    @Test
    fun `a method the optimizer inlined runs the test of the class it was copied into`(@TempDir dir: File) {
        val fast = main("Fast", "object Fast {\n  @inline final def twice(n: Int): Int = n * 2\n  @noinline def one: Int = 1\n}")
        captured(
            dir, fast, main("Caller", "class Caller { def doubled(n: Int): Int = Fast.twice(n) }"),
            test("CallerTest", "assertTrue(new Caller().doubled(2) == 4)"), test("FastTest", "assertTrue(Fast.one == 1)"),
            script = scalaBuild(
                extra = "tasks.withType<ScalaCompile>().configureEach { scalaCompileOptions.additionalParameters = listOf(\"-opt:inline:dev.**\") }"
            ),
        )

        edit(dir, fast.first, "n * 2", "n + n")

        assertSelected(dir, "CallerTest", "FastTest")
    }

    /** The map names such a read by the file's path, below its package's directory and above it. */
    @Test
    fun `a Scala source a test reads as text runs that test though its classes bear another name`(@TempDir dir: File) {
        val listing = "src/test/scala/unit/dev/sample/Listing.scala" to "package dev.sample\n\nclass Listed { def one: Int = 1 }\n"
        captured(
            dir, listing, test("ListedTest", "assertTrue(new Listed().one > 0)"),
            test(
                "ReadsTest",
                "assertTrue(new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(\"src/test/scala/unit/dev/sample/Listing.scala\"))).contains(\"Listed\"))",
            ),
        )

        edit(dir, listing.first, "one: Int = 1", "one: Int = 2")

        assertSelected(dir, "ListedTest", "ReadsTest")
    }

    /** Scala's sources often leave out the package they all share, which the map's class names then lack. */
    @Test
    fun `a Scala source a test reads as text runs everything when its directories leave out its package`(@TempDir dir: File) {
        val flat = "src/main/scala/Flat.scala" to "package dev.sample\n\nclass Flat { def one: Int = 1 }\n"
        captured(
            dir, flat, test("FlatTest", "assertTrue(new Flat().one > 0)"),
            test("ReadsTest", "assertTrue(new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(\"src/main/scala/Flat.scala\"))).contains(\"Flat\"))"),
        )

        edit(dir, flat.first, "one: Int = 1", "one: Int = 2")

        val (ran, output) = selected(dir)
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.FlatTest", "dev.sample.ReadsTest"), ran, output)
    }

    @Test
    fun `a changed annotated Scala class no test loaded runs everything`(@TempDir dir: File) {
        val unused = main("Unused", "@Deprecated class Unused { def one: Int = 1 }")
        captured(dir, unused, test("BetaTest", "assertTrue(1 + 1 == 2)"))

        edit(dir, unused.first, "one: Int = 1", "one: Int = 2")

        val (ran, output) = selected(dir)
        assertEquals("no-coverage-for-changed", decisionNotes(dir)["full-run-kind"], output)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ran, output)
    }

    @Test
    fun `a deleted Scala source runs everything`(@TempDir dir: File) {
        val unused = main("Unused", "class Unused { def one: Int = 1 }")
        captured(dir, unused, test("BetaTest", "assertTrue(1 + 1 == 2)"))

        File(dir, unused.first).delete()

        val (ran, output) = selected(dir)
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ran, output)
    }

    /** Scala 3 writes a `.tasty` file beside each class, which moves with it. */
    @Test
    fun `an edited Scala 3 method runs the test that executed it`(@TempDir dir: File) {
        captured(dir, test("BetaTest", "assertTrue(1 + 1 == 2)"), script = scalaBuild(library = "org.scala-lang:scala3-library_3:3.7.4"))

        edit(dir, alpha.first, "n * 2", "n + n")

        assertSelected(dir, "AlphaTest")
    }

    private val junit = """
        repositories { mavenCentral() }
        dependencies {
            testImplementation(platform("org.junit:junit-bom:5.11.4"))
            testImplementation("org.junit.jupiter:junit-jupiter")
            testRuntimeOnly("org.junit.platform:junit-platform-launcher")
        }
        tasks.test { useJUnitPlatform() }
    """.trimIndent()

    private val scalaModule = """
        plugins { scala; jacoco; id("io.github.zeuspizza.yoriwake") }
        $junit
        dependencies { implementation("org.scala-lang:scala-library:2.13.18") }
    """.trimIndent()

    private fun thing(module: String) = "$module/src/main/java/dev/$module/Thing.java" to
        "package dev.$module;\npublic class Thing { public int n() { return 1; } }\n"

    private fun javaTest(module: String, name: String, body: String) = "$module/src/test/java/dev/$module/$name.java" to """
        package dev.$module;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        class $name { @Test void passes() throws Exception { $body } }
    """.trimIndent() + "\n"

    private fun modules(dir: File, vararg files: Pair<String, String>) {
        build(dir, *files)
        File(dir, "settings.gradle.kts").writeText(
            "rootProject.name = \"multi\"\ninclude(" +
                files.map { it.first }.filter { it.endsWith("/build.gradle.kts") }.joinToString { "\"${it.substringBefore('/')}\"" } + ")\n"
        )
        committed(dir)
    }

    private fun ranIn(dir: File, module: String): Set<String> = ranTests(File(dir, module))

    private val thingTest = javaTest("alpha", "ThingTest", "assertEquals(1, new Thing().n());")
    private val betaTest = "beta/src/test/scala/unit/dev/beta/BetaTest.scala" to "package dev.beta\n\nclass BetaTest { def one: Int = 1 }\n"
    private val gammaSpec = "gamma/src/test/groovy/dev/gamma/GammaSpec.groovy" to "package dev.gamma\n\nclass GammaSpec { int one() { 1 } }\n"

    /** `alpha`, which reaches neither the Scala `beta` nor the Groovy `gamma`; the root script names both. */
    private fun unreached(dir: File, alphaTest: Pair<String, String> = thingTest) {
        modules(
            dir,
            "build.gradle.kts" to "// Reports for :beta and :gamma.\nlistOf(\":beta\", \":gamma\").forEach { project(it) { description = \"tested with \$it\" } }\n",
            "alpha/build.gradle.kts" to "plugins { java; jacoco; id(\"io.github.zeuspizza.yoriwake\") }\n$junit",
            "beta/build.gradle.kts" to scalaModule,
            "gamma/build.gradle.kts" to "plugins { groovy; jacoco; id(\"io.github.zeuspizza.yoriwake\") }\n$junit",
            thing("alpha"), thing("beta"), thing("gamma"), alphaTest, betaTest, gammaSpec,
        )
        runner(dir, ":alpha:test").build()
    }

    private fun selectAlpha(dir: File, vararg args: String): String {
        File(dir, "alpha/build/test-results").deleteRecursively()
        return runner(dir, ":alpha:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *args).build().output
    }

    @Test
    fun `another project's Scala and Groovy tests are no change for a task that does not reach it`(@TempDir dir: File) {
        unreached(dir)
        edit(dir, betaTest.first, "= 1", "= 2")
        edit(dir, gammaSpec.first, "{ 1 }", "{ 2 }")

        val output = selectAlpha(dir)

        assertEquals(emptySet(), ranIn(dir, "alpha"), output)
        assertContains(output, "2 in modules that are not on this task's classpath")
    }

    @Test
    fun `under otherModulesStrict another project's Scala test counts`(@TempDir dir: File) {
        unreached(dir)
        edit(dir, betaTest.first, "= 1", "= 2")

        val output = selectAlpha(dir, "-Pyoriwake.otherModulesStrict")

        assertEquals(setOf("dev.alpha.ThingTest"), ranIn(dir, "alpha"), output)
    }

    @Test
    fun `another project's Scala source a test reads by a written path runs that test`(@TempDir dir: File) {
        unreached(
            dir,
            javaTest(
                "alpha", "ReadsTest",
                "assertTrue(java.nio.file.Files.readString(java.nio.file.Path.of(\"../beta/src/test/scala/unit/dev/beta/BetaTest.scala\")).contains(\"BetaTest\"));",
            ),
        )
        edit(dir, betaTest.first, "= 1", "= 2")

        val output = selectAlpha(dir)

        assertEquals(setOf("dev.alpha.ReadsTest"), ranIn(dir, "alpha"), output)
    }

    /**
     * No source set holds them, so no class stands for them, and their modules are off the task's classpath.
     * The proto's path is joined from single names, which no class shows: only the recorded read holds it.
     */
    @Test
    fun `another project's Scala script or proto file outside its source sets runs the test that reads it`(@TempDir dir: File) {
        val script = "beta/tools/gen.scala" to "object gen { val version = 1 }\n"
        val proto = "delta/api/order.proto" to "message Order { int32 id = 1; }\n"
        val unread = "gamma/tools/other.scala" to "object other { val version = 1 }\n"
        fun reads(name: String, path: String) =
            javaTest("alpha", name, "assertTrue(java.nio.file.Files.readString(java.nio.file.Path.of($path)).length() > 0);")
        modules(
            dir,
            "alpha/build.gradle.kts" to "plugins { java; jacoco; id(\"io.github.zeuspizza.yoriwake\") }\n$junit",
            "beta/build.gradle.kts" to scalaModule,
            "gamma/build.gradle.kts" to scalaModule,
            "delta/build.gradle.kts" to "plugins { java }\n",
            thing("alpha"), thing("beta"), thing("gamma"), thingTest, script, proto, unread,
            reads("ReadsScriptTest", "\"../${script.first}\""),
            reads("ReadsProtoTest", "\"..\", " + proto.first.split('/').joinToString { "\"$it\"" }),
        )
        runner(dir, ":alpha:test").build()

        edit(dir, unread.first, "= 1", "= 2")
        val without = selectAlpha(dir)
        assertEquals(emptySet(), ranIn(dir, "alpha"), without)
        File(dir, unread.first).writeText(unread.second)

        for ((file, reader) in listOf(script to "ReadsScriptTest", proto to "ReadsProtoTest")) {
            edit(dir, file.first, "= 1", "= 2")
            val output = selectAlpha(dir)
            assertContains(ranIn(dir, "alpha"), "dev.alpha.$reader", output)
            File(dir, file.first).writeText(file.second)
        }
    }

    /** The test holds no path of two segments, which is all a class can show; the map holds the read. */
    @Test
    fun `another project's Scala source a test reads by a path joined from single names runs that test`(@TempDir dir: File) {
        val names = betaTest.first.split('/').joinToString { "\"$it\"" }
        unreached(
            dir,
            javaTest(
                "alpha", "ReadsTest",
                "assertTrue(java.nio.file.Files.readString(java.nio.file.Path.of(\"..\", $names)).contains(\"BetaTest\"));",
            ),
        )
        edit(dir, betaTest.first, "= 1", "= 2")

        val output = selectAlpha(dir)

        assertEquals(setOf("dev.alpha.ReadsTest"), ranIn(dir, "alpha"), output)
    }

    @Test
    fun `a reached project's Scala test is no change for a task that cannot load it`(@TempDir dir: File) {
        modules(
            dir,
            "alpha/build.gradle.kts" to
                "plugins { java; jacoco; id(\"io.github.zeuspizza.yoriwake\") }\n$junit\ndependencies { implementation(project(\":beta\")) }",
            "beta/build.gradle.kts" to scalaModule,
            thing("alpha"), thing("beta"), betaTest,
            javaTest("alpha", "ThingTest", "assertEquals(1, new dev.beta.Thing().n());"),
        )
        runner(dir, ":alpha:test").build()
        edit(dir, betaTest.first, "= 1", "= 2")
        // In a build of its own: `:alpha:test` does not depend on it, so one build could race it.
        runner(dir, ":beta:testClasses").build()

        val output = selectAlpha(dir)

        assertEquals(emptySet(), ranIn(dir, "alpha"), output)
        assertContains(output, "1 compiled to classes no entry of this task's classpath carries")
    }
}
