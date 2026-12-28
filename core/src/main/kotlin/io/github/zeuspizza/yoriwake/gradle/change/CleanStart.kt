package io.github.zeuspizza.yoriwake.gradle.change

/** Whether the paths HEAD did not pin where a run started leave the tree clean, as `git status` has it: all of them ignored. */
internal object CleanStart {

    /** More than this are not asked about, and the tree is not called clean. */
    private const val MOST = 200

    fun of(paths: Collection<String>, git: (List<String>) -> String?): Boolean {
        if (paths.isEmpty()) return true
        if (paths.size > MOST) return false
        // A tracked file is never among the answers, whatever a pattern says; a name with a line end is quoted.
        val ignored = git(listOf("check-ignore", "--") + paths) ?: return false
        return ignored.lines().count(String::isNotEmpty) == paths.size
    }
}
