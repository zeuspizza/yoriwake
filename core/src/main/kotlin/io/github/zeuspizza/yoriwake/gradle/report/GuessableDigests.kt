package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.SecretParts
import io.github.zeuspizza.yoriwake.gradle.capture.TestInputs
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import java.io.File

/** Which secrets a map holds a digest of that whoever reads the map can test guesses against, by name. */
internal object GuessableDigests {

    /**
     * The names among [mapDir]'s values that look secret, or that [secret] lists, whose digest anybody
     * can recompute, sorted. [properties] are the names of the task's system properties now: a digest
     * of all of them together does not name the ones in it.
     */
    fun names(mapDir: File, properties: Collection<String>, secret: List<String>): List<String> {
        // Without a key: a listed name counts whatever its form should be now.
        val listed = ValueDigests.Protection(secret, null)
        fun isSecret(name: String) = listed.secretName(listOf(name)) != null || ValueDigests.looksSecret(name)
        fun isSecretFile(path: String) = listed.hidesFile(path) || ValueDigests.looksSecretFile(path)
        val found = sortedSetOf<String>()
        val environment = EnvironmentFingerprint.recorded(mapDir)
        // Compared by a form nobody can guess from, so it is hidden from the joined texts too.
        val hidden = environment.flatMap { record -> record.filterValues { !ValueDigests.isGuessable(it) }.keys }.toSet()
        fun add(components: Map<String, String>, prefix: String, isSecret: (String) -> Boolean) =
            components.filter { (name, form) -> name.startsWith(prefix) && ValueDigests.isGuessable(form) }
                .keys.map { it.removePrefix(prefix) }.filterTo(found, isSecret)
        environment.forEach { record ->
            for (prefix in listOf("sys:", "env:")) {
                add(record, prefix, ::isSecret)
                add(record, EnvironmentFingerprint.AFTER_ACTIONS + prefix, ::isSecret)
            }
        }
        TestInputs.recorded(mapDir).forEach { record ->
            add(record, "env:", ::isSecret)
            add(record, "property:", ::isSecret)
            listOf("file:", TestInputs.DEPENDENCY_OUTPUT, TestInputs.BUILT_READ, TestInputs.TRACKED_READ).forEach { add(record, it, ::isSecretFile) }
            if (JOINED.any(record::containsKey)) properties.filterTo(found) { name ->
                isSecret(name) && "sys:$name" !in hidden && JOINED.none { SecretParts.nameOf(it, name) in record }
            }
        }
        val snapshot = File(mapDir, WorkingTree.SNAPSHOT_FILE)
        runCatching { snapshot.takeIf(File::isFile)?.readText()?.let(WorkingTree::parse) }.getOrNull()?.entries.orEmpty()
            .filterValues { it is WorkingTree.Present }.keys.filterTo(found, ::isSecretFile)
        return found.toList()
    }

    /** The components that join system properties the test task or execution passes, on either host. */
    private val JOINED = listOf("system-properties", "arg-line", "configuration")

    /** The doctor's finding for a task's map, or null when it holds none. */
    fun finding(facts: Doctor.TaskFacts, mapDir: File): Doctor.Finding? {
        val secret = facts.settings[SettingsCatalog.secretNames]
        val names = names(mapDir, facts.systemProperties, secret).ifEmpty { return null }
        val listed = ValueDigests.Protection(secret, null)
        val unlisted = names.filter { listed.secretName(listOf(it)) == null }
        val one = names.size == 1
        return Doctor.Finding(
            Doctor.Token.SECRET_DIGESTED.token, Doctor.Severity.INFO,
            "the map holds a digest of ${names.size} ${if (one) "value whose name is" else "values whose names are"} a secret's " +
                "(${ValueDigests.listNames(names)}): whoever reads the map can test a guess against ${if (one) "it" else "them"}",
            if (unlisted.isEmpty()) {
                "secretNames lists ${if (one) "it" else "them"} already; the next recording of the whole task replaces the digest"
            } else {
                line(unlisted.first(), facts.host) + (if (unlisted.size > 1) ", and so for each" else "") +
                    ": the next recording then keeps the value out of the map, and a new value then runs no test. To have " +
                    "a new value still run tests, set ${ValueDigests.KEY_VARIABLE} (openssl rand -hex 32) as a CI secret"
            },
            source = Doctor.Source.MAP,
        )
    }

    private fun line(name: String, host: Doctor.Host) = when (host) {
        Doctor.Host.GRADLE -> "yoriwake { secretNames.add(\"$name\") }"
        Doctor.Host.MAVEN -> "<secretNames><name>$name</name></secretNames>"
    }
}
