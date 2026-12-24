package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.change.BuildFileReach
import io.github.zeuspizza.yoriwake.gradle.change.BuildFileReach.Base
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * When a sibling module's build script, or a script that reads it, can carry its change to a test
 * this task runs: either revision reaching another project, the build at large or a path above its
 * module, a changed plugin, or a reader naming the module.
 */
class BuildFileReachTest {

    @Test
    fun `a script that only configures its own module reaches nothing`() {
        listOf(
            """dependencies { implementation(project(":core")) }""",
            """dependencies { api project(path: ':x', configuration: 'y') }""",
            """dependencies { testImplementation(testFixtures(project(":core"))) }""",
            """dependencies { "implementation"(project(":core")) }""",
            "import org.gradle.api.tasks.testing.Test",
            "dependencies { implementation(libs.gradle.plugin) }",
            """tasks.test { useJUnitPlatform(); systemProperty("x", "1") }""",
            """tasks.named("jar").configure { enabled = true }""",
        ).forEach { text -> assertNull(BuildFileReach.reach(text), text) }
    }

    @Test
    fun `a script that reaches another project, the build or a path above its module refuses`() {
        listOf(
            """project(':x') { apply plugin: 'java' }""",
            """project(":x").tasks.named("test")""",
            """val a = project(":alpha")""",
            """with(project(":alpha")) { version = "2" }""",
            """findProject(":alpha")?.afterEvaluate { }""",
            "allprojects { }",
            "subprojects { }",
            "gradle.projectsEvaluated { }",
            "project.gradle.projectsEvaluated { }",
            "apply from: 'common.gradle'",
            """apply(from = "common.gradle")""",
            """File(rootDir, "build/x")""",
            """file("../alpha/src/test/resources/gen.txt")""",
            """jvmArgs("-Dfixtures=../alpha/src/test/resources")""",
            """configure(listOf(project)) { }""",
            "evaluationDependsOn(\":alpha\")",
            "project.parent?.version",
            """System.setProperty("x", "y")""",
        ).forEach { text -> assertNotNull(BuildFileReach.reach(text), text) }
    }

    @Test
    fun `a plugins block that differs between revisions refuses, and one that does not passes`() {
        val base = "plugins { java }\ndependencies { implementation(\"a:b:1\") }\n"
        val bumped = "plugins { java }\ndependencies { implementation(\"a:b:2\") }\n"

        assertNull(refusal(base, bumped))
        assertNotNull(refusal(base, "plugins { java; id(\"local.convention\") }\n"))
        assertNotNull(refusal("apply plugin: 'java'\n", "apply plugin: 'java'\napply plugin: 'local'\n"))
        assertNotNull(refusal(base, base + "apply<JavaPlugin>()\n"))
        assertNotNull(refusal(base, base + "apply {\n    plugin(\"local\")\n}\n"))
        assertNotNull(refusal(base, base + "apply(mapOf(\"plugin\" to \"local\"))\n"))
        assertNotNull(refusal("buildscript { dependencies { classpath(\"a:b:1\") } }\n", "buildscript { dependencies { classpath(\"a:b:2\") } }\n"))
    }

    @Test
    fun `the base revision's reach refuses too, and a new module's script is read alone`() {
        val reaching = "project(\":alpha\") { tasks.withType<Test> { environment(\"X\", \"1\") } }\n"

        assertNotNull(refusal(reaching, "plugins { java }\n"))
        assertNull(refusal(Base.Absent, "plugins { java }\n"))
        assertNotNull(refusal(Base.Unknown, "plugins { java }\n"))
    }

    @Test
    fun `every base revision is read, and one only the drift since the capture names refuses`() {
        val reaching = "allprojects { }\n"

        assertNotNull(refusal(listOf(Base.Text(SCRIPT), Base.Text(reaching)), SCRIPT))
        assertNull(refusal(listOf(Base.Text(SCRIPT), Base.Absent), SCRIPT))
        assertNotNull(refusal(listOf(Base.Text(SCRIPT), Base.Unknown), SCRIPT))
        assertNotNull(refusal(emptyList(), SCRIPT))
    }

    @Test
    fun `a build file that cannot be read refuses`() {
        assertNotNull(refusal(Base.Text(""), current = null))
    }

    @Test
    fun `a settings script that only declares the module does not name it`() {
        listOf(
            "include(\"alpha\", \"beta\")",
            "include(\":alpha\",\n    \":beta\")",
            "include ':alpha',\n    ':beta'",
            "includeFlat(\"beta\")",
            "include(\"beta\")\nproject(\":beta\").projectDir = file(\"modules/beta\")",
            "include 'beta'\nproject(':beta').buildFileName = 'beta.gradle'",
            "includeWithFlags ':beta'",
            "includeWithFlags ':beta', 'java', 'publish'",
            "includeWithFlags ':alpha',\n    ':beta'",
            "includeWithFlags(\":beta\", \"java\")",
            "includeWithFlags(\n    \":alpha\",\n    \":beta\"\n)",
        ).forEach { settings -> assertNull(refusal(Base.Text(SCRIPT), SCRIPT, settings = settings), settings) }
    }

    @Test
    fun `a settings script or a reading build file that names the module refuses`() {
        assertNotNull(refusal(Base.Text(SCRIPT), SCRIPT, settings = "include(\"beta\")\nval x = file(\"beta/x.txt\")"))
        assertNotNull(refusal(Base.Text(SCRIPT), SCRIPT, alpha = "tasks.test { jvmArgs(\"-Dv=\${project(\":beta\").version}\") }"))
        assertNotNull(refusal(Base.Text(SCRIPT), SCRIPT, root = "val schema = file(\"beta/src/main/resources/schema.sql\")"))
        assertNotNull(refusal(Base.Text(SCRIPT), SCRIPT, alpha = "dependencies { implementation(projects.beta) }"))
        assertNotNull(refusal(Base.Text(SCRIPT), SCRIPT, settings = null))
    }

    @Test
    fun `a settings helper call that is not a plain declaration names the module`() {
        listOf(
            "includeBuild 'beta'",
            "includeBuild(\"beta\")",
            "includeWithFlags \"beta\", \"\$flag\"",
            "includeWithFlags \":beta\$suffix\"",
            "includeWithFlags(\"beta/modules.txt\")",
            "includeWithFlags ':beta', 'beta/flags.txt'",
            "includeWithFlags(\":beta\", file(\"x\"))",
            "def dir = includeWithFlags(':beta')",
            "includeWithFlags(':beta').text('version.txt')",
            "includeWithFlags(':beta')\n    .text('version.txt')",
            "includeWithFlags(':beta') // note\n    .text('version.txt')",
            "includeWithFlags(':beta') { it.file('version.txt').text }",
            "includeWithFlags ':beta', 'java' // reads beta/version.txt",
            "included(':beta')",
        ).forEach { settings -> assertNotNull(refusal(Base.Text(SCRIPT), SCRIPT, settings = settings), settings) }
    }

    @Test
    fun `a module that holds the tested module never drops its build file`() {
        val view = view(mapOf("a" to ":a", "a/b" to ":a:b"), ":a:b")

        assertNotNull(BuildFileReach.refusal("a/build.gradle.kts", ":a", true, view, { SCRIPT }, { true }, { listOf(Base.Text(SCRIPT)) }))
    }

    private fun refusal(base: String, current: String?) = refusal(Base.Text(base), current)

    private fun refusal(base: Base, current: String?, settings: String? = "include(\"alpha\", \"beta\")", alpha: String = SCRIPT, root: String = "") =
        refusal(listOf(base), current, settings, alpha, root)

    private fun refusal(
        bases: List<Base>,
        current: String?,
        settings: String? = "include(\"alpha\", \"beta\")",
        alpha: String = SCRIPT,
        root: String = "",
    ): String? {
        val files = mapOf(
            "settings.gradle.kts" to settings,
            "alpha/build.gradle.kts" to alpha,
            "beta/build.gradle.kts" to current,
            "build.gradle.kts" to root,
        )
        val view = view(mapOf("" to ":", "alpha" to ":alpha", "beta" to ":beta"), ":alpha")
        return BuildFileReach.refusal(
            "beta/build.gradle.kts", ":beta", true, view,
            { files[it] }, { path -> path in files && (path != "settings.gradle.kts" || settings != null) }, { bases },
        )
    }

    @Test
    fun `a script that spells the module's directory or the file in another letter case names it, where case is ignored`() {
        val view = view(mapOf("" to ":", "alpha" to ":alpha", "beta" to ":beta"), ":alpha")
        fun kept(root: String, letterCase: LetterCase): List<Boolean> {
            val files = mapOf("settings.gradle.kts" to "include(\"alpha\", \"beta\")", "build.gradle.kts" to root)
            return listOf(
                BuildFileReach.refusal("beta/src/x.json", ":beta", false, view, files::get, files::containsKey, { emptyList() }, letterCase),
                BuildFileReach.scriptsConfiguring(setOf(":alpha"), view, files::get, files::containsKey, letterCase).refusal("beta/x.json", ":beta", "beta"),
            ).map { it != null }
        }
        for (named in listOf("file(\"Beta/src\")", "file('../BETA')", "\"\$rootDir/Beta\"", "\"-Dx=Beta/src\"", "file(\"..\\\\Beta\\\\src\")")) {
            assertEquals(listOf(true, true), kept(named, LetterCase.IGNORED), named)
            assertEquals(listOf(false, false), kept(named, LetterCase.TOLD_APART), named)
        }
        // The change spells it `beta`, the build and its script `Beta`; no quote or separator follows.
        val respelled = view(mapOf("" to ":", "alpha" to ":alpha", "beta" to ":beta", "Beta" to ":beta"), ":alpha")
        for (named in listOf("\"cd ../Beta && cat x\"", "\"cat Beta && x\"")) {
            val files = mapOf("settings.gradle.kts" to "include(\"alpha\")", "build.gradle.kts" to named)
            assertNotNull(BuildFileReach.refusal("beta/src/x.json", ":beta", false, respelled, files::get, files::containsKey, { emptyList() }, LetterCase.IGNORED), named)
        }
        // From the nested module's own name on, and a directory above it, listed whole.
        val nested = view(mapOf("" to ":", "alpha" to ":alpha", "libs/beta" to ":libs:beta"), ":alpha")
        for (named in listOf("\"\$shared/Beta\"", "file(\"Libs\")", "file(\"..\\\\Libs\\\\Beta\")")) {
            val files = mapOf("settings.gradle.kts" to "include(\"alpha\", \"libs:beta\")", "build.gradle.kts" to named)
            fun refusal(letterCase: LetterCase) = BuildFileReach.scriptsConfiguring(setOf(":alpha"), nested, files::get, files::containsKey, letterCase)
                .refusal("libs/beta/x.json", ":libs:beta", "libs/beta")
            assertNotNull(refusal(LetterCase.IGNORED), named)
            assertNull(refusal(LetterCase.TOLD_APART), named)
        }
        assertEquals(listOf(false, true), kept("read(\"X.JSON\")", LetterCase.IGNORED))
        assertEquals(listOf(false, false), kept("class Beta", LetterCase.IGNORED), "no path")
    }

    /** What keeps `libs/beta/data/x.json`, `:libs:beta` absent, by [files]; `:libs:alpha` is tested and reaches `:core`. */
    private fun scriptRefusal(vararg files: Pair<String, String?>): String? {
        val texts = mapOf<String, String?>("settings.gradle" to "include ':core', ':libs:alpha', ':libs:beta'") + files
        val dirs = mapOf("" to ":", "core" to ":core", "libs" to ":libs", "libs/alpha" to ":libs:alpha", "libs/beta" to ":libs:beta", "other" to ":other")
        return BuildFileReach.scriptsConfiguring(setOf(":core", ":libs:alpha"), view(dirs, ":libs:alpha"), texts::get, texts::containsKey)
            .refusal("libs/beta/data/x.json", ":libs:beta", "libs/beta")
    }

    @Test
    fun `no script that configures the task's modules naming the file or its module lets it drop`() {
        assertNull(scriptRefusal())
        assertNull(
            scriptRefusal(
                "settings.gradle" to "apply from: 'gradle/modules.gradle'",
                "gradle/modules.gradle" to "include ':libs:beta'",
                "core/build.gradle.kts" to "apply from: \"\$rootDir/gradle/a.gradle\"\napply from: \"\${rootProject.projectDir}/gradle/a.gradle\"",
                "gradle/a.gradle" to "def lib = \"\${rootProject.projectDir}/gradle\"\napply from: \"\${lib}/b.gradle\", to: ext\napply plugin: 'java'",
                "gradle/b.gradle" to "def libs = new File(buildscript.sourceFile.parentFile, 'lib')\napply from: \"\${libs}/c.gradle\"\n",
                "gradle/lib/c.gradle" to "// nothing\n",
                "libs/alpha/build.gradle.kts" to "apply(from = \"../common.gradle.kts\")\napply { from(\"\$projectDir/own.gradle\") }",
                "libs/common.gradle.kts" to "plugins { id(\"x\") apply false }\ncopy { from(\"y\") }",
                "libs/alpha/own.gradle" to "",
                "libs/beta/build.gradle.kts" to "file('data/x.json')",
            )
        )
    }

    @Test
    fun `a script that configures a module the task reaches, and names the file or its module, keeps it`() {
        listOf(
            "file(\"../beta/data\")", "file(\"\$rootDir/libs/beta/data\")", "file('beta/data')", "fileTree('beta')",
            "file(dir + '/x.json')", "project(':libs:beta').version", "projects.libs.beta",
            "fileTree(\"\$shared/beta/data\")", "new File(libs, '/beta/data')", "file('./beta/data')", "fileTree(\"\$rootDir/libs\")",
            "fileTree('..')", "fileTree(rootDir) { include '**/*.json' }", "fileTree(dir: rootProject.projectDir)", "rootDir.eachFileRecurse { }",
            "fileTree(rootProject.rootDir) { include '**/*.json' }", "fileTree(\"\${rootProject.rootDir}\")", "fileTree(\"\$rootDir/\")",
            "fileTree(\"\$projectDir/..\")", "projectDir.parentFile.listFiles()", "rootProject.fileTree('.')", "copy { from(rootDir) { include '**/*.json' } }",
            "Files.walk(rootDir.toPath())",
        ).forEach { reading ->
            listOf(
                "settings.gradle", "build.gradle.kts", "core/build.gradle.kts", "libs/build.gradle.kts", "libs/alpha/build.gradle.kts",
            ).forEach { script -> assertNotNull(scriptRefusal(script to "$reading\n"), "$script: $reading") }
            assertNotNull(
                scriptRefusal(
                    "core/build.gradle.kts" to "apply from: 'more.gradle'", "core/more.gradle" to "apply from: 'most.gradle'",
                    "core/most.gradle" to reading,
                ),
                "applied: $reading",
            )
        }
    }

    @Test
    fun `a settings declaration that reads a file names it, and a property holding its path does`() {
        listOf(
            "include(file('libs/beta/data').list())", "include ':core'; ext.v = fileTree('beta/data')",
            "includeModules 'x.json'", "project(':libs:beta').name = file('beta/name.txt').text",
        ).forEach { settings -> assertNotNull(scriptRefusal("settings.gradle" to settings), settings) }
        assertNotNull(scriptRefusal("gradle.properties" to "a=1\ndata.dir = libs/beta/data\n"))
        assertNotNull(scriptRefusal("libs/alpha/gradle.properties" to "data.dir: ../beta/data\n"))
        assertNull(scriptRefusal("gradle.properties" to "a=1\n# libs/beta\n"))
        assertNotNull(scriptRefusal("settings.gradle" to "project(':libs:beta').projectDir = file('libs/beta'); ext.v = file('libs/beta/data').list()"))
        assertNull(scriptRefusal("settings.gradle" to "include ':core', // the core\n    ':libs:beta' // beta\n"))
        assertNull(scriptRefusal("settings.gradle" to "include(':core',\n    ':libs:beta')\nproject(':libs:beta').projectDir = file('libs/beta')\n"))
    }

    @Test
    fun `an unreached project's script that reaches another project keeps the file, its own or one that names it`() {
        val reading = "file('x').text"
        listOf(
            "rootProject.ext.v = $reading", "rootProject.ext { v = $reading }", "gradle.ext.v = $reading",
            "project(':libs:alpha') { ext.v = $reading }", "project(':libs:alpha').tasks.named('test') { environment 'V', $reading }",
            "rootProject.extra.set('v', $reading)", "allprojects { ext.v = $reading }", "System.setProperty('v', $reading)",
            "def versions = rootProject.ext.versions\nversions.b = $reading", "rootProject.property('versions')['b'] = $reading",
            "(rootProject.property(\"versions\") as MutableMap<String, String>)[\"b\"] = $reading", "rootProject.ext.versions\n    .put('b', $reading)",
            "rootProject.findProperty('versions')?.put('b', $reading)", "share($reading, project(':core'))",
            "val v by rootProject.extra($reading)", "with(rootProject) { extra[\"v\"] = $reading }", "def r = rootProject\nr.ext.v = $reading",
            "getRootProject().ext.v = $reading", "rootProject.ext.versions << $reading", "rootProject.setVersion($reading)",
            "rootProject.ext.set 'v', $reading", "project(':libs:alpha').test.systemProperty 'v', $reading", "project(path: ':libs:alpha').ext.v = $reading",
            "def a = project(':libs:alpha')\na.ext.v = $reading", "rootProject.ext.v = new YamlSlurper().parse(file('v.yml')).v",
        ).forEach { script ->
            assertNotNull(scriptRefusal("libs/beta/build.gradle.kts" to script), script)
            assertNotNull(scriptRefusal("other/build.gradle.kts" to "// :libs:beta\n$script"), "another's: $script")
            assertNull(scriptRefusal("other/build.gradle.kts" to script), "another's that names neither: $script")
        }
        assertNotNull(scriptRefusal("other/build.gradle.kts" to "apply from: \"\$rootDir/v.gradle\"", "v.gradle" to "rootProject.ext.v = file(\"\$rootDir/libs/beta/v\").text"))
        assertNotNull(scriptRefusal("other/build.gradle.kts" to "apply from: script"))
        assertNotNull(scriptRefusal("libs/beta/build.gradle.kts" to "apply from: 'v.gradle'", "libs/beta/v.gradle" to "rootProject.ext.v = $reading"))
        listOf(
            "dependencies {\n    api project(':core'),\n        project(':libs:alpha')\n}", "shadowJar { dependencies { include(project(':libs:beta')) } }",
            "dependencies { shadow project(path: ':core', configuration: 'shadow')\n}",
            "file(\"\${project.rootProject.projectDir}/docs\")", "ext.v = $reading", "if (!rootProject.hasProperty('noLint')) { ext.v = $reading }",
            "dependencies { implementation(project(':core')) }\next.v = $reading",
        ).forEach { script -> assertNull(scriptRefusal("libs/beta/build.gradle.kts" to script), script) }
    }

    /** `core` is reached and has an `x.json` of its own; the file asked about is another project's. */
    @Test
    fun `a project's script that names a file of its own project does not name another's of that name`() {
        assertNull(scriptRefusal("core/build.gradle.kts" to "tasks.lint { inputs.files('y.json', 'x.json') }\ndef own = project.file(\"x.json\")"))
        listOf(
            "core/build.gradle.kts" to "new File(dir, 'x.json').text", "core/build.gradle.kts" to "files(dir, 'x.json')",
            "core/build.gradle.kts" to "subprojects { file('x.json') }", "build.gradle.kts" to "file('x.json')",
            "core/build.gradle.kts" to "p.file('x.json')",
        ).forEach { (script, text) -> assertNotNull(scriptRefusal(script to text), "$script: $text") }
    }

    @Test
    fun `a build with no settings script, or a reached module whose script is not known, keeps the file`() {
        val dirs = mapOf("" to ":", "alpha" to ":alpha", "beta" to ":beta")
        val unknown = object : ClasspathView by view(dirs, ":alpha") {
            override val buildFiles = mapOf(":beta" to "beta/build.gradle.kts")
        }
        fun refusal(view: ClasspathView, vararg files: String) =
            BuildFileReach.scriptsConfiguring(setOf(":alpha"), view, { "" }, files::contains).refusal("beta/x.json", ":beta", "beta")

        assertNotNull(refusal(view(dirs, ":alpha")))
        assertNotNull(refusal(unknown, "settings.gradle"))
        assertNull(refusal(view(dirs, ":alpha"), "settings.gradle"))
    }

    @Test
    fun `a script applied by a project as well as the settings names the module it declares`() {
        assertNotNull(
            scriptRefusal(
                "settings.gradle" to "apply from: 'modules.gradle'", "build.gradle.kts" to "apply(from = \"modules.gradle\")",
                "modules.gradle" to "include ':libs:beta'",
            )
        )
    }

    @Test
    fun `a script that cannot be read, or an applied one that cannot be told or found, keeps the file`() {
        assertNotNull(scriptRefusal("core/build.gradle.kts" to null))
        listOf(
            "apply from: 'missing.gradle'", "apply from: \"\$scripts/a.gradle\"", "apply from: file('a.gradle')", "apply(from = script)",
            "apply from: 'a' + '.gradle'", "apply from: 'https://example.com/a.gradle'", "apply from: '/opt/a.gradle'",
            "apply {\n    from(uri(\"a.gradle\"))\n}", "apply(\n    mapOf(\"from\" to script)\n)", "apply plugin: 'java',\n    from: script",
            "def lib = '.'\nlib = file('x')\napply from: \"\$lib/a.gradle\"", "def lib = '.' + x\napply from: \"\$lib/a.gradle\"",
            "def lib = '.'\nlib += '/x'\napply from: \"\$lib/a.gradle\"", "def args = [from: script]\napply args", "project.apply(args)",
            "apply args // shared", "apply(scripts.common)", "apply(commonScript())", "subprojects { p -> p.apply(args) }",
            "apply plugin: 'java', // base\n    from: script", "project.apply from: script", "apply from: '../a.gradle'",
        ).forEach { applying ->
            assertNotNull(scriptRefusal("build.gradle.kts" to applying, "a.gradle" to "", "core/a.gradle" to ""), applying)
        }
        // Readable, so the refusals above are theirs.
        assertNull(
            scriptRefusal(
                "build.gradle.kts" to "// what we apply here\nnew Conventions().apply(project)\nplugins { id 'x' apply false }\napply from: 'a.gradle'",
                "a.gradle" to "",
            )
        )
    }

    private fun view(dirs: Map<String, String>, own: String) = object : ClasspathView {
        override val rootDir = File("/repo")
        override val moduleDirs = dirs
        override val buildDirs = emptyMap<String, String>()
        override val dependencyHomes = emptyMap<String, File>()
        override val ownPath = own
        override val buildFiles = dirs.entries.associate { (dir, path) -> path to if (dir.isEmpty()) "build.gradle.kts" else "$dir/build.gradle.kts" }
        override fun classpathFiles() = emptySet<File>()
        override fun testOutputFiles() = emptySet<File>()
        override fun compileTimeFiles() = emptySet<File>()
        override fun declaredModules() = emptySet<String>()
        override fun jacocoVersion(): String? = null
        override fun jacocoSetting() = ""
        override fun testJvm(): Int? = null
        override fun agentCeiling(): String? = null
    }

    private companion object {
        const val SCRIPT = "plugins { java }\n"
    }
}
