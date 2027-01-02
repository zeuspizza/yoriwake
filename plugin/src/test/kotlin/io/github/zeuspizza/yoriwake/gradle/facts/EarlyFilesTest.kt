package io.github.zeuspizza.yoriwake.gradle.facts

import org.gradle.api.Project
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileTreeElement
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.specs.Spec
import org.gradle.api.specs.Specs
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.util.PatternSet
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EarlyFilesTest {

    private fun file(dir: File, name: String) = File(dir, name).apply { parentFile.mkdirs(); writeText(name) }

    abstract class Named : ValueSource<String, Named.Of> {
        interface Of : ValueSourceParameters {
            val name: Property<String>
            val fails: Property<Boolean>
            val service: Property<Service>
            val files: ConfigurableFileCollection
        }

        override fun obtain(): String {
            computed.incrementAndGet()
            check(!parameters.fails.getOrElse(false)) { "told to fail" }
            return parameters.name.get()
        }
    }

    abstract class Service : BuildService<BuildServiceParameters.None>

    /** A value source that gives [name], and holds a build service with [service]. */
    private fun Project.named(name: String, fails: Boolean = false, service: Boolean = true, files: FileCollection? = null) = providers.of(Named::class.java) {
        it.parameters.name.set(name)
        it.parameters.fails.set(fails)
        if (service) it.parameters.service.set(gradle.sharedServices.registerIfAbsent("service", Service::class.java) {})
        files?.let { given -> it.parameters.files.from(given) }
    }

    @Test
    fun `a closure with a file nobody can read as the tests start is unknown, and one that can be read counts its module`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        file(dir, "a/one.txt")
        val modules = mapOf("" to ":", "a" to ":a", "b" to ":b")
        fun late(vararg files: FileCollection) = LateClosure().also { it.files = files.toList() }.modules(project.projectDir, modules, ":")

        assertEquals(emptySet(), late())
        assertEquals(setOf(":a"), late(project.files(project.named("a/one.txt"))))
        // With a file that can be read beside it, and as a tree above every module.
        assertNull(late(project.files(project.named("a/one.txt")), project.files(project.named("b/two.txt", fails = true))))
        assertEquals(setOf(":a"), late(project.files(project.named(".")).asFileTree.matching { it.include("**/*.txt") }))
    }

    @Test
    fun `what a value source must be computed for is left for later as a whole, and nothing is computed`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val plain = project.files(file(dir, "plain.txt"))
        val named = project.named("late.txt")
        val held = project.objects.fileProperty().fileProvider(named.map(project::file))
        val before = computed.get()

        for ((at, files) in listOf<FileCollection>(
            project.files(named), project.files(named.map { "$it.md" }), project.files(held), project.files(listOf(named)),
            project.files(project.provider { held }.flatMap { it }),
            // No service of its own, but files that a transform with one may make.
            project.files(project.named("late.txt", service = false, files = project.configurations.create("made"))),
            project.files(project.named("late.txt", service = false, files = project.files(named))),
            project.files(named).filter { it.name == "late.txt" }, project.files(named) - plain, plain - project.files(named),
            project.zipTree(named), project.fileTree(named), project.zipTree(named).matching { it.include("*.txt") },
            project.files(named).asFileTree, project.files(named).asFileTree.matching { it.include("*.txt") },
        ).withIndex()) {
            // Named by its place: an archive's tree computes its path to print it.
            val late = mutableListOf<LateFiles>()
            assertNull(earlyFiles(plain + files), "number $at")
            val early = assertNotNull(earlyFiles(plain + files, late = late), "number $at")
            assertTrue(early.files.containsAll(plain.files), "number $at")
            assertEquals(listOf(Named::class.java.name), late.map { it.source }, "number $at")
            assertEquals(before, computed.get(), "number $at was computed")
        }
        val late = mutableListOf<LateFiles>()
        earlyFiles(project.files(named).filter { it.name == "other" }, late = late)
        assertEquals(emptySet(), assertNotNull(earlyFiles(late.single().collection, now = true)).files)
        assertEquals(project.files("late.txt").files, assertNotNull(earlyFiles(project.files(named), now = true)).files)
        // Computed once, it is a value as any other.
        assertEquals(project.files("late.txt").files, assertNotNull(earlyFiles(project.files(named))).files)
    }

    @Test
    fun `a Gradle property, a variable and what a task makes are told early, and no source is seen in them`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val copy = project.tasks.register("copy", Copy::class.java) { it.into("copied") }
        val values = listOf<Any>(
            project.providers.gradleProperty("none").orElse("one"), project.providers.environmentVariable("NONE_SUCH").orElse("one"),
            project.providers.systemProperty("java.version"), copy, project.provider { "one" }, project.objects.fileProperty().fileValue(File(dir, "one")),
        )

        for (value in values) assertNotNull(earlyFiles(project.files(value)), "$value")
        assertNull(foreignValueIn(listOf(values, mapOf("a" to values), project, copy, arrayOf<Any>(1, "two", dir))).source)
        // One that Gradle can store is computed early, as it always was.
        val plain = project.named("one", service = false, files = project.files("two", project.provider { "three" }))
        assertNull(foreignValueIn(plain).source)
        assertEquals(project.files("one").files, assertNotNull(earlyFiles(project.files(plain))).files)
    }

    @Test
    fun `a provider whose producer nobody knows is asked for the projects behind it, whatever its function holds`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val named = project.named("late.txt")
        var asked = false

        // Gradle asks it too, to learn what it depends on.
        assertEquals(emptySet(), transformedProjects(project.files(project.provider { asked = true; if (dir.isFile) named.get() else "one" })))
        assertTrue(asked)
    }

    private class Holder(val value: Any)

    private class Asks(val value: Provider<String>) : Callable<String> { override fun call(): String = value.get() }

    @Test
    fun `a source is seen behind an object, a list, a map, a function and a collection that holds it`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val named = project.named("late.txt")
        // Found as Gradle's own, whose parameter it is.
        val content = project.providers.fileContents(project.layout.file(named.map(project::file))).asText
        val before = computed.get()

        for (value in listOf(named, Holder(named), listOf(Holder(named)), mapOf("a" to named), Asks(named), project.provider(Asks(named)), project.files(named), java.util.Optional.of(named))) {
            assertEquals(Named::class.java.name, foreignValueIn(value).source, "$value")
        }
        assertEquals(before, computed.get())
        assertNotNull(foreignValueIn(content).source)
        assertNull(foreignValueIn(Holder(project.configurations.create("held").apply { dependencies.add(project.dependencies.create(project.files(named))) })).source)
    }

    @Test
    fun `providers made of each other are looked through once, and no task or value behind a function is asked for`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        class Ring { lateinit var around: Any }
        val ring = Ring()
        val asked = AtomicInteger()
        val base = project.objects.property(String::class.java).convention(project.provider { asked.incrementAndGet(); ring.toString() })
        ring.around = (1..40).fold(listOf<Any>(base)) { all, _ -> all + base.flatMap { ring.hashCode(); base } + base.map { ring.toString() } }

        assertNull(foreignValueIn(Holder(listOf(Holder(ring)))).source)
        assertEquals(0, asked.get())
    }

    @Test
    fun `a function that refers to its task, a script's files or a configuration ties the files to their own task`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val named = project.named("late.txt")
        val task = project.tasks.register("copy", Copy::class.java).get()
        val files = project.files("one")
        fun tied(collection: FileCollection) = foreignValueIn(collection).also { assertNotNull(it.source) }.tied

        assertTrue(tied(project.files(named.map { File(task.temporaryDir, it) })))
        assertTrue(tied(project.files(named).filter { it != task.temporaryDir }))
        assertTrue(tied(project.files(named).asFileTree.matching { it.exclude { each -> each.file == task.temporaryDir } }))
        assertTrue(tied(project.files(named.map { files })))
        // By way of a provider that a function holds.
        val elements = files.elements
        assertTrue(tied(project.files(named.map { elements.get() })))
        val several = listOf(listOf(task))
        assertTrue(tied(project.files(named).filter { several.size == it.name.length }))
        assertTrue(tied(project.files(named).asFileTree.matching { it.exclude(Specs.union(Spec<FileTreeElement> { each -> each.file == task.temporaryDir })) }))
        assertFalse(tied(project.files(named.map { "$it.md" }).filter { it.name != dir.name } + files))
        // The property of a task is stored by its value.
        assertFalse(tied(project.files(project.objects.fileProperty().fileProvider(named.map { File(it) }))))
    }

    @Test
    fun `a collection with no artifact lists as Gradle lists it, filtered and subtracted ones too`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val (one, two) = file(dir, "one.jar") to file(dir, "two.txt")
        file(dir, "tree/deep/three.txt")
        val all = project.files(one, two) + project.fileTree("tree")

        for (collection in listOf<FileCollection>(all, all.asFileTree, all.asFileTree.matching { it.include("**/*.txt") }, all.filter { it.extension == "txt" }, all - project.files(one), project.files())) {
            val early = assertNotNull(earlyFiles(collection))
            assertEquals(collection.files, early.files)
            assertEquals(emptySet(), early.projects)
        }
    }

    @Test
    fun `a tree in a module counts for it whatever is there, one above modules for those that have a file`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        listOf("a/one.txt", "a/b/two.txt", "c/three.md").forEach { file(dir, it) }
        val modules = listOf("a", "a/b", "c", "gone", "gone/in").associateWith { it }
        val directories = ModuleDirectories(modules.keys.map(project::file).toSet())
        fun held(collection: FileCollection) = modulesHolding(assertNotNull(earlyFiles(collection, directories)).files, project.projectDir, modules)

        assertEquals(setOf("c"), held(project.fileTree("c/missing")))
        assertEquals(setOf("gone"), held(project.fileTree("gone")))
        assertEquals(setOf("c"), held(project.files("c/none.txt").asFileTree.filter { false }))
        assertEquals(setOf("c"), held(project.files("c/none.txt").filter { false }.asFileTree))
        assertEquals(setOf("c"), held((project.fileTree("c/missing") - project.files("c/none.txt")).asFileTree))
        assertEquals(setOf("gone"), held(project.files("gone").asFileTree.filter { false }))
        assertEquals(setOf("a", "a/b"), held(project.fileTree("a")))
        assertEquals(setOf("a", "a/b"), held(project.fileTree(".") { it.include("**/*.txt") }))
        assertEquals(modules.keys, held(project.fileTree(".") { it.include("**/*.txt"); it.exclude { each -> each.size == 0L } }))
    }

    @Test
    fun `a copy of files in the root alone counts for no module, one that may name a file of a module for each`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        listOf("LICENSE", "a/one.txt", "a/LICENSE", "b/docs/two.md").forEach { file(dir, it) }
        val modules = listOf("a", "b", "gone").associateWith { it }
        fun build() = ModuleDirectories(modules.keys.map(project::file).toSet())
        fun ModuleDirectories.held(collection: FileCollection) = modulesHolding(assertNotNull(earlyFiles(collection, this)).files, project.projectDir, modules)
        fun held(collection: FileCollection) = build().held(collection)
        fun copied(vararg names: String, from: Any = ".") = project.files(from).asFileTree.matching { it.include(*names) }

        assertEquals(emptySet(), held(copied("LICENSE")))
        assertEquals(emptySet(), held(copied("LICENSE").matching { it.include("a/*") }))
        assertEquals(emptySet(), held(project.files(".").asFileTree.matching { it.include("LICENSE"); it.exclude { each -> each.size == 0L } }))
        // What a task makes yet may be a link into a module.
        assertEquals(setOf("a", "b"), held(copied("LICENSE", "NOTICE")))
        assertEquals(setOf("a", "b"), held(copied("LICENSE", from = listOf(".", "b/docs"))))
        // Nor is it known which modules get a file of the name before the copy runs.
        listOf("LIC*", "LICENS?", "**/LICENSE", "a/", "a/LICENSE", "a\\LICENSE").forEach { assertEquals(setOf("a", "b"), held(copied(it)), it) }
        assertEquals(setOf("a", "b"), held(project.files(".").asFileTree.matching { it.exclude("a") }))
        assertEquals(modules.keys, held(project.files(".").asFileTree.matching { it.include("LICENSE"); it.include { each -> each.name == "one.txt" } }))
        // In a module already, whatever the names are.
        assertEquals(setOf("a"), held(copied("LICENSE", from = "a")))
        assertEquals(setOf("gone"), held(copied("LICENSE", from = "gone")))
        // Each file is a tree of its own here, so `LICENSE` may be one of a module.
        assertEquals(setOf("a", "b"), held(project.files(".").asFileTree.filter { true }.asFileTree.matching { it.include("LICENSE") }))

        val one = build()
        assertEquals(emptySet(), one.held(copied("LICENSE")))
        assertEquals(setOf("a", "b"), one.held(project.files(".").asFileTree))
    }

    @Test
    fun `a copy of every file counts for the modules below its root, though a file there has the pattern for its name`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        assumeTrue(runCatching { file(dir, "**") }.isSuccess, "no such name here")
        file(dir, "a/one.txt")
        val modules = listOf("a", "b").associateWith { it }
        val directories = ModuleDirectories(modules.keys.map(project::file).toSet())
        val copied = project.files(".").asFileTree.matching { it.include("**") }
        fun held() = modulesHolding(assertNotNull(earlyFiles(copied, directories)).files, project.projectDir, modules)

        assertEquals(setOf("a"), held())
        assertFalse(directories.moved())
        assertEquals(setOf("a"), held())
        file(dir, "b/two.txt")
        assertTrue(directories.moved())
        assertEquals(modules.keys, held())
    }

    @Test
    fun `a copy whose file the build takes away or makes a link after it was told is told again`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val license = file(dir, "LICENSE")
        file(dir, "a/LICENSE")
        val modules = listOf("a").associateWith { it }
        val directories = ModuleDirectories(setOf(project.file("a")))
        val copied = project.files(".").asFileTree.matching { it.include("LICENSE") }
        fun held() = modulesHolding(assertNotNull(earlyFiles(copied, directories)).files, project.projectDir, modules)
        assertEquals(emptySet(), held())
        file(dir, "beside.txt")
        assertFalse(directories.moved())
        assertEquals(emptySet(), held())

        assertTrue(license.delete())

        assertTrue(directories.moved())
        assertEquals(setOf("a"), held())
        assumeTrue(runCatching { Files.createSymbolicLink(license.toPath(), Path.of("a/LICENSE")) }.isSuccess, "no links here")
        assertEquals(setOf("a"), held())
    }

    @Test
    fun `a copy of a link in the root counts for the modules below it`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        listOf("a/one.txt", "b/LICENSE").forEach { file(dir, it) }
        assumeTrue(runCatching { Files.createSymbolicLink(dir.toPath().resolve("LICENSE"), Path.of("b/LICENSE")) }.isSuccess, "no links here")
        val modules = listOf("a", "b").associateWith { it }
        val copied = project.files(".").asFileTree.matching { it.include("LICENSE") }

        val early = assertNotNull(earlyFiles(copied, ModuleDirectories(modules.keys.map(project::file).toSet())))

        assertEquals(modules.keys, modulesHolding(early.files, project.projectDir, modules))
    }

    @Test
    fun `a copy whose names the build changes after it was told is told again`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        listOf("LICENSE", "a/one.txt").forEach { file(dir, it) }
        val modules = ModuleDirectories(setOf(project.file("a")))
        val copy = project.tasks.register("copied", Copy::class.java) { it.from("."); it.include("LICENSE") }.get()
        assertNotNull(earlyFiles(copy.inputs.files, modules))
        assertFalse(modules.moved())
        assertNotNull(earlyFiles(copy.inputs.files, modules))

        copy.include("a/**")

        assertTrue(modules.moved())
    }

    @Test
    fun `a tree in or above a module the build spells in another letter case counts for it`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        listOf("a/b/two.txt", "a/c/three.md").forEach { file(dir, it) }
        val modules = listOf("A/B", "A/C").associateWith { it }
        val directories = ModuleDirectories(modules.keys.map(project::file).toSet())
        fun held(collection: FileCollection) = modulesHolding(assertNotNull(earlyFiles(collection, directories)).files, project.projectDir, modules)

        assertEquals(setOf("A/B"), held(project.fileTree("a/b")))
        assertEquals(setOf("A/B"), held(project.fileTree(".") { it.include("**/*.txt") }))
        assertEquals(modules.keys, held(project.fileTree("a")))
    }

    @Test
    fun `a tree is read once for all of its names, and again for others, a condition and the next build`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val modules = listOf("a", "b", "c/in").associateWith { it }
        file(dir, "a/one.txt")
        var read = 0
        fun build() = ModuleDirectories(modules.keys.map(project::file).toSet()) { read++ }
        fun ModuleDirectories.held(collection: FileCollection) = modulesHolding(assertNotNull(earlyFiles(collection, this)).files, project.projectDir, modules)
        fun texts() = project.fileTree(".") { it.include("**/*.txt") }
        val first = build()
        val changing = texts()
        assertEquals(setOf("a"), first.held(changing))
        assertEquals(setOf("a"), first.held(texts()))
        assertEquals(1, read)

        // Two more modules have a file only now, which tells whether a tree is read again.
        listOf("b/two.txt", "c/in/two.txt").forEach { file(dir, it) }
        assertEquals(setOf("a"), first.held(texts()))
        assertEquals(1, read)
        listOf(
            project.fileTree("."),
            project.fileTree(".") { it.include("**/*.txt", "**/*.md") },
            project.fileTree(".") { it.include("**/*.txt"); it.exclude("**/*.md") },
            project.fileTree(".").matching(PatternSet().include("**/*.txt").apply { isCaseSensitive = false }),
            project.fileTree(".") { it.include("**/t*") },
            texts().matching { it.include("**/t*") },
            changing.apply { include("**/two.*") },
        ).forEach { assertEquals(setOf("b", "c/in"), first.held(it) - "a", "$it") }
        assertEquals(setOf("c/in"), first.held(project.fileTree("c") { it.include("**/*.txt") }))
        assertEquals(9, read)

        fun conditional() = texts().matching { it.exclude { each -> each.name == "one.txt" } }
        repeat(2) { first.held(conditional()) }
        assertEquals(11, read)

        assertEquals(modules.keys, build().held(texts()))
    }

    @Test
    fun `a tree told before is told again where it holds files of other modules, or its names have changed`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val modules = ModuleDirectories(listOf("a", "b").map(project::file).toSet())
        file(dir, "a/one.txt")
        val tree = project.fileTree(".") { it.include("**/*.txt") }
        fun ask() = assertNotNull(earlyFiles(tree, modules))
        ask()
        file(dir, "a/two.txt")
        assertFalse(modules.moved())
        ask()
        file(dir, "b/one.txt")
        assertTrue(modules.moved())
        ask()
        assertFalse(modules.moved())
        ask()
        // It finds the same, but what it stood for is asked for no more.
        tree.include("**/*.md")
        assertTrue(modules.moved())
        assertFalse(modules.moved())
    }

    @Test
    fun `an archive's tree is the archive, which a task may not have made yet`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()

        assertEquals(setOf(File(project.projectDir, "missing.zip")), assertNotNull(earlyFiles(project.zipTree("missing.zip"))).files)
    }

    @Test
    fun `which projects a transform rewrites is told without asking a provider for the machine's value`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val asked = mutableListOf<String>()
        val machine = project.providers.environmentVariable("PATH").map { asked += "machine"; file(dir, "machine") }
        // One Gradle cannot tell the source of, which it asks for itself.
        val unknown = project.provider { asked += "unknown"; file(dir, "unknown") }

        assertEquals(emptySet(), transformedProjects(project.files(machine, project.fileTree("tree"))))
        assertEquals(emptyList(), asked)
        assertEquals(emptySet(), transformedProjects(project.files(unknown)))
        assertEquals(setOf("unknown"), asked.toSet())
        assertEquals(setOf(File(dir, "machine")), assertNotNull(earlyFiles(project.files(machine))).files)
    }

    @Test
    fun `a collection that is not Gradle's own as this release knows it is unknown, and never listed`() {
        val foreign = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(FileCollection::class.java)) { _, method, _ ->
            error("asked for its ${method.name}")
        } as FileCollection

        assertNull(earlyFiles(foreign))
    }

    private companion object {
        val computed = AtomicInteger()
    }
}
