package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.gradle.change.DependencyRule.Verdict
import io.github.zeuspizza.yoriwake.gradle.change.ModulePath.Libraries
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DependencyRuleTest {

    @TempDir
    lateinit var root: File

    @TempDir
    lateinit var mapDir: File

    private val catalog = """
        [versions]
        lib-json = "1.0"
        kotlin = "2.0.0"

        [libraries]
        lib-json = { module = "dev.lib:lib-json", version.ref = "lib-json" }
        lib-math = { module = "dev.lib:lib-math", version = "1.0" }
        lib-agent = { module = "dev.lib:lib-agent", version = "1.0" }

        [plugins]
        kotlin = { id = "org.jetbrains.kotlin.jvm", version.ref = "kotlin" }
    """.trimIndent()

    private val script = """
        dependencies {
            implementation(libs.lib.json)
            implementation("dev.lib:lib-math:1.0")
            agent("dev.lib:lib-agent:1.0")
        }
    """.trimIndent()

    private fun git(vararg arguments: String) {
        val process = ProcessBuilder(listOf("git") + arguments).directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().decodeToString()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")}: $output" }
    }

    private fun write(path: String, text: String) = File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    private fun jar(path: String, vararg entries: String): File {
        val file = File(root, path).apply { parentFile.mkdirs() }
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { zip.putNextEntry(ZipEntry(it)); zip.write(path.toByteArray()); zip.closeEntry() }
        }
        return file
    }

    private lateinit var jsonOld: File
    private lateinit var jsonNew: File
    private lateinit var math: File
    private lateinit var own: File

    @BeforeEach
    fun repository() {
        git("init", "-q")
        git("config", "user.email", "t@example.com")
        git("config", "user.name", "t")
        git("config", "commit.gpgsign", "false")
        write("gradle/libs.versions.toml", catalog)
        write("app/build.gradle.kts", script)
        write("settings.gradle.kts", "include(\"app\")\n")
        git("add", "-A")
        git("commit", "-q", "-m", "base")
        jsonOld = jar("repo/lib-json-1.0.jar", "lib/json/Json.class")
        jsonNew = jar("repo/lib-json-1.1.jar", "lib/json/Json.class", "lib/json/Extra.class")
        math = jar("repo/lib-math-1.0.jar", "lib/math/Add.class")
        own = File(root, "app/build/classes").apply { mkdirs() }
    }

    private val identities get() = mapOf(
        jsonOld to "dev.lib:lib-json", jsonNew to "dev.lib:lib-json", math to "dev.lib:lib-math",
    )

    private fun record(vararg classpath: File, identities: Map<File, String> = this.identities) =
        ClasspathRecord.of(classpath.toList(), identities, listOf(File(root, "app/build").path), root, emptyMap())

    private fun recordInMap(record: ClasspathRecord.Record) =
        ClasspathRecord.write(File(mapDir, ClasspathRecord.FILE), File(mapDir, ClasspathRecord.DIRS_FILE), record)

    private fun decide(
        paths: List<String>,
        current: ClasspathRecord.Record?,
        jvmArguments: List<String>? = emptyList(),
        /** Null when the host cannot tell. */
        modulePath: Libraries? = Libraries.NONE,
        configurations: Set<String>? = setOf("implementation", "runtimeClasspath", "testRuntimeClasspath"),
        ownBuildFile: (String) -> Boolean = { it == "app/build.gradle.kts" },
        git: ChangeDetection.Runner = ChangeDetection.directRunner(root),
        narrowDependencies: Boolean = true,
        effect: (() -> DependencyRule.Effect)? = null,
        unmappable: () -> Set<String>? = { null },
        maven: DependencyRule.Maven? = null,
        effectBuildFiles: Set<String>? = null,
        moduleProperties: (String) -> Boolean = { false },
        buildDirs: List<File> = listOf(File(root, "app/build"), File(root, "lib/build")),
    ) = DependencyRule.decide(
        DependencyRule.Inputs(
            root, paths, "HEAD", mapDir,
            DependencyRule.Context(
                git = git,
                raw = { ChangeDetection.rawGit(root, it) },
                current = { current },
                jvmArguments = { jvmArguments ?: error("unreadable") },
                modulePath = { modulePath ?: error("unreadable") },
                configurations = { configurations },
                ownBuildFile = ownBuildFile,
                moduleProperties = moduleProperties,
                buildDirs = buildDirs,
                maven = maven,
                effectBuildFiles = effectBuildFiles,
                narrowDependencies = narrowDependencies,
                effect = effect,
            ),
            unmappable,
        )
    )

    private fun bumpJson() = write("gradle/libs.versions.toml", catalog.replace("lib-json = \"1.0\"", "lib-json = \"1.1\""))

    @Test
    fun `a catalog bump is accepted, naming the moved module and the directories its names changed`() {
        recordInMap(record(own, jsonOld, math))
        bumpJson()

        val verdict = assertIs<Verdict.Accepted>(decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math)))

        assertEquals(listOf("gradle/libs.versions.toml"), verdict.paths)
        assertEquals(listOf("dev.lib:lib-json"), verdict.modules)
        assertEquals(listOf("lib/json/"), verdict.directories)
        assertEquals(true, verdict.discount("repo/lib-json-1.0.jar!/lib/json/Json.class"))
        assertEquals(true, verdict.discount("repo/lib-json-1.1.jar!/lib/json/Extra.class"))
        assertEquals(true, verdict.discount(ClasspathFiles.DEPENDENCY_ORDER))
        assertEquals(false, verdict.discount("repo/lib-math-1.0.jar!/lib/math/Add.class"))
    }

    @Test
    fun `a line of the catalog the clone's own attributes leave out of a diff still counts`() {
        recordInMap(record(jsonOld, math))
        bumpJson()
        write("gradle/libs.versions.toml", File(root, "gradle/libs.versions.toml").readText() + "\n[metadata]\nhidden = \"1\"\n")
        val shown = assertIs<DependencyRule.Verdict.Unaccepted>(decide(listOf("gradle/libs.versions.toml"), record(jsonNew, math)))
        write(".git/info/attributes", "*.toml diff=short\n")
        git("config", "diff.short.textconv", "grep -v -e hidden -e metadata")

        assertEquals(shown, decide(listOf("gradle/libs.versions.toml"), record(jsonNew, math)))
        // As a file of no text, of which a diff gives no line.
        write(".git/info/attributes", "*.toml -diff\n")
        assertEquals(shown, decide(listOf("gradle/libs.versions.toml"), record(jsonNew, math)))
    }

    @Test
    fun `a change set without a build file is none of this rule's`() {
        assertEquals(Verdict.NotApplicable, decide(listOf("app/src/main/java/A.java"), null))
    }

    @Test
    fun `a key a plugin shares stays a path coverage cannot see, naming it`() {
        write("gradle/libs.versions.toml", catalog.replace("kotlin = \"2.0.0\"", "kotlin = \"2.0.1\""))

        val verdict = assertIs<Verdict.Unaccepted>(decide(listOf("gradle/libs.versions.toml"), null))
        assertContains(verdict.why, "plugin")
    }

    @Test
    fun `a version a build script reads as a value stays unaccepted, naming the script`() {
        write("app/build.gradle.kts", "$script\nval v = libs.versions.lib.json.get()\n")
        git("add", "-A")
        git("commit", "-q", "-m", "reads")
        bumpJson()

        val verdict = assertIs<Verdict.Unaccepted>(decide(listOf("gradle/libs.versions.toml"), null))
        assertContains(verdict.why, "app/build.gradle.kts")

        write("app/build.gradle.kts", "$script\nval v = versionCatalog.findVersion(\"lib-json\")\n")
        assertIs<Verdict.Unaccepted>(decide(listOf("gradle/libs.versions.toml"), null))
    }

    @Test
    fun `a library alias named in settings or a buildscript block stays unaccepted`() {
        bumpJson()
        write("settings.gradle.kts", "include(\"app\")\nval x = libs.lib.json\n")
        assertIs<Verdict.Unaccepted>(decide(listOf("gradle/libs.versions.toml"), null))

        write("settings.gradle.kts", "include(\"app\")\n")
        write("build.gradle.kts", "buildscript {\n    dependencies { classpath(libs.lib.json) }\n}\n")
        assertIs<Verdict.Unaccepted>(decide(listOf("gradle/libs.versions.toml"), null))
    }

    @Test
    fun `a map without the classpath record forces as unrecorded`() {
        bumpJson()

        val verdict = assertIs<Verdict.Forced>(decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math)))
        assertEquals(RefusalKind.CLASSPATH_UNRECORDED, verdict.kind)
    }

    @Test
    fun `a module new to the classpath forces as added`() {
        recordInMap(record(own, jsonOld))
        bumpJson()

        val verdict = assertIs<Verdict.Forced>(decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math)))
        assertEquals(RefusalKind.DEPENDENCY_ADDED, verdict.kind)
        assertContains(verdict.reason, "dev.lib:lib-math")
    }

    @Test
    fun `a changed order forces as reordered`() {
        recordInMap(record(own, jsonOld, math))
        bumpJson()

        val verdict = assertIs<Verdict.Forced>(decide(listOf("gradle/libs.versions.toml"), record(own, math, jsonNew)))
        assertEquals(RefusalKind.CLASSPATH_REORDERED, verdict.kind)
    }

    @Test
    fun `a bumped module that now holds a class a later entry also holds forces as shadowing`() {
        val shadowing = jar("repo/lib-json-1.2.jar", "lib/json/Json.class", "lib/math/Add.class")
        recordInMap(record(own, jsonOld, math))
        bumpJson()

        val verdict = assertIs<Verdict.Forced>(
            decide(listOf("gradle/libs.versions.toml"), record(own, shadowing, math, identities = identities + (shadowing to "dev.lib:lib-json")))
        )
        assertEquals(RefusalKind.DEPENDENCY_SHADOWS, verdict.kind)
    }

    @Test
    fun `a bumped coordinate no compared classpath holds forces as unlocated`() {
        recordInMap(record(own, jsonOld, math))
        write("gradle/libs.versions.toml", catalog.replace("lib-agent\", version = \"1.0\"", "lib-agent\", version = \"1.1\""))

        val verdict = assertIs<Verdict.Forced>(decide(listOf("gradle/libs.versions.toml"), record(own, jsonOld, math)))
        assertEquals(RefusalKind.DEPENDENCY_UNLOCATED, verdict.kind)
    }

    @Test
    fun `a notation bump in a configuration no classpath extends forces as unlocated`() {
        val agent = jar("repo/lib-agent-1.0.jar", "agent/A.class")
        val withAgent = identities + (agent to "dev.lib:lib-agent")
        recordInMap(record(own, jsonOld, math, agent, identities = withAgent))
        write("app/build.gradle.kts", script.replace("lib-agent:1.0", "lib-agent:1.1"))

        val verdict = assertIs<Verdict.Forced>(decide(listOf("app/build.gradle.kts"), record(own, jsonOld, math, agent, identities = withAgent)))
        assertEquals(RefusalKind.DEPENDENCY_UNLOCATED, verdict.kind)
        assertContains(verdict.reason, "`agent`")
    }

    @Test
    fun `a notation bump in a module script is accepted`() {
        val mathNew = jar("repo/lib-math-1.1.jar", "lib/math/Add.class")
        recordInMap(record(own, jsonOld, math))
        write("app/build.gradle.kts", script.replace("lib-math:1.0", "lib-math:1.1"))

        val verdict = assertIs<Verdict.Accepted>(
            decide(listOf("app/build.gradle.kts"), record(own, jsonOld, mathNew, identities = identities + (mathNew to "dev.lib:lib-math")))
        )
        assertEquals(listOf("dev.lib:lib-math"), verdict.modules)
        assertEquals(emptyList(), verdict.directories)
    }

    @Test
    fun `a bumped jar named in the test JVM's arguments forces`() {
        recordInMap(record(own, jsonOld, math))
        bumpJson()

        val verdict = assertIs<Verdict.Forced>(
            decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math), jvmArguments = listOf("-javaagent:${jsonNew.absolutePath}"))
        )
        assertEquals(RefusalKind.DEPENDENCY_IN_JVM_ARGUMENTS, verdict.kind)
    }

    private val gradleHome get() = File(root, "gradle-home")

    /** [content] in `lib/<module>/data.txt` of the jar Gradle's transform [hash] wrote as [name] at [time]. */
    private fun transformed(hash: String, name: String, module: String, content: String, time: Long = 1_000_000_000_000L): File {
        val file = File(gradleHome, "caches/8.14/transforms/$hash/transformed/$name").apply { parentFile.mkdirs() }
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("lib/$module/data.txt").apply { this.time = time })
            it.write(content.toByteArray())
            it.closeEntry()
        }
        return file
    }

    private fun recordTransformed(vararg classpath: Pair<File, String?>) = ClasspathRecord.of(
        listOf(own) + classpath.map { it.first }, classpath.mapNotNull { (file, module) -> module?.let { file to "dev.lib:$it" } }.toMap(),
        listOf(File(root, "app/build").path), root, mapOf(ClasspathFiles.GRADLE_USER_HOME to gradleHome),
    )

    private fun transformedKey(name: String) = "dependency:<gradle-user-home>/caches/8.14/transforms/*/transformed/$name"

    @Test
    fun `a transform whose parameters name the bumped jar moves that module alone`() {
        recordInMap(
            recordTransformed(transformed("a1", "lib-json-1.0.jar", "json", "1.0") to "lib-json", transformed("b1", "lib-math-1.0.jar", "math", "1.0") to "lib-math"),
        )
        bumpJson()

        val verdict = assertIs<Verdict.Accepted>(
            decide(
                listOf("gradle/libs.versions.toml"),
                recordTransformed(
                    transformed("a2", "lib-json-1.1.jar", "json", "1.1") to "lib-json",
                    transformed("b2", "lib-math-1.0.jar", "math", "1.0", time = 1_500_000_000_000L) to "lib-math",
                ),
            )
        )

        assertEquals(listOf("dev.lib:lib-json"), verdict.modules)
        assertTrue(verdict.discount(transformedKey("lib-json-1.0.jar")) && verdict.discount(transformedKey("lib-json-1.1.jar")))
        assertEquals(false, verdict.discount(transformedKey("lib-math-1.0.jar")))
    }

    @Test
    fun `a moved module does not account for another file that took its transformed jar's key`() {
        val math = transformed("b1", "math/classes.jar", "math", "1.0") to "lib-math"
        val json = transformed("a1", "classes.jar", "json", "1.0")
        val loose = transformed("c1", "classes.jar", "loose", "1.0")
        recordInMap(recordTransformed(json to "lib-json", loose to null, math))
        bumpJson()

        // lib-json's new version is no `classes.jar`, so the loose file's key loses its `#2`.
        val verdict = assertIs<Verdict.Accepted>(
            decide(
                listOf("gradle/libs.versions.toml"),
                recordTransformed(transformed("a2", "lib-json-1.1.jar", "json", "1.1") to "lib-json", loose to null, math),
            )
        )

        assertEquals(listOf("dev.lib:lib-json"), verdict.modules)
        assertEquals(false, verdict.discount(transformedKey("classes.jar")), "the loose file holds it now")
        assertTrue(verdict.discount(transformedKey("lib-json-1.1.jar")))
    }

    @Test
    fun `a bumped transformed jar whose repeated name the test JVM's arguments hold forces`() {
        val first = transformed("b1", "classes.jar", "math", "1.0") to "lib-math"
        val old = transformed("a1", "classes.jar", "json", "1.0") to "lib-json"
        recordInMap(recordTransformed(first, old))
        bumpJson()

        val verdict = assertIs<Verdict.Forced>(
            decide(
                listOf("gradle/libs.versions.toml"),
                recordTransformed(first, transformed("a2", "lib-json-1.1.jar", "json", "1.1") to "lib-json"),
                jvmArguments = listOf("-javaagent:agents/classes.jar"),
            )
        )

        assertEquals(RefusalKind.DEPENDENCY_IN_JVM_ARGUMENTS, verdict.kind)
    }

    @Test
    fun `a module that leaves with a transformed directory does not account for another entry beneath the same key`() {
        val directory = File(gradleHome, "caches/8.14/transforms/a1/transformed/lib").apply { File(this, "lib/json").mkdirs() }
        val loose = transformed("c1", "lib/x.jar", "loose", "1.0")
        val math = transformed("b1", "lib-math-1.0.jar", "math", "1.0") to "lib-math"
        recordInMap(recordTransformed(directory to "lib-json", loose to null, math))
        bumpJson()

        val verdict = assertIs<Verdict.Accepted>(decide(listOf("gradle/libs.versions.toml"), recordTransformed(loose to null, math)))

        assertTrue(verdict.discount(transformedKey("lib")))
        assertEquals(false, verdict.discount(transformedKey("lib/x.jar")))
    }

    @Test
    fun `what a transform wrote beside a bumped module's jar is not the module's to account for`() {
        val old = transformed("a1", "classes.jar", "json", "1.0")
        recordInMap(recordTransformed(old to "lib-json"))
        bumpJson()

        val verdict = assertIs<Verdict.Accepted>(
            decide(listOf("gradle/libs.versions.toml"), recordTransformed(transformed("a2", "classes.jar", "json", "1.1") to "lib-json"))
        )

        assertTrue(verdict.discount(transformedKey("classes.jar")))
        assertEquals(false, verdict.discount(transformedKey("classes.jar") + " (written beside it)"))
    }

    @Test
    fun `a module gone from the classpath passes its transformed jar's key to the next, and takes what lay beside it along`() {
        val math = transformed("b1", "classes.jar", "math", "1.0") to "lib-math"
        recordInMap(recordTransformed(transformed("a1", "classes.jar", "json", "1.0") to "lib-json", math))
        bumpJson()

        val shifted = assertIs<Verdict.Accepted>(decide(listOf("gradle/libs.versions.toml"), recordTransformed(math)))
        assertEquals(listOf("dev.lib:lib-json", "dev.lib:lib-math"), shifted.modules)
        assertTrue(shifted.discount(transformedKey("classes.jar")) && shifted.discount(transformedKey("classes.jar") + "#2"))
        assertEquals(false, shifted.discount(transformedKey("classes.jar") + " (written beside it)"), "it may be the next module's")

        recordInMap(recordTransformed(transformed("a1", "lib-json-1.0.jar", "json", "1.0") to "lib-json", math))
        val gone = assertIs<Verdict.Accepted>(decide(listOf("gradle/libs.versions.toml"), recordTransformed(math)))
        assertTrue(gone.discount(transformedKey("lib-json-1.0.jar") + " (written beside it)"))
    }

    /** A jar as [transformed]'s, with the module descriptor [declaration] compiles to at [version]. */
    private fun modular(hash: String, declaration: String, version: String): File {
        val sources = File(root, "module-$hash").apply { mkdirs() }
        File(sources, "module-info.java").writeText(declaration)
        val compiler = javax.tools.ToolProvider.getSystemJavaCompiler()
        check(compiler.run(null, null, null, "--module-version", version, "-d", sources.path, File(sources, "module-info.java").path) == 0)
        val file = File(gradleHome, "caches/8.14/transforms/$hash/transformed/lib-json.jar").apply { parentFile.mkdirs() }
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("module-info.class"))
            // Compiled for a JDK newer than any that runs this test, as a library's may be.
            it.write(File(sources, "module-info.class").readBytes().also { bytes -> bytes[7] = 99 })
            it.closeEntry()
        }
        return file
    }

    @Test
    fun `on the module path a transformed jar whose module descriptor declares something else forces, and one with another version alone does not`() {
        recordInMap(recordTransformed(modular("a1", "module lib.json { requires java.sql; }", "1.0") to "lib-json"))
        bumpJson()
        fun decideWith(jar: File, modulePath: Libraries = Libraries.NAMED) =
            decide(listOf("gradle/libs.versions.toml"), recordTransformed(jar to "lib-json"), modulePath = modulePath)

        assertEquals(listOf("dev.lib:lib-json"), assertIs<Verdict.Accepted>(decideWith(modular("a2", "module lib.json { requires java.sql; }", "1.1"))).modules)
        val verdict = assertIs<Verdict.Forced>(decideWith(modular("a3", "module lib.json { }", "1.1")))
        assertContains(verdict.reason, "module descriptor")
        assertIs<Verdict.Accepted>(decideWith(modular("a3", "module lib.json { }", "1.1"), modulePath = Libraries.NONE))
    }

    /** The verdict on a bump of `lib-json` from a jar of [old] to one of [new], each entry's name with its text. */
    private fun bumped(
        old: List<Pair<String, String>>,
        new: List<Pair<String, String>>,
        modulePath: Libraries? = Libraries.ANY,
        newName: String = "lib-json-1.1.jar",
        recorded: (ClasspathRecord.Record) -> ClasspathRecord.Record = { it },
    ): Verdict {
        fun jar(name: String, entries: List<Pair<String, String>>) = File(root, "repo/$name").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                entries.forEach { (entry, text) -> zip.putNextEntry(ZipEntry(entry)); zip.write(text.toByteArray()); zip.closeEntry() }
            }
        }
        val before = jar("lib-json-1.0.jar", old)
        recordInMap(recorded(record(own, before, math)))
        val after = jar(newName, new)
        bumpJson()
        return decide(
            listOf("gradle/libs.versions.toml"),
            record(own, after, math, identities = mapOf(after to "dev.lib:lib-json", math to "dev.lib:lib-math")), modulePath = modulePath,
        )
    }

    private val jsonClass = "lib/json/Json.class" to "json"

    /** An entry that reads as a module descriptor, whose bytes are compared where they do not parse. */
    private val descriptor = "module-info.class" to "a descriptor"

    private fun manifest(vararg lines: String) = "META-INF/MANIFEST.MF" to (listOf("Manifest-Version: 1.0") + lines).joinToString("\n", postfix = "\n\n")

    /** [names] as entries that mark a jar multi-release, with [jsonClass]. */
    private fun multiRelease(vararg names: String) =
        listOf("META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nMulti-Release: true\n\n", jsonClass) + names.map { it to it }

    @Test
    fun `on the module path a bumped automatic module forces on another name or service, and on the class path never does`() {
        val service = "META-INF/services/java.util.spi.ToolProvider"
        fun named(name: String) = "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nAutomatic-Module-Name: $name\n\n"
        val changes = mapOf(
            "a service file's provider" to (listOf(jsonClass, service to "lib.json.A") to listOf(jsonClass, service to "lib.json.B")),
            "a new service file" to (listOf(jsonClass) to listOf(jsonClass, service to "lib.json.A")),
            "the name its manifest gives it" to (listOf(named("lib.json"), jsonClass) to listOf(named("lib.json2"), jsonClass)),
        )
        for ((what, change) in changes) {
            val (old, new) = change
            val verdict = assertIs<Verdict.Forced>(bumped(old, new), what)
            assertEquals(RefusalKind.DEPENDENCY_ADDED, verdict.kind, what)
            assertContains(verdict.reason, "dev.lib:lib-json changed its module descriptor", message = what)
            assertIs<Verdict.Forced>(bumped(old, new, modulePath = null), "$what, a module path that cannot be told")
            assertIs<Verdict.Accepted>(bumped(old, new, modulePath = Libraries.NONE), what)
        }
        assertIs<Verdict.Forced>(bumped(listOf(jsonClass), listOf(jsonClass), newName = "lib-json2-1.1.jar"), "the name its file name gives it")
        assertIs<Verdict.Accepted>(bumped(listOf(jsonClass), listOf(jsonClass), newName = "lib-json-1.1-jre.jar"), "a version alone")
        assertIs<Verdict.Accepted>(
            bumped(listOf(jsonClass, service to "# one\nlib.json.A\n"), listOf(jsonClass, service to "lib.json.A # two")), "a comment alone",
        )
    }

    @Test
    fun `on the module path a library that gains a package forces, and one that gains a directory without classes or loses a package does not`() {
        val gained = "lib/fast/Fast.class" to "fast"
        val verdict = assertIs<Verdict.Forced>(bumped(listOf(jsonClass), listOf(jsonClass, gained)))
        assertEquals(RefusalKind.DEPENDENCY_ADDED, verdict.kind)
        assertContains(verdict.reason, "adds the package lib.fast")
        assertIs<Verdict.Accepted>(bumped(listOf(jsonClass), listOf(jsonClass, gained), modulePath = Libraries.NONE))

        // A directory the old jar held, with other directories or a resource in it and no class.
        assertContains(assertIs<Verdict.Forced>(bumped(listOf(jsonClass), listOf(jsonClass, "lib/Top.class" to "top"))).reason, "adds the package lib,")
        val resource = "lib/fast/data.txt" to "data"
        assertIs<Verdict.Forced>(bumped(listOf(jsonClass, resource), listOf(jsonClass, resource, gained)))
        assertContains(
            assertIs<Verdict.Forced>(bumped(multiRelease(), multiRelease("META-INF/versions/11/lib/fast/Fast.class"))).reason, "adds the package lib.fast",
        )

        assertIs<Verdict.Accepted>(bumped(listOf(jsonClass), listOf(jsonClass, resource)))
        assertIs<Verdict.Accepted>(bumped(listOf(jsonClass, gained), listOf(jsonClass)))
        assertIs<Verdict.Accepted>(bumped(listOf(jsonClass), listOf(jsonClass, "META-INF/tools/T.class" to "t")))
    }

    @Test
    fun `on the module path a library that declares its module gains a package with any file, and one with another module's name does not`() {
        val resource = "lib/fast/data.txt" to "data"
        // The JDK then looks for the package's classes in this module alone, where a later jar held them.
        assertContains(
            assertIs<Verdict.Forced>(bumped(listOf(descriptor, jsonClass), listOf(descriptor, jsonClass, resource))).reason, "adds the package lib.fast",
        )
        assertContains(
            assertIs<Verdict.Forced>(bumped(listOf(descriptor, jsonClass), listOf(descriptor, jsonClass, "lib/data.txt" to "data"))).reason,
            "adds the package lib,",
        )
        val versioned = multiRelease("META-INF/versions/9/module-info.class")
        assertIs<Verdict.Forced>(bumped(versioned, versioned + resource))
        assertIs<Verdict.Accepted>(bumped(versioned, versioned + ("META-INF/services/lib.Service" to "lib.json.A")), "its descriptor names its services")
    }

    @Test
    fun `where the module path holds only libraries that name their module, any other narrows, and one that starts to name it forces`() {
        val named = manifest("Automatic-Module-Name: lib.json")
        val gained = "lib/fast/Fast.class" to "fast"
        val inferred = Libraries.NAMED

        assertIs<Verdict.Accepted>(bumped(listOf(manifest(), jsonClass), listOf(manifest(), jsonClass, gained), modulePath = inferred))
        assertIs<Verdict.Forced>(bumped(listOf(named, jsonClass), listOf(named, jsonClass, gained), modulePath = inferred))
        assertIs<Verdict.Forced>(bumped(listOf(descriptor, jsonClass), listOf(descriptor, jsonClass, gained), modulePath = inferred))
        // The name its file name gave it already, which put it nowhere.
        assertIs<Verdict.Forced>(bumped(listOf(manifest(), jsonClass), listOf(named, jsonClass), modulePath = inferred))
        assertIs<Verdict.Forced>(bumped(listOf(named, jsonClass), listOf(manifest(), jsonClass), modulePath = inferred))
    }

    @Test
    fun `a module gone from the module path forces, and one gone from the class path does not`() {
        val named = jar("repo/lib-math-1.0.jar", "lib/math/Add.class", "module-info.class")
        recordInMap(record(own, jsonOld, named))
        bumpJson()
        fun without(modulePath: Libraries) = decide(listOf("gradle/libs.versions.toml"), record(own, jsonOld), modulePath = modulePath)

        for (modulePath in listOf(Libraries.NAMED, Libraries.ANY)) {
            assertContains(assertIs<Verdict.Forced>(without(modulePath)).reason, "takes dev.lib:lib-math off this task's module path")
        }
        assertEquals(listOf("dev.lib:lib-math"), assertIs<Verdict.Accepted>(without(Libraries.NONE)).modules)

        jar("repo/lib-math-1.0.jar", "lib/math/Add.class")
        recordInMap(record(own, jsonOld, named))
        assertIs<Verdict.Accepted>(without(Libraries.NAMED))
    }

    @Test
    fun `a class that moves between a multi-release jar's versions and its base names its directory`() {
        fun directories(old: String, new: String) =
            assertIs<Verdict.Accepted>(bumped(multiRelease(old), multiRelease(new), modulePath = Libraries.NONE)).directories
        val plain = "lib/json/Extra.class"

        // Java 17 finds the class in the one jar and not in the other.
        assertTrue("lib/json/" in directories("META-INF/versions/21/$plain", plain))
        assertTrue("lib/json/" in directories(plain, "META-INF/versions/21/$plain"))
        assertTrue("lib/json/" in directories("META-INF/versions/21/$plain", "META-INF/versions/17/$plain"))
        assertTrue("/" in directories("META-INF/versions/21/extra.txt", "META-INF/versions/17/extra.txt"))
        assertTrue("lib/json/" in directories("META-INF/versions/21/lib/json/", "lib/json/"), "its entry alone")
        assertTrue("lib/json/" in directories("META-INF/versions/21/lib/json/", "META-INF/versions/17/lib/json/"), "its entry alone")
        assertEquals(false, "lib/json/" in directories("META-INF/versions/21/$plain", "META-INF/versions/21/$plain"))
        assertEquals(false, "lib/json/" in directories("META-INF/versions/8/$plain", "META-INF/versions/7/$plain"), "no JDK reads these")
    }

    @Test
    fun `a versioned copy of what a multi-release jar's base holds names no plain directory`() {
        val json = jsonClass.first
        val base = multiRelease("lib/", "lib/json/")
        val copies = multiRelease("lib/", "lib/json/", "META-INF/versions/9/lib/json/", "META-INF/versions/9/$json", "META-INF/versions/21/$json")

        for ((old, new) in listOf(base to copies, copies to base)) {
            assertEquals(
                emptyList(),
                assertIs<Verdict.Accepted>(bumped(old, new, modulePath = Libraries.ANY)).directories.filter { it.startsWith("lib/") || it == "/" },
            )
        }
    }

    @Test
    fun `on the module path a package an older JDK finds now is added, and one only a newer JDK finds now is not`() {
        fun fast(version: Int) = (if (version == 0) "" else "META-INF/versions/$version/") + "lib/fast/Fast.class"

        for ((old, new) in listOf(21 to 0, 21 to 17)) {
            val verdict = assertIs<Verdict.Forced>(bumped(multiRelease(fast(old)), multiRelease(fast(new))), "$old to $new")
            assertContains(verdict.reason, "adds the package lib.fast")
        }
        assertIs<Verdict.Accepted>(bumped(multiRelease(fast(17)), multiRelease(fast(21))))
    }

    @Test
    fun `on the module path a library whose descriptor only a newer JDK finds gains a package with a class or any file`() {
        val versioned = multiRelease("META-INF/versions/11/module-info.class")
        for (gained in listOf("lib/fast/data.txt", "lib/fast/Fast.class")) {
            assertContains(assertIs<Verdict.Forced>(bumped(versioned, versioned + (gained to "x")), gained).reason, "adds the package lib.fast")
        }
        // A file its package held for a newer JDK already; an older one takes the class alone for a package.
        val data = versioned + ("lib/fast/data.txt" to "data")
        assertIs<Verdict.Forced>(bumped(data, data + ("lib/fast/Fast.class" to "x")))
        assertIs<Verdict.Accepted>(bumped(data, data + ("lib/fast/more.txt" to "x")))
    }

    @Test
    fun `where Gradle infers the module path, a library that names its module forces when its manifest moves to or from the start of the jar`() {
        val named = manifest("Automatic-Module-Name: lib.json")

        assertIs<Verdict.Forced>(bumped(listOf(jsonClass, named), listOf(named, jsonClass), modulePath = Libraries.NAMED))
        assertIs<Verdict.Forced>(bumped(listOf(named, jsonClass), listOf(jsonClass, named), modulePath = Libraries.NAMED))
        assertIs<Verdict.Accepted>(bumped(listOf(jsonClass, named), listOf(named, jsonClass), modulePath = Libraries.NONE))
        assertIs<Verdict.Accepted>(bumped(listOf(jsonClass, manifest()), listOf(manifest(), jsonClass), modulePath = Libraries.ANY), "it names no module")
        assertIs<Verdict.Accepted>(bumped(listOf(jsonClass, named, descriptor), listOf(named, jsonClass, descriptor), modulePath = Libraries.NAMED), "its descriptor needs no manifest")
    }

    /** As a record yoriwake 0.11.0 wrote: the names' digests and what the manifest gives the class loader. */
    private fun before012(record: ClasspathRecord.Record) = ClasspathRecord.Record(
        record.entries, record.dirs.mapValues { (_, rows) -> rows.filterKeys { it.endsWith("/") || it == ClasspathRecord.MANIFEST } },
    )

    @Test
    fun `a record without a module descriptor forces a bump on the module path alone`() {
        assertContains(
            assertIs<Verdict.Forced>(bumped(listOf(jsonClass), listOf(jsonClass, "lib/json/B.class" to "b"), recorded = ::before012)).reason, "the map does not record",
        )
        val verdict = assertIs<Verdict.Accepted>(
            bumped(listOf(jsonClass), listOf(jsonClass, "lib/json/B.class" to "b"), modulePath = Libraries.NONE, recorded = ::before012),
        )
        assertEquals(listOf("lib/json/"), verdict.directories)
    }

    @Test
    fun `a directory's entry that comes or goes names the directory and the one above it`() {
        fun directories(old: List<Pair<String, String>>, new: List<Pair<String, String>>, recorded: (ClasspathRecord.Record) -> ClasspathRecord.Record = { it }) =
            assertIs<Verdict.Accepted>(bumped(old, new, modulePath = Libraries.NONE, recorded = recorded)).directories
        val entry = "lib/json/" to ""

        assertEquals(listOf("lib/", "lib/json/"), directories(listOf(jsonClass), listOf(entry, jsonClass)))
        assertEquals(listOf("lib/", "lib/json/"), directories(listOf(entry, jsonClass), listOf(jsonClass)))
        assertEquals(emptyList(), directories(listOf(entry, jsonClass), listOf(entry, jsonClass)))
        assertEquals(listOf("lib/", "lib/empty/"), directories(listOf(jsonClass), listOf(jsonClass, "lib/empty/" to "")))
        // An older record does not say which entries the jar had.
        assertEquals(listOf("lib/", "lib/json/"), directories(listOf(jsonClass), listOf(entry, jsonClass), ::before012))
        assertEquals(
            listOf("META-INF/versions/11/lib/", "META-INF/versions/11/lib/json/", "lib/", "lib/json/"),
            directories(multiRelease(), multiRelease("META-INF/versions/11/lib/json/")).filter { "lib/" in it },
        )
    }

    @Test
    fun `a versioned class of a multi-release jar counts under its plain name`() {
        val versioned = "META-INF/versions/11/lib/json/Extra.class"

        assertTrue("lib/json/" in assertIs<Verdict.Accepted>(bumped(multiRelease(), multiRelease(versioned))).directories)
        assertEquals(false, "lib/json/" in assertIs<Verdict.Accepted>(bumped(listOf(jsonClass), listOf(jsonClass, versioned to "x"))).directories)
        // `lib-math`, later on the classpath, holds this class.
        assertEquals(
            RefusalKind.DEPENDENCY_SHADOWS,
            assertIs<Verdict.Forced>(bumped(multiRelease(), multiRelease("META-INF/versions/11/lib/math/Add.class"), modulePath = Libraries.NONE)).kind,
        )
        // Later on the classpath too, and only under its versioned name.
        ZipOutputStream(math.outputStream()).use { zip ->
            multiRelease("META-INF/versions/11/lib/math/Sub.class").forEach { (name, text) -> zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()); zip.closeEntry() }
        }
        assertEquals(
            RefusalKind.DEPENDENCY_SHADOWS,
            assertIs<Verdict.Forced>(bumped(listOf(jsonClass), listOf(jsonClass, "lib/math/Sub.class" to "x"), modulePath = Libraries.NONE)).kind,
        )
    }

    @Test
    fun `a module gone from the classpath is named as moved`() {
        recordInMap(record(own, jsonOld, math))
        write("app/build.gradle.kts", script.replace("lib-math:1.0", "lib-math:1.1"))

        val verdict = assertIs<Verdict.Accepted>(decide(listOf("app/build.gradle.kts"), record(own, jsonOld)))
        assertEquals(listOf("dev.lib:lib-math"), verdict.modules)
    }

    @Test
    fun `a build script no module of this build owns, such as a test's fixture, is none of this rule's`() {
        write("app/src/test/resources/fixture/build.gradle.kts", script)
        git("add", "-A")
        git("commit", "-q", "-m", "fixture")
        write("app/src/test/resources/fixture/build.gradle.kts", script.replace("lib-math:1.0", "lib-math:1.1"))

        assertEquals(Verdict.NotApplicable, decide(listOf("app/src/test/resources/fixture/build.gradle.kts"), null))
    }

    @Test
    fun `a library entry naming the key in another form stays unaccepted`() {
        write("gradle/libs.versions.toml", catalog + "\n\n[libraries.lib-table]\nmodule = \"dev.lib:lib-table\"\nversion.ref = 'lib-json'\n")
        git("add", "-A")
        git("commit", "-q", "-m", "table")
        write("gradle/libs.versions.toml", File(root, "gradle/libs.versions.toml").readText().replace("lib-json = \"1.0\"", "lib-json = \"1.1\""))

        assertIs<Verdict.Unaccepted>(decide(listOf("gradle/libs.versions.toml"), null))
    }

    @Test
    fun `a bumped jar named in the JVM's arguments by its file name alone forces`() {
        recordInMap(record(own, jsonOld, math))
        bumpJson()

        val verdict = assertIs<Verdict.Forced>(
            decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math), jvmArguments = listOf("-javaagent:lib/${jsonOld.name}"))
        )
        assertEquals(RefusalKind.DEPENDENCY_IN_JVM_ARGUMENTS, verdict.kind)
    }

    @Test
    fun `the refusal names the argument that holds a bumped jar and never its value`() {
        recordInMap(record(own, jsonOld, math))
        bumpJson()

        val named = mapOf(
            "-javaagent:lib/${jsonOld.name}=token=hunter2" to "(-javaagent)",
            "-Dprobe=${jsonOld.name},token=hunter2" to "(-Dprobe)",
            "${jsonOld.name},token=hunter2" to "(an option or a system property's value)",
        )
        for ((argument, name) in named) {
            val verdict = assertIs<Verdict.Forced>(
                decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math), jvmArguments = listOf(argument))
            )
            assertEquals(RefusalKind.DEPENDENCY_IN_JVM_ARGUMENTS, verdict.kind)
            assertTrue(name in verdict.reason && "hunter2" !in verdict.reason, verdict.reason)
        }
    }

    @Test
    fun `a bumped jar whose manifest class path changed forces`() {
        val withClassPath = File(root, "repo/lib-json-1.4.jar").also { target ->
            java.util.jar.JarOutputStream(target.outputStream(), java.util.jar.Manifest().apply {
                mainAttributes[java.util.jar.Attributes.Name.MANIFEST_VERSION] = "1.0"
                mainAttributes[java.util.jar.Attributes.Name.CLASS_PATH] = "extra.jar"
            }).use { it.putNextEntry(ZipEntry("lib/json/Json.class")); it.closeEntry() }
        }
        recordInMap(record(own, jsonOld, math))
        bumpJson()

        val verdict = assertIs<Verdict.Forced>(
            decide(listOf("gradle/libs.versions.toml"), record(own, withClassPath, math, identities = identities + (withClassPath to "dev.lib:lib-json")))
        )
        assertEquals(RefusalKind.DEPENDENCY_ADDED, verdict.kind)
    }

    @Test
    fun `a build file that is no bump stays unaccepted`() {
        write("app/build.gradle.kts", script.replace("implementation(libs.lib.json)", "api(libs.lib.json)"))

        assertIs<Verdict.Unaccepted>(decide(listOf("app/build.gradle.kts"), null))
    }

    private val pom = """
        <project>
          <modelVersion>4.0.0</modelVersion>
          <groupId>dev.sample</groupId>
          <artifactId>app</artifactId>
          <version>1.0</version>
          <properties>
            <lib.json.version>1.0</lib.json.version>
            <unused.version>1.0</unused.version>
          </properties>
          <dependencies>
            <dependency>
              <groupId>dev.lib</groupId>
              <artifactId>lib-json</artifactId>
              <version>${'$'}{lib.json.version}</version>
            </dependency>
          </dependencies>
        </project>
    """.trimIndent()

    private fun decidePom(current: ClasspathRecord.Record?, outsideParent: Boolean = false) = DependencyRule.decide(
        DependencyRule.Inputs(
            root, listOf("pom.xml"), "HEAD", mapDir,
            DependencyRule.Context(
                git = ChangeDetection.directRunner(root),
                raw = { ChangeDetection.rawGit(root, it) },
                current = { current },
                jvmArguments = { emptyList() },
                modulePath = { Libraries.NONE },
                configurations = { null },
                ownBuildFile = { it == "pom.xml" },
                maven = DependencyRule.Maven(poms = { listOf("pom.xml") }, outsideParent = { outsideParent }),
            ),
        )
    )

    private fun pomRepository(text: String = pom) {
        write("pom.xml", text)
        git("add", "-A")
        git("commit", "-q", "-m", "pom")
    }

    private fun bumpProperty(text: String = pom) = write("pom.xml", text.replace("<lib.json.version>1.0<", "<lib.json.version>1.1<"))

    @Test
    fun `a POM property only dependency versions read is accepted`() {
        pomRepository()
        recordInMap(record(own, jsonOld, math))
        bumpProperty()

        val verdict = assertIs<Verdict.Accepted>(decidePom(record(own, jsonNew, math)))
        assertEquals(listOf("dev.lib:lib-json"), verdict.modules)
    }

    @Test
    fun `a POM property a plugin also reads, no POM reads, or a parent outside may read stays unaccepted`() {
        val plugin = pom.replace("</project>", "  <build><plugins><plugin><artifactId>x</artifactId>\n<version>${'$'}{lib.json.version}</version>\n</plugin></plugins></build>\n</project>")
        pomRepository(plugin)
        bumpProperty(plugin)
        assertContains(assertIs<Verdict.Unaccepted>(decidePom(null)).why, "outside a dependency's version")

        pomRepository()
        write("pom.xml", pom.replace("<unused.version>1.0<", "<unused.version>1.1<"))
        assertContains(assertIs<Verdict.Unaccepted>(decidePom(null)).why, "no POM of the checkout")

        bumpProperty()
        assertContains(assertIs<Verdict.Unaccepted>(decidePom(null, outsideParent = true)).why, "outside the checkout")
    }

    @Test
    fun `a POM that imports a BOM leaves a property bump unaccepted`() {
        val bom = pom.replace("<dependencies>", "<dependencyManagement><dependencies><dependency><groupId>a</groupId><artifactId>b</artifactId><version>1</version><type>pom</type><scope>import</scope></dependency></dependencies></dependencyManagement>\n  <dependencies>")
        pomRepository(bom)
        bumpProperty(bom)

        assertContains(assertIs<Verdict.Unaccepted>(decidePom(null)).why, "BOM")
    }

    @Test
    fun `a subdirectory a new version adds changes its parent's digest, which a scan of the parent looks up`() {
        val before = ClasspathRecord.directories(jar("d/one.jar", "com/x/A.class"))
        val after = ClasspathRecord.directories(jar("d/two.jar", "com/x/A.class", "com/x/sub/B.class"))

        assertEquals(before["com/"], after["com/"])
        kotlin.test.assertNotEquals(before["com/x/"], after["com/x/"])
    }

    @Test
    fun `a classpath that cannot be read now, or JVM arguments that cannot, force`() {
        recordInMap(record(own, jsonOld, math))
        bumpJson()

        assertEquals(RefusalKind.CLASSPATH_UNRECORDED, assertIs<Verdict.Forced>(decide(listOf("gradle/libs.versions.toml"), null)).kind)
        assertEquals(
            RefusalKind.DEPENDENCY_IN_JVM_ARGUMENTS,
            assertIs<Verdict.Forced>(decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math), jvmArguments = null)).kind,
        )
    }

    @Test
    fun `a module whose digest could not be read counts as moved`() {
        val recorded = record(own, jsonOld, math)
        val unreadable = recorded.copy(entries = recorded.entries.map { if (it.identity == "dev.lib:lib-math") it.copy(digest = ClasspathFiles.UNREADABLE) else it })
        // Unreadable at both ends, which is no evidence the jar stayed the same.
        recordInMap(unreadable)
        write("app/build.gradle.kts", script.replace("lib-math:1.0", "lib-math:1.1"))

        val verdict = assertIs<Verdict.Accepted>(decide(listOf("app/build.gradle.kts"), unreadable))
        assertEquals(listOf("dev.lib:lib-math"), verdict.modules)
    }

    // ---------------------------------------------------------------- build script values

    private val d = "$"

    /** A root Groovy script declaring `mathVersion` in `ext`, read by a notation, plus [more]. */
    private fun groovyValue(more: String = "", reader: String = "implementation \"dev.lib:lib-math:${d}mathVersion\"") = """
        ext {
            mathVersion = "1.0"
        }
        dependencies {
            $reader
        }
    """.trimIndent() + "\n" + more

    private val mathNew get() = jar("repo/lib-math-1.1.jar", "lib/math/Add.class")

    /** Commits [files] as the base, applies [bumped], and decides the change set of the changed ones. */
    private fun decideValue(
        files: Map<String, String>,
        bumped: Map<String, String>,
        configurations: Set<String> = setOf("implementation"),
        git: ChangeDetection.Runner = ChangeDetection.directRunner(root),
    ): Verdict {
        files.forEach { (path, text) -> write(path, text) }
        git("add", "-A")
        git("commit", "-q", "-m", "values")
        val newMath = mathNew
        recordInMap(record(own, jsonOld, math))
        bumped.forEach { (path, text) -> write(path, text) }
        return decide(
            bumped.keys.toList(), record(own, jsonOld, newMath, identities = identities + (newMath to "dev.lib:lib-math")),
            configurations = configurations,
            git = git,
            ownBuildFile = { it == "build.gradle" || it == "build.gradle.kts" || it.endsWith("/build.gradle") || it == "app/build.gradle.kts" },
        )
    }

    private fun bumpGroovy(text: String) = text.replace("mathVersion = \"1.0\"", "mathVersion = \"1.1\"")

    @Test
    fun `an ext value only dependency notations read is accepted, and moves what they declare`() {
        // A lookup by a literal name reads that name only.
        val text = groovyValue("if (project.hasProperty(\"jmh\")) {\n    println(findProperty(\"jmh\"))\n}")
        val verdict = assertIs<Verdict.Accepted>(decideValue(mapOf("build.gradle" to text), mapOf("build.gradle" to bumpGroovy(text))))
        assertEquals(listOf("build.gradle"), verdict.paths)
        assertEquals(listOf("dev.lib:lib-math"), verdict.modules)
    }

    @Test
    fun `a Kotlin top-level val read in a notation is accepted, its name in the group or artifact being no reader`() {
        val text = "val math = \"1.0\"\ndependencies {\n    implementation(\"dev.math:lib-math:${d}math\")\n}\n"
        val newMath = jar("repo/math-1.1.jar", "lib/math/Add.class")
        write("app/build.gradle.kts", text)
        git("add", "-A")
        git("commit", "-q", "-m", "values")
        val identities = identities + (math to "dev.math:lib-math") + (newMath to "dev.math:lib-math")
        recordInMap(record(own, jsonOld, math, identities = identities))
        write("app/build.gradle.kts", text.replace("\"1.0\"", "\"1.1\""))
        val verdict = assertIs<Verdict.Accepted>(decide(listOf("app/build.gradle.kts"), record(own, jsonOld, newMath, identities = identities)))
        assertEquals(listOf("dev.math:lib-math"), verdict.modules)
    }

    @Test
    fun `a value also read as a system property, a tool's version or a plugin's classpath stays unaccepted, naming it`() {
        for (more in listOf(
            "test {\n    systemProperty(\"math.version\", mathVersion)\n}",
            "checkstyle {\n    toolVersion = mathVersion\n}",
            "buildscript {\n    dependencies {\n        classpath \"dev.tools:plugin:${d}mathVersion\"\n    }\n}",
            "subprojects {\n    dependencies {\n        implementation \"dev.lib:lib-math:${d}mathVersion\"\n    }\n}",
        )) {
            val text = groovyValue(more)
            val verdict = assertIs<Verdict.Unaccepted>(decideValue(mapOf("build.gradle" to text), mapOf("build.gradle" to bumpGroovy(text))), more)
            assertContains(verdict.why, "`mathVersion`")
            git("reset", "-q", "--hard")
        }
    }

    @Test
    fun `a git that cannot list the build's scripts leaves a bump unaccepted, never read as nothing reading it`() {
        // Each listing failing alone: the included builds', build logic's and the values' readers'.
        val direct = ChangeDetection.directRunner(root)
        fun failing(pattern: String) = ChangeDetection.Runner { arguments ->
            if (arguments.first() == "ls-files" && pattern in arguments) null else direct.run(arguments)
        }
        for (pattern in listOf("*settings.gradle", "buildSrc/*")) {
            recordInMap(record(own, jsonOld, math))
            bumpJson()
            val verdict = assertIs<Verdict.Unaccepted>(
                decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math), git = failing(pattern)), pattern,
            )
            assertEquals("gradle/libs.versions.toml", verdict.path)
            assertContains(verdict.why, "could not list")
        }
        val text = groovyValue()
        val verdict = assertIs<Verdict.Unaccepted>(
            decideValue(mapOf("build.gradle" to text), mapOf("build.gradle" to bumpGroovy(text)), git = failing("gradle.properties"))
        )
        assertContains(verdict.why, "could not list")
    }

    @Test
    fun `a value read in buildSrc stays unaccepted`() {
        val text = groovyValue()
        val verdict = assertIs<Verdict.Unaccepted>(
            decideValue(
                mapOf("build.gradle" to text, "buildSrc/src/main/kotlin/Versions.kt" to "val v = project.extra.get(\"mathVersion\")\n"),
                mapOf("build.gradle" to bumpGroovy(text)),
            )
        )
        assertContains(verdict.why, "buildSrc")
    }

    @Test
    fun `a value read by a notation of an applied script, or through the root project's ext, is accepted`() {
        val text = groovyValue("apply from: \"gradle/deps.gradle\"", reader = "")
        val verdict = decideValue(
            mapOf(
                "build.gradle" to text,
                "gradle/deps.gradle" to "dependencies {\n    implementation \"dev.lib:lib-math:${d}mathVersion\"\n}\n",
                "app/build.gradle" to "dependencies {\n    implementation \"dev.lib:lib-math:${d}{rootProject.ext.mathVersion}\"\n}\n",
            ),
            mapOf("build.gradle" to bumpGroovy(text)),
        )
        assertEquals(listOf("dev.lib:lib-math"), assertIs<Verdict.Accepted>(verdict).modules)
    }

    @Test
    fun `a value no script reads stays unaccepted`() {
        val text = groovyValue(reader = "")
        val verdict = assertIs<Verdict.Unaccepted>(decideValue(mapOf("build.gradle" to text), mapOf("build.gradle" to bumpGroovy(text))))
        assertContains(verdict.why, "no build script")
    }

    @Test
    fun `an extra accessor in a notation is accepted, and one anywhere else stays unaccepted`() {
        val kotlin = "extra[\"math\"] = \"1.0\"\ndependencies {\n    implementation(\"dev.lib:lib-math:${d}{extra[\"math\"]}\")\n}\n"
        assertIs<Verdict.Accepted>(decideValue(mapOf("build.gradle.kts" to kotlin), mapOf("build.gradle.kts" to kotlin.replace("= \"1.0\"", "= \"1.1\""))))
        git("reset", "-q", "--hard")
        val outside = kotlin + "tasks.test {\n    environment(\"MATH\", property(\"math\"))\n}\n"
        assertIs<Verdict.Unaccepted>(decideValue(mapOf("build.gradle.kts" to outside), mapOf("build.gradle.kts" to outside.replace("= \"1.0\"", "= \"1.1\""))))
    }

    @Test
    fun `the build's properties read in bulk, or a property looked up by a computed name, leave a value unaccepted`() {
        for (more in listOf(
            "processResources {\n    expand(project.properties)\n}",
            "def lib = \"math\"\nprintln(property(\"${d}{lib}Version\"))",
            "println(findProperty(\"math\" + \"Version\"))",
            "def k = \"mathVersion\"\nprintln(ext[k])",
            "def k = \"mathVersion\"\nprintln(ext.get(k))",
            "def k = \"mathVersion\"\nprintln(project.extensions.extraProperties.get(k))",
            "def lib = \"math\"\nprintln(project.\"${d}{lib}Version\")",
        )) {
            val text = groovyValue(more)
            val verdict = assertIs<Verdict.Unaccepted>(decideValue(mapOf("build.gradle" to text), mapOf("build.gradle" to bumpGroovy(text))), more)
            assertContains(verdict.why, "`mathVersion`")
            git("reset", "-q", "--hard")
        }
    }

    @Test
    fun `a value read by a notation in a configuration no classpath extends forces as unlocated`() {
        val text = groovyValue(reader = "agent \"dev.lib:lib-math:${d}mathVersion\"")
        val verdict = assertIs<Verdict.Forced>(decideValue(mapOf("build.gradle" to text), mapOf("build.gradle" to bumpGroovy(text))))
        assertEquals(RefusalKind.DEPENDENCY_UNLOCATED, verdict.kind)
    }

    @Test
    fun `a bump beside another build file's change leaves the whole change set unaccepted`() {
        val text = groovyValue()
        val module = "dependencies {\n    implementation \"dev.lib:lib-math:1.0\"\n}\ntest {\n    jvmArgs \"-Xmx1g\"\n}\n"
        val verdict = decideValue(
            mapOf("build.gradle" to text, "app/build.gradle" to module),
            mapOf("build.gradle" to bumpGroovy(text), "app/build.gradle" to module.replace("-Xmx1g", "-Xmx2g")),
        )
        assertEquals("app/build.gradle", assertIs<Verdict.Unaccepted>(verdict).path)
    }

    @Test
    fun `a gradle properties file naming the value leaves it unaccepted`() {
        val text = groovyValue()
        val verdict = assertIs<Verdict.Unaccepted>(
            decideValue(mapOf("build.gradle" to text, "gradle.properties" to "mathVersion=2.0\n"), mapOf("build.gradle" to bumpGroovy(text)))
        )
        assertContains(verdict.why, "gradle.properties")
    }

    @Test
    fun `braces inside a multi-line string do not hide the block a reader is in`() {
        val text = groovyValue("subprojects {\n    def banner = \"\"\"\n}\n\"\"\"\n    dependencies {\n        implementation \"dev.lib:lib-math:${d}mathVersion\"\n    }\n}")
        assertIs<Verdict.Unaccepted>(decideValue(mapOf("build.gradle" to text), mapOf("build.gradle" to bumpGroovy(text))))
    }

    /** A map whose one test JVM recorded its reads: [reads] by path. */
    private fun readsInMap(vararg reads: String) {
        val jvm = "run/w1"
        val contract = io.github.zeuspizza.yoriwake.agent.contract.AgentContract::class.java
        fun file(name: String) = File(mapDir, contract.getField(name).get(null) as String)
        file("COVERAGE_FILE").writeText("SUCCESSFUL\t1\tdev.T\tdev.T#t\n")
        file("POSITIONS_FILE").writeText("$jvm\t1\tdev.T#t\n")
        file("FIRST_TOUCH_FILE").writeText("")
        file("NAMED_TOUCH_FILE").writeText("")
        file("MAP_SCHEMA_VERSION_FILE").writeText("${io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MAP_SCHEMA_VERSION}")
        file("RESOURCE_TOUCH_FILE").writeText(
            "$jvm\t0\trecorded\tsources\n" + reads.joinToString("") { "$jvm\t1\tread\t$it\n" }
        )
    }

    private val same: () -> DependencyRule.Effect = { DependencyRule.Effect.Same }

    @Test
    fun `an edit that leaves the test task's inputs as recorded is accepted by effect, whatever its text, flag or not`() {
        recordInMap(record(own, jsonOld, math))
        readsInMap()
        inputsInMap()
        write("app/build.gradle.kts", script + "\ntasks.test { useJUnitPlatform { } }\n")
        write("settings.gradle.kts", "include(\"app\")\nrootProject.name = \"x\"\n")

        val paths = listOf("app/build.gradle.kts", "settings.gradle.kts")
        val verdict = assertIs<Verdict.Accepted>(decide(paths, record(own, jsonOld, math), narrowDependencies = false, effect = same))

        assertEquals(paths, verdict.paths)
        assertEquals(true, verdict.byEffect)
        assertEquals(emptyList(), verdict.modules)
    }

    @Test
    fun `an edit judged by effect still forces a module new to the classpath`() {
        recordInMap(record(own, jsonOld))
        bumpJson()

        val verdict = assertIs<Verdict.Forced>(decide(listOf("gradle/libs.versions.toml"), record(own, jsonOld, math), effect = same))

        assertEquals(RefusalKind.DEPENDENCY_ADDED, verdict.kind)
    }

    @Test
    fun `an effect that differs forces under its kind, naming the component`() {
        recordInMap(record(own, jsonOld, math))
        bumpJson()
        val cases = mapOf(
            RefusalKind.BUILD_EDIT_INPUTS_CHANGED to "property:filter.includePatterns",
            RefusalKind.BUILD_EDIT_TASK_ACTIONS to "Execute doFirst {} action",
            RefusalKind.BUILD_EDIT_DEPENDENCY_OUTPUTS to "out:build/fixtures/beta.jar",
        )
        cases.forEach { (kind, component) ->
            val verdict = assertIs<Verdict.Forced>(
                decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math), effect = { DependencyRule.Effect.Differs(kind, component) }),
            )
            assertEquals(kind, verdict.kind)
            assertContains(verdict.reason, component)
        }
    }

    @Test
    fun `an unrecorded effect forces without the flag and falls to the text rule with it`() {
        recordInMap(record(own, jsonOld, math))
        bumpJson()
        val unrecorded = { DependencyRule.Effect.Unrecorded("the map records no test inputs") }

        val forced = assertIs<Verdict.Forced>(decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math), narrowDependencies = false, effect = unrecorded))
        assertEquals(RefusalKind.BUILD_EDIT_INPUTS_UNRECORDED, forced.kind)

        val text = assertIs<Verdict.Accepted>(decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math), effect = unrecorded))
        assertEquals(false, text.byEffect)
    }

    @Test
    fun `an effect that cannot be compared for want of the key forces, with the flag or without`() {
        recordInMap(record(own, jsonOld, math))
        bumpJson()
        val verdict = io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.Verdict.Uncomparable("env:TOKEN was recorded under a key")
        for (flag in listOf(true, false)) {
            val forced = assertIs<Verdict.Forced>(
                decide(
                    listOf("gradle/libs.versions.toml"), record(own, jsonNew, math), narrowDependencies = flag,
                    effect = { DependencyRule.effectOf(null, verdict) },
                ),
            )
            assertEquals(RefusalKind.BUILD_EDIT_INPUTS_UNRECORDED, forced.kind)
            assertContains(forced.reason, "env:TOKEN was recorded under a key")
        }
    }

    @Test
    fun `the wrapper, buildSrc and an included build are never judged by effect`() {
        val paths = listOf("gradle/wrapper/gradle-wrapper.properties", "buildSrc/build.gradle.kts", "logic/build.gradle.kts")
        assertEquals(Verdict.NotApplicable, decide(paths, record(own), narrowDependencies = false, effect = same))
    }

    @Test
    fun `what the other rules leave unmappable is not worked out when no changed path is judged by effect`() {
        val notAsked = { error("asked for what is unmappable") }
        assertEquals(
            Verdict.NotApplicable,
            decide(listOf("gradle/wrapper/gradle-wrapper.properties"), record(own), narrowDependencies = false, effect = same, unmappable = notAsked),
        )
    }

    @Test
    fun `a build file the other rules drop is not judged by effect, one they leave unmappable is`() {
        recordInMap(record(own, jsonOld, math))
        readsInMap()
        inputsInMap()
        write("app/build.gradle.kts", script + "\ntasks.test { useJUnitPlatform { } }\n")
        val paths = listOf("app/build.gradle.kts")

        assertEquals(
            Verdict.NotApplicable,
            decide(paths, record(own, jsonOld, math), narrowDependencies = false, effect = same, unmappable = { emptySet() }),
        )
        val kept = assertIs<Verdict.Accepted>(
            decide(paths, record(own, jsonOld, math), narrowDependencies = false, effect = same, unmappable = { paths.toSet() }),
        )
        assertEquals(true, kept.byEffect)
    }

    private val modules: (String) -> Boolean = { it == "app/build.gradle.kts" || it == "lib/build.gradle.kts" }

    /** A sibling module whose script declares lib-math by its notation, committed. */
    private fun sibling() {
        write("lib/build.gradle.kts", script)
        write("settings.gradle.kts", "include(\"app\", \"lib\")\n")
        git("add", "-A")
        git("commit", "-q", "-m", "lib")
    }

    @Test
    fun `a sibling's script that leaves the test task as recorded is accepted by effect, alone or beside the tested module's`() {
        sibling()
        recordInMap(record(own, jsonOld, math))
        readsInMap()
        inputsInMap()
        write("lib/build.gradle.kts", script + "\ntasks.test { useJUnitPlatform { } }\n")

        val alone = assertIs<Verdict.Accepted>(
            decide(listOf("lib/build.gradle.kts"), record(own, jsonOld, math), ownBuildFile = modules, narrowDependencies = false, effect = same),
        )
        assertEquals(listOf("lib/build.gradle.kts"), alone.paths)
        assertEquals(true, alone.byEffect)

        write("app/build.gradle.kts", script + "\ntasks.test { failFast = false }\n")
        val paths = listOf("app/build.gradle.kts", "lib/build.gradle.kts")
        val both = assertIs<Verdict.Accepted>(
            decide(paths, record(own, jsonOld, math), ownBuildFile = modules, narrowDependencies = false, effect = same),
        )
        assertEquals(paths, both.paths)
    }

    @Test
    fun `a sibling's script whose effect differs forces under its kind, naming the component`() {
        sibling()
        write("lib/build.gradle.kts", script + "\nsubprojects { tasks.withType<Test> { systemProperty(\"x\", \"1\") } }\n")

        val verdict = assertIs<Verdict.Forced>(
            decide(
                listOf("lib/build.gradle.kts"), record(own, jsonOld, math), ownBuildFile = modules, narrowDependencies = false,
                effect = { DependencyRule.Effect.Differs(RefusalKind.BUILD_EDIT_INPUTS_CHANGED, "system-property:x") },
            ),
        )
        assertEquals(RefusalKind.BUILD_EDIT_INPUTS_CHANGED, verdict.kind)
        assertContains(verdict.reason, "lib/build.gradle.kts")
        assertContains(verdict.reason, "system-property:x")
    }

    @Test
    fun `a sibling's bump with an unrecorded effect is judged by its text with the flag and forces without it`() {
        sibling()
        val mathNew = jar("repo/lib-math-1.1.jar", "lib/math/Add.class")
        recordInMap(record(own, jsonOld, math))
        write("lib/build.gradle.kts", script.replace("lib-math:1.0", "lib-math:1.1"))
        val current = record(own, jsonOld, mathNew, identities = identities + (mathNew to "dev.lib:lib-math"))
        val unrecorded = { DependencyRule.Effect.Unrecorded("the map records no test inputs") }

        val text = assertIs<Verdict.Accepted>(decide(listOf("lib/build.gradle.kts"), current, ownBuildFile = modules, effect = unrecorded))
        assertEquals(false, text.byEffect)
        assertEquals(listOf("dev.lib:lib-math"), text.modules)

        val forced = assertIs<Verdict.Forced>(
            decide(listOf("lib/build.gradle.kts"), current, ownBuildFile = modules, narrowDependencies = false, effect = unrecorded),
        )
        assertEquals(RefusalKind.BUILD_EDIT_INPUTS_UNRECORDED, forced.kind)
    }

    @Test
    fun `a sibling's script the other rules drop is no change, flag or not, even when the map records no classpath`() {
        sibling()
        write("lib/build.gradle.kts", script.replace("lib-math:1.0", "lib-math:1.1"))
        val dropped = { emptySet<String>() }

        assertEquals(
            Verdict.NotApplicable,
            decide(listOf("lib/build.gradle.kts"), record(own, jsonOld, math), ownBuildFile = modules, effect = same, unmappable = dropped),
        )
        assertEquals(
            Verdict.NotApplicable,
            decide(listOf("lib/build.gradle.kts"), record(own, jsonOld, math), ownBuildFile = modules, unmappable = dropped),
        )
        assertEquals(
            Verdict.NotApplicable,
            decide(listOf("lib/build.gradle.kts"), record(own, jsonOld, math), ownBuildFile = modules, narrowDependencies = false, effect = same, unmappable = dropped),
        )
    }

    @Test
    fun `on Maven a sibling's POM is not judged by effect, so only the flag judges it, by its text`() {
        pomRepository()
        write("lib/pom.xml", pom)
        git("add", "-A")
        git("commit", "-q", "-m", "lib")
        recordInMap(record(own, jsonOld, math))
        write("lib/pom.xml", pom.replace("<lib.json.version>1.0<", "<lib.json.version>1.1<"))
        val poms = listOf("pom.xml", "lib/pom.xml")
        val maven = DependencyRule.Maven(poms = { poms }, outsideParent = { false })
        fun decideSibling(narrow: Boolean) = decide(
            listOf("lib/pom.xml"), record(own, jsonNew, math), configurations = null, ownBuildFile = { it in poms },
            narrowDependencies = narrow, effect = same, maven = maven, effectBuildFiles = setOf("pom.xml"),
        )

        val text = assertIs<Verdict.Accepted>(decideSibling(narrow = true))
        assertEquals(false, text.byEffect)
        assertEquals(listOf("dev.lib:lib-json"), text.modules)
        assertEquals(Verdict.NotApplicable, decideSibling(narrow = false))
    }

    @Test
    fun `without the flag or an effect a changed build file is none of this rule's`() {
        bumpJson()
        assertEquals(Verdict.NotApplicable, decide(listOf("gradle/libs.versions.toml"), record(own), narrowDependencies = false))
    }

    /** The map's record of the test inputs for its one JVM, with the files its reads name that the build wrote. */
    private fun inputsInMap() {
        val rules = io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint.Rules(emptyList(), emptyList(), root.path, "/g", "/h")
        val inputs = io.github.zeuspizza.yoriwake.gradle.capture.TestInputs
        inputs.writePending(mapDir, io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.View(mapOf("setting:failFast" to "false")), rules)
        val touches = File(mapDir, "resource-touch.tsv").readLines().filter(String::isNotEmpty)
        inputs.write(mapDir, emptyList(), listOf("run/w1"), inputs.withBuiltReads(mapDir, inputs.readPending(mapDir)!!, touches, root, listOf(own)))
    }

    @Test
    fun `a file the build wrote off the classpath that a test read runs its readers when it changed, and unrecorded reads force`() {
        recordInMap(record(own, jsonOld, math))
        bumpJson()
        File(root, ".gitignore").writeText("build/\n")
        write("build/fixtures/data.txt", "1")
        write("build/fixtures/same.txt", "1")
        write("app/build/classes/dev/T.txt", "x")
        readsInMap("build/fixtures/data.txt", "build/fixtures/same.txt", "app/build/classes/dev/T.txt", "gradle/libs.versions.toml")
        inputsInMap()
        write("build/fixtures/data.txt", "2")

        val verdict = assertIs<Verdict.Accepted>(decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math), effect = same))

        assertEquals(listOf("build/fixtures/data.txt"), verdict.builtReads)

        File(mapDir, "resource-touch.tsv").writeText("")
        val forced = assertIs<Verdict.Forced>(decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math), effect = same))
        assertEquals(RefusalKind.BUILD_EDIT_INPUTS_UNRECORDED, forced.kind)
    }

    @Test
    fun `a module's actions, inputs and outputs map to the effect's kinds`() {
        val inputs = io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.Verdict.Changed("out:build/x")
        assertEquals(DependencyRule.Effect.Differs(RefusalKind.BUILD_EDIT_TASK_ACTIONS, "a"), DependencyRule.effectOf("a", inputs))
        assertEquals(DependencyRule.Effect.Differs(RefusalKind.BUILD_EDIT_DEPENDENCY_OUTPUTS, "out:build/x"), DependencyRule.effectOf(null, inputs))
        assertEquals(
            DependencyRule.Effect.Differs(RefusalKind.BUILD_EDIT_INPUTS_CHANGED, "jvm-args"),
            DependencyRule.effectOf(null, io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.Verdict.Changed("jvm-args")),
        )
        assertEquals(DependencyRule.Effect.Same, DependencyRule.effectOf(null, io.github.zeuspizza.yoriwake.gradle.capture.TestInputs.Verdict.Matches))
    }

    @Test
    fun `a sibling's jar a version bump renamed keeps its identity under an edit judged by effect, unless it moved in the order`() {
        val libOld = jar("lib/build/libs/lib-1.2.jar", "lib/Lib.class")
        recordInMap(record(own, libOld, math))
        readsInMap()
        inputsInMap()
        write("gradle.properties", "version=1.3\n")
        libOld.delete()
        val libNew = jar("lib/build/libs/lib-1.3.jar", "lib/Lib.class")
        val paths = listOf("gradle.properties")

        val accepted = assertIs<Verdict.Accepted>(decide(paths, record(own, libNew, math), narrowDependencies = false, effect = same))
        assertEquals(mapOf("lib/build/libs/lib-1.3.jar" to "lib/build/libs/lib-1.2.jar"), accepted.renamed)

        val reordered = assertIs<Verdict.Forced>(decide(paths, record(own, math, libNew), narrowDependencies = false, effect = same))
        assertEquals(RefusalKind.CLASSPATH_REORDERED, reordered.kind)
    }

    @Test
    fun `a jar renamed outside every module's build directory is not paired`() {
        val vendorOld = jar("libs/vendor-1.2.jar", "vendor/V.class")
        recordInMap(record(own, vendorOld, math))
        readsInMap()
        inputsInMap()
        write("gradle.properties", "version=1.3\n")
        vendorOld.delete()
        val vendorNew = jar("libs/vendor-1.3.jar", "vendor/V.class")

        val accepted = assertIs<Verdict.Accepted>(
            decide(listOf("gradle.properties"), record(own, vendorNew, math), narrowDependencies = false, effect = same),
        )
        assertEquals(emptyMap(), accepted.renamed)
    }

    @Test
    fun `a jar the text rule's bump leaves renamed is not paired`() {
        val libOld = jar("lib/build/libs/lib-1.2.jar", "lib/Lib.class")
        recordInMap(record(own, jsonOld, math, libOld))
        bumpJson()
        libOld.delete()
        val libNew = jar("lib/build/libs/lib-1.3.jar", "lib/Lib.class")

        val accepted = assertIs<Verdict.Accepted>(decide(listOf("gradle/libs.versions.toml"), record(own, jsonNew, math, libNew)))
        assertEquals(false, accepted.byEffect)
        assertEquals(emptyMap(), accepted.renamed)
    }

    private val moduleProperties = io.github.zeuspizza.yoriwake.gradle.facts.moduleProperties(setOf("", "app", "lib", "lib/nested"))

    @Test
    fun `a module's own gradle properties is judged by effect as its script is`() {
        recordInMap(record(own, jsonOld, math))
        readsInMap()
        inputsInMap()
        write("lib/gradle.properties", "POM_NAME=two\n")
        val paths = listOf("lib/gradle.properties")

        val accepted = assertIs<Verdict.Accepted>(
            decide(paths, record(own, jsonOld, math), narrowDependencies = false, effect = same, moduleProperties = moduleProperties),
        )
        assertEquals(paths, accepted.paths)
        assertEquals(true, accepted.byEffect)
        write("lib/nested/gradle.properties", "POM_NAME=two\n")
        assertIs<Verdict.Accepted>(
            decide(listOf("lib/nested/gradle.properties"), record(own, jsonOld, math), narrowDependencies = false, effect = same, moduleProperties = moduleProperties),
        )

        val differs = assertIs<Verdict.Forced>(
            decide(
                paths, record(own, jsonOld, math), narrowDependencies = false, moduleProperties = moduleProperties,
                effect = { DependencyRule.Effect.Differs(RefusalKind.BUILD_EDIT_INPUTS_CHANGED, "system-property:flag") },
            ),
        )
        assertEquals(RefusalKind.BUILD_EDIT_INPUTS_CHANGED, differs.kind)
    }

    @Test
    fun `a gradle properties outside this build's modules, on Maven, or under the text rule is not judged by effect`() {
        val elsewhere = listOf("buildSrc/gradle.properties", "logic/gradle.properties", "app/sub/gradle.properties")
        assertEquals(
            Verdict.NotApplicable,
            decide(elsewhere, record(own), narrowDependencies = false, effect = same, moduleProperties = moduleProperties),
        )
        val maven = DependencyRule.Maven(poms = { listOf("pom.xml") }, outsideParent = { false })
        assertEquals(
            Verdict.NotApplicable,
            decide(listOf("lib/gradle.properties"), record(own), narrowDependencies = false, effect = same, maven = maven, moduleProperties = { true }),
        )
        // With the flag and no effect to judge by, the text rule leaves it a path coverage cannot see.
        write("lib/gradle.properties", "libVersion=1.1\n")
        val text = decide(listOf("lib/gradle.properties"), record(own), moduleProperties = moduleProperties)
        assertTrue(text !is Verdict.Accepted, text.toString())
    }
}
