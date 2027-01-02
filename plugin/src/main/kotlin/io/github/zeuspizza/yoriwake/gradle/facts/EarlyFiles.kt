package io.github.zeuspizza.yoriwake.gradle.facts

import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileVisitDetails
import org.gradle.api.file.FileVisitor
import org.gradle.api.internal.artifacts.ivyservice.resolveengine.artifact.LocalFileDependencyBackedArtifactSet
import org.gradle.api.internal.artifacts.transform.DefaultTransformNodeDependency
import org.gradle.api.internal.artifacts.transform.TransformNodeDependency
import org.gradle.api.internal.artifacts.transform.TransformedArtifactSet
import org.gradle.api.internal.artifacts.transform.TransformedExternalArtifactSet
import org.gradle.api.internal.artifacts.transform.TransformedProjectArtifactSet
import org.gradle.api.internal.file.FileCollectionBackedFileTree
import org.gradle.api.internal.file.FileCollectionInternal
import org.gradle.api.internal.file.FileCollectionStructureVisitor
import org.gradle.api.internal.file.FileCollectionStructureVisitor.VisitType
import org.gradle.api.internal.file.FileTreeInternal
import org.gradle.api.internal.file.FilteredFileCollection
import org.gradle.api.internal.file.FilteredFileTree
import org.gradle.api.internal.file.SubtractingFileCollection
import org.gradle.api.internal.file.collections.DirectoryFileTree
import org.gradle.api.internal.file.collections.FileSystemMirroringFileTree
import org.gradle.api.internal.file.collections.FileTreeAdapter
import org.gradle.api.internal.file.collections.ProviderBackedFileCollection
import org.gradle.api.internal.provider.BuildableBackedProvider
import org.gradle.api.internal.provider.ProviderInternal
import org.gradle.api.internal.provider.ValueSupplier
import org.gradle.api.internal.tasks.AbstractTaskDependencyResolveContext
import org.gradle.api.internal.tasks.TaskDependencyContainer
import org.gradle.api.tasks.util.PatternSet
import org.gradle.api.tasks.util.internal.IntersectionPatternSet
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * What a file collection holds as far as it can be told before the tasks it depends on ran: its
 * [files], and the artifacts of [projects] a transform rewrites, whose own files are not among them.
 */
internal class EarlyFiles(val files: Set<File>, val projects: Set<TransformedProject>)

/** Files whose place the value source of type [source] tells, by way of [provider]; see [foreignValueIn]. */
internal class LateFiles(val collection: FileCollection, val source: String, val provider: Any)

/** A project's artifact behind a transform; [variant] tells its main jar from its test fixtures'. */
internal data class TransformedProject(val id: ProjectComponentIdentifier, private val variant: Any)

/** The paths of those of a build's own projects, [buildPath] being its path in the build tree; an included build's are not. */
internal fun Collection<TransformedProject>.pathsIn(buildPath: String): Set<String> =
    filter { it.id.build.buildPath == buildPath }.mapTo(mutableSetOf()) { it.id.projectPath }

/**
 * Lists [collection] without starting an artifact transform of a project's output, or null when that
 * cannot be told. Everything read while the build is configured, once its task graph is ready, or as
 * the configuration cache stores its entry goes through here.
 *
 * `FileCollection.files` starts them, and Gradle keeps what a transform gave for the rest of the
 * build: of a jar not built yet, a failure the test task then reports; of one an earlier build left,
 * the old classes, which the tests then ran on, green, whatever the change broke.
 *
 * Walked as Gradle's configuration cache walks a collection to store it, through types that are
 * Gradle's own. One that has other types, or a new kind of transformed set, gives null: a caller
 * then takes the files for unknown, and never lists them the other way.
 *
 * With [modules] a caller asks only which of them a task may read from. A tree or a part of a
 * collection that lies in one then counts for it whatever is there, by a path below it that need not
 * exist: what a condition keeps, and what is there only later, no input of the configuration cache
 * would tell. Only a tree with modules below its root is looked through. A copy of single files of a
 * directory above modules, such as the license in the repository's root, counts for none of them.
 *
 * Files that a value source must be computed for ([foreignValueIn]) are not known early either. A caller
 * that can read them as its task runs gives [late], which gains the parts to read then. Any other gets
 * null, for files unknown. With [now] they are read: in a task's action, or where the build keeps no
 * configuration cache ([keepsNoEntry]).
 */
internal fun earlyFiles(
    collection: FileCollection, modules: ModuleDirectories? = null, late: MutableList<LateFiles>? = null, now: Boolean = false,
): EarlyFiles? = runCatching {
    val walk = EarlyWalk(modules = modules, now = now).also { (collection as FileCollectionInternal).visitStructure(it) }
    if (walk.late.isNotEmpty()) (late ?: return null) += walk.late
    walk.found().also { if (walk.ruledOut) modules?.ruledOut(collection, it.files) }
}.getOrNull()

/**
 * The projects whose output a transform rewrites for [collection], or null when that cannot be told.
 * Lists no file, and asks no provider for a value Gradle does not ask for itself while it configures:
 * the configuration cache would keep one that comes of the machine, a variable's say.
 */
internal fun transformedProjects(collection: FileCollection): Set<TransformedProject>? =
    runCatching { EarlyWalk(lists = false, asks = false, now = true).also { (collection as FileCollectionInternal).visitStructure(it) }.found().projects }.getOrNull()

/**
 * A build's module directories, absolute and normalized, looked up by directory: every tree of every task asks.
 *
 * It lives as long as one build, and with it what was read of a tree: many test tasks depend on the same
 * task, or on tasks that read the same directory, and each asks when the task graph is ready, before any
 * task has run. A listener of the build's own may write a file in between, so the last to ask looks again
 * ([moved]). [reading] is told of each tree with modules below its root that is gone through.
 */
internal class ModuleDirectories(private val all: Set<File>, private val reading: () -> Unit = {}) {
    companion object {
        /** Those of [moduleDirs], root-relative, without the root's own, which every file lies in. */
        fun of(rootDir: File, moduleDirs: Collection<String>, reading: () -> Unit = {}) =
            ModuleDirectories(moduleDirs.filter(String::isNotEmpty).mapTo(mutableSetOf()) { rootDir.resolve(it).normalize() }, reading)
    }

    /** By the directory above, in any letter case ([anyCase]). */
    private val under = mutableMapOf<File, MutableSet<File>>().apply {
        all.forEach { module -> generateSequence(anyCase(module).parentFile) { it.parentFile }.forEach { getOrPut(it, ::mutableSetOf) += module } }
    }

    /** Those strictly below [dir]. */
    fun below(dir: File): Set<File> = under[anyCase(dir)].orEmpty()

    private class Told(val files: Set<File>, val again: () -> Set<File>, val named: () -> NamedTree?)

    private val told = ConcurrentHashMap<NamedTree, Told>()

    /** Each collection some modules were left out of for the names of a copy, to what it was told to hold. */
    private val ruled = ConcurrentHashMap<FileCollection, Set<File>>()

    fun ruledOut(collection: FileCollection, files: Set<File>) {
        ruled[collection] = files
    }

    /**
     * Whether a tree told since the last call has files in other modules by now, or cannot be read any more,
     * or a copy has other names. Each is forgotten, so that whoever asks next reads it as it is.
     */
    fun moved(): Boolean {
        val before = told.toMap()
        val copies = ruled.toMap()
        told.clear()
        ruled.clear()
        // A tree whose names the build has changed since tells nothing of another it stood for.
        return before.any { (tree, last) -> last.named() != tree || runCatching { last.again() }.getOrNull() != last.files } ||
            copies.any { (collection, files) -> earlyFiles(collection, this, late = mutableListOf())?.files != files }
    }

    /** What [read] gives for the tree, asked once until [moved] for all trees of the same names below the same root. */
    fun ofTree(root: File, patterns: PatternSet, fileTree: FileTreeInternal, read: () -> Set<File>): Set<File> {
        // Told by its root alone.
        if (below(root).isEmpty()) return read()
        val named = { NamedTree.of(root, patterns, fileTree) }
        val tree = named()
        val tell = { reading(); read() }
        return if (tree == null) tell() else told.computeIfAbsent(tree) { Told(tell(), tell, named) }.files
    }
}

/** A directory's tree that its root and patterns tell in full, copied, as a build may still change its own. */
private data class NamedTree(val root: File, val patterns: List<Names>) {
    data class Names(val includes: Set<String>, val excludes: Set<String>, val caseSensitive: Boolean)

    companion object {
        /**
         * Null for any other tree, which each task then reads for itself: one of another kind, or with a
         * condition of the build's own, whose answer nothing says is the same when asked again.
         */
        fun of(root: File, patterns: PatternSet, fileTree: FileTreeInternal): NamedTree? = runCatching {
            val tree = (fileTree as? FileTreeAdapter)?.tree as? DirectoryFileTree ?: return null
            if (tree.javaClass != DirectoryFileTree::class.java || tree.dir != root || tree.patterns !== patterns) return null
            val all = patterns.withThoseItNarrows()
            if (all.any { !it.isGradles() || it.hasCondition() }) return null
            NamedTree(root, all.map { Names(it.includes.toSet(), it.excludes.toSet(), it.isCaseSensitive) }.toList())
        }.getOrNull()
    }
}

/** A tree filtered again, as every copy does, keeps the patterns it had in the other set. */
private fun PatternSet.withThoseItNarrows(): Sequence<PatternSet> = generateSequence(this) { (it as? IntersectionPatternSet)?.other }

/** Whether it matches as Gradle's own patterns do: Gradle makes most of a class of its own that changes nothing. */
private fun PatternSet.isGradles(): Boolean = javaClass.classLoader == PatternSet::class.java.classLoader &&
    javaClass.getMethod("getAsSpec").declaringClass.let { it == PatternSet::class.java || it == IntersectionPatternSet::class.java }

private fun PatternSet.hasCondition(): Boolean = includeSpecs.isNotEmpty() || excludeSpecs.isNotEmpty()

/**
 * With [lists] false, only tells whether a collection holds something back: it lists no file. With
 * [asks] false, a provider that comes of no transform is not asked for its value. With [rootsOnly], a tree
 * counts by its root alone and is not gone through.
 */
private class EarlyWalk(
    private val lists: Boolean = true,
    private val asks: Boolean = true,
    private val modules: ModuleDirectories? = null,
    private val rootsOnly: Boolean = false,
    private val now: Boolean = false,
) : FileCollectionStructureVisitor {
    private val files = linkedSetOf<File>()
    private val projects = linkedSetOf<TransformedProject>()

    /** Whether a set was met whose files Gradle may only list by running a transform. */
    private var heldBack = false

    /** Whether the names of a copy left out what lies below its roots. */
    var ruledOut = false
        private set

    /** The widest parts no file of which is known before a value source is computed, each with its filters. */
    val late = mutableListOf<LateFiles>()

    fun found() = EarlyFiles(files, projects)

    /**
     * These walk the collection they are made from themselves, or list it as a whole, and would run
     * its transforms: that one is walked in their place. A tree, which every copy and archive task
     * has for its input, only where it holds something back: its roots then stand for what is in them.
     */
    override fun startVisit(source: FileCollectionInternal.Source, fileCollection: FileCollectionInternal): Boolean = when (fileCollection) {
        is FileCollectionBackedFileTree -> goesOnWithout(fileCollection.collection, fileCollection)
        is FilteredFileTree -> goesOnWithout(fileCollection.tree, fileCollection, fileCollection)
        is ProviderBackedFileCollection -> !transforms(fileCollection.provider) && !isLate(fileCollection, fileCollection.provider)
        is FilteredFileCollection -> {
            val walk = walked(fileCollection.collection)
            add(walk, if (modules != null) walk.files else walk.files.filter { fileCollection.filterSpec.isSatisfiedBy(it) }, fileCollection)
            false
        }
        is SubtractingFileCollection -> {
            val walk = walked(fileCollection.left)
            val without = walked(fileCollection.right)
            add(walk, if (modules != null) walk.files else walk.files - without.files, fileCollection)
            if (walk.late.isEmpty()) noteLate(without, fileCollection)
            heldBack = heldBack || without.heldBack
            false
        }
        else -> !isLate(fileCollection, placesOf(fileCollection))
    }

    override fun prepareForVisit(source: FileCollectionInternal.Source): VisitType = when (source) {
        // A library's file is there already: no task of the build makes it.
        is TransformedExternalArtifactSet -> VisitType.Visit
        is TransformedProjectArtifactSet -> {
            heldBack = true
            source.targetVariant.let { projects += TransformedProject(it.componentId as ProjectComponentIdentifier, it) }
            VisitType.NoContents
        }
        // Files named in a dependency, which a task may make: as they are named, transformed or not.
        is LocalFileDependencyBackedArtifactSet -> {
            heldBack = true
            walked(source.dependencyMetadata.files).let { add(it, it.files) }
            VisitType.NoContents
        }
        is TransformedArtifactSet -> error("a kind of transformed artifact this release does not know: ${source.javaClass.name}")
        else -> VisitType.Visit
    }

    override fun visitCollection(source: FileCollectionInternal.Source, contents: Iterable<File>) {
        if (lists) files += contents
    }

    override fun visitFileTree(root: File, patterns: PatternSet, fileTree: FileTreeInternal) {
        if (!lists) return
        // Gradle makes the content of a tree asked for its `files` an input of the configuration cache.
        files += when {
            modules == null -> fileTree.files
            rootsOnly -> setOf(File(root, ANY))
            else -> modules.ofTree(root, patterns, fileTree) { tellModules(modules, root, patterns, fileTree) }
        }
    }

    /**
     * Of the modules below the root, those with a file the tree has, each told by a path in it: a file's own
     * name may be one no path can be made of, and each of thousands would be looked up for every test task. Gradle
     * notes nothing of a visit, so the names in each of the others are asked for as well: one that writes
     * there itself stores another entry until its output is all there.
     */
    private fun tellModules(modules: ModuleDirectories, root: File, patterns: PatternSet, fileTree: FileTreeInternal): Set<File> {
        val told = linkedSetOf(File(root, ANY))
        val below = modules.below(root)
        if (below.isEmpty()) return told
        // Directories between the root and a file found: a module among them has one.
        val holding = mutableSetOf<File>()
        fileTree.visit(object : FileVisitor {
            override fun visitDir(details: FileVisitDetails) = Unit

            override fun visitFile(details: FileVisitDetails) {
                generateSequence(details.file.parentFile) { it.parentFile }.takeWhile { holding.add(it) && it != root }.count()
            }
        })
        // As paths too: a JDK may hold two spellings of one accented name for one path.
        val held = holding.mapNotNullTo(mutableSetOf()) { pathOf(it)?.let(::anyCase) }
        val without = below.filterTo(mutableSetOf()) { it !in holding && pathOf(it)?.let(::anyCase)?.let(held::contains) != true }
        (below - without).mapTo(told) { File(it, ANY) }
        // A condition of the build's own may ask for more than a name, so each may come to have one.
        if (patterns.withThoseItNarrows().any(PatternSet::hasCondition)) {
            told += without
            return told
        }
        val named = without.mapTo(mutableSetOf(), ::anyCase)
        fun watched(dir: File) = generateSequence(anyCase(dir)) { it.parentFile }.any { it in named }
        // The names, and of each whether it is a directory: a link may come to lead to one.
        fun name(dir: File) = dir.listFiles()?.forEach(File::isDirectory)
        without.forEach(::name)
        fileTree.visit(object : FileVisitor {
            override fun visitDir(details: FileVisitDetails) {
                if (watched(details.file)) name(details.file)
            }

            override fun visitFile(details: FileVisitDetails) = Unit
        })
        return told
    }

    /** An archive's or a single file's tree: the file itself, as listing an archive unpacks it. */
    override fun visitFileTreeBackedByFile(file: File, fileTree: FileTreeInternal, sourceTree: FileSystemMirroringFileTree) {
        files += file
    }

    /**
     * Whether [provider]'s value comes of a transform of a project's output, as the `elements` of a
     * configuration do, whose projects are then noted, or it is not to be asked. Asking for the value would run it. One whose
     * producer is not known Gradle asks for itself, to learn what it depends on.
     */
    private fun transforms(provider: ProviderInternal<*>): Boolean {
        val producer = provider.producer
        if (!producer.isKnown) return false
        val found = TransformedSources()
        found.visit(producer)
        // Walked no further where it is not to be asked: its files come of no project's output.
        if (found.projects.isEmpty()) return !asks
        // Made from the transformed files by a function of the build's, which may name others beside them.
        check(provider is BuildableBackedProvider<*, *>) { "a provider made from a transform's output, whose files cannot be told" }
        val elementsOf = provider.valuesOfFields().firstNotNullOf { it as? FileCollectionInternal }
        walked(elementsOf).let { add(it, it.files) }
        heldBack = true
        return true
    }

    /**
     * Whether the walk goes on into a tree made from [collection], which then is of the files a condition kept.
     * The collection counts for the modules below its roots whatever the names of [named] are, since a task may
     * make a file of one yet; but by its roots alone where those names are of files in the roots themselves.
     */
    private fun goesOnWithout(collection: FileCollectionInternal, tree: FileCollectionInternal, named: FilteredFileTree? = null): Boolean {
        if (walkedInPlace(collection, tree)) return false
        if (modules == null) return true
        val rootsAlone = rootsOnly || named != null && takesFilesOfItsRoots(named)
        val walk = EarlyWalk(lists, asks, modules, rootsAlone, now).also { collection.visitStructure(it) }
        add(walk, walk.files.map { if (modules.below(it).isEmpty()) it else File(it, ANY) })
        ruledOut = ruledOut || rootsAlone
        return !rootsAlone
    }

    /**
     * Whether [tree] has nothing but files that lie in its roots themselves, whatever conditions it has as well.
     * Each it names must be there in every root and be no link: one the build makes yet may lead into a module.
     */
    private fun takesFilesOfItsRoots(tree: FilteredFileTree): Boolean {
        val patterns = tree.patterns
        if (patterns.includes.isEmpty() || patterns.includeSpecs.isNotEmpty()) return false
        // One with a path or a `*` in it may be that of a file further down. Told before the roots are gone
        // through, all the way down for such a name.
        if (patterns.includes.any { name -> name.any { it in "*?/\\" } }) return false
        val names = patterns.includes.mapTo(mutableSetOf(), ::anyCase)
        var roots = 0
        var all = true
        tree.visitStructure(object : FileCollectionStructureVisitor {
            override fun visitCollection(source: FileCollectionInternal.Source, contents: Iterable<File>) = Unit

            override fun visitFileTree(root: File, patterns: PatternSet, fileTree: FileTreeInternal) {
                val real = RealPaths(root.toPath())
                val there = mutableSetOf<String>()
                fun note(details: FileVisitDetails) {
                    if (pathOf(details.file)?.let(real::of) == null) there += anyCase(details.name)
                }
                fileTree.visit(object : FileVisitor {
                    override fun visitDir(details: FileVisitDetails) = note(details)

                    override fun visitFile(details: FileVisitDetails) = note(details)
                })
                roots++
                all = all && there.containsAll(names)
            }

            override fun visitFileTreeBackedByFile(file: File, fileTree: FileTreeInternal, sourceTree: FileSystemMirroringFileTree) = Unit
        })
        return all && roots > 0
    }

    private fun walkedInPlace(collection: FileCollectionInternal, tree: FileCollectionInternal): Boolean {
        val look = EarlyWalk(lists = false, asks, now = now).also { collection.visitStructure(it) }
        // The tree as a whole is read later: which modules lie in it, its root and names tell only together.
        if (look.late.isNotEmpty()) {
            projects += look.projects
            noteLate(look, tree)
            return true
        }
        val holds = look.heldBack
        if (holds) walked(collection).let { walk ->
            // With what lies in a root, as the root of the repository stands for no module of it.
            add(walk, walk.files + if (lists) walk.files.flatMap { it.listFiles().orEmpty().asList() } else emptyList())
        }
        return holds
    }

    private fun walked(collection: FileCollection): EarlyWalk =
        EarlyWalk(lists, asks, modules, now = now).also { (collection as FileCollectionInternal).visitStructure(it) }

    /** Whether [place], which tells the files of [collection], may not be asked before the configuration cache stored its entry. */
    private fun isLate(collection: FileCollectionInternal, place: Any?): Boolean {
        val source = (if (now || place == null) null else foreignValueIn(place).source) ?: return false
        late += LateFiles(collection, source, place!!)
        return true
    }

    /** Of what [walk] leaves for later, [whole] is to be read, with the filter or the tree it is. */
    private fun noteLate(walk: EarlyWalk, whole: FileCollection) {
        walk.late.firstOrNull()?.let { late += LateFiles(whole, it.source, it.provider) }
    }

    private fun add(walk: EarlyWalk, found: Collection<File>, whole: FileCollection? = null) {
        if (whole == null) late += walk.late else noteLate(walk, whole)
        files += found
        projects += walk.projects
        heldBack = heldBack || walk.heldBack
        ruledOut = ruledOut || walk.ruledOut
    }
}

/** Whether [provider]'s value is there before any task or transform of this build ran. */
internal fun isMadeByNoTask(provider: ProviderInternal<*>): Boolean {
    val producer = provider.producer
    var byTask = false
    producer.visitProducerTasks { byTask = true }
    return !byTask && TransformedSources().also { it.visit(producer) }.projects.isEmpty()
}

/** Names a path in a directory that need not exist. */
internal const val ANY = "any"

/** The projects whose transformed output a value depends on, told by what Gradle would schedule for it. */
private class TransformedSources : AbstractTaskDependencyResolveContext() {
    val projects = linkedSetOf<TransformedProject>()

    /**
     * As Gradle walks a producer, but for one made of others (`zip`, `orElse`, a list of providers):
     * Gradle asks those for their tasks alone, which leaves a transform out.
     */
    fun visit(producer: ValueSupplier.ValueProducer) {
        val parts = producer.valuesOfFields().flatMap { it as? List<*> ?: listOf(it) }.filterIsInstance<ValueSupplier.ValueProducer>()
        if (parts.isEmpty()) producer.visitDependencies(this) else parts.forEach(::visit)
    }

    override fun add(dependency: Any) {
        when (dependency) {
            is DefaultTransformNodeDependency -> dependency.nodes.map { it.targetComponentVariant }.forEach { variant ->
                (variant.componentId as? ProjectComponentIdentifier)?.let { projects += TransformedProject(it, variant) }
            }
            is TransformNodeDependency -> error("a kind of transform dependency this release does not know: ${dependency.javaClass.name}")
            is TaskDependencyContainer -> dependency.visitDependencies(this)
        }
    }
}

private fun anyCase(file: File): File = File(anyCase(file.path))

/** What an object of Gradle's holds that it has no accessor for. */
private fun Any.valuesOfFields(): List<Any?> = javaClass.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
    .map { field -> field.apply { isAccessible = true }.get(this) }
