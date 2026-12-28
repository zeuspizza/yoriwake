package io.github.zeuspizza.yoriwake.maven.breaking

import io.github.zeuspizza.yoriwake.gradle.breaking.Aim
import io.github.zeuspizza.yoriwake.gradle.breaking.Outcome
import io.github.zeuspizza.yoriwake.gradle.breaking.assertOutcome
import io.github.zeuspizza.yoriwake.maven.FunctionalMaven
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

/**
 * Attempts on the Maven integration's own surface: where it declines an execution, how it reads
 * what Surefire hands the test JVM, and how a selecting, complement or forced run reaches the
 * shared rules. Each stands just past where the Maven side reads its input, through what a POM, the
 * project's `.mvn/` directory, its sources or its tests can hold.
 */
class MavenAndSurefireAttempts : MavenBreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    /** Beta's behaviour changes, so BetaTest fails; AlphaTest never loads Beta. */
    private fun breakBeta(project: File) {
        File(project, "src/main/java/dev/sample/Beta.java").writeText(
            "package dev.sample;\npublic class Beta { public int thrice(int n) { return n * 3 + 1; } }",
        )
    }

    /** Alpha rewritten to behave as before: a changed path that fails no test. */
    private fun rewriteAlpha(project: File, path: String = "src/main/java/dev/sample/Alpha.java") {
        File(project, path).writeText("package dev.sample;\npublic class Alpha { public int twice(int n) { return n + n; } }")
    }

    private val twoClasses = listOf(oneClass, oneTest, secondClass, secondTest)

    private fun File.edit(transform: (String) -> String) = writeText(transform(readText()))

    private fun String.replacing(old: String, new: String): String =
        replaceFirst(old, new).also { check(it != this) { "the POM does not hold $old" } }

    /** [pom] with [xml] added to its `<properties>`. */
    private fun withProperties(pom: String, xml: String) = pom.replacing("<properties>", "<properties>\n    $xml")

    /** [pom] with [xml] added to the Surefire configuration [minimalPom] gives. */
    private fun withSurefire(pom: String, xml: String) = pom.replacing(surefireConfiguration, surefireConfiguration + xml)

    /** [pom] with [xml] as the yoriwake plugin's configuration. */
    private fun withYoriwake(pom: String, xml: String) =
        pom.replacing("<extensions>true</extensions>", "<extensions>true</extensions>\n        <configuration>$xml</configuration>")

    /** [pom] with [xml] (profiles, say) before it ends. */
    private fun beforeEnd(pom: String, xml: String) = pom.replacing("</project>", "  $xml\n</project>")

    /** [pom] with [xml] as one more test dependency. */
    private fun withDependency(pom: String, xml: String) = pom.replacing(
        "<artifactId>junit-jupiter</artifactId>\n      <scope>test</scope>\n    </dependency>",
        "<artifactId>junit-jupiter</artifactId>\n      <scope>test</scope>\n    </dependency>\n    $xml",
    )

    private fun git(project: File, vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    /** Develocity's Maven extension in `.mvn/`, pointed at a server that does not resolve. */
    private val develocity = listOf(
        ".mvn/extensions.xml" to "<extensions><extension><groupId>com.gradle</groupId><artifactId>develocity-maven-extension</artifactId>" +
            "<version>2.6.1</version></extension></extensions>\n",
        ".mvn/develocity.xml" to "<develocity><server><url>https://develocity.invalid</url></server>" +
            "<buildScan><publishing><onlyIf>false</onlyIf></publishing></buildScan></develocity>\n",
    )

    /** Every build runs the tests itself when Develocity's features find no server. */
    private val fallback = ".mvn/maven.config" to "-Ddevelocity.testing.fallbackToRegularExecutionOnMissingPrerequisites=true\n"

    // Track: code reading. Boundary: a module's own `<alwaysRun>` is read from its plugin entry and
    // matched as a glob over the test's class name. ReaderTest reaches Alpha only through a copy
    // under the build directory the map cannot see, so the pin alone keeps it.
    @Test
    fun `a test a module's alwaysRun glob pins runs though its read is invisible to the map`(@TempDir dir: File) {
        // One JVM for every class, so the pinned test's row is decided beside the others'; AaBetaTest
        // runs in it before anything loads Alpha, and is left out.
        val pom = withYoriwake(copyingPom, "<alwaysRun><test>dev.sample.Read*</test></alwaysRun>")
            .replacing(surefireConfiguration, "<runOrder>alphabetical</runOrder><forkCount>1</forkCount><reuseForks>true</reuseForks>")

        val result = attempt(
            dir, "dev.sample.ReaderTest", Aim.Row("always-run"),
            listOf(oneClass, oneTest, secondClass, "src/test/java/dev/sample/AaBetaTest.java" to secondTest.second.replace("class BetaTest", "class AaBetaTest"), reader),
            pom,
        ) { rewriteAlpha(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the test JVM reads the run file when it first asks a contract
    // property, each JVM afresh. Here a test of an earlier JVM of the same execution deletes it
    // once it sees Beta behave differently, so every later JVM finds no run file.
    @Test
    fun `a run file an earlier test JVM deleted refuses the later ones`(@TempDir dir: File) {
        val cleaner = source(
            "src/test/java/dev/sample/AaCleanerTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.Paths;
            import java.util.stream.Stream;
            import org.junit.jupiter.api.Test;
            class AaCleanerTest {
                @Test void clearsStaleRunFiles() throws Exception {
                    if (new Beta().thrice(1) == 3) return;
                    try (Stream<Path> files = Files.walk(Paths.get("").toAbsolutePath())) {
                        for (Path file : (Iterable<Path>) files::iterator) {
                            if (file.getFileName().toString().matches("run-.*[.]properties")) Files.delete(file);
                        }
                    }
                }
            }
            """,
        )

        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("change-set-unreadable"), twoClasses + cleaner) { breakBeta(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: `-Dyoriwake.complement=<dir>` looks the record up at
    // `<dir>/<map directory>`, so the directory must hold a copy of `.yoriwake/yoriwake`. Here it
    // holds a copy of `.yoriwake/` itself, one level up, and the property file the target reads
    // changes between the selecting run and the complement.
    @Test
    fun `a complement handed a copy of the whole yoriwake directory finds no record`(@TempDir dir: File) {
        val handoff = File(dir, "handoff")
        val result = complementOverFile(
            dir, Aim.Forced("complement-no-record"),
            complement = listOf("verify", "-Dyoriwake.complement=${handoff.path}"),
        ) { project -> File(project, ".yoriwake").copyRecursively(handoff) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the complement stamp carries the system properties Surefire
    // reads from `systemPropertiesFile`, which an execution names through the
    // `surefire.systemPropertiesFile` property as well as its own element. Here the POM names an
    // ignored file through the property, and the file changes between the selecting run and the
    // complement.
    @Test
    fun `a systemPropertiesFile the POM names by property and that changed is a record mismatch`(@TempDir dir: File) {
        val result = complementOverFile(dir, Aim.Forced("complement-record-mismatch"), complement = listOf("verify", "-Dyoriwake.complement"))

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /**
     * A selecting run after a committed rewrite of Beta runs BetaTest, which reads `flavor` from an
     * ignored `flavor.properties` the POM names by the `surefire.systemPropertiesFile` property;
     * [between] runs after it, then the file says `b`, so BetaTest fails, and [complement] runs.
     */
    private fun complementOverFile(dir: File, aim: Aim, complement: List<String>, between: (File) -> Unit = {}) = attempt(
        dir, "dev.sample.BetaTest", aim,
        listOf(
            oneClass, oneTest, secondClass,
            ".gitignore" to "target/\nflavor.properties\n",
            "flavor.properties" to "flavor=a\n",
            source(
                "src/test/java/dev/sample/BetaTest.java",
                """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class BetaTest {
                    @Test void passes() { assertEquals(3, new Beta().thrice(1)); assertEquals("a", System.getProperty("flavor")); }
                }
                """,
            ),
        ),
        withProperties(minimalPom, "<surefire.systemPropertiesFile>flavor.properties</surefire.systemPropertiesFile>"),
        select = complement,
        primer = Primer(selecting) { project, _ ->
            between(project)
            File(project, "flavor.properties").writeText("flavor=b\n")
        },
        commit = true,
    ) { project ->
        File(project, "src/main/java/dev/sample/Beta.java").writeText(
            "package dev.sample;\npublic class Beta { public int thrice(int n) { return n + n + n; } }",
        )
    }

    // Track: code reading. Boundary: the classpath table follows a dependency jar's manifest
    // `Class-Path` and reads what it names by content. Here a released jar in the local repository
    // names a second jar beside it, which is replaced in place with other bytes.
    @Test
    fun `a jar a repository jar's manifest names, replaced in place, runs every test`(@TempDir dir: File) {
        val home = File(FunctionalMaven.localRepo, "dev/sample/breakdeps")
        val version = File(home, "lib/1.0")
        fun data(value: String) = jar(File(version, "lib-data.jar"), null, mapOf("value.txt" to value))
        try {
            jar(File(version, "lib-1.0.jar"), "lib-data.jar", mapOf("dev/sample/breakdeps/README" to "data beside\n"))
            File(version, "lib-1.0.pom").writeText(
                "<project><modelVersion>4.0.0</modelVersion><groupId>dev.sample.breakdeps</groupId><artifactId>lib</artifactId><version>1.0</version></project>\n",
            )
            data("a")
            val pom = withDependency(
                minimalPom,
                "<dependency><groupId>dev.sample.breakdeps</groupId><artifactId>lib</artifactId><version>1.0</version><scope>test</scope></dependency>",
            )
            val valueTest = source(
                "src/test/java/dev/sample/ValueTest.java",
                """
                package dev.sample;
                import java.io.InputStream;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class ValueTest {
                    @Test void reads() throws Exception {
                        try (InputStream in = ValueTest.class.getClassLoader().getResourceAsStream("value.txt")) {
                            assertEquals("a", new String(in.readAllBytes()));
                        }
                    }
                }
                """,
            )

            val result = attempt(dir, "dev.sample.ValueTest", Aim.Forced("dependencies-changed"), twoClasses + valueTest, pom) { project ->
                rewriteAlpha(project)
                data("b")
            }

            assertOutcome(Outcome.HELD_BY_FORCE, result)
        } finally {
            home.deleteRecursively()
        }
    }

    // Track: code reading. Boundary: a `Class-Path` token of a classpath jar that is a link is
    // resolved from the link's directory and from its target's. Here a repository jar is a link
    // into another directory; Surefire hands it to the test JVM through its manifest-only jar, so
    // the JVM opens the named jar beside the link, never the one beside the target.
    @Test
    fun `a jar a symlinked repository jar's manifest names beside the link, replaced in place, runs every test`(
        @TempDir dir: File,
        @TempDir elsewhere: File,
    ) {
        val home = File(FunctionalMaven.localRepo, "dev/sample/breaklink")
        val version = File(home, "lib/1.0")
        fun data(value: String) = jar(File(version, "lib-data.jar"), null, mapOf("value.txt" to value))
        try {
            val target = File(elsewhere, "lib-1.0.jar")
            jar(target, "lib-data.jar", mapOf("dev/sample/breaklink/README" to "data beside\n"))
            jar(File(elsewhere, "lib-data.jar"), null, mapOf("value.txt" to "beside the target"))
            version.mkdirs()
            assumeTrue(
                runCatching { java.nio.file.Files.createSymbolicLink(File(version, "lib-1.0.jar").toPath(), target.toPath()) }.isSuccess,
                "this file system or user cannot create a symbolic link",
            )
            File(version, "lib-1.0.pom").writeText(
                "<project><modelVersion>4.0.0</modelVersion><groupId>dev.sample.breaklink</groupId><artifactId>lib</artifactId><version>1.0</version></project>\n",
            )
            data("a")
            val pom = withDependency(
                minimalPom,
                "<dependency><groupId>dev.sample.breaklink</groupId><artifactId>lib</artifactId><version>1.0</version><scope>test</scope></dependency>",
            )
            val valueTest = source(
                "src/test/java/dev/sample/ValueTest.java",
                """
                package dev.sample;
                import java.io.InputStream;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class ValueTest {
                    @Test void reads() throws Exception {
                        try (InputStream in = ValueTest.class.getClassLoader().getResourceAsStream("value.txt")) {
                            assertEquals("a", new String(in.readAllBytes()));
                        }
                    }
                }
                """,
            )

            val result = attempt(dir, "dev.sample.ValueTest", Aim.Forced("dependencies-changed"), twoClasses + valueTest, pom) { project ->
                rewriteAlpha(project)
                data("b")
            }

            assertOutcome(Outcome.HELD_BY_FORCE, result)
        } finally {
            home.deleteRecursively()
        }
    }

    private fun jar(file: File, classPath: String?, entries: Map<String, String>) {
        file.parentFile.mkdirs()
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            classPath?.let { mainAttributes[Attributes.Name.CLASS_PATH] = it }
        }
        JarOutputStream(file.outputStream(), manifest).use { out ->
            entries.forEach { (name, text) ->
                out.putNextEntry(JarEntry(name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
    }

    // Track: code reading. Boundary: Develocity's Test Distribution is read from the execution's
    // `<properties>` as Maven interpolated them. Here a POM property switches it on, set in
    // pluginManagement's Surefire entry rather than the execution.
    @Test
    fun `Test Distribution a POM property switches on declines the execution`(@TempDir dir: File) {
        val pom = withProperties(
            minimalPom.replacing(
                "<plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version></plugin>",
                "<plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version>" +
                    "<configuration><properties><distribution><enabled>\${td}</enabled></distribution></properties></configuration></plugin>",
            ),
            "<td>false</td>",
        )

        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("develocity-test-distribution"), twoClasses + develocity + fallback, pom) { project ->
            File(project, "pom.xml").edit { it.replace("<td>false</td>", "<td>true</td>") }
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: `pts.enabled` is read from the invocation's user properties,
    // then Maven's own system properties. Here `.mvn/jvm.config` sets it as a system property of
    // Maven's JVM, so no command line names it.
    @Test
    fun `Predictive Test Selection switched on in jvm config declines the execution`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("develocity-test-selection"), twoClasses + develocity + fallback) { project ->
            File(project, ".mvn/jvm.config").writeText("-Dpts.enabled=true\n")
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a Develocity setting that is an expression nobody set cannot
    // be read as true or false. Here it is Test Distribution's, not Predictive Test Selection's.
    @Test
    fun `a Test Distribution setting nobody set declines the execution`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("develocity-undetermined"), twoClasses + develocity + fallback) { project ->
            File(project, "pom.xml").edit {
                it.replace(
                    "<plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version></plugin>",
                    "<plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version>" +
                        "<configuration><properties><distribution><enabled>\${td.nobody.sets}</enabled></distribution></properties></configuration></plugin>",
                )
            }
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: Develocity's workspace id is passed over as build state, by
    // its path, on the assumption that no test reads it. Here a test reads it, and it is the only
    // thing that changed.
    @Test
    fun `a test that reads Develocity's workspace id finds an empty change set`(@TempDir dir: File) {
        val workspace = source(
            "src/test/java/dev/sample/WorkspaceTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class WorkspaceTest {
                @Test void readsTheId() throws Exception {
                    Path id = Paths.get(".mvn/.develocity/develocity-workspace-id");
                    if (!Files.exists(id)) { Files.createDirectories(id.getParent()); Files.writeString(id, "one"); }
                    assertEquals("one", Files.readString(id));
                }
            }
            """,
        )

        val result = attempt(dir, "dev.sample.WorkspaceTest", Aim.Forced("empty-change-set"), twoClasses + workspace) { project ->
            File(project, ".mvn/.develocity/develocity-workspace-id").writeText("two")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the system properties the fingerprint compares include the
    // file `systemPropertiesFile` names, the POM's `surefire.systemPropertiesFile` property
    // standing in for the element. Here that file is ignored by git, so only its value changes.
    @Test
    fun `another value in a systemPropertiesFile the POM names by property runs every test`(@TempDir dir: File) {
        val modeTest = source(
            "src/test/java/dev/sample/ModeTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class ModeTest { @Test void readsMode() { assertEquals("a", System.getProperty("mode")); } }
            """,
        )
        val pom = withProperties(minimalPom, "<surefire.systemPropertiesFile>local.properties</surefire.systemPropertiesFile>")

        val result = attempt(
            dir, "dev.sample.ModeTest", Aim.Forced("environment-changed"),
            twoClasses + modeTest + (".gitignore" to "target/\nlocal.properties\n") + ("local.properties" to "mode=a\n"), pom,
        ) { project ->
            File(project, "local.properties").writeText("mode=b\n")
            rewriteAlpha(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: `fullRunBranches` is read from the plugin's configuration as
    // Maven merged it, and an entry is a glob. Here the entry sits in pluginManagement, and the
    // branch is created after the capture.
    @Test
    fun `a branch a pluginManagement fullRunBranches glob lists runs everything`(@TempDir dir: File) {
        val pom = minimalPom.replacing(
            "<plugin><artifactId>maven-install-plugin</artifactId><version>3.1.3</version></plugin>",
            "<plugin><artifactId>maven-install-plugin</artifactId><version>3.1.3</version></plugin>\n" +
                "        <plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId>" +
                "<configuration><fullRunBranches><branch>release/*</branch></fullRunBranches></configuration></plugin>",
        )

        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("full-run-branch"), twoClasses, pom) { project ->
            git(project, "checkout", "-q", "-b", "release/2.0")
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the full-run flag is read from the invocation's user
    // properties. Here `.mvn/maven.config` passes it, so the command line does not.
    @Test
    fun `a full run asked for in maven config runs everything`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("full-run-requested"), twoClasses) { project ->
            File(project, ".mvn").mkdirs()
            File(project, ".mvn/maven.config").writeText("-Dyoriwake.fullRun\n")
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: `fullRunEveryBuilds` counts the builds since the last full run,
    // a narrowed selecting run among them. Here one selecting run narrows before the build that
    // falls due.
    @Test
    fun `the build after a narrowed one falls due under fullRunEveryBuilds`(@TempDir dir: File) {
        val pom = withYoriwake(minimalPom, "<fullRunEveryBuilds>2</fullRunEveryBuilds>")

        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("full-run-scheduled"), twoClasses, pom, primer = Primer(selecting)) {
            breakBeta(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: Surefire's in-JVM parallelism is looked for among the user
    // properties it promotes to the fork. Here `.mvn/maven.config` switches Jupiter's on.
    @Test
    fun `parallel execution switched on in maven config is declined`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("in-jvm-parallelism"), twoClasses) { project ->
            File(project, ".mvn").mkdirs()
            File(project, ".mvn/maven.config").writeText("-Djunit.jupiter.execution.parallel.enabled=true\n")
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: `jacoco.skip` is read as Maven resolves a parameter's default,
    // the project's properties last. Here a profile that a file's presence activates sets it, and
    // the file is ignored by git.
    @Test
    fun `jacoco skip set by a profile a file activates is declined`(@TempDir dir: File) {
        val pom = beforeEnd(
            minimalPom,
            "<profiles><profile><id>no-coverage</id><activation><file><exists>\${project.basedir}/no-coverage</exists></file></activation>" +
                "<properties><jacoco.skip>true</jacoco.skip></properties></profile></profiles>",
        )

        val result = attempt(
            dir, "dev.sample.BetaTest", Aim.Forced("jacoco-disabled"), twoClasses + (".gitignore" to "target/\nno-coverage\n"), pom,
        ) { project ->
            File(project, "no-coverage").writeText("")
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a selecting run runs everything above `largeChangeThreshold`
    // changed paths, new untracked files counted. Here the change is one path above it, two of its
    // three paths new files.
    @Test
    fun `one changed path above largeChangeThreshold runs everything`(@TempDir dir: File) {
        val pom = withYoriwake(minimalPom, "<largeChangeThreshold>2</largeChangeThreshold>")

        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("large-change"), twoClasses, pom) { project ->
            breakBeta(project)
            File(project, "src/main/java/dev/sample/Gamma.java").writeText("package dev.sample;\npublic class Gamma {}")
            File(project, "src/main/java/dev/sample/Delta.java").writeText("package dev.sample;\npublic class Delta {}")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a trusted-map list names a map by its directory name, compared
    // exactly. Here it names the map in other letter case, which the file system would open as the
    // same directory.
    @Test
    fun `a trusted-map list naming the map in other case runs everything`(@TempDir dir: File) {
        val list = File(dir, "trusted.tsv")

        val result = attempt(
            dir, "dev.sample.BetaTest", Aim.Forced("map-unverified"), twoClasses,
            select = selecting + "-Dyoriwake.trustedMaps=${list.path}",
        ) { project ->
            val map = File(project, ".yoriwake/yoriwake").listFiles()!!.single(File::isDirectory)
            val digest = File(map, "map-digest").readText().trim().substringAfter(' ')
            list.writeText("${map.name.uppercase()}\t$digest\n")
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the Apache build cache's switch is read from the invocation's
    // properties. Here `.mvn/maven.config` turned it off for the capture, and the change deletes
    // that file, so the cache is on.
    @Test
    fun `the Apache build cache turned on by deleting maven config declines`(@TempDir dir: File) {
        val cache = ".mvn/extensions.xml" to "<extensions><extension><groupId>org.apache.maven.extensions</groupId>" +
            "<artifactId>maven-build-cache-extension</artifactId><version>1.3.0</version></extension></extensions>\n"
        val off = ".mvn/maven.config" to "-Dmaven.build.cache.enabled=false\n"

        val result = attempt(
            dir, "dev.sample.BetaTest", Aim.Forced("maven-build-cache"), twoClasses + cache + off,
            select = selecting + "-Dmaven.build.cache.skipSave=true",
        ) { project ->
            File(project, ".mvn/maven.config").delete()
            breakBeta(project)
            // The cache outlasts this project: a source no earlier build saw keeps an entry an
            // earlier run of this attempt saved from answering for the full run.
            File(project, "src/main/java/dev/sample/Beta.java").appendText("\n// ${System.nanoTime()}\n")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the floor is a version range from 3.9.0; 3.8.8 is the newest
    // release below it.
    @Test
    fun `the newest Maven below the floor declines the build`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("maven-version"), twoClasses, maven = FunctionalMaven.BELOW_FLOOR) {
            breakBeta(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: before anything runs, a JaCoCo agent execution counts unless
    // it is bound to phase `none`. Here it is bound to `verify`, after the tests, so it passes that
    // check and only the argLine the fork gets can tell that no agent reaches it.
    @Test
    fun `a JaCoCo agent bound after the tests is declined`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("no-jacoco-plugin"), twoClasses) { project ->
            File(project, "pom.xml").edit {
                it.replacing("<goals><goal>prepare-agent</goal></goals>", "<phase>verify</phase><goals><goal>prepare-agent</goal></goals>")
            }
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the Java of the test JVM is read from its JDK's `release` file, which some JDKs 8
    // do not have. Here the JDK named says so only by the `rt.jar` it holds; its `java` is this build's.
    @Test
    fun `tests moved to an old Java that has no release file run without the agent`(@TempDir dir: File) {
        val jdk = File(dir, "jdk8").apply { File(this, "bin").mkdirs(); File(this, "jre/lib").mkdirs() }
        File(jdk, "jre/lib/rt.jar").writeText("")
        File(jdk, "bin/java").apply {
            writeText("#!/bin/sh\nexec '${System.getProperty("java.home")}/bin/java' \"$@\"\n")
            setExecutable(true)
        }
        val project = File(dir, "project").apply { mkdirs() }

        val result = attempt(project, "dev.sample.BetaTest", Aim.Forced("test-jvm-unsupported"), twoClasses) {
            File(it, "pom.xml").edit { pom -> pom.replacing("<runOrder>", "<jvm>$jdk/bin/java</jvm><runOrder>") }
            breakBeta(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** A module of [groupId]'s reactor with [dependencies] and the rest of its POM in [rest]. */
    private fun module(groupId: String, name: String, dependencies: String, rest: String = "") = """
        <?xml version="1.0" encoding="UTF-8"?>
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <parent><groupId>$groupId</groupId><artifactId>sample</artifactId><version>1.0</version></parent>
          <artifactId>$name</artifactId>
          <dependencies>$dependencies</dependencies>
          $rest
        </project>
    """.trimIndent() + "\n"

    /** [root] as the parent POM of [modules]. */
    private fun reactor(root: String, vararg modules: String) = root.replacing(
        "<version>1.0</version>\n",
        "<version>1.0</version>\n  <packaging>pom</packaging>\n  <modules>${modules.joinToString("") { "<module>$it</module>" }}</modules>\n",
    )

    // Track: code reading. Boundary: a module of the reactor this invocation did not build is
    // found among the execution's resolved artifacts. Here it is reached only transitively,
    // through a module the invocation does build.
    @Test
    fun `a reactor module reached transitively from a repository is declined`(@TempDir dir: File) {
        val group = "dev.sample.fromrepo"
        val dependency = { name: String -> "<dependency><groupId>$group</groupId><artifactId>$name</artifactId><version>1.0</version></dependency>" }
        val alphaUser = source(
            "b/src/test/java/dev/sample/AlphaUserTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class AlphaUserTest { @Test void doubles() { assertEquals(2, new Alpha().twice(1)); } }
            """,
        )
        val sources = listOf(
            "a/pom.xml" to module(group, "a", ""),
            "c/pom.xml" to module(group, "c", dependency("a")),
            "b/pom.xml" to module(group, "b", dependency("c")),
            "a/${oneClass.first}" to oneClass.second,
            "b/${secondClass.first}" to secondClass.second, "b/${secondTest.first}" to secondTest.second, alphaUser,
        )
        val root = reactor(minimalPom.replacing("<groupId>dev.sample</groupId>", "<groupId>$group</groupId>"), "a", "c", "b")
        try {
            val result = attempt(
                dir, "dev.sample.AlphaUserTest", Aim.Forced("reactor-module-from-repository"), sources, root,
                select = selecting + listOf("-pl", "b,c"),
                primer = Primer(listOf("install", "-DskipTests")),
            ) {
                File(it, "a/src/main/java/dev/sample/Alpha.java").writeText(
                    "package dev.sample;\npublic class Alpha { public int twice(int n) { return n * 2 + 1; } }",
                )
            }

            assertOutcome(Outcome.HELD_BY_FORCE, result)
        } finally {
            File(FunctionalMaven.localRepo, group.replace('.', '/')).deleteRecursively()
        }
    }

    // Track: code reading. Boundary: the map's capture commit must share history with the base.
    // Here the history is started again on an orphan branch holding the same files, so the capture
    // commit is still in the repository but related to nothing on it.
    @Test
    fun `a map captured before the history was started again refuses`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("stamp-unrelatable"), twoClasses) { project ->
            git(project, "checkout", "-q", "--orphan", "fresh")
            git(project, "add", "-A", "--", ".", ":(exclude).yoriwake")
            git(project, "commit", "-q", "-m", "fresh history")
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: `forkCount` is a number or a multiple of the processors with a
    // `C`; only a multiple of zero runs in Maven's own JVM. Here it is `0C`.
    @Test
    fun `forkCount 0C runs in Maven's own JVM and is declined`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("surefire-in-process"), twoClasses) { project ->
            File(project, "pom.xml").writeText(minimalPom.replace(surefireConfiguration, "<forkCount>0C</forkCount>"))
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a legacy provider is found among the Surefire plugin's
    // dependencies as Maven merged them. Here the JUnit 4.7 provider is declared in
    // pluginManagement only, over a JUnit 4 suite with the Vintage engine on its classpath: the
    // named provider runs it, so the Platform's discovery is never reached.
    @Test
    fun `a legacy provider declared in pluginManagement is declined`(@TempDir dir: File) {
        val pom = minimalPom
            .replacing(
                "<plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version></plugin>",
                "<plugin><artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version><dependencies><dependency>" +
                    "<groupId>org.apache.maven.surefire</groupId><artifactId>surefire-junit47</artifactId><version>3.5.6</version>" +
                    "</dependency></dependencies></plugin>",
            )
            .replacing(
                "<groupId>org.junit.jupiter</groupId>\n      <artifactId>junit-jupiter</artifactId>",
                "<groupId>org.junit.vintage</groupId>\n      <artifactId>junit-vintage-engine</artifactId>",
            )
        fun junit4(name: String, body: String) = source(
            "src/test/java/dev/sample/$name.java",
            "package dev.sample;\nimport org.junit.Test;\nimport static org.junit.Assert.assertEquals;\npublic class $name { @Test public void passes() { $body } }",
        )
        val sources = listOf(oneClass, secondClass, junit4("AlphaTest", "assertEquals(2, new Alpha().twice(1));"), junit4("BetaTest", "assertEquals(3, new Beta().thrice(1));"))

        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("surefire-legacy-provider"), sources, pom) { breakBeta(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: Surefire's version is compared as Maven orders versions, so a
    // milestone of 3.0.0 is older than 3.0.0. Here it is 3.0.0-M9, the last before the release.
    @Test
    fun `Surefire's last milestone before 3_0_0 is declined`(@TempDir dir: File) {
        val pom = minimalPom.replacing(
            "<artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version>",
            "<artifactId>maven-surefire-plugin</artifactId><version>3.0.0-M9</version>",
        )

        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("surefire-version"), twoClasses, pom) { breakBeta(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a `<test>` the POM itself spells out is the execution's own scope,
    // one a profile gives names tests for that build. Here the profile is on by default, so nothing on
    // the command line says so.
    @Test
    fun `tests a profile names all run in a selecting run`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("tests-named"), twoClasses) { project ->
            File(project, "pom.xml").writeText(
                minimalPom.replace(
                    "</project>",
                    "<profiles><profile><id>named</id><activation><activeByDefault>true</activeByDefault></activation><build><plugins><plugin>" +
                        "<artifactId>maven-surefire-plugin</artifactId><configuration><test>*Test</test></configuration>" +
                        "</plugin></plugins></build></profile></profiles></project>",
                ),
            )
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: only Develocity's workspace id itself is passed over as build
    // state, matched by its whole path. Here an untracked file beside it carries the id's name with
    // a suffix.
    @Test
    fun `a file beside Develocity's workspace id named like it is an unmappable path`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("unmappable-paths"), twoClasses) { project ->
            File(project, ".mvn/.develocity").mkdirs()
            File(project, ".mvn/.develocity/develocity-workspace-id.old").writeText("an older id")
            breakBeta(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: fixtures. Row: MV7. With Develocity loaded, a selecting run narrows and a complement
    // runs only what it left out, each storing into Develocity's local build cache. A file BetaTest
    // reads by path, which no build input names and git ignores, then changes (`.mvn/.develocity/`
    // is ignored too, or committing the change would track Develocity's workspace id), and a full
    // run asked for on the same classes and configuration must run every test itself rather than
    // take the complement's result.
    @Test
    fun `a full run after a narrowed complement with Develocity's cache runs every test itself`(@TempDir dir: File) {
        val clean = listOf("clean", "verify")
        val betaTest = source(
            "src/test/java/dev/sample/BetaTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class BetaTest {
                @Test void passes() throws Exception { assertEquals(3, new Beta().thrice(1)); assertEquals("a", Files.readString(Paths.get("data.txt"))); }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.BetaTest", Aim.Forced("full-run-requested"),
            listOf(oneClass, oneTest, secondClass, betaTest, ".gitignore" to "target/\ndata.txt\n.mvn/.develocity/\n", "data.txt" to "a") + develocity,
            select = clean + listOf("-Dyoriwake.select", "-Dyoriwake.base=HEAD", "-Dyoriwake.fullRun"),
            primer = Primer(clean + selecting.drop(1)) { project, output ->
                check("selecting against " in output) { output }
                val complement = FunctionalMaven.run(defaultMaven, project, *clean.toTypedArray(), "-Dyoriwake.complement", "-Dmaven.test.failure.ignore=true").output
                check("leaving out the 1 tests" in complement) { complement }
                File(project, "data.txt").writeText("b")
            },
            commit = true,
        ) { project ->
            File(project, "src/main/java/dev/sample/Beta.java").writeText(
                "package dev.sample;\npublic class Beta { public int thrice(int n) { return n + n + n; } }",
            )
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: fixtures. Row: MV30. A module whose only sources are its tests, in a reactor that
    // declares no main source at all, and a JaCoCo configuration with no includes: no scope can be
    // derived, and the execution is declined.
    @Test
    fun `a reactor whose sources declare no package is declined`(@TempDir dir: File) {
        val helper = "src/test/java/dev/sample/Helper.java"
        val sources = listOf(
            helper to "package dev.sample;\nclass Helper { int twice(int n) { return n * 2; } }",
            source(
                "src/test/java/dev/sample/AlphaTest.java",
                "package dev.sample;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\nclass AlphaTest { @Test void passes() { assertEquals(1, 1); } }",
            ),
            source(
                "src/test/java/dev/sample/HelperTest.java",
                "package dev.sample;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\nclass HelperTest { @Test void passes() { assertEquals(2, new Helper().twice(1)); } }",
            ),
        )

        val result = attempt(dir, "dev.sample.HelperTest", Aim.Forced("no-packages-derived"), sources) { project ->
            File(project, helper).writeText("package dev.sample;\nclass Helper { int twice(int n) { return n * 2 + 1; } }")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: fixtures. Row: MV31. A file whose name holds U+FFFD, ignored by git, created after the
    // capture: the working tree cannot be listed against the capture's, so no change set can be
    // computed, and the selecting run refuses and runs everything.
    @Test
    fun `a file whose name cannot be listed, created after the capture, leaves no change set`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.BetaTest", Aim.Forced("no-change-set"), twoClasses + ("fixtures/.gitignore" to "*.tmp\n"),
        ) { project ->
            breakBeta(project)
            File(project, "fixtures/\uFFFD.tmp").writeText("x")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: an edit to another module is dropped for an execution that
    // neither has it on its classpath nor names it by coordinates or by a path in its fork's
    // arguments, added classpath, system property variables or environment. Here a test loads a
    // sibling's classes from a path Surefire hands it through the deprecated `<systemProperties>`.
    @Test
    fun `a sibling's classes loaded from a path in Surefire's systemProperties keep its edits`(@TempDir dir: File) {
        val loader = source(
            "b/src/test/java/dev/sample/LoaderTest.java",
            """
            package dev.sample;
            import java.io.File;
            import java.net.URL;
            import java.net.URLClassLoader;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class LoaderTest {
                @Test void doubles() throws Exception {
                    File classes = new File(System.getProperty("alpha.classes"));
                    try (URLClassLoader loader = new URLClassLoader(new URL[] { classes.toURI().toURL() }, LoaderTest.class.getClassLoader())) {
                        Class<?> alpha = loader.loadClass("dev.sample.Alpha");
                        assertEquals(2, alpha.getMethod("twice", int.class).invoke(alpha.getConstructor().newInstance(), 1));
                    }
                }
            }
            """,
        )
        val b = module(
            "dev.sample", "b", "",
            "<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration>" +
                "<systemProperties><alpha.classes>\${project.basedir}/../a/target/classes</alpha.classes></systemProperties>" +
                "</configuration></plugin></plugins></build>",
        )
        val sources = listOf(
            "a/pom.xml" to module("dev.sample", "a", ""),
            "b/pom.xml" to b,
            "a/${oneClass.first}" to oneClass.second, "a/${oneTest.first}" to oneTest.second,
            "b/${secondClass.first}" to secondClass.second, "b/${secondTest.first}" to secondTest.second, loader,
        )

        val result = attempt(dir, "dev.sample.LoaderTest", Aim.Row("reaches-change"), sources, reactor(minimalPom, "a", "b")) {
            File(it, "a/src/main/java/dev/sample/Alpha.java").writeText(
                "package dev.sample;\npublic class Alpha { public int twice(int n) { return n * 2 + 1; } }",
            )
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: JaCoCo's scope is derived from the package declarations of the
    // reactor's main sources; a file that holds no code (an empty or wholly commented-out one)
    // declares nothing and does not widen the scope. A reactor whose only main source is a retired,
    // commented-out class derives no package, and the execution is declined.
    @Test
    fun `a reactor whose only main source is commented out derives no package and is declined`(@TempDir dir: File) {
        val helper = "src/test/java/dev/sample/Helper.java"
        val sources = listOf(
            "src/main/java/dev/sample/Retired.java" to "// package dev.sample;\n// public class Retired { }\n",
            helper to "package dev.sample;\nclass Helper { int twice(int n) { return n * 2; } }",
            source(
                "src/test/java/dev/sample/AlphaTest.java",
                "package dev.sample;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\nclass AlphaTest { @Test void passes() { assertEquals(1, 1); } }",
            ),
            source(
                "src/test/java/dev/sample/HelperTest.java",
                "package dev.sample;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\nclass HelperTest { @Test void passes() { assertEquals(2, new Helper().twice(1)); } }",
            ),
        )

        val result = attempt(dir, "dev.sample.HelperTest", Aim.Forced("no-packages-derived"), sources) { project ->
            File(project, helper).writeText("package dev.sample;\nclass Helper { int twice(int n) { return n * 2 + 1; } }")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the working tree's listing reads the tracked files that differ
    // from HEAD as well as the untracked ones, and a name that decoded to U+FFFD stops it, since it
    // would read as a file that is always absent. Here the name is committed with the base, clean
    // at the capture, and edited afterwards, so it reaches the listing as a changed tracked path.
    @Test
    fun `a tracked file whose name cannot be listed, edited after the capture, leaves no change set`(@TempDir dir: File) {
        val odd = "fixtures/\uFFFD.txt"
        val result = attempt(dir, "dev.sample.BetaTest", Aim.Forced("no-change-set"), twoClasses + (odd to "x\n")) { project ->
            breakBeta(project)
            File(project, odd).writeText("y\n")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: startup work is credited to the JVM that ran it, at its start,
    // through the shared selector. With a fork per class, a post-discovery filter runs a changed
    // class only where the plan holds the class that reads its result: that JVM's test runs, and the
    // JVM that never loaded it is left out.
    @Test
    fun `a startup change with a fork per class runs only the tests of the JVM that ran it`(@TempDir dir: File) {
        val codec = source(
            "src/main/java/dev/sample/Codec.java",
            "package dev.sample;\npublic class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }",
        )
        val other = source(
            "src/main/java/dev/sample/Other.java",
            "package dev.sample;\npublic class Other { public int one() { return 1; } }",
        )
        val filter = source(
            "src/test/java/dev/sample/CodecFilter.java",
            """
            package dev.sample;
            import org.junit.platform.engine.FilterResult;
            import org.junit.platform.engine.TestDescriptor;
            import org.junit.platform.launcher.PostDiscoveryFilter;
            public class CodecFilter implements PostDiscoveryFilter {
                @Override public FilterResult apply(TestDescriptor descriptor) {
                    if (descriptor.getUniqueId().toString().contains("A1StartupTest")) {
                        try {
                            // By name, so a JVM whose plan lacks the class never loads Codec.
                            Class<?> codec = Class.forName("dev.sample.Codec");
                            Object encoded = codec.getMethod("encode", String.class)
                                .invoke(codec.getDeclaredConstructor().newInstance(), "abc");
                            System.setProperty("codec.abc", (String) encoded);
                        } catch (ReflectiveOperationException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                    return FilterResult.included("kept");
                }
            }
            """,
        )
        val registration = "src/test/resources/META-INF/services/org.junit.platform.launcher.PostDiscoveryFilter" to
            "dev.sample.CodecFilter\n"
        val target = source(
            "src/test/java/dev/sample/A1StartupTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1StartupTest { @Test void readsFilter() { assertEquals("cba", System.getProperty("codec.abc")); } }
            """,
        )
        val otherTest = source(
            "src/test/java/dev/sample/A0OtherTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A0OtherTest { @Test void usesOther() { assertEquals(1, new Other().one()); } }
            """,
        )
        val pom = withDependency(
            minimalPom,
            "<dependency><groupId>org.junit.platform</groupId><artifactId>junit-platform-launcher</artifactId><scope>test</scope></dependency>",
        )

        val result = attempt(
            dir, "dev.sample.A1StartupTest", Aim.Row("shares-jvm-changed-class"),
            listOf(codec, other, otherTest, filter, registration, target), pom = pom,
        ) { project ->
            File(project, codec.first).edit { it.replace("reverse()", "reverse().append(\"!\")") }
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: an edit to a sibling's class sources is dropped for an
    // execution that neither has the sibling on its classpath nor names it by coordinates, by a
    // source or resource root, or by a path in what the fork is handed: its argLine, added
    // classpath, classes directories, working directory, system properties, provider properties,
    // environment and the invocation's user properties. Here a test loads the sibling's classes
    // from a path one of Surefire's `configurationParameters` gives the fork's JUnit launcher.
    @Test
    fun `a sibling's classes loaded from a path in Surefire's configurationParameters keep its edits`(@TempDir dir: File) {
        val loader = source(
            "b/src/test/java/dev/sample/LoaderTest.java",
            """
            package dev.sample;
            import java.io.File;
            import java.net.URL;
            import java.net.URLClassLoader;
            import org.junit.jupiter.api.Test;
            import org.junit.jupiter.api.extension.BeforeAllCallback;
            import org.junit.jupiter.api.extension.RegisterExtension;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class LoaderTest {
                static String classes;
                @RegisterExtension static BeforeAllCallback parameter = context -> classes = context.getConfigurationParameter("alpha.classes").orElseThrow();
                @Test void doubles() throws Exception {
                    try (URLClassLoader loader = new URLClassLoader(new URL[] { new File(classes).toURI().toURL() }, LoaderTest.class.getClassLoader())) {
                        Class<?> alpha = loader.loadClass("dev.sample.Alpha");
                        assertEquals(2, alpha.getMethod("twice", int.class).invoke(alpha.getConstructor().newInstance(), 1));
                    }
                }
            }
            """,
        )
        val b = module(
            "dev.sample", "b", "",
            "<build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId><configuration><properties><configurationParameters>" +
                "alpha.classes=\${project.basedir}/../a/target/classes</configurationParameters></properties></configuration></plugin></plugins></build>",
        )
        val sources = listOf(
            "a/pom.xml" to module("dev.sample", "a", ""),
            "b/pom.xml" to b,
            "a/${oneClass.first}" to oneClass.second, "a/${oneTest.first}" to oneTest.second,
            "b/${secondClass.first}" to secondClass.second, "b/${secondTest.first}" to secondTest.second, loader,
        )

        val result = attempt(dir, "dev.sample.LoaderTest", Aim.Row("reaches-change"), sources, reactor(minimalPom, "a", "b")) {
            File(it, "a/src/main/java/dev/sample/Alpha.java").writeText(
                "package dev.sample;\npublic class Alpha { public int twice(int n) { return n * 2 + 1; } }",
            )
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: coverage records the code a test executes; a class it only
    // loads and inspects leaves no row, but its load dates the class in that JVM. Here a test counts
    // a class's declared methods by reflection, looked up by a name built at run time, and never
    // runs a line of it.
    @Test
    fun `a class a test inspects by reflection without running a line of it is held by its load`(@TempDir dir: File) {
        val shape = source("src/main/java/dev/sample/Shape.java", "package dev.sample;\npublic class Shape { public int one() { return 1; } }")
        val shapeTest = source(
            "src/test/java/dev/sample/ShapeTest.java",
            """
            package dev.sample;
            import java.util.Arrays;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class ShapeTest {
                @Test void hasOneMethod() throws Exception {
                    // By its package and simple name at run time, so no constant of this class names it.
                    String simple = "Shape";
                    Class<?> shape = Class.forName(getClass().getPackageName() + "." + simple);
                    assertEquals(1, Arrays.stream(shape.getDeclaredMethods()).filter(m -> !m.isSynthetic()).count());
                }
            }
            """,
        )

        val result = attempt(dir, "dev.sample.ShapeTest", Aim.Row("shares-jvm-changed-class"), twoClasses + shape + shapeTest) { project ->
            File(project, shape.first).edit { it.replace("return 1; }", "return 1; } public int two() { return 2; }") }
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a changed class no test executed is skipped only when its
    // absence is proved: no capturing JVM touched it and the loaded-class union does not hold it. A
    // child process is a touch of every class from that point. Here a test runs the changed class
    // only in a JVM of its own, by a name built at run time, so no test JVM loads it.
    @Test
    fun `a class only a child JVM a test starts runs forces a full run`(@TempDir dir: File) {
        val tool = source(
            "src/main/java/dev/sample/Tool.java",
            "package dev.sample;\npublic class Tool { public static void main(String[] a) { System.out.print(\"tool\"); } }",
        )
        val childTest = source(
            "src/test/java/dev/sample/ChildTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class ChildTest {
                @Test void runsTheTool() throws Exception {
                    String java = ProcessHandle.current().info().command().orElseThrow();
                    String main = new StringBuilder("looT.elpmas.ved").reverse().toString();
                    Process child = new ProcessBuilder(java, "-cp", "target/classes", main).start();
                    String out = new String(child.getInputStream().readAllBytes());
                    assertEquals(0, child.waitFor());
                    assertEquals("tool", out);
                }
            }
            """,
        )

        val result = attempt(dir, "dev.sample.ChildTest", Aim.Forced("no-coverage-for-changed"), twoClasses + tool + childTest) { project ->
            File(project, tool.first).edit { it.replace("\"tool\"", "\"tool!\"") }
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a default entry leaves a changed path out unless a test JVM read
    // it at capture, when the tests from that read on run. A test reads the change log at the
    // root, by a path built at run time so no class names it, through a file channel.
    @Test
    fun `a change log a test read at capture through a file channel runs that test`(@TempDir dir: File) {
        val changes = "CHANGES.md" to "# Changes\n- one\n"
        val readerTest = source(
            "src/test/java/dev/sample/ChangesTest.java",
            """
            package dev.sample;
            import java.nio.ByteBuffer;
            import java.nio.channels.FileChannel;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Paths;
            import java.nio.file.StandardOpenOption;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class ChangesTest {
                @Test void oneEntry() throws Exception {
                    String name = new StringBuilder("dm.SEGNAHC").reverse().toString();
                    try (FileChannel channel = FileChannel.open(Paths.get(name), StandardOpenOption.READ)) {
                        ByteBuffer buffer = ByteBuffer.allocate((int) channel.size());
                        channel.read(buffer);
                        assertFalse(new String(buffer.array(), StandardCharsets.UTF_8).contains("two"));
                    }
                }
            }
            """,
        )

        val result = attempt(dir, "dev.sample.ChangesTest", Aim.Row("shares-jvm-ignored-path"), twoClasses + changes + readerTest) { project ->
            File(project, "CHANGES.md").writeText("# Changes\n- one\n- two\n")
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a POM stays in the change set whatever pathIgnore entry matches
    // it, as a build file, and is then judged by its effect. The build's own entry matches every XML
    // file at the root, and the POM's edit moves Surefire's working directory through a property:
    // both directories' files are tracked and unchanged, so only the POM moves.
    @Test
    fun `a POM a declared entry matches stays a change as a build file`(@TempDir dir: File) {
        val valueTest = source(
            "src/test/java/dev/sample/ValueTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class ValueTest { @Test void value() throws Exception { assertEquals("1", Files.readString(Paths.get("value.txt")).trim()); } }
            """,
        )
        val pom = withYoriwake(
            withSurefire(withProperties(minimalPom, "<fixture.dir>fixtures/a</fixture.dir>"), "<workingDirectory>\${fixture.dir}</workingDirectory>"),
            "<pathIgnore><path>*.xml</path></pathIgnore>",
        )
        val fixtures = listOf("fixtures/a/value.txt" to "1", "fixtures/b/value.txt" to "2")

        val result = attempt(dir, "dev.sample.ValueTest", Aim.Forced("build-edit-inputs-changed"), twoClasses + valueTest + fixtures, pom = pom) { project ->
            File(project, "pom.xml").edit { it.replace("<fixture.dir>fixtures/a</fixture.dir>", "<fixture.dir>fixtures/b</fixture.dir>") }
        }

        assertTrue("matches pom.xml, which stays in the change set (build-file)" in selectingOutput, selectingOutput)
        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a file under a resource directory a module declares stays in the
    // change set whatever pathIgnore entry matches it, as a source set's. The test resource directory
    // here is outside `src`, named through a property, and the build's own entry matches it whole.
    @Test
    fun `a file in a test resource directory a property names stays a change as a source set's`(@TempDir dir: File) {
        val dataTest = source(
            "src/test/java/dev/sample/DataTest.java",
            """
            package dev.sample;
            import java.io.InputStream;
            import java.nio.charset.StandardCharsets;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class DataTest {
                @Test void data() throws Exception {
                    try (InputStream in = getClass().getResourceAsStream("/data.txt")) {
                        assertEquals("1", new String(in.readAllBytes(), StandardCharsets.UTF_8).trim());
                    }
                }
            }
            """,
        )
        val pom = withYoriwake(
            withProperties(minimalPom, "<fixtures.dir>fixtures</fixtures.dir>"),
            "<pathIgnore><path>fixtures/**</path></pathIgnore>",
        ).replacing(
            "<build>\n",
            "<build>\n    <testResources><testResource><directory>\${project.basedir}/\${fixtures.dir}</directory></testResource></testResources>\n",
        )

        val result = attempt(dir, "dev.sample.DataTest", Aim.Forced("unmappable-paths"), twoClasses + dataTest + ("fixtures/data.txt" to "1"), pom = pom) { project ->
            File(project, "fixtures/data.txt").writeText("2")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
        assertTrue("matches fixtures/data.txt, which stays in the change set (source-set)" in selectingOutput, selectingOutput)
    }

    // Track: code reading. Boundary: a dependsOn entry's glob is resolved against the module that
    // declares it, a leading slash against the reactor root. A one-module build, whose root is the
    // module, declares a root-anchored glob for its default test execution, and a test reads a file
    // under it by a path built at run time.
    @Test
    fun `a file under a root-anchored dependsOn glob runs the execution in full`(@TempDir dir: File) {
        val seedTest = source(
            "src/test/java/dev/sample/SeedTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class SeedTest {
                @Test void seed() throws Exception {
                    String path = new StringBuilder("lqs.dees/serutxif").reverse().toString();
                    assertEquals("1", Files.readString(Paths.get(path)).trim());
                }
            }
            """,
        )
        val pom = withYoriwake(minimalPom, "<dependsOn><entry>default-test=/fixtures/**</entry></dependsOn>")

        val result = attempt(dir, "dev.sample.SeedTest", Aim.Forced("declared-path-changed"), twoClasses + seedTest + ("fixtures/seed.sql" to "1"), pom = pom) { project ->
            File(project, "fixtures/seed.sql").writeText("2")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the changed paths reach the test JVM as one comma-separated
    // property, each path escaped, and a scoped dependsOn entry's glob is matched against the path
    // unescaped. The changed file's name holds the separator, the escape character and what an escape
    // looks like, and the test hands it to a process by a path built at run time.
    @Test
    fun `a scoped dependsOn entry matches a changed path whose name holds an escape`(@TempDir dir: File) {
        val seedTest = source(
            "src/test/java/dev/sample/SeedTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class SeedTest {
                @Test void seed() throws Exception {
                    String path = new StringBuilder("lqs.C2%05,dees/serutxif").reverse().toString();
                    Process cat = new ProcessBuilder("cat", path).start();
                    assertEquals("1", new String(cat.getInputStream().readAllBytes()).trim());
                }
            }
            """,
        )
        val pom = withYoriwake(
            minimalPom,
            "<pathIgnore><path>fixtures/**</path></pathIgnore>" +
                "<dependsOn><entry>default-test=/fixtures/seed,50%2C.sql{dev.sample.SeedTest}</entry></dependsOn>",
        )

        val result = attempt(dir, "dev.sample.SeedTest", Aim.Row("DECLARES_CHANGED_PATH"), twoClasses + seedTest + ("fixtures/seed,50%2C.sql" to "1"), pom = pom) { project ->
            File(project, "fixtures/seed,50%2C.sql").writeText("2")
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: Android packaging is told by the module's packaging name, whatever
    // defines its lifecycle. A build extension here gives `apklib` the plain compile and test goals, so
    // every other thing the lifecycle reads of the module is a jar module's.
    @Test
    fun `an apklib module whose lifecycle is a jar's runs every test`(@TempDir dir: File) {
        val repository = File(dir, "repository/dev/sample/apklib-lifecycle/1.0").apply { mkdirs() }
        File(repository, "apklib-lifecycle-1.0.pom").writeText(
            "<project><modelVersion>4.0.0</modelVersion><groupId>dev.sample</groupId>" +
                "<artifactId>apklib-lifecycle</artifactId><version>1.0</version></project>",
        )
        JarOutputStream(File(repository, "apklib-lifecycle-1.0.jar").outputStream()).use { jar ->
            jar.putNextEntry(JarEntry("META-INF/plexus/components.xml"))
            jar.write(
                """
                <component-set><components><component>
                  <role>org.apache.maven.lifecycle.mapping.LifecycleMapping</role>
                  <role-hint>apklib</role-hint>
                  <implementation>org.apache.maven.lifecycle.mapping.DefaultLifecycleMapping</implementation>
                  <configuration><lifecycles><lifecycle><id>default</id><phases>
                    <process-resources>org.apache.maven.plugins:maven-resources-plugin:3.3.1:resources</process-resources>
                    <compile>org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile</compile>
                    <process-test-resources>org.apache.maven.plugins:maven-resources-plugin:3.3.1:testResources</process-test-resources>
                    <test-compile>org.apache.maven.plugins:maven-compiler-plugin:3.13.0:testCompile</test-compile>
                    <test>org.apache.maven.plugins:maven-surefire-plugin:3.5.6:test</test>
                  </phases></lifecycle></lifecycles></configuration>
                </component></components></component-set>
                """.trimIndent().toByteArray(),
            )
        }
        val pom = minimalPom.replacing("<version>1.0</version>", "<version>1.0</version>\n  <packaging>apklib</packaging>")
            .replacing(
                "<build>\n",
                "<pluginRepositories><pluginRepository><id>apklib-lifecycle</id>" +
                    "<url>${File(dir, "repository").toURI()}</url></pluginRepository></pluginRepositories>\n  <build>\n" +
                    "    <extensions><extension><groupId>dev.sample</groupId><artifactId>apklib-lifecycle</artifactId>" +
                    "<version>1.0</version></extension></extensions>\n",
            )

        val result = try {
            attempt(dir, "dev.sample.BetaTest", Aim.Forced("maven-android-packaging"), twoClasses, pom) { breakBeta(it) }
        } finally {
            File(FunctionalMaven.localRepo, "dev/sample/apklib-lifecycle").deleteRecursively()
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** [minimalPom] on plain JUnit 4, narrowed, every class in one JVM, by name. */
    private val junit4Pom = withYoriwake(minimalPom, "<narrowPlainRunners>true</narrowPlainRunners>")
        .replacing("<groupId>org.junit.jupiter</groupId>", "<groupId>junit</groupId>")
        .replacing("<artifactId>junit-jupiter</artifactId>", "<artifactId>junit</artifactId>\n      <version>4.13.2</version>")
        .replacing(surefireConfiguration, "<runOrder>alphabetical</runOrder><forkCount>1</forkCount><reuseForks>true</reuseForks>")

    /** A plain JUnit 4 class [name] whose one test runs [body]. */
    private fun junit4(name: String, body: String) = source(
        "src/test/java/dev/sample/$name.java",
        """
        package dev.sample;
        import org.junit.Test;
        import static org.junit.Assert.assertEquals;
        public class $name {
            @Test public void one() { $body }
        }
        """,
    )

    // Track: code reading. Boundary: Surefire hands its JUnit 4 provider's classes to one notifier in a
    // reused JVM, so a class that runs after the one that first loaded the changed class shares its JVM
    // with it. The target reads only a static the earlier class filled from the change.
    @Test
    fun `a plain JUnit 4 class reading state an earlier class built from the change runs on Maven`(@TempDir dir: File) {
        val sources = listOf(
            oneClass, secondClass,
            source("src/main/java/dev/sample/Registry.java", "package dev.sample;\npublic class Registry { public static int value = 3; }"),
            junit4("A0UnrelatedTest", "assertEquals(2, new Alpha().twice(1));"),
            junit4("A1FillingTest", "Registry.value = new Beta().thrice(1);"),
            junit4("A9ReadingTest", "assertEquals(3, Registry.value);"),
        )

        val result = attempt(dir, "dev.sample.A9ReadingTest", Aim.Row("shares-jvm-changed-class"), sources, pom = junit4Pom) { breakBeta(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    private val idle = source("src/main/java/dev/other/core/Idle.java", "package dev.other.core;\npublic class Idle { public int one() { return 1; } }")

    private val idleReader = source(
        "src/test/java/dev/sample/ReaderTest.java",
        """
        package dev.sample;
        import java.io.InputStream;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertFalse;
        class ReaderTest {
            @Test void declaresNoMore() throws Exception {
                try (InputStream in = getClass().getResourceAsStream("/dev/other/core/Idle.class")) {
                    assertFalse(new String(in.readAllBytes(), "ISO-8859-1").contains("added"));
                }
            }
        }
        """,
    )

    /** Leaves the map as 0.10.0 did: the includes cut to prefixes, and no record of a class none of them starts. */
    private fun asRecordedBefore011(project: File) {
        val map = File(project, ".yoriwake/yoriwake").walkTopDown().single { it.name == "effective-scope" }.parentFile
        check(!File(map, "scope").exists()) { "the map keeps the classes of some prefixes alone" }
        val dropped = map.listFiles()!!.filter { it.isFile && it.name.endsWith("touch.tsv") }.count { file ->
            val lines = file.readLines()
            val kept = lines.filterNot { "dev.other.core.Idle" in it }
            file.writeText(kept.joinToString("") { it + "\n" })
            kept.size < lines.size
        }
        check(dropped > 0) { "the map held no record of the read" }
        File(map, "scope").writeText("dev.sample\n*.core\n")
    }

    private fun changeIdle(project: File) = File(project, idle.first)
        .writeText("package dev.other.core;\npublic class Idle { public int one() { return 1; } public int added() { return 2; } }\n")

    private fun including(vararg patterns: String) = minimalPom.replace(
        "<goals><goal>prepare-agent</goal></goals>",
        "<goals><goal>prepare-agent</goal></goals><configuration><includes>" +
            patterns.joinToString("") { "<include>$it</include>" } + "</includes></configuration>",
    )

    // Track: code reading. Boundary: the refusal reads the scope file an earlier release left. A recording
    // of some tests merges with that map's rows and writes the scope file as this release does.
    @Test
    fun `an earlier release's Maven map that some tests were recorded into since still lacks what the others read`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.ReaderTest", Aim.Forced("map-records-incomplete"),
            listOf(oneClass, oneTest, secondClass, secondTest, idle, idleReader), pom = including("dev.sample.*", "*.core.*"),
        ) { project ->
            asRecordedBefore011(project)
            FunctionalMaven.run(defaultMaven, project, "verify", "-Dtest=AlphaTest", "-Dsurefire.failIfNoSpecifiedTests=false", "-Dmaven.test.failure.ignore=true").succeeded()
            project.walkTopDown().filter { it.name == "surefire-reports" }.toList().forEach { it.deleteRecursively() }
            changeIdle(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the load observer catches what it throws, and the JVM ignores what a
    // transformer throws. A class first used where the stack has just overflowed is defined with next to no
    // stack left: JaCoCo's agent overflows on it and records nothing of it, so the load alone holds the test.
    @Test
    fun `a class first loaded where the stack overflowed selects the test that used it on Maven`(@TempDir dir: File) {
        val limits = source("src/main/java/dev/sample/Limits.java", "package dev.sample;\npublic class Limits { public static int deepest() { return 7; } }")
        val result = attempt(
            dir, "dev.sample.DeepTest", Aim.Row("shares-jvm-changed-class"),
            listOf(
                oneClass, oneTest, limits,
                source(
                    "src/main/java/dev/sample/Walker.java",
                    """
                    package dev.sample;
                    public class Walker {
                        public int walk(int depth) {
                            try { return walk(depth + 1); } catch (StackOverflowError e) { return Limits.deepest(); }
                        }
                    }
                    """,
                ),
                source(
                    "src/test/java/dev/sample/DeepTest.java",
                    """
                    package dev.sample;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertEquals;
                    class DeepTest { @Test void fallsBack() { assertEquals(7, new Walker().walk(0)); } }
                    """,
                ),
                source(
                    "src/test/java/dev/sample/LimitsTest.java",
                    """
                    package dev.sample;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertTrue;
                    class LimitsTest { @Test void positive() { assertTrue(Limits.deepest() > 0); } }
                    """,
                ),
            ),
        ) { File(it, limits.first).writeText(limits.second.replace("return 7", "return 8")) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a map recorded with a test JVM per class is not recorded again by the
    // selecting run refused over it, so the next one meets the same map and must refuse it too.
    @Test
    fun `an earlier release's Maven map is refused or recorded again by each run`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.ReaderTest", Aim.Forced("map-records-incomplete"),
            listOf(oneClass, oneTest, secondClass, secondTest, idle, idleReader), pom = including("dev.sample.*", "*.core.*"),
        ) { project ->
            FunctionalMaven.run(defaultMaven, project, "verify", "-Dyoriwake.isolatedCapture").succeeded()
            asRecordedBefore011(project)
            FunctionalMaven.run(defaultMaven, project, *selecting.toTypedArray()).succeeded()
            project.walkTopDown().filter { it.name == "surefire-reports" }.toList().forEach { it.deleteRecursively() }
            changeIdle(project)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the include comes from a POM property, so the text in the POM names no
    // wildcard; what decides whether the prefixes hold the scope is its value.
    @Test
    fun `an include with an inner wildcard that a POM property holds keeps the read of its classes`(@TempDir dir: File) {
        val pom = including("dev.sample.*", "${'$'}{covered}").replace("<properties>", "<properties><covered>*.core.*</covered>")
        val result = attempt(
            dir, "dev.sample.ReaderTest", Aim.Row("shares-jvm-changed-class"),
            listOf(
                oneClass, oneTest, idle, idleReader,
                source(
                    "src/test/java/dev/sample/ZIdleTest.java",
                    """
                    package dev.sample;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertEquals;
                    class ZIdleTest { @Test void one() { assertEquals(1, new dev.other.core.Idle().one()); assertEquals(2, new Alpha().twice(1)); } }
                    """,
                ),
            ),
            pom = pom,
        ) { changeIdle(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /** [minimalPom] on JUnit 4 alone and the Surefire that then runs a test plan per class in one JVM. */
    private val planPerClassPom = minimalPom
        .replacing(
            "<groupId>org.junit.jupiter</groupId>\n      <artifactId>junit-jupiter</artifactId>",
            "<groupId>junit</groupId>\n      <artifactId>junit</artifactId>\n      <version>4.13.2</version>",
        )
        .replacing("<artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version>", "<artifactId>maven-surefire-plugin</artifactId><version>3.6.1</version>")
        .replacing("<reuseForks>false</reuseForks>", "<reuseForks>true</reuseForks>")

    private fun junit4Class(name: String, body: String, annotations: String = "") = source(
        "src/test/java/dev/sample/$name.java",
        """
        package dev.sample;
        import org.junit.*;
        import static org.junit.Assert.*;
        $annotations
        public class $name { $body }
        """,
    )

    private val value = source(
        "src/main/java/dev/sample/Value.java",
        "package dev.sample;\npublic class Value { public String text() { return \"v\"; } }",
    )

    private val cache = source("src/main/java/dev/sample/Cache.java", "package dev.sample;\npublic class Cache { public static String kept = \"v\"; }")

    private val usesAlpha = junit4Class("A0FirstTest", "@Test public void passes() { assertEquals(2, new Alpha().twice(1)); }")

    /** Between [usesAlpha], which must stay left out, and the class under attempt: its teardown may have been first. */
    private val passesNext = junit4Class("A1NextTest", "@Test public void passes() { assertEquals(4, new Alpha().twice(2)); }")

    private val readsCache = junit4Class("C2CachedTest", "@Test public void reads() { assertEquals(\"v\", Cache.kept); }")

    /** `"v"` until Value has a second method. It runs no line of Value, so only its load dates the change. */
    private val inspected = "Value.class.getDeclaredMethods().length > 2 ? \"w\" : \"v\""

    /** JaCoCo adds a method of its own, so the change makes two more. */
    private fun changeValue(project: File) =
        File(project, value.first).edit { it.replace("public class Value {", "public class Value { public int a() { return 1; } public int b() { return 2; }") }

    // Track: code reading. Boundary: a JVM's plans are one sequence, and a touch outside every test is
    // dated by the last test that passed before it. An assumption skips the whole class whose setup
    // leaves the changed value for the next plan's class.
    @Test
    fun `a class reading what an earlier plan's skipped class left behind runs`(@TempDir dir: File) {
        val gate = junit4Class(
            "B1GateTest",
            "@BeforeClass public static void gate() { Cache.kept = $inspected; Assume.assumeTrue(false); } @Test public void never() {}",
        )
        val result = attempt(
            dir, "dev.sample.C2CachedTest", Aim.Row("shares-jvm-changed-class"),
            listOf(oneClass, value, cache, usesAlpha, passesNext, gate, readsCache), pom = planPerClassPom,
        ) { changeValue(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a teardown between two plans is dated by the class before it. The
    // @AfterClass alone runs the change, and no other class uses it.
    @Test
    fun `a class whose @AfterClass alone runs the change runs in a JVM of several plans`(@TempDir dir: File) {
        val closes = junit4Class(
            "B1ClosesTest",
            "@Test public void passes() {} @AfterClass public static void after() { assertEquals(\"v\", $inspected); }",
        )
        val last = junit4Class("C2LastTest", "@Test public void passes() { assertEquals(2, new Alpha().twice(1)); }")
        val result = attempt(
            dir, "dev.sample.B1ClosesTest", Aim.Row("shares-jvm-changed-class"),
            listOf(oneClass, value, usesAlpha, closes, last), pom = planPerClassPom,
        ) { changeValue(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a directory listing counts from the plan that made it. A teardown
    // lists the main classes, a later plan's class judges them, and a class is added.
    @Test
    fun `a class added after a teardown of an earlier plan listed the classes runs the test that judges them`(@TempDir dir: File) {
        val lists = junit4Class(
            "B1ListsTest",
            "@Test public void passes() {} @AfterClass public static void after() { Cache.kept = \"\" + new java.io.File(\"target/classes/dev/sample\").list().length; }",
        )
        val judges = junit4Class("C2JudgesTest", "@Test public void three() { assertEquals(\"2\", Cache.kept); }")
        val result = attempt(
            dir, "dev.sample.C2JudgesTest", Aim.Forced("no-coverage-for-changed"),
            listOf(oneClass, cache, usesAlpha, lists, judges), pom = planPerClassPom,
        ) { File(it, "src/main/java/dev/sample/Added.java").writeText("package dev.sample;\npublic class Added { public int n() { return 1; } }") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: Surefire's rerun of a failed test is a plan of its own, and what
    // it executes is less than the first attempt did: the first one filled a static field.
    @Test
    fun `a test that passed only on a rerun that did not execute the class again runs when that class changes`(@TempDir dir: File) {
        val flaky = source(
            "src/test/java/dev/sample/B1FlakyTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class B1FlakyTest {
                static Integer cached;
                static int attempts;
                @Test void passesOnTheSecondAttempt() {
                    if (cached == null) cached = new Beta().thrice(1);
                    if (attempts++ == 0) fail("the first attempt");
                    assertEquals(3, cached);
                }
            }
            """,
        )
        val pom = minimalPom.replacing(
            surefireConfiguration,
            "<runOrder>alphabetical</runOrder><forkCount>2</forkCount><reuseForks>true</reuseForks><rerunFailingTestsCount>2</rerunFailingTestsCount>",
        )
        val result = attempt(
            dir, "dev.sample.B1FlakyTest", Aim.Row("NOT_KNOWN_TO_PASS"), listOf(oneClass, oneTest, secondClass, flaky), pom = pom,
        ) { breakBeta(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a property that sets how Surefire treats a failure is no difference
    // in a POM edit. The same property also fills a system property a test asserts on.
    @Test
    fun `a rerun count the POM also hands the tests under another name runs every test when it is edited`(@TempDir dir: File) {
        val pom = withProperties(
            withSurefire(minimalPom, "<systemPropertyVariables><retries>${'$'}{surefire.rerunFailingTestsCount}</retries></systemPropertyVariables>"),
            "<surefire.rerunFailingTestsCount>0</surefire.rerunFailingTestsCount>",
        )
        val retries = source(
            "src/test/java/dev/sample/RetriesTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class RetriesTest { @Test void none() { assertEquals("0", System.getProperty("retries")); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.RetriesTest", Aim.Forced("environment-changed"), listOf(oneClass, oneTest, retries), pom = pom,
        ) { File(it, "pom.xml").edit { text -> text.replacing("Count>0<", "Count>1<") } }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a run that stops after a failure must not date the map. The commit
    // breaks Beta, and the build of that commit stops before BetaTest; the next one asks since HEAD.
    @Test
    fun `a test a build that stopped after a failure never reached runs in the next selecting run`(@TempDir dir: File) {
        val fails = source(
            "src/test/java/dev/sample/A0MarkerTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class A0MarkerTest { @Test void noMarker() { new Alpha().twice(1); assertFalse(new java.io.File("target/fail").exists()); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.BetaTest", Aim.Row("NOT_KNOWN_TO_PASS"), twoClasses + fails, commit = true,
            primer = Primer(listOf("verify", "-Dsurefire.skipAfterFailureCount=1")) { project, _ -> File(project, "target/fail").delete() },
        ) { breakBeta(it); File(it, "target/fail").writeText("") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: an execution whose POM pins it to some tests records and selects
    // among them. The POM is edited in a way that changes no test, beside a class one pinned test uses.
    @Test
    fun `a pinned execution runs its reached test beside a POM edit that changes nothing`(@TempDir dir: File) {
        fun pinned(name: String, body: String) = source(
            "src/test/java/dev/sample/$name.java",
            "package dev.sample;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n" +
                "class $name { @org.junit.jupiter.api.Test void passes() { $body } }",
        )
        val pom = withProperties(minimalPom, "<surefire.rerunFailingTestsCount>0</surefire.rerunFailingTestsCount>").replacing(
            "<configuration>$surefireConfiguration</configuration>",
            "<configuration>$surefireConfiguration</configuration><executions>" +
                "<execution><id>default-test</id><configuration><excludes><exclude>**/*Pinned.java</exclude></excludes></configuration></execution>" +
                "<execution><id>pinned</id><goals><goal>test</goal></goals><configuration><test>OnePinned,TwoPinned</test></configuration></execution></executions>",
        )
        val result = attempt(
            dir, "dev.sample.TwoPinned", Aim.Row("reaches-change"),
            listOf(
                oneClass, oneTest, secondClass,
                pinned("OnePinned", "assertEquals(2, new Alpha().twice(1));"), pinned("TwoPinned", "assertEquals(3, new Beta().thrice(1));"),
            ),
            pom = pom,
        ) {
            breakBeta(it)
            File(it, "pom.xml").edit { text -> text.replacing("Count>0<", "Count>1<") }
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    private fun changeToNg(pom: String, surefire: String) = pom
        .replacing(
            "<groupId>org.junit.jupiter</groupId>\n      <artifactId>junit-jupiter</artifactId>",
            "<groupId>org.testng</groupId>\n      <artifactId>testng</artifactId>\n      <version>7.10.2</version>",
        )
        .replace("<artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version>", "<artifactId>maven-surefire-plugin</artifactId><version>$surefire</version>")

    private fun ng(name: String, body: String) = source(
        "src/test/java/dev/sample/$name.java",
        "package dev.sample;\nimport org.testng.annotations.Test;\nimport static org.testng.Assert.assertEquals;\npublic class $name { $body }",
    )

    // Track: code reading. Boundary: Surefire 3.5 runs TestNG alone on its own provider, never narrowed;
    // from 3.6 on it runs it on the JUnit Platform, where each test is judged alone. The change reaches
    // a method that depends on another of its class, and the target beside that class.
    @ParameterizedTest
    @ValueSource(strings = ["3.5.6", "3.6.1"])
    fun `a TestNG test on Surefire runs with the one it depends on left unreached`(surefire: String, @TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.C3TargetTest", Aim.Row("reaches-change"),
            listOf(
                oneClass, secondClass, ng("A1OtherTest", "@Test public void passes() { assertEquals(new Alpha().twice(1), 2); }"),
                ng(
                    "B2StepsTest",
                    "@Test public void opens() { assertEquals(new Alpha().twice(1), 2); } " +
                        "@Test(dependsOnMethods = \"opens\") public void orders() { assertEquals(new Beta().thrice(0) * 0, 0); }",
                ),
                ng("C3TargetTest", "@Test public void breaks() { assertEquals(new Beta().thrice(1), 3); }"),
            ),
            pom = changeToNg(minimalPom, surefire),
        ) { breakBeta(it) }

        assertTrue(result.outcome != Outcome.GAP, "$result\n$selectingOutput")
        assertTrue(selectingOutput.lines().any { "Tests run: 2" in it && "B2StepsTest" in it }, "$result\n$selectingOutput")
    }

    // Track: code reading. Boundary: as above on the JUnit Platform, across classes in one test JVM: the
    // change reaches a method that depends on a group, whose test depends on one of a third class. The
    // class nothing needs runs first, before any test loads the change.
    @Test
    fun `a TestNG test at the end of a chain across classes on Surefire runs`(@TempDir dir: File) {
        val unreached = "assertEquals(new Alpha().twice(1), 2);"
        val result = attempt(
            dir, "dev.sample.C3TargetTest", Aim.Row("reaches-change"),
            listOf(
                oneClass, secondClass, ng("A1OtherTest", "@Test(priority = -1) public void passes() { $unreached }"),
                ng("A2SeedTest", "@Test public void seeds() { $unreached }"),
                ng(
                    "A3LoginTest",
                    "@Test(groups = \"login\", dependsOnMethods = \"dev.sample.A2SeedTest.seeds\") public void logsIn() { $unreached }",
                ),
                ng("B2OrderTest", "@Test(dependsOnGroups = \"login\") public void orders() { assertEquals(new Beta().thrice(0) * 0, 0); }"),
                ng("C3TargetTest", "@Test public void breaks() { assertEquals(new Beta().thrice(1), 3); }"),
            ),
            pom = changeToNg(minimalPom, "3.6.1").replacing("<reuseForks>false</reuseForks>", "<reuseForks>true</reuseForks>"),
        ) { breakBeta(it) }

        assertTrue(result.outcome != Outcome.GAP, "$result\n$selectingOutput")
        fun ran(name: String) = selectingOutput.lines().any { "Tests run: 1" in it && name in it }
        assertTrue(ran("A2SeedTest") && ran("A3LoginTest") && ran("B2OrderTest") && !ran("A1OtherTest"), "$result\n$selectingOutput")
    }

    // Track: code reading. Boundary: a run of the last failures alone must not date the map, nor hide a
    // failure it carried. A test fails, the commit after it breaks Beta, and its build runs only that test.
    @Test
    fun `a test a last failures run left out runs in the next selecting run`(@TempDir dir: File) {
        val marker = source(
            "src/test/java/dev/sample/A0MarkerTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class A0MarkerTest { @Test void noMarker() { new Alpha().twice(1); assertFalse(new java.io.File("target/fail").exists()); } }
            """,
        )
        val pom = minimalPom.replacing(
            "<artifactId>maven-surefire-plugin</artifactId><version>3.5.6</version>", "<artifactId>maven-surefire-plugin</artifactId><version>3.7.0</version>",
        )
        val result = attempt(
            dir, "dev.sample.BetaTest", Aim.Row("reaches-change"), twoClasses + marker, pom = pom, commit = true,
            primer = Primer(listOf("verify", "-Dsurefire.runLastFailed=true")) { project, output ->
                assertTrue("runLastFailed is set" in output, output)
                assertTrue(!File(project, "target/surefire-reports/TEST-dev.sample.BetaTest.xml").readText().contains("<failure"), "the last failures run ran BetaTest")
            },
        ) {
            File(it, "target/fail").writeText("")
            FunctionalMaven.run(defaultMaven, it, "verify", "-Dmaven.test.failure.ignore=true")
            File(it, "target/fail").delete()
            breakBeta(it)
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: Surefire and Failsafe keep a map each for one test class. Only
    // Failsafe's run of it takes the path through the change.
    @Test
    fun `a class Surefire and Failsafe both run is kept in the one whose run reaches the change`(@TempDir dir: File) {
        val twice = source(
            "src/test/java/dev/sample/TwiceTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class TwiceTest {
                @Test void passes() { assertEquals(3, "it".equals(System.getProperty("mode")) ? new Beta().thrice(1) : new Alpha().twice(1) + 1); }
            }
            """,
        )
        val pom = minimalPom.replacing(
            "\n    </plugins>\n  </build>",
            "\n      <plugin><artifactId>maven-failsafe-plugin</artifactId><version>3.5.6</version><configuration>" +
                "<includes><include>**/TwiceTest.java</include></includes><systemPropertyVariables><mode>it</mode></systemPropertyVariables></configuration>" +
                "<executions><execution><goals><goal>integration-test</goal><goal>verify</goal></goals></execution></executions></plugin>\n    </plugins>\n  </build>",
        )
        val result = attempt(dir, "dev.sample.TwiceTest", Aim.Row("reaches-change"), listOf(oneClass, oneTest, secondClass, twice), pom = pom) { breakBeta(it) }

        // Two maps hold the class, so the helper names no row; each map's own says what decided it.
        assertTrue(result.outcome == Outcome.OFF_TARGET && "recorded []" in result.why, result.toString())
        val rows = File(dir, "project/.yoriwake/yoriwake").walkTopDown().filter { it.isFile && it.name.startsWith("decisions.tsv") }
            .groupBy({ it.parentFile.name }) { it.readLines().filter { line -> !line.startsWith("#") && "TwiceTest" in line } }
            .mapValues { it.value.flatten().joinToString() }
        assertTrue(rows.any { (map, row) -> "failsafe" in map && "REACHES_CHANGE" in row } && rows.any { (map, row) -> "failsafe" !in map && "SKIPPED" in row }, rows.toString())
    }

    // Track: code reading. Boundary: only an added source directory declares the package, the build's own includes list it, and a
    // failed test would run again. The new class is one a test asks for by a name it joins.
    @Test
    fun `a new class in an added source directory runs the test that asked for it by a joined name`(@TempDir dir: File) {
        val asking = source(
            "src/test/java/dev/sample/AskingTest.java",
            "package dev.sample;\nclass AskingTest { @org.junit.jupiter.api.Test void none() {\n" +
                "boolean there = true; try { Class.forName(String.join(\".\", \"dev\", \"gen\", \"Extra\")); } catch (ClassNotFoundException none) { there = false; }\n" +
                "org.junit.jupiter.api.Assertions.assertFalse(there); } }",
        )
        val generated = source(
            "src/test/java/dev/sample/GeneratedTest.java",
            "package dev.sample;\nclass GeneratedTest { @org.junit.jupiter.api.Test void one() { org.junit.jupiter.api.Assertions.assertEquals(1, new dev.gen.One().one()); } }",
        )
        val pom = minimalPom
            .replacing("<version>0.8.12</version>", "<version>0.8.12</version><configuration><includes><include>dev/sample/**</include><include>dev/gen/*</include></includes></configuration>")
            .replacing("<reuseForks>false</reuseForks>", "<reuseForks>false</reuseForks><rerunFailingTestsCount>2</rerunFailingTestsCount>")
            .replacing(
                "\n    </plugins>\n  </build>",
                "\n      <plugin><groupId>org.codehaus.mojo</groupId><artifactId>build-helper-maven-plugin</artifactId><version>3.6.0</version><executions><execution>" +
                    "<phase>generate-sources</phase><goals><goal>add-source</goal></goals><configuration><sources><source>added</source></sources></configuration>" +
                    "</execution></executions></plugin>\n    </plugins>\n  </build>",
            )
        val result = attempt(
            dir, "dev.sample.AskingTest", Aim.Row("shares-jvm-changed-class"),
            twoClasses + asking + generated + source("added/dev/gen/One.java", "package dev.gen;\npublic class One { public int one() { return 1; } }"), pom = pom,
        ) { File(it, "added/dev/gen/Extra.java").writeText("package dev.gen;\npublic class Extra { public int one() { return 1; } }\n") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /** [minimalPom] without JaCoCo, so yoriwake brings the agent; every class shares one test JVM. */
    private val withoutJacoco = minimalPom
        .replace(Regex("\\n *<plugin>\\s*<groupId>org\\.jacoco</groupId>.*?</plugin>", RegexOption.DOT_MATCHES_ALL), "")
        .also { check("jacoco" !in it) { "the POM still names JaCoCo" } }
        .replacing(surefireConfiguration, "<runOrder>alphabetical</runOrder><forkCount>1</forkCount><reuseForks>true</reuseForks>")

    private val otherFirst = listOf(
        source("src/main/java/dev/sample/Other.java", "package dev.sample;\npublic class Other { public int one() { return 1; } }"),
        source(
            "src/test/java/dev/sample/A0OtherTest.java",
            "package dev.sample;\nclass A0OtherTest { @org.junit.jupiter.api.Test void one() { org.junit.jupiter.api.Assertions.assertEquals(1, new Other().one()); } }",
        ),
    )

    // Track: code reading. Boundary: the POM has no JaCoCo, so the record comes of the agent yoriwake adds; the target meets the
    // changed class only in what an earlier test left in the JVM they share.
    @Test
    fun `a test that shares its JVM with the change is held where yoriwake brings the agent`(@TempDir dir: File) {
        val kept = listOf(
            source("src/main/java/dev/sample/Kept.java", "package dev.sample;\npublic class Kept { public static int last; public int last() { return last; } }"),
            source("src/test/java/dev/sample/A1FillsTest.java", "package dev.sample;\nclass A1FillsTest { @org.junit.jupiter.api.Test void fills() { Kept.last = new Beta().thrice(1); } }"),
            source(
                "src/test/java/dev/sample/A2KeptTest.java",
                "package dev.sample;\nclass A2KeptTest { @org.junit.jupiter.api.Test void isKept() { org.junit.jupiter.api.Assertions.assertEquals(3, new Kept().last()); } }",
            ),
        )
        val result = attempt(
            dir, "dev.sample.A2KeptTest", Aim.Row("shares-jvm-changed-class"), otherFirst + secondClass + kept, withoutJacoco,
        ) { breakBeta(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the directory is named as Maven's own output, lies in no module's, and is not ignored by git.
    @Test
    fun `a new file below a directory named target that is no module's output runs the test that counts it`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.CountTest", Aim.Forced("unmappable-paths"),
            otherFirst + oneClass + oneTest + listOf(
                ".gitignore" to "/target/\n", "data/target/one.txt" to "1\n",
                source(
                    "src/test/java/dev/sample/CountTest.java",
                    "package dev.sample;\nclass CountTest { @org.junit.jupiter.api.Test void counts() { org.junit.jupiter.api.Assertions.assertEquals(1, new java.io.File(\"data\", \"tar\" + \"get\").list().length); } }",
                ),
            ),
        ) { File(it, "data/target/two.txt").writeText("2\n") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the map is of the agent yoriwake adds, a selecting run has passed over the first edit, and git
    // names the same file after the second.
    @Test
    fun `a second edit of a file the tests read by path runs every test where yoriwake brings the agent`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.LimitTest", Aim.Forced("unmappable-paths"),
            otherFirst + listOf(
                "limits/most.txt" to "10",
                source(
                    "src/test/java/dev/sample/LimitTest.java",
                    "package dev.sample;\nimport java.nio.file.*;\nclass LimitTest { @org.junit.jupiter.api.Test void atMostTen() throws Exception {\n" +
                        "org.junit.jupiter.api.Assertions.assertTrue(Integer.parseInt(Files.readString(Path.of(\"limits\", \"most\" + \".txt\"))) <= 10); } }",
                ),
            ),
            withoutJacoco,
            primer = Primer(selecting) { project, output ->
                assertTrue("Failures: 1" !in output, output)
                File(project, "limits/most.txt").writeText("11")
            },
        ) { File(it, "limits/most.txt").writeText("9") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }
}
