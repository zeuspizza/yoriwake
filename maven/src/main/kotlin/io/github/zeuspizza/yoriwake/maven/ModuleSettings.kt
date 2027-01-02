package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.ReadOnFirstAsk
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject

/**
 * How a Maven module's settings are read, one reader per catalog entry, each through the
 * [Settings] reader its runs use, so parsing and messages stay there. A goal holds one value per
 * module for the invocation, so a setting is read once however many executions ask.
 */
internal class ModuleSettings private constructor(val project: MavenProject, val session: MavenSession) {

    // One reading of each element group per module: its entries' readers share it.
    /** Whether `strict` is on: the value each setting it covers takes when the module does not set it. */
    private val strict by lazy { Settings.strictOf(project, session) ?: false }
    private val ignore by lazy { Settings.pathIgnoreOf(project, session, strict) }
    private val environment by lazy { Settings.environmentOf(project, session) }

    companion object {
        /** [project]'s settings, each read on first ask. */
        fun of(project: MavenProject, session: MavenSession): SettingValues {
            val module = ModuleSettings(project, session)
            return ReadOnFirstAsk(READERS.mapValues { (_, read) -> { read(module) } })
        }

        internal val READERS: Map<SettingsCatalog.Entry<*>, (ModuleSettings) -> Any?> = mapOf(
            SettingsCatalog.alwaysRun to { m: ModuleSettings -> Settings.alwaysRunOf(m.project, m.session) },
            // Read as the recording reads it: from the POM too, and `=false` is off.
            SettingsCatalog.isolatedCapture to { m: ModuleSettings ->
                Declines.property(m.project, m.session, SettingNames.ISOLATED_CAPTURE)
                    ?.let { it.isEmpty() || it.equals("true", ignoreCase = true) } == true
            },
            SettingsCatalog.recordSequentially to { m: ModuleSettings -> Settings.recordSequentiallyOf(m.project, m.session) },
            SettingsCatalog.narrowDependencies to { m: ModuleSettings -> Settings.narrowDependenciesOf(m.project, m.session) },
            SettingsCatalog.narrowPlainRunners to { m: ModuleSettings -> Settings.narrowPlainRunnersOf(m.project, m.session) },
            SettingsCatalog.narrowLineOnlyChanges to { m: ModuleSettings -> Settings.narrowLineOnlyChangesOf(m.project, m.session) },
            SettingsCatalog.testWrittenPathsUnread to { m: ModuleSettings -> Settings.testWrittenPathsUnreadOf(m.project, m.session) },
            SettingsCatalog.looseSourcesUnread to { m: ModuleSettings -> Settings.looseSourcesUnreadOf(m.project, m.session) },
            SettingsCatalog.failFastOrder to { m: ModuleSettings -> Settings.failFastOrderOf(m.project, m.session) },
            SettingsCatalog.namedTestsHint to { m: ModuleSettings -> Settings.namedTestsHintOf(m.project, m.session) },
            SettingsCatalog.carryCoverage to { m: ModuleSettings -> Settings.carryCoverageOf(m.project, m.session) },
            SettingsCatalog.reportDeselected to { m: ModuleSettings -> Settings.reportDeselectedOf(m.project, m.session) },
            SettingsCatalog.maxUncoveredChangedLines to { m: ModuleSettings -> Settings.maxUncoveredChangedLinesOf(m.project, m.session) },
            SettingsCatalog.pathIgnore to { m: ModuleSettings -> m.ignore.entries },
            SettingsCatalog.pathIgnoreDefaults to { m: ModuleSettings -> m.ignore.defaults },
            SettingsCatalog.pathIgnoreNodeStrict to { m: ModuleSettings -> m.ignore.nodeStrict },
            SettingsCatalog.stampedFiles to { m: ModuleSettings -> m.ignore.stampedFiles },
            SettingsCatalog.notReadByTests to { m: ModuleSettings -> m.ignore.notReadByTests },
            SettingsCatalog.stampedConstants to { m: ModuleSettings -> Settings.stampedConstantsOf(m.project, m.session) },
            SettingsCatalog.environmentInclude to { m: ModuleSettings -> m.environment.environmentInclude },
            SettingsCatalog.systemPropertyIgnore to { m: ModuleSettings -> m.environment.systemPropertyIgnore },
            SettingsCatalog.secretNames to { m: ModuleSettings -> m.environment.secretNames },
            SettingsCatalog.loadedClassesStrict to { m: ModuleSettings ->
                Settings.loadedClassesStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.loadedClassesStrict, m.strict)
            },
            SettingsCatalog.nativeReviewedStrict to { m: ModuleSettings -> Settings.nativeReviewedStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.nativeReviewedStrict, m.strict) },
            SettingsCatalog.editedTestClassStrict to { m: ModuleSettings -> Settings.editedTestClassStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.editedTestClassStrict, m.strict) },
            SettingsCatalog.otherModulesStrict to { m: ModuleSettings -> Settings.otherModulesStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.otherModulesStrict, m.strict) },
            SettingsCatalog.ideStateStrict to { m: ModuleSettings -> Settings.ideStateStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.ideStateStrict, m.strict) },
            SettingsCatalog.lineEndingsStrict to { m: ModuleSettings -> Settings.lineEndingsStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.lineEndingsStrict, m.strict) },
            SettingsCatalog.javaAgentStrict to { m: ModuleSettings -> Settings.javaAgentStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.javaAgentStrict, m.strict) },
            SettingsCatalog.nestedLauncherStrict to { m: ModuleSettings -> Settings.nestedLauncherStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.nestedLauncherStrict, m.strict) },
            SettingsCatalog.buildOutputStrict to { m: ModuleSettings -> Settings.buildOutputStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.buildOutputStrict, m.strict) },
            SettingsCatalog.aliasReadsStrict to { m: ModuleSettings -> Settings.aliasReadsStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.aliasReadsStrict, m.strict) },
            SettingsCatalog.jvmArgumentsStrict to { m: ModuleSettings -> Settings.jvmArgumentsStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.jvmArgumentsStrict, m.strict) },
            SettingsCatalog.zoneAndLocaleStrict to { m: ModuleSettings -> Settings.zoneAndLocaleStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.zoneAndLocaleStrict, m.strict) },
            SettingsCatalog.environmentReadsStrict to { m: ModuleSettings -> Settings.environmentReadsStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.environmentReadsStrict, m.strict) },
            SettingsCatalog.complementStampStrict to { m: ModuleSettings -> Settings.complementStampStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.complementStampStrict, m.strict) },
            SettingsCatalog.attributeReadsStrict to { m: ModuleSettings -> Settings.attributeReadsStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.attributeReadsStrict, m.strict) },
            SettingsCatalog.jdkInternalsStrict to { m: ModuleSettings -> Settings.jdkInternalsStrictOf(m.project, m.session) ?: SettingsCatalog.unset(SettingsCatalog.jdkInternalsStrict, m.strict) },
            SettingsCatalog.strict to { m: ModuleSettings -> m.strict },
            // The file as given; Selection reads what it lists.
            SettingsCatalog.trustedMaps to { m: ModuleSettings -> m.session.userProperties.getProperty(SettingNames.TRUSTED_MAPS) },
        )

        /** The entries Maven reads that have no per-module reader here, each with where it is read instead. */
        internal val NOT_READ: Map<SettingsCatalog.Entry<*>, String> = buildMap {
            val invocation = "a switch of the invocation, read by Selection, RunPlan or the goal that takes it"
            listOf(
                SettingsCatalog.select, SettingsCatalog.observe, SettingsCatalog.complement, SettingsCatalog.fullRun,
                SettingsCatalog.base, SettingsCatalog.mode, SettingsCatalog.measureToll,
                SettingsCatalog.instrumentedSeconds, SettingsCatalog.uninstrumentedSeconds, SettingsCatalog.replay,
            ).forEach { put(it, invocation) }
            val reactor = "read once for the reactor by Settings.of, from its first module that declares the plugin"
            listOf(
                SettingsCatalog.enabled, SettingsCatalog.fullRunBranches, SettingsCatalog.fullRunEveryBuilds,
                SettingsCatalog.fullRunEveryDays, SettingsCatalog.largeChangeThreshold,
            ).forEach { put(it, reactor) }
            put(SettingsCatalog.isolatedCaptureForks, "parsed per module into a count by Settings.isolatedCaptureForksOf")
            put(SettingsCatalog.isolatedCaptureBudget, "parsed per module into a budget by Settings.isolatedCaptureBudgetOf")
            put(SettingsCatalog.dependsOn, "parsed by Settings.dependsOnOf against the reactor's executions, which it needs")
        }
    }
}
