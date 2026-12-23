package io.github.zeuspizza.yoriwake.maven

// Which licence plugins of the reactor root would check the files under `.yoriwake/`, decided from
// their declarations alone, so a unit test can load it without Maven on its class path.

/** Licence plugins, by key, whose goals list every file under the module they run in. */
internal val TREE_WALKING_LICENCE_PLUGINS = setOf("com.mycila:license-maven-plugin", RAT)

internal const val RAT = "org.apache.rat:apache-rat-plugin"

/** Whether RAT at [version] lists hidden directories, which it leaves out from 0.16.1 on, as `MavenBuild`'s `LICENCE_CHECKS` has it; an unknown version counts as a later one. */
internal fun ratListsHidden(version: String?): Boolean =
    version?.let { Regex("""0\.(\d+)(?:-.*)?""").matchEntire(it) }?.let { it.groupValues[1].toInt() <= 16 } == true

/**
 * Whether RAT at [version] refuses the files under `.yoriwake`, unless a file set's own excludes name
 * them: [gitignore] is the root's, null when RAT does not read it, and [excludesFiles] hold a pattern a line.
 */
internal fun ratRefusesState(version: String?, gitignore: String?, excludesFiles: List<String>): Boolean =
    ratListsHidden(version) && (gitignore == null || !ignoresState(gitignore)) && excludesFiles.none { excludesState(it.lines().filter(String::isNotBlank)) }

/**
 * Whether [gitignore] holds the state directory in a form RAT leaves its files out by: it takes
 * `.yoriwake`, which git reads as the directory, for a file.
 */
internal fun ignoresState(gitignore: String): Boolean = gitignore.lineSequence().any { line ->
    line.trim().removePrefix("**/").removePrefix("/") in setOf(".yoriwake/", ".yoriwake/**")
}

/** One set of files a licence plugin checks: its include and exclude patterns, as declared. */
internal class LicenceFileSet(val includes: List<String>, val excludes: List<String>)

/** A file of each kind `.yoriwake/` holds, relative to the module, to match a set's includes against. */
private val STATE_FILES = listOf(
    ".yoriwake/yoriwake-capture-stats.pending",
    ".yoriwake/yoriwake/module/run-host-1.properties",
    ".yoriwake/yoriwake/module/index.tsv",
    ".yoriwake/yoriwake/module/raw/worker/overhead.txt",
)

/**
 * The keys among [plugins], each mapped to the file sets its configuration declares, of the
 * licence plugins with a set that includes files under `.yoriwake` (every file, when it names no
 * include) and excludes nothing there.
 */
internal fun licencePluginsListingState(plugins: Map<String, List<LicenceFileSet>>): List<String> =
    plugins.filter { (key, sets) -> key in TREE_WALKING_LICENCE_PLUGINS && sets.any(::listsState) }.keys.toList()

private fun listsState(set: LicenceFileSet): Boolean {
    if (excludesState(set.excludes)) return false
    val includes = set.includes.ifEmpty { listOf("**") }.map(::antPattern)
    return STATE_FILES.any { file -> includes.any { it.matches(file) } }
}

/** Whether [excludes] name the state directory, or leave out every file in it by a wider pattern, as one for every hidden directory. */
private fun excludesState(excludes: List<String>): Boolean {
    if (excludes.any { ".yoriwake" in it }) return true
    val patterns = excludes.map(::antPattern)
    return STATE_FILES.all { file -> patterns.any { it.matches(file) } }
}

/** An Ant-style path pattern, as Maven plugins read `<include>`: `**` spans directories, `*` and `?` do not. */
private fun antPattern(pattern: String): Regex {
    val text = pattern.trim().replace('\\', '/').let { if (it.endsWith("/")) "$it**" else it }
    val regex = StringBuilder()
    var i = 0
    while (i < text.length) {
        when {
            text.startsWith("**/", i) -> { regex.append("(?:.*/)?"); i += 3 }
            text.startsWith("**", i) -> { regex.append(".*"); i += 2 }
            text[i] == '*' -> { regex.append("[^/]*"); i++ }
            text[i] == '?' -> { regex.append("[^/]"); i++ }
            else -> { regex.append(Regex.escape(text[i].toString())); i++ }
        }
    }
    return Regex(regex.toString())
}
