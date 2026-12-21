package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun

/**
 * The `{pattern,...}` part a `dependsOn` entry may end with, read alike by the Gradle plugin and the
 * Maven extension so both accept and refuse the same entries. Each build wraps a refusal in its own
 * failure, naming its owner.
 */
internal object ScopedEntry {

    /**
     * The part of an entry after `=`, split into its glob and the text inside its trailing `{...}`,
     * null for an entry that names no tests. A glob holds no brace (PathGlob refuses one), so a
     * trailing `{...}` is the test patterns.
     */
    fun split(rest: String): Pair<String, String?> =
        if (rest.endsWith("}") && '{' in rest) rest.substringBeforeLast('{') to rest.substringAfterLast('{').dropLast(1)
        else rest to null

    /** The patterns [inside] the braces, trimmed, as [problem] reads them. */
    fun patterns(inside: String): List<String> = inside.split(',').map(String::trim)

    /**
     * Why [inside] is no list of test patterns, as the tail of "which ...", or null when it is. A
     * pattern is matched against a test's full name, so one with neither a `.` nor a `*` names no
     * test: it is a brace glob (`app.{yml,yaml}`) read as patterns, or a class written without its
     * package. [plain] is the build's spelling of an entry with no patterns, which runs the whole
     * task or execution.
     */
    fun problem(inside: String, plain: String): String? {
        val patterns = patterns(inside)
        if (patterns.any(String::isEmpty)) return "has an empty test pattern"
        for (pattern in patterns) {
            if (pattern.startsWith("@")) return "names an annotation, '$pattern', which a scoped entry does not take"
            if (pattern.any { it in "{};=" }) return "has a test pattern, '$pattern', that is not a name"
            if ('.' !in pattern && '*' !in pattern) {
                return "has a test pattern, '$pattern', that is no full test name (a brace glob is not supported)"
            }
            if (runCatching { AlwaysRun.from(pattern) }.isFailure) {
                return "has a test pattern, '$pattern', that would run every test of the task: use `$plain` for that"
            }
        }
        return null
    }
}
