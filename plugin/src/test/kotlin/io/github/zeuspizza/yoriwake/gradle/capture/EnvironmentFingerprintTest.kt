package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint.Verdict
import io.github.zeuspizza.yoriwake.gradle.change.ReadByPath
import io.github.zeuspizza.yoriwake.gradle.change.TrackedText
import io.github.zeuspizza.yoriwake.gradle.wiring.environmentState
import io.github.zeuspizza.yoriwake.gradle.wiring.readsState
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
    fun `a map recorded without a setting that records more is no match for a run with it, and a run without it compares nothing of it`() {
        val settings = mapOf(
            "attributeReadsStrict" to AgentContract.ATTRIBUTE_READS_STRICT_PROPERTY, "jdkInternalsStrict" to AgentContract.JDK_INTERNALS_STRICT_PROPERTY,
        )
        for ((name, property) in settings) {
            fun strict(on: Boolean) = view().copy(plain = StrictCapture.components(StrictCapture.names(mapOf(property to on.toString()))))
            recordedUnder(strict(false))
            val unvouched = assertIs<Verdict.Changed>(EnvironmentFingerprint.check(mapDir, strict(true), rules()).verdict)
            assertContains(unvouched.reason, "the map was recorded without $name")

            recordedUnder(strict(true))
            assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, strict(true), rules()).verdict)
            assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, strict(false), rules()).verdict)
        }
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
    fun `a value nobody could read is the same unread on both sides, before the build's actions and after them`() {
        val unread = started("-Da=1").copy(jdkVendor = null, osName = null, osArch = null)
        recordedUnder(unread)
        assertEquals("unknown", EnvironmentFingerprint.recorded(mapDir).single()["jdk.vendor"])
        assertEquals(Verdict.Matches, check(unread, rules()))
        recordedAround(unread, unread)
        assertEquals(Verdict.Matches, check(unread, strictActions()))
        assertEquals(Verdict.Matches, checkAfter(unread))
        assertEquals("jdk.vendor", assertIs<Verdict.Changed>(check(unread.copy(jdkVendor = "Other"), strictActions())).component)
    }

    private fun strictReads(include: List<String> = emptyList(), listed: List<String> = emptyList()) = EnvironmentFingerprint.Rules(
        emptyList(), include, "/work/checkout", "/home/ci/.gradle", "/home/ci", secretNames = listed, environmentReads = true,
    )

    /** A map of one JVM whose tests read [names] in [environment]; what of the record is about variables. */
    private fun recordedReading(
        names: Set<String>?, environment: Map<String, String>, rules: EnvironmentFingerprint.Rules = strictReads(), key: String? = null,
        jvm: String = "w", retained: List<String> = emptyList(), protection: ValueDigests.Protection = rules.protection(key),
    ): Map<String, String> {
        val view = started(environment = environment)
        File(mapDir, AgentContract.POSITIONS_FILE).writeText((retained + jvm).joinToString("") { Tsv.join(it, "1", "t$it") + "\n" })
        EnvironmentFingerprint.writePending(mapDir, view, rules, protection)
        val folded = EnvironmentFingerprint.withReads(
            mapDir, EnvironmentFingerprint.readPending(mapDir), names, EnvironmentFingerprint.Handed(view, rules), protection,
        )
        EnvironmentFingerprint.write(mapDir, retained, listOf(jvm), folded)
        return folded.orEmpty().filterKeys { "env:" in it }
    }

    @Test
    fun `the environment's state is the map's record of it while it compares equal, and no other run's once it does not`() {
        fun state(zone: String) = environmentState(mapDir, rules()) { started(environment = mapOf("TZ" to zone)) }
        assertEquals("no map", state("UTC"))
        File(mapDir, AgentContract.COVERAGE_FILE).writeText("")
        File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("another")
        recordedUnder(started(environment = mapOf("TZ" to "UTC")))
        val same = state("UTC")
        val pending = started(environment = mapOf("TZ" to "UTC"))
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("run/worker-2", "1", "[engine:junit-jupiter]/[class:A]") + "\n")
        EnvironmentFingerprint.writePending(mapDir, pending, rules())
        EnvironmentFingerprint.write(mapDir, retained = emptyList(), decodedJvms = listOf("run/worker-2"), pending = EnvironmentFingerprint.readPending(mapDir))
        assertEquals(same, state("UTC"), "recorded again in the same environment, by another test JVM")
        assertEquals(state("Asia/Tokyo"), state("Asia/Tokyo"))
        assertTrue(state("Asia/Tokyo") != state("Europe/Vienna"))
        // The variables the tests read are not among what a run has of its own: no two such runs are the same.
        val reads = strictReads()
        assertEquals(2, List(2) { environmentState(mapDir, reads) { started(environment = mapOf("TZ" to "UTC")) } }.toSet().size)
        assertTrue(state("Asia/Tokyo") != same)
        // Another recording's, in the zone this run has: a result found there was compared with something else.
        recordedUnder(started(environment = mapOf("TZ" to "Asia/Tokyo")))
        assertTrue(state("Asia/Tokyo") != same)
        assertEquals("unknown", environmentState(mapDir, rules()) { error("no launcher") }.substringBefore(' '))
    }

    @Test
    fun `under environmentReadsStrict a variable a test reads is compared, set or not, and no other is recorded`() {
        val rules = strictReads()
        val ci = mapOf("DB_MODE" to "a", "GITHUB_RUN_ID" to "1", "SESSION" to "x")
        val record = recordedReading(setOf("*", "DB_MODE", "DB_POOL"), ci)
        assertEquals(setOf("env:DB_MODE", "env:DB_POOL", "env:LANG", "env:LC_ALL", "env:TZ"), record.keys)
        assertFalse("GITHUB_RUN_ID" in mapFiles() || "SESSION" in mapFiles())

        assertEquals(Verdict.Matches, check(started(environment = ci + ("GITHUB_RUN_ID" to "2")), rules))
        val changed = assertIs<Verdict.Changed>(check(started(environment = ci + ("DB_MODE" to "b")), rules))
        assertContains(changed.reason, "env:DB_MODE has another value than when the map was recorded (compared as the tests read it, under environmentReadsStrict")
        assertContains(assertIs<Verdict.Changed>(check(started(), rules)).reason, "env:DB_MODE was set when the map was recorded and is not now")
        assertEquals("env:DB_POOL", assertIs<Verdict.Changed>(check(started(environment = ci + ("DB_POOL" to "9")), rules)).component)
        assertEquals(Verdict.Matches, check(started(environment = ci + ("DB_MODE" to "b")), rules()))

        // Recorded without it, a map does not say which variables its tests' results depend on.
        recordedUnder(started(environment = ci))
        assertContains(assertIs<Verdict.Changed>(check(started(environment = ci), rules)).reason, "environmentReadsStrict is set now and was not when")
    }

    /** A map whose tests read [rows] by path, each file to its digest or the word that stands for it. */
    private fun recordedByPath(vararg rows: Pair<String, String>) {
        File(mapDir, AgentContract.COVERAGE_FILE).writeText("")
        File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("another")
        EnvironmentFingerprint.saltOf(mapDir)
        CoverageDecoder.writeClasspathFilesTo(
            File(mapDir, CoverageDecoder.RESOURCE_DIGESTS_FILE), rows.associate { (path, form) -> "read-by-path:$path" to form } + ("read-by-path:#recorded" to "true"),
        )
    }

    private fun readsUpToDate(vararg stamped: String) = ReadByPath.upToDate(mapDir, dir, TrackedText(dir), stamped.toList(), narrows = true)

    @Test
    fun `the state of the files read tells the map's from others, and one map's from another's`() {
        val read = File(dir, "build/state.txt").apply { parentFile.mkdirs() }
        fun digestOf(content: String): String {
            read.writeText(content)
            return ReadByPath.now(listOf("build/state.txt"), dir, TrackedText(dir)).getValue("build/state.txt")
        }
        fun state(buildOutput: Boolean = true) = readsState(mapDir, dir, buildOutput, lineEndings = false)
        val (a, b) = digestOf("a") to digestOf("b")
        recordedByPath("build/state.txt" to a)
        read.writeText("a")
        val first = state()
        assertEquals(first, state())
        read.writeText("b")
        assertTrue(state() != first)
        assertEquals("", state(buildOutput = false))
        recordedByPath("build/state.txt" to b)
        assertTrue(state() != first, "the map's again, of another map")
        // Another salt, another state: a digest of a file named as secret only since is no use without the map.
        val salt = File(mapDir, EnvironmentFingerprint.SALT_FILE)
        val before = state()
        salt.delete()
        assertTrue(state() != state(), "without a salt nothing is shown that a guess can be tested against")
        EnvironmentFingerprint.saltOf(mapDir)
        assertTrue(state() != before)
        assertEquals("", readsState(File(dir, "none"), dir, buildOutput = true, lineEndings = true))
    }

    @Test
    fun `the state of the files read holds nothing of what a secret one holds, and its task runs all the same`() {
        val secret = File(dir, "build/env/.env").apply { parentFile.mkdirs() }
        fun state(content: String): String {
            secret.writeText(content)
            return readsState(mapDir, dir, buildOutput = true, lineEndings = false)
        }
        // Named as secret when recorded; and gone then, so that the map has no more than its path.
        for (form in listOf("hidden", "absent")) {
            recordedByPath("build/env/.env" to form)
            assertEquals(state("PIN=1234"), state("PIN=9876"), form)
            assertFalse(readsUpToDate(), form)
            assertFalse(ReadByPath.cacheable(mapDir), form)
        }
    }

    @Test
    fun `the state of the files read leaves out one the tests write, which stampedFiles may list`() {
        recordedByPath("build/out/report.txt" to "written")
        val report = File(dir, "build/out/report.txt").apply { parentFile.mkdirs(); writeText("1") }
        val first = readsState(mapDir, dir, buildOutput = true, lineEndings = false)
        report.writeText("2")
        assertEquals(first, readsState(mapDir, dir, buildOutput = true, lineEndings = false))
        assertTrue(readsUpToDate("build/out/*"))
        assertFalse(readsUpToDate())
    }

    @Test
    fun `a map without the zone names the setting that compares it, before any other of strict's`() {
        recordedUnder(started())
        val strict = EnvironmentFingerprint.Rules(
            emptyList(), emptyList(), "/work/checkout", "/home/ci/.gradle", "/home/ci",
            jvmArguments = true, zoneAndLocale = true, environmentReads = true, doFirstEnvironment = true,
        )
        val reason = assertIs<Verdict.Changed>(check(started().copy(localeFrom = MachineDefaults.LocaleFrom.ARGUMENTS), strict)).reason
        assertContains(reason, "zoneAndLocaleStrict compares tz.zone, and the map holds none")
        assertContains(assertIs<Verdict.Changed>(check(started(), strict)).reason, "zoneAndLocaleStrict compares locale, and the map holds none")
    }

    @Test
    fun `two JVMs whose tests read other variables are each compared by their own`() {
        val environment = mapOf("DB_MODE" to "a", "CACHE" to "on")
        recordedReading(setOf("DB_MODE"), environment, jvm = "first")
        recordedReading(setOf("CACHE"), environment, jvm = "second", retained = listOf("first"))
        assertEquals(Verdict.Matches, check(started(environment = environment), strictReads()))
        assertEquals("env:DB_MODE", assertIs<Verdict.Changed>(check(started(environment = environment + ("DB_MODE" to "b")), strictReads())).component)
        assertEquals("env:CACHE", assertIs<Verdict.Changed>(check(started(environment = environment + ("CACHE" to "off")), strictReads())).component)
    }

    @Test
    fun `a variable a pattern lists, unset when a test read it, is compared as unset`() {
        val rules = strictReads(include = listOf("CACHE_*"))
        recordedReading(setOf("CACHE_DIR"), emptyMap(), rules)
        assertEquals(Verdict.Matches, check(started(), rules))
        assertEquals(Verdict.Matches, check(started(), rules(include = listOf("CACHE_*"))))
        assertEquals("env:CACHE_DIR", assertIs<Verdict.Changed>(check(started(environment = mapOf("CACHE_DIR" to "x")), rules)).component)
    }

    @Test
    fun `a variable read in another case on Windows is kept secret by the name it has, and found`() {
        val view = started(environment = mapOf("DB_PIN" to "4711", "API_TOKEN" to "4711")).copy(osName = "Windows 11")
        val rules = strictReads(listed = listOf("DB_PIN"))
        EnvironmentFingerprint.writePending(mapDir, view, rules, rules.protection(null))
        val record = EnvironmentFingerprint.withReads(
            mapDir, EnvironmentFingerprint.readPending(mapDir), setOf("db_pin", "apitoken", "api_token"),
            EnvironmentFingerprint.Handed(view, rules), rules.protection(null),
        )!!
        assertEquals(listOf("set", "set"), listOf(record["env:db_pin"], record["env:api_token"]))
        // Another variable than any there, so unset.
        assertTrue(ValueDigests.isGuessable(record.getValue("env:apitoken")))
    }

    @Test
    fun `a read variable made from a listed secret under another name is withheld`() {
        val origins = object : NamedText.Origins {
            override fun of(place: String, value: String) =
                if (place == "SETUP") listOf(NamedText.Span(0, value.length, listOf("db.pin"))) else emptyList()
        }
        val view = started(environment = mapOf("SETUP" to "4711")).copy(origins = origins)
        val rules = strictReads(listed = listOf("db.pin"))
        EnvironmentFingerprint.writePending(mapDir, view, rules, rules.protection(null))
        val record = EnvironmentFingerprint.withReads(
            mapDir, EnvironmentFingerprint.readPending(mapDir), setOf("SETUP"), EnvironmentFingerprint.Handed(view, rules), rules.protection(null),
        )!!
        assertEquals("set", record["secret:env:SETUP/db.pin"])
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

    @Test
    fun `reads or an environment nobody knows leave the JVM without a fingerprint`() {
        recordedReading(null, mapOf("DB_MODE" to "a"))
        assertIs<Verdict.Unrecorded>(check(started(environment = mapOf("DB_MODE" to "a")), strictReads()))
        EnvironmentFingerprint.writePending(mapDir, started(), strictReads())
        assertEquals(null, EnvironmentFingerprint.withReads(mapDir, EnvironmentFingerprint.readPending(mapDir), emptySet(), null, strictReads().protection(null)))
    }

    @Test
    fun `a secret a test reads is withheld without a key, listed or not, keyed under one, and yoriwake's own key left out`() {
        val environment = mapOf(
            "API_TOKEN" to "hunter2", "PIN" to "hunter2", "TOOL_OPTS" to "password=hunter2 mode=a", ValueDigests.KEY_VARIABLE to key, "TOKEN_MODE" to "x",
        )
        val names = environment.keys
        val rules = strictReads(include = listOf("TOKEN_MODE"), listed = listOf("PIN"))
        val protection = rules.protection(null)
        val withheld = recordedReading(names, environment, rules, protection = protection)
        assertEquals(listOf("set", "set", "set"), listOf("env:API_TOKEN", "env:PIN", "secret:env:TOOL_OPTS/password").map(withheld::get))
        assertEquals(setOf("API_TOKEN", "password"), protection.withheld.toSet())
        // Listing a variable asks for it to be compared, as it always was.
        assertTrue(ValueDigests.isGuessable(withheld.getValue("env:TOKEN_MODE")))
        assertFalse(ValueDigests.KEY_VARIABLE in mapFiles() || "hunter" in mapFiles() || key in mapFiles())
        val other = environment + mapOf("API_TOKEN" to "hunter3", "PIN" to "hunter3")
        assertEquals(Verdict.Matches, check(started(environment = other), rules))
        assertEquals("env:TOOL_OPTS", assertIs<Verdict.Changed>(check(started(environment = environment + ("TOOL_OPTS" to "password=hunter2 mode=b")), rules)).component)

        recordedReading(names, environment, rules, key)
        assertEquals("env:API_TOKEN", assertIs<Verdict.Changed>(check(started(environment = other), rules, key)).component)
        assertIs<Verdict.Unrecorded>(check(started(environment = environment), rules))
        assertFalse(ValueDigests.KEY_VARIABLE in mapFiles() || "hunter" in mapFiles() || key in mapFiles())
    }

    @Test
    fun `under environmentReadsStrict explain names only what it cannot compare`() {
        recordedReading(setOf("DB_MODE", "API_TOKEN"), mapOf("API_TOKEN" to "x", "DB_MODE" to "a"))
        File(mapDir, AgentContract.ENV_READS_FILE).writeText("*\nAPI_TOKEN\nDB_MODE\n")
        val lines = EnvironmentFingerprint.uncomparedReads(mapDir, strictReads())
        assertEquals(2, lines.size, "$lines")
        assertContains(lines[0], "compared only by whether they are set, secret by their names: API_TOKEN; set YORIWAKE_FINGERPRINT_KEY")
        assertContains(lines[1], "a test read the whole environment; only the variables read by name")
    }

    private fun strictActions(reads: Boolean = false, key: Boolean = false) = EnvironmentFingerprint.Rules(
        emptyList(), listOf("CACHE_*"), "/work/checkout", "/home/ci/.gradle", "/home/ci",
        secretNames = if (key) listOf("api.pin") else emptyList(), environmentReads = reads, doFirstEnvironment = true,
    )

    /** A recording whose build's actions turned [before] into [after]. */
    private fun recordedAround(
        before: EnvironmentFingerprint.View, after: EnvironmentFingerprint.View, rules: EnvironmentFingerprint.Rules = strictActions(),
        own: List<String> = emptyList(), protection: ValueDigests.Protection = rules.protection(null),
    ): Map<String, String> {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("w", "1", "t") + "\n")
        EnvironmentFingerprint.writePending(mapDir, before, rules, protection)
        assertTrue(EnvironmentFingerprint.writeAfterActions(mapDir, after, rules, protection, own))
        EnvironmentFingerprint.write(mapDir, emptyList(), listOf("w"), EnvironmentFingerprint.readPending(mapDir))
        return EnvironmentFingerprint.recorded(mapDir).single()
    }

    private fun checkAfter(view: EnvironmentFingerprint.View, rules: EnvironmentFingerprint.Rules = strictActions(), key: String? = null) =
        EnvironmentFingerprint.check(mapDir, view, rules, key, afterActions = true).verdict

    @Test
    fun `under doFirstEnvironmentStrict what the build's actions set is compared after them, and before them as without it`() {
        val before = started("-Da=1", "-Dgone=1", environment = mapOf("CACHE_DIR" to "x"))
        fun after(mode: String) = started("-Da=1", "-Dmode=$mode", environment = mapOf("CACHE_SIZE" to "9"))
        val record = recordedAround(before, after("fast"))
        assertEquals(
            setOf("dofirst:sys:gone", "dofirst:sys:mode", "dofirst:env:CACHE_DIR", "dofirst:env:CACHE_SIZE"),
            record.keys.filter { it.startsWith("dofirst:") }.toSet(), "$record",
        )
        assertEquals(Verdict.Matches, check(before, strictActions()))
        assertEquals(Verdict.Matches, checkAfter(after("fast")))
        assertEquals("sys:mode", assertIs<Verdict.Changed>(checkAfter(after("slow"))).component)
        assertEquals("sys:mode", assertIs<Verdict.Changed>(checkAfter(started("-Da=1", environment = mapOf("CACHE_SIZE" to "9")))).component)
        // What the actions took away is a change once it stays.
        assertEquals("sys:gone", assertIs<Verdict.Changed>(checkAfter(started("-Da=1", "-Dgone=1", "-Dmode=fast", environment = mapOf("CACHE_SIZE" to "9")))).component)
        // Off, and compared as every run compares it.
        val off = rules(include = listOf("CACHE_*"))
        assertEquals(Verdict.Matches, check(before, off))
        assertEquals("sys:a", assertIs<Verdict.Changed>(check(started("-Da=2", "-Dgone=1", environment = mapOf("CACHE_DIR" to "x")), off)).component)
    }

    @Test
    fun `under doFirstEnvironmentStrict a map no last look saw runs everything before the actions, where it records again`() {
        recordedUnder(started("-Da=1"), strictActions())
        assertContains(assertIs<Verdict.Changed>(check(started("-Da=1"), strictActions())).reason, "doFirstEnvironmentStrict is set now and was not when")
        assertFalse(EnvironmentFingerprint.writeAfterActions(File(dir, "none").apply { mkdirs() }, started(), strictActions()))
    }

    @Test
    fun `the parallel switches a recording turns off itself are no action of the build's`() {
        val switch = "junit.jupiter.execution.parallel.enabled"
        val record = recordedAround(started("-D$switch=true"), started("-D$switch=false"), own = listOf(switch))
        assertEquals("not-known", record["dofirst:sys:$switch"])
        assertEquals(Verdict.Matches, checkAfter(started("-D$switch=true")))
        // One an action sets: the recording cannot tell, and no selecting run may refuse for it every time.
        recordedAround(started(), started("-D$switch=false"), own = listOf(switch))
        assertEquals(Verdict.Matches, checkAfter(started("-D$switch=false")))
        assertEquals("sys:a", assertIs<Verdict.Changed>(checkAfter(started("-Da=1"))).component)
    }

    @Test
    fun `a secret an action sets is withheld without a key, listed or not, and compared under one`() {
        val protection = strictActions(key = true).protection(null)
        val after = started("-Dapi.token=hunter2", "-Dapi.pin=hunter2")
        val record = recordedAround(started(), after, strictActions(key = true), protection = protection)
        assertEquals("set", record["dofirst:sys:api.token"])
        assertEquals("set", record["dofirst:sys:api.pin"])
        assertEquals(setOf("api.token"), protection.withheld.toSet())
        assertTrue(protection.guessable.isEmpty())
        assertEquals(Verdict.Matches, checkAfter(started("-Dapi.token=hunter3", "-Dapi.pin=hunter3"), strictActions(key = true)))

        recordedAround(started(), after, protection = strictActions().protection(key))
        assertEquals("sys:api.token", assertIs<Verdict.Changed>(checkAfter(started("-Dapi.token=hunter3", "-Dapi.pin=hunter2"), key = key)).component)
        assertFalse("hunter" in mapFiles())
    }

    @Test
    fun `a variable the tests read is compared as the actions leave it`() {
        val rules = strictActions(reads = true)
        fun view(mode: String?) = started(environment = listOfNotNull(mode?.let { "DB_MODE" to it }).toMap())
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("w", "1", "t") + "\n")
        EnvironmentFingerprint.writePending(mapDir, view(null), rules)
        EnvironmentFingerprint.writeAfterActions(mapDir, view("a"), rules)
        val folded = EnvironmentFingerprint.withReads(
            mapDir, EnvironmentFingerprint.readPending(mapDir), setOf("DB_MODE", "CACHE_DIR"),
            EnvironmentFingerprint.Handed(view(null), rules, view("a")), rules.protection(null),
        )
        EnvironmentFingerprint.write(mapDir, emptyList(), listOf("w"), folded)
        assertEquals(Verdict.Matches, check(view(null), rules))
        assertEquals(Verdict.Matches, checkAfter(view("a"), rules))
        assertEquals("env:DB_MODE", assertIs<Verdict.Changed>(checkAfter(view("b"), rules)).component)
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

    private fun place(
        zone: String = "Europe/Vienna", locale: String = "de-AT", os: String = "6.8.0-1015-azure", user: String = "ci", home: String = "/home/ci",
        secret: ByteArray? = ByteArray(32) { 7 },
    ) = MachineDefaults({ zone }, { locale }, { mapOf("os.version" to os, "user.name" to user, "user.home" to home) }, { _, _ -> secret })

    /** The rules of the build on that machine, which take its own home and OS version out of the values they compare. */
    private fun rulesOn(machine: MachineDefaults) = machine.facts().let {
        EnvironmentFingerprint.Rules(emptyList(), emptyList(), "/work/checkout", "/gradle", it.getValue("user.home"), it.getValue("os.version"))
    }

    private fun recordedIn(machine: MachineDefaults, view: EnvironmentFingerprint.View = view(), jvm: String = "run/worker-1", retained: List<String> = emptyList()) {
        File(mapDir, AgentContract.POSITIONS_FILE).writeText((retained + jvm).joinToString("") { Tsv.join(it, "1", "[engine:junit-jupiter]/[class:A]") + "\n" })
        EnvironmentFingerprint.writePending(mapDir, view, rulesOn(machine), machine = machine)
        EnvironmentFingerprint.write(mapDir, retained, listOf(jvm), EnvironmentFingerprint.readPending(mapDir))
    }

    private fun placeOn(machine: MachineDefaults, view: EnvironmentFingerprint.View = view()) =
        EnvironmentFingerprint.checkPlace(mapDir, view, rulesOn(machine), machine)

    @Test
    fun `a map recorded in another place is told by each fact alone, and a selecting run there still matches`() {
        recordedIn(place())
        assertEquals(Verdict.Matches, placeOn(place()))
        mapOf(
            "time zone" to place(zone = "Etc/UTC"), "locale" to place(locale = "en-US"), "os.version" to place(os = "6.8.0-1020-azure"),
            "user.name" to place(user = "dev"), "user.home" to place(home = "/root"),
        ).forEach { (what, elsewhere) ->
            val reason = assertIs<Verdict.Changed>(placeOn(elsewhere), what).reason
            assertContains(reason, what)
            assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, view(), rulesOn(elsewhere), null, elsewhere).verdict, what)
        }
        assertFalse(listOf("Europe/Vienna", "6.8.0", "/home/ci").any { it in mapFiles() }, mapFiles())
    }

    /** What the map in [mapDir] keeps of its place, by component. */
    private fun placeForms() = EnvironmentFingerprint.recorded(mapDir).single().filterKeys { it.startsWith("place.") }

    @Test
    fun `whoever reads the map cannot confirm a guess of where it was recorded`() {
        recordedIn(place())
        val salt = EnvironmentFingerprint.saltOf(mapDir)
        val held = placeForms()
        val guesses = mapOf(
            "place.zone" to "Europe/Vienna", "place.locale" to "de-AT", "place.os.version" to "6.8.0-1015-azure",
            "place.user.name" to "ci", "place.user.home" to "/home/ci",
        )
        assertEquals(guesses.keys, held.keys)
        for ((name, guess) in guesses) {
            assertFalse(EnvironmentFingerprint.digest(salt, name, guess) in held.getValue(name), name)
            assertFalse(ValueDigests.hmac(salt, name, guess) in held.getValue(name), name)
        }
        // The same place and salt under another clone's secret: nothing the map holds decides the form.
        recordedIn(place(secret = ByteArray(32) { 8 }))
        val other = placeForms()
        assertTrue(held.none { (name, form) -> other[name] == form }, "$held $other")
        assertIs<Verdict.Changed>(placeOn(place()))
    }

    @Test
    fun `without the clone's secret nothing of the place is kept, and nothing is taken for known`() {
        recordedIn(place(secret = null))
        assertEquals(emptyMap(), placeForms())
        assertContains(assertIs<Verdict.Unrecorded>(placeOn(place())).reason, "does not say in which time zone")
        recordedIn(place())
        assertContains(assertIs<Verdict.Unrecorded>(placeOn(place(secret = null))).reason, "no secret of yoriwake's")
    }

    @Test
    fun `a listed fact of the place is withheld, or compared under the key alone`() {
        fun rules(vararg secret: String) = EnvironmentFingerprint.Rules(
            emptyList(), emptyList(), "/work/checkout", "/gradle", "/home/ci", "6.8.0-1015-azure", secretNames = secret.toList(),
        )
        fun record(rules: EnvironmentFingerprint.Rules, key: String?) {
            File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("run/worker-1", "1", "[engine:junit-jupiter]/[class:A]") + "\n")
            EnvironmentFingerprint.writePending(mapDir, view(), rules, rules.protection(key), place())
            EnvironmentFingerprint.write(mapDir, emptyList(), listOf("run/worker-1"), EnvironmentFingerprint.readPending(mapDir))
        }
        fun check(rules: EnvironmentFingerprint.Rules, key: String?, machine: MachineDefaults = place()) =
            EnvironmentFingerprint.checkPlace(mapDir, view(), rules, machine, key)
        val listed = rules("user.name")

        record(listed, null)
        assertEquals("set", placeForms()["place.user.name"])
        assertContains(assertIs<Verdict.Unrecorded>(check(listed, null)).reason, "secretNames lists user.name")
        // Another fact that differs is still told.
        assertIs<Verdict.Changed>(check(listed, null, place(zone = "Etc/UTC")))
        record(rules("user.*"), null)
        assertEquals(setOf("place.zone", "place.locale", "place.user.name", "place.user.home"), placeForms().filterValues { it == "set" }.keys)

        val key = "0123456789abcdef0123456789abcdef"
        record(listed, key)
        assertTrue(placeForms().getValue("place.user.name").startsWith("hmac:"))
        assertEquals(Verdict.Matches, check(listed, key))
        assertIs<Verdict.Changed>(check(listed, key, place(user = "dev")))
        assertContains(assertIs<Verdict.Unrecorded>(check(listed, null)).reason, "YORIWAKE_FINGERPRINT_KEY")
    }

    @Test
    fun `a home given to the build's own JVM is not the test JVM's`() {
        val variables = mapOf("HOME" to "/home/dev", "USER" to "dev")::get
        assertEquals(System.getProperty("user.home"), MachineDefaults.factsOf(listOf("-Xmx1g"), variables)["user.home"])
        val given = MachineDefaults.factsOf(listOf("-Duser.home=/tmp/maven-home", "-Duser.name=x"), variables)
        assertEquals("/home/dev", given["user.home"])
        assertEquals("dev", given["user.name"])
    }

    @Test
    fun `every test JVM of the map counts for its place`() {
        recordedIn(place(zone = "Etc/UTC"), jvm = "run/worker-1")
        recordedIn(place(), jvm = "run/worker-2", retained = listOf("run/worker-1"))
        assertIs<Verdict.Changed>(placeOn(place()))
        assertIs<Verdict.Changed>(placeOn(place(zone = "Etc/UTC")))
    }

    @Test
    fun `a zone the build sets is no fact of the place`() {
        val pinned = view(environment = mapOf("TZ" to "UTC"))
        recordedIn(place(), pinned)
        assertEquals(Verdict.Matches, placeOn(place(zone = "Asia/Tokyo"), pinned))
        assertIs<Verdict.Changed>(placeOn(place()))
    }

    @Test
    fun `a map that does not say where it was recorded is not known to be from here`() {
        recordedIn(place())
        val blocks = File(mapDir, AgentContract.ENVIRONMENT_FINGERPRINTS_FILE)
        val rows = blocks.readLines().map { Tsv.split(it).toList() }.filterNot { it[1].startsWith("place.") }
        val id = EnvironmentFingerprint.idOf(rows.associate { it[1] to it[2] })
        blocks.writeText(rows.joinToString("") { Tsv.join(id, it[1], it[2]) + "\n" })
        File(mapDir, AgentContract.ENVIRONMENT_FILE).writeText(Tsv.join("run/worker-1", id) + "\n")
        assertIs<Verdict.Unrecorded>(placeOn(place()))
        assertEquals(Verdict.Matches, EnvironmentFingerprint.check(mapDir, view(), rules()).verdict)
    }

    @Test
    fun `what the build's own first actions change is no change of the place`() {
        EnvironmentFingerprint.writePending(mapDir, view(), rulesOn(place()), machine = place())
        val before = EnvironmentFingerprint.readPending(mapDir)!!.filterKeys { it.startsWith("place.") }
        assertTrue(EnvironmentFingerprint.writeAfterActions(mapDir, view(jvmArgs = listOf("-Dfeature.x=off")), rulesOn(place()), machine = place()))
        val after = EnvironmentFingerprint.readPending(mapDir)!!
        assertEquals(before, after.filterKeys { "place." in it })
    }
}
