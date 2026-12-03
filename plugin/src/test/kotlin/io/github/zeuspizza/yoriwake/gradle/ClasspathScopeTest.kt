package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathScope
import io.github.zeuspizza.yoriwake.gradle.change.establish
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
    ) = ClasspathScope.Others(
        buildFiles = modules.values.associateWith { path -> path.removePrefix(":").let { if (it.isEmpty()) "build.gradle.kts" else "$it/build.gradle.kts" } },
        reached = { reached },
        named = { named },
        refusal = { _, _, _ -> refusal },
        ownBuild = { it in ownBuild },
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
            ClasspathScope.Others(emptyMap(), { error("no graph") }, { emptySet() }, { _, _, _ -> null }, { false }),
            ClasspathScope.Others(emptyMap(), { emptySet() }, { error("no artifacts") }, { _, _, _ -> null }, { false }),
            ClasspathScope.Others(emptyMap(), { emptySet() }, { emptySet() }, { _, _, _ -> error("unreadable") }, { false }),
        )

        holding.forEach { others ->
            val result = ClasspathScope.restrict(paths, modules, onlyCore, nothingNamed, others)
            assertEquals(paths, result.kept)
        }
    }

    @Test
    fun `a sibling's file outside src, or not its build file, keeps forcing whatever the facts say`() {
        val paths = listOf(
            "webserver/gradle.properties",
            "webserver/scripts/common.gradle",
            "webserver/Dockerfile",
            "webserver/build.gradle",
        )

        val result = ClasspathScope.restrict(paths, modules, onlyCore, nothingNamed, clearing())

        assertEquals(paths, result.kept)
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
        fun others(reached: Set<String>?) = ClasspathScope.Others(poms, { reached }, { emptySet() }, { _, _, _ -> null }, { false })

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
    ) = ClasspathScope.Loadability(
        compiled, { carried }, { namedInClasses }, { namedInResources }, { readAsSource }, { loaded }, { handsOver }, { unobservedJvm },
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
}
