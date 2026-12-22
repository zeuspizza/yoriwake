package io.github.zeuspizza.yoriwake.gradle.facts

import org.gradle.api.Project
import org.gradle.api.artifacts.ArtifactCollection
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test
import java.io.File

// Which files of a project's runtime classpaths are library modules, and which configurations its
// classpaths are resolved from: what a dependency bump is judged by.

/**
 * Each library module file Gradle resolves onto this project's runtime classpaths, with its identity:
 * `group:name`, then `:classifier` and `@extension` when not a plain jar. A file repository's jars
 * are modules too, wherever they lie; a `files(...)` dependency or a project's output is none. A
 * configuration that fails to resolve is left out, so its files read as no module's.
 */
internal fun moduleIdentities(project: Project): Provider<Map<File, String>> = project.provider {
    val identities = mutableMapOf<File, String>()
    project.configurations.filter { it.isCanBeResolved && it.name.endsWith("RuntimeClasspath", ignoreCase = true) }
        .forEach { configuration ->
            runCatching {
                // Libraries only: resolving a project's artifact here would transform it before its task ran.
                configuration.incoming.artifactView { view ->
                    view.lenient(true)
                    view.componentFilter { it is ModuleComponentIdentifier }
                }.artifacts.artifacts.forEach { artifact ->
                    val id = artifact.id.componentIdentifier as? ModuleComponentIdentifier ?: return@forEach
                    identities[artifact.file.absoluteFile] = identityOf(id.group, id.module, id.version, artifact.file.name)
                }
            }
        }
    identities
}

/**
 * The projects' artifacts on the runtime classpath a test task runs on, held as Gradle's own
 * collection: resolved when [projectArtifacts] reads it in a task action, so a transform's output is
 * the one under the running Gradle user home, after the task that produces its input has run.
 * [known] is false when the task's classpath holds a project behind a transform that none of them tells.
 */
internal class RuntimeArtifacts(val collections: List<ArtifactCollection>, val known: Boolean)

/**
 * [RuntimeArtifacts] of [test]: only of projects behind a transform on the task's classpath itself,
 * and only from its own suite's configuration. The tasks that build another's may not have run by then.
 */
internal fun runtimeArtifacts(project: Project, test: Test): Provider<RuntimeArtifacts> = project.provider {
    val early = earlyFiles(test.classpath)
    val projects = early?.projects.orEmpty().mapTo(mutableSetOf<ComponentIdentifier>()) { it.id }
    val suite = if (projects.isEmpty()) null else suiteClasspath(project, test)
    RuntimeArtifacts(
        listOfNotNull(suite).map { configuration ->
            configuration.incoming.artifactView { view ->
                view.lenient(true)
                view.componentFilter { it in projects }
            }.artifacts
        },
        known = early != null && (projects.isEmpty() || suite != null && holds(suite, projects)),
    )
}

/** Whether [configuration] resolves to each of [projects]; false when it cannot be told. */
private fun holds(configuration: Configuration, projects: Set<ComponentIdentifier>): Boolean = runCatching {
    configuration.incoming.resolutionResult.allComponents.mapTo(mutableSetOf()) { it.id }.containsAll(projects)
}.getOrDefault(false)

/** The configuration of [test]'s own runtime classpath: its source set's, or the one its name gives, as Android's and Kotlin's. */
private fun suiteClasspath(project: Project, test: Test): Configuration? {
    val sourceSets = project.extensions.findByType(SourceSetContainer::class.java)
        ?.filter { it.output.classesDirs === test.testClassesDirs }?.map { it.runtimeClasspathConfigurationName }.orEmpty()
    val named = listOf(test.name, test.name.removePrefix("test").replaceFirstChar(Char::lowercase)).map { it + "RuntimeClasspath" }
    return (sourceSets + named).firstNotNullOfOrNull { name -> project.configurations.findByName(name)?.takeIf { it.isCanBeResolved } }
}

/**
 * The files of [classpath] in Gradle's transform cache under [gradleUserHome] that [artifacts]
 * resolves to a project, of this build or one it includes. Nothing is resolved when no file of
 * [classpath] lies in that cache; a collection that fails to resolve gives none. All of them when they
 * cannot be told from a library's, so each counts by its content: its path may hide a change.
 */
internal fun projectArtifacts(artifacts: Provider<RuntimeArtifacts>, classpath: Collection<File>, gradleUserHome: File): Set<File> {
    val transformed = classpath.map(File::getAbsoluteFile).filter { file ->
        file.relativeToOrNull(gradleUserHome.absoluteFile)?.invariantSeparatorsPath
            ?.let { !it.startsWith("..") && TRANSFORM_CACHE.containsMatchIn(it) } == true
    }.toSet()
    if (transformed.isEmpty()) return emptySet()
    val told = runCatching { artifacts.get() }.getOrNull()
    if (told?.known != true) return transformed
    return told.collections.flatMapTo(mutableSetOf()) { collection ->
        runCatching {
            collection.artifacts.filter { it.id.componentIdentifier is ProjectComponentIdentifier }.map { it.file.absoluteFile }
        }.getOrDefault(emptyList())
    }.filterTo(mutableSetOf()) { it in transformed }
}

private val TRANSFORM_CACHE = Regex("^caches/[^/]+/transforms/")

/** [group]:[module], with the classifier and extension [fileName] carries beyond `module-version`. */
internal fun identityOf(group: String, module: String, version: String, fileName: String): String {
    val extension = fileName.substringAfterLast('.', "")
    val stem = fileName.removeSuffix(".$extension")
    val classifier = stem.removePrefix("$module-$version").takeIf { it != stem }?.removePrefix("-").orEmpty()
    return "$group:$module" + (if (classifier.isEmpty()) "" else ":$classifier") + (if (extension == "jar") "" else "@$extension")
}

/**
 * The configurations this project's classpaths are resolved from, with every configuration each
 * extends: a dependency declared in one of them can reach a test JVM's classpath.
 */
internal fun classpathConfigurations(project: Project): Provider<Set<String>> = project.provider {
    project.configurations.filter { it.isCanBeResolved && isClasspathLike(it.name) }
        .flatMapTo(sortedSetOf()) { configuration -> configuration.hierarchy.map { it.name } }
}

/** Whether a changed path is the build script of a module whose directory is one of [moduleDirs]. */
internal fun moduleScript(moduleDirs: Set<String>): (String) -> Boolean = { path ->
    path.substringAfterLast('/') in setOf("build.gradle", "build.gradle.kts") && path.substringBeforeLast('/', "") in moduleDirs
}

/**
 * Whether a changed path is a module's build script Gradle reads, not one beside it under the
 * conventional name. The selecting run and its explanation both take it from here, so they judge
 * the same build files.
 */
internal fun ownBuildFile(facts: ClasspathFacts): (String) -> Boolean {
    val named = moduleScript(facts.moduleDirs.keys)
    val read = facts.buildFiles.values.toSet()
    return { path -> named(path) && path in read }
}

/**
 * Whether a changed path is the `gradle.properties` of a module whose directory is one of
 * [moduleDirs], other than the root: Gradle reads it as that module's properties. The root's is a
 * root build file already; one in `buildSrc` or an included build belongs to no module of this build.
 */
internal fun moduleProperties(moduleDirs: Set<String>): (String) -> Boolean = { path ->
    path.substringAfterLast('/') == "gradle.properties" && path.substringBeforeLast('/', "").let { it.isNotEmpty() && it in moduleDirs }
}
