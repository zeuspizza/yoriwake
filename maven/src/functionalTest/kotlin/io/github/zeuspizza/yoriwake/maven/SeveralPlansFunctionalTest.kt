package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Surefire handing one JVM a test plan per class: JUnit 4 alone on Surefire 3.6.1, and any engine in
 * reused forks. A recording must read such a JVM as one, and miss nothing its classes share.
 */
class SeveralPlansFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun git(project: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    private fun write(project: File, path: String, text: String) =
        File(project, path).apply { parentFile.mkdirs() }.writeText(text)

    private fun main(project: File, name: String, body: String = "public int v() { return 1; }") =
        write(project, "up/src/main/java/acme/$name.java", "package acme;\npublic class $name {\n    $body\n}\n")

    private fun junit4(project: File, name: String, body: String) =
        write(project, "down/src/test/java/acme/$name.java", "package acme;\nimport org.junit.*;\npublic class $name {\n    $body\n}\n")

    /** What a test needs of [main] class [name]: a call, so its coverage names it. */
    private fun calls(name: String) = "@Test public void t() { Assert.assertEquals(1, new $name().v()); }"

    /** Module `up` with classes A, B, C and a test of its own; `down`, whose test classes each test writes, uses it. */
    private fun reactor(dir: File, junit: String, surefire: String, configuration: String = ""): File = File(dir, "reactor").also { project ->
        val coordinates = { artifact: String -> "<groupId>acme</groupId><artifactId>$artifact</artifactId><version>1</version>" }
        val parent = "<modelVersion>4.0.0</modelVersion><parent>${coordinates("parent")}</parent>"
        write(
            project, "pom.xml",
            """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>${coordinates("parent")}<packaging>pom</packaging>
              <modules><module>up</module><module>down</module></modules>
              <properties><maven.compiler.release>17</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>
              <dependencies><dependency>$junit<scope>test</scope></dependency></dependencies>
              <build><plugins>
                <plugin><artifactId>maven-surefire-plugin</artifactId><version>$surefire</version><configuration>$configuration</configuration></plugin>
                <plugin><groupId>org.jacoco</groupId><artifactId>jacoco-maven-plugin</artifactId><version>0.8.13</version>
                  <executions><execution><goals><goal>prepare-agent</goal></goals></execution></executions></plugin>
                <plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId>
                  <version>${'$'}{yoriwake.version}</version><extensions>true</extensions></plugin>
              </plugins></build>
            </project>
            """.trimIndent(),
        )
        write(project, "up/pom.xml", "<project>$parent<artifactId>up</artifactId></project>")
        write(
            project, "down/pom.xml",
            "<project>$parent<artifactId>down</artifactId><dependencies><dependency>${coordinates("up")}</dependency></dependencies></project>",
        )
        write(project, ".gitignore", "target/\n")
        listOf("A", "B", "C").forEach { main(project, it) }
    }

    private val junit413 = "<groupId>junit</groupId><artifactId>junit</artifactId><version>4.13.2</version>"

    /** [reactor] on JUnit 4 alone and the Surefire that then runs a plan per class. */
    private fun planPerClass(dir: File): File = reactor(dir, junit413, "3.6.1").also { project ->
        write(project, "up/src/test/java/acme/UpTest.java", "package acme;\npublic class UpTest {\n    @org.junit.Test public void t() { new A().v(); }\n}\n")
    }

    /** What the builds' environment holds beyond Maven's own; a filtered resource takes its value from it. */
    private val environment = mutableMapOf("MIDDLE" to "a", "LAST" to "a")

    private fun mvn(project: File, vararg arguments: String): String =
        FunctionalMaven.run(maven, project, "package", *arguments, environment = environment).succeeded().output

    private fun recorded(project: File) {
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a reactor")
        mvn(project)
    }

    private fun downMap(project: File): File =
        File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("acme-down-") }

    private fun rows(project: File, table: String): List<List<String>> =
        File(downMap(project), table).readLines().filter(String::isNotBlank).map { it.split('\t') }

    /** The test classes of `down` that ran a test after [edit], undone afterwards. */
    private fun ranAfter(project: File, path: String, edit: (String) -> String): Set<String> {
        val file = File(project, path)
        val before = file.readText()
        file.writeText(edit(before).also { check(it != before) { "the edit changed nothing in $path" } })
        val ran = select(project)
        file.writeText(before)
        return ran
    }

    private fun select(project: File, vararg flags: String = arrayOf("-Dyoriwake.select")): Set<String> {
        val reports = File(project, "down/target/surefire-reports")
        reports.deleteRecursively()
        said = mvn(project, *flags).lines().filter { "[yoriwake]" in it }.joinToString("\n")
        return reports.listFiles().orEmpty().filter { it.name.startsWith("TEST-") && "<testcase" in it.readText() }
            .mapTo(HashSet()) { it.name.removePrefix("TEST-acme.").removeSuffix(".xml") }
    }

    private fun assertRan(expected: Set<String>, project: File, path: String, edit: (String) -> String) =
        assertEquals(expected, ranAfter(project, path, edit), said)

    /** What yoriwake said in the last selecting build. */
    private var said = ""

    private fun source(name: String) = "up/src/main/java/acme/$name.java"

    /** `up`'s own test, and an edit to it that no test of `down` reaches. */
    private val upTest = "up/src/test/java/acme/UpTest.java"
    private val unreached = { text: String -> text.replace("new A().v();", "int x = new A().v();") }

    private val otherValue = { text: String -> text.replace("return 1", "return 2 - 1") }

    @Test
    fun `JUnit 4 alone on Surefire 3_6_1 runs only what an edit reaches`(@TempDir dir: File) {
        val project = planPerClass(dir)
        listOf("A", "B", "C").forEach { junit4(project, "Use${it}Test", calls(it)) }
        recorded(project)

        val jvms = rows(project, "positions.tsv").groupBy { it[0] }
        assertEquals(listOf(3), jvms.values.map { it.size }, "three plans, one JVM")
        assertEquals(emptyList(), rows(project, "first-touch.tsv").filter { it[2] == "*" })
        assertRan(setOf("UseCTest"), project, source("C"), otherValue)
        assertRan(emptySet(), project, upTest, unreached)
        // An edit the first class reaches runs it and everything after it.
        assertRan(setOf("UseATest", "UseBTest", "UseCTest"), project, source("A"), otherValue)
        // What a selecting run of a commit left out, a complement run of it runs.
        File(project, source("C")).apply { writeText(otherValue(readText())) }
        git(project, "commit", "-q", "-am", "an edit")
        assertEquals(setOf("UseCTest"), select(project, "-Dyoriwake.select", "-Dyoriwake.base=HEAD~1"), said)
        assertEquals(setOf("UseATest", "UseBTest"), select(project, "-Dyoriwake.complement"), said)
    }

    @Test
    fun `a new class widens no selection in a JVM of several plans, and runs every test once that JVM has no listings row`(@TempDir dir: File) {
        val project = planPerClass(dir)
        listOf("A", "B", "C").forEach { junit4(project, "Use${it}Test", calls(it)) }
        recorded(project)
        val jvm = rows(project, "positions.tsv").map { it[0] }.distinct().single()
        val listings = File(downMap(project), "listing-touch.tsv")
        assertEquals(1, listings.readLines().count { it.startsWith("$jvm\t") && "\trecorded\t" in it }, listings.readText())
        val callsNew = { text: String -> text.replace("return 1", "return new Added().v()") }
        main(project, "Added")

        assertRan(setOf("UseCTest"), project, source("C"), callsNew)

        listings.writeText(listings.readLines().filterNot { it.startsWith("$jvm\t") }.joinToString("") { "$it\n" })
        assertRan(setOf("UseATest", "UseBTest", "UseCTest"), project, source("C"), callsNew)
        assertContains(said, "every test ran: the map has no coverage for acme.Added")
    }

    @Test
    fun `no plan of a test JVM prints into the result file of its own class or the next one`(@TempDir dir: File) {
        val project = planPerClass(dir)
        listOf("A", "B", "C").forEach { junit4(project, "Use${it}Test", calls(it)) }
        recorded(project)

        val recorded = FunctionalMaven.printedByTests(File(project, "down"))
        assertEquals(setOf("acme.UseATest", "acme.UseBTest", "acme.UseCTest"), recorded.keys)
        assertEquals(emptyMap(), recorded.filterValues { it.isNotEmpty() })

        assertRan(setOf("UseBTest", "UseCTest"), project, source("B"), otherValue)
        assertEquals(emptyMap(), FunctionalMaven.printedByTests(File(project, "down")).filterValues { it.isNotEmpty() })
    }

    @Test
    fun `reused forks leave no JVM unobserved and run what an edit reaches`(@TempDir dir: File) {
        val project = reactor(
            dir, "<groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><version>5.13.3</version>", "3.5.6",
            "<forkCount>2</forkCount><reuseForks>true</reuseForks>",
        )
        (1..6).forEach { i ->
            main(project, "M$i")
            write(
                project, "down/src/test/java/acme/Use${i}Test.java",
                "package acme;\nclass Use${i}Test {\n    @org.junit.jupiter.api.Test void t() throws Exception { new M$i().v(); Thread.sleep(150); }\n}\n",
            )
        }
        recorded(project)

        val positions = rows(project, "positions.tsv")
        assertEquals(6, positions.size)
        assertTrue(positions.map { it[0] }.distinct().size <= 2, "a JVM per fork: $positions")
        assertEquals(emptyList(), rows(project, "first-touch.tsv").filter { it[2] == "*" })
        assertTrue("Use6Test" in ranAfter(project, source("M6"), otherValue))
        assertContains(said, "down surefire:test (default-test): narrowing")
    }

    @Test
    fun `a class whose teardown is first to load a class a later one executes runs when it changes`(@TempDir dir: File) {
        val project = planPerClass(dir)
        main(project, "X")
        junit4(project, "UseATest", calls("A"))
        junit4(project, "UseBTest", calls("B") + "\n    @AfterClass public static void after() throws Exception { Class.forName(\"acme.X\", false, UseBTest.class.getClassLoader()); }")
        junit4(project, "UseCTest", calls("X"))
        recorded(project)

        assertRan(setOf("UseBTest", "UseCTest"), project, source("X"), otherValue)
    }

    @Test
    fun `a class whose teardown is first to read a classpath file runs when it changes, the JVM's last one too`(@TempDir dir: File) {
        val project = planPerClass(dir)
        val reads = { file: String ->
            "\n    @AfterClass public static void after() throws Exception { try (java.io.InputStream in = UseATest.class.getResourceAsStream(\"/$file\")) { in.read(); } }"
        }
        // Filtered, so what the build writes changes with no source behind it; an edited resource runs everything.
        File(project, "down/pom.xml").apply {
            writeText(
                readText().replace(
                    "</project>",
                    "<build><testResources><testResource><directory>src/test/resources</directory><filtering>true</filtering></testResource></testResources></build></project>",
                ),
            )
        }
        listOf("middle", "last").forEach { write(project, "down/src/test/resources/$it.txt", "\${env.${it.uppercase()}}\n") }
        junit4(project, "UseATest", calls("A"))
        junit4(project, "UseBTest", calls("B") + reads("middle.txt"))
        junit4(project, "UseCTest", calls("C") + reads("last.txt"))
        recorded(project)

        environment["MIDDLE"] = "b"
        assertRan(setOf("UseBTest", "UseCTest"), project, upTest, unreached)
        environment["MIDDLE"] = "a"
        environment["LAST"] = "b"
        assertRan(setOf("UseCTest"), project, upTest, unreached)
    }

    @Test
    fun `a class using what an earlier plan's class left in a static field runs when that changes`(@TempDir dir: File) {
        val project = planPerClass(dir)
        main(project, "Cache", "public static Object kept;")
        main(project, "Value", "public String toString() { return \"v\"; }")
        junit4(project, "UseATest", calls("A"))
        junit4(project, "UseBTest", "@Test public void t() { Cache.kept = new Value(); }")
        junit4(project, "UseCTest", "@Test public void t() { if (Cache.kept != null) Assert.assertNotNull(Cache.kept); }")
        recorded(project)

        assertRan(setOf("UseBTest", "UseCTest"), project, source("Value")) { it.replace("\"v\"", "\"w\"") }
    }
}
