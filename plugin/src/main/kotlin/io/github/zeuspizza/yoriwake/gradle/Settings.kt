package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.Strictness
import io.github.zeuspizza.yoriwake.gradle.capture.IsolatedPick
import org.gradle.api.InvalidUserDataException
import org.gradle.api.Project

/** Gradle's own property for `--configure-on-demand`. */
internal const val ON_DEMAND_PROPERTY = "org.gradle.configureondemand"

/**
 * The plugin's `-P` flags, and the only place they are read.
 *
 * A boolean flag that is absent takes its default; empty (a bare `-Pflag`) or `true` turns it on,
 * `false` turns it off, and anything else fails the build naming the flag -- a mistyped value that
 * read as either answer would change what runs without saying so.
 *
 * `yoriwake.internal.*` flags drive diagnostics and experiments and are unsupported.
 *
 * @param lookup a Gradle property's raw value, or null when it is not set.
 * @param commandLine a `-P` property's raw value as this invocation's command line passed it, or
 *   null; a flag only the command line may set is refused from anywhere else.
 */
internal class Settings(lookup: (String) -> String?, commandLine: (String) -> String?) {

    /** Every flag as [lookup] answers it, the command line included. */
    constructor(lookup: (String) -> String?) : this(lookup, lookup)

    val select: Boolean = parseFlag(SELECT, lookup(SELECT))
    /** Runs every test and records what a selecting run would have left out. */
    val observe: Boolean = parseFlag(OBSERVE, lookup(OBSERVE))
    /**
     * Runs every test but those a selecting run's record lists as ran: null when off, empty for the
     * record in this build's own map directories, else a directory holding a saved copy of a build's
     * `.gradle/yoriwake`. Bare or `true` is the build's own, `false` is off.
     */
    val complement: String? = lookup(COMPLEMENT)?.let {
        when {
            it.isEmpty() || it.equals("true", ignoreCase = true) -> ""
            it.equals("false", ignoreCase = true) -> null
            else -> it
        }
    }
    /** Asks a selecting run to run every test instead, as a recording run. */
    val fullRun: Boolean = parseFlag(FULL_RUN, lookup(FULL_RUN))
    val base: String? = lookup(BASE)
    private val modeValue: String? = lookup(MODE)
    private val modePassed: String? = commandLine(MODE)

    /**
     * `safe` (the default) or `optimistic`, which drops the shared-JVM windows the change opens. Read
     * only from the command line: set in a file a release gate also reads, it would loosen that run.
     * Parsed when asked, so a disabled build never fails over it.
     */
    val mode: Strictness get() = parseMode(modeValue, modePassed)
    val disabled: Boolean = parseFlag(DISABLED, lookup(DISABLED))
    val trial: Boolean = parseFlag(TRIAL, lookup(TRIAL))
    val isolatedCapture: Boolean = parseFlag(ISOLATED_CAPTURE, lookup(ISOLATED_CAPTURE))
    /** Null when not passed, so the build's own `maxParallelForks` stands. */
    val isolatedCaptureForks: IsolatedCaptureForks? = lookup(ISOLATED_CAPTURE_FORKS)?.let {
        IsolatedCaptureForks.parse(it) ?: throw InvalidUserDataException(IsolatedCaptureForks.malformed("-P", it))
    }
    /** Null when not passed or `1x`: a recording run records every test class in shared JVMs. */
    val isolatedCaptureBudget: Double? = lookup(ISOLATED_CAPTURE_BUDGET)?.let {
        IsolatedPick.parseBudget(it) ?: throw InvalidUserDataException(IsolatedPick.malformed("-P", it))
    }?.takeIf { it > 1.0 }
    /** The budget a recording run picks under; null when off, or when `isolatedCapture` isolates every class. */
    val isolatedWithinBudget: Double? get() = isolatedCaptureBudget.takeUnless { isolatedCapture }
    /** Null when not passed, so the build's `recordSequentially` answers. */
    val recordSequentially: Boolean? = lookup(RECORD_SEQUENTIALLY)?.let { parseFlag(RECORD_SEQUENTIALLY, it) }
    /** A file of trusted map digests; while set, a map narrows only when it names the map's. */
    val trustedMaps: String? = lookup(TRUSTED_MAPS)
    val alwaysRun: List<String> =
        lookup(ALWAYS_RUN)?.split(",")?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
    val measureToll: Boolean = parseFlag(MEASURE_TOLL, lookup(MEASURE_TOLL))
    val instrumentedSeconds: String? = lookup(INSTRUMENTED_SECONDS)
    val uninstrumentedSeconds: String? = lookup(UNINSTRUMENTED_SECONDS)

    /** On unless `=false`: a whole recording capture lists the classes its test JVMs loaded. */
    val loaded: Boolean = lookup(LOADED)?.let { parseFlag(LOADED, it) } ?: true
    /** A JaCoCo version that stands in for Gradle's default, for tests on the JDKs at hand. */
    val jacocoDefault: String? = lookup(JACOCO_DEFAULT)
    val classGranularity: Boolean = parseFlag(CLASS_GRANULARITY, lookup(CLASS_GRANULARITY))
    /** Null when not passed, so the build's `narrowPlainRunners` answers. */
    val narrowPlainRunners: Boolean? = lookup(NARROW_PLAIN_RUNNERS)?.let { parseFlag(NARROW_PLAIN_RUNNERS, it) }
    /** Null when not passed, so the build's `narrowDependencies` answers. */
    val narrowDependencies: Boolean? = lookup(NARROW_DEPENDENCIES)?.let { parseFlag(NARROW_DEPENDENCIES, it) }
    /** Null when not passed, so the build's `narrowLineOnlyChanges` answers. */
    val narrowLineOnlyChanges: Boolean? =
        lookup(NARROW_LINE_ONLY_CHANGES)?.let { parseFlag(NARROW_LINE_ONLY_CHANGES, it) }
    /** Null when not passed, so the build's `looseSourcesUnread` answers. */
    val looseSourcesUnread: Boolean? =
        lookup(LOOSE_SOURCES_UNREAD)?.let { parseFlag(LOOSE_SOURCES_UNREAD, it) }
    /** Null when not passed, so the build's `failFastOrder` answers; it answers too where it is `false`. */
    val failFastOrder: Boolean? = lookup(FAIL_FAST_ORDER)?.let { parseFlag(FAIL_FAST_ORDER, it) }
    /** Null when not passed, so the build's `maxUncoveredChangedLines` answers. */
    val maxUncoveredChangedLines: Int? = lookup(MAX_UNCOVERED_CHANGED_LINES)?.let { given ->
        given.trim().toIntOrNull()?.takeIf { it >= 0 }
            ?: throw InvalidUserDataException("[yoriwake] -P$MAX_UNCOVERED_CHANGED_LINES is '$given'; it counts lines, so it must be a whole number, 0 or more.")
    }
    /** Null when not passed, so the build's `carryCoverage` answers. */
    val carryCoverage: Boolean? = lookup(CARRY_COVERAGE)?.let { parseFlag(CARRY_COVERAGE, it) }
    /** Null when not passed, so the build's `reportDeselected` answers. */
    val reportDeselected: Boolean? = lookup(REPORT_DESELECTED)?.let { parseFlag(REPORT_DESELECTED, it) }
    /** Null when not passed, so the build's `namedTestsHint` answers. */
    val namedTestsHint: Boolean? = lookup(NAMED_TESTS_HINT)?.let { parseFlag(NAMED_TESTS_HINT, it) }

    /** Null when not passed, so the build's `testWrittenPathsUnread` answers. */
    val testWrittenPathsUnread: Boolean? =
        lookup(TEST_WRITTEN_PATHS_UNREAD)?.let { parseFlag(TEST_WRITTEN_PATHS_UNREAD, it) }
    /** Null when not passed, so the build's `loadedClassesStrict` answers. */
    val loadedClassesStrict: Boolean? = lookup(LOADED_CLASSES_STRICT)?.let { parseFlag(LOADED_CLASSES_STRICT, it) }
    /** Null when not passed, so the build's `normalizationStrict` answers. */
    val normalizationStrict: Boolean? = lookup(NORMALIZATION_STRICT)?.let { parseFlag(NORMALIZATION_STRICT, it) }
    /** Null when not passed, so the build's `nativeReviewedStrict` answers. */
    val nativeReviewedStrict: Boolean? = lookup(NATIVE_REVIEWED_STRICT)?.let { parseFlag(NATIVE_REVIEWED_STRICT, it) }
    /** Null when not passed, so the build's `editedTestClassStrict` answers. */
    val editedTestClassStrict: Boolean? = lookup(EDITED_TEST_CLASS_STRICT)?.let { parseFlag(EDITED_TEST_CLASS_STRICT, it) }
    /** Null when not passed, so the build's `otherModulesStrict` answers. */
    val otherModulesStrict: Boolean? = lookup(OTHER_MODULES_STRICT)?.let { parseFlag(OTHER_MODULES_STRICT, it) }
    /** Null when not passed, so the build's `secondEditStrict` answers. */
    val secondEditStrict: Boolean? = lookup(SECOND_EDIT_STRICT)?.let { parseFlag(SECOND_EDIT_STRICT, it) }
    /** Null when not passed, so the build's `ideStateStrict` answers. */
    val ideStateStrict: Boolean? = lookup(IDE_STATE_STRICT)?.let { parseFlag(IDE_STATE_STRICT, it) }
    /** Null when not passed, so the build's `lineEndingsStrict` answers. */
    val lineEndingsStrict: Boolean? = lookup(LINE_ENDINGS_STRICT)?.let { parseFlag(LINE_ENDINGS_STRICT, it) }
    /** Null when not passed, so the build's `javaAgentStrict` answers. */
    val javaAgentStrict: Boolean? = lookup(JAVA_AGENT_STRICT)?.let { parseFlag(JAVA_AGENT_STRICT, it) }
    /** Null when not passed, so the build's `nestedLauncherStrict` answers. */
    val nestedLauncherStrict: Boolean? = lookup(NESTED_LAUNCHER_STRICT)?.let { parseFlag(NESTED_LAUNCHER_STRICT, it) }
    /** Null when not passed, so the build's `wrappedActionsStrict` answers. */
    val wrappedActionsStrict: Boolean? = lookup(WRAPPED_ACTIONS_STRICT)?.let { parseFlag(WRAPPED_ACTIONS_STRICT, it) }
    /** Null when not passed, so the build's `buildOutputStrict` answers. */
    val buildOutputStrict: Boolean? = lookup(BUILD_OUTPUT_STRICT)?.let { parseFlag(BUILD_OUTPUT_STRICT, it) }
    /** Null when not passed, so the build's `aliasReadsStrict` answers. */
    val aliasReadsStrict: Boolean? = lookup(ALIAS_READS_STRICT)?.let { parseFlag(ALIAS_READS_STRICT, it) }

    /** Null when not passed, so the build's `jvmArgumentsStrict` answers. */
    val jvmArgumentsStrict: Boolean? = lookup(JVM_ARGUMENTS_STRICT)?.let { parseFlag(JVM_ARGUMENTS_STRICT, it) }
    /** Null when not passed, so the build's `zoneAndLocaleStrict` answers. */
    val zoneAndLocaleStrict: Boolean? = lookup(ZONE_AND_LOCALE_STRICT)?.let { parseFlag(ZONE_AND_LOCALE_STRICT, it) }
    /** Null when not passed, so the build's `environmentReadsStrict` answers. */
    val environmentReadsStrict: Boolean? = lookup(ENVIRONMENT_READS_STRICT)?.let { parseFlag(ENVIRONMENT_READS_STRICT, it) }
    /** Null when not passed, so the build's `doFirstEnvironmentStrict` answers. */
    val doFirstEnvironmentStrict: Boolean? = lookup(DO_FIRST_ENVIRONMENT_STRICT)?.let { parseFlag(DO_FIRST_ENVIRONMENT_STRICT, it) }
    /** Null when not passed, so the build's `complementStampStrict` answers. */
    val complementStampStrict: Boolean? = lookup(COMPLEMENT_STAMP_STRICT)?.let { parseFlag(COMPLEMENT_STAMP_STRICT, it) }

    /** Null when not passed, so the build's `attributeReadsStrict` answers. */
    val attributeReadsStrict: Boolean? = lookup(ATTRIBUTE_READS_STRICT)?.let { parseFlag(ATTRIBUTE_READS_STRICT, it) }

    /** Null when not passed, so the build's `jdkInternalsStrict` answers. */
    val jdkInternalsStrict: Boolean? = lookup(JDK_INTERNALS_STRICT)?.let { parseFlag(JDK_INTERNALS_STRICT, it) }
    /** Null when not passed, so the build's `strict` answers. */
    val strict: Boolean? = lookup(STRICT)?.let { parseFlag(STRICT, it) }
    val counters: String? = lookup(COUNTERS)
    /** Raw, because "present but unparseable" and "never supplied" get different answers. */
    val forcedShare: String? = lookup(FORCED_SHARE)

    companion object {
        const val SELECT = SettingNames.SELECT
        const val OBSERVE = SettingNames.OBSERVE
        const val COMPLEMENT = SettingNames.COMPLEMENT
        const val FULL_RUN = SettingNames.FULL_RUN
        const val BASE = SettingNames.BASE
        const val MODE = SettingNames.MODE
        const val DISABLED = "yoriwake.disabled"
        const val TRIAL = "yoriwake.trial"
        const val ISOLATED_CAPTURE = SettingNames.ISOLATED_CAPTURE
        const val ISOLATED_CAPTURE_FORKS = SettingNames.ISOLATED_CAPTURE_FORKS
        const val ISOLATED_CAPTURE_BUDGET = SettingNames.ISOLATED_CAPTURE_BUDGET
        const val RECORD_SEQUENTIALLY = SettingNames.RECORD_SEQUENTIALLY
        const val ALWAYS_RUN = "yoriwake.alwaysRun"
        const val NARROW_PLAIN_RUNNERS = "yoriwake.narrowPlainRunners"
        const val NARROW_DEPENDENCIES = SettingNames.NARROW_DEPENDENCIES
        const val NARROW_LINE_ONLY_CHANGES = SettingNames.NARROW_LINE_ONLY_CHANGES
        const val TEST_WRITTEN_PATHS_UNREAD = SettingNames.TEST_WRITTEN_PATHS_UNREAD
        const val LOOSE_SOURCES_UNREAD = SettingNames.LOOSE_SOURCES_UNREAD
        const val FAIL_FAST_ORDER = SettingNames.FAIL_FAST_ORDER
        const val MAX_UNCOVERED_CHANGED_LINES = SettingNames.MAX_UNCOVERED_CHANGED_LINES
        const val CARRY_COVERAGE = SettingNames.CARRY_COVERAGE
        const val REPORT_DESELECTED = SettingNames.REPORT_DESELECTED
        const val NAMED_TESTS_HINT = SettingNames.NAMED_TESTS_HINT
        const val TRUSTED_MAPS = SettingNames.TRUSTED_MAPS
        const val MEASURE_TOLL = SettingNames.MEASURE_TOLL
        const val INSTRUMENTED_SECONDS = SettingNames.INSTRUMENTED_SECONDS
        const val UNINSTRUMENTED_SECONDS = SettingNames.UNINSTRUMENTED_SECONDS
        const val REPLAY = SettingNames.REPLAY
        const val LOADED_CLASSES_STRICT = SettingNames.LOADED_CLASSES_STRICT
        const val NORMALIZATION_STRICT = SettingNames.NORMALIZATION_STRICT
        const val NATIVE_REVIEWED_STRICT = SettingNames.NATIVE_REVIEWED_STRICT
        const val EDITED_TEST_CLASS_STRICT = SettingNames.EDITED_TEST_CLASS_STRICT
        const val OTHER_MODULES_STRICT = SettingNames.OTHER_MODULES_STRICT
        const val SECOND_EDIT_STRICT = SettingNames.SECOND_EDIT_STRICT
        const val IDE_STATE_STRICT = SettingNames.IDE_STATE_STRICT
        const val LINE_ENDINGS_STRICT = SettingNames.LINE_ENDINGS_STRICT
        const val JAVA_AGENT_STRICT = SettingNames.JAVA_AGENT_STRICT
        const val NESTED_LAUNCHER_STRICT = SettingNames.NESTED_LAUNCHER_STRICT
        const val WRAPPED_ACTIONS_STRICT = SettingNames.WRAPPED_ACTIONS_STRICT
        const val BUILD_OUTPUT_STRICT = SettingNames.BUILD_OUTPUT_STRICT
        const val ALIAS_READS_STRICT = SettingNames.ALIAS_READS_STRICT
        const val JVM_ARGUMENTS_STRICT = SettingNames.JVM_ARGUMENTS_STRICT
        const val ZONE_AND_LOCALE_STRICT = SettingNames.ZONE_AND_LOCALE_STRICT
        const val ENVIRONMENT_READS_STRICT = SettingNames.ENVIRONMENT_READS_STRICT
        const val COMPLEMENT_STAMP_STRICT = SettingNames.COMPLEMENT_STAMP_STRICT
        const val DO_FIRST_ENVIRONMENT_STRICT = SettingNames.DO_FIRST_ENVIRONMENT_STRICT
        const val ATTRIBUTE_READS_STRICT = SettingNames.ATTRIBUTE_READS_STRICT
        const val JDK_INTERNALS_STRICT = SettingNames.JDK_INTERNALS_STRICT
        const val STRICT = SettingNames.STRICT

        const val LOADED = "yoriwake.internal.loaded"
        const val JACOCO_DEFAULT = "yoriwake.internal.jacocoDefault"
        const val CLASS_GRANULARITY = "yoriwake.internal.select.classGranularity"
        const val COUNTERS = "yoriwake.internal.counters"
        const val FORCED_SHARE = "yoriwake.internal.payback.forcedShare"

        /**
         * The flags as the builds `yoriwakeReplay` runs see them, which never get the replay's own -P
         * flags: a flag passed there reads as its `gradle.properties` value, if any.
         */
        fun replayed(root: Project): Settings {
            val passed = root.gradle.startParameter.projectProperties
            val file = java.util.Properties().apply {
                root.file("gradle.properties").takeIf { it.isFile }?.reader()?.use { load(it) }
            }
            return Settings({ key -> if (key in passed) file.getProperty(key) else root.providers.gradleProperty(key).orNull }) { null }
        }

        /** [name]'s value as given, unparsed, for a task that passes it on. */
        fun raw(project: Project, name: String): org.gradle.api.provider.Provider<String> = project.providers.gradleProperty(name)

        /**
         * Via `providers.gradleProperty`, which is allowed under Isolated Projects and keys the
         * configuration cache; the root build's start parameter says only whether the command line
         * passed it.
         */
        /**
         * Makes [ON_DEMAND_PROPERTY] an input of the configuration cache's entry, by reading it for nothing else: Gradle does
         * not tell the two kinds of build apart there, and a run that turns it off would reuse what was declined.
         */
        fun keyOnDemand(project: Project) {
            project.providers.systemProperty(ON_DEMAND_PROPERTY).orNull
            project.providers.gradleProperty(ON_DEMAND_PROPERTY).orNull
        }

        fun of(project: Project): Settings {
            // The root build's, also in buildSrc or an included build: a nested build's own start
            // parameter lacks the -P properties the user typed, while its Gradle properties hold them.
            var root = project.gradle
            while (root.parent != null) root = root.parent!!
            val passed = root.startParameter.projectProperties
            // Read through providers too, so the configuration cache keys on them: an entry made with the
            // flag on the command line must not serve a run that sets the same value only in the
            // environment or a daemon property. Gradle drops it as well, once the start parameter's
            // properties were read, as they are above.
            // Only with a mode set and in use: Gradle writes its configuration cache report as soon as
            // one is read, and an entry made without a mode goes when the property gets a value.
            val given = { name: String -> project.providers.gradleProperty(name).orNull }
            if (given(MODE) != null && !parseFlag(DISABLED, given(DISABLED))) {
                project.providers.environmentVariable("ORG_GRADLE_PROJECT_$MODE").orNull
                project.providers.systemProperty("org.gradle.project.$MODE").orNull
            }
            return Settings({ project.providers.gradleProperty(it).orNull }) { passed[it] }
        }

        /**
         * [value] as `-P$MODE` asks: absent is safe; `safe` or `optimistic` in any letter case.
         * Anything else, or a value [passed] does not hold because a file or the environment set it,
         * fails the build naming the flag.
         */
        fun parseMode(value: String?, passed: String?): Strictness {
            if (value == null) return Strictness.SAFE
            if (passed != value) {
                throw InvalidUserDataException(
                    "[yoriwake] $MODE=$value is set outside the command line (a gradle.properties file, " +
                        "ORG_GRADLE_PROJECT_$MODE or -Dorg.gradle.project.$MODE). Optimistic mode runs fewer tests than " +
                        "the safe rule, so only the invocation that accepts that may ask for it: pass " +
                        "-P$MODE=optimistic on the command line, and remove it from there."
                )
            }
            return when {
                value.equals(Strictness.SAFE.token(), ignoreCase = true) -> Strictness.SAFE
                value.equals(Strictness.OPTIMISTIC.token(), ignoreCase = true) -> Strictness.OPTIMISTIC
                else -> throw InvalidUserDataException(
                    "[yoriwake] -P$MODE=$value is not a mode. Pass -P$MODE=safe or -P$MODE=optimistic."
                )
            }
        }

        fun parseFlag(name: String, value: String?): Boolean = when {
            value == null -> false
            value.isEmpty() || value.equals("true", ignoreCase = true) -> true
            value.equals("false", ignoreCase = true) -> false
            else -> throw InvalidUserDataException(
                "[yoriwake] -P$name=$value is not a boolean. Pass -P$name, -P$name=true or " +
                    "-P$name=false."
            )
        }
    }
}
