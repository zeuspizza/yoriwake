package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import java.io.File

/**
 * Whether a changed build file or other file of a module off this task's classpath can still reach
 * the test, through what a build script does rather than through a class. A Maven module's POM is
 * judged by [PomReach].
 *
 * A module's build script can configure another project, the build at large, or files outside its
 * module; and a script that applies a plugin runs that plugin's code, which can configure every
 * `Test` task. Either revision of the script doing so keeps it forcing. So does a script of the
 * tested module, its ancestors, the root or the settings naming the module, as one reads that
 * module's files or values.
 *
 * Text is matched as written, comments included: a comment that names a reach keeps the file, which
 * is the safe direction.
 */
internal object BuildFileReach {

    /** A file's text at the base the change set was taken against. */
    sealed interface Base {
        data class Text(val text: String) : Base

        /** The base has no such file: a new module. */
        data object Absent : Base

        /** git could not say. */
        data object Unknown : Base
    }

    /**
     * Why [path], a changed file of [module] (its build file when [buildFile]), keeps forcing; null
     * when neither revision of the build file reaches out or changes its plugins, and no script the
     * tested module reads names the module.
     *
     * @param read a repository-relative file's text in the working tree; null when it cannot be read
     * @param bases a repository-relative file's text at each base the change set was taken against
     * @param letterCase whether a script finds the module by its directory in another letter case
     */
    fun refusal(
        path: String,
        module: String,
        buildFile: Boolean,
        view: ClasspathView,
        read: (String) -> String?,
        exists: (String) -> Boolean,
        bases: (String) -> List<Base>,
        letterCase: LetterCase = LetterCase.of(view.rootDir),
    ): String? {
        // Each name the change and the build have for it, where they spell it in different letter cases.
        val dirs = view.moduleDirs.filterValues { it == module }.keys.ifEmpty { return "its module has no directory" }
        // A Maven module's: no settings script to read, and the reactor POM lists every module.
        val pom = view.buildFiles[module]?.endsWith(".xml") == true
        if (buildFile) {
            if (dirs.any { holds(module, it, view) }) return "its module holds the tested module"
            val current = read(path) ?: return "it cannot be read"
            val earlier = bases(path).ifEmpty { listOf(Base.Unknown) }
            if (pom) return earlier.firstNotNullOfOrNull { PomReach.refusal(it, current) }
            reach(current)?.let { return it }
            for (then in earlier) {
                when (then) {
                    is Base.Text -> {
                        reach(then.text)?.let { return "its base revision $it" }
                        if (pluginsDiffer(then.text, current)) return "it changes the plugins it applies"
                    }
                    Base.Absent -> Unit
                    Base.Unknown -> return "its base revision cannot be read"
                }
            }
        }
        if (pom) return null
        return dirs.firstNotNullOfOrNull { dir -> readerRefusal(module, dir, view, read, exists, letterCase) }
    }

    /** Whether [module], at [dir], is an ancestor of the tested module, by path or by directory. */
    private fun holds(module: String, dir: String, view: ClasspathView): Boolean {
        val ownDir = view.moduleDirs.entries.firstOrNull { it.value == view.ownPath }?.key
        return view.ownPath.startsWith("$module:") || (ownDir != null && ownDir.startsWith("$dir/"))
    }

    /**
     * Why a script the tested module reads names [module]: the settings script beyond declaring it,
     * or the build file of the tested module, an ancestor of it, or the root. A missing build file
     * is an empty script; one that exists and cannot be read, or a missing settings script, refuses.
     */
    private fun readerRefusal(
        module: String,
        dir: String,
        view: ClasspathView,
        read: (String) -> String?,
        exists: (String) -> Boolean,
        letterCase: LetterCase,
    ): String? {
        val settings = SETTINGS.filter(exists)
        if (settings.isEmpty()) return "the build has no settings script to read"
        settings.forEach { script ->
            val text = read(script) ?: return "$script cannot be read"
            if (names(text, module, dir, settings = true, letterCase)) return "$script names its module"
        }
        val readers = ancestors(view.ownPath).mapNotNull { view.buildFiles[it] }.distinct()
        readers.forEach { script ->
            if (!exists(script)) return@forEach
            val text = read(script) ?: return "$script cannot be read"
            if (names(text, module, dir, settings = false, letterCase)) return "$script names its module"
        }
        return null
    }

    /**
     * A script's text, as far as it can name a module ([naming]: a settings script's without its
     * module declarations) and a file ([files]: a project's own without the files it names in itself).
     */
    private class Script(val text: String, val naming: String = text, val files: String = text)

    /** The scripts a file outside its module's `src` is asked about, or why they cannot all be had. */
    class Scripts internal constructor(
        private val moduleDirs: Map<String, String>,
        private val buildFiles: Map<String, String>,
        private val read: (String) -> String?,
        private val exists: (String) -> Boolean,
        configuring: Set<String>,
        /** Whether a script finds a file by its name in another letter case. */
        private val letterCase: LetterCase = LetterCase.TOLD_APART,
    ) {
        private val dirs = moduleDirs.filterValues { it in configuring }.keys + ""
        private val texts = mutableMapOf<String, Script>()

        /** The build scripts of projects below the root, each of which names the files of its own project by their bare names. */
        private val ownScripts = moduleDirs.filterKeys { it.isNotEmpty() }.values.mapNotNull { buildFiles[it] }.toSet()
        private val unknown: String?

        /** The build script of each project the task does not reach, with the scripts it applies, as one text. */
        private val others: Map<String, String>

        /** Why the scripts of a project the task does not reach cannot all be had. */
        private val untold = mutableListOf<String>()

        private val byModule = mutableMapOf<String, java.util.Optional<String>>()

        init {
            val settings = SETTINGS.filter(exists)
            val known = moduleDirs.values.toSet()
            val missing = configuring.firstOrNull { it in known && it !in buildFiles }
            unknown = when {
                settings.isEmpty() -> "the build has no settings script to read"
                missing != null -> "the build script of $missing is unknown"
                else -> gather(settings.map { it to true } + scriptsOf(configuring).map { it to false }, texts)
                    ?: withProperties()
            }
            others = if (unknown != null) emptyMap() else scriptsOf(known - configuring).filter { it !in texts }.associateWith { script ->
                val own = mutableMapOf<String, Script>()
                // A script that cannot be told may name anything.
                gather(listOf(script to false), own)?.let { why -> untold += why }
                own.values.joinToString("\n") { it.text }
            }
        }

        /** A path a script takes from a property is written in the properties file of a project, each value read here as a string. */
        private fun withProperties(): String? {
            dirs.map { "$it/gradle.properties".removePrefix("/") }.filter(exists).forEach { file ->
                val text = read(file) ?: return "$file cannot be read"
                val properties = runCatching { java.util.Properties().apply { load(text.reader()) } }.getOrNull() ?: return "$file cannot be read"
                texts[file] = Script(properties.values.joinToString("\n") { "\"$it\"" })
            }
            return null
        }

        private fun scriptsOf(modules: Collection<String>) = modules.mapNotNull { buildFiles[it] }.filter(exists)

        /**
         * [start], each script to whether the settings read it, and every script one of them applies,
         * into [into]; why one cannot be had, or null.
         */
        private fun gather(start: List<Pair<String, Boolean>>, into: MutableMap<String, Script>): String? {
            val bySettings = mutableSetOf<String>()
            val queue = ArrayDeque(start)
            while (queue.isNotEmpty()) {
                val (script, ofSettings) = queue.removeFirst()
                // Read again for a project that applies it too, where a declaration would be a naming.
                if (script in into && (ofSettings || script !in bySettings)) continue
                val text = read(script) ?: return "$script cannot be read"
                into[script] = Script(
                    text,
                    naming = if (ofSettings) withoutDeclarations(text, plainOnly = true) else text,
                    files = if (script in ownScripts && !reachesElsewhere(text)) withoutOwnFiles(text) else text,
                )
                if (ofSettings) bySettings += script else bySettings -= script
                val applied = applied(text) ?: return "$script applies a script this cannot tell"
                applied.forEach { target ->
                    val found = target.under(dirs, script.substringBeforeLast('/', "")).filter(exists)
                    if (found.isEmpty()) return "$script applies a script this cannot find"
                    queue += found.map { it to ofSettings }
                }
            }
            return null
        }

        /**
         * Why one of the scripts can read [path], a file of [module] at [dir]. One that configures a
         * module the task reaches can when it names the module ([namesModule]) or the file by its
         * own name. The script of any other project can when it also sets something outside that
         * project ([reachesElsewhere]), as the module's own script can whatever it names.
         */
        fun refusal(path: String, module: String, dir: String): String? {
            (unknown ?: untold.firstOrNull())?.let { return it }
            byModule.getOrPut(module) { java.util.Optional.ofNullable(moduleRefusal(module, dir)) }.orElse(null)?.let { return it }
            val name = path.substringAfterLast('/')
            texts.entries.firstOrNull { (_, script) -> script.files.contains(name, letterCase.ignored()) }?.let { return "${it.key} names the file" }
            return others.entries.firstOrNull { (_, text) -> text.contains(name, letterCase.ignored()) && reachesElsewhere(text) }?.let { "${it.key} names the file and reaches another project" }
        }

        /** Each script read, as written; null when one could not be had. */
        fun everyText(): List<String>? = if (unknown != null) null else texts.values.map { it.text }

        private fun moduleRefusal(module: String, dir: String): String? {
            texts.entries.firstOrNull { (_, script) -> namesModule(script.naming, module, dir, letterCase) }?.let { return "${it.key} names its module" }
            others.entries.firstOrNull { (_, text) -> namesModule(text, module, dir, letterCase) && reachesElsewhere(text) }
                ?.let { return "${it.key} names its module and reaches another project" }
            val own = mutableMapOf<String, Script>()
            gather(scriptsOf(ancestors(module)).filter { it !in texts }.map { it to false }, own)?.let { return it }
            return if (own.values.any { reachesElsewhere(it.text) }) "its module's build script reaches another project" else null
        }
    }

    /**
     * Whether [text] names [module] as [names] says, or by a path to a trailing part of its directory
     * [dir] (`"beta/x.txt"` read from `libs`, `"$shared/beta"`), or to a directory above it, listed whole:
     * `"$rootDir/libs"`, `".."`, or a tree of the root's.
     */
    private fun namesModule(text: String, module: String, dir: String, letterCase: LetterCase): Boolean {
        if (names(text, module, dir, settings = false, letterCase) || listsAbove(text)) return true
        fun trailing(segments: List<String>) = segments.indices.map { written(segments.drop(it).joinToString("/")) }
        val segments = dir.split('/')
        val above = (1 until segments.size).flatMap { trailing(segments.take(it)) }
        return Regex("""["'/\\](?:${trailing(segments).joinToString("|")})(?![\w-])""", options(letterCase)).containsMatchIn(text) ||
            (above.isNotEmpty() && Regex("""["'/\\](?:${above.joinToString("|")})[/\\]*["']""", options(letterCase)).containsMatchIn(text))
    }

    /** Whether [text] lists the root, or a directory above a project, whole ([LISTS_ABOVE]). */
    fun listsAbove(text: String): Boolean = LISTS_ABOVE.any { it.containsMatchIn(text) }

    /**
     * Whether [text] uses another project, or what the whole build shares, for more than its path,
     * whether it has a property, or a dependency on it: it may hand on a value read from a file.
     */
    private fun reachesElsewhere(text: String): Boolean {
        val read = READS_ELSEWHERE.replace(text, "")
        return ELSEWHERE.any { it.containsMatchIn(read) } || PROJECT_CALL.findAll(read).any { call ->
            !asDependency(read, call.range.first, call.range.last) &&
                !(HANDED_PROJECT.containsMatchIn(read.substring(0, call.range.first)) && read.substring(closing(read, call.range.last, '(', ')')).let(WHOLE_ARGUMENT::containsMatchIn))
        }
    }

    /** [text] without the calls that name files of the script's own project by nothing but strings: `files('package.json')`. */
    private fun withoutOwnFiles(text: String): String = OWN_FILES.replace(text, "")

    /**
     * The settings scripts, the build script of each of [modules] and of its ancestors, and each
     * script one of these applies: what they read when they configure is no input of a task, so
     * nothing else shows a value one of them takes from a file of another module.
     */
    fun scriptsConfiguring(
        modules: Set<String>,
        view: ClasspathView,
        read: (String) -> String?,
        exists: (String) -> Boolean,
        letterCase: LetterCase = LetterCase.of(view.rootDir),
    ): Scripts =
        Scripts(view.moduleDirs, view.buildFiles, read, exists, modules.flatMapTo(mutableSetOf(), ::ancestors), letterCase)

    /**
     * The whole text of the settings scripts, of every project's build script, of each script one of
     * these applies, and the values of each `gradle.properties`; null when they cannot all be had.
     * [moduleDirs] and [buildFiles] are as [ClasspathView] holds them.
     */
    fun everyScript(
        moduleDirs: Map<String, String>,
        buildFiles: Map<String, String>,
        read: (String) -> String?,
        exists: (String) -> Boolean,
    ): List<String>? =
        // Two projects can share a directory, which then holds one of them alone.
        Scripts(moduleDirs, buildFiles, read, exists, moduleDirs.values.toSet() + buildFiles.keys).everyText()

    /** What a path an `apply from` names is relative to. */
    private enum class Below { ROOT, PROJECT, SCRIPT }

    /** A script an `apply from` names: [path] below the root, whichever project applies it, or the applying script. */
    private class Target(val path: String, val from: Below) {
        /**
         * Root-relative, below each of [dirs] when a project applies it: which one applies the
         * script is not read, so each that has such a file counts, and so does [scriptDir]. None
         * when the path leaves the root from there.
         */
        fun under(dirs: Set<String>, scriptDir: String): List<String> {
            if (from == Below.ROOT) return listOfNotNull(normalized(path))
            val besideScript = normalized("$scriptDir/$path") ?: return emptyList()
            if (from == Below.SCRIPT) return listOf(besideScript)
            return (dirs.mapNotNull { normalized("$it/$path") } + besideScript).distinct()
        }

        private fun normalized(path: String): String? {
            val segments = mutableListOf<String>()
            path.split('/').forEach { segment ->
                when (segment) {
                    "", "." -> Unit
                    ".." -> if (segments.isEmpty()) return null else segments.removeAt(segments.lastIndex)
                    else -> segments += segment
                }
            }
            return segments.joinToString("/")
        }
    }

    /**
     * The scripts [text] applies with `apply from`, in any of its forms; null when one is named by
     * anything but a string literal, which may start with the root's or the project's directory, or
     * with a variable the script declares ([declared]).
     */
    private fun applied(text: String): List<Target>? {
        val targets = mutableListOf<Target>()
        APPLY.findAll(text).forEach { call ->
            val start = call.range.last + 1
            val open = start + text.substring(start).takeWhile(Char::isWhitespace).length
            val end = when (text.getOrNull(open)) {
                '(' -> closing(text, open, '(', ')')
                '{' -> closing(text, open, '{', '}')
                else -> start + (ARGUMENT_LINES.matchAt(text, start)?.value?.length ?: 0)
            }
            val arguments = text.substring(start, end)
            val before = text.substring(text.lastIndexOf('\n', call.range.first) + 1, call.range.first)
            if (APPLIES_A_SCRIPT.containsMatchIn(before) && !APPLIES_NO_SCRIPT.containsMatchIn(arguments) && !FROM.containsMatchIn(arguments)) return null
            FROM.findAll(arguments).forEach { from ->
                val literal = FROM_LITERAL.matchAt(arguments, from.range.first)?.groupValues?.get(2) ?: return null
                targets += target(literal) ?: declared(literal, text) ?: return null
            }
        }
        return targets
    }

    /** The script a string names, or null when its text alone does not tell. */
    private fun target(literal: String): Target? {
        val rooted = ROOT_DIR.find(literal)
        val inProject = PROJECT_DIR.find(literal)
        val path = literal.substring((rooted ?: inProject)?.range?.last?.plus(1) ?: 0)
        if ('$' in path || '\\' in path || ':' in path || (path == literal && path.startsWith("/"))) return null
        return Target(path, if (rooted != null) Below.ROOT else Below.PROJECT)
    }

    /**
     * The script [literal] names when it starts with a variable (`"$libDir/java.gradle"`) that [text]
     * gives one value only: a string, or a directory beside the script itself
     * (`new File(buildscript.sourceFile.parentFile, 'lib')`).
     */
    private fun declared(literal: String, text: String): Target? {
        val reference = LEADING_VARIABLE.find(literal) ?: return null
        val name = reference.groupValues[1].ifEmpty { reference.groupValues[2] }
        val rest = literal.substring(reference.range.last + 1)
        if (Regex("""(?<![\w$])$name\s*(?::\s*\w+\s*)?[-+*/]?=(?![=~])""").findAll(text).count() != 1) return null
        val value = Regex("""(?m)^[ \t]*(?:def|val|(?:final[ \t]+)?(?:String|File))[ \t]+$name[ \t]*=[ \t]*([^\n]*?)[ \t]*;?[ \t]*\r?$""")
            .find(text)?.groupValues?.get(1) ?: return null
        BESIDE_SCRIPT.matchEntire(value)?.let { return if ('$' in rest) null else Target("${it.groupValues[2]}$rest", Below.SCRIPT) }
        return WHOLE_LITERAL.matchEntire(value)?.let { target(it.groupValues[2] + rest) }
    }

    /** [path] and every Gradle path above it, the root `:` last. */
    private fun ancestors(path: String): List<String> {
        val found = mutableListOf(path)
        var current = path
        while (current.lastIndexOf(':') > 0) {
            current = current.substring(0, current.lastIndexOf(':'))
            found += current
        }
        if (path != ":") found += ":"
        return found
    }

    /** Why [text] reaches another project, the build at large, or files outside its module; else null. */
    fun reach(text: String): String? {
        REACHING.forEach { (pattern, what) -> pattern.find(text)?.let { return "names ${what ?: it.value.trim()}" } }
        // Split, so `"-Dx=../alpha"` or `"a ../b"` count as the path they hold.
        if (literals(text).any { literal -> literal.split(PIECE).any { PARENT_SEGMENT.containsMatchIn(it) } }) {
            return "names a path above its module (`..`)"
        }
        PROJECT_CALL.findAll(text).forEach { call ->
            if (!asDependency(text, call.range.first, call.range.last)) return "reaches another project with `project(...)`"
        }
        return null
    }

    /** Whether the `plugins {}`, `buildscript {}` or `apply {}` block, or a line applying a plugin, differs. */
    fun pluginsDiffer(base: String, current: String): Boolean = plugins(base) != plugins(current)

    private fun plugins(text: String): List<String> {
        val parts = mutableListOf<String>()
        listOf(PLUGINS_BLOCK, BUILDSCRIPT_BLOCK, APPLY_BLOCK).forEach { block ->
            block.findAll(text).forEach { start ->
                val open = start.range.last
                parts += text.substring(open, closing(text, open, '{', '}')).collapse()
            }
        }
        APPLIED.findAll(text).forEach { parts += it.value.collapse() }
        return parts
    }

    /**
     * Whether [text] names [module] or its directory [dir]: by its Gradle path, its directory as a
     * path, or its typesafe accessor (`projects.beta`). In a settings script, declaring the module
     * (`include`, `includeFlat`, a helper of the script's own such as `includeWithFlags` handed
     * nothing but string literals, and a descriptor's `projectDir`, `buildFileName` or `name`) is not
     * naming it, since every settings script declares every module. Where [letterCase] ignores case, the
     * directory in another names it too beside a quote or a separator, which `class Beta` has not.
     */
    fun names(text: String, module: String, dir: String, settings: Boolean, letterCase: LetterCase = LetterCase.TOLD_APART): Boolean {
        val read = if (settings) withoutDeclarations(text) else text
        val needles = listOf(
            Regex("""(?<![\w:-])${Regex.escape(module)}(?![\w-])"""),
            Regex("""(?<![\w.-])${Regex.escape(dir)}(?![\w-])"""),
            Regex("""(?<![\w])projects\.${Regex.escape(accessor(module))}(?![\w])"""),
        ) + if (letterCase.ignored()) listOf(Regex("""(?<![\w.-])${written(dir)}(?=["'/\\])|(?<=["'/\\])${written(dir)}(?![\w-])""", RegexOption.IGNORE_CASE)) else emptyList()
        return needles.any { it.containsMatchIn(read) }
    }

    /** [path] as a script may write it, on Windows with each `/` a backslash, itself escaped or not. */
    private fun written(path: String) = path.split('/').joinToString("""[/\\]+""", transform = Regex::escape)

    private fun options(letterCase: LetterCase) = if (letterCase.ignored()) setOf(RegexOption.IGNORE_CASE) else emptySet()

    /** The typesafe project accessor of a Gradle path: `:my-lib:core` is `myLib.core`. */
    private fun accessor(module: String): String = module.trim(':').split(':').joinToString(".") { segment ->
        segment.split('-', '_').filter { it.isNotEmpty() }.mapIndexed { i, part ->
            if (i == 0) part else part.replaceFirstChar(Char::uppercaseChar)
        }.joinToString("")
    }

    /** [plainOnly] leaves a declaration that holds more than names in, as `include(file("beta/x.txt").readLines())` does. */
    private fun withoutDeclarations(text: String, plainOnly: Boolean = false): String {
        var out = text
        // `include(":a", ":b")` and its multi-line form, through its closing parenthesis.
        var from = 0
        while (true) {
            val call = INCLUDE_CALL.find(out, from) ?: break
            val open = call.range.last
            val end = closing(out, open, '(', ')')
            if (plainOnly && !namesOnly(out.substring(open + 1, end))) from = open
            else out = out.removeRange(call.range.first, end)
        }
        // `include ':a', ':b'`, continued on the next line after a trailing comma.
        out = INCLUDE_GROOVY.replace(out) { call -> if (plainOnly && !namesOnly(call.value)) call.value else "" }
        out = INCLUDE_HELPER.replace(out, "")
        return DESCRIPTOR.replace(out) { line ->
            val value = line.value.substringAfter('=')
            if (plainOnly && (';' in line.value || (line.groupValues[1] == "name" && !namesOnly(value)))) line.value else ""
        }
    }

    /** Whether a declaration's [arguments] hold no path, call, block or further statement, a comment left out. */
    private fun namesOnly(arguments: String) = COMMENT.replace(arguments, "").none { it in "/({;" }

    /**
     * Whether the `project(...)` call from [start] to the `(` at [open] is the whole argument of a
     * dependency-configuration call: `implementation(project(":core"))`, `api project(path: ':x')`.
     */
    private fun asDependency(text: String, start: Int, open: Int): Boolean {
        val before = text.substring(0, start).trimEnd()
        val configuration = KOTLIN_CONFIGURATION.find(before)?.groupValues?.get(1)
            ?: GROOVY_CONFIGURATION.find(text.substring(0, start))?.groupValues?.get(1)
            ?: return false
        if (CONFIGURATIONS.none { configuration.lowercase().endsWith(it) }) return false
        val end = closing(text, open, '(', ')')
        val after = text.substring(end).trimStart(' ', '\t')
        return after.isEmpty() || after[0] in ")\n\r,;}"
    }

    /**
     * The index just past the [close] matching the [open] at [at], skipping string literals; the
     * text's length when there is none.
     */
    private fun closing(text: String, at: Int, open: Char, close: Char): Int {
        var depth = 0
        var i = at
        var quote: Char? = null
        while (i < text.length) {
            val c = text[i]
            when {
                quote != null -> if (c == '\\') i++ else if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == open -> depth++
                c == close -> if (--depth == 0) return i + 1
            }
            i++
        }
        return text.length
    }

    /** The string literals in [text], single, double and triple quoted. */
    private fun literals(text: String): List<String> = LITERAL.findAll(text).map { it.value }.toList()

    private fun String.collapse() = replace(Regex("""\s+"""), " ").trim()

    /** Every settings script Gradle reads at the root, relative to it. */
    val SETTINGS = listOf("settings.gradle.kts", "settings.gradle")

    private fun identifier(name: String) = Regex("""(?<![\w$])$name(?![\w$])""")

    /** What reaches past the module, each with how a refusal names it (null: as matched). */
    private val REACHING: List<Pair<Regex, String?>> = listOf(
        "allprojects", "subprojects", "rootProject", "parent", "childProjects", "findProject",
        "evaluationDependsOn", "getByPath", "findByPath", "rootDir", "settingsDir", "settingsDirectory",
        "parentFile", "getAllprojects", "getSubprojects", "getRootProject", "getParent", "getChildProjects",
        "getRootDir", "getSettingsDir", "getParentFile", "getGradle",
    ).map { identifier(it) to null } + listOf(
        // A top-level `configure(...)` reaches the projects it is handed; `x.configure {}` is a task's own.
        Regex("""(?<![\w$.])configure(?![\w$])""") to null,
        // `gradle.` as a receiver, not inside a package name or a catalog alias such as `libs.gradle.x`.
        Regex("""(?:(?<![\w$.])|(?<=\bproject\.))gradle\s*\.""") to "`gradle.`",
        Regex("""\bapply\s*\(?\s*from\b""") to "`apply from`",
        Regex("""\bSystem\s*\.\s*(?:setProperty|setProperties|getProperties)\b""") to "the JVM's system properties",
    )

    private val PARENT_SEGMENT = Regex("""(?:^|[/\\"'])\.\.(?:[/\\"']|$)""")

    private val PIECE = Regex("""[\s,;=:]+""")

    private val LITERAL = Regex(""""{3}[\s\S]*?"{3}|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'""")

    private val PROJECT_CALL = Regex("""(?<![\w$])project\s*\(""")

    /** The call a `project(...)` is the argument of, in Kotlin: `implementation(` or `"implementation"(`. */
    private val KOTLIN_CONFIGURATION = Regex("""(?:^|[^\w$.])"?(\w+)"?\s*\($""")

    /** The call a `project(...)` is the argument of, in Groovy: `implementation `. */
    private val GROOVY_CONFIGURATION = Regex("""(?:^|[^\w$.])(\w+)[ \t]+$""")

    /** How a dependency configuration's name ends, compared lower-cased. */
    private val CONFIGURATIONS = listOf(
        "implementation", "api", "compileonly", "runtimeonly", "compileonlyapi", "annotationprocessor",
        "kapt", "ksp", "classpath", "compile", "runtime", "testfixtures", "platform", "enforcedplatform",
    )

    private val PLUGINS_BLOCK = Regex("""(?<![\w$.])plugins\s*\{""")

    private val BUILDSCRIPT_BLOCK = Regex("""(?<![\w$.])buildscript\s*\{""")

    /** `apply { plugin("x") }` in Kotlin, whose body names the plugins. */
    private val APPLY_BLOCK = Regex("""(?<![\w$.])apply\s*\{""")

    private val APPLIED = Regex(
        """(?:\bapply\s*\(?\s*plugin\b|\bapply\s*<|\bapply\s*\(\s*mapOf\b|\bpluginManager\s*\.\s*apply\b|(?<![\w$])plugins\s*\.\s*(?:apply|withId)\b)[^\n]*"""
    )

    private val INCLUDE_CALL = Regex("""(?<![\w$.])include(?:Flat)?\s*\(""")

    private val INCLUDE_GROOVY = Regex("""(?m)(?<![\w$.])include(?:Flat)?[ \t]+(?:[^\n]*,[ \t]*(?://[^\n]*)?\r?\n)*[^\n]*""")

    /** Plain string literals, none interpolated and none a file's path, a line ending only after a comma. */
    private const val PLAIN_LITERALS = """(?:"[^"$\\/\n]*"|'[^'\\/\n]*')(?:[ \t]*,\s*(?:"[^"$\\/\n]*"|'[^'\\/\n]*'))*"""

    /**
     * `includeWithFlags ':beta', 'java'`, with or without parentheses, as a statement of its own: a
     * value taken from the call, or a block handed to it, can read the module it declares.
     */
    private val INCLUDE_HELPER = Regex(
        """(?m)^[ \t]*include(?!(?:Build|Flat)\b)[A-Z]\w*(?:[ \t]+$PLAIN_LITERALS|[ \t]*\(\s*$PLAIN_LITERALS\s*\))""" +
            """(?=[ \t]*;?[ \t]*(?:\r?$|//))(?![ \t]*(?://[^\n]*)?\s*\??\.)"""
    )

    private val APPLY = Regex("""(?<![\w$])apply(?![\w$])""")

    /** A call's arguments without parentheses: the rest of the line, and the next after a trailing comma, a comment after it or not. */
    private val ARGUMENT_LINES = Regex("""(?:[^\n]*,[ \t]*(?://[^\n]*)?\r?\n)*[^\n]*""")

    private val COMMENT = Regex("""//[^\n]*""")

    /**
     * What precedes an `apply` that can apply a script, on its line: no comment, and as a receiver
     * nothing but a name, the plugin container's aside.
     */
    private val APPLIES_A_SCRIPT = Regex("""^(?!.*//)(?!\s*\*)(?:.*[^.\w$])?(?:(?!(?:plugins|pluginManager)\b)\w+\s*\.\s*)?$""")

    /** Arguments of an `apply` that name a plugin or a block, or hand a project to one: `<X>()`, `{ }`, `plugin: 'x'`, `false`, `(project)`. */
    private val APPLIES_NO_SCRIPT = Regex("""^\s*(?:$|[<{=.,;)]|\(?\s*(?:(?:true|false|project|this|target)\b|\)))|(?<![\w$])plugin(?![\w$])""")

    /** What a script asks the root for and cannot set by it. A property's value is not here: it can be an object the script then changes. */
    private val READS_ELSEWHERE = Regex(
        """(?<![\w$])rootProject\s*\.\s*(?:(?:hasProperty|file|files)\s*\([^()\n]*\)|(?:projectDir|rootDir|name)(?![\w$])(?!\s*=(?!=)))(?!\s*(?:\?|!!)?\s*[.\[])"""
    )

    private val ELSEWHERE = listOf(
        "allprojects", "subprojects", "rootProject", "parent", "childProjects", "findProject", "getByPath", "findByPath",
        "getAllprojects", "getSubprojects", "getRootProject", "getParent", "getChildProjects", "getGradle",
    ).map(::identifier) + listOf(
        Regex("""(?<![\w$.])configure(?![\w$])"""),
        Regex("""(?:(?<![\w$.])|(?<=\bproject\.))gradle\s*[.\[{]"""),
        Regex("""\bSystem\s*\.\s*(?:setProperty|setProperties|getProperties)\b"""),
    )

    /** A project after another in one dependency declaration, or handed to a shadow jar's configuration or filter: `include(project(':x'))`. */
    private val HANDED_PROJECT = Regex("""(?:(?<![\w$.])project\s*\([^()\n]*\)\s*\)?\s*,|(?<![\w$.])(?:(?:include|exclude)\s*\(|shadow(?:\s*\(|[ \t])))\s*$""")

    private val WHOLE_ARGUMENT = Regex("""^\s*(?:[),\r\n]|$)""")

    /** `file('a', ...)` or `files(...)` of the script's own project, or the root's, with strings alone. */
    private val OWN_FILES = Regex("""(?<![\w$.])(?:(?:project|rootProject|inputs)\s*\.\s*)?files?\s*\(\s*$PLAIN_LITERALS\s*\)""")

    /** The root's directory, as an expression. */
    private const val ROOT_PATH = """(?:(?:(?:project|rootProject)\s*\.\s*)?rootDir|rootProject\s*\.\s*projectDir)"""

    /** A listing of a directory above every project: a path that ends in `..`, a project's parent, or a tree of the root. */
    private val LISTS_ABOVE = listOf(
        Regex("""["'](?:[^"'\n]*/)?\.\./?["']"""),
        Regex("""(?<![\w$])projectDir\s*\.\s*(?:parentFile|getParentFile)(?![\w$])"""),
        Regex("""(?<![\w$])(?:fileTree|from)\s*\(?\s*(?:dir\s*[:=]\s*)?(?:["']\$\{?)?$ROOT_PATH\}?/?["']?\s*(?:[,)\]{\r\n]|$)"""),
        Regex("""(?<![\w$])rootProject\s*\.\s*fileTree\s*\(?\s*(?:dir\s*[:=]\s*)?["']\.?/?["']"""),
        Regex("""(?<![\w$])$ROOT_PATH\s*\.\s*(?:list|listFiles|walk\w*|each\w+|traverse)(?![\w$])"""),
        Regex("""\bFiles\s*\.\s*(?:walk\w*|list|find|newDirectoryStream)\s*\(\s*$ROOT_PATH(?![\w$])"""),
    )

    private val FROM = Regex("""(?<![\w$])from(?![\w$])""")

    /** `from: 'x'`, `from = "x"`, `"from" to "x"`, `from("x")` or `from 'x'`, the literal whole. */
    private val FROM_LITERAL = Regex(
        """from["']?\s*(?::|=|\bto\b|\()?\s*(["'])((?:(?!\1)[^\n])+)\1(?=\s*(?:[)}\],;\r\n]|$))"""
    )

    private val WHOLE_LITERAL = Regex("""(["'])([^"'\n]*)\1""")

    private val BESIDE_SCRIPT = Regex("""new\s+File\(\s*buildscript\.sourceFile\.parentFile\s*,\s*(["'])([^"'$\\\n]*)\1\s*\)""")

    private val LEADING_VARIABLE = Regex("""^\$(?:\{(\w+)\}|(\w+))(?=/)""")

    private val ROOT_DIR = dirReference("""(?:project\.)?rootDir|(?:project\.)?rootProject\.projectDir""")

    private val PROJECT_DIR = dirReference("""(?:project\.)?projectDir""")

    /** `$name/` or `${name}/` at the start of a string. */
    private fun dirReference(names: String) = Regex("""^\$(?:\{(?:$names)\}|(?:$names))/""")

    private val DESCRIPTOR = Regex(
        """(?m)^.*\b(?:project|findProject)\s*\(\s*["'][^"']*["']\s*\)\s*!?!?\??\.\s*(projectDir|buildFileName|name)\s*=.*$"""
    )

    /** Repository-relative text through the working tree, null when it cannot be read. */
    fun reader(rootDir: File): (String) -> String? = { path -> runCatching { File(rootDir, path).readText() }.getOrNull() }

    /**
     * A repository-relative file's text at each of [against], through git; unknown for one the
     * working tree's drift since the capture changed ([moved]), whose captured text git does not hold.
     */
    fun bases(rootDir: File, against: List<String>, moved: Set<String>): (String) -> List<Base> = { path ->
        against.distinct().map { base ->
            // `./`: the path is relative to the root project, which git runs in, not to the repository.
            val text = ChangeDetection.rawGit(rootDir, listOf("show", "$base:./$path"))
            when {
                text != null -> Base.Text(text)
                ChangeDetection.rawGit(rootDir, listOf("ls-tree", "--name-only", base, "--", path))?.isBlank() == true -> Base.Absent
                else -> Base.Unknown
            }
        } + if (path in moved) listOf(Base.Unknown) else emptyList()
    }
}
