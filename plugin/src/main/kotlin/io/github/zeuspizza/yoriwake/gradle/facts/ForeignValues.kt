package io.github.zeuspizza.yoriwake.gradle.facts

import groovy.lang.GString
import groovy.lang.MetaClass
import org.gradle.api.DomainObjectCollection
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.Transformer
import org.gradle.api.artifacts.ArtifactCollection
import org.gradle.api.artifacts.ArtifactView
import org.gradle.api.artifacts.Configuration
import org.gradle.api.file.FileCollection
import org.gradle.api.initialization.Settings
import org.gradle.api.internal.TaskInternal
import org.gradle.api.internal.file.FileCollectionBackedFileTree
import org.gradle.api.internal.file.FileCollectionInternal
import org.gradle.api.internal.file.FileCollectionStructureVisitor
import org.gradle.api.internal.file.FileCollectionStructureVisitor.VisitType
import org.gradle.api.internal.file.FileTreeInternal
import org.gradle.api.internal.file.FilteredFileCollection
import org.gradle.api.internal.file.FilteredFileTree
import org.gradle.api.internal.file.SubtractingFileCollection
import org.gradle.api.internal.file.collections.DefaultConfigurableFileTree
import org.gradle.api.internal.file.collections.FileSystemMirroringFileTree
import org.gradle.api.internal.file.collections.FileTreeAdapter
import org.gradle.api.internal.file.collections.MinimalFileTree
import org.gradle.api.internal.file.collections.ProviderBackedFileCollection
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.api.internal.provider.DefaultValueSourceProviderFactory.ValueSourceProvider
import org.gradle.api.internal.provider.FlatMapProvider
import org.gradle.api.internal.provider.ProviderInternal
import org.gradle.api.internal.tasks.TaskPropertyUtils
import org.gradle.api.invocation.Gradle
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.internal.BuildServiceProvider
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.util.PatternSet
import org.gradle.internal.properties.OutputFilePropertyType
import org.gradle.internal.properties.PropertyValue
import org.gradle.internal.properties.PropertyVisitor
import org.gradle.internal.properties.bean.PropertyWalker
import org.gradle.internal.scripts.GradleScript
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference

/**
 * What an object holds among its values: [source], the type of a value source nobody may compute before the
 * configuration cache stored its entry, or null where there is none; and with one, whether a function beside
 * it refers to a task, to the build or to other files, or may ([tied]), so that only its own task can store it.
 *
 * Computed earlier, a value source becomes an input of the entry with all its parameters, and Gradle fails
 * the build where a build service is among them, even one that is a parameter of the artifact transform
 * behind a file it is given. Left alone, Gradle stores how to compute it.
 */
internal class ForeignValue(val source: String?, val tied: Boolean)

/**
 * Looks through the fields of providers and of the build's own objects, as Gradle does to store them. No value
 * source is computed. Not seen: one a function makes as it is called, one that a task or a container of the
 * build's objects holds, and one behind more objects than are looked at.
 */
internal fun foreignValueIn(value: Any?): ForeignValue {
    val walk = ValueWalk { it is ValueSourceProvider<*, *> && !it.hasBeenObtained() && mayHoldService(it) }
    val found = walk.among(value) as? ValueSourceProvider<*, *>
    return ForeignValue(found?.valueSourceType?.name, found != null && (walk.tied || walk.gaveUp))
}

/**
 * What tells where an archive's tree or a directory's own lies, which Gradle asks as soon as the [tree] is
 * visited, and the conditions on its files; null for any other collection.
 */
internal fun placesOf(tree: FileCollection): List<Any>? = when (tree) {
    is FileTreeAdapter -> (tree.tree as? FileSystemMirroringFileTree)?.let(::placesIn)
    is DefaultConfigurableFileTree -> listOfNotNull(ValueWalk.fieldNamed(tree, "dir")) + conditionsOf(tree.patterns)
    else -> null
}

private fun placesIn(tree: MinimalFileTree): List<Any> = ValueWalk.fieldsOf(tree).flatMap {
    when (it) {
        is Provider<*> -> listOf(it)
        // A filter keeps the archive it filters.
        is MinimalFileTree -> placesIn(it)
        is PatternSet -> conditionsOf(it)
        else -> emptyList()
    }
}

private fun conditionsOf(patterns: PatternSet): List<Any> = patterns.includeSpecs.toList() + patterns.excludeSpecs

/** The type of such a value source among the input properties of [task], or null. */
internal fun foreignInputOf(task: Task): String? = foreignAmong(task) { look ->
    object : PropertyVisitor {
        override fun visitInputProperty(propertyName: String, value: PropertyValue, optional: Boolean) = look(value)
    }
}

/** The same among its outputs, which Gradle computes as soon as it is asked for the files. */
internal fun foreignOutputOf(task: Task): String? = foreignAmong(task) { look ->
    object : PropertyVisitor {
        override fun visitOutputFileProperty(propertyName: String, optional: Boolean, value: PropertyValue, filePropertyType: OutputFilePropertyType) = look(value)
    }
}

private fun foreignAmong(task: Task, visitor: ((PropertyValue) -> Unit) -> PropertyVisitor): String? {
    var found: String? = null
    runCatching {
        val walker = (task.project as ProjectInternal).services.get(PropertyWalker::class.java)
        TaskPropertyUtils.visitProperties(walker, task as TaskInternal, visitor { value ->
            found = found ?: runCatching { foreignValueIn(value.call()).source }.getOrNull()
        })
    }
    return found
}

/** Whether a build service is among the parameters of [source], or files of a configuration, whose transforms may have one. */
private fun mayHoldService(source: ValueSourceProvider<*, *>): Boolean =
    ValueWalk(untilArtifacts = true) { it is BuildServiceProvider<*, *> || it is BuildService<*> }
        .among(runCatching { source.parameters }.getOrNull()) != null

/** [wanted] is what to find. With [untilArtifacts] the files of a configuration are found too; they are never resolved or listed. */
private class ValueWalk(private val untilArtifacts: Boolean = false, private val wanted: (Any) -> Boolean) {
    private val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private val pending = ArrayDeque<Any>()

    /** Those reached through no function: Gradle asks them already, for the tasks they depend on. */
    private val direct = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

    /** Those an object of the build's own holds, other than through a provider, which Gradle stores by its value. */
    private val heldByTheBuilds = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private val flatMaps = ArrayDeque<FlatMapProvider<*, *>>()
    private var found: Any? = null

    /** Whether an object of the build's own on the way refers to a task, the build, a script or other files. */
    var tied = false
        private set

    /** Whether more objects were there than are looked at. */
    val gaveUp: Boolean get() = pending.isNotEmpty()

    fun among(value: Any?): Any? {
        value ?: return null
        direct += value
        if (seen.add(value)) pending += value
        while (seen.size < MOST) {
            val next = pending.removeFirstOrNull()
            when {
                next == null -> runCatching { askNext() }.onSuccess { if (!it) return found }
                wanted(next) -> found = found ?: next
                else -> runCatching { lookInto(next, next === value) }
            }
        }
        return found
    }

    private fun push(value: Any?, isDirect: Boolean, ofTheBuilds: Boolean = false) {
        when (value) {
            null, is String, is Number, is Boolean, is Char, is File, is Enum<*>, is Class<*>, is ClassLoader, is Thread, is MetaClass -> return
            is Task, is TaskProvider<*>, is Project, is Gradle, is Settings, is GradleScript -> {
                tied = tied || ofTheBuilds
                return
            }
            // Files a function may give, be it by way of a provider: read later, they name no project any more.
            is Configuration, is ArtifactView, is ArtifactCollection -> {
                tied = tied || !isDirect
                if (untilArtifacts) found = value
                return
            }
            is DomainObjectCollection<*> -> return
            is FileCollection -> tied = tied || !isDirect
        }
        if (isDirect) direct += value
        if (ofTheBuilds) heldByTheBuilds += value
        if (seen.add(value)) pending += value
    }

    private fun lookInto(value: Any, isFirst: Boolean) {
        val isDirect = value in direct
        val isHeld = value in heldByTheBuilds
        val name = value.javaClass.name
        when {
            value is FileCollection -> lookIntoFiles(value, isDirect)
            value is ValueSourceProvider<*, *> -> push(value.parameters, isDirect = false)
            value is GString -> value.values.forEach { push(it, isDirect, isHeld) }
            value is Map<*, *> -> value.forEach { (key, each) -> push(key, isDirect, isHeld); push(each, isDirect, isHeld) }
            value is Collection<*> -> value.forEach { push(it, isDirect, isHeld) }
            value is Array<*> -> value.forEach { push(it, isDirect, isHeld) }
            value is Optional<*> -> if (value.isPresent) push(value.get(), isDirect, isHeld)
            value is AtomicReference<*> -> push(value.get(), isDirect, isHeld)
            Proxy.isProxyClass(value.javaClass) -> push(Proxy.getInvocationHandler(value), isDirect = false, ofTheBuilds = true)
            value is ProviderInternal<*> || name.startsWith("$GRADLE.api.internal.provider.") -> {
                fieldsOf(value).forEach { push(it, isDirect) }
                if (value is FlatMapProvider<*, *> && isDirect) flatMaps += value
            }
            WRAPPERS.any(name::startsWith) -> fieldsOf(value).forEach { push(it, isDirect = false, isHeld) }
            NOT_THE_BUILDS.none(name::startsWith) -> fieldsOf(value).forEach { push(it, isDirect = isFirst, ofTheBuilds = true) }
        }
    }

    /**
     * What a function made of another provider's value, such as the property of a task that `task.flatMap`
     * names. Asked once nothing else is left and no source was found, which the other provider may hold.
     */
    private fun askNext(): Boolean {
        if (found != null) return false
        val next = flatMaps.removeFirstOrNull() ?: return false
        val parts = fieldsOf(next)
        val from = parts.firstNotNullOfOrNull { it as? ProviderInternal<*> } ?: return true
        @Suppress("UNCHECKED_CAST") val function = parts.firstNotNullOfOrNull { it as? Transformer<Any?, Any> } ?: return true
        if (from is TaskProvider<*> || isMadeByNoTask(from)) push(from.orNull?.let(function::transform), isDirect = true)
        return true
    }

    /** What [collection] is made of, with the conditions of its filters. */
    private fun lookIntoFiles(collection: FileCollection, isDirect: Boolean) {
        (collection as FileCollectionInternal).visitStructure(object : FileCollectionStructureVisitor {
            override fun startVisit(source: FileCollectionInternal.Source, fileCollection: FileCollectionInternal): Boolean {
                when (fileCollection) {
                    is Configuration -> push(fileCollection, isDirect)
                    is ProviderBackedFileCollection -> push(fileCollection.provider, isDirect)
                    is FilteredFileCollection -> {
                        push(fileCollection.filterSpec, isDirect = false, ofTheBuilds = true)
                        push(fileCollection.collection, isDirect)
                    }
                    is FileCollectionBackedFileTree -> push(fileCollection.collection, isDirect)
                    is FilteredFileTree -> {
                        conditionsOf(fileCollection.patterns).forEach { push(it, isDirect = false, ofTheBuilds = true) }
                        push(fileCollection.tree, isDirect)
                    }
                    is SubtractingFileCollection -> listOf(fileCollection.left, fileCollection.right).forEach { push(it, isDirect) }
                    else -> {
                        placesOf(fileCollection)?.let { places ->
                            places.forEach { push(it, isDirect) }
                            return false
                        }
                        val ofArtifacts = fileCollection.javaClass.name.startsWith("$GRADLE.api.internal.artifacts.")
                        if (ofArtifacts && untilArtifacts) found = fileCollection
                        return !ofArtifacts
                    }
                }
                return false
            }

            override fun prepareForVisit(source: FileCollectionInternal.Source): VisitType {
                if (untilArtifacts && source !== FileCollectionInternal.OTHER) found = source
                return VisitType.NoContents
            }

            override fun visitCollection(source: FileCollectionInternal.Source, contents: Iterable<File>) = Unit

            override fun visitFileTree(root: File, patterns: PatternSet, fileTree: FileTreeInternal) = Unit

            override fun visitFileTreeBackedByFile(file: File, fileTree: FileTreeInternal, sourceTree: FileSystemMirroringFileTree) = Unit
        })
    }

    companion object {
        private const val GRADLE = "org.gradle"

        /** Gradle's own types around a function of the build's. */
        private val WRAPPERS = listOf("$GRADLE.api.specs.", "$GRADLE.util.")

        /** Types that hold the build's own values only as the collections above, or not at all. */
        private val NOT_THE_BUILDS = listOf("$GRADLE.", "java.", "javax.", "jdk.", "sun.", "com.sun.", "kotlin.reflect.", "org.codehaus.groovy.reflection.")

        /** Objects looked at, past which a graph is no single value's any more. */
        private const val MOST = 10_000

        private val FIELDS = object : ClassValue<List<Field>>() {
            override fun computeValue(type: Class<*>): List<Field> = generateSequence(type) { it.superclass }.flatMap { it.declaredFields.asSequence() }
                .filterNot { Modifier.isStatic(it.modifiers) || it.type.isPrimitive }
                .filter { field -> runCatching { field.isAccessible = true }.isSuccess }.toList()
        }

        fun fieldsOf(value: Any): List<Any?> = FIELDS.get(value.javaClass).map { it.get(value) }

        fun fieldNamed(value: Any, name: String): Any? = FIELDS.get(value.javaClass).firstOrNull { it.name == name }?.get(value)
    }
}
