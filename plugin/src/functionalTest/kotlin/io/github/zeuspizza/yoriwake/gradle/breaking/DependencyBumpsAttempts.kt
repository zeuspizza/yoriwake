package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Attempts on `narrowDependencies`: a commit that only bumps library versions runs the tests whose
 * JVM reached the moved jars, and everything a bump can do that nothing recorded bounds forces.
 * The libraries come from a file repository inside the build's root, as in the feature's own
 * functional test, and the catalog bump is the change.
 */
class DependencyBumpsAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    /** `dev.lib:<name>:<version>` in the fixture's repository: a jar of [entries] and a POM naming [dependencies]. */
    private fun library(
        dir: File,
        name: String,
        version: String,
        entries: Map<String, String>,
        dependencies: List<String> = emptyList(),
    ) {
        val base = File(dir, "repo/dev/lib/$name/$version").apply { mkdirs() }
        ZipOutputStream(File(base, "$name-$version.jar").outputStream()).use { zip ->
            for ((entry, content) in entries) {
                zip.putNextEntry(ZipEntry(entry))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        val deps = dependencies.joinToString("") { dependency ->
            val (artifact, depVersion) = dependency.split(':')
            "<dependency><groupId>dev.lib</groupId><artifactId>$artifact</artifactId><version>$depVersion</version></dependency>"
        }
        File(base, "$name-$version.pom").writeText(
            """<project><modelVersion>4.0.0</modelVersion><groupId>dev.lib</groupId><artifactId>$name</artifactId>""" +
                """<version>$version</version><dependencies>$deps</dependencies></project>"""
        )
    }

    /** A catalog whose `[libraries]` give each of [versions] a literal version. */
    private fun catalog(vararg versions: Pair<String, String>) =
        "[libraries]\n" + versions.joinToString("") { (name, version) ->
            "$name = { module = \"dev.lib:$name\", version = \"$version\" }\n"
        }

    /** [minimalBuild] with the fixture's repository, `narrowDependencies` on, and [extra] below. */
    private fun bumpBuild(dependencies: String, extra: String = "") = minimalBuild.replace(
        "repositories { mavenCentral() }",
        "repositories {\n    mavenCentral()\n    maven { url = uri(\"repo\") }\n}",
    ) + "\n" + """
        dependencies {
        ${dependencies.trimIndent().prependIndent("    ")}
        }
        yoriwake { narrowDependencies.set(true) }
    """.trimIndent() + "\n" + extra.trimIndent() + "\n"

    private fun bump(dir: File, vararg versions: Pair<String, String>) =
        File(dir, "gradle/libs.versions.toml").writeText(catalog(*versions))

    private val other = source(
        "src/main/java/dev/sample/Other.java",
        "package dev.sample;\npublic class Other { public int one() { return 1; } }",
    )

    /** Runs first and reaches no library: a selection that keeps the target must still leave it out. */
    private val first = source(
        "src/test/java/dev/sample/A0UnrelatedTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """,
    )

    /** [name], a test class of one method whose body is [body]. */
    private fun javaTest(name: String, body: String) = source(
        "src/test/java/dev/sample/$name.java",
        """
        package dev.sample;
        import java.io.InputStream;
        import java.nio.charset.StandardCharsets;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        class $name {
            static String text(String resource) throws Exception {
                try (InputStream in = $name.class.getClassLoader().getResourceAsStream(resource)) {
                    assertNotNull(in, resource);
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                }
            }
            @Test void runs() throws Exception { $body }
        }
        """,
    )

    // Track: code reading. Boundary: the classpath record compares the order of the entries both
    // records hold, so a bump that keeps every module but changes which comes first forces. The
    // bumped module's POM lists the same two libraries the other way round, and the test reads the
    // resource both hold, which the first on the class path answers.
    @Test
    fun `a bump that swaps the order of two libraries on the classpath runs every test`(@TempDir dir: File) {
        library(dir, "lib-a", "1.0", mapOf("shared/x.txt" to "a"))
        library(dir, "lib-b", "1.0", mapOf("shared/x.txt" to "b"))
        library(dir, "lib-app", "1.0", mapOf("app/app.txt" to "1.0"), listOf("lib-b:1.0", "lib-a:1.0"))
        library(dir, "lib-app", "1.1", mapOf("app/app.txt" to "1.1"), listOf("lib-a:1.0", "lib-b:1.0"))
        val result = attempt(
            dir, "dev.sample.A1OrderTest", Aim.Forced("classpath-reordered"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-app" to "1.0"),
                other, first, javaTest("A1OrderTest", "assertEquals(\"b\", text(\"shared/x.txt\"));"), classOrderByName,
            ),
            buildScript = bumpBuild("testImplementation(libs.lib.app)"),
        ) { bump(it, "lib-app" to "1.1") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: modules are told apart by `group:name`; a bump whose new
    // version drops one transitive library and depends on another in its place leaves a module
    // gone and one the map never saw, and the new one forces, whatever is gone.
    @Test
    fun `a bump that trades one transitive library for another runs every test`(@TempDir dir: File) {
        library(dir, "lib-old", "1.0", mapOf("old/data.txt" to "old"))
        library(dir, "lib-new", "1.0", mapOf("new/data.txt" to "new", "feature.txt" to "on"))
        library(dir, "lib-json", "1.0", mapOf("lib/json/data.txt" to "1.0"), listOf("lib-old:1.0"))
        library(dir, "lib-json", "1.1", mapOf("lib/json/data.txt" to "1.0"), listOf("lib-new:1.0"))
        val result = attempt(
            dir, "dev.sample.A1FeatureTest", Aim.Forced("dependency-added"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-json" to "1.0"),
                other, first, javaTest("A1FeatureTest", "assertNull(getClass().getResource(\"/feature.txt\"));"), classOrderByName,
            ),
            buildScript = bumpBuild("testImplementation(libs.lib.json)"),
        ) { bump(it, "lib-json" to "1.1") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a build-script edit that leaves the test task's inputs as
    // recorded is judged by the classpath, and a file the build copies onto the test classpath is
    // compared by content. The same library is a test dependency through the catalog and, pinned
    // apart, a fixture configuration whose jar's data the build copies into the test resources: the
    // edit bumps only the fixture's pin, so only the copy moves.
    @Test
    fun `a fixture configuration's pin bumped in the build script runs the test that reads its copy`(@TempDir dir: File) {
        library(dir, "lib-json", "1.0", mapOf("lib/json/data.txt" to "1.0"))
        library(dir, "lib-json", "1.1", mapOf("lib/json/data.txt" to "1.1"))
        val build = bumpBuild(
            """
            testImplementation(libs.lib.json)
            fixtureLibs("dev.lib:lib-json:1.0")
            """,
            extra = """
            tasks.processTestResources {
                val fixtures: FileCollection = fixtureLibs
                from({ zipTree(fixtures.singleFile) }) {
                    include("lib/json/data.txt")
                    into("fixture")
                }
            }
            """,
        ).replaceFirst("dependencies {\n", "val fixtureLibs by configurations.creating\ndependencies {\n")
        val result = attempt(
            dir, "dev.sample.A1FixtureTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-json" to "1.0"),
                other, first, javaTest("A1FixtureTest", "assertEquals(\"1.0\", text(\"fixture/lib/json/data.txt\"));"), classOrderByName,
            ),
            buildScript = build,
        ) {
            val script = File(it, "build.gradle.kts")
            script.writeText(script.readText().replace("fixtureLibs(\"dev.lib:lib-json:1.0\")", "fixtureLibs(\"dev.lib:lib-json:1.1\")"))
        }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a catalog under `gradle/` is judged by its effect on the test
    // task, whose JVM arguments are compared whatever supplies them. The build appends the bumped
    // library to the boot class path through an argument provider, by a path relative to the
    // project that holds its version, so the bump changes the arguments.
    @Test
    fun `a bumped jar an argument provider appends to the boot class path runs every test as a changed input`(@TempDir dir: File) {
        library(dir, "lib-agent", "1.0", mapOf("agent/data.txt" to "1.0"))
        library(dir, "lib-agent", "1.1", mapOf("agent/data.txt" to "1.1"))
        val build = bumpBuild(
            """
            testRuntimeOnly(libs.lib.agent)
            bootLib(libs.lib.agent)
            """,
            extra = """
            tasks.test {
                val boot: FileCollection = bootLib
                val base = projectDir
                jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Xbootclasspath/a:" + boot.singleFile.relativeTo(base).path) })
            }
            """,
        ).replaceFirst("dependencies {\n", "val bootLib by configurations.creating\ndependencies {\n")
        val result = attempt(
            dir, "dev.sample.A1BootTest", Aim.Forced("build-edit-inputs-changed"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-agent" to "1.0"),
                other, first,
                javaTest("A1BootTest", "assertEquals(\"1.0\", new String(ClassLoader.getSystemResourceAsStream(\"agent/data.txt\").readAllBytes(), StandardCharsets.UTF_8).trim());"),
                classOrderByName,
            ),
            buildScript = build,
        ) { bump(it, "lib-agent" to "1.1") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** Deletes the map's record of what the test task ran its tests with, as a map an older capture wrote lacks it. */
    private fun dropTestInputsRecord(dir: File) {
        val map = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        check(File(map, "test-inputs.tsv").delete()) { "the capture recorded no test inputs" }
    }

    // Track: code reading. Boundary: on a map with no record of the test task's inputs, a bump is
    // judged by its text, and every bumped coordinate must be a module of this task's classpath,
    // before or now. The library the catalog bumps is only a fixture configuration's, whose jar's
    // data the build copies into the test resources: no compared classpath holds it.
    @Test
    fun `a bump of a library only a fixture configuration resolves runs every test`(@TempDir dir: File) {
        library(dir, "lib-json", "1.0", mapOf("lib/json/data.txt" to "1.0"))
        library(dir, "lib-json", "1.1", mapOf("lib/json/data.txt" to "1.1"))
        val build = bumpBuild(
            "fixtureLibs(libs.lib.json)",
            extra = """
            tasks.processTestResources {
                val fixtures: FileCollection = fixtureLibs
                from({ zipTree(fixtures.singleFile) }) {
                    include("lib/json/data.txt")
                    into("fixture")
                }
            }
            """,
        ).replaceFirst("dependencies {\n", "val fixtureLibs by configurations.creating\ndependencies {\n")
        val result = attempt(
            dir, "dev.sample.A1FixtureTest", Aim.Forced("dependency-unlocated"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-json" to "1.0"),
                other, first, javaTest("A1FixtureTest", "assertEquals(\"1.0\", text(\"fixture/lib/json/data.txt\"));"), classOrderByName,
            ),
            buildScript = build,
        ) {
            dropTestInputsRecord(it)
            bump(it, "lib-json" to "1.1")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: on a map with no record of the test task's inputs, a bump is
    // judged by its text, and a bumped jar acts before anything is recorded when the test JVM's
    // arguments name it, by its absolute path or by its file name anywhere in one. The build
    // appends the library to the boot class path through an argument provider, by a path relative
    // to the project, where the boot loader answers first.
    @Test
    fun `a bumped jar an argument provider appends to the boot class path runs every test`(@TempDir dir: File) {
        library(dir, "lib-agent", "1.0", mapOf("agent/data.txt" to "1.0"))
        library(dir, "lib-agent", "1.1", mapOf("agent/data.txt" to "1.1"))
        val build = bumpBuild(
            """
            testRuntimeOnly(libs.lib.agent)
            bootLib(libs.lib.agent)
            """,
            extra = """
            tasks.test {
                val boot: FileCollection = bootLib
                val base = projectDir
                jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Xbootclasspath/a:" + boot.singleFile.relativeTo(base).path) })
            }
            """,
        ).replaceFirst("dependencies {\n", "val bootLib by configurations.creating\ndependencies {\n")
        val result = attempt(
            dir, "dev.sample.A1BootTest", Aim.Forced("dependency-in-jvm-arguments"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-agent" to "1.0"),
                other, first,
                javaTest("A1BootTest", "assertEquals(\"1.0\", new String(ClassLoader.getSystemResourceAsStream(\"agent/data.txt\").readAllBytes(), StandardCharsets.UTF_8).trim());"),
                classOrderByName,
            ),
            buildScript = build,
        ) {
            dropTestInputsRecord(it)
            bump(it, "lib-agent" to "1.1")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the classpath record is two files, the entries and each
    // module's directories; a record missing either reads as none, which forces. A map whose
    // directory table is gone keeps its entry table, from which the order and modules could
    // still be told.
    @Test
    fun `a map that kept its classpath entries but lost their directory table runs every test`(@TempDir dir: File) {
        library(dir, "lib-json", "1.0", mapOf("lib/json/data.txt" to "1.0"))
        library(dir, "lib-json", "1.1", mapOf("lib/json/data.txt" to "1.1"))
        val result = attempt(
            dir, "dev.sample.A1JsonTest", Aim.Forced("classpath-unrecorded"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-json" to "1.0"),
                other, first, javaTest("A1JsonTest", "assertEquals(\"1.0\", text(\"lib/json/data.txt\"));"), classOrderByName,
            ),
            buildScript = bumpBuild("testImplementation(libs.lib.json)"),
        ) {
            val map = File(it, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
            check(File(map, "classpath.tsv").isFile) { "the capture recorded no classpath" }
            check(File(map, "classpath-dirs.tsv").delete()) { "the capture recorded no classpath directories" }
            bump(it, "lib-json" to "1.1")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a catalog version key read as a value anywhere the build is
    // configured keeps the catalog a path coverage cannot see; the search knows the type-safe
    // accessor and a `findVersion` of the literal key. The build reads the key through the catalog
    // API by name and hands the version to the tests in an environment value.
    @Test
    fun `a version key the build looks up through the catalog API forces the run`(@TempDir dir: File) {
        library(dir, "lib-json", "1.0", mapOf("lib/json/data.txt" to "1.0"))
        library(dir, "lib-json", "1.1", mapOf("lib/json/data.txt" to "1.1"))
        val versions = "[versions]\nlib-json = \"%s\"\n\n[libraries]\nlib-json = { module = \"dev.lib:lib-json\", version.ref = \"lib-json\" }\n"
        val build = bumpBuild(
            "testImplementation(libs.lib.json)",
            extra = """
            tasks.test {
                environment("JSON_VERSION", versionCatalogs.find("libs").get().findVersion("lib-json").get().requiredVersion)
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1VersionTest", Aim.Forced("unmappable-paths"),
            listOf(
                "gradle/libs.versions.toml" to versions.format("1.0"),
                other, first, javaTest("A1VersionTest", "assertEquals(\"1.0\", System.getenv(\"JSON_VERSION\"));"), classOrderByName,
            ),
            buildScript = build,
        ) { File(it, "gradle/libs.versions.toml").writeText(versions.format("1.1")) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: an accepted build file leaves the change set, and only the
    // tests that read it as a file run for it; a copy the build makes of it onto the test
    // classpath is a generated classpath file of its own, compared by content. The test reads the
    // catalog's copy and asserts the version it held.
    @Test
    fun `a copy of the bumped catalog on the test classpath runs the test that reads it`(@TempDir dir: File) {
        library(dir, "lib-json", "1.0", mapOf("lib/json/data.txt" to "1.0"))
        library(dir, "lib-json", "1.1", mapOf("lib/json/data.txt" to "1.1"))
        val result = attempt(
            dir, "dev.sample.A1CatalogTest", Aim.Row("shares-jvm-moved-classpath-file"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-json" to "1.0"),
                other, first,
                javaTest("A1CatalogTest", "assertTrue(text(\"libs.versions.toml\").contains(\"version = \\\"1.0\\\"\"));"),
                classOrderByName,
            ),
            buildScript = bumpBuild(
                "testImplementation(libs.lib.json)",
                extra = "tasks.processTestResources { from(\"gradle/libs.versions.toml\") }",
            ),
        ) { bump(it, "lib-json" to "1.1") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a JVM's window for a moved module opens at its first touch of
    // the jar, or at its first lookup of an absent name in a directory the bump changed; a resource
    // miss always stands. The test probes a resource in a subdirectory the old version does not
    // have and the new one adds, and reaches the jar by nothing else.
    @Test
    fun `a resource a test looked for in a directory the bump adds runs that test`(@TempDir dir: File) {
        library(dir, "lib-json", "1.0", mapOf("lib/json/data.txt" to "1.0"))
        library(dir, "lib-json", "1.1", mapOf("lib/json/data.txt" to "1.0", "lib/json/v2/marker.txt" to "v2"))
        val result = attempt(
            dir, "dev.sample.A1ProbeTest", Aim.Row("shares-jvm-changed-jar"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-json" to "1.0"),
                other, first, javaTest("A1ProbeTest", "assertNull(getClass().getResource(\"/lib/json/v2/marker.txt\"));"), classOrderByName,
            ),
            buildScript = bumpBuild("testImplementation(libs.lib.json)"),
        ) { bump(it, "lib-json" to "1.1") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a class looked up in a bumped jar and found in a later one is
    // no miss, since the later jar answered it; what stands for that test is the shadow rule, which
    // forces when the bumped jar now holds a class a later entry holds too. The test asks for the
    // class file's location, which a later library answers before the bump.
    @Test
    fun `a class a later library answered that the bump adds to an earlier one runs every test`(@TempDir dir: File) {
        library(dir, "lib-math", "1.0", mapOf("lib/math/data.txt" to "1.0"))
        library(dir, "lib-math", "1.1", mapOf("lib/math/data.txt" to "1.0", "lib/math/Fast.class" to "math"))
        library(dir, "lib-other", "1.0", mapOf("lib/math/Fast.class" to "other"))
        val result = attempt(
            dir, "dev.sample.A1WhereTest", Aim.Forced("dependency-shadows"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-math" to "1.0", "lib-other" to "1.0"),
                other, first,
                javaTest("A1WhereTest", "assertTrue(getClass().getResource(\"/lib/math/Fast.class\").toString().contains(\"lib-other\"));"),
                classOrderByName,
            ),
            buildScript = bumpBuild("testImplementation(libs.lib.math)\ntestImplementation(libs.lib.other)"),
        ) { bump(it, "lib-math" to "1.1", "lib-other" to "1.0") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** A1FixtureTest: passes while the file at [path], relative to the project, holds "1". */
    private fun pathReader(path: String) = javaTest(
        "A1FixtureTest",
        "assertEquals(\"1\", new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(\"$path\")), StandardCharsets.UTF_8).trim());",
    )

    private fun editBuild(dir: File, from: String, to: String) {
        val script = File(dir, "build.gradle.kts")
        check(from in script.readText()) { "the build script holds no $from" }
        script.writeText(script.readText().replace(from, to))
    }

    // Track: code reading. Boundary: a task the test task depends on that runs actions but declares
    // no outputs stands for code no record shows, found by walking the task graph through tasks that
    // run nothing of their own. The test task depends on a lifecycle task, which depends on a task
    // that writes a file beneath the build directory without declaring it.
    @Test
    fun `a task without outputs behind a lifecycle task runs every test when its action changes`(@TempDir dir: File) {
        val build = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            """
            val seed = tasks.register("seed") {
                val seeded = layout.buildDirectory.file("seed/value.txt")
                doLast { seeded.get().asFile.apply { parentFile.mkdirs() }.writeText("1") }
            }
            val prepare = tasks.register("prepare") { dependsOn(seed) }
            tasks.test { useJUnitPlatform(); dependsOn(prepare) }
            """.trimIndent(),
        )
        val result = attempt(
            dir, "dev.sample.A1FixtureTest", Aim.Forced("build-edit-task-actions"),
            listOf(other, first, pathReader("build/seed/value.txt"), classOrderByName),
            buildScript = build,
        ) { editBuild(it, "writeText(\"1\")", "writeText(\"2\")") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the files a task the test task depends on writes off its
    // classpath are compared by content, a directory output by each file in it. The task declares
    // a directory, reached through a lifecycle task, and the test reads a file two levels into it.
    @Test
    fun `a file inside a directory a task behind a lifecycle task writes runs every test when the build changes it`(@TempDir dir: File) {
        val build = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            """
            val fixtures = tasks.register("fixtures") {
                val out = layout.buildDirectory.dir("fixtures")
                outputs.dir(out)
                doLast { out.get().file("deep/er/value.txt").asFile.apply { parentFile.mkdirs() }.writeText("1") }
            }
            val prepare = tasks.register("prepare") { dependsOn(fixtures) }
            tasks.test { useJUnitPlatform(); dependsOn(prepare) }
            """.trimIndent(),
        )
        val result = attempt(
            dir, "dev.sample.A1FixtureTest", Aim.Forced("build-edit-dependency-outputs"),
            listOf(other, first, pathReader("build/fixtures/deep/er/value.txt"), classOrderByName),
            buildScript = build,
        ) { editBuild(it, "writeText(\"1\")", "writeText(\"2\")") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: the test task's working directory is compared as a setting of
    // its own, apart from the environment fingerprint, which does not hold it. `gradle.properties`
    // names the directory, and the test reads a file relative to where it runs: both directories'
    // files are tracked and unchanged, so only the setting moves.
    @Test
    fun `a working directory gradle properties moves runs every test`(@TempDir dir: File) {
        val build = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            "tasks.test { useJUnitPlatform(); workingDir = file(providers.gradleProperty(\"fixtureDir\").get()) }",
        )
        val result = attempt(
            dir, "dev.sample.A1FixtureTest", Aim.Forced("build-edit-inputs-changed"),
            listOf(
                "gradle.properties" to "fixtureDir=fixtures/a\n", "fixtures/a/value.txt" to "1", "fixtures/b/value.txt" to "2",
                other, first, pathReader("value.txt"), classOrderByName,
            ),
            buildScript = build,
        ) { File(it, "gradle.properties").writeText("fixtureDir=fixtures/b\n") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: without `narrowDependencies`, a build edit is narrowed only on
    // the map's record of what the test task ran its tests with; a map without that record (one
    // captured before it was kept) leaves the edit nothing to compare. The build writes a file
    // while it is configured, which the test reads by path, and the edit changes it.
    @Test
    fun `a build edit on a map without its test-task record runs every test`(@TempDir dir: File) {
        val build = minimalBuild + "\nfile(\"build/conf\").mkdirs(); file(\"build/conf/value.txt\").writeText(\"1\")\n"
        val result = attempt(
            dir, "dev.sample.A1FixtureTest", Aim.Forced("build-edit-inputs-unrecorded"),
            listOf(other, first, pathReader("build/conf/value.txt"), classOrderByName),
            buildScript = build,
        ) {
            val map = File(it, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
            check(File(map, "test-inputs.tsv").delete()) { "the capture recorded no test inputs" }
            editBuild(it, "writeText(\"1\")", "writeText(\"2\")")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** The root's tests over a library `lib`, whose own script is [script]; the version is the root's `gradle.properties`. */
    private val overLib = minimalBuild + "\ndependencies { implementation(project(\":lib\")) }\n"

    private fun lib(script: String) = listOf(
        "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"lib\")\n",
        "lib/build.gradle.kts" to "plugins { `java-library` }\n" + script.trimIndent() + "\n",
        "lib/src/main/java/dev/lib/Lib.java" to "package dev.lib;\npublic class Lib {}",
    )

    // Track: code reading. Boundary: a sibling's jar a version bump renames is compared with the
    // recorded one entry by entry, by each entry's path inside the jar. The jar here holds an entry
    // named for the version, so the bump makes one entry new and another gone, and no row pairs them.
    @Test
    fun `a version bump that renames an entry inside the renamed sibling jar runs every test`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1FixtureTest", Aim.Forced("classpath-files-changed"),
            lib("tasks.jar { from(\"notes.txt\") { val named = \"lib-\" + version + \".txt\"; rename { named } } }") + listOf(
                "gradle.properties" to "version=1.2\n", "lib/notes.txt" to "1", other, first,
                javaTest("A1FixtureTest", "org.junit.jupiter.api.Assertions.assertNotNull(getClass().getResource(\"/lib-1.2.txt\"));"),
                classOrderByName,
            ),
            buildScript = overLib,
        ) { File(it, "gradle.properties").writeText("version=1.3\n") }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a module's own `gradle.properties` is judged by its effect on what
    // the test task runs its tests with, which does not hold the file itself. The root's test reads the
    // sibling's file by a path built at run time, and the edit moves nothing else.
    @Test
    fun `a sibling's gradle properties a test reads by path runs that test`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1FixtureTest", Aim.Row("shares-jvm-moved-classpath-file"),
            lib("") + listOf(
                "lib/gradle.properties" to "POM_NAME=one\n", other, first,
                javaTest(
                    "A1FixtureTest",
                    "assertEquals(\"POM_NAME=one\", new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(" +
                        "new StringBuilder(\"seitreporp.eldarg/bil\").reverse().toString())), StandardCharsets.UTF_8).trim());",
                ),
                classOrderByName,
            ),
            buildScript = overLib,
        ) { File(it, "lib/gradle.properties").writeText("POM_NAME=two\n") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: a version bump that renames a sibling's jar moves no resource and
    // leaves every tracked source as it was, while a class the sibling generates from its version now
    // answers another one. No changed path names that class: only its bytes say it moved.
    @Test
    fun `a version bump that changes a class the renamed sibling generates runs the test on it`(@TempDir dir: File) {
        val generating = """
            val generate = tasks.register("generate") {
                val named = version.toString()
                val out = layout.buildDirectory.dir("generated/version")
                inputs.property("version", named)
                outputs.dir(out)
                doLast {
                    val text = "package dev.lib;\npublic class Version { public static String name() { return \"" + named + "\"; } }"
                    out.get().file("dev/lib/Version.java").asFile.apply { parentFile.mkdirs() }.writeText(text)
                }
            }
            sourceSets.main { java.srcDir(generate) }
        """
        val result = attempt(
            dir, "dev.sample.A1FixtureTest", Aim.Row("changed-bytes"),
            lib(generating) + listOf(
                "gradle.properties" to "version=1.2\n", other, first,
                javaTest("A1FixtureTest", "assertEquals(\"1.2\", dev.lib.Version.name());"),
                classOrderByName,
            ),
            buildScript = overLib,
        ) { File(it, "gradle.properties").writeText("version=1.3\n") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    // Track: code reading. Boundary: the refusal over an argument that names a bumped jar reads the whole
    // argument and prints only what it is. Here an option's value holds the jar's path beside other text.
    @Test
    fun `a bumped jar an option's value holds beside other text runs every test`(@TempDir dir: File) {
        library(dir, "lib-agent", "1.0", mapOf("agent/data.txt" to "1.0"))
        library(dir, "lib-agent", "1.1", mapOf("agent/data.txt" to "1.1"))
        val build = bumpBuild(
            "testRuntimeOnly(libs.lib.agent)",
            extra = """
            tasks.test {
                val jars: FileCollection = classpath
                jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-XX:OnOutOfMemoryError=echo key=value;" + jars.files.single { "lib-agent" in it.name }.path) })
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1BootTest", Aim.Forced("dependency-in-jvm-arguments"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-agent" to "1.0"),
                other, first,
                javaTest(
                    "A1BootTest",
                    "try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream().filter(a -> a.contains(\"key=value\")).findFirst().get().split(\";\")[1])) { " +
                        "assertEquals(\"1.0\", new String(z.getInputStream(z.getEntry(\"agent/data.txt\")).readAllBytes(), StandardCharsets.UTF_8).trim()); }",
                ),
                classOrderByName,
            ),
            buildScript = build,
        ) {
            dropTestInputsRecord(it)
            bump(it, "lib-agent" to "1.1")
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: a jar is recorded as reached once per JVM, before it is marked reached.
    // The first test to reach it does so where its stack overflows, and the target reads it afterwards.
    @Test
    fun `a jar first reached where the stack overflowed runs the later test that reads it when it is bumped`(@TempDir dir: File) {
        library(dir, "lib-json", "1.0", mapOf("lib/json/data.txt" to "1.0"))
        library(dir, "lib-json", "1.1", mapOf("lib/json/data.txt" to "1.1"))
        val result = attempt(
            dir, "dev.sample.A3JsonTest", Aim.Row("shares-jvm-changed-jar"),
            listOf(
                "gradle/libs.versions.toml" to catalog("lib-json" to "1.0"),
                other, first,
                "src/test/java/dev/sample/A2OverflowTest.java" to """
                    package dev.sample;
                    import org.junit.jupiter.api.Test;
                    class A2OverflowTest {
                        static int down() {
                            try { return down(); }
                            catch (StackOverflowError e) {
                                try (java.io.InputStream in = ClassLoader.getSystemResourceAsStream("lib/json/data.txt")) { return in.read(); }
                                catch (java.io.IOException io) { throw new java.io.UncheckedIOException(io); }
                            }
                        }
                        @Test void reads() { down(); }
                    }
                """.trimIndent(),
                javaTest("A3JsonTest", "assertEquals(\"1.0\", text(\"lib/json/data.txt\"));"),
                classOrderByName,
            ),
            buildScript = bumpBuild("testImplementation(libs.lib.json)"),
        ) { bump(it, "lib-json" to "1.1") }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }
}
