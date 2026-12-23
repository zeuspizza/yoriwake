package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint.Verdict
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The environment fingerprint: what a capture records of the test JVM's environment, and whether a
 * selecting run's environment is the same. A difference, or a fingerprint that cannot be read, runs
 * every test; no value of a system property or variable is ever kept in plain text.
 */
class EnvironmentFingerprintTest {

    @TempDir
    lateinit var dir: File

    private val mapDir by lazy { File(dir, "map").apply { mkdirs() } }

    private fun rules(
        root: String = "/work/checkout",
        ignore: List<String> = emptyList(),
        include: List<String> = emptyList(),
    ) = EnvironmentFingerprint.Rules(ignore, include, root, "/home/ci/.gradle", "/home/ci")

    private fun view(
        jdk: String? = "21.0.8+9-LTS",
        vendor: String? = "Microsoft",
        executable: String? = null,
        jvmArgs: List<String> = listOf("-Dfile.encoding=UTF-8", "-Dfeature.x=on"),
        environment: Map<String, String> = mapOf("LANG" to "en_US.UTF-8", "HOME" to "/home/ci"),
    ) = EnvironmentFingerprint.View(jdk, vendor, executable, "Linux", "amd64", jvmArgs, environment)

    /** A map whose one JVM ran a test and was recorded under [recorded]. */
    private fun recordedUnder(recorded: EnvironmentFingerprint.View, rules: EnvironmentFingerprint.Rules = rules()) {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("run/worker-1", "1", "[engine:junit-jupiter]/[class:A]") + "\n")
        EnvironmentFingerprint.writePending(mapDir, recorded, rules)
        val pending = EnvironmentFingerprint.readPending(mapDir)
        EnvironmentFingerprint.write(mapDir, retained = emptyList(), decodedJvms = listOf("run/worker-1"), pending = pending)
    }

    private fun mapFiles() = mapDir.walk().filter(File::isFile).joinToString("\n") { it.name + ":\n" + it.readText() }

    @Test
    fun `the same environment matches`() {
        recordedUnder(view())
        assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, view(), rules()).verdict)
    }

    @Test
    fun `another JDK names the component and both versions`() {
        recordedUnder(view(jdk = "17.0.9+9"))
        val verdict = EnvironmentFingerprint.check(mapDir, view(jdk = "21.0.2+13"), rules()).verdict
        assertIs<Verdict.Changed>(verdict)
        assertEquals("jdk.version", verdict.component)
        assertContains(verdict.reason, "17.0.9+9")
        assertContains(verdict.reason, "21.0.2+13")
    }

    @Test
    fun `a rebuild or patch of the same JDK release matches`() {
        listOf("21.0.13+9-LTS" to "21.0.13.1+2-LTS", "17.0.21+9" to "17.0.21.1+1", "21.0.13+9" to "21.0.13+10").forEach { (recorded, now) ->
            recordedUnder(view(jdk = recorded))
            assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, view(jdk = now), rules()).verdict, "$recorded -> $now")
        }
    }

    @Test
    fun `a JDK update names both versions`() {
        recordedUnder(view(jdk = "21.0.12+7-LTS"))
        val verdict = EnvironmentFingerprint.check(mapDir, view(jdk = "21.0.13+9-LTS"), rules()).verdict
        assertIs<Verdict.Changed>(verdict)
        assertEquals("jdk.version", verdict.component)
        assertContains(verdict.reason, "21.0.12+7-LTS")
        assertContains(verdict.reason, "21.0.13+9-LTS")
        recordedUnder(view(jdk = "17.0.13"))
        assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, view(jdk = "21.0.13"), rules()).verdict)
    }

    @Test
    fun `the same JDK release from another vendor differs`() {
        recordedUnder(view(jdk = "21.0.13+9-LTS", vendor = "Eclipse Adoptium"))
        val verdict = EnvironmentFingerprint.check(mapDir, view(jdk = "21.0.13.1+2-LTS", vendor = "Microsoft"), rules()).verdict
        assertIs<Verdict.Changed>(verdict)
        assertEquals("jdk.vendor", verdict.component)
    }

    @Test
    fun `a JDK version that does not parse is compared as a whole string`() {
        recordedUnder(view(jdk = "unknown"))
        assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, view(jdk = "21.0.13+9"), rules()).verdict)
        recordedUnder(view(jdk = "1.8.0_392-b08"))
        assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, view(jdk = "1.8.0_392-b08"), rules()).verdict)
        assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, view(jdk = "1.8.0_392-b09"), rules()).verdict)
    }

    @Test
    fun `an early-access JDK build matches no other build`() {
        recordedUnder(view(jdk = "26-ea+20"))
        assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, view(jdk = "26-ea+27"), rules()).verdict)
        recordedUnder(view(jdk = "26-ea+27"))
        assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, view(jdk = "26+35"), rules()).verdict)
    }

    @Test
    fun `a system property with another value is named and neither value is printed`() {
        recordedUnder(view(jvmArgs = listOf("-Dfeature.x=on")))
        val verdict = EnvironmentFingerprint.check(mapDir, view(jvmArgs = listOf("-Dfeature.x=off")), rules()).verdict
        assertIs<Verdict.Changed>(verdict)
        assertEquals("sys:feature.x", verdict.component)
        assertFalse(Regex("""\b(on|off)\b""").containsMatchIn(verdict.reason), verdict.reason)
    }

    @Test
    fun `a system property added or removed changes the environment`() {
        recordedUnder(view(jvmArgs = listOf("-Da=1")))
        val added = EnvironmentFingerprint.check(mapDir, view(jvmArgs = listOf("-Da=1", "-Db=2")), rules()).verdict
        assertEquals("sys:b", (added as Verdict.Changed).component)
        val removed = EnvironmentFingerprint.check(mapDir, view(jvmArgs = emptyList()), rules()).verdict
        assertEquals("sys:a", (removed as Verdict.Changed).component)
    }

    @Test
    fun `a differing system property names the setting that leaves it out, in each of its three forms`() {
        recordedUnder(view(jvmArgs = listOf("-Da=1", "-Db=2")))
        for (now in listOf(listOf("-Da=3", "-Db=2"), listOf("-Da=1", "-Db=2", "-Dc=3"), listOf("-Db=2"))) {
            val reason = (EnvironmentFingerprint.check(mapDir, view(jvmArgs = now), rules()).verdict as Verdict.Changed).reason
            assertTrue(
                reason.endsWith(" (systemPropertyIgnore leaves out a property that differs between builds or checkouts)"),
                reason,
            )
        }
    }

    @Test
    fun `the other differing system properties are named, five of them, then how many more`() {
        val names = (1..8).map { "p$it" }
        recordedUnder(view(jvmArgs = names.map { "-D$it=1" }))
        val reason = (EnvironmentFingerprint.check(mapDir, view(jvmArgs = names.map { "-D$it=2" }), rules()).verdict as Verdict.Changed).reason
        assertContains(
            reason,
            "sys:p1 has another value than when the map was recorded (7 other system properties differ too: " +
                "sys:p2, sys:p3, sys:p4, sys:p5, sys:p6 and 2 more; systemPropertyIgnore leaves out",
        )
        assertEquals(1, Regex("systemPropertyIgnore").findAll(reason).count(), reason)
        assertFalse("sys:p7" in reason, reason)
    }

    @Test
    fun `a map says which system properties its JVMs ran with`() {
        assertFalse(EnvironmentFingerprint.recordsProperty(mapDir, "a"))
        recordedUnder(view(jvmArgs = listOf("-Da=1")))
        assertTrue(EnvironmentFingerprint.recordsProperty(mapDir, "a"))
        assertFalse(EnvironmentFingerprint.recordsProperty(mapDir, "b"))
    }

    @Test
    fun `an ignored property is not among the others named`() {
        recordedUnder(view(jvmArgs = listOf("-Da=1", "-Db=1", "-Dc=1")))
        val reason = (EnvironmentFingerprint.check(mapDir, view(jvmArgs = listOf("-Da=2", "-Db=2", "-Dc=2")), rules(ignore = listOf("b"))).verdict as Verdict.Changed).reason
        assertContains(reason, "(1 other system property differs too: sys:c; systemPropertyIgnore")
    }

    @Test
    fun `a JDK or a variable that differs keeps its reason, with no setting named`() {
        recordedUnder(view(jdk = "17.0.9+9", jvmArgs = listOf("-Da=1")), rules(include = listOf("DB_MODE")))
        val jdk = EnvironmentFingerprint.check(mapDir, view(jdk = "21.0.2+13", jvmArgs = listOf("-Da=2")), rules(include = listOf("DB_MODE"))).verdict
        assertEquals(
            "the test JVM's environment differs from the one the map was recorded in: jdk.version was 17.0.9+9 when the map was recorded and is 21.0.2+13 now",
            (jdk as Verdict.Changed).reason,
        )
        val variable = EnvironmentFingerprint.check(
            mapDir, view(jdk = "17.0.9+9", jvmArgs = listOf("-Da=1"), environment = mapOf("LANG" to "en_US.UTF-8", "HOME" to "/home/ci", "DB_MODE" to "b")), rules(include = listOf("DB_MODE")),
        ).verdict
        assertEquals(
            "the test JVM's environment differs from the one the map was recorded in: env:DB_MODE has another value than when the map was recorded",
            (variable as Verdict.Changed).reason,
        )
    }

    @Test
    fun `an unreadable argument file's marker names no setting, and is not among the others named`() {
        recordedUnder(view(jvmArgs = listOf("-D@args=1", "-Da=1")))
        val first = EnvironmentFingerprint.check(mapDir, view(jvmArgs = listOf("-D@args=2", "-Da=2")), rules()).verdict
        assertEquals(
            "the test JVM's environment differs from the one the map was recorded in: sys:@args has another value than when the map was recorded",
            (first as Verdict.Changed).reason,
        )
        // A name that sorts ahead of the marker's.
        val behind = EnvironmentFingerprint.check(mapDir, view(jvmArgs = listOf("-D0=1", "-D@args=2", "-Da=2")), rules()).verdict
        assertContains((behind as Verdict.Changed).reason, "sys:0 is set now and was not when the map was recorded (1 other system property differs too: sys:a; systemPropertyIgnore")
    }

    @Test
    fun `the plugin's own properties are not part of the environment`() {
        recordedUnder(view(jvmArgs = listOf("-Dyoriwake.select=false", "-Dyoriwake.map.dir=/a")))
        val verdict = EnvironmentFingerprint.check(
            mapDir, view(jvmArgs = listOf("-Dyoriwake.select=true", "-Dyoriwake.run.token=x")), rules(),
        ).verdict
        assertEquals(Verdict.Matches, verdict)
    }

    @Test
    fun `a property given twice is compared by both values`() {
        // Gradle lists the properties it sets ahead of an argument file and sets them after the JVM
        // starts, so either value can be the one a test sees.
        recordedUnder(view(jvmArgs = listOf("-Da=1", "@args", "-Da=2")))
        assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, view(jvmArgs = listOf("-Da=1", "-Da=2")), rules()).verdict)
        val firstMoved = EnvironmentFingerprint.check(mapDir, view(jvmArgs = listOf("-Da=3", "-Da=2")), rules()).verdict
        assertEquals("sys:a", (firstMoved as Verdict.Changed).component)
        val lastMoved = EnvironmentFingerprint.check(mapDir, view(jvmArgs = listOf("-Da=1", "-Da=3")), rules()).verdict
        assertEquals("sys:a", (lastMoved as Verdict.Changed).component)
    }

    @Test
    fun `an ignored property is left out and reported, and a later ignore covers the recorded one`() {
        recordedUnder(view(jvmArgs = listOf("-Dbuild.number=41")))
        val check = EnvironmentFingerprint.check(
            mapDir, view(jvmArgs = listOf("-Dbuild.number=42", "-Drebuild.number=1")), rules(ignore = listOf("build.*")),
        )
        // rebuild.number is not ignored, and was not recorded.
        assertEquals("sys:rebuild.number", (check.verdict as Verdict.Changed).component)
        assertEquals(listOf("build.number"), check.ignored)
    }

    @Test
    fun `the locale and time zone are compared, and an unset variable differs from an empty one`() {
        recordedUnder(view(environment = mapOf("LANG" to "en_US.UTF-8")))
        val changed = EnvironmentFingerprint.check(mapDir, view(environment = mapOf("LANG" to "de_DE.UTF-8")), rules()).verdict
        assertEquals("env:LANG", (changed as Verdict.Changed).component)
        val empty = EnvironmentFingerprint.check(
            mapDir, view(environment = mapOf("LANG" to "en_US.UTF-8", "TZ" to "")), rules(),
        ).verdict
        assertEquals("env:TZ", (empty as Verdict.Changed).component)
    }

    @Test
    fun `a variable nobody listed is not compared`() {
        recordedUnder(view(environment = mapOf("LANG" to "C", "DB_MODE" to "a", "GITHUB_RUN_ID" to "1")))
        val verdict = EnvironmentFingerprint.check(
            mapDir, view(environment = mapOf("LANG" to "C", "DB_MODE" to "b", "GITHUB_RUN_ID" to "2")), rules(),
        ).verdict
        assertEquals(Verdict.Matches, verdict)
        assertFalse(mapFiles().contains("DB_MODE"))
    }

    @Test
    fun `a listed variable is compared by name or pattern, set or unset`() {
        val include = listOf("DB_MODE", "CACHE_*")
        recordedUnder(view(environment = mapOf("DB_MODE" to "a", "CACHE_DIR" to "x")), rules(include = include))
        val mode = EnvironmentFingerprint.check(
            mapDir, view(environment = mapOf("DB_MODE" to "b", "CACHE_DIR" to "x")), rules(include = include),
        ).verdict
        assertEquals("env:DB_MODE", (mode as Verdict.Changed).component)
        val unset = EnvironmentFingerprint.check(mapDir, view(environment = mapOf("CACHE_DIR" to "x")), rules(include = include)).verdict
        assertEquals("env:DB_MODE", (unset as Verdict.Changed).component)
        val gone = EnvironmentFingerprint.check(mapDir, view(environment = mapOf("DB_MODE" to "a")), rules(include = include)).verdict
        assertEquals("env:CACHE_DIR", (gone as Verdict.Changed).component)
        // Listed only now: compared, and recorded with no value, so it differs.
        val now = EnvironmentFingerprint.check(
            mapDir, view(environment = mapOf("DB_MODE" to "a", "CACHE_DIR" to "x", "EXTRA" to "1")),
            rules(include = include + "EXTRA"),
        ).verdict
        assertEquals("env:EXTRA", (now as Verdict.Changed).component)
    }

    @Test
    fun `no value is written in plain text, and each map has its own salt`() {
        val secret = "s3cr3t-value"
        recordedUnder(
            view(jvmArgs = listOf("-Dtoken=$secret"), environment = mapOf("LANG" to secret, "DB_PASS" to secret)),
            rules(include = listOf("DB_PASS")),
        )
        assertFalse(mapFiles().contains(secret), mapFiles())
        val first = File(mapDir, AgentContract.ENVIRONMENT_FINGERPRINTS_FILE).readText()
        val other = File(dir, "other").apply { mkdirs() }
        EnvironmentFingerprint.writePending(other, view(jvmArgs = listOf("-Dtoken=$secret")), rules())
        val digestOf = { text: String -> text.lines().first { "sys:token" in it }.substringAfterLast('\t') }
        assertNotEquals(digestOf(first), digestOf(File(other, EnvironmentFingerprint.PENDING_FILE).readText()))
    }

    @Test
    fun `paths of the checkout, the Gradle user home and the user's home are not a change`() {
        recordedUnder(
            view(jvmArgs = listOf("-Dfixtures=/work/checkout/src/test", "-Dcache=/home/ci/.gradle/caches"),
                executable = "/home/ci/jdks/21/bin/java", jdk = null, vendor = null),
            rules(root = "/work/checkout"),
        )
        val elsewhere = EnvironmentFingerprint.Rules(emptyList(), emptyList(), "/runner/_work/repo", "/Users/dev/.gradle", "/Users/dev")
        val verdict = EnvironmentFingerprint.check(
            mapDir,
            view(jvmArgs = listOf("-Dfixtures=/runner/_work/repo/src/test", "-Dcache=/Users/dev/.gradle/caches"),
                executable = "/Users/dev/jdks/21/bin/java", jdk = null, vendor = null),
            elsewhere,
        ).verdict
        assertEquals(Verdict.Matches, verdict)
        val stored = File(mapDir, AgentContract.ENVIRONMENT_FINGERPRINTS_FILE).readText()
        assertContains(stored, "<home>/jdks/21/bin/java")
        assertFalse(stored.contains("/home/ci"))
    }

    private fun onKernel(osVersion: String) =
        EnvironmentFingerprint.Rules(emptyList(), emptyList(), "/work/checkout", "/home/ci/.gradle", "/home/ci", osVersion)

    private fun checkOnKernel(jvmArgs: List<String>, osVersion: String) =
        EnvironmentFingerprint.check(mapDir, view(jvmArgs = jvmArgs), onKernel(osVersion)).verdict

    @Test
    fun `a property carrying the build JVM's OS version is no change on another kernel`() {
        recordedUnder(view(jvmArgs = listOf("-Dagent=Tool (Linux 7.0.0-1018-aws)")), onKernel("7.0.0-1018-aws"))
        assertEquals(Verdict.Matches, checkOnKernel(listOf("-Dagent=Tool (Linux 7.0.0-1020-azure)"), "7.0.0-1020-azure"))
        assertFalse(File(mapDir, AgentContract.ENVIRONMENT_FINGERPRINTS_FILE).readText().contains("7.0.0-1018-aws"))
    }

    @Test
    fun `the rest of a property carrying the OS version is still compared`() {
        recordedUnder(view(jvmArgs = listOf("-Dagent=Tool (Linux 7.0.0-1018-aws)")), onKernel("7.0.0-1018-aws"))
        val verdict = checkOnKernel(listOf("-Dagent=Tool/2 (Linux 7.0.0-1020-azure)"), "7.0.0-1020-azure")
        assertIs<Verdict.Changed>(verdict)
        assertEquals("sys:agent", verdict.component)
    }

    @Test
    fun `an OS version of two numbers is not replaced, as it could be the build's own version`() {
        recordedUnder(view(jvmArgs = listOf("-Dlib.version=10.0")), onKernel("10.0"))
        assertIs<Verdict.Changed>(checkOnKernel(listOf("-Dlib.version=11.0"), "11.0"))
    }

    @Test
    fun `an OS version of three numbers is replaced`() {
        recordedUnder(view(jvmArgs = listOf("-Dagent=Tool (Mac OS X 14.5.0)")), onKernel("14.5.0"))
        assertEquals(Verdict.Matches, checkOnKernel(listOf("-Dagent=Tool (Mac OS X 14.6.0)"), "14.6.0"))
    }

    @Test
    fun `an OS version is replaced only as a whole token`() {
        recordedUnder(view(jvmArgs = listOf("-Dkernel=6.8.0-1015-azure-extra")), onKernel("6.8.0-1015-azure"))
        assertIs<Verdict.Changed>(checkOnKernel(listOf("-Dkernel=6.8.0-1016-azure-extra"), "6.8.0-1016-azure"))
        recordedUnder(view(jvmArgs = listOf("-Dkernel=6.8.0.7")), onKernel("6.8.0"))
        assertIs<Verdict.Changed>(checkOnKernel(listOf("-Dkernel=6.9.0.7"), "6.9.0"))
    }

    @Test
    fun `an OS version that ends a sentence is replaced`() {
        recordedUnder(view(jvmArgs = listOf("-Dbanner=Built on 6.8.0-1015-azure.")), onKernel("6.8.0-1015-azure"))
        assertEquals(Verdict.Matches, checkOnKernel(listOf("-Dbanner=Built on 6.8.0-1016-azure."), "6.8.0-1016-azure"))
    }

    @Test
    fun `without an OS version every value is compared as it is`() {
        val rules = EnvironmentFingerprint.Rules(emptyList(), emptyList(), "/work/checkout", "/home/ci/.gradle", "/home/ci", null)
        assertEquals("Tool (Linux 6.8.0-1015-azure)", rules.normalize("Tool (Linux 6.8.0-1015-azure)"))
    }

    @Test
    fun `a map with no fingerprint, or a JVM without one, is unrecorded`() {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("run/worker-1", "1", "t") + "\n")
        assertIs<Verdict.Unrecorded>(EnvironmentFingerprint.check(mapDir, view(), rules()).verdict)

        recordedUnder(view())
        File(mapDir, AgentContract.POSITIONS_FILE).appendText(Tsv.join("run/worker-2", "1", "u") + "\n")
        assertIs<Verdict.Unrecorded>(EnvironmentFingerprint.check(mapDir, view(), rules()).verdict)
    }

    @Test
    fun `a fingerprint file cut short, or a missing salt, is unrecorded`() {
        recordedUnder(view())
        val table = File(mapDir, AgentContract.ENVIRONMENT_FINGERPRINTS_FILE)
        val whole = table.readText()
        table.writeText(whole.dropLast(5))
        assertIs<Verdict.Unrecorded>(EnvironmentFingerprint.check(mapDir, view(), rules()).verdict)
        table.writeText(whole)
        File(mapDir, EnvironmentFingerprint.SALT_FILE).delete()
        assertIs<Verdict.Unrecorded>(EnvironmentFingerprint.check(mapDir, view(), rules()).verdict)
    }

    @Test
    fun `a map whose JVMs ran nothing has nothing to compare`() {
        assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, view(), rules()).verdict)
    }

    @Test
    fun `JVMs recorded under two environments refuse while either differs`() {
        recordedUnder(view(jdk = "17.0.9"))
        val seventeen = File(mapDir, AgentContract.ENVIRONMENT_FILE).readLines()
        EnvironmentFingerprint.writePending(mapDir, view(jdk = "21.0.2"), rules())
        EnvironmentFingerprint.write(
            mapDir, retained = listOf("run/worker-1"), decodedJvms = listOf("later/worker-1"),
            pending = EnvironmentFingerprint.readPending(mapDir),
        )
        File(mapDir, AgentContract.POSITIONS_FILE).appendText(Tsv.join("later/worker-1", "1", "u") + "\n")
        assertTrue(File(mapDir, AgentContract.ENVIRONMENT_FILE).readLines().containsAll(seventeen))
        assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, view(jdk = "21.0.2"), rules()).verdict)
        assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, view(jdk = "17.0.9"), rules()).verdict)
    }

    @Test
    fun `the variables the tests read and nobody listed are named, and a whole-environment read is said`() {
        File(mapDir, AgentContract.ENV_READS_FILE).writeText("*\nDB_MODE\nLANG\nCACHE_DIR\n")
        val lines = EnvironmentFingerprint.uncomparedReads(mapDir, rules(include = listOf("CACHE_*")))
        assertEquals(2, lines.size, "$lines")
        assertContains(lines[0], "not compared: DB_MODE;")
        assertContains(lines[1], "read the whole environment")
        File(mapDir, AgentContract.ENV_READS_FILE).writeText("LANG\n")
        assertEquals(emptyList(), EnvironmentFingerprint.uncomparedReads(mapDir, rules()))
        File(mapDir, AgentContract.ENV_READS_FILE).delete()
        assertContains(EnvironmentFingerprint.uncomparedReads(mapDir, rules()).single(), "not observed")
    }

    @Test
    fun `a capture with no pending fingerprint leaves its JVMs unrecorded`() {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("run/worker-1", "1", "t") + "\n")
        EnvironmentFingerprint.write(mapDir, retained = emptyList(), decodedJvms = listOf("run/worker-1"), pending = null)
        assertIs<Verdict.Unrecorded>(EnvironmentFingerprint.check(mapDir, view(), rules()).verdict)
    }

    private fun strict(value: String?) = view().copy(plain = value?.let { mapOf("strict.javaAgentStrict" to it) }.orEmpty())

    @Test
    fun `a map recorded without a strict setting is no match for a run with it, and a run without it compares nothing of it`() {
        recordedUnder(strict(null))
        val unvouched = assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, strict("none"), rules()).verdict)
        assertContains(unvouched.reason, "the map was recorded without javaAgentStrict")

        recordedUnder(strict("none"))
        assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, strict("none"), rules()).verdict)
        assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, strict(null), rules()).verdict)

        assertFalse(EnvironmentFingerprint.strictFound(mapDir))

        recordedUnder(strict("apm.jar"))
        assertTrue(EnvironmentFingerprint.strictFound(mapDir))
        val found = assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, strict("none"), rules()).verdict)
        assertContains(found.reason, "javaAgentStrict found apm.jar when the map was recorded and none now")
    }

    @Test
    fun `a reviewed agent there at only one of two runs is a change, and no gap`() {
        fun started(reviewed: String) = view().copy(plain = mapOf("strict.javaAgentStrict" to "none", "strict.reviewedAgents" to reviewed))
        recordedUnder(started("mockito-core-5.25.0.jar"))

        assertFalse(EnvironmentFingerprint.strictFound(mapDir))
        assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, started("mockito-core-5.25.0.jar"), rules()).verdict)
        assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, strict(null), rules()).verdict)
        val gone = assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, started("none"), rules()).verdict)
        assertContains(gone.reason, "the test JVM started with the reviewed Java agents mockito-core-5.25.0.jar when the map was recorded and none now")
    }

    @Test
    fun `what is found after the environment was read replaces only its own component`() {
        EnvironmentFingerprint.writePending(mapDir, strict("none"), rules())
        val before = EnvironmentFingerprint.readPending(mapDir)!!

        EnvironmentFingerprint.amendPending(mapDir, mapOf("strict.javaAgentStrict" to "apm.jar"))

        assertEquals(before + ("strict.javaAgentStrict" to "apm.jar"), EnvironmentFingerprint.readPending(mapDir))
        EnvironmentFingerprint.amendPending(mapDir, mapOf("strict.javaAgentStrict" to "none"))
        assertEquals("apm.jar", EnvironmentFingerprint.readPending(mapDir)?.get("strict.javaAgentStrict"), "a second task that found nothing")
        File(mapDir, EnvironmentFingerprint.PENDING_FILE).delete()
        EnvironmentFingerprint.amendPending(mapDir, mapOf("strict.javaAgentStrict" to "apm.jar"))
        assertFalse(File(mapDir, EnvironmentFingerprint.PENDING_FILE).exists(), "a run that records nothing keeps nothing pending")
    }

    /** The view of a JVM given [arguments], as a host gives it: each `-D` in both lists. */
    private fun started(vararg arguments: String, environment: Map<String, String> = emptyMap()) =
        view(jvmArgs = arguments.toList(), environment = environment).copy(arguments = arguments.toList())

    private fun strictArguments(vararg listed: String) = EnvironmentFingerprint.Rules(
        emptyList(), emptyList(), "/work/checkout", "/home/ci/.gradle", "/home/ci", secretNames = listed.toList(), jvmArguments = true,
    )

    private fun check(view: EnvironmentFingerprint.View, rules: EnvironmentFingerprint.Rules, key: String? = null) =
        EnvironmentFingerprint.check(mapDir, view, rules, key).verdict

    @Test
    fun `under jvmArgumentsStrict another option of the JVM is a change, its value not named, and without it none`() {
        recordedUnder(started("-Xmx1g", "-Da=1"), strictArguments())
        assertEquals(Verdict.Matches, check(started("-Xmx1g", "-Da=1"), strictArguments()))
        val heap = check(started("-Xmx2g", "-Da=1"), strictArguments())
        assertEquals(
            "the test JVM's environment differs from the one the map was recorded in: jvm:arguments has another value than when the map was recorded",
            assertIs<Verdict.Changed>(heap).reason,
        )
        // The last of two that repeat wins, so their order counts.
        recordedUnder(started("-Xmx1g", "-Xmx2g"), strictArguments())
        assertIs<Verdict.Changed>(check(started("-Xmx2g", "-Xmx1g"), strictArguments()))
        // Turned off, a map recorded with it on is as good as any.
        assertEquals(Verdict.Matches, check(started("-Xmx9g"), rules()))
        // Turned on, a map recorded without it runs everything, and says so.
        recordedUnder(started("-Xmx1g"))
        assertContains(assertIs<Verdict.Changed>(check(started("-Xmx1g"), strictArguments())).reason, "jvmArgumentsStrict is set now and was not when")
    }

    @Test
    fun `under jvmArgumentsStrict a system property is named by itself, and one another checkout places is no change`() {
        recordedUnder(started("-Da=1", "-javaagent:/work/checkout/probe.jar"), strictArguments())
        assertEquals("sys:a", assertIs<Verdict.Changed>(check(started("-Da=2", "-javaagent:/work/checkout/probe.jar"), strictArguments())).component)
        val elsewhere = EnvironmentFingerprint.Rules(emptyList(), emptyList(), "/runner/2", "/g", "/h", jvmArguments = true)
        assertEquals(Verdict.Matches, check(started("-Da=1", "-javaagent:/runner/2/probe.jar"), elsewhere))
        // One only the arguments hold, as from a file Maven's argLine names, is compared among them.
        recordedUnder(view(jvmArgs = emptyList()).copy(arguments = listOf("-Dfrom.file=1")), strictArguments())
        assertEquals("jvm:arguments", assertIs<Verdict.Changed>(check(view(jvmArgs = emptyList()).copy(arguments = listOf("-Dfrom.file=2")), strictArguments())).component)
    }

    @Test
    fun `under jvmArgumentsStrict the variables the JVM takes options from are compared, set or not`() {
        for (name in listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
            recordedUnder(started(environment = mapOf(name to "-Xss2m")), strictArguments())
            assertEquals("env:$name", assertIs<Verdict.Changed>(check(started(), strictArguments())).component)
            assertEquals(Verdict.Matches, check(started(), rules()))
            recordedUnder(started(), strictArguments())
            assertEquals("env:$name", assertIs<Verdict.Changed>(check(started(environment = mapOf(name to "-Xss2m")), strictArguments())).component)
            // The build's own JVM takes these, not the tests'.
            assertEquals(Verdict.Matches, check(started(environment = mapOf("GRADLE_OPTS" to "-Xmx1g", "MAVEN_OPTS" to "-Xmx1g")), strictArguments()))
        }
    }

    @Test
    fun `a secret in an option compared only by jvmArgumentsStrict is withheld without a key, and what stands beside it compared`() {
        fun probe(token: String, port: Int) = started(
            "-javaagent:/opt/probe.jar=token=$token,port=$port", environment = mapOf("JAVA_TOOL_OPTIONS" to "-Dapi.token=$token -Xss${port}m"),
        )
        val protection = strictArguments().protection(key = null)
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("w", "1", "t") + "\n")
        EnvironmentFingerprint.writePending(mapDir, probe("hunter2", 1), strictArguments(), protection)
        EnvironmentFingerprint.write(mapDir, emptyList(), listOf("w"), EnvironmentFingerprint.readPending(mapDir))
        assertEquals(setOf("token", "api.token"), protection.withheld.toSet())
        assertTrue(protection.guessable.isEmpty(), "${protection.guessable}")
        assertFalse("hunter2" in mapFiles())
        assertEquals("set", EnvironmentFingerprint.recorded(mapDir).single()["secret:jvm:arguments/token"])

        assertEquals(Verdict.Matches, check(probe("hunter3", 1), strictArguments()))
        assertEquals("jvm:arguments", assertIs<Verdict.Changed>(check(probe("hunter2", 2), strictArguments())).component)

        recordedKeyed(probe("hunter2", 1), strictArguments())
        // Of the two that changed, the first by name.
        assertEquals("secret:env:JAVA_TOOL_OPTIONS/api.token", assertIs<Verdict.Changed>(check(probe("hunter3", 1), strictArguments(), key)).component)
        assertIs<Verdict.Unrecorded>(check(probe("hunter2", 1), strictArguments(), null))
    }

    private fun strictZone() = EnvironmentFingerprint.Rules(
        emptyList(), emptyList(), "/work/checkout", "/home/ci/.gradle", "/home/ci", zoneAndLocale = true,
    )

    private fun machine(zone: String, locale: String = "en-US") = MachineDefaults({ zone }, { locale })

    private fun recordedOn(machine: MachineDefaults, view: EnvironmentFingerprint.View, rules: EnvironmentFingerprint.Rules = strictZone()) {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("w", "1", "t") + "\n")
        EnvironmentFingerprint.writePending(mapDir, view, rules, rules.protection(null), machine)
        EnvironmentFingerprint.write(mapDir, emptyList(), listOf("w"), EnvironmentFingerprint.readPending(mapDir))
    }

    private fun checkOn(machine: MachineDefaults, view: EnvironmentFingerprint.View, rules: EnvironmentFingerprint.Rules = strictZone()) =
        EnvironmentFingerprint.check(mapDir, view, rules, null, machine).verdict

    @Test
    fun `under zoneAndLocaleStrict another machine's time zone or locale is a change that names both, and without it none`() {
        val vienna = machine("Europe/Vienna", "de-AT")
        recordedOn(vienna, started())
        assertEquals(Verdict.Matches, checkOn(vienna, started()))
        assertContains(
            assertIs<Verdict.Changed>(checkOn(machine("Etc/UTC", "de-AT"), started())).reason,
            "tz.zone was Europe/Vienna when the map was recorded and is Etc/UTC now",
        )
        assertContains(
            assertIs<Verdict.Changed>(checkOn(machine("Europe/Vienna", "en-US"), started())).reason,
            "locale was de-AT when the map was recorded and is en-US now",
        )
        assertEquals(Verdict.Matches, checkOn(machine("Etc/UTC"), started(), rules()))
        recordedOn(vienna, started(), rules())
        assertIs<Verdict.Changed>(checkOn(vienna, started()))
    }

    @Test
    fun `a time zone the build sets for the test JVM is compared by what sets it, wherever the machine is`() {
        val vienna = machine("Europe/Vienna")
        val tokyo = machine("Asia/Tokyo")
        for (pinned in listOf(
            started("-Duser.timezone=UTC"), started(environment = mapOf("TZ" to "UTC")),
        )) {
            recordedOn(vienna, pinned)
            assertEquals(Verdict.Matches, checkOn(tokyo, pinned), "$pinned")
        }
        // None of these sets either.
        for (unpinned in listOf(
            started("-Duser.timezone="), started(environment = mapOf("TZ" to "")), started(environment = mapOf("TZ" to ":/etc/localtime")),
        )) {
            recordedOn(vienna, unpinned)
            assertEquals("tz.zone", assertIs<Verdict.Changed>(checkOn(tokyo, unpinned)).component, "$unpinned")
        }
    }

    @Test
    fun `the locale is compared whatever part of it the build sets, on machines that differ and on images that do not`() {
        val british = machine("UTC", "en-GB")
        val american = machine("UTC", "en-US")
        // A language says no country, and `LANG` nothing on macOS or beside another `LC_CTYPE`.
        for (part in listOf(started("-Duser.language=en"), started(environment = mapOf("LANG" to "en_US.UTF-8")), started(environment = mapOf("LC_ALL" to "C")))) {
            recordedOn(british, part)
            assertEquals("locale", assertIs<Verdict.Changed>(checkOn(american, part)).component, "$part")
        }
        // Set for the test JVM alone, the variables decide, not what the build's own JVM was given.
        fun alone(vararg variables: Pair<String, String>) =
            started(environment = mapOf(*variables)).copy(localeFrom = MachineDefaults.LocaleFrom.VARIABLES)
        recordedOn(british, alone("LANG" to "en_US.UTF-8"))
        assertEquals(Verdict.Matches, checkOn(american, alone("LANG" to "en_US.UTF-8")))
        assertEquals("locale", assertIs<Verdict.Changed>(checkOn(british, alone("LANG" to "en_US.UTF-8", "LC_CTYPE" to "it_IT.UTF-8"))).component)
        // Gradle hands the test JVM all of it, compared by name.
        val handed = started("-Duser.language=en", "-Duser.country=US").copy(localeFrom = MachineDefaults.LocaleFrom.ARGUMENTS)
        recordedOn(british, handed)
        assertEquals(Verdict.Matches, checkOn(american, handed))
    }

    @Test
    fun `a secret file the arguments name is kept whole and apart, and a property systemPropertyIgnore lists is in none`() {
        val rules = EnvironmentFingerprint.Rules(
            listOf("build.*"), emptyList(), "/work", "/g", "/h", secretNames = listOf("lib/test.args"), jvmArguments = true,
        )
        fun view(content: String, build: String) = started().copy(
            arguments = listOf("@lib/test.args", "-Dbuild.number=$build"), argumentFiles = mapOf("lib/test.args" to content.repeat(64)),
        )
        recordedUnder(view("a", "1"), rules)
        val record = EnvironmentFingerprint.recorded(mapDir).single()
        assertEquals("set", record["secret:jvm:arguments/lib/test.args"])
        assertEquals(Verdict.Matches, check(view("b", "2"), rules))
        assertEquals(Verdict.Matches, check(view("b", "2"), rules()))
        assertEquals(listOf("build.number"), EnvironmentFingerprint.check(mapDir, view("a", "1"), rules, null).ignored)
        recordedKeyed(view("a", "1"), rules)
        assertIs<Verdict.Changed>(check(view("b", "1"), rules, key))
        assertEquals(Verdict.Matches, check(view("a", "2"), rules, key))
    }

    private fun recordedKeyed(view: EnvironmentFingerprint.View, rules: EnvironmentFingerprint.Rules) {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("w", "1", "t") + "\n")
        EnvironmentFingerprint.writePending(mapDir, view, rules, rules.protection(key))
        EnvironmentFingerprint.write(mapDir, emptyList(), listOf("w"), EnvironmentFingerprint.readPending(mapDir))
    }

    private val key = "0123456789abcdef0123456789abcdef"
    private val otherKey = "fedcba9876543210fedcba9876543210"

    private fun secretRules(vararg listed: String) = EnvironmentFingerprint.Rules(
        emptyList(), listOf("API_TOKEN"), "/work/checkout", "/home/ci/.gradle", "/home/ci", secretNames = listed.toList(),
    )

    private fun withToken(value: String?) = view(environment = listOfNotNull(value?.let { "API_TOKEN" to it }).toMap())

    private fun recordedUnderKey(recorded: EnvironmentFingerprint.View, rules: EnvironmentFingerprint.Rules, key: String?) {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("run/worker-1", "1", "t") + "\n")
        EnvironmentFingerprint.writePending(mapDir, recorded, rules, rules.protection(key))
        EnvironmentFingerprint.write(mapDir, emptyList(), listOf("run/worker-1"), EnvironmentFingerprint.readPending(mapDir))
    }

    private fun verdict(value: String?, rules: EnvironmentFingerprint.Rules, key: String?) =
        EnvironmentFingerprint.check(mapDir, withToken(value), rules, key).verdict

    @Test
    fun `a secret recorded before it was protected still matches, listed or not, with a key or without`() {
        recordedUnderKey(withToken("a"), secretRules(), null)
        for (rules in listOf(secretRules(), secretRules("API_TOKEN"))) for (reader in listOf(null, key)) {
            assertEquals(Verdict.Matches, verdict("a", rules, reader))
            assertIs<Verdict.Changed>(verdict("b", rules, reader))
        }
    }

    @Test
    fun `a keyed secret matches and differs under its key, and without it runs everything naming why`() {
        recordedUnderKey(withToken("a"), secretRules(), key)
        assertEquals(Verdict.Matches, verdict("a", secretRules(), key))
        assertEquals("env:API_TOKEN", (verdict("b", secretRules(), key) as Verdict.Changed).component)
        // A fork, which has neither.
        assertIs<Verdict.Changed>(verdict(null, secretRules(), null))
        assertIs<Verdict.Changed>(verdict("", secretRules(), null))

        val keyless = (verdict("a", secretRules(), null) as Verdict.Unrecorded).reason
        assertContains(keyless, "env:API_TOKEN was recorded under YORIWAKE_FINGERPRINT_KEY, which is not set here")
        assertContains((verdict("a", secretRules(), otherKey) as Verdict.Unrecorded).reason, "another key here")
        assertFalse(key in keyless)
    }

    @Test
    fun `a difference beside a secret that cannot be compared is the one named`() {
        recordedUnderKey(withToken("a"), secretRules(), key)
        val now = view(jvmArgs = listOf("-Dfile.encoding=UTF-8", "-Dzone=1"), environment = mapOf("API_TOKEN" to "a"))
        assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, now, secretRules(), null).verdict)
    }

    @Test
    fun `a withheld secret is compared for being set, empty or unset only`() {
        recordedUnderKey(withToken("a"), secretRules("API_TOKEN"), null)
        assertEquals(Verdict.Matches, verdict("b", secretRules("API_TOKEN"), null))
        assertIs<Verdict.Changed>(verdict("", secretRules("API_TOKEN"), null))
        assertIs<Verdict.Changed>(verdict(null, secretRules("API_TOKEN"), null))
    }

    @Test
    fun `a property handed a listed variable's value under another name is withheld too`() {
        fun handed(host: String, password: String) = view(
            jvmArgs = listOf("-Ddb.url=jdbc://$host/app?password=$password", "-Dmode=$password"),
            environment = mapOf("DB_URL" to "x:$password@h"),
        )
            .copy(origins = object : NamedText.Origins {
                override fun of(place: String, value: String) =
                    value.indexOf(password).let { listOf(NamedText.Span(it, it + password.length, listOf("DB"))) }
            })
        val rules = EnvironmentFingerprint.Rules(
            emptyList(), listOf("DB_URL"), "/work/checkout", "/home/ci/.gradle", "/home/ci", secretNames = listOf("DB"),
        )
        recordedUnderKey(handed("one", "hunter2"), rules, null)
        assertContains(mapFiles(), "secret:env:DB_URL/DB\tset")
        assertContains(mapFiles(), "secret:sys:db.url/DB\tset")
        assertContains(mapFiles(), "secret:sys:mode/DB\tset")

        assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, handed("one", "hunter3"), rules, null).verdict)
        // What stands beside the secret is still compared.
        val moved = EnvironmentFingerprint.check(mapDir, handed("two", "hunter2"), rules, null).verdict
        assertEquals("sys:db.url", (moved as Verdict.Changed).component)
        val ignoring = EnvironmentFingerprint.Rules(listOf("db.url", "mode"), emptyList(), "/work/checkout", "/home/ci/.gradle", "/home/ci")
        assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, view(jvmArgs = emptyList(), environment = emptyMap()), ignoring, null).verdict)
    }

    @Test
    fun `a partial recording under a protection drops the rows made without it, and one without keeps all`() {
        fun partial(rules: EnvironmentFingerprint.Rules): Boolean {
            recordedUnderKey(withToken("a"), secretRules(), null)
            EnvironmentFingerprint.writePending(mapDir, withToken("a"), rules, rules.protection(null))
            return EnvironmentFingerprint.write(
                mapDir, listOf("run/worker-1"), listOf("later/worker-1"), EnvironmentFingerprint.readPending(mapDir),
            )
        }
        assertFalse(partial(secretRules()))
        assertContains(File(mapDir, AgentContract.ENVIRONMENT_FILE).readText(), "run/worker-1")
        assertTrue(partial(secretRules("API_TOKEN")))
        assertFalse("run/worker-1" in File(mapDir, AgentContract.ENVIRONMENT_FILE).readText())
        // The dropped row's JVM still has tests in the map, so the next run is full.
        assertIs<Verdict.Unrecorded>(verdict("a", secretRules("API_TOKEN"), null))
    }

    @Test
    fun `the key's variable is compared by no listing`() {
        val rules = EnvironmentFingerprint.Rules(emptyList(), listOf("YORIWAKE_FINGERPRINT_KEY", "YORIWAKE_*"), "/w", "/g", "/h")
        recordedUnderKey(view(environment = mapOf("YORIWAKE_FINGERPRINT_KEY" to key)), rules, key)
        assertFalse("YORIWAKE_FINGERPRINT_KEY" in mapFiles(), mapFiles())
    }

    @Test
    fun `a secret variable the tests read is never suggested for listing on its own`() {
        File(mapDir, AgentContract.ENV_READS_FILE).writeText("API_KEY\nDB_MODE\nLDAP\nYORIWAKE_FINGERPRINT_KEY\n")
        val rules = EnvironmentFingerprint.Rules(emptyList(), emptyList(), "/w", "/g", "/h", secretNames = listOf("LDAP"))
        val lines = EnvironmentFingerprint.uncomparedReads(mapDir, rules)
        assertContains(lines[0], "not compared: DB_MODE; list them in environmentInclude")
        assertContains(lines[1], "secret by their names: API_KEY, LDAP; to compare them under YORIWAKE_FINGERPRINT_KEY")
        assertEquals(2, lines.size, "$lines")
    }

    @Test
    fun `a property given twice is read value by value, so what each was made from is still told`() {
        val origins = object : NamedText.Origins {
            override fun of(place: String, value: String) =
                if (place == "auth" && value == "hunter2") listOf(NamedText.Span(0, value.length, listOf("DB_PASSWORD"))) else emptyList()
        }
        val twice = view(jvmArgs = listOf("-Dauth=hunter2", "-Dauth=hunter2"), environment = emptyMap()).copy(origins = origins)
        val listed = EnvironmentFingerprint.Rules(emptyList(), emptyList(), "/w", "/g", "/h", secretNames = listOf("DB_PASSWORD"))
        val salt = ByteArray(32)
        val components = EnvironmentFingerprint.compute(twice, salt, listed, listed.protection(null)).components
        assertEquals("set", components["secret:sys:auth/DB_PASSWORD"])
        assertFalse(EnvironmentFingerprint.digest(salt, "sys:auth", "hunter2\u0000hunter2") in components.values)
    }

    @Test
    fun `a listed option in one value of a property hides no change to the property's other value`() {
        val listed = EnvironmentFingerprint.Rules(emptyList(), emptyList(), "/w", "/g", "/h", secretNames = listOf("token"))
        fun components(mode: String) = EnvironmentFingerprint.compute(
            view(jvmArgs = listOf("-Dopts=token=abc", "-Dopts=mode=$mode"), environment = emptyMap()), ByteArray(32), listed, listed.protection(null),
        ).components
        assertEquals("set", components("a")["secret:sys:opts/token"])
        assertFalse(components("a")["sys:opts"] == components("b")["sys:opts"])
    }
}
