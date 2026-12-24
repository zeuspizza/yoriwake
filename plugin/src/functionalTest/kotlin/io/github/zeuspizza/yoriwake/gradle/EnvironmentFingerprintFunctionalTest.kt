package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A map recorded in another environment, or with none recorded, does not select: the run runs every
 * test, says what differs, and records the map again, so the next run selects.
 */
class EnvironmentFingerprintFunctionalTest : FunctionalTestSupport() {

    private val both = setOf("dev.sample.AModeTest", "dev.sample.AlphaTest", "dev.sample.BetaTest")

    // The feature flag reaches the test JVM as a system property; the fixture path holds the
    // checkout's own directory.
    private val buildScript = minimalBuild + """

        tasks.test {
            systemProperty("feature.x", providers.gradleProperty("feature").getOrElse("on"))
            systemProperty("fixtures", layout.projectDirectory.dir("src/test/resources").asFile.absolutePath)
            providers.gradleProperty("jvm").orNull?.let { executable = it }
            providers.gradleProperty("build").orNull?.let { systemProperty("build.number", it) }
            providers.gradleProperty("agent").orNull?.let { systemProperty("agent", "${'$'}it (${'$'}{System.getProperty("os.version")})") }
            providers.gradleProperty("args").orNull?.let { jvmArgs("@" + it) }
            providers.gradleProperty("options").orNull?.let { jvmArgs("-XX:VMOptionsFile=" + it) }
            providers.gradleProperty("parallel").orNull?.let { systemProperty("junit.jupiter.execution.parallel.enabled", "true") }
            providers.gradleProperty("heap").orNull?.let { maxHeapSize = it }
        }
        providers.gradleProperty("late").orNull?.let { late -> tasks.test { doFirst { this as Test; systemProperty("mode", late); systemProperty("api.token", "hunter-" + late); environment("LATE_MODE", late) } } }
        yoriwake {
            providers.gradleProperty("include").orNull?.let { environmentInclude.add(it) }
            providers.gradleProperty("ignore").orNull?.let { systemPropertyIgnore.add(it) }
            providers.gradleProperty("secret").orNull?.let { secretNames.add(it) }
        }
        tasks.withType<JavaCompile>().configureEach { options.release.set(11) }
    """.trimIndent()

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    private fun fingerprints(dir: File) = File(mapDir(dir), AgentContract.ENVIRONMENT_FINGERPRINTS_FILE)

    /** The map's one recorded fingerprint, with [component] set to [value], written as a capture would. */
    private fun rewriteRecorded(dir: File, component: String, value: String) {
        val mapDir = mapDir(dir)
        val rows = File(mapDir, AgentContract.ENVIRONMENT_FILE).readLines().filter(String::isNotBlank).map(Tsv::split)
        val block = fingerprints(dir).readLines().filter(String::isNotBlank).map(Tsv::split)
            .associate { it[1] to it[2] }
        assertTrue(component in block, "no $component recorded: $block")
        EnvironmentFingerprint.write(mapDir, emptyList(), rows.map { it[0] }, block + (component to value))
    }

    /**
     * A committed two-class sample whose map was recorded under [arguments], then a change to Beta:
     * BetaTest runs last by name, so a run that narrows runs it alone.
     */
    private fun recorded(dir: File, vararg arguments: String, environment: Map<String, String> = System.getenv()) {
        dir.mkdirs()
        build(dir, "build.gradle.kts" to buildScript, oneClass, secondClass, oneTest, secondTest, classOrderByName, modeTest)
        committed(dir)
        runner(dir, "test", *arguments).withEnvironment(environment).build()
        changeBeta(dir)
    }

    /** Another change to Beta, so the next run executes rather than finding the task up to date. */
    private fun changeBetaAgain(dir: File) {
        File(dir, "src/main/java/dev/sample/Beta.java").writeText(
            "package dev.sample;\npublic class Beta { public int thrice(int n) { return 3 * n; } }\n"
        )
    }

    private val narrowed = setOf("dev.sample.BetaTest")

    // Runs first by name, so a change to Beta never selects it; reads a variable and a property by name.
    private val modeTest = "src/test/java/dev/sample/AModeTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        class AModeTest {
            @Test void readsTheMode() {
                System.getenv("DB_MODE"); System.getenv(); Integer.getInteger("db.pool"); new Alpha().twice(1);
            }
        }
    """.trimIndent()

    private fun refusalLine(output: String) = output.lines().single { "differs from the one the map was recorded in" in it }

    /** Another build of [version]'s release, as a vendor's patch respin names it: 21.0.8+9-LTS becomes 21.0.8.1+10-LTS. */
    private fun rebuildOf(version: String): String {
        val v = Runtime.Version.parse(version)
        val patch = v.version().getOrElse(3) { 0 } + 1
        val build = v.build().orElse(0) + 1
        return "${v.feature()}.${v.interim()}.${v.update()}.$patch+$build" + v.optional().map { "-$it" }.orElse("")
    }

    @Test
    fun `the same environment narrows as before`(@TempDir dir: File) {
        recorded(dir)
        assertTrue(fingerprints(dir).isFile, "the capture recorded no fingerprint")

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(narrowed, ranTests(dir), output)
        assertFalse("environment" in output, output)
    }

    @Test
    fun `a map recorded on another JDK runs everything, names both, and records this one`(@TempDir dir: File) {
        recorded(dir)
        val real = fingerprints(dir).readLines().map(Tsv::split).single { it[1] == "jdk.version" }[2]
        rewriteRecorded(dir, "jdk.version", "17.0.9+9")

        val explained = runner(dir, "yoriwakeExplainTest").build().output
        assertContains(explained, "would run everything: the test JVM's environment differs")
        assertContains(File(mapDir(dir), YoriwakePlugin.EXPLANATION_FILE).readText(), "\"environment-changed\"")

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(both, ranTests(dir), output)
        val notes = decisionNotes(dir)
        assertEquals("environment-changed", notes["refusal-kind"], output)
        val reason = assertNotNull(notes["full-run-reason"])
        assertContains(reason, "jdk.version was 17.0.9+9")
        assertContains(reason, "is $real now")
        assertContains(refusalLine(output), "jdk.version")
        assertTrue(fingerprints(dir).readLines().any { it.endsWith("jdk.version\t$real") }, "the map was not recorded again")

        changeBetaAgain(dir)
        val next = runner(dir, "test", "-Pyoriwake.select").build().output
        assertEquals(null, decisionNotes(dir)["refusal-kind"], next)
        assertEquals(narrowed, ranTests(dir), next)
    }

    @Test
    fun `a machine whose architecture nobody could name narrows, with the settings at their default and with strict`(@TempDir root: File) {
        // A -D on the command line sets the daemon's own property for that build.
        for (arguments in listOf(arrayOf("-Dos.arch=unknown"), arrayOf("-Dos.arch=unknown", "-Pyoriwake.doFirstEnvironmentStrict"))) {
            val dir = File(root, "with${arguments.size}")
            recorded(dir, *arguments)
            assertContains(fingerprints(dir).readText(), "\tos.arch\tunknown")
            val output = runner(dir, "test", "-Pyoriwake.select", *arguments).build().output
            assertEquals(null, decisionNotes(dir)["refusal-kind"], output)
            assertEquals(narrowed, ranTests(dir), output)
        }
    }

    @Test
    fun `a map recorded on a rebuild of the same JDK release narrows`(@TempDir dir: File) {
        recorded(dir)
        val real = fingerprints(dir).readLines().map(Tsv::split).single { it[1] == "jdk.version" }[2]
        rewriteRecorded(dir, "jdk.version", rebuildOf(real))

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(null, decisionNotes(dir)["refusal-kind"], output)
        assertEquals(narrowed, ranTests(dir), output)
    }

    @Test
    fun `a selecting run on another installed JDK runs everything`(@TempDir dir: File) {
        val other = anotherJdk()
        assumeTrue(other != null, "no second JDK of another version is installed")
        recorded(dir, "-Pjvm=${launcher(File(System.getProperty("java.home"))).absolutePath}")

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pjvm=${launcher(other!!).absolutePath}").build().output

        assertEquals(both, ranTests(dir), output)
        assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"], output)
        assertContains(refusalLine(output), "jdk.version")
    }

    @Test
    fun `another value of a system property runs everything, and no value is printed or stored`(@TempDir dir: File) {
        recorded(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pfeature=off").build().output

        assertEquals(both, ranTests(dir), output)
        assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"], output)
        val line = refusalLine(output)
        assertContains(line, "sys:feature.x")
        assertContains(line, "systemPropertyIgnore leaves out a property that differs between builds or checkouts")
        assertFalse(Regex("""\b(on|off)\b""").containsMatchIn(line), line)
        // Recorded again with the new value, and neither value is a field of any map file.
        val fields = mapDir(dir).walk().filter(File::isFile)
            .flatMap { file -> runCatching { file.readLines() }.getOrDefault(emptyList()).flatMap { it.split('\t') } }
            .toSet()
        assertFalse("on" in fields || "off" in fields, "a value was written to the map")

        changeBetaAgain(dir)
        val again = runner(dir, "test", "-Pyoriwake.select", "-Pfeature=off").build().output
        assertEquals(null, decisionNotes(dir)["refusal-kind"], again)
        assertEquals(narrowed, ranTests(dir), again)
    }

    @Test
    fun `another value of a system property from a JVM argument file runs everything`(@TempDir root: File) {
        // Outside the checkout, so editing it changes no path of the change set.
        val args = File(root, "args/test.args").apply { parentFile.mkdirs() }
        args.writeText("# the test JVM's options\n-Dfrom.file=one\n")
        val dir = File(root, "project")
        recorded(dir, "-Pargs=${args.absolutePath}")
        args.writeText("# the test JVM's options\n-Dfrom.file=two\n")

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pargs=${args.absolutePath}").build().output

        assertEquals(both, ranTests(dir), output)
        assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"], output)
        assertContains(refusalLine(output), "sys:from.file")
    }

    @Test
    fun `another value of a system property from a VM options file runs everything`(@TempDir root: File) {
        // Outside the checkout, so editing it changes no path of the change set.
        val options = File(root, "options/test.options").apply { parentFile.mkdirs() }
        options.writeText("-Dfrom.options=one\n")
        val dir = File(root, "project")
        recorded(dir, "-Poptions=${options.absolutePath}")
        options.writeText("-Dfrom.options=two\n")

        val output = runner(dir, "test", "-Pyoriwake.select", "-Poptions=${options.absolutePath}").build().output

        assertEquals(both, ranTests(dir), output)
        assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"], output)
        assertContains(refusalLine(output), "sys:from.options")
    }

    @Test
    fun `under jvmArgumentsStrict another heap size runs everything, and the same options narrow`(@TempDir dir: File) {
        val strict = "-Pyoriwake.jvmArgumentsStrict"
        // Two CI runs: whatever names the run itself is no option of the test JVM.
        recorded(dir, strict, "-Pheap=256m", environment = System.getenv() + ("GITHUB_RUN_ID" to "1"))
        val same = runner(dir, "test", "-Pyoriwake.select", strict, "-Pheap=256m")
            .withEnvironment(System.getenv() + ("GITHUB_RUN_ID" to "2")).build().output
        assertEquals(narrowed, ranTests(dir), same)

        changeBetaAgain(dir)
        val unset = runner(dir, "test", "-Pyoriwake.select", "-Pheap=320m").build().output
        assertEquals(narrowed, ranTests(dir), unset)

        File(dir, "src/main/java/dev/sample/Beta.java").appendText("// again\n")
        val other = runner(dir, "test", "-Pyoriwake.select", strict, "-Pheap=320m").build().output
        assertEquals(both, ranTests(dir), other)
        assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"], other)
        assertContains(refusalLine(other), "jvm:arguments has another value")
        assertFalse("320m" in refusalLine(other), other)
    }

    @Test
    fun `no setting puts a value of the build's environment in the configuration cache or the map`(@TempDir root: File) {
        val settings = listOf("jvmArgumentsStrict", "environmentReadsStrict", "doFirstEnvironmentStrict").map { "-Pyoriwake.$it" }
        val values = mapOf(
            "PLANTED_VALUE" to "planted-unread", "DB_MODE" to "planted-read", "JAVA_TOOL_OPTIONS" to "-Dapi.token=planted-option",
            "LATE_SECRET" to "planted-late",
        )
        val build = buildScript + """

            tasks.test {
                systemProperty("control", "planted-control")
                doFirst { this as Test; environment("LATE_TOKEN", System.getenv("LATE_SECRET")); systemProperty("late.token", System.getenv("LATE_SECRET")) }
            }
        """.trimIndent()
        /** The planted values in the cache after the recording, and after a selecting run too. */
        fun found(name: String, arguments: List<String>): List<Set<String>> {
            val dir = File(root, name).apply { mkdirs() }
            build(dir, "build.gradle.kts" to build, oneClass, secondClass, oneTest, secondTest, classOrderByName, modeTest)
            committed(dir)
            // Entries are encrypted by default, so nothing in one could be found. Gradle 9 renamed the switch.
            val cached = arguments + listOf(
                "--configuration-cache", "-Dorg.gradle.configuration-cache.internal.encryption=false",
                "-Dorg.gradle.internal.configuration-cache.encryption=false",
            )
            // Without the last letter, on which the cache marks where a string ends.
            fun stored() = File(dir, ".gradle/configuration-cache").walk().filter(File::isFile)
                .flatMap { Regex("planted-(contro|unrea|rea|optio|lat)").findAll(it.readText(Charsets.ISO_8859_1)) }.map { it.value }.toSet()
            runner(dir, "test", *cached.toTypedArray()).withEnvironment(System.getenv() + values).build()
            val recorded = stored()
            changeBeta(dir)
            runner(dir, "test", "-Pyoriwake.select", *cached.toTypedArray()).withEnvironment(System.getenv() + values).build()
            val map = File(dir, ".gradle/yoriwake").walk().filter(File::isFile).joinToString { it.readText(Charsets.ISO_8859_1) }
            assertFalse("planted-" in map, "a planted value is beside the map")
            return listOf(recorded, stored())
        }

        val without = found("without", emptyList())
        // Also the proof that the search sees what the cache holds: Gradle keeps a property the build script sets.
        assertEquals(setOf("planted-contro"), without.first())
        assertEquals(without, found("with", settings))
    }

    @Test
    fun `turning on a setting that adds to the environment records an up-to-date suite again`(@TempDir dir: File) {
        val untold = System.getenv() - "TZ"
        recorded(dir, environment = untold)
        for ((setting, component) in listOf(
            "jvmArgumentsStrict" to "jvm:arguments", "zoneAndLocaleStrict" to "tz.zone",
            "environmentReadsStrict" to "environment-reads", "doFirstEnvironmentStrict" to "dofirst-environment",
        )) {
            assertFalse("\t$component\t" in fingerprints(dir).readText(), setting)
            runner(dir, "test", "-Pyoriwake.$setting").withEnvironment(untold).build()
            assertContains(fingerprints(dir).readText(), "\t$component\t")
        }
    }

    @Test
    fun `under doFirstEnvironmentStrict a run that records says it does`(@TempDir dir: File) {
        val strict = "-Pyoriwake.doFirstEnvironmentStrict"
        recorded(dir, strict, "-Plate=a")

        val observed = runner(dir, "test", "-Pyoriwake.observe", strict, "-Plate=b").build().output

        assertContains(observed, "This run records the map again")
        assertFalse("does not record the map again" in observed, observed)
        changeBetaAgain(dir)
        val next = runner(dir, "test", "-Pyoriwake.select", strict, "-Plate=b").build().output
        assertEquals(narrowed, ranTests(dir), next)
    }

    @Test
    fun `a variable a doFirst action sets and a launcher listener reads runs everything once it differs`(@TempDir dir: File) {
        val strict = arrayOf("-Pyoriwake.doFirstEnvironmentStrict", "-Pyoriwake.environmentReadsStrict")
        val build = buildScript + "\ndependencies { testImplementation(\"org.junit.platform:junit-platform-launcher\") }\n"
        build(
            dir, "build.gradle.kts" to build, oneClass, secondClass, oneTest, secondTest, classOrderByName, modeTest,
            "src/test/resources/META-INF/services/org.junit.platform.launcher.LauncherSessionListener" to "dev.sample.ReadsTheMode\n",
            // Read before the test plan starts, as a fixture the whole run shares does.
            "src/test/java/dev/sample/ReadsTheMode.java" to """
                package dev.sample;
                public class ReadsTheMode implements org.junit.platform.launcher.LauncherSessionListener {
                    @Override public void launcherSessionOpened(org.junit.platform.launcher.LauncherSession session) { System.getenv("LATE_MODE"); }
                }
            """.trimIndent(),
        )
        committed(dir)
        runner(dir, "test", *strict, "-Plate=a").build()
        assertContains(File(mapDir(dir), AgentContract.ENV_READS_FILE).readLines(), "LATE_MODE")
        assertContains(fingerprints(dir).readText(), "dofirst:env:LATE_MODE")
        changeBeta(dir)
        val same = runner(dir, "test", "-Pyoriwake.select", *strict, "-Plate=a", "-Pignore=mode").build().output
        assertEquals(null, decisionNotes(dir)["refusal-kind"], same)

        changeBetaAgain(dir)
        val other = runner(dir, "test", "-Pyoriwake.select", *strict, "-Plate=b", "-Pignore=mode").build().output
        assertEquals(both, ranTests(dir), other)
        assertContains(refusalLine(other), "env:LATE_MODE has another value")
    }

    @Test
    fun `under zoneAndLocaleStrict a map from another time zone runs everything, one from this narrows`(@TempDir dir: File) {
        val strict = "-Pyoriwake.zoneAndLocaleStrict"
        val untold = System.getenv() - "TZ"
        recorded(dir, strict, environment = untold)
        // The build's own JVM in another zone, which the test JVM is not told, is no change.
        val same = runner(dir, "test", "-Pyoriwake.select", strict, "-Duser.timezone=Asia/Tokyo").withEnvironment(untold).build().output
        assertEquals(narrowed, ranTests(dir), same)

        rewriteRecorded(dir, "tz.zone", "Antarctica/Troll")
        changeBetaAgain(dir)
        val unset = runner(dir, "test", "-Pyoriwake.select").withEnvironment(untold).build().output
        assertEquals(narrowed, ranTests(dir), unset)

        rewriteRecorded(dir, "tz.zone", "Antarctica/Troll")
        File(dir, "src/main/java/dev/sample/Beta.java").appendText("// again\n")
        val other = runner(dir, "test", "-Pyoriwake.select", strict).withEnvironment(untold).build().output
        assertEquals(both, ranTests(dir), other)
        assertContains(refusalLine(other), "tz.zone was Antarctica/Troll when the map was recorded")
    }

    @Test
    fun `under environmentReadsStrict a variable a test reads runs everything once it differs, and a run's own variables do not`(@TempDir dir: File) {
        val strict = arrayOf("-Pyoriwake.environmentReadsStrict", "--configuration-cache")
        // Read by no test: a value that must be nowhere beside the map, whatever its name.
        fun ci(mode: String, run: String) = System.getenv() + mapOf(
            "DB_MODE" to mode, "GITHUB_RUN_ID" to run, "GITHUB_REF" to "refs/pull/$run/merge", "PLANTED_VALUE" to "planted-hunter2",
        )
        recorded(dir, *strict, environment = ci("a", "1"))
        assertContains(fingerprints(dir).readText(), "env:DB_MODE")

        val same = runner(dir, "test", "-Pyoriwake.select", *strict).withEnvironment(ci("a", "2")).build().output
        assertEquals(narrowed, ranTests(dir), same)
        val stored = File(dir, ".gradle/yoriwake").walk().filter(File::isFile).joinToString("\n") { it.readText(Charsets.ISO_8859_1) }
        assertFalse("PLANTED_VALUE" in stored || "planted" in stored, "the map holds a variable no test read")

        changeBetaAgain(dir)
        val unset = runner(dir, "test", "-Pyoriwake.select").withEnvironment(ci("b", "3")).build().output
        assertEquals(narrowed, ranTests(dir), unset)

        File(dir, "src/main/java/dev/sample/Beta.java").appendText("// again\n")
        val other = runner(dir, "test", "-Pyoriwake.select", *strict).withEnvironment(ci("b", "4")).build().output
        assertEquals(both, ranTests(dir), other)
        assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"], other)
        assertContains(refusalLine(other), "env:DB_MODE")

        // Recorded again by that run.
        File(dir, "src/main/java/dev/sample/Beta.java").writeText(
            "package dev.sample;\npublic class Beta { public int thrice(int n) { return n + 2 * n; } }\n"
        )
        val next = runner(dir, "test", "-Pyoriwake.select", *strict).withEnvironment(ci("b", "5")).build().output
        assertEquals(narrowed, ranTests(dir), next)
    }

    @Test
    fun `a narrowed run is up to date, or from the build cache, only while the environment compares equal`(@TempDir root: File) {
        val untold = System.getenv() - "TZ" - "JAVA_TOOL_OPTIONS"
        for ((flag, variable) in listOf(
            null to "TZ", "-Pinclude=DB_*" to "DB_MODE", "-Pyoriwake.environmentReadsStrict" to "DB_MODE",
            "-Pyoriwake.jvmArgumentsStrict" to "JAVA_TOOL_OPTIONS", "-Pyoriwake.zoneAndLocaleStrict" to "TZ",
        )) {
            val shape = "$variable under $flag"
            val dir = File(root, "${flag?.filter(Char::isLetter)}")
            // Unset at first under the strict setting, which then compares the machine's zone.
            fun given(first: Boolean) = when (variable) {
                "TZ" -> if (first && flag != null) untold else untold + ("TZ" to if (first) "UTC" else "Asia/Tokyo")
                "DB_MODE" -> untold + ("DB_MODE" to "$first")
                else -> untold + ("JAVA_TOOL_OPTIONS" to if (first) "-Xss1m" else "-Xss2m")
            }
            fun select(first: Boolean, vararg tasks: String) =
                runner(dir, *tasks, "test", "-Pyoriwake.select", "--build-cache", *listOfNotNull(flag).toTypedArray()).withEnvironment(given(first)).build()
            recorded(dir, *listOfNotNull(flag).toTypedArray(), environment = given(true))
            val narrow = select(true).output
            assertEquals(narrowed, ranTests(dir), "$shape\n$narrow")
            assertEquals(TaskOutcome.UP_TO_DATE, select(true).task(":test")?.outcome, shape)
            assertEquals(TaskOutcome.FROM_CACHE, select(true, "clean").task(":test")?.outcome, shape)

            val other = select(false)

            assertEquals(TaskOutcome.SUCCESS, other.task(":test")?.outcome, "$shape\n${other.output}")
            assertEquals(both, ranTests(dir), "$shape\n${other.output}")
            assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"], shape)
        }
        // What an action sets is known only once it ran: a task with one runs, and one without is up to date.
        val dir = File(root, "actions")
        val strict = "-Pyoriwake.doFirstEnvironmentStrict"
        fun select(vararg late: String) = runner(dir, "test", "-Pyoriwake.select", strict, *late).build()
        recorded(dir, strict, "-Plate=a")
        select("-Plate=a")
        assertEquals(narrowed, ranTests(dir))
        val other = select("-Plate=b")
        assertEquals(TaskOutcome.SUCCESS, other.task(":test")?.outcome, other.output)
        assertEquals(both, ranTests(dir), other.output)
        val without = File(root, "none")
        recorded(without, strict)
        assertEquals(
            listOf(TaskOutcome.SUCCESS, TaskOutcome.UP_TO_DATE),
            List(2) { runner(without, "test", "-Pyoriwake.select", strict).build().task(":test")?.outcome },
        )
    }

    @Test
    fun `under doFirstEnvironmentStrict a value a doFirst action sets runs everything once it differs, and narrows while it does not`(@TempDir dir: File) {
        val strict = "-Pyoriwake.doFirstEnvironmentStrict"
        recorded(dir, strict, "-Plate=a", "--configuration-cache")
        assertContains(fingerprints(dir).readText(), "dofirst:sys:api.token\tset")
        val same = runner(dir, "test", "-Pyoriwake.select", strict, "-Plate=a", "--configuration-cache").build().output
        assertEquals(narrowed, ranTests(dir), same)

        changeBetaAgain(dir)
        val unset = runner(dir, "test", "-Pyoriwake.select", "-Plate=b").build().output
        assertEquals(narrowed, ranTests(dir), unset)

        File(dir, "src/main/java/dev/sample/Beta.java").appendText("// again\n")
        val other = runner(dir, "test", "-Pyoriwake.select", strict, "-Plate=b", "--configuration-cache").build().output
        assertEquals(both, ranTests(dir), other)
        assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"], other)
        assertContains(refusalLine(other), "sys:mode has another value")
        assertContains(refusalLine(other), "one without -Pyoriwake.select does")
        val kept = File(dir, ".gradle/yoriwake").walk().filter(File::isFile).joinToString("\n") { it.readText(Charsets.ISO_8859_1) }
        assertFalse("hunter-" in other || "hunter-" in kept, other)

        // Turned on over a map recorded without it, the first run is refused where it records again.
        val fresh = File(dir, "fresh")
        recorded(fresh, "-Plate=a")
        val first = runner(fresh, "test", "-Pyoriwake.select", strict, "-Plate=a").build().output
        assertContains(refusalLine(first), "doFirstEnvironmentStrict is set now")
        assertContains(first, "secret (api.token) the map holds only whether it is set")
        changeBetaAgain(fresh)
        val second = runner(fresh, "test", "-Pyoriwake.select", strict, "-Plate=a").build().output
        assertEquals(narrowed, ranTests(fresh), second)
    }

    @Test
    fun `under doFirstEnvironmentStrict a recording that turns parallel execution off selects with it on`(@TempDir dir: File) {
        val arguments = arrayOf("-Pyoriwake.doFirstEnvironmentStrict", "-Pyoriwake.recordSequentially", "-Plate=a", "-Pparallel")
        recorded(dir, *arguments)
        val output = runner(dir, "test", "-Pyoriwake.select", *arguments).build().output
        assertFalse("environment differs" in output, output)
        assertEquals(narrowed, ranTests(dir), output)
    }

    @Test
    fun `a map recorded with no fingerprint runs everything once`(@TempDir dir: File) {
        recorded(dir)
        File(mapDir(dir), AgentContract.ENVIRONMENT_FILE).delete()
        fingerprints(dir).delete()

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(both, ranTests(dir), output)
        assertEquals("environment-unrecorded", decisionNotes(dir)["refusal-kind"], output)
        changeBetaAgain(dir)
        val next = runner(dir, "test", "-Pyoriwake.select").build().output
        assertEquals(null, decisionNotes(dir)["refusal-kind"], next)
        assertEquals(narrowed, ranTests(dir), next)
    }

    @Test
    fun `a map restored into another checkout, with other CI run variables, still selects`(@TempDir root: File) {
        val dir = File(root, "recorded")
        val ci = mapOf(
            "GITHUB_RUN_ID" to "1", "GITHUB_SHA" to "a".repeat(40), "GITHUB_REF" to "refs/heads/main",
            "GITHUB_EVENT_NAME" to "push", "GITHUB_HEAD_REF" to "", "BUILD_NUMBER" to "41", "CI_JOB_ID" to "7",
        )
        recorded(dir, environment = System.getenv() + ci)
        val other = File(root, "pull-request")
        // Byte for byte, as the fixture wrote it: this test is about the environment, not line endings.
        git(root, "clone", "-q", "-c", "core.autocrlf=false", dir.absolutePath, other.absolutePath)
        File(dir, ".gradle/yoriwake").copyRecursively(File(other, ".gradle/yoriwake"))
        changeBeta(other)

        val output = runner(other, "test", "-Pyoriwake.select").withEnvironment(
            System.getenv() + mapOf(
                "GITHUB_RUN_ID" to "2", "GITHUB_SHA" to "b".repeat(40), "GITHUB_REF" to "refs/pull/3/merge",
                "GITHUB_EVENT_NAME" to "pull_request", "GITHUB_HEAD_REF" to "feature", "BUILD_NUMBER" to "42",
                "CI_JOB_ID" to "8",
            ),
        ).build().output

        assertFalse("environment" in output, output)
        assertEquals(narrowed, ranTests(other), output)
    }

    @Test
    fun `a map recorded in isolation is left alone, and the console says how to record it`(@TempDir dir: File) {
        recorded(dir, "-Pyoriwake.isolatedCapture")
        rewriteRecorded(dir, "jdk.version", "17.0.9+9")
        val before = fingerprints(dir).readText()

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(both, ranTests(dir), output)
        assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"], output)
        assertContains(output, "-Pyoriwake.isolatedCapture")
        assertEquals(before, fingerprints(dir).readText(), "the selecting run recorded over an isolated map")
    }

    @Test
    fun `a listed variable with another value runs everything`(@TempDir dir: File) {
        recorded(dir, "-Pinclude=DB_MODE", environment = System.getenv() + ("DB_MODE" to "a"))

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pinclude=DB_MODE")
            .withEnvironment(System.getenv() + ("DB_MODE" to "b")).build().output

        assertEquals(both, ranTests(dir), output)
        assertEquals("environment-changed", decisionNotes(dir)["refusal-kind"], output)
        assertContains(refusalLine(output), "env:DB_MODE")
    }

    /** What explain and query say of the map with DB_MODE set to [mode], by an entry stored before unless [first]; the same for both. */
    private fun asked(dir: File, mode: String, first: Boolean, vararg arguments: String): String {
        val answers = listOf("yoriwakeExplainTest", "yoriwakeQuery").map { task ->
            val output = runner(dir, task, "--configuration-cache", *arguments).withEnvironment(System.getenv() + ("DB_MODE" to mode)).build().output
            assertContains(output, "Configuration cache entry ${if (first) "stored" else "reused"}", message = task)
            output
        }
        val refusals = answers.map { output -> output.lines().filter { "would run everything" in it } }
        assertEquals(refusals[0], refusals[1])
        return refusals[0].joinToString()
    }

    @Test
    fun `explain and query answer for a variable as it is now when they reuse an entry, as the selecting run does`(@TempDir root: File) {
        for (setting in listOf("-Pinclude=DB_MODE", "-Pyoriwake.environmentReadsStrict")) {
            val dir = File(root, setting.substringAfterLast('.').substringBefore('='))
            recorded(dir, setting, environment = System.getenv() + ("DB_MODE" to "a"))

            assertEquals("", asked(dir, "a", first = true, setting))
            assertContains(asked(dir, "b", first = false, setting), "env:DB_MODE")
            assertEquals("", asked(dir, "a", first = false, setting))

            val output = runner(dir, "test", "-Pyoriwake.select", setting).withEnvironment(System.getenv() + ("DB_MODE" to "b")).build().output
            assertEquals(both, ranTests(dir), output)
            assertContains(refusalLine(output), "env:DB_MODE")
        }
    }

    @Test
    fun `explain and query answer for what the build makes of a variable now, as the selecting run does`(@TempDir root: File) {
        val setting = "-Pinclude=DB_MODE"
        // Set to what the machine has, and made from it in a read Gradle does not see.
        for ((name, value, differs) in listOf(Triple("same", "\"a\"", false), Triple("derived", "\"\" + environment[\"DB_MODE\"] + \"-db\"", true))) {
            val dir = File(root, name).apply { mkdirs() }
            val build = buildScript + "\ntasks.test { environment(\"DB_MODE\", $value) }\n"
            build(dir, "build.gradle.kts" to build, oneClass, secondClass, oneTest, secondTest, classOrderByName, modeTest)
            committed(dir)
            runner(dir, "test", setting).withEnvironment(System.getenv() + ("DB_MODE" to "a")).build()
            changeBeta(dir)

            assertEquals("", asked(dir, "a", first = true, setting), name)
            // The build touches the environment, so another value stores the entry again.
            assertEquals(differs, "env:DB_MODE" in asked(dir, "b", first = true, setting), name)

            val output = runner(dir, "test", "-Pyoriwake.select", setting).withEnvironment(System.getenv() + ("DB_MODE" to "b")).build().output
            assertEquals(if (differs) both else narrowed, ranTests(dir), output)
        }
    }

    @Test
    fun `explain beside a test task that holds the environment as it was stored is not answered from that entry once a value changes`(@TempDir dir: File) {
        val setting = "-Pinclude=DB_MODE"
        val build = buildScript + "\ntasks.test { environment(\"FEATURE\", \"on\") }\n"
        build(dir, "build.gradle.kts" to build, oneClass, secondClass, oneTest, secondTest, classOrderByName, modeTest)
        committed(dir)
        fun run(mode: String, vararg tasks: String) = runner(dir, *tasks, "--configuration-cache", setting)
            .withEnvironment(System.getenv() + ("DB_MODE" to mode)).build().output
        run("a", "test")
        changeBeta(dir)
        val together = arrayOf("test", "yoriwakeExplainTest", "-Pyoriwake.select")

        assertContains(run("a", *together), "Configuration cache entry stored")
        assertContains(run("a", *together), "Configuration cache entry reused")
        changeBetaAgain(dir)
        val changed = run("b", *together)
        assertContains(changed, "Configuration cache entry stored")
        val refusals = changed.lines().filter { "differs from the one the map was recorded in" in it }
        assertEquals(2, refusals.size, "the run and the explanation do not both say it: $changed")
        refusals.forEach { assertContains(it, "env:DB_MODE") }
        assertEquals(both, ranTests(dir), changed)
    }

    @Test
    fun `the doctor answers for the options and the time zone variables give now, by a reused entry too`(@TempDir dir: File) {
        recorded(dir)
        fun doctor(environment: Map<String, String>) =
            runner(dir, "yoriwakeDoctorTest", "--configuration-cache").withEnvironment(environment).build().output
        val plain = System.getenv() - setOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "TZ")
        val named = "jvmArgumentsStrict closes a gap"

        val without = doctor(plain)
        assertFalse(named in without, without)
        assertContains(without, "zoneAndLocaleStrict closes a gap")
        val with = doctor(plain + mapOf("JAVA_TOOL_OPTIONS" to "-Xshare:auto", "TZ" to "UTC"))
        assertContains(with, "Configuration cache entry reused")
        assertContains(with, named)
        assertFalse("zoneAndLocaleStrict closes a gap" in with, with)
    }

    @Test
    fun `a variable a test reads and nobody listed is not compared, and explain names it`(@TempDir dir: File) {
        recorded(dir, environment = System.getenv() + ("DB_MODE" to "a"))
        // Names only: the variable each test read by name, and a star for the whole environment.
        assertEquals(listOf("*", "DB_MODE"), File(mapDir(dir), AgentContract.ENV_READS_FILE).readLines())

        val explained = runner(dir, "yoriwakeExplainTest").withEnvironment(System.getenv() + ("DB_MODE" to "b")).build().output
        val line = explained.lines().single { "read by the tests and not compared" in it }
        assertContains(line, "DB_MODE")
        assertTrue(explained.lines().any { "a test read the whole environment" in it }, explained)

        val output = runner(dir, "test", "-Pyoriwake.select")
            .withEnvironment(System.getenv() + ("DB_MODE" to "b")).build().output
        assertEquals(narrowed, ranTests(dir), output)
    }

    @Test
    fun `a property a test reads stays in the map when a selecting run records only another test`(@TempDir dir: File) {
        recorded(dir)
        assertContains(assertNotNull(EnvironmentFingerprint.propertyReads(mapDir(dir))), "db.pool")

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(narrowed, ranTests(dir), output)
        assertContains(assertNotNull(EnvironmentFingerprint.propertyReads(mapDir(dir)), "a JVM lost its row"), "db.pool")
    }

    @Test
    fun `an ignored property that changes on every build is no change, and the record says it was left out`(@TempDir dir: File) {
        recorded(dir, "-Pbuild=41", "-Pignore=build.*")

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pbuild=42", "-Pignore=build.*").build().output

        assertEquals(narrowed, ranTests(dir), output)
        assertEquals("build.number", decisionNotes(dir)["fingerprint-ignored"], output)
    }

    @Test
    fun `a property carrying the build's OS version narrows on another kernel, and still differs by the rest`(@TempDir dir: File) {
        // A -D on the command line sets the daemon's own property for that build, as another runner's kernel would.
        recorded(dir, "-Pagent=Tool", "-Dos.version=7.0.0-1018-aws")

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pagent=Tool", "-Dos.version=7.0.0-1020-azure").build().output

        assertEquals(narrowed, ranTests(dir), output)
        assertEquals(null, decisionNotes(dir)["refusal-kind"], output)

        changeBetaAgain(dir)
        val changed = runner(dir, "test", "-Pyoriwake.select", "-Pagent=Tool/2", "-Dos.version=7.0.0-1021-aws").build().output
        assertEquals(both, ranTests(dir), changed)
        assertContains(refusalLine(changed), "sys:agent")
    }

    @Test
    fun `a list entry that matches every name fails the build, naming the property`(@TempDir dir: File) {
        recorded(dir)

        val output = runner(dir, "test", "-Pinclude=*").buildAndFail().output

        assertContains(output, "environmentInclude holds '*'")
    }

    private val key = "0123456789abcdef0123456789abcdef"

    /** This process's environment with [password] in the variable the build lists, and [key] under yoriwake's name. */
    private fun withPassword(password: String?, key: String?) = System.getenv() - "YORIWAKE_FINGERPRINT_KEY" +
        listOfNotNull(password?.let { "SAMPLE_PASSWORD" to it }, key?.let { "YORIWAKE_FINGERPRINT_KEY" to it })

    private fun selecting(dir: File, environment: Map<String, String>, vararg arguments: String): String {
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pinclude=SAMPLE_PASSWORD", *arguments).withEnvironment(environment).build().output
        // Neither is ever printed or kept beside the map.
        val kept = File(dir, ".gradle/yoriwake").walk().filter { it.isFile && it.extension in setOf("tsv", "json", "", "properties") }
            .joinToString("\n") { it.readText() }
        listOf("hunter", key).forEach { value ->
            assertFalse(value in output, "the output shows $value")
            assertFalse(value in kept, "a file beside the map holds $value")
        }
        return output
    }

    @Test
    fun `a secret recorded under a key narrows with that key and runs everything without it`(@TempDir dir: File) {
        recorded(dir, "-Pinclude=SAMPLE_PASSWORD", environment = withPassword("hunter2", key))
        assertContains(fingerprints(dir).readText(), "env:SAMPLE_PASSWORD\thmac:")

        val same = selecting(dir, withPassword("hunter2", key))
        assertEquals(narrowed, ranTests(dir), same)

        changeBetaAgain(dir)
        val keyless = selecting(dir, withPassword("hunter2", null))
        assertEquals(both, ranTests(dir), keyless)
        assertEquals("environment-unrecorded", decisionNotes(dir)["refusal-kind"], keyless)
        assertContains(keyless, "env:SAMPLE_PASSWORD was recorded under YORIWAKE_FINGERPRINT_KEY, which is not set here")
        // That run recorded without a key, and says what the map now holds.
        assertContains(keyless, "whose name looks secret (SAMPLE_PASSWORD)")

        val other = File(dir, "other")
        recorded(other, "-Pinclude=SAMPLE_PASSWORD", environment = withPassword("hunter2", key))
        val rotated = selecting(other, withPassword("hunter2", key.reversed()))
        assertEquals(both, ranTests(other), rotated)
        assertContains(rotated, "which is another key here")
    }

    /** Without a key an unlisted secret is kept in the form every release up to 0.11.0 wrote. */
    @Test
    fun `a map recorded before the key was set still compares the secret, and is kept under the key from the next recording`(@TempDir dir: File) {
        recorded(dir, "-Pinclude=SAMPLE_PASSWORD", environment = withPassword("hunter2", null))
        assertContains(fingerprints(dir).readText(), Regex("env:SAMPLE_PASSWORD\t[0-9a-f]{64}\n"))

        val same = selecting(dir, withPassword("hunter2", key))
        assertEquals(narrowed, ranTests(dir), same)

        changeBetaAgain(dir)
        val changed = selecting(dir, withPassword("hunter3", key))
        assertEquals(both, ranTests(dir), changed)
        assertContains(refusalLine(changed), "env:SAMPLE_PASSWORD")
        assertContains(fingerprints(dir).readText(), "env:SAMPLE_PASSWORD\thmac:")

        changeBeta(dir)
        val again = selecting(dir, withPassword("hunter3", key))
        assertEquals(narrowed, ranTests(dir), again)
    }

    @Test
    fun `a listed secret without a key narrows whatever its value, and runs everything once it is empty`(@TempDir dir: File) {
        val listed = arrayOf("-Psecret=SAMPLE_PASSWORD")
        recorded(dir, "-Pinclude=SAMPLE_PASSWORD", *listed, environment = withPassword("hunter2", null))
        assertContains(fingerprints(dir).readText(), "env:SAMPLE_PASSWORD\tset")

        val changed = selecting(dir, withPassword("hunter3", null), *listed)
        assertEquals(narrowed, ranTests(dir), changed)

        changeBetaAgain(dir)
        val empty = selecting(dir, withPassword("", null), *listed)
        assertEquals(both, ranTests(dir), empty)
        assertContains(refusalLine(empty), "env:SAMPLE_PASSWORD")

        // Unset is told apart from the empty value that run recorded.
        changeBetaAgain(dir)
        File(dir, "src/main/java/dev/sample/Beta.java").appendText("// again\n")
        val unset = selecting(dir, withPassword(null, null), *listed)
        assertEquals(both, ranTests(dir), unset)
    }

    @Test
    fun `a key short enough to guess fails the test task and the explanation without being shown`(@TempDir dir: File) {
        recorded(dir)
        for (arguments in listOf(listOf("test"), listOf("test", "-Pyoriwake.select"), listOf("yoriwakeExplainTest"))) {
            val output = runner(dir, *arguments.toTypedArray()).withEnvironment(withPassword(null, "too-short-key")).buildAndFail().output
            assertContains(output, "YORIWAKE_FINGERPRINT_KEY is shorter than 32 characters")
            assertFalse("too-short-key" in output, output)
        }
    }

    /** The JDK's launcher: Windows names it java.exe, and a missing executable fails the build. */
    private fun launcher(home: File): File =
        File(home, "bin/java.exe").takeIf { it.isFile } ?: File(home, "bin/java")

    /** An installed JDK of another major version that can run Java 11 classes, or null. */
    private fun anotherJdk(): File? {
        val current = File(System.getProperty("java.home")).canonicalFile
        val feature = { home: File ->
            runCatching {
                File(home, "release").readLines().first { it.startsWith("JAVA_VERSION=") }
                    .substringAfter('"').substringBefore('"').removePrefix("1.").substringBefore('.').toInt()
            }.getOrNull()
        }
        val fromCi = System.getenv().filterKeys { Regex("JAVA_HOME_\\d+_[A-Z0-9]+").matches(it) }.values.map(::File)
        val fromMac = runCatching {
            ProcessBuilder("/usr/libexec/java_home", "-V").redirectErrorStream(true).start()
                .inputStream.bufferedReader().readLines()
        }.getOrDefault(emptyList()).mapNotNull { line -> line.trim().substringAfterLast(' ').takeIf { it.startsWith("/") }?.let(::File) }
        val own = feature(current)
        return (fromCi + fromMac).map { it.canonicalFile }.distinct()
            .filter { launcher(it).isFile && it != current }
            .firstOrNull { home -> feature(home)?.let { it >= 11 && it != own } == true }
            .also { found -> found?.let { assertNotEquals(current, it) } }
    }
}
