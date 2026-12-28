package io.github.zeuspizza.yoriwake.gradle.change

/** Whether the paths HEAD did not pin where a run started leave the tree clean, as `git status` has it: all of them ignored. */
internal object CleanStart {

    /** How many paths git is asked about by name: a command line holds no more on every system. */
    private const val BY_NAME = 200

    private val IGNORED = listOf("ls-files", "-z", "--others", "--ignored", "--exclude-standard", "--")

    /** Null when it is not known. [buildOutput] holds none of [paths], and more ignored files than all else. */
    fun of(paths: Set<String>, buildOutput: Collection<String>, git: (List<String>) -> String?): Boolean? {
        if (paths.isEmpty()) return true
        val among = if (paths.size <= BY_NAME) paths.map { ":(literal)$it" }
        else listOf(".", ":(exclude,glob)**/.gradle/**", ":(exclude,glob)**/.kotlin/**") + WorkingTree.leavingOut(buildOutput)
        // Tracked files are never among the answers, whatever a pattern says.
        val ignored = git(IGNORED + among) ?: return null
        return ignored.split('\u0000').toHashSet().containsAll(paths)
    }
}
