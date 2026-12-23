package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests.Match
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a recording stores of a value and what each reader of the map can tell from it: anybody
 * compares a salted digest, only a holder of the key a keyed one, and nobody more of a withheld one
 * than whether it is set.
 */
class ValueDigestsTest {

    private val key = "0123456789abcdef0123456789abcdef"
    private val otherKey = "fedcba9876543210fedcba9876543210"
    private val salt = ByteArray(32) { it.toByte() }
    private val name = "env:DB"

    /** Says each place's whole value was made from another property, by place and property. */
    private fun madeFrom(vararg places: Pair<String, String>) = object : NamedText.Origins {
        override fun of(place: String, value: String) =
            places.filter { it.first == place }.map { NamedText.Span(0, value.length, listOf(it.second)) }
    }

    private fun protection(vararg listed: String, key: String? = null) = ValueDigests.Protection(listed.toList(), key)

    @Test
    fun `a listed name is hidden with a key or without, one that looks secret only with one, and any other never`() {
        assertEquals("DB", protection("DB").secretName(listOf("DB")))
        assertEquals("DB", protection("DB", key = key).secretName(listOf("DB")))
        assertEquals("API_TOKEN", protection(key = key).secretName(listOf("API_TOKEN")))
        assertNull(protection(key = key).secretName(listOf("DB_MODE")))

        val without = protection()
        assertNull(without.secretName(listOf("API_TOKEN")))
        assertNull(without.secretName(listOf("DB_MODE")))
        assertEquals(emptySet<String>(), without.guessable, "asking reports nothing")
        listOf("API_TOKEN", "DB_MODE").forEach { without.left(listOf(it)) }
        assertEquals(setOf<String>("API_TOKEN"), without.guessable, "only the name that looks secret is reported")
        assertEquals("API_TOKEN", without.secretName(listOf("API_TOKEN"), comparedBefore = false), "a comparison no release made")
    }

    @Test
    fun `a value under several names is hidden by whichever is secret`() {
        assertEquals("DB_TOKEN", protection("DB_TOKEN").secretName(listOf("db", "env.DB_TOKEN", "DB_TOKEN")))
    }

    @Test
    fun `a hidden value is keyed with a key and withheld without, unset and empty told apart in both`() {
        assertTrue(ValueDigests.isKeyed(protection(key = key).form(salt, name, "x")))
        assertEquals("set", protection("DB").form(salt, name, "x"))
        for (each in listOf(protection("DB"), protection("DB", key = key))) {
            assertEquals("empty", each.form(salt, name, ""))
            assertEquals("unset", each.form(salt, name, null))
        }
    }

    @Test
    fun `each reader tells of each form what its key allows, and never takes a missing key for a match`() {
        val salted = EnvironmentFingerprint.digest(salt, name, "x")
        val keyed = protection("DB", key = key).form(salt, name, "x")
        fun told(form: String, value: String?, key: String?) = ValueDigests.compare(form, salt, key, name, value)

        for (reader in listOf(null, key, otherKey)) {
            assertEquals(Match.SAME, told(salted, "x", reader))
            assertEquals(Match.DIFFERENT, told(salted, "y", reader))
            // What a fork without the secret has.
            assertEquals(Match.DIFFERENT, told(keyed, null, reader))
            assertEquals(Match.DIFFERENT, told(keyed, "", reader))
            assertEquals(Match.SAME, told("set", "y", reader))
            assertEquals(Match.DIFFERENT, told("set", "", reader))
            assertEquals(Match.DIFFERENT, told("empty", null, reader))
            assertEquals(Match.DIFFERENT, told("unset", "", reader))
        }
        assertEquals(Match.SAME, told(keyed, "x", key))
        assertEquals(Match.DIFFERENT, told(keyed, "y", key))
        assertEquals(Match.NO_KEY, told(keyed, "x", null))
        assertEquals(Match.OTHER_KEY, told(keyed, "x", otherKey))
    }

    @Test
    fun `one secret under two names or in two maps does not show as one`() {
        val here = protection(key = key)
        assertNotEquals(here.form(salt, "env:A", "x").substringAfterLast(':'), here.form(salt, "env:B", "x").substringAfterLast(':'))
        assertNotEquals(here.form(salt, name, "x"), here.form(ByteArray(32), name, "x"))
    }

    @Test
    fun `a file that cannot be read is never the same, and an empty one is not told by its known digest`() {
        val listed = protection(".env", key = key)
        val empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        assertEquals("empty", listed.fileForm(salt, "file:.env", empty))
        assertEquals("unset", listed.fileForm(salt, "file:.env", "absent"))
        assertEquals("unreadable", listed.fileForm(salt, "file:.env", "unreadable"))
        assertEquals(Match.DIFFERENT, ValueDigests.compareFile("unreadable", salt, key, "file:.env", "unreadable"))
        assertEquals(Match.DIFFERENT, ValueDigests.compareFile("set", salt, key, "file:.env", "unreadable"))
        assertEquals(Match.SAME, ValueDigests.compareFile("empty", salt, key, "file:.env", empty))
    }

    @Test
    fun `an empty key is none, and one short enough to guess fails without being shown`() {
        assertNull(ValueDigests.key(null))
        assertNull(ValueDigests.key(""))
        assertEquals(key, ValueDigests.key(key))
        val refused = assertThrows<IllegalArgumentException> { ValueDigests.key("hunter2-hunter2") }.message.orEmpty()
        assertContains(refused, "openssl rand -hex 32")
        assertFalse("hunter2" in refused, refused)
    }

    @Test
    fun `the key's own value is never digested, whatever carries it`() {
        assertEquals("set", protection("COPY", key = key).form(salt, "env:COPY", key))
        assertTrue(ValueDigests.isKeyVariable("YORIWAKE_FINGERPRINT_KEY"))
        assertEquals("YORIWAKE_FINGERPRINT_KEY", protection().secretName(listOf("x", "YORIWAKE_FINGERPRINT_KEY")))
    }

    @Test
    fun `a name looks secret by its words, not by letters in them`() {
        listOf(
            "password", "DB_PASSWORD", "gpg.passphrase", "apiToken", "HTTPToken", "GITHUB_TOKEN", "client-secret", "aws.credentials",
            "OPENAI_API_KEY", "openaiApiKey", "AWS_ACCESS_KEY_ID", "signing.key", "privateKey", "apikey", "PGPASSWORD", "TOKEN2",
        ).forEach { assertTrue(ValueDigests.looksSecret(it), it) }
        listOf(
            "PWD", "OLDPWD", "tokenizer.path", "secretary", "DB_MODE", "key", "keyboard", "cache.key", "file.encoding", "monkey", "DATABASE_URL",
        ).forEach { assertFalse(ValueDigests.looksSecret(it), it) }
        listOf(".env", "app/.env.local").forEach { assertTrue(ValueDigests.looksSecretFile(it), it) }
        listOf("env", "app/.environment", ".env/readme", "password.txt").forEach { assertFalse(ValueDigests.looksSecretFile(it), it) }
    }

    @Test
    fun `a record says which names and key it was made with, and nothing with neither`() {
        assertNull(protection().marker(salt))
        val listed = protection("A", "B").marker(salt)
        assertEquals(listed, protection("B", "A").marker(salt))
        assertNotEquals(listed, protection("A").marker(salt))
        assertNotEquals(listed, protection("A", "B", key = key).marker(salt))
        assertNotEquals(protection(key = otherKey).marker(salt), protection(key = key).marker(salt))
    }

    private fun parts(text: NamedText) = text.spans.map { it.names.first() to text.text.substring(it.start, it.end) }

    @Test
    fun `an assignment in an option's text is found whole, whatever its value holds`() {
        assertEquals(
            listOf("x.jar" to "password=a,b", "password" to "a,b", "user" to "c"),
            parts(NamedText.scanned("-javaagent:/opt/x.jar=password=a,b,user=c")),
        )
        assertEquals(listOf("token" to "correct horse"), parts(NamedText.scanned("run --token=correct horse --verbose")))
        assertEquals(listOf("gpg.passphrase" to "\"a b=c\"", "b" to "c\""), parts(NamedText.scanned("-Dgpg.passphrase=\"a b=c\" -q")))
        // What ends the text ends the value, and a quote only when nothing is written on to it.
        val closed = NamedText.scanned("jdbc:x://h;user=sa;password=test;\n")
        assertEquals("password" to "test", parts(closed).last())
        assertFalse(closed.spans.last().openEnded)
        assertEquals(listOf("password" to "\"ab\"cdef"), parts(NamedText.scanned("password=\"ab\"cdef")))
        assertEquals(listOf("TOKEN" to "a", "MODE" to "b}"), parts(NamedText.scanned("{TOKEN=a, MODE=b}")))
        assertTrue(NamedText.scanned("-Password=x").spans.single().names.contains("Password"))
    }

    @Test
    fun `a system property's value is one part, and so is each known value and option in it`() {
        val text = NamedText.ofArguments(listOf("-Da=1", "-Durl=x?password=2", "-Xmx1g"), madeFrom("a" to "DB_TOKEN"))
        assertEquals("-Da=1\u0000-Durl=x?password=2\u0000-Xmx1g", text.text)
        assertEquals(setOf("a" to "1", "DB_TOKEN" to "1", "url" to "x?password=2", "password" to "2"), parts(text).toSet())
    }

    @Test
    fun `collapsing whitespace keeps each part on its text`() {
        val text = NamedText.Builder().append(" \n a ").named(listOf("n")) { append("b  \t c") }.append("  d ").build()
        val collapsed = text.collapsed()
        assertEquals(text.text.trim().replace(Regex("\\s+"), " "), collapsed.text)
        assertEquals(listOf("n" to "b c"), parts(collapsed))
        assertEquals("", NamedText("  ").collapsed().text)
    }

    @Test
    fun `masking takes the outermost secret part and leaves the rest`() {
        val text = NamedText.scanned("x=a=1,b=2")
        val taken = mutableListOf<Pair<String, String>>()
        val masked = NamedText.mask(text.text, text.spans, { span -> span.names.first().takeIf { it in setOf("a", "x") } }) { _, name, part ->
            taken += name to part
            "*"
        }
        assertEquals("x=*,b=2", masked)
        assertEquals(listOf("x" to "a=1"), taken)
    }

    @Test
    fun `a glob written for variables hides no source file, and a file is listed by its path or an Ant-style glob`() {
        val each = protection("*token*", "local.properties", "**/*.keystore")
        assertFalse(each.hidesFile("src/main/java/tokens/Rules.java"))
        assertFalse(each.hidesFile("config/token-rules.json"))
        listOf("local.properties", "app/release.keystore", "token.txt").forEach { assertTrue(each.hidesFile(it), it) }
        assertFalse(each.hidesFile("app/local.properties"))
        // Listed in another project of the build.
        assertTrue(ValueDigests.Protection(emptyList(), null, listOf("local.properties")).hidesFile("local.properties"))
    }

    @Test
    fun `a withheld option whose end is not told hides nothing of what follows it`() {
        val text = { tail: String -> NamedText.ofArguments(listOf("-javaagent:probe.jar=token=abc,$tail")) }
        val listed = protection("token")
        val recorded = SecretParts.record("jvm-args", text("debug"), salt, listed) { it }
        val matches = SecretParts.compare("jvm-args", text("trace"), recorded, salt, null) { it }
        assertEquals(Match.UNTOLD, matches["secret:jvm-args/token"])
        val cut = SecretParts.compare("jvm-args", NamedText.ofArguments(listOf("-javaagent:probe.jar=token=abc")), recorded, salt, null) { it }
        assertEquals(Match.UNTOLD, cut["secret:jvm-args/token"], "what followed it is gone")
        assertNotEquals(listed.inRecord("token", "abc,debug", openEnded = true), listed.inRecord("token", "abc,debug", openEnded = true))
        // Nor does text written after one that was recorded alone.
        val alone = SecretParts.record("jvm-args", NamedText.ofArguments(listOf("-javaagent:probe.jar=token=abc")), salt, listed) { it }
        assertEquals("set", alone["secret:jvm-args/token"])
        assertEquals(Match.UNTOLD, SecretParts.compare("jvm-args", text("strict"), alone, salt, null) { it }["secret:jvm-args/token"])
        // Told where it ends, it is compared for its presence.
        val exact = SecretParts.record("jvm-args", NamedText.ofArguments(listOf("-Dtoken=a,b")), salt, listed) { it }
        assertEquals("set", exact["secret:jvm-args/token"])
        // Under a key the whole of it is compared.
        val keyed = SecretParts.record("jvm-args", text("debug"), salt, protection("token", key = key)) { it }
        assertEquals(Match.DIFFERENT, SecretParts.compare("jvm-args", text("trace"), keyed, salt, key) { it }["secret:jvm-args/token"])
    }

    @Test
    fun `two secrets that change places are a change`() {
        fun text(first: Pair<String, String>, second: Pair<String, String>) = NamedText.Builder()
            .append("<a>").named(listOf(first.first)) { append(first.second) }
            .append("</a><b>").named(listOf(second.first)) { append(second.second) }.append("</b>").build()
        val db = "db.token" to "x1"
        val mq = "mq.token" to "y2"
        val recorded = SecretParts.record("configuration", text(db, mq), salt, protection(key = key)) { it }
        fun matches(text: NamedText) = SecretParts.compare("configuration", text, recorded, salt, key) { it }.values.toSet()
        assertEquals(setOf(Match.SAME), matches(text(db, mq)))
        assertTrue(Match.DIFFERENT in matches(text(mq, db)))
    }

    @Test
    fun `a file's part keeps absent, empty and set apart, and is named without the user's home`() {
        val listed = protection("/home/ci/x/.env")
        fun text(content: String) = NamedText.Builder().append("p=").named(listOf("/home/ci/x/.env"), file = true) { append(content) }.build()
        val normalize = { value: String -> value.replace("/home/ci", "<home>") }
        val recorded = SecretParts.record("out:outside-root", text("a".repeat(64)), salt, listed, normalize = normalize)
        assertEquals("set", recorded["secret:out:outside-root/<home>/x/.env"])
        fun match(content: String) = SecretParts.compare("out:outside-root", text(content), recorded, salt, null, normalize)
        assertEquals(Match.DIFFERENT, match("absent")["secret:out:outside-root/<home>/x/.env"])
        assertEquals(setOf(Match.SAME), match("b".repeat(64)).values.toSet())
    }

    @Test
    fun `a name is reported guessable only where its value stays in the text`() {
        val each = protection("db.password")
        val text = NamedText.Builder().named(listOf("db.password")) { append(NamedText.read("x1", madeFrom("p" to "db.token"), "p")) }.append(" ").append(NamedText.read("token=2")).build()
        SecretParts.record("configuration", text, salt, each) { it }
        assertEquals(setOf<String>("token"), each.guessable)
    }

    @Test
    fun `a key of few different characters is refused as a short one is, and neither is quoted`() {
        for (weak in listOf("k3y", "too-short-key", "a".repeat(64), "ababcdcd".repeat(8))) {
            val refused = assertThrows<IllegalArgumentException> { ValueDigests.key(weak) }
            assertFalse(weak in refused.message.orEmpty(), refused.message)
        }
        assertEquals(key, ValueDigests.key(key))
    }

    @Test
    fun `words run together and plurals read as secret too`() {
        listOf("SECRETKEY", "privatekey", "awsAccesskey", "DB_PASSWORDS").forEach { assertTrue(ValueDigests.looksSecret(it), it) }
        listOf("monkey", "KEYS", "passwordless").forEach { assertFalse(ValueDigests.looksSecret(it), it) }
    }

    @Test
    fun `a record made while only another project listed the name says so`() {
        val elsewhere = ValueDigests.Protection(emptyList(), null, listOf("DB"))
        assertNotEquals(elsewhere.marker(salt), ValueDigests.Protection(listOf("DB"), null, listOf("DB")).marker(salt))
        assertEquals(elsewhere.marker(salt), ValueDigests.Protection(emptyList(), null, listOf(" DB", "DB")).marker(salt))
    }

    @Test
    fun `a piece of a secret's value that reads as a name is not reported as one`() {
        val guessable = protection()
        SecretParts.record("system-properties", NamedText.ofArguments(listOf("-Ddb.password=MySecret=42", "-Dopts=token=x")), salt, guessable) { it }
        assertEquals(setOf<String>("db.password", "token"), guessable.guessable)
    }

    @Test
    fun `a withheld option whose end is not certain never hides a change to what follows it`() {
        val listed = protection("token")
        fun matches(before: String, after: String) = SecretParts.record("jvm-args", NamedText.scanned(before), salt, listed) { it }
            .let { SecretParts.compare("jvm-args", NamedText.scanned(after), it, salt, null) { text -> text } }
        for ((before, after) in listOf(
            "token=abc/mode=a" to "token=abc/mode=b", "(token=x)(SID=a)" to "(token=x)(SID=b)", "[token=a][x]" to "[token=a][y]",
            "token=a#one" to "token=a#two", "token=a\u0000mode=a" to "token=a\u0000mode=b", "token=\"a\"b" to "token=\"a\"c",
            "https://token=abc@staging.example/v1" to "https://token=abc@prod.example/v1", "token=abc/debug" to "token=abc/trace",
            "token=abc!a" to "token=abc!b",
        )) assertTrue(matches(before, after).values.any { it != Match.SAME }, before)
        // A token or padded Base64 of the URL alphabet ends where it ends.
        for (whole in listOf("token=abc", "token=dG9rZW4_dw==", "token=1.2-a", "token=caf\u00e9")) {
            assertTrue(matches(whole, whole).values.all { it == Match.SAME }, whole)
        }
    }

    @Test
    fun `an option's name may start with a digit, and a quote behind a backslash ends no value`() {
        fun parts(text: String) = NamedText.scanned(text).let { read -> read.spans.map { it.names.first() to read.text.substring(it.start, it.end) } }
        assertEquals(listOf("3scale.token" to "abc", "2fa_token" to "d"), parts("3scale.token=abc,2fa_token=d"))
        assertEquals(listOf("mode" to "1", "contrase\u00f1a" to "x"), parts("mode=1,contrase\u00f1a=x"))
        assertEquals(listOf("password" to """"a\" b"""", "mode" to "1"), parts("""password="a\" b" mode=1"""))
    }

    @Test
    fun `the component a secret was in is found though the secret's name holds a slash`() {
        assertEquals("sys:auth", SecretParts.ownerOf(SecretParts.nameOf("sys:auth", "a/b")))
        assertEquals("secret:out:lib/keys/.env", SecretParts.nameOf("out:lib", "keys/.env", file = true))
    }

    @Test
    fun `a whole argument made from a secret is told by it, and only the value's part of it is hidden`() {
        val origins = object : NamedText.Origins {
            override fun of(place: String, value: String) = if (place != NamedText.ARG_LINE || value != "-Dfoo=x1") emptyList()
            else listOf(NamedText.Span(2, 8, listOf("tok")), NamedText.Span(6, 8, listOf("DB_PASSWORD")))
        }
        val text = NamedText.ofArguments(listOf("-Dfoo=x1"), origins)
        val recorded = SecretParts.record("arg-line", text, salt, protection("DB_PASSWORD")) { it }
        assertEquals("set", recorded["secret:arg-line/DB_PASSWORD"])
        assertEquals("-Dfoo=x1", text.text)
        assertEquals("set", SecretParts.record("arg-line", text, salt, protection("tok")) { it }["secret:arg-line/tok"])
    }
}
