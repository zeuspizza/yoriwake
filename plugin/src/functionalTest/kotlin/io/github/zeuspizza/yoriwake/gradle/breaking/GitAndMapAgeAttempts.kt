package io.github.zeuspizza.yoriwake.gradle.breaking

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on how far back a change set reaches: the map's capture stamp, its working-tree
 * snapshot, and what git can and cannot report about the tree the tests read.
 */
class GitAndMapAgeAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    private val codec = source(
        "src/main/java/dev/sample/Codec.java",
        "package dev.sample;\npublic class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }",
    )

    private val other = source(
        "src/main/java/dev/sample/Other.java",
        "package dev.sample;\npublic class Other { public int one() { return 1; } }",
    )

    private val first = source(
        "src/test/java/dev/sample/A0UnrelatedTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """,
    )

    private val codecTest = source(
        "src/test/java/dev/sample/A9CodecTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A9CodecTest { @Test void reverses() { assertEquals("cba", new Codec().encode("abc")); } }
        """,
    )

    private val suite = listOf(codec, other, first, codecTest, classOrderByName)

    private fun changeCodec(dir: File) {
        val file = File(dir, codec.first)
        file.writeText(file.readText().replace("reverse()", "reverse().append(\"!\")"))
    }

    private fun gitAs(dir: File, vararg args: String) =
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", *args)

    /** A file staged and then deleted: `git status` shows it, while the tree and HEAD are as they were. */
    private fun stagedThenDeleted(dir: File) {
        File(dir, "scratch.txt").writeText("scratch")
        git(dir, "add", "scratch.txt")
        File(dir, "scratch.txt").delete()
    }

    private fun mapDir(dir: File): File =
        File(dir, ".gradle/yoriwake").listFiles().orEmpty().single(File::isDirectory)

    // Track: code reading. Boundary: widenToMapAge widens even a base given as HEAD to the common
    // ancestor with the capture stamp. A commit after the capture moves HEAD past the map, and the
    // working tree then holds nothing of the change: only the widened diff names Codec.
    @Test
    fun `a change committed after the capture is still in the change set of a run whose base is HEAD`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Row("reaches-change"), suite) {
            changeCodec(it)
            commit(it, "change Codec")
            stagedThenDeleted(it)
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: widenToMapAge reads a map as present by its schema-version
    // file alone, and its age from the capture-commit file. A map whose stamp is gone, as a partial
    // cache restore or a capture that could not read HEAD leaves it, must refuse rather than read
    // as no map at all, which would leave the base unwidened.
    @Test
    fun `a map that lost its capture stamp refuses`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("stamp-absent"), suite) {
            changeCodec(it)
            File(mapDir(it), "capture-commit").delete()
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: widenToMapAge relates the stamp to the base with git merge-base.
    // An amended root commit leaves the stamp in the object store, readable as a commit, but with no
    // common ancestor with HEAD, so the map's age cannot be established.
    @Test
    fun `a capture commit amended away cannot be related to the base and refuses`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("stamp-unrelatable"), suite) {
            changeCodec(it)
            git(it, "add", ".")
            gitAs(it, "commit", "--amend", "-m", "base, amended")
            stagedThenDeleted(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** An ignored fixture whose name holds U+FFFD, the character a name git prints as non-UTF-8 decodes to. */
    private val oddName = "fixtures/�.tmp"

    private val ignoredFixtures = source("fixtures/.gitignore", "*.tmp\n")

    // Track: code reading. Boundary: WorkingTree.filter treats any listed name holding U+FFFD as a
    // tree it cannot list, so the capture's StartSource writes no snapshot. An ignored file of that
    // name present while the map is recorded leaves the map with no snapshot.
    @Test
    fun `a capture over a file whose name cannot be listed leaves no snapshot and refuses`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A9CodecTest", Aim.Forced("snapshot-absent"),
            suite + ignoredFixtures + (oddName to "x"),
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the same filter, at selection: WorkingTree.driftOver returns
    // Drift.Unlisted, and configureSelection reads an unlisted tree as no change set at all.
    @Test
    fun `a file whose name cannot be listed, created after the capture, leaves no change set`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A9CodecTest", Aim.Forced("no-change-set"), suite + ignoredFixtures,
        ) {
            changeCodec(it)
            File(it, oddName).writeText("x")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: writeChangeSet refuses when writeAtomically cannot put the file
    // in place. A directory left where the change-set file goes cannot be replaced or deleted.
    @Test
    fun `a change-set file that cannot be written refuses`(@TempDir dir: File) {
        // The file is the daemon's own, so only the build can name it.
        val name = ChangeSetFile.of(File("."), "PROCESS").name
        val machine = ChangeSetFile.process.substringBeforeLast('-')
        val script = minimalBuild + "\n" + """
            if (providers.gradleProperty("yoriwake.select").isPresent) {
                val name = "$name".replace("PROCESS", "$machine-" + ProcessHandle.current().pid())
                file(".gradle/yoriwake").listFiles()!!.single { it.isDirectory }.resolve(name + "/left-behind")
                    .apply { parentFile.mkdirs() }.writeText("x")
            }
        """.trimIndent()
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("change-set-unreadable"), suite, script) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: Selector.decide forces on an empty change set unless every
    // changed path was accounted for. A file outside the repository changes, which git cannot
    // report, beside a change `git status` shows that leaves the tree and HEAD as they were: the
    // change set is empty, with nothing in it to account for.
    @Test
    fun `a change git cannot report leaves an empty change set, which forces`(@TempDir root: File) {
        File(root, "outside/mode.txt").apply { parentFile.mkdirs() }.writeText("strict")
        val dir = File(root, "project").apply { mkdirs() }
        val reader = source(
            "src/test/java/dev/sample/A5OutsideTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A5OutsideTest {
                @Test void strict() throws Exception { assertEquals("strict", Files.readString(Paths.get("../outside/mode.txt"))); }
            }
            """,
        )
        val result = attempt(dir, "dev.sample.A5OutsideTest", Aim.Forced("empty-change-set"), suite + reader) {
            File(root, "outside/mode.txt").writeText("lenient")
            stagedThenDeleted(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the plugin reads a map as present by its schema-version file
    // (widenBaseToMapAge, WorkingTree.driftOver), the agent as usable by MapReader's version check.
    // A map that lost that file, as an interrupted restore leaves it, has a stamp the plugin widens
    // from and a snapshot it skips: the agent must still find it unusable.
    @Test
    fun `a map that lost its schema-version file is unusable`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("map-unusable"), suite) {
            changeCodec(it)
            File(mapDir(it), AgentContract.MAP_SCHEMA_VERSION_FILE).delete()
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the selector matches discovered tests against the map by their
    // exact id. A renamed test method has an id no record holds, so it runs as not in the map,
    // whatever the coverage of the method it replaced.
    @Test
    fun `a renamed test runs as not in the map`(@TempDir dir: File) {
        // A JVM per test class: the edited test class's own window then stays inside its JVM.
        val forked = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            "tasks.test { useJUnitPlatform(); forkEvery = 1 }",
        )
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Row("not-in-map"), suite, buildScript = forked) {
            changeCodec(it)
            val test = File(it, codecTest.first)
            test.writeText(test.readText().replace("void reverses()", "void reversesAgain()"))
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    /** A git submodule at `lib`, whose committed `.gitmodules` entry sets [ignore], holding a data file. */
    private fun submodule(dir: File, ignore: String): List<Pair<String, String>> {
        val lib = File(dir, "lib").apply { mkdirs() }
        File(lib, "data/mode.txt").apply { parentFile.mkdirs() }.writeText("strict")
        git(lib, "init")
        git(lib, "add", ".")
        gitAs(lib, "commit", "-m", "data")
        return listOf(
            ".gitmodules" to "[submodule \"lib\"]\n\tpath = lib\n\turl = ./lib\n\tignore = $ignore\n",
            source(
                "src/test/java/dev/sample/A5SubmoduleDataTest.java",
                """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Paths;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class A5SubmoduleDataTest {
                    @Test void strict() throws Exception { assertEquals("strict", Files.readString(Paths.get("lib/data/mode.txt"))); }
                }
                """,
            ),
        )
    }

    // Track: code reading. Boundary: trackedPaths, status and WorkingTree.askGit pass
    // --ignore-submodules=none, which overrides the `ignore` settings of this repository's own
    // .gitmodules. Whether `lib` is dirty, git learns by running status inside `lib`, where `lib`'s
    // own .gitmodules still applies: a submodule nested in it that sets `ignore = all` hides an
    // edit from every answer, and the snapshot never lists files inside a submodule.
    @Test
    fun `a data file edited inside a submodule nested in a submodule that ignores it runs the test that reads it`(@TempDir dir: File) {
        val inner = File(dir, "lib/inner").apply { mkdirs() }
        File(inner, "mode.txt").writeText("strict")
        git(inner, "init")
        git(inner, "add", ".")
        gitAs(inner, "commit", "-m", "data")
        val lib = File(dir, "lib")
        File(lib, ".gitmodules").writeText("[submodule \"inner\"]\n\tpath = inner\n\turl = ./inner\n\tignore = all\n")
        git(lib, "init")
        git(lib, "add", ".")
        gitAs(lib, "commit", "-m", "inner")
        val sources = listOf(
            ".gitmodules" to "[submodule \"lib\"]\n\tpath = lib\n\turl = ./lib\n",
            source(
                "src/test/java/dev/sample/A5NestedDataTest.java",
                """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Paths;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class A5NestedDataTest {
                    @Test void strict() throws Exception { assertEquals("strict", Files.readString(Paths.get("lib/inner/mode.txt"))); }
                }
                """,
            ),
        )
        val result = attempt(dir, "dev.sample.A5NestedDataTest", Aim.Forced("unmappable-paths"), suite + sources) {
            File(it, "lib/inner/mode.txt").writeText("lenient")
            changeCodec(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: ChangeDetection.changedPaths and WorkingTree.listing ask git
    // diff and git ls-files, which honour a submodule's `ignore` setting in the committed
    // .gitmodules. With `ignore = dirty`, an uncommitted edit inside the submodule is in neither
    // answer, so a test reading a data file there has no change behind it.
    @Test
    fun `a data file edited inside a submodule that ignores dirty trees runs the test that reads it`(@TempDir dir: File) {
        val sources = submodule(dir, "dirty")
        val result = attempt(dir, "dev.sample.A5SubmoduleDataTest", Aim.Forced("unmappable-paths"), suite + sources) {
            File(it, "lib/data/mode.txt").writeText("lenient")
            changeCodec(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: as above, with `ignore = all`: even a commit inside the
    // submodule, which moves the gitlink, is hidden from git diff against the base.
    @Test
    fun `a data file committed inside a submodule that ignores all changes runs the test that reads it`(@TempDir dir: File) {
        val sources = submodule(dir, "all")
        val result = attempt(dir, "dev.sample.A5SubmoduleDataTest", Aim.Forced("unmappable-paths"), suite + sources) {
            File(it, "lib/data/mode.txt").writeText("lenient")
            gitAs(File(it, "lib"), "commit", "-am", "lenient")
            changeCodec(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the change set lists every untracked path but those the host
    // calls build state, and only Maven names one, Develocity's workspace id. Here a Gradle build
    // writes a file at that path, untracked, on its first build, and a test reads it: on Gradle it
    // is no build state, and an edit to it is a path the map cannot see.
    @Test
    fun `an untracked file at the path Maven treats as build state forces on Gradle when a test reads it`(@TempDir dir: File) {
        val build = minimalBuild + """

            File(rootDir, ".mvn/.develocity/develocity-workspace-id").takeUnless { it.isFile }
                ?.apply { parentFile.mkdirs(); writeText("workspace-1") }
        """.trimIndent()
        val reader = source(
            "src/test/java/dev/sample/A9WorkspaceTest.java",
            """
            package dev.sample;
            import java.nio.file.Files;
            import java.nio.file.Paths;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A9WorkspaceTest {
                @Test void readsTheWorkspaceId() throws Exception {
                    assertEquals("workspace-1", Files.readString(Paths.get(".mvn/.develocity/develocity-workspace-id")));
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A9WorkspaceTest", Aim.Forced("unmappable-paths"), listOf(codec, other, first, reader, classOrderByName),
            buildScript = build,
        ) { File(it, ".mvn/.develocity/develocity-workspace-id").writeText("workspace-2") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a sibling's changed build script leaves the change set only
    // when neither revision of it reaches across, read through git at each base the change set was
    // taken against; a path the working tree's drift since the capture changed has a captured text
    // git does not hold, so it keeps forcing. The capture ran over an uncommitted edit of the
    // sibling's script that configured the tested project's test task; the edit is then reverted,
    // so git shows the committed text alone at every base.
    @Test
    fun `a sibling's build script edit a capture saw and that was then reverted forces the run`(@TempDir dir: File) {
        val flagTest = source(
            "src/test/java/dev/sample/A1FlagTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1FlagTest { @Test void flagged() { assertEquals("on", System.getenv("FLAG")); } }
            """,
        )
        // Spelled without the module's name, so the root script itself names no module; on its first
        // configuration only, it leaves the sibling's script edited, as a developer's tree would be.
        val build = minimalBuild + "\n" + """
            val edited = file(".gradle/sibling-edited")
            if (!edited.exists()) {
                edited.parentFile.mkdirs()
                edited.writeText("x")
                file(listOf("be", "ta").joinToString("") + "/build.gradle.kts")
                    .appendText("\nrootProject.tasks.named<Test>(\"test\") { environment(\"FLAG\", \"on\") }\n")
            }
        """.trimIndent()
        val result = attempt(
            dir, "dev.sample.A1FlagTest", Aim.Forced("unmappable-paths"),
            suite + flagTest + listOf(
                "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n",
                "beta/build.gradle.kts" to "// The sibling's own build.\n",
            ),
            buildScript = build,
        ) {
            git(it, "checkout", "--", "beta/build.gradle.kts")
            changeCodec(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the comparison of compiled classes reads the map's digest
    // table, and a map without it is read as one that cannot rule out a class rewritten after
    // compilation. A map that kept its schema-version file and stamp but lost that table, as a
    // partial cache restore leaves it, must refuse rather than compare against nothing.
    @Test
    fun `a map that lost its class digest table refuses as bytes unrecorded`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("bytes-unrecorded"), suite) {
            changeCodec(it)
            check(File(mapDir(it), "class-digests").delete()) { "the capture recorded no class digests" }
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a map swapped in after configuration is refused when its capture
    // commit is another; one captured at the same commit is judged by its working-tree snapshot alone.
    // The map a task restores was captured at the same commit over an edit since undone, under which
    // the target did not reach Codec; the change set was computed for the map of the clean tree.
    @Test
    fun `a map a task restores that was captured at the same commit over an undone edit runs every test`(@TempDir dir: File) {
        val helper = source(
            "src/main/java/dev/sample/Helper.java",
            "package dev.sample;\npublic class Helper { public String encode(String s) { return new Codec().encode(s); } }",
        )
        val helperTest = source(codecTest.first, codecTest.second.replace("new Codec()", "new Helper()"))
        val build = minimalBuild + "\n" + """
            val restore = tasks.register("restore") {
                val saved = file("build/saved-map")
                val maps = file(".gradle/yoriwake")
                doLast {
                    if (saved.isDirectory) {
                        maps.deleteRecursively()
                        saved.copyRecursively(maps)
                    }
                }
            }
            tasks.test { dependsOn(restore) }
        """.trimIndent() + "\n"
        val result = attempt(
            dir, "dev.sample.A9CodecTest", Aim.Forced("change-set-stale"),
            listOf(codec, helper, other, first, helperTest, classOrderByName),
            buildScript = build,
        ) {
            val maps = File(it, ".gradle/yoriwake")
            val clean = File(it, "build/clean-map")
            maps.copyRecursively(clean)
            val source = File(it, helper.first)
            source.writeText(helper.second.replace("new Codec().encode(s)", "new StringBuilder(s).reverse().toString()"))
            runner(it, "test").build()
            maps.copyRecursively(File(it, "build/saved-map"))
            check(maps.deleteRecursively() && clean.copyRecursively(maps))
            source.writeText(helper.second)
            changeCodec(it)
            File(it, "build/test-results").deleteRecursively()
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    private val idle = source(
        "src/main/java/dev/other/core/Idle.java",
        "package dev.other.core;\npublic class Idle { public int one() { return 1; } }",
    )

    /** Reads Idle's class file, which no test loads, and says whether it declares `added`. */
    private val idleReader = source(
        "src/test/java/dev/sample/A9ReaderTest.java",
        """
        package dev.sample;
        import java.io.InputStream;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertFalse;
        class A9ReaderTest {
            @Test void declaresNoMore() throws Exception {
                try (InputStream in = getClass().getResourceAsStream("/dev/other/core/Idle.class")) {
                    assertFalse(new String(in.readAllBytes(), "ISO-8859-1").contains("added"));
                }
            }
        }
        """,
    )

    private fun changeIdle(dir: File) = File(dir, idle.first)
        .writeText("package dev.other.core;\npublic class Idle { public int one() { return 1; } public int added() { return 2; } }\n")

    private fun includes(vararg patterns: String) = minimalBuild +
        "\ntasks.test { extensions.configure<JacocoTaskExtension> { includes = listOf(${patterns.joinToString { "\"$it\"" }}) } }\n"

    /** Leaves the map as 0.10.0 did: the includes cut to [prefixes], and no record of a class none of them starts. */
    private fun asRecordedBefore011(dir: File, vararg prefixes: String) {
        val map = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        check(!File(map, "scope").exists()) { "the map keeps the classes of some prefixes alone" }
        val dropped = map.listFiles()!!.filter { it.isFile && it.name.endsWith("touch.tsv") }
            .count { file ->
                val lines = file.readLines()
                val kept = lines.filterNot { "dev.other.core.Idle" in it }
                file.writeText(kept.joinToString("") { it + "\n" })
                kept.size < lines.size
            }
        check(dropped > 0) { "the map held no record of the read" }
        File(map, "scope").writeText(prefixes.joinToString("") { it + "\n" })
    }

    // Track: code reading. Boundary: the refusal reads the scope file an earlier release left. A recording
    // of some tests merges with that map's rows and writes the scope file as this release does.
    @Test
    fun `an earlier release's map that some tests were recorded into since still lacks what the others read`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A9ReaderTest", Aim.Forced("map-records-incomplete"),
            listOf(codec, codecTest, other, first, idle, idleReader, classOrderByName), buildScript = includes("dev.sample.*", "*.core.*"),
        ) {
            asRecordedBefore011(it, "dev.sample", "*.core")
            runner(it, "test", "--tests", "dev.sample.A0UnrelatedTest").build()
            File(it, "build/test-results").deleteRecursively()
            changeIdle(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the refused run records the map again, but a test JVM that dies in it
    // leaves records of some tests alone. Merged with the refused map's, they would hide what it lacks.
    @Test
    fun `an earlier release's map stays refused after a refused run whose test JVM died`(@TempDir dir: File) {
        val dying = source(first.first, first.second.replace("assertEquals(1,", "if (new java.io.File(\"die\").exists()) Runtime.getRuntime().halt(3); assertEquals(1,"))
        val result = attempt(
            dir, "dev.sample.A9ReaderTest", Aim.Forced("map-records-incomplete"),
            listOf(codec, codecTest, other, dying, idle, idleReader, classOrderByName),
            buildScript = includes("dev.sample.*", "*.core.*") + "tasks.test { forkEvery = 1 }\n",
        ) {
            asRecordedBefore011(it, "dev.sample", "*.core")
            File(it, ".git/info/exclude").appendText("\ndie\n")
            File(it, "die").writeText("")
            runner(it, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "--continue").buildAndFail()
            check(File(it, "die").delete())
            File(it, "build/test-results").deleteRecursively()
            changeIdle(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a selecting run never records over a map made with a test JVM per
    // class, so the first refused run leaves the map as it was and the next one must refuse it too.
    @Test
    fun `an earlier release's isolated map is refused a second time`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A9ReaderTest", Aim.Forced("map-records-incomplete"),
            listOf(codec, codecTest, other, first, idle, idleReader, classOrderByName), buildScript = includes("dev.sample.*", "*.core.*"),
        ) {
            runner(it, "test", "--rerun", "-Pyoriwake.isolatedCapture").build()
            asRecordedBefore011(it, "dev.sample", "*.core")
            runner(it, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
            File(it, "build/test-results").deleteRecursively()
            changeIdle(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: several includes in one string, which JaCoCo splits at the colon and
    // a prefix check would take for one name.
    @Test
    fun `an earlier release's map recorded under includes joined by a colon runs everything`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A9ReaderTest", Aim.Forced("map-records-incomplete"),
            listOf(codec, codecTest, other, first, idle, idleReader, classOrderByName), buildScript = includes("dev.sample.*:dev.other.core.*"),
        ) {
            // That release read the includes off the build, as one string; this one reads what the agent made of them.
            val map = File(it, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
            val split = "include\tdev.other.core.*\ninclude\tdev.sample.*\n"
            val effective = File(map, "effective-scope")
            check(split in effective.readText()) { effective.readText() }
            effective.writeText(effective.readText().replace(split, "include\tdev.sample.*:dev.other.core.*\n"))
            check(File(map, "scope").delete()) { "the map kept no prefixes" }
            asRecordedBefore011(it, "dev.sample.*:dev.other.core")
            changeIdle(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the first recording's prefixes dropped the reader's read of Idle. Were a
    // later run under wider includes merged into that map, Idle would be known and the reader's row would say
    // nothing of it; the run records the whole map again instead.
    @Test
    fun `a test recorded under narrower includes than a later selecting run still runs`(@TempDir dir: File) {
        val idleTest = source(
            "src/test/java/dev/sample/A5IdleTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A5IdleTest { @Test void one() { assertEquals(2, new Codec().encode("ab").length()); assertEquals(1, new dev.other.core.Idle().one()); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A9ReaderTest", Aim.Row("shares-jvm-changed-class"),
            listOf(codec, codecTest, other, first, idle, idleReader, idleTest, classOrderByName),
            buildScript = minimalBuild + "\ntasks.test { forkEvery = 1; extensions.configure<JacocoTaskExtension> { includes = " +
                "if (file(\"wide\").exists()) listOf(\"dev.sample.*\", \"*.core.*\") else listOf(\"dev.sample.*\") } }\n",
        ) {
            File(it, ".git/info/exclude").appendText("\nwide\n")
            File(it, "wide").writeText("")
            File(it, codec.first).writeText(codec.second.replace("new StringBuilder(s)", "new StringBuilder(\"\" + s)"))
            runner(it, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
            File(it, codec.first).writeText(codec.second)
            File(it, "build/test-results").deleteRecursively()
            changeIdle(it)
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }
}
