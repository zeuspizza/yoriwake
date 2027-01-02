package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The bundled jar's `done-check` on a reactor of two modules, one of them with integration tests. */
@DisabledOnOs(OS.WINDOWS, disabledReason = "the wrapper that names the test's Maven is a shell script")
class DoneCheckFunctionalTest : SelectionFunctionalFixture() {

    private fun write(project: File, path: String, text: String) = File(project, path).apply { parentFile.mkdirs() }.writeText(text)

    private fun mvn(version: String, project: File, vararg arguments: String) = FunctionalMaven.run(version, project, *arguments)

    private val parent = """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion><groupId>acme</groupId><artifactId>parent</artifactId><version>1</version><packaging>pom</packaging>
          <modules><module>lib</module><module>app</module></modules>
          <properties><maven.compiler.release>17</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding></properties>
          <dependencies><dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><version>5.13.3</version><scope>test</scope></dependency></dependencies>
          <build><plugins>
            <plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version></plugin>
            <plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId>
              <version>${'$'}{yoriwake.version}</version><extensions>true</extensions></plugin>
          </plugins></build>
        </project>
    """.trimIndent()

    private fun module(name: String, more: String) = """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion><parent><groupId>acme</groupId><artifactId>parent</artifactId><version>1</version></parent>
          <artifactId>$name</artifactId>$more
        </project>
    """.trimIndent()

    private val failsafe = "<plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.5.6</version>" +
        "<executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions></plugin>"

    private fun test(name: String, type: String) =
        "package acme;\nclass $name {\n    @org.junit.jupiter.api.Test void one() { org.junit.jupiter.api.Assertions.assertEquals(1, new $type().one()); }\n}\n"

    private fun lib(project: File, body: String) =
        write(project, "lib/src/main/java/acme/Lib.java", "package acme;\npublic class Lib { public int one() { return $body; } }\n")

    private fun recorded(dir: File, app: String = failsafe, version: String = maven): File = File(dir, "reactor").also { project ->
        write(project, "pom.xml", parent)
        write(project, "lib/pom.xml", module("lib", ""))
        write(project, "app/pom.xml", module("app", "<dependencies><dependency><groupId>acme</groupId><artifactId>lib</artifactId><version>1</version></dependency></dependencies><build><plugins>$app</plugins></build>"))
        lib(project, "1")
        write(project, "app/src/main/java/acme/App.java", "package acme;\npublic class App { public int one() { return new Lib().one(); } }\n")
        write(project, "lib/src/test/java/acme/LibTest.java", test("LibTest", "Lib"))
        write(project, "lib/src/main/java/acme/Aa.java", "package acme;\npublic class Aa { public int one() { return 1; } }\n")
        write(project, "lib/src/test/java/acme/AaTest.java", test("AaTest", "Aa"))
        write(project, "app/src/test/java/acme/AppTest.java", test("AppTest", "App"))
        write(project, "app/src/test/java/acme/AppIT.java", test("AppIT", "App"))
        write(project, ".gitignore", "target/\n")
        FunctionalMaven.wrapper(version, project)
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a reactor")
        mvn(version, project, "verify").succeeded()
        mvn(version, project, "package", "-Dmaven.test.skip.exec=true", "yoriwake:query").succeeded()
        mvn(version, project, "yoriwake:mcp-setup").succeeded()
    }

    /** The reactor with a module `slow` that only a profile adds, committed, and no map that knows its commit. */
    private fun withProfileModule(project: File) {
        File(project, "pom.xml").edit { it.replace("</project>", "<profiles><profile><id>slow</id><modules><module>slow</module></modules></profile></profiles></project>") }
        write(project, "slow/pom.xml", module("slow", ""))
        commit(project, "a module of a profile")
    }

    private fun commit(project: File, message: String) {
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", message)
    }

    private fun slowTest(project: File, body: String) =
        write(project, "slow/src/test/java/acme/SlowTest.java", "package acme;\nclass SlowTest { @org.junit.jupiter.api.Test void one() { $body } }\n")

    private fun maps(project: File) = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().filter { File(it, "map-digest").isFile }

    private val untested = "- the change is in modules whose Maven profile is off, so their tests did not run: \"slow\""
    private val unknown = "- nothing tells whether modules changed whose Maven profile is off, and their tests did not run: \"slow\""
    private val named = "Not built, as their Maven profile is off: \"slow\"."

    private fun assertCheck(project: File, exit: Int, says: String) {
        val (code, output) = check(project)
        assertEquals(exit, code, output)
        assertContains(output, says)
    }

    private fun check(project: File): Pair<Int, String> {
        val output = File(project.parentFile, "output.txt")
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-jar", ".yoriwake/yoriwake-mcp/yoriwake-mcp.jar", "done-check")
            .directory(project).redirectErrorStream(true).redirectOutput(output).start()
        process.outputStream.close()
        assertTrue(process.waitFor(10, TimeUnit.MINUTES), output.readText())
        return process.exitValue() to output.readText()
    }

    @Test
    fun `a yes over every execution of the reactor, and a no for a failure, a module left out and a filter`(@TempDir dir: File) {
        val project = recorded(dir)
        lib(project, "2 - 1")

        val (passed, yes) = check(project)
        assertEquals(0, passed, yes)
        // The check's own properties make no run a full one: `AaTest` ran before anything met `Lib`.
        assertContains(yes, "3 tests ran in 3 test tasks and none failed; 1 left out")

        lib(project, "2")
        val (failed, no) = check(project)
        assertEquals(1, failed, no)
        assertContains(no, "- lib surefire:test (default-test): 1 failure")

        lib(project, "1 + 0")
        write(project, ".mvn/maven.config", "-pl\nlib\n")
        val (partial, left) = check(project)
        assertEquals(1, partial, left)
        assertContains(left, "Maven left out modules (-pl or -rf): \"acme:app\", \"acme:parent\"")

        write(project, ".mvn/maven.config", "-DexcludedGroups=slow\n")
        val (filtered, slow) = check(project)
        assertEquals(1, filtered, slow)
        assertContains(slow, "filtered (-DexcludedGroups=slow)")

        write(project, ".mvn/maven.config", "-DskipTests\n")
        val (off, none) = check(project)
        assertEquals(1, off, none)
        assertContains(none, "lib surefire:test (default-test) was switched off for this run, by -DskipTests")
    }

    /** Yoriwake cannot join a test run inside Maven's own JVM, so the build's exit code speaks for it, where it does. */
    @Test
    fun `an execution yoriwake declines is a no under a filter of the run, and where nothing fails the build over it`(@TempDir dir: File) {
        val inProcess = failsafe.replace("<executions>", "<configuration><forkCount>0</forkCount></configuration><executions>")
        val project = recorded(dir, inProcess)
        lib(project, "2 - 1")
        val (passed, yes) = check(project)
        assertEquals(0, passed, yes)
        assertContains(yes, "Run without yoriwake, by the build's exit code alone: \"app failsafe:integration-test (default)\".")

        write(project, ".mvn/maven.config", "-Dit.test=AppIT\n")
        val (filtered, some) = check(project)
        assertEquals(1, filtered, some)
        assertContains(some, "app failsafe:integration-test (default) ran only some of its tests, by -Dit.test=AppIT")
        File(project, ".mvn/maven.config").delete()

        // Which only the selecting run switches on.
        val pom = File(project, "app/pom.xml").readText()
        val profile = "<profiles><profile><id>quick</id><activation><property><name>yoriwake.select</name></property></activation>" +
            "<properties><maven.test.failure.ignore>true</maven.test.failure.ignore></properties></profile></profiles>"
        write(project, "app/pom.xml", pom.replace("</project>", "$profile</project>"))
        val (passedOver, ignored) = check(project)
        assertEquals(1, passedOver, ignored)
        assertContains(ignored, "app failsafe:integration-test (default) ran without yoriwake, and the build ignores its failures")
        write(project, "app/pom.xml", pom)

        File(project, "app/pom.xml").edit { it.replace("<goal>verify</goal>", "") }
        val (unread, no) = check(project)
        assertEquals(1, unread, no)
        assertContains(no, "app failsafe:integration-test (default) ran without yoriwake, and the build ignores its failures")
    }

    /** Maven 4 takes `-fn` over the check's own `--fail-at-end`, and the build is green. */
    @Test
    fun `a module that does not compile is a no though the build passes over it`(@TempDir dir: File) {
        val project = recorded(dir, version = FunctionalMaven.PRE_RELEASE)
        write(project, ".mvn/maven.config", "-fn\n")
        write(project, "app/src/main/java/acme/App.java", "package acme;\nnothing\n")

        val (exit, output) = check(project)

        assertEquals(1, exit, output)
        assertContains(output, "- Maven could not build modules: \"acme:app\"")
    }

    /** Neither starts, and the build says so on every run. */
    @Test
    fun `an execution bound to no phase, one the POM skips and a module of a profile that is off keep no check from passing`(@TempDir dir: File) {
        val project = recorded(
            dir,
            "<plugin><artifactId>maven-surefire-plugin</artifactId><executions><execution><id>default-test</id><phase>none</phase></execution></executions></plugin>" +
                failsafe.replace("<executions>", "<configuration><skipITs>true</skipITs></configuration><executions>"),
        )
        lib(project, "2 - 1")
        File(project, "pom.xml").edit { it.replace("</project>", "<profiles><profile><id>slow</id><modules><module>slow</module></modules></profile></profiles></project>") }
        write(project, "slow/pom.xml", module("slow", ""))
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a module of a profile")
        // The map's commit has no such module yet.
        mvn(maven, project, "verify").succeeded()

        val (exit, output) = check(project)

        assertEquals(0, exit, output)
        assertContains(output, "Not built, as their Maven profile is off: \"slow\".")

        write(project, "slow/src/test/java/acme/SlowTest.java", "package acme;\nclass SlowTest { @org.junit.jupiter.api.Test void one() { throw new Error(); } }\n")
        val (untested, no) = check(project)
        assertEquals(1, untested, no)
        assertContains(no, "- the change is in modules whose Maven profile is off, so their tests did not run: \"slow\"")
        assertContains(output, "Skipped by the build: \"app failsafe:integration-test (default)\".")
        assertContains(output, "Not part of `mvn verify`: \"app surefire:test (default-test)\".")

        // Committed, so only the map's commit still tells that no run tested it.
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a test of the module")
        lib(project, "3 - 2")
        val (committed, stillNo) = check(project)
        assertEquals(1, committed, stillNo)
        assertContains(stillNo, "- the change is in modules whose Maven profile is off, so their tests did not run: \"slow\"")
    }

    /** Each run may record the maps at the commit with the change, after which they no longer tell of it. */
    @Test
    fun `a change committed in a module of a profile that is off is a no wherever the maps are`(@TempDir dir: File) {
        val project = recorded(dir)
        withProfileModule(project)
        mvn(maven, project, "verify").succeeded()
        slowTest(project, "throw new Error();")
        commit(project, "a test of the module")
        repeat(2) { assertCheck(project, 1, untested) }

        // Every test of the modules that are built runs too.
        File(project, "pom.xml").edit { it.replace("<properties>", "<properties><some.other>1</some.other>") }
        commit(project, "and the POM")
        repeat(2) { assertCheck(project, 1, untested) }

        maps(project).first { "lib" in it.name }.deleteRecursively()
        repeat(2) { assertCheck(project, 1, untested) }

        mvn(maven, project, "verify").succeeded()
        assertCheck(project, 1, untested)

        maps(project).forEach(File::deleteRecursively)
        repeat(2) { assertCheck(project, 1, untested) }
    }

    /** The first check's own run records maps, and with them a commit that has the change already. */
    @Test
    fun `without a map a module of a profile that is off is a no until a check has built it`(@TempDir dir: File) {
        val project = recorded(dir)
        withProfileModule(project)
        slowTest(project, "throw new Error();")
        commit(project, "a test of the module")
        maps(project).forEach(File::deleteRecursively)
        repeat(2) { assertCheck(project, 1, unknown) }
        assertTrue(maps(project).isNotEmpty(), "the checks recorded")

        write(project, ".mvn/maven.config", "-Pslow\n")
        assertCheck(project, 1, "- slow surefire:test (default-test): 1 failure")
        slowTest(project, "")
        commit(project, "a test that passes")
        assertCheck(project, 0, "Done check passed")
        File(project, ".mvn/maven.config").delete()
        repeat(2) { assertCheck(project, 0, named) }

        slowTest(project, "throw new Error();")
        commit(project, "it fails again")
        repeat(2) { assertCheck(project, 1, untested) }
    }

    /** Both have that directory as theirs. */
    @Test
    fun `a module is not built where another POM of its directory is`(@TempDir dir: File) {
        val project = recorded(dir)
        withProfileModule(project)
        File(project, "pom.xml").edit { it.replace("<profiles>", "<profiles><profile><id>other</id><modules><module>slow/pom-other.xml</module></modules></profile>") }
        write(project, "slow/pom-other.xml", module("other", ""))
        commit(project, "and another by its POM")
        mvn(maven, project, "verify").succeeded()
        slowTest(project, "")
        commit(project, "a test of the module")
        assertCheck(project, 1, "$untested, \"slow/pom-other.xml\"")
        write(project, ".mvn/maven.config", "-Pother\n")
        assertCheck(project, 1, untested)
        write(project, ".mvn/maven.config", "-Pslow,other\n")
        assertCheck(project, 0, "Done check passed")
        File(project, ".mvn/maven.config").delete()
        assertCheck(project, 0, "Not built, as their Maven profile is off: \"slow\", \"slow/pom-other.xml\".")
    }

    /** Its tests never run again, so its map stays where it is, and its commit tells of every later change. */
    @Test
    fun `the old map of an execution the POM skips keeps no done check from passing once the module was built`(@TempDir dir: File) {
        val project = recorded(dir)
        withProfileModule(project)
        mvn(maven, project, "verify").succeeded()
        File(project, "app/pom.xml").edit { it.replace("<executions>", "<configuration><skipITs>true</skipITs></configuration><executions>") }
        slowTest(project, "")
        commit(project, "app's integration tests stop, the module gets a test")
        mvn(maven, project, "verify").succeeded()
        assertCheck(project, 1, untested)
        write(project, ".mvn/maven.config", "-Pslow\n")
        assertCheck(project, 0, "Done check passed")
        File(project, ".mvn/maven.config").delete()
        assertCheck(project, 0, named)
    }

    @Test
    fun `a clone without a map compares a module of a profile that is off with the default branch`(@TempDir dir: File) {
        val origin = recorded(File(dir, "origin").apply { mkdirs() })
        withProfileModule(origin)
        git(dir, "clone", "-q", origin.path, "clone")
        val project = File(dir, "clone")
        listOf("user.name" to "t", "user.email" to "t@example.org").forEach { (name, value) -> git(project, "config", name, value) }
        mvn(maven, project, "yoriwake:mcp-setup").succeeded()
        repeat(2) { assertCheck(project, 0, named) }

        maps(project).forEach(File::deleteRecursively)
        slowTest(project, "throw new Error();")
        commit(project, "a test of the module")
        repeat(2) { assertCheck(project, 1, untested) }

        // Somebody else's, pulled: a no while a map is older.
        git(project, "reset", "-q", "--hard", "origin/HEAD")
        assertCheck(project, 0, named)
        slowTest(origin, "")
        commit(origin, "their test of the module")
        git(project, "pull", "-q")
        assertCheck(project, 1, untested)
        maps(project).forEach(File::deleteRecursively)
        mvn(maven, project, "verify").succeeded()
        assertCheck(project, 0, named)
    }

    /** Its map stays at the commit it was recorded at, and what changed in the module since was tested with the others. */
    @Test
    fun `a map left by an execution that is declined or no longer runs keeps no done check from passing`(@TempDir dir: File) {
        val stopped = mapOf(
            "declined" to "<configuration><forkCount>0</forkCount></configuration>",
            "unbound" to "<executions><execution><id>default-test</id><phase>none</phase></execution></executions>",
        ).filterNot { (name, change) ->
            val project = recorded(File(dir, name).apply { mkdirs() })
            File(project, "pom.xml").edit { it.replace("</project>", "<profiles><profile><id>slow</id><modules><module>slow</module></modules></profile></profiles></project>") }
            write(project, "slow/pom.xml", module("slow", ""))
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "a module of a profile")
            mvn(maven, project, "verify").succeeded()
            File(project, "app/pom.xml").edit { it.replace("<build><plugins>", "<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>$change</plugin>") }
            write(project, "slow/src/test/java/acme/SlowTest.java", test("SlowTest", "Object").replace("new Object().one()", "1"))
            git(project, "add", ".")
            git(project, "commit", "-q", "-m", "app's unit tests stop, the module gets a test")
            mvn(maven, project, "verify", "-Pslow").succeeded()

            val (exit, output) = check(project)
            exit == 0 && "Not built, as their Maven profile is off: \"slow\"." in output
        }.keys

        assertEquals(emptySet(), stopped)
    }
}
