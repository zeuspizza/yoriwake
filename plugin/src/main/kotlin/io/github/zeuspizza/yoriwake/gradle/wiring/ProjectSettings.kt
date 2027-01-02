package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.ReadOnFirstAsk
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.YoriwakeExtension
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.validated
import io.github.zeuspizza.yoriwake.gradle.fullRunBranches
import org.gradle.api.InvalidUserDataException
import org.gradle.api.Project

/**
 * How a Gradle project's settings are read, one reader per catalog entry: the `-P` flag where it
 * has one, as [Settings] parsed it when the plugin was applied, over the project's `yoriwake { }`
 * extension.
 */
internal object ProjectSettings {

    /** What a reader reads from: [validate] false reads without failing the build or warning. */
    class Source(val project: Project, val extension: YoriwakeExtension?, val settings: Settings, val validate: Boolean)

    /**
     * [project]'s settings, each read on first ask. Validated as the wiring validates them, with
     * the same messages, unless [validate] is false.
     */
    fun of(project: Project, extension: YoriwakeExtension?, settings: Settings, validate: Boolean = true): SettingValues {
        val source = Source(project, extension, settings, validate)
        return ReadOnFirstAsk(READERS.mapValues { (_, read) -> { read(source) } })
    }

    /** Every entry the wiring reads, which a task's snapshot holds. */
    val ENTRIES: List<SettingsCatalog.Entry<*>> get() = SettingsCatalog.ENTRIES.filter { it in READERS }

    /** The tests a run always runs: the build's list, then the `-P` one, unchecked. */
    fun alwaysRun(values: SettingValues, settings: Settings): List<String> =
        (values[SettingsCatalog.alwaysRun] + settings.alwaysRun).map(String::trim).filter(String::isNotEmpty)

    private fun <T> Source.extension(read: (YoriwakeExtension) -> T?): T? = extension?.let(read)

    internal val READERS: Map<SettingsCatalog.Entry<*>, (Source) -> Any?> = mapOf(
        SettingsCatalog.fullRun to { s: Source -> s.settings.fullRun },
        SettingsCatalog.base to { s: Source -> s.settings.base },
        SettingsCatalog.mode to { s: Source -> s.settings.mode.token() },
        // Off when either the flag or the extension turns it off.
        SettingsCatalog.enabled to { s: Source -> !s.settings.disabled && s.extension { it.enabled.getOrElse(true) } != false },
        SettingsCatalog.trial to { s: Source -> s.settings.trial },
        // The extension's list: the -P list is joined to it, and checked, with the task's path.
        SettingsCatalog.alwaysRun to { s: Source -> s.extension { it.alwaysRun.getOrElse(emptyList()) }.orEmpty() },
        SettingsCatalog.trustedMaps to { s: Source -> s.settings.trustedMaps },
        SettingsCatalog.isolatedCapture to { s: Source -> s.settings.isolatedCapture },
        SettingsCatalog.isolatedCaptureBudget to { s: Source -> s.settings.isolatedCaptureBudget?.let { "${it}x" } },
        SettingsCatalog.recordSequentially to { s: Source ->
            s.settings.recordSequentially ?: s.extension { it.recordSequentially.getOrElse(false) } ?: false
        },
        SettingsCatalog.narrowPlainRunners to { s: Source ->
            s.settings.narrowPlainRunners ?: s.extension { it.narrowPlainRunners.getOrElse(false) } ?: false
        },
        SettingsCatalog.narrowDependencies to { s: Source ->
            s.settings.narrowDependencies ?: s.extension { it.narrowDependencies.getOrElse(false) } ?: false
        },
        SettingsCatalog.narrowLineOnlyChanges to { s: Source ->
            s.settings.narrowLineOnlyChanges ?: s.extension { it.narrowLineOnlyChanges.getOrElse(false) } ?: false
        },
        SettingsCatalog.testWrittenPathsUnread to { s: Source ->
            s.settings.testWrittenPathsUnread ?: s.extension { it.testWrittenPathsUnread.getOrElse(false) } ?: false
        },
        SettingsCatalog.looseSourcesUnread to { s: Source ->
            s.settings.looseSourcesUnread ?: s.extension { it.looseSourcesUnread.getOrElse(false) } ?: false
        },
        // The build's own `false` holds against the flag: it keeps a suite that depends on its order.
        SettingsCatalog.failFastOrder to { s: Source ->
            val build = s.extension { it.failFastOrder.orNull }
            if (build == false) false else s.settings.failFastOrder ?: build ?: false
        },
        SettingsCatalog.namedTestsHint to { s: Source ->
            s.settings.namedTestsHint ?: s.extension { it.namedTestsHint.getOrElse(true) } ?: true
        },
        SettingsCatalog.maxUncoveredChangedLines to { s: Source ->
            val build = s.extension { it.maxUncoveredChangedLines.orNull }
            if (s.validate && build != null && build < 0) {
                throw InvalidUserDataException("[yoriwake] ${s.project.path}: maxUncoveredChangedLines is $build; it counts lines, so it must be 0 or more.")
            }
            s.settings.maxUncoveredChangedLines ?: build
        },
        SettingsCatalog.carryCoverage to { s: Source ->
            s.settings.carryCoverage ?: s.extension { it.carryCoverage.getOrElse(false) } ?: false
        },
        SettingsCatalog.reportDeselected to { s: Source ->
            s.settings.reportDeselected ?: s.extension { it.reportDeselected.getOrElse(false) } ?: false
        },
        SettingsCatalog.measureToll to { s: Source -> s.settings.measureToll },
        SettingsCatalog.instrumentedSeconds to { s: Source -> s.settings.instrumentedSeconds },
        SettingsCatalog.uninstrumentedSeconds to { s: Source -> s.settings.uninstrumentedSeconds },
        SettingsCatalog.fullRunBranches to { s: Source ->
            val declared = s.extension { it.fullRunBranches.getOrElse(emptyList()) }.orEmpty()
            if (s.validate) fullRunBranches(declared, s.project.path) else declared
        },
        SettingsCatalog.fullRunEveryBuilds to { s: Source ->
            s.extension { it.fullRunEveryBuilds.orNull }.let { if (s.validate) atLeastOne(it, "fullRunEveryBuilds", s.project.path) else it }
        },
        SettingsCatalog.fullRunEveryDays to { s: Source ->
            s.extension { it.fullRunEveryDays.orNull }.let { if (s.validate) atLeastOne(it, "fullRunEveryDays", s.project.path) else it }
        },
        SettingsCatalog.largeChangeThreshold to { s: Source ->
            (s.extension { it.largeChangeThreshold.getOrElse(SettingsCatalog.largeChangeThreshold.default) }
                ?: SettingsCatalog.largeChangeThreshold.default).also {
                if (s.validate && it < 1) {
                    throw InvalidUserDataException(
                        "[yoriwake] ${s.project.path}: largeChangeThreshold is $it; it counts changed paths, so it must " +
                            "be 1 or more. Set it above the repository's file count to never skip the analysis."
                    )
                }
            }
        },
        SettingsCatalog.pathIgnore to { s: Source ->
            val entries = s.extension { it.pathIgnore.getOrElse(emptyList()) }.orEmpty()
            if (s.validate) PathIgnore.validated(entries, s.project.path) else entries
        },
        SettingsCatalog.pathIgnoreDefaults to { s: Source -> s.extension { it.pathIgnoreDefaults.getOrElse(true) } ?: true },
        SettingsCatalog.pathIgnoreNodeStrict to { s: Source -> pathIgnoreNodeStrict(s.project) },
        SettingsCatalog.stampedFiles to { s: Source ->
            val entries = s.extension { it.stampedFiles.getOrElse(emptyList()) }.orEmpty()
            if (s.validate) PathIgnore.validated(entries, s.project.path, "stampedFiles") else entries
        },
        SettingsCatalog.stampedConstants to { s: Source -> s.extension { it.stampedConstants.getOrElse(emptyList()) }.orEmpty() },
        SettingsCatalog.notReadByTests to { s: Source ->
            // Still honoured while deprecated; the warning below is the user's.
            @Suppress("DEPRECATION")
            val notReadByTests = s.extension { it.notReadByTests.getOrElse(emptyList()) }.orEmpty()
            if (s.validate && notReadByTests.isNotEmpty()) {
                s.project.logger.warn(
                    "[yoriwake] ${s.project.path}: notReadByTests is deprecated and will be removed in a later release. " +
                        "Use pathIgnore, whose globs are Ant-style (`docs/**` for everything under docs) and which keeps " +
                        "a path forcing when it is a build file, a source, named in compiled classes or read by a test."
                )
            }
            notReadByTests
        },
        // As written: the wiring parses it against the project's test task names.
        SettingsCatalog.dependsOn to { s: Source -> s.extension { it.dependsOn.getOrElse(emptyList()) }.orEmpty() },
        SettingsCatalog.environmentInclude to { s: Source ->
            val names = s.extension { it.environmentInclude.getOrElse(emptyList()) }.orEmpty()
            if (s.validate) validNames(names, "environmentInclude", s.project.path) else names
        },
        SettingsCatalog.systemPropertyIgnore to { s: Source ->
            val names = s.extension { it.systemPropertyIgnore.getOrElse(emptyList()) }.orEmpty()
            if (s.validate) validNames(names, "systemPropertyIgnore", s.project.path) else names
        },
        SettingsCatalog.secretNames to { s: Source ->
            val names = s.extension { it.secretNames.getOrElse(emptyList()) }.orEmpty()
            if (s.validate) validNames(names, "secretNames", s.project.path) else names
        },
        SettingsCatalog.loadedClassesStrict to { s: Source ->
            s.settings.loadedClassesStrict ?: s.extension { it.loadedClassesStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.normalizationStrict to { s: Source ->
            s.settings.normalizationStrict ?: s.extension { it.normalizationStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.nativeReviewedStrict to { s: Source ->
            s.settings.nativeReviewedStrict ?: s.extension { it.nativeReviewedStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.editedTestClassStrict to { s: Source ->
            s.settings.editedTestClassStrict ?: s.extension { it.editedTestClassStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.otherModulesStrict to { s: Source ->
            s.settings.otherModulesStrict ?: s.extension { it.otherModulesStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.secondEditStrict to { s: Source ->
            s.settings.secondEditStrict ?: s.extension { it.secondEditStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.ideStateStrict to { s: Source ->
            s.settings.ideStateStrict ?: s.extension { it.ideStateStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.lineEndingsStrict to { s: Source ->
            s.settings.lineEndingsStrict ?: s.extension { it.lineEndingsStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.javaAgentStrict to { s: Source ->
            s.settings.javaAgentStrict ?: s.extension { it.javaAgentStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.nestedLauncherStrict to { s: Source ->
            s.settings.nestedLauncherStrict ?: s.extension { it.nestedLauncherStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.wrappedActionsStrict to { s: Source ->
            s.settings.wrappedActionsStrict ?: s.extension { it.wrappedActionsStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.buildOutputStrict to { s: Source ->
            s.settings.buildOutputStrict ?: s.extension { it.buildOutputStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.aliasReadsStrict to { s: Source ->
            s.settings.aliasReadsStrict ?: s.extension { it.aliasReadsStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.jvmArgumentsStrict to { s: Source ->
            s.settings.jvmArgumentsStrict ?: s.extension { it.jvmArgumentsStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.zoneAndLocaleStrict to { s: Source ->
            s.settings.zoneAndLocaleStrict ?: s.extension { it.zoneAndLocaleStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.environmentReadsStrict to { s: Source ->
            s.settings.environmentReadsStrict ?: s.extension { it.environmentReadsStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.doFirstEnvironmentStrict to { s: Source ->
            s.settings.doFirstEnvironmentStrict ?: s.extension { it.doFirstEnvironmentStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.complementStampStrict to { s: Source ->
            s.settings.complementStampStrict ?: s.extension { it.complementStampStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.attributeReadsStrict to { s: Source ->
            s.settings.attributeReadsStrict ?: s.extension { it.attributeReadsStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.jdkInternalsStrict to { s: Source ->
            s.settings.jdkInternalsStrict ?: s.extension { it.jdkInternalsStrict.getOrElse(false) } ?: false
        },
        SettingsCatalog.strict to { s: Source -> s.settings.strict ?: s.extension { it.strict.getOrElse(false) } ?: false },
    )

    private const val RUN_PLAN = "read only by the run plan, which decides from it and the other run flags together what a run is"

    /** The entries with a Gradle form that have no reader here, each with where it is read instead. */
    internal val NOT_READ: Map<SettingsCatalog.Entry<*>, String> = mapOf(
        SettingsCatalog.select to RUN_PLAN,
        SettingsCatalog.observe to RUN_PLAN,
        SettingsCatalog.complement to RUN_PLAN,
        SettingsCatalog.isolatedCaptureForks to "parsed by Settings into a count, and passed on raw to the replay and the isolated companion",
        SettingsCatalog.replay to "read raw by the doctor's build service only when the doctor runs, so no other build keys on it",
    )
}
