package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.JavaAgents
import java.io.File
import java.io.Serializable

/**
 * The strict settings that judge how a test JVM starts, and [aliasReads], which only decides what
 * one records, as plain values a task action may hold. A selecting or complement run that finds the
 * gap of one of the first runs every test ([refusal]). A recording under any says so in the map's
 * environment ([components]), and only a map that says so is selected from under it: one recorded
 * without the setting may lack what an unseen agent hid, hold what a launcher ran while another
 * discovered as tests of its own, digest a classpath file as it was before a wrapper wrote it, or
 * miss a read through an alias.
 */
internal data class StrictStart(
    val javaAgent: Boolean = false,
    val nestedLauncher: Boolean = false,
    val wrappedActions: Boolean = false,
    val aliasReads: Boolean = false,
) : Serializable {

    /** The settings that are on, by name: an input of the test task, and part of a selection record's stamp. */
    val names: List<String> get() = listOfNotNull(
        SettingsCatalog.javaAgentStrict.name.takeIf { javaAgent },
        SettingsCatalog.nestedLauncherStrict.name.takeIf { nestedLauncher },
        SettingsCatalog.wrappedActionsStrict.name.takeIf { wrappedActions },
        SettingsCatalog.aliasReadsStrict.name.takeIf { aliasReads },
    )

    /**
     * What a map recorded by a test JVM started with [agents], by a task whose actions the build
     * [wrapped] or not, says of each setting that is on. [reviewed] are the reviewed agents beside
     * them; null where they are not to be compared.
     */
    fun components(agents: List<JavaAgents.Found>, wrapped: Boolean = false, reviewed: List<String>? = null): Map<String, String> = listOfNotNull(
        (SettingsCatalog.javaAgentStrict.name to found(agents.map { if (it.unread) "an argument file it could not read (${File(it.jar).name})" else it.jar })).takeIf { javaAgent },
        // The test JVM looks for this gap itself, so a map says only that it did.
        (SettingsCatalog.nestedLauncherStrict.name to EnvironmentFingerprint.NOTHING_FOUND).takeIf { nestedLauncher },
        (SettingsCatalog.wrappedActionsStrict.name to if (wrapped) "wrapped actions" else EnvironmentFingerprint.NOTHING_FOUND).takeIf { wrappedActions },
        // The test JVM places such a read as it records it, so a map says only that it did.
        (SettingsCatalog.aliasReadsStrict.name to EnvironmentFingerprint.NOTHING_FOUND).takeIf { aliasReads },
    ).associate { (name, value) -> EnvironmentFingerprint.STRICT + name to value } +
        if (javaAgent && reviewed != null) mapOf(EnvironmentFingerprint.REVIEWED_AGENTS to found(reviewed)) else emptyMap()

    /** Why a run whose test JVM starts with [agents], its actions [wrapped] or not, may not leave tests out, or null when it may. */
    fun refusal(agents: List<JavaAgents.Found>, wrapped: Boolean = false): Pair<RefusalKind, String>? = when {
        javaAgent && agents.isNotEmpty() -> RefusalKind.JAVA_AGENT to startsWith(agents)
        wrappedActions && wrapped -> RefusalKind.WRAPPED_TASK_ACTIONS to
            "the test task's actions are wrapped, so yoriwake cannot tell what runs after its last look at the task's " +
            "configuration and classpath files"
        else -> null
    }

    private fun startsWith(found: List<JavaAgents.Found>): String {
        val (files, agents) = found.partition(JavaAgents.Found::unread)
        return if (agents.isNotEmpty()) {
            "the test JVM starts with ${if (agents.size == 1) "the Java agent" else "the Java agents"} ${agents.joinToString()}, " +
                "whose rewrites of JDK methods yoriwake cannot see"
        } else {
            "the test JVM starts with ${if (files.size == 1) "an argument file" else "argument files"} that could not be read: " +
                "${files.joinToString()}; a Java agent named there would go unseen"
        }
    }

    private fun found(what: List<String>) = if (what.isEmpty()) EnvironmentFingerprint.NOTHING_FOUND else what.distinct().sorted().joinToString()

    companion object {
        private const val serialVersionUID = 1L

        fun of(values: SettingValues) = StrictStart(
            javaAgent = values[SettingsCatalog.javaAgentStrict],
            nestedLauncher = values[SettingsCatalog.nestedLauncherStrict],
            wrappedActions = values[SettingsCatalog.wrappedActionsStrict],
            aliasReads = values[SettingsCatalog.aliasReadsStrict],
        )
    }
}
