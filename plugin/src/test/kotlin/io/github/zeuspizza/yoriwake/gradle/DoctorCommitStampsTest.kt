package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.CommitStamps
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import io.github.zeuspizza.yoriwake.gradle.report.lines
import io.github.zeuspizza.yoriwake.gradle.report.write
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When `yoriwakeDoctor` offers `systemPropertyIgnore` and `stampedFiles`: where the build hands its tests the commit id. */
class DoctorCommitStampsTest {

    private val head = "3f9a1c07be52d84610fa77c2e9b05d3418ac6e2f"
    private val plugin = listOf("git.branch" to "main", "git.commit.id.abbrev" to head.take(7), "git.commit.time" to "today", "mode" to "fast")

    private fun facts(
        root: File, properties: List<Pair<String, String>> = emptyList(), host: Doctor.Host = Doctor.Host.GRADLE,
        ignore: List<String> = emptyList(), stamped: List<String> = emptyList(), reads: List<String>? = null,
        classpath: List<File> = listOf(File(root, "app/build/resources/main")),
    ) = Doctor.TaskFacts(
        taskPath = ":app:test", captureTask = "test", scopeRefusal = null, testJava = 21,
        framework = Audit.TaskFacts.PLATFORM, parallelism = null,
        settings = SettingSnapshot(mapOf(SettingsCatalog.systemPropertyIgnore.name to ignore, SettingsCatalog.stampedFiles.name to stamped)),
        scan = DoctorScan.Result(emptyList(), emptyList(), emptyList()), scanFailure = null,
        forcing = null, trackedEdits = null, forcingFailure = null, host = host, mapReads = { reads },
        commitStamps = CommitStamps.Facts(head, properties, classpath, listOf(File(root, "app/build").path), root),
    )

    private fun offers(facts: Doctor.TaskFacts, mapDir: File) = Doctor.task(facts, mapDir).optIns
        .filter { it.sentence.startsWith("systemPropertyIgnore ") || it.sentence.startsWith("stampedFiles ") }

    /** A map whose one test JVM read the system properties [names]. */
    private fun mapReading(dir: File, vararg names: String) = File(dir, "map").apply {
        mkdirs()
        File(this, AgentContract.POSITIONS_FILE).writeText("run/w1\t1\tdev.T#t\n")
        File(this, AgentContract.PROPERTY_READS_FILE).writeText((listOf("run/w1") + names).joinToString("\t", postfix = "\n"))
    }

    private fun gitProperties(root: File, at: String = "app/build/resources/main/git.properties", id: String = head) =
        File(root, at).apply { parentFile.mkdirs() }.writeText("git.branch=main\ngit.commit.id=$id\ngit.commit.time=today\n")

    @Test
    fun `a value holds the commit whole, cut to seven digits or inside a version, and no other commit's`() {
        listOf(head, head.uppercase(), head.take(7), "1.0.$head", "v1.2-3-g${head.take(8)}-dirty").forEach {
            assertTrue(CommitStamps.holds(it, head), it)
        }
        listOf("", "main", head.reversed(), head.take(6), head.take(7) + "0", "a" + head.take(8), head + "0").forEach {
            assertFalse(CommitStamps.holds(it, head), it)
        }
    }

    @Test
    fun `a plugin's commit id offers its whole prefix, with each name the line leaves out`(@TempDir dir: File) {
        val offer = offers(facts(dir, plugin), dir).single()

        assertEquals("yoriwake { systemPropertyIgnore.add(\"git.*\") }", offer.line)
        assertEquals(listOf("git.branch", "git.commit.id.abbrev", "git.commit.time"), offer.details)
        assertContains(offer.sentence, "skipped when only they changed")
    }

    @Test
    fun `another prefix is offered as the build set it, and any other name alone`(@TempDir dir: File) {
        val given = listOf(
            "project.git.commit.id" to head, "project.git.commit.time" to "today", "project.name" to "x", "revision" to "1.0.$head",
            "app.commit.id" to head, "app.mode" to "fast", "solo.commit.id" to head,
        )

        val offer = offers(facts(dir, given), dir).single()
        val onMaven = offers(facts(dir, given, Doctor.Host.MAVEN), dir).single()

        assertEquals("yoriwake { systemPropertyIgnore.addAll(\"app.commit.id\", \"project.git.*\", \"revision\", \"solo.commit.id\") }", offer.line)
        assertEquals(listOf("app.commit.id", "project.git.commit.id", "project.git.commit.time", "revision", "solo.commit.id"), offer.details)
        assertEquals(
            "<systemPropertyIgnore><property>app.commit.id</property><property>project.git.*</property><property>revision</property><property>solo.commit.id</property></systemPropertyIgnore>" +
                "  (in the yoriwake plugin's <configuration>)",
            onMaven.line,
        )
    }

    @Test
    fun `a property of the build's own under a plugin's prefix is not left out with the plugin's`(@TempDir dir: File) {
        val offer = offers(facts(dir, plugin + ("git.feature" to "on")), dir).single()

        assertEquals("yoriwake { systemPropertyIgnore.addAll(\"git.branch\", \"git.commit.id.abbrev\", \"git.commit.time\") }", offer.line)
        assertEquals(listOf("git.branch", "git.commit.id.abbrev", "git.commit.time"), offer.details)
    }

    @Test
    fun `no property is offered where none compared holds the commit, or a test is known to read one`(@TempDir dir: File) {
        val offering = facts(dir, plugin)
        val none = File(dir, "none")
        assertEquals(1, offers(offering, none).size, "no map")
        assertEquals(1, offers(offering, mapReading(dir, "*", "mode")).size, "a test read the whole table and a property that stays compared")

        assertEquals(emptyList(), offers(offering, mapReading(dir, "git.branch")), "a test read one the line would leave out")
        assertEquals(emptyList(), offers(offering, mapReading(dir, "git.stage")), "a test read one that is not set today")
        val unknown = mapReading(dir, "git.branch").apply { File(this, AgentContract.POSITIONS_FILE).appendText("run/w2\t1\tdev.U#t\n") }
        assertEquals(emptyList(), offers(offering, unknown), "a test read one, and another JVM's reads are unknown")
        assertEquals(
            listOf("git.branch", "git.commit.time"), offers(facts(dir, plugin, ignore = listOf("git.commit.id*")), none).single().details,
            "the id is ignored and what moves beside it is not",
        )
        mapOf(
            "already ignored" to facts(dir, plugin, ignore = listOf(" git.* ")),
            "another commit" to facts(dir, listOf("git.commit.id" to head.reversed())),
            "yoriwake's own" to facts(dir, listOf("yoriwake.base" to head)),
            "a checkout directory named by the commit" to
                facts(File(dir, head), listOf("data" to File(File(dir, head), "data").path)),
            "the user's home, named by the commit" to facts(dir).let { of ->
                of.copy(commitStamps = CommitStamps.Facts(
                    head, listOf("data" to File("/home/$head/data").path), emptyList(), emptyList(), dir, listOf(File("/home/$head")),
                ))
            },
            "declined" to offering.copy(scopeRefusal = ScopeOutcome.NotApplied("no java plugin", ScopeOutcome.NotApplied.Kind.NO_HOST_PLUGIN)),
            "no checkout" to offering.copy(commitStamps = null),
        ).forEach { (case, facts) -> assertEquals(emptyList(), offers(facts, none), case) }
    }

    @Test
    fun `a generated file that holds the commit is offered by its path from the root`(@TempDir dir: File) {
        gitProperties(dir)
        val path = "app/build/resources/main/git.properties"

        val offer = offers(facts(dir), dir).single()
        val onMaven = offers(facts(dir, host = Doctor.Host.MAVEN), dir).single()

        assertEquals("yoriwake { stampedFiles.add(\"$path\") }", offer.line)
        assertEquals(listOf("$path: git.branch, git.commit.id, git.commit.time"), offer.details)
        assertContains(offer.sentence, "skipped when only that changed")
        assertEquals("<stampedFiles><path>$path</path></stampedFiles>  (in the yoriwake plugin's <configuration>)", onMaven.line)
        assertTrue(PathIgnore.matches(path, path))
        listOf(listOf(path), listOf("*"), listOf("app/build/resources/main")).forEach { reads ->
            assertEquals(1, offers(facts(dir, reads = reads), dir).size, "$reads")
        }
    }

    @Test
    fun `no file is offered that is listed, unread, off the class path, no build output or without the commit`(@TempDir dir: File) {
        gitProperties(dir)
        gitProperties(dir, "app/build/elsewhere/git.properties")
        gitProperties(dir, "app/src/main/resources/git.properties")
        gitProperties(dir, "app/build/other/git.properties", head.reversed())
        gitProperties(dir, "app/build/other/git.json")
        mapOf(
            "listed" to facts(dir, stamped = listOf("**/git.properties")),
            "no test read it" to facts(dir, reads = listOf("app/build/resources/main/application.properties")),
            "no build output" to facts(dir, classpath = listOf(File(dir, "app/src/main/resources"))),
            "another commit's id, and no properties file" to facts(dir, classpath = listOf(File(dir, "app/build/other"))),
            "no such directory" to facts(dir, classpath = listOf(File(dir, "app/build/none"))),
            "a root the output is not below" to facts(dir).let { of ->
                of.copy(commitStamps = CommitStamps.Facts(
                    head, emptyList(), listOf(File(dir, "app/build/resources/main")), listOf(File(dir, "app/build").path), File(dir, "elsewhere"),
                ))
            },
        ).forEach { (case, facts) -> assertEquals(emptyList(), offers(facts, dir), case) }
    }

    @Test
    fun `a file that holds a value of the build's own beside the commit is not offered`(@TempDir dir: File) {
        val file = File(dir, "app/build/resources/main/application.properties").apply { parentFile.mkdirs() }
        fun offered(text: String) = file.writeText(text).let { offers(facts(dir), dir).size }

        assertEquals(1, offered("app.version=1.0.$head\n"))
        assertEquals(0, offered("app.version=1.0.$head\nfeature.mode=on\n"))
        assertEquals(0, offered("app.commit.id=$head\napp.mode=on\n"))
        assertEquals(0, offered("git.commit.id=$head\ngit.commit.time=today\ngit.branch=main\nfeature.mode=on\n"))
        assertEquals(0, offered("git.commit.id=$head\ngit.commit.time=today\ngit.feature=on\n"), "under the plugin's own prefix")
        assertEquals(0, offered("app.version=${head.take(8)}\n"), "only a cut id")
        assertEquals(0, offered("app.version=$head\nbroken=\\u00\n"), "no properties file")
    }

    @Test
    fun `the build's own normalization of the file is enough, and a path the setting refuses is not offered`(@TempDir dir: File) {
        gitProperties(dir)
        val main = File(dir, "app/build/resources/main")
        fun ignoring(name: String) = object : ClasspathFiles.Normalization {
            override fun ignoresResource(path: String) = path == name
            override fun ignoresAttribute(name: String) = false
        }
        fun with(normalization: ClasspathFiles.Normalization?) = facts(dir).copy(
            commitStamps = CommitStamps.Facts(head, emptyList(), listOf(main), listOf(File(dir, "app/build").path), dir, normalization = normalization),
        )
        assertEquals(1, offers(with(ignoring("other.properties")), dir).size)
        assertEquals(0, offers(with(ignoring("git.properties")), dir).size)

        listOf("[v2]", head).forEach { name ->
            val module = File(dir, name)
            gitProperties(module)
            assertEquals(0, offers(facts(dir).copy(commitStamps = CommitStamps.Facts(
                head, emptyList(), listOf(File(module, "app/build/resources/main")), listOf(File(module, "app/build").path), dir,
            )), dir).size, name)
        }
    }

    @Test
    fun `on Maven the line repeats what the element holds now, and on Gradle it adds`(@TempDir dir: File) {
        gitProperties(dir)
        fun lines(host: Doctor.Host) =
            offers(facts(dir, plugin, host, ignore = listOf("build.number"), stamped = listOf("a&b/MANIFEST.MF")), dir).map { it.line }

        val place = "  (in the yoriwake plugin's <configuration>), in place of the one there"
        assertEquals(
            listOf(
                "<systemPropertyIgnore><property>build.number</property><property>git.*</property></systemPropertyIgnore>$place",
                "<stampedFiles><path>a&amp;b/MANIFEST.MF</path><path>app/build/resources/main/git.properties</path></stampedFiles>$place",
            ),
            lines(Doctor.Host.MAVEN),
        )
        assertEquals("yoriwake { systemPropertyIgnore.add(\"git.*\") }", lines(Doctor.Host.GRADLE).first())
    }

    @Test
    fun `neither the console nor the report holds a value`(@TempDir dir: File) {
        gitProperties(dir)
        val report = Doctor.task(facts(dir, listOf("git.commit.id" to head, "git.commit.user.name" to "Ada Example", "git.branch" to "secret-branch")), dir)
        Doctor.write(dir, Doctor.Build(emptyList(), emptyList()), report)

        val written = File(dir, Doctor.DOCTOR_FILE).readText()
        assertContains(written, "\"version\": 3,")
        val console = Doctor.lines(report).joinToString("\n")
        listOf(console, written).forEach { text ->
            assertContains(text, "git.commit.user.name")
            assertContains(text, "stampedFiles narrows")
            listOf(head.take(7), "Ada Example", "secret-branch").forEach { assertFalse(it in text, text) }
        }
    }
}
