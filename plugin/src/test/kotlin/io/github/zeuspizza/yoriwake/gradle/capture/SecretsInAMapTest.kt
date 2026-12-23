package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What somebody who reads a map and a selection record, and knows everything of the build but one
 * short secret, can do with it: recompute every digest with the right value in it. None in the files
 * is the one that comes out, once the secret's names are listed or a key is set.
 */
class SecretsInAMapTest {

    @TempDir
    lateinit var dir: File

    private val mapDir by lazy { File(dir, "map").apply { mkdirs() } }
    private val secret = "hunter2"
    private val key = "0123456789abcdef0123456789abcdef"

    private val arguments = listOf("-Ddb.password=$secret", "-Dfeature=on")
    private val option = "-javaagent:/opt/probe.jar=mode=fast,token=$secret,port=1"
    private val environment = mapOf("API_TOKEN" to secret, "LANG" to "C", ValueDigests.KEY_VARIABLE to key)

    private fun rules(secretNames: List<String>) =
        EnvironmentFingerprint.Rules(emptyList(), listOf("API_TOKEN", "YORIWAKE_*"), "/work", "/g", "/home/ci", secretNames = secretNames)

    private fun sha(text: String) = EnvironmentFingerprint.hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

    /** Records the secret in every place a map and a selection record hold a value, under [protection]. */
    private fun record(secretNames: List<String>, protection: ValueDigests.Protection) {
        mapDir.mkdirs()
        val rules = rules(secretNames)
        File(mapDir, AgentContract.POSITIONS_FILE).writeText(Tsv.join("w", "1", "t") + "\n")
        val view = EnvironmentFingerprint.View("21", "v", null, "Linux", "amd64", arguments + option, environment)
        EnvironmentFingerprint.writePending(mapDir, view, rules, protection)
        EnvironmentFingerprint.write(mapDir, emptyList(), listOf("w"), EnvironmentFingerprint.readPending(mapDir))
        val properties = NamedText.ofArguments(arguments)
        val options = NamedText.ofArguments(listOf(option))
        val inputs = TestInputs.View(
            mapOf(
                "env:API_TOKEN" to secret, "env:${ValueDigests.KEY_VARIABLE}" to key, "property:apiToken" to secret,
                "file:.env" to sha(secret), "system-properties" to properties.text, "jvm-args" to options.text,
            ),
            named = mapOf("system-properties" to properties.spans, "jvm-args" to options.spans),
        )
        TestInputs.writePending(mapDir, inputs, rules, protection)
        TestInputs.write(mapDir, emptyList(), listOf("w"), TestInputs.readPending(mapDir))
        val sha = sha(secret)
        val state = WorkingTree.hiddenForm(mapDir, protection, ".env", sha)?.let(WorkingTree::Hidden) ?: WorkingTree.Present("7,1,1,1", 1, sha)
        File(mapDir, WorkingTree.SNAPSHOT_FILE).writeText(WorkingTree.render(WorkingTree.Snapshot(1, mapOf(".env" to state))))
        File(mapDir, AgentContract.SELECTION_FILE).writeText(
            SelectionRecord.configurationDigest(mapOf("db.password" to secret), listOf(option), emptyList(), null, protection),
        )
    }

    /** Every digest the right guess gives, by where a reader would look for it. */
    private fun guesses(): Map<String, String> {
        val salt = EnvironmentFingerprint.readSalt(mapDir)!!
        fun salted(component: String, value: String) = component to EnvironmentFingerprint.digest(salt, component, value)
        return mapOf(
            salted("sys:db.password", secret), salted("env:API_TOKEN", secret), salted("property:apiToken", secret),
            salted("file:.env", sha(secret)), salted("system-properties", arguments.joinToString("\u0000")), salted("jvm-args", option),
            salted("secret:system-properties/db.password", secret), salted("secret:jvm-args/token", secret),
            salted("worktree:.env", sha(secret)), "worktree-snapshot" to sha(secret),
            "selection.tsv" to SelectionRecord.configurationDigest(mapOf("db.password" to secret), listOf(option), emptyList(), null),
        )
    }

    private fun hexIn(text: String) = Regex("[0-9a-f]{64}").findAll(text).map { it.value }

    /** The value on its own, unsalted or under the salt and any component's name, wherever it might have been written. */
    private fun anyDigestOfTheSecret(): Set<String> {
        val salt = EnvironmentFingerprint.readSalt(mapDir)!!
        val names = File(mapDir, TestInputs.BLOCKS_FILE).readLines().map { Tsv.split(it)[1] } +
            File(mapDir, AgentContract.ENVIRONMENT_FINGERPRINTS_FILE).readLines().map { Tsv.split(it)[1] } + ""
        return listOf(secret, sha(secret)).flatMap { value ->
            listOf(sha(value)) + names.map { EnvironmentFingerprint.digest(salt, it, value) }
        }.toSet() + sha(secret)
    }

    private fun files() = mapDir.walk().filter(File::isFile).associate { it.name to it.readText() }

    private fun found(): Set<String> = files().values.joinToString("\n").let { text -> guesses().filterValues { it in text }.keys }

    @Test
    fun `without a protection the right guess is found in every place`() {
        record(emptyList(), ValueDigests.Protection(emptyList(), null))
        assertEquals(guesses().keys.filterNot { it.startsWith("secret:") || it.startsWith("worktree:") }.toSet(), found())
    }

    @Test
    fun `with a key, or with the names listed, the right guess is found nowhere and neither the value nor the key is written`() {
        val names = listOf("db.password", "API_TOKEN", "apiToken", "token", ".env")
        for ((listed, protection) in listOf(
            emptyList<String>() to ValueDigests.Protection(emptyList(), key),
            names to ValueDigests.Protection(names, key),
            names to ValueDigests.Protection(names, null),
        )) {
            record(listed, protection)
            assertEquals(emptySet(), found(), "$listed")
            files().forEach { (name, text) ->
                assertFalse(secret in text, "$name holds the value")
                assertFalse(key in text || sha(key) in text, "$name holds the key")
                hexIn(text).forEach { assertFalse(it in anyDigestOfTheSecret(), "$name holds a digest of the value") }
                assertFalse("${"env:"}${ValueDigests.KEY_VARIABLE}" in text, "$name holds a component of the key's variable")
            }
            assertTrue(protection.guessable.isEmpty())
            mapDir.deleteRecursively()
        }
    }

    @Test
    fun `what the settings that widen the comparison add holds no digest the right guess matches, with a key, listed or with neither`() {
        val toolOptions = "-Dapi.token=$secret -Xss2m"
        val before = EnvironmentFingerprint.View(
            "21", "v", null, "Linux", "amd64", emptyList(), mapOf("JAVA_TOOL_OPTIONS" to toolOptions, "API_TOKEN" to secret, ValueDigests.KEY_VARIABLE to key),
            arguments = listOf(option),
        )
        val after = before.copy(jvmArgs = listOf("-Dlate.password=$secret"), environment = before.environment + ("LATE_TOKEN" to secret))
        val names = listOf("token", "api.token", "API_TOKEN", "late.password", "LATE_TOKEN")
        for ((listed, held) in listOf(emptyList<String>() to key, names to key, names to null, emptyList<String>() to null)) {
            mapDir.mkdirs()
            val rules = EnvironmentFingerprint.Rules(
                emptyList(), emptyList(), "/work", "/g", "/home/ci", secretNames = listed,
                jvmArguments = true, zoneAndLocale = true, environmentReads = true, doFirstEnvironment = true,
            )
            val protection = rules.protection(held)
            EnvironmentFingerprint.writePending(mapDir, before, rules, protection)
            EnvironmentFingerprint.writeAfterActions(mapDir, after, rules, protection)
            ValueDigests.writeNoted(mapDir, protection)
            val folded = EnvironmentFingerprint.withReads(
                mapDir, EnvironmentFingerprint.readPending(mapDir), before.environment.keys + "LATE_TOKEN",
                EnvironmentFingerprint.Handed(before, rules, after), protection,
            )!!
            EnvironmentFingerprint.write(mapDir, emptyList(), listOf("w"), folded)
            listOf("env:API_TOKEN", "dofirst:env:LATE_TOKEN", "dofirst:sys:late.password", "secret:jvm:arguments/token", "secret:env:JAVA_TOOL_OPTIONS/api.token")
                .forEach { assertTrue(it in folded, "$it is not recorded: $folded") }

            val salt = EnvironmentFingerprint.readSalt(mapDir)!!
            val components = folded.keys.flatMap { listOf(it, it.removePrefix("dofirst:"), it.removePrefix("secret:")) } + ""
            val right = listOf(secret, option, toolOptions, "-Dapi.token=$secret").flatMap { value ->
                listOf(sha(value)) + components.map { EnvironmentFingerprint.digest(salt, it, value) }
            }.toSet()
            files().forEach { (name, text) ->
                assertFalse(secret in text || key in text || ValueDigests.KEY_VARIABLE in text, "$name holds a value or the key")
                hexIn(text).forEach { assertFalse(it in right, "$name holds a digest of the value ($listed, ${held != null})") }
            }
            assertTrue(protection.guessable.isEmpty(), "${protection.guessable}")
            mapDir.deleteRecursively()
        }
    }

    @Test
    fun `a property left out of the environment comparison and listed is in no digest a guess matches`() {
        val rules = EnvironmentFingerprint.Rules(listOf("db.password"), emptyList(), "/work", "/g", "/home/ci", secretNames = listOf("db.password"))
        val properties = NamedText.ofArguments(arguments)
        val view = TestInputs.View(mapOf("system-properties" to properties.text), named = mapOf("system-properties" to properties.spans))
        TestInputs.writePending(mapDir, view, rules, rules.protection(null))
        EnvironmentFingerprint.writePending(
            mapDir, EnvironmentFingerprint.View("21", "v", null, "Linux", "amd64", arguments, emptyMap()), rules, rules.protection(null),
        )
        assertEquals(emptySet(), found())
    }
}
