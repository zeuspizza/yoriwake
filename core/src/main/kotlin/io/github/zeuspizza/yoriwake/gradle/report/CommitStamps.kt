package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.select.Glob
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import java.io.File
import java.util.Properties

/**
 * Where a build hands its tests the id of the checked-out commit: in a system property, which makes
 * the environment differ at every other commit, or in a properties file it writes onto the test class
 * path, which moves with every commit. Told by the value, so whichever plugin or script puts it there
 * is found and one that is switched off is not. Only names and paths leave this object, never a value.
 */
internal object CommitStamps {

    /**
     * What the host knows of one test task: [head], the id of the checked-out commit; [properties], the
     * system properties its test JVM is given, a name as often as it is given; [classpath], and the
     * [buildDirs] whose output it holds, under [rootDir]; [homes], the directories a run compares as
     * placeholders besides the root; [normalization], what the build's own leaves out of the class path.
     * No data class, so that no text of it holds a value.
     */
    class Facts(
        val head: String,
        val properties: List<Pair<String, String>>,
        val classpath: Collection<File>,
        val buildDirs: Collection<String>,
        val rootDir: File,
        val homes: Collection<File> = emptyList(),
        val normalization: ClasspathFiles.Normalization? = null,
    )

    /** The system property [argument] of a JVM sets and its value, or null when it sets none. */
    fun property(argument: String): Pair<String, String>? =
        argument.takeIf { it.startsWith("-D") }?.removePrefix("-D")?.let { it.substringBefore('=') to it.substringAfter('=', "") }

    /** What an entry offers: the [values] to add to the setting, and every name or path they leave out. */
    class Offer(val values: List<String>, val leftOut: List<String>)

    private val HEX = Regex("(?<![0-9a-fA-F])[0-9a-fA-F]{7,}(?![0-9a-fA-F])")

    /** Whether [text] holds [head], whole or cut to 7 digits or more, as `git describe` and a version write it. */
    fun holds(text: String, head: String): Boolean = HEX.findAll(text).any { head.startsWith(it.value, ignoreCase = true) }

    private val COMMIT_ID = Regex("""^(.+?)\.commit\.id(\..*)?$""")

    /** What Git plugins for Maven and Gradle call their values, after the prefix. */
    private val PLUGIN_NAME = Regex(
        """branch|dirty|tags?|commit\.(id(\..+)?|time|(author|committer)\.time|user\.(name|email)|message\.(full|short))|""" +
            """build\.(host|time|version|number(\.unique)?|user\.(name|email))|closest\.tag\.(name|commit\.count)|""" +
            """local\.branch\.(ahead|behind)|remote\.origin\.url|total\.commit\.count""",
    )

    /**
     * The names among [given] that hold [head], as globs. One a Git plugin set, told by a second name
     * under its `<prefix>.commit.`, stands for all it set, as the branch and the build's time beside it
     * move too and hold no id: `<prefix>.*`, or each by name where the build keeps something of its own
     * under that prefix. Any other stands for itself.
     */
    private fun globs(given: List<Pair<String, String>>, head: String): List<String> {
        val names = given.map { it.first }.distinct()
        fun ofPlugin(name: String): List<String>? {
            val prefix = COMMIT_ID.find(name)?.groupValues?.get(1) ?: return null
            val (plugins, others) = names.filter { it.startsWith("$prefix.") }.partition { PLUGIN_NAME.matches(it.removePrefix("$prefix.")) }
            if (plugins.count { it.startsWith("$prefix.commit.") } < 2) return null
            return if (others.isEmpty()) listOf("$prefix.*") else plugins
        }
        val found = given.filter { (_, value) -> holds(value, head) }.flatMap { (name, _) -> ofPlugin(name) ?: listOf(name) }.distinct().sorted()
        return found.filter { one -> found.none { it != one && Glob.matches(it, one) } }
    }

    /**
     * What `systemPropertyIgnore` would take for [facts], or null: no property holds the id, [ignored]
     * covers what came with it, or a test is known to have read one that would be left out, set today or
     * not ([reads]). A read of the whole table (`*`) names none.
     */
    fun properties(facts: Facts, ignored: List<String>, reads: Set<String>): Offer? {
        // As a run compares them: a directory named by the commit is no difference.
        val places = (facts.homes + facts.rootDir).flatMap { listOf(it.path, runCatching { it.canonicalPath }.getOrDefault(it.path)) }
            .filter { it.length > 1 }.distinct().sortedByDescending { it.length }
        val given = facts.properties.filter { (name, _) -> !name.startsWith("yoriwake.") }
            .map { (name, value) -> name to places.fold(value) { text, place -> text.replace(place, "") } }
        val compared = given.map { it.first }.filter { name -> ignored.none { Glob.matches(it.trim(), name) } }
        // Told by every name, as the id alone may be ignored while the branch beside it still moves.
        val globs = globs(given, facts.head).filter { glob -> compared.any { Glob.matches(glob, it) } }
        if (globs.isEmpty() || reads.any { read -> globs.any { Glob.matches(it, read) } }) return null
        return Offer(globs, compared.filter { name -> globs.any { Glob.matches(it, name) } }.distinct().sorted())
    }

    /**
     * What `stampedFiles` would take for [facts], or null: the properties files directly in a directory
     * of the class path the build writes that hold the whole id and nothing but such values, as a setting
     * of the build's own beside them would move unseen; each is shown with its keys. Not those [stamped]
     * lists or the build's normalization leaves out, nor those no test JVM read ([reads], null when the
     * map does not say).
     */
    fun files(facts: Facts, stamped: List<String>, reads: () -> List<String>?): Offer? {
        fun place(file: File) = file.absoluteFile.toPath().normalize()
        val root = place(facts.rootDir)
        val outputs = facts.buildDirs.map { place(File(it)) }
        val found = facts.classpath.filter { dir -> dir.isDirectory && place(dir).let { it.startsWith(root) && outputs.any(it::startsWith) } }
            .flatMap { it.listFiles { file -> file.isFile && file.extension == "properties" }.orEmpty().toList() }
            .filter { facts.normalization?.ignoresResource(it.name) != true }
            .mapNotNull { file -> keysOfTheCommit(file, facts.head)?.let { root.relativize(place(file)).joinToString("/") to it } }
            // A path the setting refuses, or one named by this commit, would be no use in it.
            .filter { (path, _) -> PathIgnore.problem(path) == null && !holds(path, facts.head) && stamped.none { PathIgnore.matches(it, path) } }
            .toMap().toSortedMap()
        if (found.isEmpty()) return null
        val read = reads()?.let { PathIgnore.readLocations(it, found.keys, LetterCase.of(facts.rootDir)) } ?: found.keys
        val offered = found.filterKeys { it in read }
        return if (offered.isEmpty()) null else Offer(offered.keys.toList(), offered.map { (path, keys) -> "$path: ${keys.joinToString()}" })
    }

    /** The keys of [file] where one holds [head] whole and every other came with it; else null. */
    private fun keysOfTheCommit(file: File, head: String): List<String>? = runCatching {
        val properties = Properties().apply { file.inputStream().use(::load) }
        val given = properties.stringPropertyNames().map { it to properties.getProperty(it) }
        val globs = globs(given, head)
        given.map { it.first }.sorted().takeIf { keys ->
            given.any { (_, value) -> value.contains(head, ignoreCase = true) } && keys.all { key -> globs.any { Glob.matches(it, key) } }
        }
    }.getOrNull()

    /**
     * The line that adds [values] to [setting], a list that holds [there] now, on [host]. A POM's
     * element is the whole list, so there the line repeats what it holds; [element] names each value.
     */
    fun line(setting: SettingsCatalog.Entry<*>, element: String, values: List<String>, there: List<String>, host: Doctor.Host): String = when (host) {
        Doctor.Host.GRADLE -> values.joinToString(", ") { "\"${it.replace("$", "\\$")}\"" }
            .let { "yoriwake { ${setting.extension}.${if (values.size == 1) "add" else "addAll"}($it) }" }
        Doctor.Host.MAVEN -> (there + values).distinct()
            .joinToString("") { "<$element>${it.replace("&", "&amp;").replace("<", "&lt;")}</$element>" }
            .let { Doctor.settingLine(setting, it, host) + if (there.isEmpty()) "" else ", in place of the one there" }
    }
}
