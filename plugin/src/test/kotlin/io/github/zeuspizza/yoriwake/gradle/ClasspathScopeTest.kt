package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathScope
import io.github.zeuspizza.yoriwake.gradle.change.establish
import io.github.zeuspizza.yoriwake.gradle.facts.SourceSetLayout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The narrowing rule that starts from presence rather than absence: the cut may remove only files
 * that cannot reach the task's JVM as a class or by path; everything else keeps forcing.
 */
class ClasspathScopeTest {

    private val modules = mapOf(
        "" to ":",
        "core" to ":core",
        "webserver" to ":webserver",
        "jdbc" to ":jdbc",
        "jdbc-h2" to ":jdbc-h2",
        "ui" to ":ui",
    )

    private val onlyCore = setOf(":core")

    /** No compiled class names any path, so only the classpath decides. */
    private val nothingNamed: (Collection<String>) -> Set<String>? = { emptySet() }

    @Test
    fun `drops another module's class sources`() {
        val result = ClasspathScope.restrict(
            listOf("webserver/src/main/java/io/kestra/webserver/Api.java", "ui/src/main/kotlin/io/kestra/ui/Page.kt"),
            modules,
            onlyCore,
            nothingNamed,
        )

        assertTrue(result.kept.isEmpty())
        assertEquals(2, result.dropped.size)
    }

    @Test
    fun `keeps another module's files that compile to no class`() {
        // A resource, a front-end component, a golden file: none reaches the JVM as a class, and a
        // test or the build can read any of them by a path no compiled class holds.
        val paths = listOf(
            "ui/src/components/Flow.vue",
            "webserver/src/main/resources/application.yml",
            "webserver/src/test/resources/golden/flow.json",
        )

        val result = ClasspathScope.restrict(paths, modules, onlyCore, nothingNamed)

        assertEquals(paths, result.kept)
        assertTrue(result.dropped.isEmpty())
    }

    @Test
    fun `keeps the sources of a module that is on the classpath`() {
        val result = ClasspathScope.restrict(
            listOf("core/src/main/java/io/kestra/core/utils/WindowsUtils.java"),
            modules,
            onlyCore,
            nothingNamed,
        )

        assertEquals(1, result.kept.size)
    }

    @Test
    fun `keeps another module's build script, because it can change this task's dependencies`() {
        val result = ClasspathScope.restrict(
            listOf("webserver/build.gradle", "settings.gradle", "gradle/libs.versions.toml"),
            modules,
            onlyCore,
            nothingNamed,
        )

        assertEquals(3, result.kept.size)
        assertTrue(result.dropped.isEmpty())
    }

    @Test
    fun `keeps anything it cannot attribute to a module`() {
        val result = ClasspathScope.restrict(
            listOf("README.md", ".github/labeler.yml", "somewhere/else/entirely.txt"),
            modules,
            onlyCore,
            nothingNamed,
        )

        assertEquals(3, result.kept.size)
    }

    @Test
    fun `keeps a file in a module directory that is not under src`() {
        // Generated output, a Dockerfile, a module-level config file: the src convention is what
        // this rule understands, and a module that does not follow it keeps forcing.
        val result = ClasspathScope.restrict(listOf("webserver/Dockerfile"), modules, onlyCore, nothingNamed)

        assertEquals(listOf("webserver/Dockerfile"), result.kept)
    }

    @Test
    fun `a nested module name is not swallowed by its neighbour`() {
        // :jdbc and :jdbc-h2 sit side by side. Prefix matching on the directory alone would let
        // "jdbc" own "jdbc-h2/src/...", so a present :jdbc would vouch for an absent :jdbc-h2.
        val result = ClasspathScope.restrict(
            listOf("jdbc-h2/src/main/java/io/kestra/H2.java"),
            modules,
            setOf(":core", ":jdbc"),
            nothingNamed,
        )

        assertEquals(1, result.dropped.size)
    }

    @Test
    fun `a classpath it could not establish drops nothing`() {
        // An empty set means "we could not find out", never "no module is present". The second
        // reading would drop every module's sources at once.
        val paths = listOf("ui/src/components/Flow.vue", "core/src/main/java/A.java")

        val result = ClasspathScope.restrict(paths, modules, emptySet(), nothingNamed)

        assertEquals(paths, result.kept)
        assertTrue(result.dropped.isEmpty())
    }

    @Test
    fun `the root project never owns a file by itself`() {
        // Its directory is a prefix of every path in the repository. If it owned them, one absent
        // root project would drop the whole change set.
        val result = ClasspathScope.restrict(listOf("core/src/main/java/A.java"), modules, onlyCore, nothingNamed)

        assertEquals(1, result.kept.size)
    }

    @Test
    fun `a sibling's file a compiled class names is kept`() {
        // A source in a module the JVM never loads is still a file a test can open by path.
        // Dropping it on the strength of the classpath would skip the test that reads it.
        val fixture = "ui/src/test/java/io/kestra/ui/Fixture.java"
        val page = "ui/src/main/kotlin/io/kestra/ui/Page.kt"

        val result = ClasspathScope.restrict(listOf(fixture, page), modules, onlyCore) { setOf(fixture) }

        assertEquals(listOf(fixture), result.kept)
        assertEquals(listOf(page), result.dropped)
    }

    @Test
    fun `a sibling resource in real bytecode is kept, and a source sharing only its single names drops`(
        @TempDir dir: File,
    ) {
        // The rule the lambda stands in for, end to end: a test class holding the relative path it
        // reads, as `Path.of("../ui/src/main/resources/golden/flow.json")` compiles to. It names
        // `src` and `main` too, but a class source counts as named only by a path of two or more
        // segments, so another module's Kotlin source still drops.
        File(dir, "pkg").mkdirs()
        File(dir, "pkg/GoldenTest.class")
            .writeBytes("..../ui/src/main/resources/golden/flow.json..".toByteArray())
        val paths = listOf("ui/src/main/resources/golden/flow.json", "webserver/src/main/kotlin/Flow.kt")

        val result = ClasspathScope.restrict(paths, modules, onlyCore) { candidates ->
            TaskArtifacts(listOf(dir), emptyList()).pathsNamedInClasses(candidates, TaskArtifacts.Naming.CLASS_SOURCE)
        }

        assertEquals(listOf("ui/src/main/resources/golden/flow.json"), result.kept)
        assertEquals(listOf("webserver/src/main/kotlin/Flow.kt"), result.dropped)
    }

    @Test
    fun `a sibling path no real bytecode names is dropped`(@TempDir dir: File) {
        File(dir, "pkg").mkdirs()
        File(dir, "pkg/ThingTest.class")
            .writeBytes("..dev/core/ThingTest..java/lang/Object..org/junit/jupiter/api/Test..".toByteArray())

        val result = ClasspathScope.restrict(
            listOf("webserver/src/main/kotlin/kestra/Api.kt"), modules, onlyCore,
            TaskArtifacts(listOf(dir), emptyList())::pathsNamedInClasses,
        )

        assertTrue(result.kept.isEmpty())
        assertEquals(listOf("webserver/src/main/kotlin/kestra/Api.kt"), result.dropped)
    }

    @Test
    fun `compiled classes it could not search drop nothing`() {
        // "Could not ask which paths are named" is not "none are"; the second reading drops
        // everything.
        val paths = listOf("ui/src/components/Flow.vue", "webserver/src/main/java/Api.java")

        val unanswered = ClasspathScope.restrict(paths, modules, onlyCore) { null }
        val threw = ClasspathScope.restrict(paths, modules, onlyCore) { error("no artifacts") }

        assertEquals(paths, unanswered.kept)
        assertTrue(unanswered.dropped.isEmpty())
        assertEquals(paths, threw.kept)
        assertTrue(threw.dropped.isEmpty())
    }

    /** Every fact a build file or another `src` file needs, each clearing it. */
    private fun clearing(
        reached: Set<String>? = emptySet(),
        named: Set<String>? = emptySet(),
        refusal: String? = null,
        ownBuild: Set<String> = emptySet(),
        loose: String? = null,
    ) = ClasspathScope.Others(
        buildFiles = modules.values.associateWith { path -> path.removePrefix(":").let { if (it.isEmpty()) "build.gradle.kts" else "$it/build.gradle.kts" } },
        reached = { reached },
        named = { named },
        refusal = { _, _, _ -> refusal },
        ownBuild = { it in ownBuild },
        looseRefusal = { _, _, _ -> loose },
    )

    @Test
    fun `a sibling's build file and resource drop when every fact clears them`() {
        val paths = listOf("webserver/build.gradle.kts", "webserver/src/main/resources/application.yml")

        val result = ClasspathScope.restrict(paths, modules, onlyCore, nothingNamed, clearing())

        assertTrue(result.kept.isEmpty())
        assertEquals(paths, result.dropped)
        assertEquals(paths, result.droppedFiles)
    }

    @Test
    fun `a sibling's build file or resource is kept when any fact is unknown or refuses`() {
        val paths = listOf("webserver/build.gradle.kts", "webserver/src/main/resources/application.yml")
        val holding = listOf(
            clearing(reached = null),
            clearing(reached = setOf(":webserver")),
            clearing(named = null),
            clearing(named = paths.toSet()),
            clearing(refusal = "it names allprojects"),
            ClasspathScope.Others(emptyMap(), { error("no graph") }, { emptySet() }, { _, _, _ -> null }, { false }, { _, _, _ -> null }),
            ClasspathScope.Others(emptyMap(), { emptySet() }, { error("no artifacts") }, { _, _, _ -> null }, { false }, { _, _, _ -> null }),
            ClasspathScope.Others(emptyMap(), { emptySet() }, { emptySet() }, { _, _, _ -> error("unreadable") }, { false }, { _, _, _ -> null }),
        )

        holding.forEach { others ->
            val result = ClasspathScope.restrict(paths, modules, onlyCore, nothingNamed, others)
            assertEquals(paths, result.kept)
        }
    }

    @Test
    fun `a sibling's file outside src drops when every fact clears it, and is kept when one refuses`() {
        val paths = listOf("webserver/Dockerfile", "webserver/third_party/api.proto")
        fun kept(others: ClasspathScope.Others) = ClasspathScope.restrict(paths, modules, onlyCore, nothingNamed, others).kept

        assertEquals(emptyList(), kept(clearing()))
        listOf(
            clearing(loose = "a test JVM read it"),
            clearing(reached = setOf(":webserver")),
            clearing(named = paths.toSet()),
            clearing(refusal = "settings.gradle names its module"),
            clearing(ownBuild = setOf("webserver")),
            ClasspathScope.Others(clearing().buildFiles, { emptySet() }, { emptySet() }, { _, _, _ -> null }, { false }, { _, _, _ -> error("unreadable") }),
        ).forEach { others -> assertEquals(paths, kept(others)) }
    }

    @Test
    fun `what a file outside src must clear besides is not asked of a build file or a file under src`() {
        val paths = listOf("webserver/build.gradle.kts", "webserver/src/main/resources/application.yml")

        assertEquals(paths, ClasspathScope.restrict(paths, modules, onlyCore, nothingNamed, clearing(loose = "no")).dropped)
    }

    @Test
    fun `a Maven module's file outside src, or one of a module with no known build file, is kept`() {
        val path = "webserver/Dockerfile"
        listOf(mapOf(":webserver" to "webserver/pom.xml"), emptyMap()).forEach { buildFiles ->
            val others = ClasspathScope.Others(buildFiles, { emptySet() }, { emptySet() }, { _, _, _ -> null }, { false }, { _, _, _ -> null })
            assertEquals(listOf(path), ClasspathScope.restrict(listOf(path), modules, onlyCore, nothingNamed, others).kept)
        }
    }

    @Test
    fun `a file under a directory with its own settings script keeps forcing`() {
        val path = "webserver/src/test/resources/project/src/main/resources/x.txt"

        val result = ClasspathScope.restrict(
            listOf(path), modules, onlyCore, nothingNamed, clearing(ownBuild = setOf("webserver/src/test/resources/project")),
        )

        assertEquals(listOf(path), result.kept)
    }

    @Test
    fun `a nested module's file is that module's, so a reached parent does not vouch for it`() {
        val nested = modules + ("webserver/admin" to ":webserver:admin")

        val result = ClasspathScope.restrict(
            listOf("webserver/admin/src/main/resources/a.yml"), nested, onlyCore, nothingNamed,
            clearing(reached = setOf(":webserver:admin")),
        )

        assertEquals(listOf("webserver/admin/src/main/resources/a.yml"), result.kept)
    }

    @Test
    fun `a class source drops as before whatever the facts for other files say`() {
        val source = "webserver/src/main/java/io/kestra/webserver/Api.java"

        listOf(null, clearing(reached = null), clearing(named = null), clearing(refusal = "no")).forEach { others ->
            val result = ClasspathScope.restrict(listOf(source), modules, onlyCore, nothingNamed, others)
            assertEquals(listOf(source), result.dropped)
            assertTrue(result.droppedFiles.isEmpty())
        }
    }

    @Test
    fun `a sibling's POM drops like a build script, and is kept when a fact is unknown`() {
        val poms = mapOf(":webserver" to "webserver/pom.xml")
        fun others(reached: Set<String>?) = ClasspathScope.Others(poms, { reached }, { emptySet() }, { _, _, _ -> null }, { false }, { _, _, _ -> null })

        assertEquals(listOf("webserver/pom.xml"), ClasspathScope.restrict(listOf("webserver/pom.xml"), modules, onlyCore, nothingNamed, others(emptySet())).dropped)
        assertEquals(listOf("webserver/pom.xml"), ClasspathScope.restrict(listOf("webserver/pom.xml"), modules, onlyCore, nothingNamed, others(null)).kept)
    }

    /** `core`'s test class, which no classpath entry of `webserver`'s task carries, cleared by every gate. */
    private val upstreamTest = "core/src/test/java/io/kestra/core/ATest.java"

    private fun loadability(
        compiled: (String) -> List<String>? = { listOf("io.kestra.core.ATest", "io.kestra.core.ATest\$Nested") },
        carried: Set<String>? = emptySet(),
        namedInClasses: Set<String>? = emptySet(),
        namedInResources: Set<String>? = emptySet(),
        readAsSource: Set<String>? = emptySet(),
        loaded: Set<String>? = emptySet(),
        handsOver: Boolean? = false,
        unobservedJvm: Boolean? = false,
        uncompiled: (String) -> List<String>? = { null },
        touchesComplete: Boolean? = null,
    ) = ClasspathScope.Loadability(
        compiled, { carried }, { namedInClasses }, { namedInResources }, { readAsSource }, { loaded }, { handsOver }, { unobservedJvm },
        uncompiled, { touchesComplete },
    )

    private fun unloadable(loadability: ClasspathScope.Loadability, paths: List<String> = listOf(upstreamTest)) =
        ClasspathScope.unloadable(paths, modules, setOf(":core", ":webserver"), loadability)

    @Test
    fun `a class source whose classes no classpath entry carries drops`() {
        assertEquals(listOf(upstreamTest), unloadable(loadability()))
    }

    @Test
    fun `a class source one of whose classes a classpath entry carries stays`() {
        // A test-jar, a stale tests jar in the local repository, or a test fixture handed over.
        assertEquals(emptyList(), unloadable(loadability(carried = setOf("io.kestra.core.ATest\$Nested"))))
    }

    @Test
    fun `a class source whose compiled output cannot be found stays`() {
        assertEquals(emptyList(), unloadable(loadability(compiled = { null })))
        assertEquals(emptyList(), unloadable(loadability(compiled = { emptyList() })))
    }

    @Test
    fun `a class source a gate names or cannot answer for stays`() {
        val kept = mapOf(
            "named by a class" to loadability(namedInClasses = setOf(upstreamTest)),
            "named by a resource" to loadability(namedInResources = setOf("io.kestra.core.ATest")),
            "read as a source" to loadability(readAsSource = setOf(upstreamTest)),
            "a class of it loaded" to loadability(loaded = setOf("io.kestra.core.ATest\$Nested")),
            "loads unknown" to loadability(loaded = null),
            "its module handed over" to loadability(handsOver = true),
            "an unobserved JVM" to loadability(unobservedJvm = true),
            "carried unknown" to loadability(carried = null),
            "classes unknown" to loadability(namedInClasses = null),
            "resources unknown" to loadability(namedInResources = null),
            "reads unknown" to loadability(readAsSource = null),
            "handed paths unknown" to loadability(handsOver = null),
            "JVM runner unknown" to loadability(unobservedJvm = null),
        )
        kept.forEach { (why, loadability) -> assertEquals(emptyList(), unloadable(loadability), why) }
    }

    @Test
    fun `only class sources of modules on the classpath are judged`() {
        val paths = listOf("ui/src/main/java/io/kestra/ui/Page.java", "core/src/test/resources/a.txt", "build.gradle.kts")

        assertEquals(emptyList(), unloadable(loadability(), paths))
    }

    /** [upstreamTest] never compiled: only the names its source gives. */
    private fun neverCompiled(
        carried: Set<String>? = emptySet(),
        namedInClasses: Set<String>? = emptySet(),
        namedInResources: Set<String>? = emptySet(),
        readAsSource: Set<String>? = emptySet(),
        loaded: Set<String>? = emptySet(),
        handsOver: Boolean? = false,
        unobservedJvm: Boolean? = false,
        uncompiled: (String) -> List<String>? = { listOf("io.kestra.core.ATest") },
    ) = loadability({ null }, carried, namedInClasses, namedInResources, readAsSource, loaded, handsOver, unobservedJvm, uncompiled)

    @Test
    fun `a class source never compiled drops by the names its source gives`() {
        assertEquals(listOf(upstreamTest), unloadable(neverCompiled()))
        assertEquals(listOf(upstreamTest), unloadable(loadability(compiled = { emptyList() }, uncompiled = { listOf("io.kestra.core.ATest") })))
    }

    @Test
    fun `a class source never compiled stays when a gate names it, cannot answer, or its names cannot be had`() {
        val kept = mapOf(
            "carried" to neverCompiled(carried = setOf("io.kestra.core.ATest")),
            "named by a class" to neverCompiled(namedInClasses = setOf(upstreamTest)),
            "named by a resource" to neverCompiled(namedInResources = setOf("io.kestra.core.ATest")),
            "read as a source" to neverCompiled(readAsSource = setOf(upstreamTest)),
            "loaded" to neverCompiled(loaded = setOf("io.kestra.core.ATest")),
            "its module handed over" to neverCompiled(handsOver = true),
            "an unobserved JVM" to neverCompiled(unobservedJvm = true),
            "carried unknown" to neverCompiled(carried = null),
            "loads unknown" to neverCompiled(loaded = null),
            "no names" to neverCompiled(uncompiled = { null }),
            "names throw" to neverCompiled(uncompiled = { error("unreadable") }),
        )
        kept.forEach { (why, loadability) -> assertEquals(emptyList(), unloadable(loadability), why) }
    }

    private fun judged(loadability: ClasspathScope.Loadability, paths: List<String> = listOf(upstreamTest)) =
        ClasspathScope.judgeUnloadable(paths, modules, setOf(":core", ":webserver"), loadability)

    @Test
    fun `a dropped class source carries no reason`() {
        val judgement = judged(loadability())

        assertEquals(listOf(upstreamTest), judgement.dropped)
        assertEquals(emptyMap(), judgement.kept)
    }

    @Test
    fun `a kept class source says the first gate that kept it`() {
        val kept = listOf(
            ClasspathScope.UNOBSERVED_JVM to loadability(unobservedJvm = true),
            ClasspathScope.UNANSWERED to loadability(unobservedJvm = null),
            ClasspathScope.NOT_COMPILED to loadability(compiled = { emptyList() }),
            ClasspathScope.CARRIED to loadability(carried = setOf("io.kestra.core.ATest\$Nested")),
            ClasspathScope.UNANSWERED to loadability(carried = null),
        )
        kept.forEach { (reason, loadability) ->
            assertEquals(ClasspathScope.Judgement(emptyList(), mapOf(upstreamTest to listOf(reason))), judged(loadability), reason)
        }
    }

    @Test
    fun `a kept class source lists every last-stage check that kept it, in check order`() {
        val judgement = judged(loadability(namedInClasses = setOf(upstreamTest), readAsSource = setOf(upstreamTest), touchesComplete = true))

        assertEquals(mapOf(upstreamTest to listOf(ClasspathScope.NAMED_IN_CLASS, ClasspathScope.READ_AS_SOURCE)), judgement.kept)
        assertEquals(
            listOf(ClasspathScope.HANDED_PATH),
            judged(loadability(handsOver = true)).kept[upstreamTest],
        )
        assertEquals(
            listOf(ClasspathScope.NAMED_IN_RESOURCE, ClasspathScope.LOADED, ClasspathScope.UNANSWERED),
            judged(loadability(namedInResources = setOf("io.kestra.core.ATest"), loaded = setOf("io.kestra.core.ATest"), handsOver = null, touchesComplete = true))
                .kept[upstreamTest],
        )
    }

    @Test
    fun `a read or a load is marked when the map could not say which names it touched`() {
        listOf(false, null).forEach { complete ->
            assertEquals(
                listOf("read-as-source (touches incomplete)", "loaded (touches incomplete)"),
                judged(loadability(readAsSource = setOf(upstreamTest), loaded = setOf("io.kestra.core.ATest"), touchesComplete = complete))
                    .kept[upstreamTest],
            )
        }
    }

    @Test
    fun `a last-stage check that cannot answer leaves its candidates unanswered`() {
        val unanswered = listOf(
            loadability(namedInClasses = null),
            loadability(namedInClasses = setOf(upstreamTest), namedInResources = null),
            loadability(readAsSource = null),
            loadability(loaded = null),
        )
        unanswered.forEach { loadability ->
            assertEquals(mapOf(upstreamTest to listOf(ClasspathScope.UNANSWERED)), judged(loadability).kept)
        }
    }

    @Test
    fun `one call drops one path and says why it kept another`() {
        val other = "webserver/src/test/java/io/kestra/webserver/BTest.java"
        val judgement = judged(
            loadability(compiled = { path -> if (path == other) listOf("io.kestra.webserver.BTest") else listOf("io.kestra.core.ATest") }, namedInClasses = setOf(other)),
            listOf(upstreamTest, other),
        )

        assertEquals(ClasspathScope.Judgement(listOf(upstreamTest), mapOf(other to listOf(ClasspathScope.NAMED_IN_CLASS))), judgement)
    }

    @Test
    fun `a check that throws keeps every owned path, unanswered`() {
        val other = "webserver/src/test/java/io/kestra/webserver/BTest.java"
        val failing = ClasspathScope.Loadability(
            { listOf("io.kestra.core.ATest") }, { error("unreadable") }, { emptySet() }, { emptySet() }, { emptySet() }, { emptySet() },
            { false }, { false },
        )
        val judgement = judged(failing, listOf(upstreamTest, other))

        assertEquals(ClasspathScope.Judgement(emptyList(), mapOf(upstreamTest to listOf("unanswered"), other to listOf("unanswered"))), judgement)
    }

    @Test
    fun `a path the gates never judge carries no reason`() {
        val paths = listOf("ui/src/test/java/io/kestra/ui/PageTest.java", "core/src/test/resources/io/kestra/core/ASpec.groovy")

        assertEquals(ClasspathScope.Judgement(emptyList(), emptyMap()), judged(loadability(), paths))
    }

    /** `core` with a `main` and a `test` source set, `webserver` with its `main` one; `webserver`'s task. */
    private class Build(val dir: File) {
        val coreBuild = File(dir, "core/build")
        val webBuild = File(dir, "webserver/build")
        val testOutput = File(coreBuild, "classes/java/test")
        var sourceSets = mapOf(
            "core" to listOf(
                SourceSetLayout("main", listOf("core/src/main/java", "core/src/main/resources"), listOf(File(coreBuild, "classes/java/main"))),
                SourceSetLayout("test", listOf("core/src/test/java", "core/src/test/kotlin", "core/src/test/resources"), listOf(testOutput, File(coreBuild, "resources/test"))),
            ),
            "webserver" to listOf(SourceSetLayout("main", listOf("webserver/src/main/java"), listOf(File(webBuild, "classes/java/main")))),
        )
        var entries = listOf(File(coreBuild, "classes/java/main"), File(webBuild, "classes/java/test"))
        var compiledFrom: (String, String, String) -> List<String>? = { _, _, _ -> emptyList() }

        fun names(path: String = "core/src/test/java/io/kestra/core/ATest.java", packageName: String? = "io.kestra.core") =
            ClasspathScope.uncompiledNames(
                path, packageName, mapOf("core" to ":core", "webserver" to ":webserver", "jdbc" to ":jdbc"), sourceSets, entries,
                listOf(coreBuild.path, webBuild.path, File(dir, "jdbc/build").path), compiledFrom,
            )
    }

    @Test
    fun `a never-compiled test source of another module is named from its package and file name`(@TempDir dir: File) {
        val build = Build(dir)
        val asked = mutableListOf<String>()
        build.compiledFrom = { buildDir, packageName, fileName -> asked += "$buildDir $packageName $fileName"; emptyList() }

        assertEquals(listOf("io.kestra.core.ATest"), build.names())
        // Only the build directories holding an entry are searched: `jdbc` has none.
        assertEquals(listOf("${build.coreBuild.path} io.kestra.core ATest.java", "${build.webBuild.path} io.kestra.core ATest.java"), asked)
        assertEquals(listOf("ATest"), build.names("core/src/test/java/ATest.java", ""))
    }

    @Test
    fun `a never-compiled Kotlin source is named by its file facade too`(@TempDir dir: File) {
        val build = Build(dir)

        assertEquals(listOf("io.kestra.core.Util", "io.kestra.core.UtilKt"), build.names("core/src/test/kotlin/io/kestra/core/Util.kt"))
    }

    @Test
    fun `a never-compiled source keeps forcing unless its source set alone is known and unreachable`(@TempDir dir: File) {
        val kept = mapOf<String, (Build) -> List<String>?>(
            "main source set" to { it.names("core/src/main/java/io/kestra/core/A.java") },
            "unknown package" to { it.names(packageName = null) },
            "no source set holds it" to { it.names("core/src/it/java/io/kestra/core/ATest.java") },
            "module without reported source sets" to { b -> b.sourceSets = b.sourceSets - "core"; b.names() },
            "a source set of another module compiles it too" to { b ->
                b.sourceSets = b.sourceSets + ("webserver" to listOf(SourceSetLayout("shared", listOf("core/src/test/java"), listOf(File(b.webBuild, "classes/java/shared")))))
                b.names()
            },
            "only another module's source set compiles it" to { b ->
                b.sourceSets = b.sourceSets - "core" + ("webserver" to listOf(SourceSetLayout("shared", listOf("core/src/test/java"), listOf(File(b.webBuild, "classes/java/shared")))))
                b.names()
            },
            "a source set with no output reported" to { b ->
                b.sourceSets = b.sourceSets + ("core" to listOf(SourceSetLayout("test", listOf("core/src/test/java"), emptyList())))
                b.names()
            },
            "its output is an entry" to { b -> b.entries = b.entries + b.testOutput; b.names() },
            "an entry holds its output" to { b -> b.entries = b.entries + File(b.coreBuild, "classes"); b.names() },
            "an entry lies under its output" to { b -> b.entries = b.entries + File(b.testOutput, "io/kestra"); b.names() },
            "its output is an entry, by another spelling" to { b -> b.entries = b.entries + File(b.coreBuild, "classes/java/../java/test/"); b.names() },
            "its output is an entry, in another letter case" to { b -> b.entries = b.entries + File(b.dir, "Core/build/classes/java/test"); b.names() },
            "a class compiled from it under a build directory an entry spells in another letter case" to { b ->
                b.entries = listOf(File(b.dir, "Webserver/build/classes/java/main"))
                b.compiledFrom = { buildDir, _, _ -> if (buildDir == b.webBuild.path) listOf("io.kestra.core.Renamed") else emptyList() }
                b.names()
            },
            "a class compiled from it under another module's build" to { b ->
                b.compiledFrom = { buildDir, _, _ -> if (buildDir == b.webBuild.path) listOf("io.kestra.core.Renamed") else emptyList() }
                b.names()
            },
            "a build directory with an entry that cannot be searched" to { b ->
                b.compiledFrom = { buildDir, _, _ -> if (buildDir == b.coreBuild.path) null else emptyList() }
                b.names()
            },
        )
        kept.forEach { (why, names) -> assertEquals(null, names(Build(dir)), why) }
    }

    @Test
    fun `a resource naming a never-compiled Kotlin file's facade keeps it`(@TempDir dir: File) {
        val path = "core/src/test/kotlin/io/kestra/core/Util.kt"
        val names = Build(dir).names(path)
        val judge = { inResources: Set<String> ->
            ClasspathScope.unloadable(listOf(path), modules, setOf(":core", ":webserver"), neverCompiled(namedInResources = inResources, uncompiled = { names }))
        }

        assertEquals(listOf(path), judge(emptySet()))
        assertEquals(emptyList(), judge(setOf("io.kestra.core.UtilKt")))
    }

    @Test
    fun `a never-compiled Scala source has no names, and a Groovy one its package and file name`(@TempDir dir: File) {
        val build = Build(dir)
        build.sourceSets = mapOf(
            "core" to listOf(SourceSetLayout("test", listOf("core/src/test/scala", "core/src/test/groovy"), listOf(build.testOutput))),
        )

        assertEquals(null, build.names("core/src/test/scala/io/kestra/core/ATest.scala"))
        assertEquals(listOf("io.kestra.core.ASpec"), build.names("core/src/test/groovy/io/kestra/core/ASpec.groovy"))
    }

    /** Every language's source directory with what it compiles, and pairs no compiler takes. */
    private val byLanguage = listOf("java", "kotlin", "groovy", "scala").flatMap { root ->
        listOf("java", "kt", "groovy", "scala").map { extension -> "webserver/src/test/$root/io/kestra/Api.$extension" }
    }

    @Test
    fun `another module's Groovy and Scala sources drop as its Java ones, whatever the facts for other files say`() {
        val sources = listOf(
            "webserver/src/test/groovy/io/kestra/ApiSpec.groovy", "webserver/src/main/groovy/io/kestra/Joint.java",
            "webserver/src/test/scala/unit/io/kestra/ApiTest.scala", "webserver/src/main/scala/io/kestra/Joint.java",
        )
        val refusing = clearing(named = sources.toSet(), refusal = "a script reaches it")

        assertEquals(sources, ClasspathScope.restrict(sources, modules, onlyCore, nothingNamed, refusing).dropped)
        val maven = mapOf("core" to "io.kestra:core", "webserver" to "io.kestra:webserver")
        assertEquals(sources, ClasspathScope.restrict(sources, maven, setOf("io.kestra:core"), nothingNamed, refusing).dropped)
        assertEquals(sources, ClasspathScope.restrict(sources, modules, onlyCore, { it.toSet() }, refusing).kept, "a class names them")
        assertEquals(emptyList(), ClasspathScope.restrict(sources, modules, onlyCore, nothingNamed, refusing).droppedFiles)
    }

    @Test
    fun `a class source and only a class source has a path name, or one path would leave a whole batch unanswered`() {
        val sources = byLanguage.filter { ClasspathScope.isClassSource(it, "webserver") }

        assertEquals(8, sources.size, "$sources")
        assertEquals(byLanguage.filter { ChangeDetection.pathName(it) != null }, sources)
    }
}
