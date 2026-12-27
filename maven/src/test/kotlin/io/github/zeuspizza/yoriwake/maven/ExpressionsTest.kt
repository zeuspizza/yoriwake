package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.capture.NamedText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExpressionsTest {

    @Test
    fun `the properties a text names include those their values name, each once`() {
        val values = mapOf("argLine" to "@{agent} \${memory}", "agent" to "-javaagent:x", "memory" to "\${argLine}", "other" to "-ea")

        assertEquals(setOf("argLine", "agent", "memory", "unknown"), namedProperties("@{argLine} \${unknown}", values::get))
        assertEquals(emptySet(), namedProperties(null, values::get))
    }

    @Test
    fun `false keeps the user properties from the fork from Surefire 3_4_0 on only`() {
        for (version in listOf("2.22.2", "3.3.1")) assertTrue(promotesUserProperties("false", version), version)
        for (version in listOf("3.4.0", "3.5.2", "3.10.0", "4.0.0-M4")) assertFalse(promotesUserProperties("false", version), version)
    }

    @Test
    fun `false is read in any case and with blanks around it`() {
        for (value in listOf("FALSE", "False", " false ")) assertFalse(promotesUserProperties(value, "3.5.2"), "'$value'")
    }

    @Test
    fun `any other value promotes, as no value does`() {
        for (value in listOf("true", null, "", " ", "no")) assertTrue(promotesUserProperties(value, "3.5.2"), "'$value'")
    }

    @Test
    fun `a version that cannot be read promotes`() {
        for (version in listOf(null, "", "unknown")) assertTrue(promotesUserProperties("false", version), "'$version'")
    }

    @Test
    fun `an expression nothing defines resolves to nothing, which promotes`() {
        val resolved = resolveExpressions("\${missing}") { null }

        assertNull(resolved)
        assertTrue(promotesUserProperties(resolved, "3.5.2"))
    }

    @Test
    fun `both expression forms resolve, and the text around them is kept`() {
        val known = mapOf("p" to "false", "name" to "lib")

        assertEquals("false", resolveExpressions("\${p}", known::get))
        assertEquals("false", resolveExpressions("@{p}", known::get))
        assertEquals("-Dmodule=lib -Xmx1g", resolveExpressions("-Dmodule=\${name} @{missing}-Xmx1g", known::get))
        assertNull(resolveExpressions(null, known::get))
        assertFalse(promotesUserProperties(resolveExpressions("\${p}", known::get), "3.5.2"))
    }

    @Test
    fun `a quoted run inside an argument keeps its whitespace and loses its quotes`() {
        assertEquals(
            listOf("-javaagent:/m2/jacocoagent.jar=destfile=/a b/jacoco.exec,includes=dev.*", "-Xmx1g"),
            splitArguments("-javaagent:/m2/jacocoagent.jar=destfile=\"/a b/jacoco.exec\",includes=dev.* -Xmx1g"),
        )
        assertEquals(listOf("-Dname=it is", "-Dq=say \"hi\""), splitArguments("-Dname='it is'  -Dq='say \"hi\"'"))
    }

    @Test
    fun `whitespace of any kind separates arguments, and a whole quoted argument is one`() {
        assertEquals(listOf("-Xmx1g", "-Da=b", "-Dc=d e"), splitArguments("  -Xmx1g\n\t-Da=b \"-Dc=d e\"  "))
        assertEquals(emptyList<String>(), splitArguments("   "))
    }

    private fun node(name: String, value: String? = null, vararg children: ConfigurationNode, attributes: List<Pair<String, String>> = emptyList()) =
        ConfigurationNode(name, attributes, value, children.toList())

    /** [node]'s text without the parts [secret] names, which are given beside it. */
    private fun masked(node: ConfigurationNode, secret: Set<String>): Pair<String, List<String>> {
        val values = mapOf("env.DB_TOKEN" to "s3", "mode" to "on")
        val poms = "<db>jdbc:\${env.DB_TOKEN}@\${project.name}</db><other>s3</other>"
        val text = canonicalText(node, PomOrigins(listOf("<project>$poms</project>"), values::get)) { value -> resolveExpressions(value, values::get) ?: value }
        val taken = mutableListOf<String>()
        return NamedText.mask(text.text, text.spans, { span -> span.names.firstOrNull { it in secret } }) { _, _, part -> taken += part; "*" } to taken
    }

    @Test
    fun `a configuration is one text, its expressions resolved and its whitespace collapsed`() {
        val configuration = node(
            "configuration", null, node("argLine", "-Xmx1g"), node("mode", " a \n  \${mode} "), node("empty"),
            attributes = listOf("combine.children" to "append"),
        )
        assertEquals("<configuration combine.children=\"append\"><mode>a on</mode><empty></empty></configuration>", masked(configuration, emptySet()).first)
    }

    @Test
    fun `a secret in a configuration is named by its element, its attribute, the name beside it, an option or its expression`() {
        val cases = listOf(
            node("password", "x") to "password",
            node("property", null, node("name", "password"), node("value", "x")) to "password",
            node("arg", null, attributes = listOf("name" to "password", "value" to "x")) to "password",
            node("arg", null, attributes = listOf("password" to "x")) to "password",
            node("argument", "-Dpassword=x") to "password",
            node("tokens", null, node("first", "x")) to "tokens",
            node("property", "x", attributes = listOf("name" to "password")) to "password",
            node("entry", "x", attributes = listOf("key" to "password")) to "password",
            node("property", null, node("value", "x"), attributes = listOf("name" to "password")) to "password",
            node("property", null, node("name", "password"), node("values", null, node("value", "x"))) to "password",
        )
        cases.forEach { (node, name) ->
            val (text, taken) = masked(node, setOf(name))
            assertFalse("x" in text, text)
            assertEquals(1, taken.size, text)
        }
        // As written, and as Maven's model has it by then.
        for (value in listOf("jdbc:\${env.DB_TOKEN}@h", "jdbc:s3@h")) {
            assertEquals("<db>jdbc:*@h</db>" to listOf("s3"), masked(node("db", value), setOf("DB_TOKEN")))
        }
    }

    private fun parts(origins: PomOrigins, place: String, value: String) =
        origins.of(place, value).map { it.names.first() to value.substring(it.start, it.end) }

    @Test
    fun `what a value was made from is told by what the POM writes at that place, and by nothing that reads alike`() {
        val pom = "<project><properties><url>jdbc://\${db.user}:\${env.DB_PASSWORD}@h</url>" +
            "<test.args>-Dbase=https://\${env.DB_PASSWORD}@h -ea</test.args></properties>" +
            "<!-- <db.user>\${env.DB_PASSWORD}</db.user> -->" +
            "<argLine>@{argLine} \${test.args} -Dprobe=\${env.DB_PASSWORD} -javaagent:x.jar=\${env.DB_PASSWORD}</argLine>" +
            "<property><name>handed</name><value>a&#38;\${env.DB_PASSWORD}</value></property><cdata><![CDATA[<\${env.DB_PASSWORD}]]></cdata>" +
            "<nested>\${url}?x</nested><arg name=\"flag\" value=\"\${env.DB_PASSWORD}\"/></project>"
        val origins = PomOrigins(listOf(pom), mapOf("env.DB_PASSWORD" to "app", "db.user" to "app", "url" to "jdbc://app:app@h")::get)
        assertEquals(listOf("db.user" to "app", "env.DB_PASSWORD" to "app"), parts(origins, "url", "jdbc://app:app@h"))
        assertEquals(listOf(7, 11), origins.of("url", "jdbc://app:app@h").map { it.start })
        assertEquals(listOf("env.DB_PASSWORD" to "app"), parts(origins, "probe", "app"))
        assertEquals(listOf("env.DB_PASSWORD" to "app"), parts(origins, "argLine", "-javaagent:x.jar=app"))
        assertEquals(listOf("env.DB_PASSWORD" to "app"), parts(origins, "handed", "a&app"))
        assertEquals(listOf("env.DB_PASSWORD" to "app"), parts(origins, "flag", "app"))
        assertEquals(listOf("env.DB_PASSWORD" to "app"), parts(origins, "cdata", "<app"))
        // Through a property the argLine is made from.
        assertEquals(listOf("env.DB_PASSWORD" to "app"), parts(origins, "base", "https://app@h"))
        assertContains(parts(origins, "nested", "jdbc://app:app@h?x"), "env.DB_PASSWORD" to "app")
        // The same characters at a place no expression of the POM's fills, or in another text there.
        assertEquals(emptyList(), parts(origins, "db.user", "app"))
        assertEquals(emptyList(), parts(origins, "url", "jdbc://app"))
        assertEquals(listOf("env.DB_PASSWORD", "DB_PASSWORD"), origins.of("probe", "app").single().names)
    }

    @Test
    fun `a value a place holds more than one way is not told from the secret it equals`() {
        val values = mapOf("db.name" to "app", "db.password" to "app")
        fun origins(vararg arguments: String) =
            PomOrigins(listOf(arguments.joinToString("", "<project>", "</project>") { "<argument>$it</argument>" }), values::get)
        assertTrue(origins("\${db.name}", "\${db.password}").of("argument", "app").all { it.openEnded })
        assertTrue(origins("app", "\${db.password}").of("argument", "app").all { it.openEnded })
        assertFalse(origins("other", "\${db.password}").of("argument", "app").single().openEnded)
    }

    @Test
    fun `an expression only the plugin wrote is told from the value itself`() {
        val origins = PomOrigins(emptyList(), mapOf("flyway.url" to "jdbc:x")::get)
        val text = canonicalText(node("url", "\${flyway.url}"), origins) { resolveExpressions(it, mapOf("flyway.url" to "jdbc:x")::get).orEmpty() }
        assertContains(text.spans.map { it.names.first() to text.text.substring(it.start, it.end) }, "flyway.url" to "jdbc:x")
    }

    @Test
    fun `a POM is read as Maven reads it, by its byte order mark or its declared encoding`() {
        val pom = "<project><url>caf\u00e9:\${env.DB_PASSWORD}</url></project>"
        val declared = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n$pom"
        val files = listOf(
            pom.toByteArray(), byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + pom.toByteArray(),
            declared.toByteArray(Charsets.ISO_8859_1), byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + pom.toByteArray(Charsets.UTF_16LE),
        )
        for (bytes in files) {
            val origins = PomOrigins(listOf(xmlText(bytes)), mapOf("env.DB_PASSWORD" to "app")::get)
            assertEquals(listOf("env.DB_PASSWORD" to "app"), parts(origins, "url", "caf\u00e9:app"))
        }
    }

    @Test
    fun `a POM that cannot be read is an error, never a value made from nothing`() {
        val origins = PomOrigins(listOf("project { }"), mapOf("env.DB_PASSWORD" to "app")::get)
        assertTrue(runCatching { origins.of("url", "app") }.isFailure)
    }

    @Test
    fun `a property the POM sets under a system property's name does not hide the secret beside it`() {
        val pom = "<project><url>jdbc:h?u=\${user.name}&amp;c=\${env.DB_PASSWORD}</url></project>"
        val origins = PomOrigins(listOf(pom), mapOf("user.name" to "ci", "env.DB_PASSWORD" to "x1")::get, mapOf("user.name" to "app")::get)
        for (user in listOf("app", "ci")) assertContains(parts(origins, "url", "jdbc:h?u=$user&c=x1"), "env.DB_PASSWORD" to "x1")
    }

    @Test
    fun `a secret is still told when its line break is dropped, and under a name made from a property`() {
        val pom = "<project><argLine>-Dauth=\${env.DB_PASSWORD} -D\${ns}.auth=\${env.DB_PASSWORD}</argLine></project>"
        val origins = PomOrigins(listOf(pom), mapOf("env.DB_PASSWORD" to "x1\n", "ns" to "db")::get)
        assertEquals(listOf("env.DB_PASSWORD" to "x1"), parts(origins, "auth", "x1"))
        assertEquals(listOf("env.DB_PASSWORD" to "x1"), parts(origins, "db.auth", "x1"))
    }

    @Test
    fun `an element that holds others goes by no name of its attribute, so that a change in it is still seen`() {
        val target = node("target", null, node("echo", "x"), attributes = listOf("name" to "password"))
        assertContains(masked(target, setOf("password")).first, "<echo>x</echo>")
    }

    @Test
    fun `a value is told from the POM by the attribute that names it, and an argument by the property it is made from`() {
        val pom = "<project><p><property name=\"a\">\${env.T}</property><entry key=\"b\"><value>\${env.T}</value></entry>" +
            "<property><name>c</name><values><value>\${env.T}</value></values></property></p>" +
            "<tok>foo=\${env.T}</tok><argLine>-D\${tok}</argLine></project>"
        val origins = PomOrigins(listOf(pom), mapOf("env.T" to "x1", "tok" to "foo=x1")::get)
        listOf("a", "b", "c").forEach { assertEquals(listOf("env.T" to "x1"), parts(origins, it, "x1"), it) }
        assertContains(NamedText.ofArguments(listOf("-Dfoo=x1"), origins).spans.map { it.names.first() to it.start }, "env.T" to 6)
    }

    @Test
    fun `a property that hands a variable on under its own name is as certain as the variable`() {
        val pom = "<project><properties><db.password>\${env.DB_PASSWORD}</db.password></properties>" +
            "<vars><db.password>\${db.password}</db.password><auth>\${db.password}</auth></vars><other><auth>\${env.DB_PASSWORD}</auth></other></project>"
        val origins = PomOrigins(listOf(pom), mapOf("env.DB_PASSWORD" to "x1", "db.password" to "x1")::get)
        for (place in listOf("db.password", "auth")) {
            assertFalse(origins.of(place, "x1").single { "DB_PASSWORD" in it.names }.openEnded, place)
        }
    }

    @Test
    fun `a text fits its pieces as a regular expression says, in a time that grows with its length`() {
        val random = java.util.Random(7)
        fun text(length: Int) = (0 until length).map { "ab "[random.nextInt(3)] }.joinToString("")
        repeat(20_000) {
            val pieces = List(1 + random.nextInt(6)) {
                val told = random.nextBoolean()
                TextFit.Piece(if (told && random.nextBoolean()) null else List(1 + random.nextInt(2)) { text(random.nextInt(3)) }, told)
            }
            val value = text(random.nextInt(9))
            val pattern = pieces.joinToString("", "\\s*", "\\s*") { piece ->
                (piece.texts?.joinToString("|", "(?:", ")") { Regex.escape(it) } ?: ".*?").let { if (piece.told) "($it)" else it }
            }
            val expected = Regex(pattern, RegexOption.DOT_MATCHES_ALL).matchEntire(value)
            val fit = TextFit.of(pieces, value)
            assertEquals(expected != null, fit != null, "$pattern on '$value'")
            // Which spaces belong to a piece at the start may differ; the text of the rest may not.
            if (fit != null) fit.forEach { range -> assertTrue(range.isEmpty() || range.last < value.length) }
        }
        val unknown = TextFit.Piece(null, told = true)
        val space = TextFit.Piece(listOf(" "), told = false)
        val pieces = List(5_000) { if (it % 2 == 0) unknown else space } + TextFit.Piece(listOf("done"), told = false)
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20)) {
            assertNull(TextFit.of(List(12) { pieces[it] } + pieces.last(), "a ".repeat(50_000)))
            assertNull(TextFit.of(pieces, "a ".repeat(1_000)))
        }
    }

    @Test
    fun `an argLine that hands the property of its name on still goes by that name`() {
        val pom = "<project><properties><argLine>-javaagent:p.jar=pin:1234</argLine></properties><argLine>@{argLine} -Xmx1g</argLine></project>"
        val origins = PomOrigins(listOf(pom), mapOf("argLine" to "-javaagent:p.jar=pin:1234")::get)
        val spans = origins.of("argLine", "-javaagent:p.jar=pin:1234")
        assertTrue(spans.any { "argLine" in it.names && it.start == 0 && it.end == 25 && it.openEnded }, "$spans")
    }

    @Test
    fun `properties each written many ways are followed in bounded time`() {
        val names = (0 until 60).map { "p$it" }
        val pom = names.joinToString("", "<project>", "</project>") { name -> names.joinToString("") { "<$name>\${$it}</$name>" } }
        val origins = PomOrigins(listOf(pom), names.associateWith { "x" }::get)
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5)) { origins.of("p0", "x") }
    }

    @Test
    fun `JaCoCo's agent leaves a command line whole, quotes and all, and nothing else does`() {
        val quoted = "\"-javaagent:C:\\\\my m2\\\\org.jacoco.agent-0.8.15-runtime.jar=output=none,includes=dev.*\""
        assertEquals(quoted to "-Xmx1g -Dq='a b'", splitJacocoAgent("$quoted -Xmx1g -Dq='a b'"))
        val plain = "-javaagent:/m2/org.jacoco.agent-0.8.15-runtime.jar=output=none"
        assertEquals(plain to "", splitJacocoAgent(plain))
        assertEquals(plain to "-javaagent:/m2/mockito.jar -Xmx1g", splitJacocoAgent("-javaagent:/m2/mockito.jar $plain -Xmx1g"))
        assertNull(splitJacocoAgent("-javaagent:/m2/mockito.jar -Xmx1g"))
    }
}
