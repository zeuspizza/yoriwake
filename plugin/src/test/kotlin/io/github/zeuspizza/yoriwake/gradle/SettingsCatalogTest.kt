package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.LooseSources
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.wiring.ideStateDigest
import io.github.zeuspizza.yoriwake.gradle.wiring.ignoredContentDigest
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Holds each host's readers, the extension, the declared-path digest and the reference to what
 * the settings catalog declares, so a setting added in one place cannot miss another unseen.
 */
class SettingsCatalogTest {

    private val root = listOf(File(".."), File(".")).first { File(it, "docs/reference.md").isFile }
    // Line endings as checked out, which on Windows are CRLF.
    private val reference =
        (File(root, "docs/reference.md").readText() + "\n" + File(root, "docs/commands.md").readText()).replace("\r\n", "\n")
    private val mavenSettings = File(root, "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/Settings.kt").readText()

    private fun sourceText(dir: String): String =
        File(root, dir).walk().filter { it.isFile && it.extension in setOf("kt", "java") }.joinToString("\n") { it.readText() }

    @Test
    fun `each name and each form belongs to one setting`() {
        val forms: Map<String, (SettingsCatalog.Entry<*>) -> String?> = mapOf(
            "name" to { e: SettingsCatalog.Entry<*> -> e.name },
            "-P key" to { e: SettingsCatalog.Entry<*> -> e.property },
            "extension property" to { e: SettingsCatalog.Entry<*> -> e.extension },
            "Maven element" to { e: SettingsCatalog.Entry<*> -> e.mavenElement },
            "-D key" to { e: SettingsCatalog.Entry<*> -> e.mavenProperty },
        )
        forms.forEach { (form, of) ->
            val values = SettingsCatalog.ENTRIES.mapNotNull(of)
            assertEquals(emptyList(), values.groupBy { it }.filterValues { it.size > 1 }.keys.toList(), "a $form declared twice")
        }
    }

    @Test
    fun `a setting that narrows or that the replay judges has a -P key`() {
        val missing = SettingsCatalog.ENTRIES.filter { (it.narrowing || it.judged) && it.property == null }.map { it.name }
        assertEquals(emptyList(), missing)
    }

    /**
     * Mutation testing takes an answer for every test that reaches a changed class unless it names a
     * setting that leaves one out, so a narrowing setting added later is named there or stands here with its reason.
     */
    @Test
    fun `every narrowing setting is named in an answer, or keeps every test that reaches a changed class`() {
        val keepsThem = mapOf(
            SettingsCatalog.isolatedCapture to "records the same classes of a test, in a JVM of its own",
            SettingsCatalog.isolatedCaptureBudget to "records the same classes of a test, in a JVM of its own",
            SettingsCatalog.recordSequentially to "records the same classes of a test, one test at a time",
            SettingsCatalog.narrowPlainRunners to "leaves out a JUnit 4 class that reached no changed class",
            SettingsCatalog.narrowDependencies to "judges jars, not the project's classes",
            SettingsCatalog.testWrittenPathsUnread to "judges files that no class is compiled from",
            SettingsCatalog.looseSourcesUnread to "judges sources that no source set compiles",
        )
        val named = setOf(SettingsCatalog.mode, SettingsCatalog.narrowLineOnlyChanges)

        assertEquals(SettingsCatalog.ENTRIES.filter { it.narrowing }.map { it.name }.toSet(), (keepsThem.keys + named).map { it.name }.toSet())
        assertEquals(listOf("optimistic", "narrowLineOnlyChanges"), SettingsCatalog.narrowings("optimistic", lineOnly = true))
        assertEquals(emptyList(), SettingsCatalog.narrowings(SettingsCatalog.mode.default, lineOnly = false))
    }

    /**
     * The Maven elements [text] does not read: one counts as read only as the quoted argument of a
     * reader call outside a comment, not as a literal in a message or a KDoc.
     */
    private fun unreadElements(text: String): List<String> {
        val code = text.lines().filterNot { line -> line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }
            .joinToString("\n")
        return SettingsCatalog.ENTRIES.mapNotNull { it.mavenElement }.filterNot { element ->
            Regex("""\b(getChild|entries|names|atLeastOne)\(\s*"${Regex.escape(element)}"\s*\)""").containsMatchIn(code)
        }
    }

    @Test
    fun `the Maven plugin reads every element the catalog declares`() {
        assertEquals(emptyList(), unreadElements(mavenSettings))
    }

    @Test
    fun `an element named only in a comment or a message is not read`() {
        val read = """getChild("pathIgnoreNodeStrict")"""
        assertTrue(read in mavenSettings, "the scan's own subject moved: $read")
        val unread = mavenSettings.replace(read, """getChild("somethingElse")""") +
            "\n    /** $read */\n    val message = \"<pathIgnoreNodeStrict>\"\n"

        assertEquals(listOf("pathIgnoreNodeStrict"), unreadElements(unread))
    }

    @Test
    fun `each extension property has the catalog's type and default`() {
        val extension = ProjectBuilder.builder().build().extensions.create("yoriwake", YoriwakeExtension::class.java)
        val wrong = SettingsCatalog.ENTRIES.filter { it.extension != null }.mapNotNull { entry ->
            val getter = runCatching {
                YoriwakeExtension::class.java.getMethod("get" + entry.extension!!.replaceFirstChar(Char::uppercase))
            }.getOrNull() ?: return@mapNotNull "${entry.name}: the extension has no ${entry.extension}"
            val type = getter.genericReturnType as ParameterizedType
            val element = (type.actualTypeArguments.single() as Class<*>).let { if (it == Int::class.javaObjectType) "Int" else it.simpleName }
            val list = ListProperty::class.java.isAssignableFrom(type.rawType as Class<*>)
            val actualType = if (list) "List<$element>" else element
            val actual = when (val value = getter.invoke(extension)) {
                is ListProperty<*> -> value.orNull ?: emptyList<Any>()
                // Left unset, so that a build's own `false` can be told from none.
                is Property<*> -> value.orNull ?: if (entry == SettingsCatalog.failFastOrder) false else null
                else -> "not a property"
            }
            when {
                actualType != entry.type.kotlinName -> "${entry.name}: the catalog says ${entry.type.kotlinName}, the extension has $actualType"
                actual != entry.default -> "${entry.name}: the catalog's default is ${entry.default}, the extension's $actual"
                else -> null
            }
        }
        assertEquals(emptyList(), wrong)
    }

    /** The rows of reference.md's table headed [header], each as its cells without backticks. */
    private fun table(header: String): List<List<String>> {
        val lines = reference.lines()
        val start = lines.indexOfFirst { it.trim() == header }
        assertTrue(start >= 0, "no table headed $header")
        return lines.drop(start + 2).takeWhile { it.startsWith("|") }
            .map { row -> row.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim().replace("`", "") } }
    }

    @Test
    fun `the reference names every form the catalog declares`() {
        val rows = table("| Property | Meaning |").associate { it[0].substringBefore('[').substringBefore('=') to it[1] }
        val properties = rows.keys
        val maven = reference.substringAfter("\n## Maven\n").substringBefore("\n## ")
        val missing = SettingsCatalog.ENTRIES.flatMap { entry ->
            listOfNotNull(
                entry.property?.takeIf { it !in properties }?.let { "-P$it in the Properties table" },
                // Named as a -D flag, or in a Properties row that says it is one on Maven.
                entry.mavenProperty?.takeIf {
                    !Regex("""-D${Regex.escape(it)}(?![A-Za-z0-9_]|\.[A-Za-z])""").containsMatchIn(reference) &&
                        rows[it]?.contains("-D") != true
                }?.let { "-D$it" },
                entry.mavenElement?.takeIf { "<$it>" !in maven && "`$it`" !in maven }?.let { "<$it> in the Maven section" },
            )
        }
        assertEquals(emptyList(), missing)
    }

    @Test
    fun `each host passes the agent every setting the catalog says it is passed`() {
        val names = AgentContract::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java && it.name.endsWith("_PROPERTY") }
            .associate { it.get(null) as String to it.name }
        val gradle = sourceText("plugin/src/main")
        val maven = sourceText("maven/src/main")
        val missing = SettingsCatalog.ENTRIES.filter { it.agentProperty != null }.flatMap { entry ->
            val constant = names[entry.agentProperty] ?: return@flatMap listOf("${entry.name}: no AgentContract constant is ${entry.agentProperty}")
            val word = Regex("""\b$constant\b""")
            listOfNotNull(
                "${entry.name}: Gradle never names $constant".takeUnless { word.containsMatchIn(gradle) },
                "${entry.name}: Maven never names $constant".takeUnless { !entry.onMaven || word.containsMatchIn(maven) },
            )
        }
        assertEquals(emptyList(), missing)
    }

    private fun declaration(
        dir: File,
        entries: List<String> = emptyList(),
        defaults: List<String> = PathIgnore.DEFAULTS,
        nodeStrict: Boolean = false,
    ) = PathIgnore.Declaration(entries, dir, emptyList(), emptyList(), emptySet(), defaults, nodeStrict = nodeStrict)

    @Test
    fun `each setting that keys the declared-path digest changes it`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        // A declaration with that one setting off its default, built as the selecting run builds it.
        val changed = mapOf<SettingsCatalog.Entry<*>, PathIgnore.Declaration>(
            SettingsCatalog.pathIgnore to declaration(dir, entries = listOf("docs/**")),
            SettingsCatalog.pathIgnoreDefaults to declaration(dir, defaults = emptyList()),
            SettingsCatalog.pathIgnoreNodeStrict to declaration(dir, nodeStrict = true),
            SettingsCatalog.testWrittenPathsUnread to declaration(dir).withUntrackedUnread(),
            SettingsCatalog.looseSourcesUnread to declaration(dir).withLooseSources(LooseSources(emptyList())),
        )
        val default = ignoredContentDigest(project, declaration(dir), emptyList())
        // A build that sets none of them keeps the key it had.
        assertEquals("656eb88b016e5112704b57a1b511b809fbb3d9bba200fd861f383b3d4558c488", default)

        val keying = SettingsCatalog.ENTRIES.filter { it.keysDigest }
        assertEquals(emptyList(), keying.filter { it !in changed }.map { it.name }, "digest-keying settings this test cannot set")
        keying.forEach { entry ->
            assertNotEquals(default, ignoredContentDigest(project, changed.getValue(entry), emptyList()), "${entry.name} does not key the digest")
        }
    }

    @Test
    fun `an IDE file's name and whether git tracks it change the ideStateStrict digest`(@TempDir dir: File) {
        fun git(vararg arguments: String) = check(ProcessBuilder("git", *arguments).directory(dir).start().waitFor() == 0)
        git("init")
        File(dir, "a.txt").writeText("a")
        git("add", ".")
        git("-c", "user.email=t@e.com", "-c", "user.name=t", "-c", "commit.gpgsign=false", "commit", "-m", "base")
        File(dir, ".idea/x.xml").apply { parentFile.mkdirs() }.writeText("one")
        fun digest(vararg paths: String) =
            ideStateDigest(ProjectBuilder.builder().withProjectDir(dir).build(), paths.toList(), listOf("HEAD"), null)

        val untracked = digest(".idea/x.xml")
        assertEquals(untracked, digest(".idea/x.xml", "a.txt"), "a path that is no IDE file")
        assertNotEquals(untracked, digest(".idea/x.xml", ".idea/y.xml"))
        git("add", ".idea/x.xml")
        assertNotEquals(untracked, digest(".idea/x.xml"))
    }
}
