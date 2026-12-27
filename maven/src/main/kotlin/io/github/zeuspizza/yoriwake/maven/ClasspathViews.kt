package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.capture.JvmArgFiles
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.facts.HandedPlaces
import io.github.zeuspizza.yoriwake.gradle.facts.RealPaths
import io.github.zeuspizza.yoriwake.gradle.facts.anyCase
import io.github.zeuspizza.yoriwake.gradle.facts.pathOf
import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import java.io.File
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString

/**
 * What the shared rules ask of an execution's classpath, from Maven's model of the reactor.
 * [configuration] is the execution's own, whose fork arguments and added classpath can reach
 * another module's files; [failsafe] is whether Failsafe runs it, which names the properties it reads.
 */
internal fun classpathView(
    session: MavenSession,
    root: File,
    project: MavenProject,
    classpath: List<File>,
    configuration: Xpp3Dom?,
    failsafe: Boolean,
    changed: Collection<String> = emptyList(),
): ClasspathView =
    object : ClasspathView {
        override val rootDir = root
        override val moduleDirs = session.allProjects.associate { module ->
            module.basedir.relativeTo(root).invariantSeparatorsPath to module.id
        }
        override val buildDirs = session.allProjects.associate { it.id to it.build.directory }
        override val dependencyHomes = dependencyHomes(session)
        override val ownPath: String = project.id
        override fun classpathFiles(): Set<File> = classpath.toSet()
        override fun testOutputFiles(): Set<File> = setOf(File(project.build.testOutputDirectory))
        override fun compileTimeFiles(): Set<File> =
            runCatching { project.compileClasspathElements.map(::File).toSet() }.getOrDefault(emptySet())
        override fun declaredModules(): Set<String>? = reactorModulesNamed(session, root, project, configuration, failsafe)
        override fun jacocoVersion(): String? = project.getPlugin(JacocoAdoption.JACOCO)?.version.orEmpty()
        override fun jacocoSetting(): String =
            "jacoco-maven-plugin `<version>`" + if (JacocoAdoption.isAdded(project)) " in `<pluginManagement>`" else ""
        override fun testJvm(): Int? = null
        override fun agentCeiling(): String? = null
        override val buildFiles = session.allProjects.mapNotNull { module ->
            module.file?.let { module.id to it.relativeTo(root).invariantSeparatorsPath }
        }.toMap()
        override fun knowing(changed: Collection<String>) =
            classpathView(session, root, project, classpath, configuration, failsafe, changed)
        override fun handedPaths(): Set<File>? {
            val places = placesOf(session, root, changed)
            val model = modelPaths(session, root, project, places) ?: return null
            val texts = runCatching { handedTexts(session, root, project, configuration, failsafe) }.getOrNull() ?: return null
            return model + texts.flatMap { pathsHanded(it, project.basedir, root, places) }
        }
        override fun closureModules(): Set<String>? = runCatching {
            session.projectDependencyGraph.getUpstreamProjects(project, true).mapTo(mutableSetOf()) { it.id }
        }.getOrNull()
        override fun compileRoots(): List<String> = compileRoots(session, root)
    }

/**
 * Every directory a reactor module compiles sources from, root-relative: its model's, and those a
 * `maven-compiler-plugin` execution's configuration names, as a multi-release overlay's second
 * execution does. One that is some module's resource directory, lies outside [root] or is [root]
 * itself is left out, and so is a configured one that cannot be resolved here: its files stay
 * unmappable.
 */
internal fun compileRoots(session: MavenSession, root: File): List<String> {
    val base = root.absoluteFile.toPath().normalize()
    val resources = session.allProjects.flatMap { module ->
        (module.build.resources + module.build.testResources).mapNotNull { resource ->
            resource.directory?.let { File(it).let { dir -> if (dir.isAbsolute) dir else File(module.basedir, it) }.toPath().normalize() }
        }
    }.toSet()
    return session.allProjects.flatMap { module ->
        ((module.compileSourceRoots + module.testCompileSourceRoots).map(::File) + configuredCompileRoots(module, session))
            .map { (if (it.isAbsolute) it else File(module.basedir, it.path)).toPath().normalize() }
    }.filter { it.startsWith(base) && it != base && it !in resources }
        .map { base.relativize(it).invariantSeparatorsPathString }
        .distinct()
}

/** The roots [module]'s `maven-compiler-plugin` configuration names, those that resolve here. */
internal fun configuredCompileRoots(module: MavenProject, session: MavenSession): List<File> =
    module.buildPlugins.filter { it.artifactId == "maven-compiler-plugin" }
        .flatMap { plugin -> listOf(plugin.configuration) + plugin.executions.map { it.configuration } }
        .filterIsInstance<Xpp3Dom>()
        .flatMap { config -> COMPILER_ROOT_ELEMENTS.mapNotNull(config::getChild).flatMap { rootValues(it, false) } }
        .mapNotNull { value -> resolve(module, session, value)?.trim()?.ifEmpty { null }?.let(::File) }

/**
 * The paths [project]'s build reads, whichever plugin reads them: every value of its effective
 * `<build>` (its directories, filters, resource roots, and each plugin's configuration, text and
 * attributes, in the build and its management) and `<properties>`, which Maven has interpolated with
 * the parent chain and the active profiles merged in, and the files that activate a profile of its
 * POM or of a parent's in the checkout. A relative path is taken against the module's directory.
 * Null when one of them holds an expression that cannot be resolved here, so a path it names is
 * unknown.
 */
internal fun modelPaths(session: MavenSession, root: File, project: MavenProject, places: HandedPlaces): Set<File>? = runCatching {
    val values = modelValues(project).toMutableList()
    val activations = mutableListOf<String>()
    generateSequence(project) { it.parent }
        .filter { pom -> pom.file?.absoluteFile?.normalize()?.startsWith(root.absoluteFile.normalize()) == true }
        .forEach { pom ->
            pom.originalModel?.profiles.orEmpty().forEach { profile ->
                profile.activation?.file?.let { file -> activations += listOfNotNull(file.exists, file.missing) }
            }
        }
    val basedir = project.basedir.absolutePath
    val resolved = values + activations.map { activation ->
        val located = activation.replace("\${basedir}", basedir).replace("\${project.basedir}", basedir)
            .replace("\${project.rootDirectory}", root.absolutePath)
        resolve(project, session, located) ?: return null
    }
    resolved.flatMapTo(mutableSetOf()) { text ->
        PATH.findAll(text).map { it.value }.toList().map { piece ->
            if ("\${" in piece || "@{" in piece) return null
            File(piece).let { if (it.isAbsolute) it else File(project.basedir, piece) }
        } + pathsIn(text, project.basedir, root, places)
    }
}.getOrNull()

/** The text values of [project]'s effective `<build>` and `<properties>`; see [modelPaths]. */
private fun modelValues(project: MavenProject): List<String> {
    val values = mutableListOf<String>()
    project.model.properties?.values?.forEach { values += it.toString() }
    val build = project.model.build ?: return values
    values += listOfNotNull(
        build.directory, build.outputDirectory, build.testOutputDirectory, build.sourceDirectory,
        build.testSourceDirectory, build.scriptSourceDirectory, build.finalName,
    )
    values += build.filters.orEmpty()
    (build.resources.orEmpty() + build.testResources.orEmpty()).forEach { resource ->
        values += listOfNotNull(resource.directory, resource.targetPath) + resource.includes.orEmpty() + resource.excludes.orEmpty()
    }
    (build.plugins.orEmpty() + build.pluginManagement?.plugins.orEmpty()).forEach { plugin ->
        (listOf(plugin.configuration) + plugin.executions.orEmpty().map { it.configuration })
            .filterIsInstance<Xpp3Dom>().forEach { domValues(it, values) }
    }
    return values
}

/** Every value and attribute of [node] and the nodes under it, into [values]. */
private fun domValues(node: Xpp3Dom, values: MutableList<String>) {
    node.value?.let(values::add)
    node.attributeNames.orEmpty().forEach { name -> node.getAttribute(name)?.let(values::add) }
    node.children.forEach { domValues(it, values) }
}

/**
 * The ids of the reactor modules [project]'s build names, other than itself: by coordinates in a
 * dependency, a plugin, an extension or any plugin's configuration, by a path into the module
 * in the execution's fork arguments or added classpath, or by a source or resource root of its own,
 * or of a module it already names, that lies in the module. Naming one more than the build uses
 * only drops less. Null when coordinates, a fork value or a root it reads cannot be resolved here.
 */
internal fun reactorModulesNamed(
    session: MavenSession,
    root: File,
    project: MavenProject,
    configuration: Xpp3Dom?,
    failsafe: Boolean,
): Set<String>? {
    val reactor = session.allProjects.associateBy { "${it.groupId}:${it.artifactId}" }
    val named = mutableSetOf<MavenProject>()
    fun coordinates(groupId: String?, artifactId: String?) {
        reactor["$groupId:$artifactId"]?.let(named::add)
    }
    project.artifacts.forEach { coordinates(it.groupId, it.artifactId) }
    project.dependencies.forEach { coordinates(it.groupId, it.artifactId) }
    project.build.extensions.orEmpty().forEach { coordinates(it.groupId, it.artifactId) }
    val configurations = mutableListOf<Xpp3Dom>()
    project.buildPlugins.forEach { plugin ->
        coordinates(plugin.groupId, plugin.artifactId)
        plugin.dependencies.forEach { coordinates(it.groupId, it.artifactId) }
        (plugin.configuration as? Xpp3Dom)?.let(configurations::add)
        plugin.executions.forEach { execution -> (execution.configuration as? Xpp3Dom)?.let(configurations::add) }
    }
    val written = reactor.map { (key, module) -> Regex("""(^|[\s,])${Regex.escape(key)}(:|$|[\s,])""") to module }
    if (!configurations.all { namedIn(it, reactor, written, named) { value -> resolve(project, session, value) } }) return null

    val texts = handedTexts(session, root, project, configuration, failsafe) ?: return null
    // yoriwake's own agent and run file, which wiring adds under the reactor root.
    val ours = File(root, Recording.MAPS_HOME).toPath().normalize()
    val places = placesOf(session, root)
    // In any letter case, as macOS and Windows find them.
    val dirs = session.allProjects.map { it to anyCase(it.basedir.toPath().normalize()) }
    // Where a link leads as well as where it is written, for the paths and for the modules.
    val real = RealPaths(root.toPath())
    val realDirs = dirs + session.allProjects.mapNotNull { module -> real.of(module.basedir.toPath().normalize())?.let { module to anyCase(it) } }
    val handed = texts.flatMap { pathsHanded(it, project.basedir, root, places) }.mapNotNull(::pathOf).toSet()
    (handed + handed.mapNotNull(real::of)).forEach { path ->
        // A directory above a module, such as the reactor root, hands over every module under it.
        if (!path.startsWith(ours)) {
            val reached = anyCase(path)
            realDirs.filter { (_, dir) -> reached.startsWith(dir) || dir.startsWith(reached) }.forEach { (module, _) -> named += module }
        }
    }
    // A sibling's sources compiled in, or its files copied in, through a root of this module or of
    // a module it reaches end up in classes whose source file names no path to them.
    val unread = ArrayDeque(listOf(project))
    val read = mutableSetOf<MavenProject>()
    while (unread.isNotEmpty()) {
        val module = unread.removeFirst()
        if (!read.add(module)) continue
        // Another module's lists may be growing in a parallel build (-T); a failed read is unknown.
        for ((root, includes) in runCatching { rootsOf(module, session) }.getOrNull() ?: return null) {
            val path = anyCase(File(root).let { if (it.isAbsolute) it else File(module.basedir, root) }.toPath().normalize())
            // A root above a module copies its files only when an include can select one of them.
            val copies = { dir: Path -> includes?.any { includeReaches(it, path.relativize(dir).invariantSeparatorsPathString) } ?: true }
            dirs.filter { (_, dir) -> path.startsWith(dir) || dir.startsWith(path) && copies(dir) }.forEach { (holder, _) -> named += holder }
        }
        unread += named - read
    }
    return named.mapTo(mutableSetOf()) { it.id } - project.id
}

/**
 * What the fork of [configuration] is handed that may hold a path, resolved: null when a part of it cannot
 * be, or not be read.
 */
private fun handedTexts(session: MavenSession, root: File, project: MavenProject, configuration: Xpp3Dom?, failsafe: Boolean): List<String>? {
    // What the fork is handed by path: its arguments, classes, working directory, system properties,
    // provider properties and environment, and what every JVM reads. A system properties file's
    // values are literal; a file whose path cannot be resolved, or that cannot be read, hands over
    // properties unknown here.
    // The parameter's default, an unset property such as `surefire.systemPropertiesFile`, names no file.
    configuration?.getChild(ForkSystemProperty.SYSTEM_PROPERTIES_FILE)?.value?.let { resolveForFork(project, session, it) ?: return null }
    val forked = forkSystemProperties(project, session, configuration, failsafe)
    if (forked.any { it.name == ForkSystemProperty.UNREADABLE_FILE }) return null
    val added = configuration?.getChild("additionalClasspathElements")
    // The test provider's properties, JUnit Platform's configuration parameters among them.
    val provider = mutableListOf<String>().also { list -> configuration?.getChild("properties")?.let { domValues(it, list) } }
    // Each may name a file that holds more arguments.
    val commandLines = listOfNotNull(
        configuration?.getChild("argLine")?.value,
        toolOptionsOf(configuration),
        launcherOptionsOf(configuration),
    )
    val values = commandLines + listOfNotNull(
        added?.value,
        configuration?.getChild("classesDirectory")?.value,
        configuration?.getChild("testClassesDirectory")?.value,
        configuration?.getChild("workingDirectory")?.value,
    ) + added?.children.orEmpty().mapNotNull { it.value } +
        forked.filter { it.fromPom }.map { it.value } + provider +
        configuration?.getChild("environmentVariables")?.children.orEmpty().mapNotNull { it.value } +
        // Surefire hands the invocation's user properties to the fork as system properties. Maven 4
        // hands every fork two directories among them, the reactor root and the directory Maven was
        // started from, whatever the build says: at the root or
        // above it they reach no module, as the root reaches nothing on Gradle; run from inside a
        // module, they still name it.
        session.userProperties.stringPropertyNames()
            .filterNot { it in Recording.SESSION_DIRECTORIES && holdsRoot(root, session.userProperties.getProperty(it)) }
            .map { session.userProperties.getProperty(it) }
    val inFiles = commandLines.flatMap { line -> inArgumentFiles(resolveForFork(project, session, line) ?: return null, project, session, configuration) }
    return values.map { resolveForFork(project, session, it) ?: return null } + forked.filterNot { it.fromPom }.map { it.value } + inFiles
}

/** The paths [text] holds, what [PATH] finds and [pathsIn]. */
private fun pathsHanded(text: String, basedir: File, root: File, places: HandedPlaces): List<File> =
    PATH.findAll(text).map { piece -> File(piece.value).let { if (it.isAbsolute) it else File(basedir, piece.value) } }.toList() +
        pathsIn(text, basedir, root, places)

/** The arguments the files [line]'s own name hold (`@file`, `-XX:VMOptionsFile=`), as the test JVM of [configuration] reads them. */
private fun inArgumentFiles(line: String, project: MavenProject, session: MavenSession, configuration: Xpp3Dom?): List<String> {
    val arguments = splitArguments(line)
    val directory = if (configuration == null) project.basedir else workingDirectory(project, session, configuration)
    return JvmArgFiles.expand(arguments, directory).minus(arguments.toSet())
}

/** The root, the modules and the directories of the [changed] files, whose own names a path may hold whatever separates two paths. */
private fun placesOf(session: MavenSession, root: File, changed: Collection<String> = emptyList()) =
    HandedPlaces(root, session.allProjects.map { it.basedir.relativeTo(root).invariantSeparatorsPath }, changed)

/**
 * The paths [text] holds that [PATH] cuts short or takes for one, as [places] cuts it, and [text] itself
 * where it is one there is. A relative one is taken against [basedir]. An expression names none here, and
 * neither does what a cut leaves of another path at or above [root], such as `../` of `../{a,b}`.
 */
private fun pathsIn(text: String, basedir: File, root: File, places: HandedPlaces): List<File> {
    fun file(path: String) = File(path).let { if (it.isAbsolute) it else File(basedir, path) }
    fun holdsPath(part: String) = part.any { it == '/' || it == '\\' } && "\${" !in part && "@{" !in part
    val top = anyCase(root.absoluteFile.toPath().normalize())
    return places.parts(text, coarse = false).filter(::holdsPath).filter { part ->
        val path = pathOf(file(part))?.let(::anyCase)
        path != null && !top.startsWith(path) || path == top && File(part).isAbsolute
    }.map(::file) + listOf(text.trim()).filter(::holdsPath).map(::file).filter { it.exists() }
}

/** Whether [value] is a path to [root] or a directory above it. */
private fun holdsRoot(root: File, value: String): Boolean =
    runCatching { root.absoluteFile.toPath().normalize().startsWith(File(value).absoluteFile.toPath().normalize()) }.getOrDefault(false)

/**
 * The directories [module] compiles sources or copies resources from, each with the includes that
 * select its files, or null for every file: its model's, and those its build plugins' configuration
 * names, which a run without the generating phases has not added to the model. A model resource
 * root's includes are its own; excludes, which only copy fewer, are not read. Null when a configured
 * one cannot be resolved here.
 */
private fun rootsOf(module: MavenProject, session: MavenSession): List<Pair<String, List<String>?>>? {
    val model = (module.compileSourceRoots + module.testCompileSourceRoots).map { it to null } + (module.build.resources + module.build.testResources).mapNotNull { resource -> resource.directory?.let { it to resource.includes.orEmpty().ifEmpty { null } } }
    val configured = module.buildPlugins.flatMap { plugin -> listOf(plugin.configuration) + plugin.executions.map { it.configuration } }.filterIsInstance<Xpp3Dom>().flatMap { rootValues(it, false) }
    // Each value is one path, which may hold a space; one without a separator lands in the module.
    return model + configured.mapNotNull { value -> (resolve(module, session, value) ?: return null).trim().ifEmpty { null }?.let { it to null } }
}

/**
 * Whether the resource include [pattern] could select a file in [dir], a directory under the
 * resource root given relative to it. Errs towards yes: a pattern it cannot read as an Ant pattern
 * (`%regex[...]`, Maven 4's `glob:` and `regex:` forms and braces, an expression left unresolved)
 * could select anything, and a pattern that names
 * [dir] itself, or a directory under it, counts.
 */
internal fun includeReaches(pattern: String, dir: String): Boolean {
    var text = pattern.trim()
    // Maven 4's path-matcher syntax (`glob:`, `regex:`, braces) is not read here either.
    if (text.startsWith("%regex[") || text.startsWith("glob:") || text.startsWith("regex:") || '{' in text) return true
    if (text.startsWith("%ant[") && text.endsWith("]")) text = text.removePrefix("%ant[").removeSuffix("]").trim()
    text = text.replace('\\', '/')
    // Maven reads a pattern that ends in a separator as everything under that directory.
    if (text.endsWith("/")) text += "**"
    val parts = text.split('/').filter { it.isNotEmpty() && it != "." }
    for ((index, segment) in dir.split('/').filter { it.isNotEmpty() }.withIndex()) {
        val part = parts.getOrNull(index) ?: return false
        if (part == "**") return true
        if (!glob(part).matches(anyCase(segment))) return false
    }
    return true
}

/** An Ant pattern's segment as a regular expression for one path segment as [anyCase] gives it, where an accented letter is two. */
private fun glob(part: String): Regex = Regex(
    part.split('*').joinToString("[^/]*") { piece -> piece.split('?').joinToString("[^/]+") { Regex.escape(anyCase(it)) } },
    RegexOption.IGNORE_CASE,
)

/** The values at any depth under an element that names source or resource roots in [node]. */
private fun rootValues(node: Xpp3Dom, under: Boolean): List<String> {
    val inside = under || node.name in ROOT_ELEMENTS
    return listOfNotNull(node.value?.takeIf { inside }) + node.children.flatMap { rootValues(it, inside) }
}

/** The compiler's configuration elements that name the roots it compiles. */
private val COMPILER_ROOT_ELEMENTS = listOf("compileSourceRoots", "testCompileSourceRoots")

/** Configuration elements the compiling plugins (compiler, build-helper, Kotlin, resources) name roots with. */
private val ROOT_ELEMENTS = setOf(
    "compileSourceRoots", "testCompileSourceRoots", "sources", "resources", "testResources",
    "sourceDirs", "sourceDir", "sourceRoots", "testSourceRoots",
)

/** The `JAVA_TOOL_OPTIONS` the fork reads: its configured environment's, else Maven's own. */
internal fun toolOptionsOf(configuration: Xpp3Dom?): String? =
    configuration?.getChild("environmentVariables")?.getChild("JAVA_TOOL_OPTIONS")?.value ?: System.getenv("JAVA_TOOL_OPTIONS")

/** The `JDK_JAVA_OPTIONS` the fork's `java` launcher reads: its configured environment's, else Maven's own. */
internal fun launcherOptionsOf(configuration: Xpp3Dom?): String? =
    configuration?.getChild("environmentVariables")?.getChild("JDK_JAVA_OPTIONS")?.value ?: System.getenv("JDK_JAVA_OPTIONS")

/**
 * Adds every reactor module that a `groupId` and `artifactId` pair under one element names, at any
 * depth, or that a `groupId:artifactId` string in a value names. False when a pair would not resolve.
 */
private fun namedIn(
    node: Xpp3Dom,
    reactor: Map<String, MavenProject>,
    written: List<Pair<Regex, MavenProject>>,
    named: MutableSet<MavenProject>,
    resolve: (String) -> String?,
): Boolean {
    val groupId = node.getChild("groupId")?.value
    val artifactId = node.getChild("artifactId")?.value
    if (groupId != null && artifactId != null) {
        val key = "${resolve(groupId) ?: return false}:${resolve(artifactId) ?: return false}"
        reactor[key]?.let(named::add)
    }
    // `<artifact>g:a:v</artifact>` and its kin; an unresolved part only leaves a module unnamed here.
    node.value?.takeIf { ':' in it }?.let { value ->
        val text = EXPRESSION.replace(value) { m -> resolve(m.value).orEmpty() }
        written.forEach { (pattern, module) -> if (pattern.containsMatchIn(text)) named += module }
    }
    return node.children.all { namedIn(it, reactor, written, named, resolve) }
}

/** [value] with its `${x}` and `@{x}` resolved, or null when one of them names nothing set. */
private fun resolve(project: MavenProject, session: MavenSession, value: String): String? {
    var unresolved = false
    val text = EXPRESSION.replace(value) { m -> Declines.property(project, session, m.groupValues[1]) ?: "".also { unresolved = true } }
    return text.takeUnless { unresolved }
}

/**
 * As [resolve], for a value the fork receives: a value that is one unset expression is no value, as
 * Maven then passes no parameter, and an unset `argLine` is left out, as wiring leaves it out.
 */
private fun resolveForFork(project: MavenProject, session: MavenSession, value: String): String? {
    val trimmed = value.trim()
    EXPRESSION.matchEntire(trimmed)?.let { m -> return Declines.property(project, session, m.groupValues[1]).orEmpty() }
    val text = if (Declines.property(project, session, "argLine") != null) trimmed
    else trimmed.replace("\${argLine}", "").replace("@{argLine}", "")
    return resolve(project, session, text)
}

private val EXPRESSION = Regex("""[$@]\{([^}]+)}""")

/** A path in a command line or a list: anything holding a separator, up to a delimiter. */
private val PATH = Regex("""(?:[A-Za-z]:)?[^\s=,;:"']*[/\\][^\s=,;:"']*""")

/** Where a Maven test classpath takes dependencies from; see [ClasspathView.dependencyHomes]. */
internal fun dependencyHomes(session: MavenSession): Map<String, File> = mapOf(
    ClasspathFiles.MAVEN_REPOSITORY to File(session.localRepository?.basedir ?: File(System.getProperty("user.home"), ".m2/repository").path),
    ClasspathFiles.USER_HOME to File(System.getProperty("user.home").orEmpty()),
)
