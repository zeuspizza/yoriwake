package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.Glob
import io.github.zeuspizza.yoriwake.agent.select.PathGlob
import java.io.File
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * How a map stores a value it compares, and how a run compares one with it.
 *
 * A digest salted with the map's own salt can be recomputed by whoever reads the map, so a short or
 * common value can be guessed from it. That is no loss for `DB_MODE=test`, and it is for a password:
 * a value whose name is secret is kept keyed, comparable only with a key the map does not hold, or
 * withheld, saying only whether it is set.
 */
internal object ValueDigests {

    /**
     * The environment variable the key is read from, never a property: a command line shows in
     * process lists and build scans.
     */
    const val KEY_VARIABLE = "YORIWAKE_FINGERPRINT_KEY"

    /** A record's own component saying which names were listed and which key was used; compared by no check. */
    const val PROTECTION = "protection"

    private const val MIN_KEY_LENGTH = 32

    /** Fewer different characters than any random key has: one of a repeated character can be guessed. */
    private const val MIN_KEY_CHARACTERS = 8
    private const val KEYED = "hmac:"
    private const val SET = "set"
    private const val EMPTY = "empty"
    private const val UNSET = "unset"
    private const val UNREADABLE = "unreadable"

    /** A withheld part whose end in the text was a guess, so that what follows the secret may be in it. */
    private const val UNTOLD = "untold"

    /** The key [variable] holds, null when it is unset or empty: a fork's pull request is given an empty one. */
    fun key(variable: String? = System.getenv(KEY_VARIABLE)): String? {
        val key = variable?.takeIf(String::isNotEmpty) ?: return null
        // Never quotes the value.
        require(key.length >= MIN_KEY_LENGTH) {
            "[yoriwake] $KEY_VARIABLE is shorter than $MIN_KEY_LENGTH characters, and a key that can be guessed " +
                "protects nothing. Create one with `openssl rand -hex 32` and keep it as a CI secret."
        }
        require(key.toSet().size >= MIN_KEY_CHARACTERS) {
            "[yoriwake] $KEY_VARIABLE repeats fewer than $MIN_KEY_CHARACTERS characters, and a key that can be guessed " +
                "protects nothing. Create one with `openssl rand -hex 32` and keep it as a CI secret."
        }
        return key
    }

    /** [key], and null for one too short, which the run that would use it has already failed on. */
    fun keyOrNull(): String? = runCatching { key() }.getOrNull()

    /** Whether [name] is the key's own variable, on Windows in any case; nothing is recorded of it. */
    fun isKeyVariable(name: String) = name.equals(KEY_VARIABLE, ignoreCase = true)

    private val WORD = Regex("""\p{Lu}+(?!\p{Ll})|\p{Lu}?\p{Ll}+""")
    private val SECRET_WORDS = setOf(
        "password", "passwd", "passphrase", "secret", "secrets", "token", "tokens", "credential", "credentials", "apikey",
    )

    /** Run together with another word, as `PGPASSWORD` is, they are still what the word ends with. */
    private val SECRET_ENDINGS = listOf(
        "password", "passwords", "passwd", "passphrase", "passphrases", "apikey", "secretkey", "accesskey", "privatekey",
    )
    private val KEY_KINDS = setOf("api", "access", "private", "signing", "encryption")

    /** Whether [name] reads as a secret's, by its words: `apiToken` does, `tokenizer.path` and `PWD` do not. */
    fun looksSecret(name: String): Boolean {
        val words = WORD.findAll(name).map { it.value.lowercase() }.toList()
        return words.any { word -> word in SECRET_WORDS || SECRET_ENDINGS.any(word::endsWith) } ||
            words.zipWithNext().any { (kind, key) -> kind in KEY_KINDS && key == "key" }
    }

    /** Whether the file at [path] is an environment file, `.env` or `.env.<name>`. */
    fun looksSecretFile(path: String): Boolean =
        path.substringAfterLast('/').let { it == ".env" || it.startsWith(".env.") }

    /** What is stored of [value] under [key], in the map [salt] belongs to. */
    internal fun keyed(key: String, salt: ByteArray, component: String, value: String): String {
        val derived = mapKey(key, salt)
        return KEYED + idOf(derived) + ":" + hmac(derived, component, value)
    }

    /** What is stored of a withheld [value], and of a keyed one that is unset or empty. */
    internal fun presence(value: String?) = if (value == null) UNSET else if (value.isEmpty()) EMPTY else SET

    /** Which key [key] is in the map [salt] belongs to, without telling it; null without one. */
    internal fun keyId(key: String?, salt: ByteArray): String? = key?.let { idOf(mapKey(it, salt)) }

    /** A key of the map's own, so that equal secrets in two maps are not seen to be equal. */
    private fun mapKey(key: String, salt: ByteArray) =
        mac(key.toByteArray(Charsets.UTF_8), "yoriwake-fingerprint-1\u0000".toByteArray(Charsets.UTF_8) + salt)

    private fun idOf(derived: ByteArray) = EnvironmentFingerprint.hex(mac(derived, "id".toByteArray(Charsets.UTF_8))).take(8)

    internal fun hmac(key: ByteArray, component: String, value: String): String =
        EnvironmentFingerprint.hex(mac(key, "$component\u0000$value".toByteArray(Charsets.UTF_8)))

    internal fun mac(key: ByteArray, message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(message) }

    /** Beside the map until the decode: the names a recording left guessable, for its one line about them. */
    private const val GUESSABLE_PENDING_FILE = "guessable-names.pending"

    /** As [GUESSABLE_PENDING_FILE], the names whose values it withheld though nobody listed them. */
    private const val WITHHELD_PENDING_FILE = "withheld-names.pending"

    /** Leaves the names [protection] noted for the decode of this run, or nothing of an earlier run's when there are none. */
    fun writeNoted(mapDir: File, protection: Protection) {
        for ((name, names) in listOf(GUESSABLE_PENDING_FILE to protection.guessable, WITHHELD_PENDING_FILE to protection.withheld)) {
            val file = File(mapDir, name)
            if (names.isEmpty()) file.delete() else writeAtomically(file, names.joinToString("") { Tsv.escape(it) + "\n" })
        }
    }

    /** As [writeNoted], beside the names another action of this run left. */
    fun addNoted(mapDir: File, protection: Protection) {
        protection.guessable += takeGuessable(mapDir)
        protection.withheld += takeWithheld(mapDir)
        writeNoted(mapDir, protection)
    }

    /** The guessable names [writeNoted] left, read once and removed. */
    fun takeGuessable(mapDir: File): List<String> = take(mapDir, GUESSABLE_PENDING_FILE)

    /** The withheld names [writeNoted] left, read once and removed. */
    fun takeWithheld(mapDir: File): List<String> = take(mapDir, WITHHELD_PENDING_FILE)

    private fun take(mapDir: File, name: String): List<String> = File(mapDir, name).let { file ->
        runCatching { file.takeIf(File::isFile)?.readLines()?.filter(String::isNotEmpty)?.map(Tsv::unescape) }.getOrNull().orEmpty()
            .also { runCatching { file.delete() } }
    }

    /** [names], up to five of them and how many more. */
    fun listNames(names: Collection<String>): String =
        names.take(NAMED).joinToString(", ") + if (names.size > NAMED) " and ${names.size - NAMED} more" else ""

    private const val NAMED = 5

    enum class Match { SAME, DIFFERENT, NO_KEY, OTHER_KEY, UNTOLD }

    /** Whether a recorded [form] is one only a holder of the key can compare. */
    fun isKeyed(form: String) = form.startsWith(KEYED)

    /** Whether a recorded [form] says only that there was a value. */
    fun isWithheld(form: String) = form == SET

    private val SALTED = Regex("[0-9a-f]{64}")

    /** Whether a recorded [form] can be tested against a guess by whoever reads the map. */
    fun isGuessable(form: String) = SALTED.matches(form)

    /**
     * Whether [value] is the one [recorded] was made from, told by the recorded form alone: a map
     * keeps comparing as it was written whatever is listed, or whichever key is set, since.
     */
    fun compare(recorded: String, salt: ByteArray, key: String?, component: String, value: String?): Match {
        fun of(same: Boolean) = if (same) Match.SAME else Match.DIFFERENT
        return when {
            recorded == SET || recorded == EMPTY || recorded == UNSET -> of(recorded == presence(value))
            recorded == UNTOLD -> if (value.isNullOrEmpty()) Match.DIFFERENT else Match.UNTOLD
            isKeyed(recorded) -> when {
                // Told without the key: it was set and not empty.
                value.isNullOrEmpty() -> Match.DIFFERENT
                key == null -> Match.NO_KEY
                !recorded.startsWith(KEYED + keyId(key, salt) + ":") -> Match.OTHER_KEY
                else -> of(recorded == keyed(key, salt, component, value))
            }
            else -> of(recorded == EnvironmentFingerprint.digest(salt, component, value))
        }
    }

    /** Why [component] cannot be compared, for a [match] that is neither same nor different. */
    fun uncomparable(component: String, match: Match): String = when (match) {
        Match.UNTOLD -> "$component was withheld with text that may not be its own, whose change could not be told; " +
            // No one name covers all the arguments.
            (if (SecretParts.ownerOf(component) == EnvironmentFingerprint.JVM_ARGUMENTS) "" else "list the whole property or variable in secretNames, or ") +
            "set $KEY_VARIABLE"
        Match.OTHER_KEY -> "$component was recorded under $KEY_VARIABLE, which is another key here, so its value cannot be " +
            "compared until the map is recorded again"
        else -> "$component was recorded under $KEY_VARIABLE, which is not set here, so its value cannot be compared"
    }

    private val EMPTY_CONTENT = EnvironmentFingerprint.hex(MessageDigest.getInstance("SHA-256").digest(ByteArray(0)))

    /**
     * A file's content as a value, from [content], [TestInputs.contentOf]'s answer: null for an absent
     * file and empty for an empty one, whose digest everybody knows.
     */
    private fun fileValue(content: String): String? = when (content) {
        "absent" -> null
        EMPTY_CONTENT -> ""
        else -> content
    }

    /** [compare] for a file's [content]: outside the salted form, one that cannot be read is never the same. */
    fun compareFile(recorded: String, salt: ByteArray, key: String?, component: String, content: String): Match = when {
        isGuessable(recorded) -> compare(recorded, salt, key, component, content)
        content == UNREADABLE || recorded == UNREADABLE -> Match.DIFFERENT
        else -> compare(recorded, salt, key, component, fileValue(content))
    }

    /**
     * The names a team lists as secret, and the key when there is one: what a recording stores of each
     * value. [files] are the names listed anywhere in the build, as every map records the root's files.
     */
    class Protection(private val secretNames: List<String>, private val key: String?, private val files: List<String> = secretNames) {

        /** The names that look secret whose value was stored in a form a reader of the map can guess. */
        val guessable = sortedSetOf<String>()

        /** The names nobody listed whose value was withheld, as no run compared it before; without a key alone. */
        val withheld = sortedSetOf<String>()

        /** The same names and key, with no names noted. */
        fun unnoted() = Protection(secretNames, key, files)

        private fun listed(name: String) = isKeyVariable(name) || secretNames.any { Glob.matches(it.trim(), name) }

        /** `*` stays within one directory here: a glob written for variables names no source file. */
        private fun listedFile(path: String) = files.any { entry ->
            entry.trim().let { it == path || PathGlob.problem(it) == null && PathGlob.matches(it, path) }
        }

        /**
         * The one of [names], all naming one value, that keeps it out of a reader's reach; null leaves
         * the value salted. A name that only looks secret does so with a key: without one the value
         * stays comparable, as it always was, unless [comparedBefore] is false.
         */
        fun secretName(names: Collection<String>, file: Boolean = false, comparedBefore: Boolean = true): String? {
            val hidden = key != null || !comparedBefore
            return names.firstOrNull { name ->
                if (file) listedFile(name) || hidden && looksSecretFile(name) else listed(name) || hidden && looksSecret(name)
            }
        }

        /** [secretName] for a value about to be stored: notes in [withheld] one nobody listed. */
        fun hide(names: Collection<String>, file: Boolean = false, comparedBefore: Boolean = true): String? =
            secretName(names, file, comparedBefore)?.also { name ->
                if (key == null && !comparedBefore && !(if (file) listedFile(name) else listed(name))) withheld += name
            }

        /**
         * Notes in [guessable] that a value going by [names] was stored for anybody to compare, when one
         * looks secret; whether one did.
         */
        fun left(names: Collection<String>, file: Boolean = false): Boolean =
            names.firstOrNull { if (file) looksSecretFile(it) else looksSecret(it) }?.let { guessable += it } != null

        /** Whether the file at [path] is stored keyed or withheld. */
        fun hidesFile(path: String) = secretName(listOf(path), file = true) != null

        /** [hidesFile] of what a test read at [path] below [root], by every name it goes by ([TestInputs.namesOf]); notes one left guessable. */
        fun hidesRead(root: File, path: String): Boolean {
            val names = TestInputs.namesOf(root, path)
            return (secretName(names, file = true) != null).also { hidden -> if (!hidden) left(names, file = true) }
        }

        /** What is stored of a [value] [secretName] named; [openEnded] when where it ends in its text was a guess. */
        fun form(salt: ByteArray, component: String, value: String?, openEnded: Boolean = false): String = when {
            // The key's own value is not even digested under itself.
            key != null && !value.isNullOrEmpty() && value != key -> keyed(key, salt, component, value)
            openEnded && !value.isNullOrEmpty() -> UNTOLD
            else -> presence(value)
        }

        fun fileForm(salt: ByteArray, component: String, content: String): String =
            if (content == UNREADABLE) UNREADABLE else form(salt, component, fileValue(content))

        /**
         * What stands for a secret [value] named [name] in a selection record, which travels without the
         * map and so without its salt. Told apart from every text a value can be, and an [openEnded] one
         * that is withheld from every other record.
         */
        fun inRecord(name: String, value: String, openEnded: Boolean = false): String = "\u0000" + when {
            key != null && value.isNotEmpty() && value != key -> hmac(mac(key.toByteArray(Charsets.UTF_8), RECORD), name, value)
            openEnded && value.isNotEmpty() -> java.util.UUID.randomUUID().toString()
            else -> presence(value)
        }

        /**
         * What a record made with a key or listed names says of them, null with neither. A partial
         * recording drops the kept records that say otherwise: one can hide a secret in a joined digest.
         */
        fun marker(salt: ByteArray): String? {
            // Apart: a name another project lists hides that file here, and no value.
            val (names, paths) = listOf(secretNames, files).map { it.map(String::trim).distinct().sorted() }
            if (key == null && names.isEmpty() && paths.isEmpty()) return null
            return EnvironmentFingerprint.digest(
                salt, PROTECTION, (names + "\u0001" + paths + "\u0001" + keyId(key, salt).orEmpty()).joinToString("\u0000"),
            )
        }

        companion object {
            /** Hides nothing: what a build without a key or `secretNames` stores. */
            val NONE get() = Protection(emptyList(), null)

            private val RECORD = "yoriwake-selection-record-1".toByteArray(Charsets.UTF_8)
        }
    }
}

/** An environment without the key's own variable, of which nothing is recorded or stored. */
internal fun <V> Map<String, V>.withoutKey(): Map<String, V> = filterKeys { !ValueDigests.isKeyVariable(it) }
