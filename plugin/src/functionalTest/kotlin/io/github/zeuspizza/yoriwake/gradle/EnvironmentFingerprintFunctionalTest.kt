package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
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
            providers.gradleProperty("heap").orNull?.let { maxHeapSize = it }
        }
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
    fun `turning on a setting that adds to the environment records an up-to-date suite again`(@TempDir dir: File) {
        val untold = System.getenv() - "TZ"
        recorded(dir, environment = untold)
        runner(dir, "test").withEnvironment(untold).build()
        for ((setting, component) in listOf(
            "jvmArgumentsStrict" to "jvm:arguments", "zoneAndLocaleStrict" to "tz.zone",
            "environmentReadsStrict" to "environment-reads",
        )) {
            assertFalse("\t$component\t" in fingerprints(dir).readText(), setting)
            runner(dir, "test", "-Pyoriwake.$setting").withEnvironment(untold).build()
            assertContains(fingerprints(dir).readText(), "\t$component\t")
        }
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
