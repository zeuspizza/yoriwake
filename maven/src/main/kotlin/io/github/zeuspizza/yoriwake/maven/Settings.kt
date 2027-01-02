package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun
import io.github.zeuspizza.yoriwake.agent.select.PathGlob
import io.github.zeuspizza.yoriwake.agent.select.Strictness
import io.github.zeuspizza.yoriwake.gradle.IsolatedCaptureForks
import io.github.zeuspizza.yoriwake.gradle.capture.IsolatedPick
import io.github.zeuspizza.yoriwake.gradle.RunPlan
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.Schedule
import io.github.zeuspizza.yoriwake.gradle.change.LargeChange
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.ScopedEntry
import org.apache.maven.MavenExecutionException
import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import java.io.File

/**
 * What the build asks of yoriwake: the plugin's `<configuration>` in the POM, overridden by a user
 * property (`-Dyoriwake.enabled=false`). The configuration names and the strict boolean parsing
 * are the Gradle plugin's, so one spelling works on both; `yoriwake.enabled` has no Gradle
 * counterpart, which switches off with `-Pyoriwake.disabled`.
 */
internal class Settings(
    val enabled: Boolean,
    /** Branches on which a selecting run runs everything, from `<fullRunBranches>`; no `-D` form, as on Gradle. */
    val fullRunBranches: List<String> = emptyList(),
    /** Above this many changed paths, a selecting run runs everything without analysing them. */
    val largeChangeThreshold: Int = LargeChange.DEFAULT_THRESHOLD,
    /** A selecting run runs everything once this many builds or days passed since the last full run. */
    val schedule: Schedule.Limits = Schedule.Limits(null, null),
) {

    /** What a module's environment fingerprint compares beyond the fixed variables, what it leaves out, and what is secret. */
    data class Environment(
        val systemPropertyIgnore: List<String>, val environmentInclude: List<String>, val secretNames: List<String> = emptyList(),
        val jvmArguments: Boolean = false,
        val zoneAndLocale: Boolean = false,
        val environmentReads: Boolean = false,
        /** The secret names of every module, for files: each map holds what the whole build reads of them. */
        val secretFiles: List<String> = secretNames,
    ) {
        /** This one, leaving the system properties [names] out as well. */
        fun ignoring(names: Collection<String>) = copy(systemPropertyIgnore = systemPropertyIgnore + names)

        companion object {
            /** What a module's [settings] say of the comparison, and what any module of [session] says of files. */
            fun of(settings: SettingValues, session: MavenSession) = Environment(
                settings[SettingsCatalog.systemPropertyIgnore], settings[SettingsCatalog.environmentInclude], settings[SettingsCatalog.secretNames],
                jvmArguments = settings[SettingsCatalog.jvmArgumentsStrict],
                zoneAndLocale = settings[SettingsCatalog.zoneAndLocaleStrict],
                environmentReads = settings[SettingsCatalog.environmentReadsStrict],
                secretFiles = secretFilesOf(session),
            )

            /** What any module lists as secret, `-pl` leaving it out or not. */
            fun secretFilesOf(session: MavenSession): List<String> =
                session.allProjects.flatMap { ModuleSettings.of(it, session)[SettingsCatalog.secretNames] }.distinct().sorted()
        }
    }

    /**
     * A module's `<pathIgnore>` entries, whether [PathIgnore.DEFAULTS] are matched after them, its
     * `<stampedFiles>`: build output whose change alone is no move, and its deprecated
     * `<notReadByTests>`, whose `*` crosses directories and which nothing protects.
     */
    class Ignore(
        val entries: List<String>,
        val defaults: Boolean,
        val stampedFiles: List<String> = emptyList(),
        val notReadByTests: List<String> = emptyList(),
        /** `<pathIgnoreNodeStrict>`: a compiled class naming `node` keeps a Node project's files. */
        val nodeStrict: Boolean = false,
        /** `testWrittenPathsUnread`: untracked files the recording saw and no test read are left out. */
        val untrackedUnread: Boolean = false,
        /** `looseSourcesUnread`: tracked source files in no source root that nothing names or reads are left out. */
        val looseSourcesUnread: Boolean = false,
    ) {
        /** The default entries this module matches, none when `<pathIgnoreDefaults>` is false. */
        val defaultEntries: List<String> get() = if (defaults) PathIgnore.DEFAULTS else emptyList()
    }

    /**
     * One `<dependsOn>` entry: the execution id it names, its glob as written, the glob over
     * root-relative paths, and the test patterns it is scoped to, null for one that runs the
     * execution in full.
     */
    class DependsOn(val execution: String, val glob: String, val resolved: String, val tests: List<String>? = null)

    companion object {
        const val PLUGIN_KEY = "io.github.zeuspizza:yoriwake-maven-plugin"
        const val ENABLED = "yoriwake.enabled"
        const val ALWAYS_RUN = "yoriwake.alwaysRun"

        fun of(session: MavenSession): Settings {
            val configuration = session.projects.firstNotNullOfOrNull { entry(it, session) }
            // A replayed build passes yoriwake.enabled=false for the commit's own copy of the plugin, never for the replay's.
            val enabled = ReplayWiring.active(session) ||
                (session.userProperties.getProperty(ENABLED)?.let { parseFlag(ENABLED, it) }
                    ?: configuration?.getChild("enabled")?.value?.let { parseFlag("<enabled>", it.trim()) }
                    ?: true)
            val owner = "the yoriwake plugin's <configuration>"
            val fullRunBranches = try {
                RunPlan.fullRunBranches(
                    configuration?.getChild("fullRunBranches")?.children?.map { it.value.orEmpty() }.orEmpty(),
                    owner, "<fullRunBranches><branch>main</branch></fullRunBranches>",
                )
            } catch (rejected: RunPlan.Rejected) {
                throw MavenExecutionException(rejected.message, null as Throwable?)
            }
            val largeChange = configuration?.getChild("largeChangeThreshold")?.value?.trim()?.let { text ->
                text.toIntOrNull()?.takeIf { it >= 1 } ?: throw MavenExecutionException(
                    "[yoriwake] $owner: largeChangeThreshold is $text; it counts changed paths, so it must be 1 or " +
                        "more. Set it above the repository's file count to never skip the analysis.",
                    null as Throwable?,
                )
            } ?: LargeChange.DEFAULT_THRESHOLD
            fun atLeastOne(name: String): Int? = configuration?.getChild(name)?.value?.trim()?.let { text ->
                text.toIntOrNull()?.takeIf { it >= 1 } ?: throw MavenExecutionException(
                    "[yoriwake] $owner: $name is $text; it counts builds or days between full runs, so it must be " +
                        "1 or more. Leave it unset to never schedule a full run.",
                    null as Throwable?,
                )
            }
            val schedule = Schedule.Limits(atLeastOne("fullRunEveryBuilds"), atLeastOne("fullRunEveryDays"))
            return Settings(enabled, fullRunBranches, largeChange, schedule)
        }

        /**
         * The tests [project]'s executions always run: `-Dyoriwake.alwaysRun` and the module's own
         * `<alwaysRun>`, read per module since the reactor-wide settings come from its first module. A
         * pattern that would pin every test, or an `@` entry naming no single annotation, fails the
         * build, as on Gradle.
         */
        fun alwaysRunOf(project: MavenProject, session: MavenSession): List<String> {
            val configuration = entry(project, session)
            return checked(session.userProperties.getProperty(ALWAYS_RUN)?.split(',').orEmpty(), "-D$ALWAYS_RUN") +
                checked(
                    configuration?.getChild("alwaysRun")?.children?.map { it.value.orEmpty() }.orEmpty(),
                    "${project.artifactId}'s <alwaysRun>",
                )
        }

        /**
         * [project]'s `<systemPropertyIgnore>`, `<environmentInclude>` and `<secretNames>`, one name per child element,
         * read where `<alwaysRun>` is. A module with no plugin entry of its own (its parent is not the
         * reactor's root) takes the root's, so a variable the root lists is still compared there.
         * An entry that names nothing or everything fails the build.
         */
        fun environmentOf(project: MavenProject, session: MavenSession): Environment {
            val configuration = moduleConfiguration(project, session)
            fun names(list: String): List<String> {
                val element = configuration?.getChild(list) ?: return emptyList()
                if (element.childCount == 0 && !element.value.isNullOrBlank()) {
                    throw MavenExecutionException(
                        "[yoriwake] ${project.artifactId}: $list holds text, not names; list one name per child element, " +
                            "as <$list><name>${element.value.trim()}</name></$list>.",
                        null as Throwable?,
                    )
                }
                val names = element.children.map { it.value.orEmpty() }
                EnvironmentFingerprint.invalidNames(names, list, project.artifactId)?.let {
                    throw MavenExecutionException(it, null as Throwable?)
                }
                return names.map(String::trim)
            }
            return Environment(names("systemPropertyIgnore"), names("environmentInclude"), names("secretNames"))
        }

        /**
         * Whether [project]'s recording runs turn in-JVM parallel execution off and record one test at
         * a time: `-Dyoriwake.recordSequentially` over the module's `<recordSequentially>`.
         */
        fun recordSequentiallyOf(project: MavenProject, session: MavenSession): Boolean =
            session.userProperties.getProperty(SettingNames.RECORD_SEQUENTIALLY)?.let { parseFlag("-D${SettingNames.RECORD_SEQUENTIALLY}", it) }
                ?: moduleConfiguration(project, session)?.getChild("recordSequentially")?.value
                    ?.let { parseFlag("${project.artifactId}'s <recordSequentially>", it.trim()) }
                ?: false

        /**
         * Whether [project]'s selecting runs leave out whole plain JUnit 4 classes on Surefire's JUnit
         * 4 provider: `-Dyoriwake.narrowPlainRunners` over the module's `<narrowPlainRunners>`.
         */
        fun narrowPlainRunnersOf(project: MavenProject, session: MavenSession): Boolean =
            session.userProperties.getProperty(SettingsCatalog.NARROW_PLAIN_RUNNERS)
                ?.let { parseFlag("-D${SettingsCatalog.NARROW_PLAIN_RUNNERS}", it) }
                ?: moduleConfiguration(project, session)?.getChild("narrowPlainRunners")?.value
                    ?.let { parseFlag("${project.artifactId}'s <narrowPlainRunners>", it.trim()) }
                ?: false

        /**
         * Whether [project]'s selecting runs narrow a POM change that only bumps dependency versions:
         * `-Dyoriwake.narrowDependencies` over the module's `<narrowDependencies>`.
         */
        fun narrowDependenciesOf(project: MavenProject, session: MavenSession): Boolean =
            session.userProperties.getProperty(SettingNames.NARROW_DEPENDENCIES)?.let { parseFlag("-D${SettingNames.NARROW_DEPENDENCIES}", it) }
                ?: moduleConfiguration(project, session)?.getChild("narrowDependencies")?.value
                    ?.let { parseFlag("${project.artifactId}'s <narrowDependencies>", it.trim()) }
                ?: false

        /**
         * Whether [project]'s selecting runs narrow an edit that changes only line information:
         * `-Dyoriwake.narrowLineOnlyChanges` over the module's `<narrowLineOnlyChanges>`.
         */
        fun narrowLineOnlyChangesOf(project: MavenProject, session: MavenSession): Boolean =
            session.userProperties.getProperty(SettingNames.NARROW_LINE_ONLY_CHANGES)
                ?.let { parseFlag("-D${SettingNames.NARROW_LINE_ONLY_CHANGES}", it) }
                ?: moduleConfiguration(project, session)?.getChild("narrowLineOnlyChanges")?.value
                    ?.let { parseFlag("${project.artifactId}'s <narrowLineOnlyChanges>", it.trim()) }
                ?: false

        /** `-Dyoriwake.testWrittenPathsUnread` over the module's `<testWrittenPathsUnread>`; off when neither is given. */
        fun testWrittenPathsUnreadOf(project: MavenProject, session: MavenSession): Boolean = switchOf(
            project, session, SettingNames.TEST_WRITTEN_PATHS_UNREAD, moduleConfiguration(project, session)?.getChild("testWrittenPathsUnread"),
        ) ?: false

        /**
         * `-Dyoriwake.failFastOrder` or the module's `<failFastOrder>`; off when neither is given. The
         * module's own `false` holds against the flag: it keeps a suite that depends on its order.
         */
        fun failFastOrderOf(project: MavenProject, session: MavenSession): Boolean {
            val element = moduleConfiguration(project, session)?.getChild("failFastOrder")
            // Both are read, so a wrong one fails the build whatever the other says.
            val module = element?.value?.let { parseFlag("${project.artifactId}'s <${element.name}>", it.trim()) }
            val asked = switchOf(project, session, SettingNames.FAIL_FAST_ORDER, element) ?: false
            return module != false && asked
        }

        /** `-Dyoriwake.namedTestsHint` over the module's `<namedTestsHint>`; on when neither is given. */
        fun namedTestsHintOf(project: MavenProject, session: MavenSession): Boolean = switchOf(
            project, session, SettingNames.NAMED_TESTS_HINT, moduleConfiguration(project, session)?.getChild("namedTestsHint"),
        ) ?: true

        /** `-Dyoriwake.carryCoverage` over the module's `<carryCoverage>`; off when neither is given. */
        fun carryCoverageOf(project: MavenProject, session: MavenSession): Boolean = switchOf(
            project, session, SettingNames.CARRY_COVERAGE, moduleConfiguration(project, session)?.getChild("carryCoverage"),
        ) ?: false

        /** `-Dyoriwake.reportDeselected` over the module's `<reportDeselected>`; off when neither is given. */
        fun reportDeselectedOf(project: MavenProject, session: MavenSession): Boolean = switchOf(
            project, session, SettingNames.REPORT_DESELECTED, moduleConfiguration(project, session)?.getChild("reportDeselected"),
        ) ?: false

        /** `-Dyoriwake.maxUncoveredChangedLines` over the module's `<maxUncoveredChangedLines>`; null when neither is given. */
        fun maxUncoveredChangedLinesOf(project: MavenProject, session: MavenSession): Int? {
            fun count(from: String, given: String) = given.trim().toIntOrNull()?.takeIf { it >= 0 }
                ?: throw MavenExecutionException("[yoriwake] $from is '$given'; it counts lines, so it must be a whole number, 0 or more.", project.file)
            return session.userProperties.getProperty(SettingNames.MAX_UNCOVERED_CHANGED_LINES)?.let { count("-D${SettingNames.MAX_UNCOVERED_CHANGED_LINES}", it) }
                ?: moduleConfiguration(project, session)?.getChild("maxUncoveredChangedLines")?.value?.let { count("${project.artifactId}'s <maxUncoveredChangedLines>", it) }
        }

        /** `-Dyoriwake.looseSourcesUnread` over the module's `<looseSourcesUnread>`; off when neither is given. */
        fun looseSourcesUnreadOf(project: MavenProject, session: MavenSession): Boolean = switchOf(
            project, session, SettingNames.LOOSE_SOURCES_UNREAD, moduleConfiguration(project, session)?.getChild("looseSourcesUnread"),
        ) ?: false

        /**
         * [project]'s value of a switch with both forms, `-D[property]` over [element], the module's
         * element of that name, or null when neither is given.
         */
        private fun switchOf(project: MavenProject, session: MavenSession, property: String, element: Xpp3Dom?): Boolean? =
            session.userProperties.getProperty(property)?.let { parseFlag("-D$property", it) }
                ?: element?.value?.let { parseFlag("${project.artifactId}'s <${element.name}>", it.trim()) }

        /** `-Dyoriwake.nativeReviewedStrict` over the module's `<nativeReviewedStrict>`; null when neither is given. */
        fun nativeReviewedStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.NATIVE_REVIEWED_STRICT, moduleConfiguration(project, session)?.getChild("nativeReviewedStrict"),
        )

        /** `-Dyoriwake.editedTestClassStrict` over the module's `<editedTestClassStrict>`; null when neither is given. */
        fun editedTestClassStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.EDITED_TEST_CLASS_STRICT, moduleConfiguration(project, session)?.getChild("editedTestClassStrict"),
        )

        /** `-Dyoriwake.strict` over the module's `<strict>`; null when neither is given. */
        fun strictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.STRICT, moduleConfiguration(project, session)?.getChild("strict"),
        )

        /** `-Dyoriwake.otherModulesStrict` over the module's `<otherModulesStrict>`; null when neither is given. */
        fun otherModulesStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.OTHER_MODULES_STRICT, moduleConfiguration(project, session)?.getChild("otherModulesStrict"),
        )

        /** `-Dyoriwake.ideStateStrict` over the module's `<ideStateStrict>`; null when neither is given. */
        fun ideStateStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.IDE_STATE_STRICT, moduleConfiguration(project, session)?.getChild("ideStateStrict"),
        )

        /** `-Dyoriwake.lineEndingsStrict` over the module's `<lineEndingsStrict>`; null when neither is given. */
        fun lineEndingsStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.LINE_ENDINGS_STRICT, moduleConfiguration(project, session)?.getChild("lineEndingsStrict"),
        )

        /** `-Dyoriwake.javaAgentStrict` over the module's `<javaAgentStrict>`; null when neither is given. */
        fun javaAgentStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.JAVA_AGENT_STRICT, moduleConfiguration(project, session)?.getChild("javaAgentStrict"),
        )

        /** `-Dyoriwake.nestedLauncherStrict` over the module's `<nestedLauncherStrict>`; null when neither is given. */
        fun nestedLauncherStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.NESTED_LAUNCHER_STRICT, moduleConfiguration(project, session)?.getChild("nestedLauncherStrict"),
        )

        /** `-Dyoriwake.buildOutputStrict` over the module's `<buildOutputStrict>`; null when neither is given. */
        fun buildOutputStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.BUILD_OUTPUT_STRICT, moduleConfiguration(project, session)?.getChild("buildOutputStrict"),
        )

        /** `-Dyoriwake.aliasReadsStrict` over the module's `<aliasReadsStrict>`; null when neither is given. */
        fun aliasReadsStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.ALIAS_READS_STRICT, moduleConfiguration(project, session)?.getChild("aliasReadsStrict"),
        )

        /** `-Dyoriwake.jvmArgumentsStrict` over the module's `<jvmArgumentsStrict>`; null when neither is given. */
        fun jvmArgumentsStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.JVM_ARGUMENTS_STRICT, moduleConfiguration(project, session)?.getChild("jvmArgumentsStrict"),
        )

        /** `-Dyoriwake.zoneAndLocaleStrict` over the module's `<zoneAndLocaleStrict>`; null when neither is given. */
        fun zoneAndLocaleStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.ZONE_AND_LOCALE_STRICT, moduleConfiguration(project, session)?.getChild("zoneAndLocaleStrict"),
        )

        /** `-Dyoriwake.environmentReadsStrict` over the module's `<environmentReadsStrict>`; null when neither is given. */
        fun environmentReadsStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.ENVIRONMENT_READS_STRICT, moduleConfiguration(project, session)?.getChild("environmentReadsStrict"),
        )

        /** `-Dyoriwake.complementStampStrict` over the module's `<complementStampStrict>`; null when neither is given. */
        fun complementStampStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.COMPLEMENT_STAMP_STRICT, moduleConfiguration(project, session)?.getChild("complementStampStrict"),
        )

        /** `-Dyoriwake.attributeReadsStrict` over the module's `<attributeReadsStrict>`; null when neither is given. */
        fun attributeReadsStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.ATTRIBUTE_READS_STRICT, moduleConfiguration(project, session)?.getChild("attributeReadsStrict"),
        )

        /** `-Dyoriwake.jdkInternalsStrict` over the module's `<jdkInternalsStrict>`; null when neither is given. */
        fun jdkInternalsStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.JDK_INTERNALS_STRICT, moduleConfiguration(project, session)?.getChild("jdkInternalsStrict"),
        )

        /** `-Dyoriwake.loadedClassesStrict` over the module's `<loadedClassesStrict>`; null when neither is given. */
        fun loadedClassesStrictOf(project: MavenProject, session: MavenSession): Boolean? = switchOf(
            project, session, SettingNames.LOADED_CLASSES_STRICT, moduleConfiguration(project, session)?.getChild("loadedClassesStrict"),
        )

        /**
         * [project]'s `<pathIgnore>` and `<stampedFiles>`, one entry per child element, and
         * `<pathIgnoreDefaults>` and `<pathIgnoreNodeStrict>`, read where `<narrowLineOnlyChanges>` is. No `-D` form, as Gradle
         * has no `-P` one: a declaration that stops a change from running tests belongs in the
         * reviewed POM. An entry outside the grammar fails the build.
         */
        fun pathIgnoreOf(project: MavenProject, session: MavenSession, strict: Boolean): Ignore {
            val configuration = moduleConfiguration(project, session)
            fun entries(setting: String) = configuration?.getChild(setting)?.children?.map { it.value.orEmpty().trim() }.orEmpty()
                .onEach { entry ->
                    PathIgnore.problem(entry)?.let { why ->
                        throw MavenExecutionException(
                            "[yoriwake] ${project.artifactId}: $setting holds '$entry', which $why. Entries are " +
                                "Ant-style globs over paths relative to the reactor root: `*` and `?` within a " +
                                "directory, `**` as a whole segment for any number of directories.",
                            null as Throwable?,
                        )
                    }
                }
            val defaults = configuration?.getChild("pathIgnoreDefaults")?.value
                ?.let { parseFlag("${project.artifactId}'s <pathIgnoreDefaults>", it.trim()) }
                ?: SettingsCatalog.unset(SettingsCatalog.pathIgnoreDefaults, strict)
            val notReadByTests = configuration?.getChild("notReadByTests")?.children
                ?.map { it.value.orEmpty().trim() }?.filter(String::isNotEmpty).orEmpty()
            val nodeStrict = configuration?.getChild("pathIgnoreNodeStrict")?.value
                ?.let { parseFlag("${project.artifactId}'s <pathIgnoreNodeStrict>", it.trim()) }
                ?: SettingsCatalog.unset(SettingsCatalog.pathIgnoreNodeStrict, strict)
            return Ignore(entries("pathIgnore"), defaults, entries("stampedFiles"), notReadByTests, nodeStrict)
        }

        /** The warning every build that sets `<notReadByTests>` gets, as on Gradle. */
        fun notReadByTestsDeprecation(project: MavenProject): String =
            "[yoriwake] ${project.artifactId}: notReadByTests is deprecated and will be removed in a later release. " +
                "Use pathIgnore, whose globs are Ant-style (`docs/**` for everything under docs) and which keeps " +
                "a path forcing when it is a build file, a source, named in compiled classes or read by a test."

        /**
         * [project]'s `<dependsOn>` entries, `<execution id>=<glob>` per child element, optionally
         * followed by `{pattern,...}`, the tests a matching change runs instead, read where
         * `<pathIgnore>` is, with globs resolved against the module (the reactor root with a leading
         * `/`). [executionIds] are the ids of every Surefire and Failsafe execution of the reactor:
         * a parent's entries reach modules without that execution, which leave them unused. An id
         * none of them has is unused too, and [warn] names it: a build of one module, or one
         * without the profile that adds the execution, is still valid. An entry that is not
         * `id=glob`, or whose glob the grammar refuses, fails the build. No `-D` form, as for
         * `<pathIgnore>`.
         */
        fun dependsOnOf(
            project: MavenProject,
            session: MavenSession,
            root: File,
            executionIds: Set<String>,
            warn: (String) -> Unit,
        ): List<DependsOn> {
            val moduleDir = project.basedir?.absoluteFile?.relativeToOrNull(root.absoluteFile)?.invariantSeparatorsPath.orEmpty()
            return moduleConfiguration(project, session)?.getChild("dependsOn")?.children
                ?.map { it.value.orEmpty().trim() }?.filter(String::isNotEmpty).orEmpty()
                .map { entry ->
                    val id = entry.substringBefore('=', "").trim()
                    val (written, inside) = ScopedEntry.split(entry.substringAfter('=', "").trim())
                    // Trimmed as the whole entry is, so a space before `{` does not end up in the glob.
                    val glob = written.trim()
                    fun refuse(why: String): Nothing = throw MavenExecutionException(
                        "[yoriwake] ${project.artifactId}: dependsOn holds '$entry', which $why. An entry is a Surefire " +
                            "or Failsafe execution's id, `=`, and an Ant-style glob relative to this module, or to the " +
                            "reactor root with a leading `/`: `*` and `?` within a directory, `**` as a whole segment " +
                            "for any number of directories; optionally followed by `{pattern,...}`, the tests a " +
                            "matching change runs, as `alwaysRun` names them.",
                        null as Throwable?,
                    )
                    if (id.isEmpty() || '=' !in entry) refuse("is not `id=glob`")
                    if (id !in executionIds) {
                        warn(
                            "[yoriwake] ${project.artifactId}: dependsOn holds '$entry', whose id names no Surefire or " +
                                "Failsafe execution of this build (it has ${executionIds.sorted().joinToString().ifEmpty { "none" }}), " +
                                "so it declares nothing here."
                        )
                    }
                    PathGlob.problem(glob)?.let { refuse("has a glob that $it") }
                    val tests = inside?.let { ScopedEntry.problem(it, "id=glob")?.let(::refuse); ScopedEntry.patterns(it) }
                    DependsOn(id, glob, PathGlob.resolve(glob, moduleDir), tests)
                }
        }

        /**
         * [project]'s `<stampedConstants>`, `<class>#<field>` per child element, read where
         * `<stampedFiles>` is. An entry naming no constant declares nothing, which each run says.
         */
        fun stampedConstantsOf(project: MavenProject, session: MavenSession): List<String> =
            moduleConfiguration(project, session)?.getChild("stampedConstants")?.children?.map { it.value.orEmpty().trim() }.orEmpty()

        /**
         * How many test JVMs [project]'s executions recording in isolation may start at a time:
         * `-Dyoriwake.isolatedCaptureForks`, from where `-Dyoriwake.isolatedCapture` is read. Null when
         * unset; a value that is neither a count nor `cores` fails the build.
         */
        fun isolatedCaptureForksOf(project: MavenProject, session: MavenSession): IsolatedCaptureForks? =
            Declines.property(project, session, SettingNames.ISOLATED_CAPTURE_FORKS)?.let {
                IsolatedCaptureForks.parse(it.trim())
                    ?: throw MavenExecutionException(IsolatedCaptureForks.malformed("-D", it), null as Throwable?)
            }

        /**
         * `-Dyoriwake.isolatedCaptureBudget` as [project]'s executions read it: null when unset or
         * `1x`; a value that is not a budget fails the build. Recording within a budget is
         * Gradle's alone so far.
         */
        fun isolatedCaptureBudgetOf(project: MavenProject, session: MavenSession): Double? =
            Declines.property(project, session, SettingNames.ISOLATED_CAPTURE_BUDGET)?.let {
                IsolatedPick.parseBudget(it)
                    ?: throw MavenExecutionException(IsolatedPick.malformed("-D", it), null as Throwable?)
            }?.takeIf { it > 1.0 }

        /** The module's own plugin entry, else the reactor root's, never a sibling's that `-pl` happened to put first. */
        private fun moduleConfiguration(project: MavenProject, session: MavenSession): Xpp3Dom? {
            val root = session.request.multiModuleProjectDirectory?.absoluteFile
            val top = session.allProjects.firstOrNull { it.basedir?.absoluteFile == root } ?: session.topLevelProject
            return entry(project, session) ?: top?.let { entry(it, session) }
        }

        /**
         * [project]'s own plugin `<configuration>`, empty when it declares the plugin without one,
         * null when it does not declare it; HEAD's while a replay builds an older commit, which is
         * judged under today's configuration.
         */
        private fun entry(project: MavenProject, session: MavenSession): Xpp3Dom? =
            if (ReplayWiring.active(session)) ReplayWiring.configuration(session, project)
            else project.getPlugin(PLUGIN_KEY)?.let { it.configuration as? Xpp3Dom ?: Xpp3Dom("configuration") }

        private fun checked(patterns: List<String>, source: String): List<String> {
            val kept = patterns.map(String::trim).filter(String::isNotEmpty)
            try {
                AlwaysRun.from(kept.joinToString(","))
            } catch (refused: IllegalArgumentException) {
                // The agent's advice names Gradle's switch; Maven's is the enabled property.
                val message = refused.message.orEmpty().replace("-Pyoriwake.disabled", "-D$ENABLED=false")
                throw MavenExecutionException("[yoriwake] $source: $message", null as Throwable?)
            }
            return kept
        }

        /**
         * `-Dyoriwake.mode`: `safe` (the default) or `optimistic`, in any letter case, read only as a
         * user property typed on the invocation. Found in a place every invocation reads (`.mvn/maven.config`,
         * `MAVEN_ARGS`, a `maven-user.properties`, a module's `<properties>` or the plugin's
         * `<configuration>`), it fails the build naming that place: a release gate would inherit it.
         */
        fun modeOf(session: MavenSession): Strictness {
            val name = SettingNames.MODE
            persistentMode(session)?.let { place ->
                throw MavenExecutionException(
                    "[yoriwake] $name is set in $place. Optimistic mode runs fewer tests than the safe rule, so only " +
                        "the invocation that accepts that may ask for it: pass -D$name=optimistic on the command line, " +
                        "and remove it from $place.",
                    null as Throwable?,
                )
            }
            val value = session.userProperties.getProperty(name) ?: return Strictness.SAFE
            return when {
                value.equals(Strictness.SAFE.token(), ignoreCase = true) -> Strictness.SAFE
                value.equals(Strictness.OPTIMISTIC.token(), ignoreCase = true) -> Strictness.OPTIMISTIC
                else -> throw MavenExecutionException(
                    "[yoriwake] -D$name=$value is not a mode. Pass -D$name=safe or -D$name=optimistic.",
                    null as Throwable?,
                )
            }
        }

        /** Where outside the command line `yoriwake.mode` is set, or null. */
        private fun persistentMode(session: MavenSession): String? {
            val name = SettingNames.MODE
            val root = session.request.multiModuleProjectDirectory?.absoluteFile
            // `-Dname`, `-D name` and `--define name`, quoted or not, as Maven's command line takes them.
            val flag = Regex("""(^|\s)["']?(-D\s*|--define[=\s]+)${Regex.escape(name)}(=|\s|["']|$)""")
            root?.let { File(it, ".mvn/maven.config") }?.takeIf(File::isFile)?.let { file ->
                if (runCatching { file.readText() }.getOrDefault("").let(flag::containsMatchIn)) return file.path
            }
            System.getenv("MAVEN_ARGS")?.takeIf(flag::containsMatchIn)?.let { return "MAVEN_ARGS" }
            val userHome = System.getProperty("user.home")?.let(::File)
            listOfNotNull(root?.let { File(it, ".mvn/maven-user.properties") }, userHome?.let { File(it, ".m2/maven-user.properties") })
                .filter(File::isFile)
                .firstOrNull { file ->
                    runCatching { java.util.Properties().apply { file.reader().use(::load) }.containsKey(name) }.getOrDefault(false)
                }
                ?.let { return it.path }
            for (project in session.allProjects) {
                if (project.originalModel?.properties?.containsKey(name) == true) return "${project.artifactId}'s <properties>"
                val configuration = entry(project, session)
                if (configuration?.getChild("mode") != null) return "${project.artifactId}'s yoriwake <configuration>"
            }
            return null
        }

        /** As the Gradle plugin's: the bare property is true, anything but true or false fails the build. */
        fun parseFlag(name: String, value: String): Boolean = when {
            value.isEmpty() || value.equals("true", ignoreCase = true) -> true
            value.equals("false", ignoreCase = true) -> false
            else -> throw MavenExecutionException(
                "[yoriwake] $name=$value is not a boolean. Use true or false.",
                null as Throwable?,
            )
        }
    }
}
