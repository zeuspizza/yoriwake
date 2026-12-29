package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.report.RunAnswers
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import java.util.Collections
import java.util.WeakHashMap
import org.apache.maven.AbstractMavenLifecycleParticipant
import org.apache.maven.execution.MavenExecutionRequest
import org.apache.maven.execution.MavenSession
import org.apache.maven.model.Plugin
import org.apache.maven.model.PluginManagement
import org.apache.maven.plugin.BuildPluginManager
import org.apache.maven.rtinfo.RuntimeInformation
import org.codehaus.plexus.util.xml.Xpp3Dom
import org.slf4j.LoggerFactory
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

/**
 * Where yoriwake joins a Maven build: the POM declares the plugin with `<extensions>true</extensions>`,
 * and Maven calls this once the whole reactor is read, as Gradle's `projectsEvaluated`.
 *
 * Decides, per Surefire and Failsafe execution, whether it can be selected, and scopes the host's
 * JaCoCo agent for those that can, or adds one where the host has none ([AddedAgent]). A declined
 * execution is left as the host configured it.
 */
@Named("yoriwake")
@Singleton
internal class YoriwakeLifecycle @Inject constructor(
    private val runtime: RuntimeInformation,
    private val plugins: BuildPluginManager,
) : AbstractMavenLifecycleParticipant() {

    override fun afterProjectsRead(session: MavenSession) {
        // Tells `yoriwake:doctor` the extension was loaded, whatever this build then decides.
        session.repositorySession.data.set(ATTACHED, true)
        val replay = ReplayWiring.active(session)
        // Said here, before Maven resolves the goal's dependencies, which fails in a reactor without its jars.
        if (!replay) packageWarning(goalsOf(session), session.allProjects.size)?.let { log.warn("[yoriwake] $it") }
        // Before every return below: the goals resolve in a build yoriwake does nothing in, too. A replay names the version.
        val asked = goalsOf(session)
        if (!replay && asksLookedUpGoal(asked)) manageOwnVersion(session)
        if (!skipsEveryTest(session.userProperties::getProperty)) Recording.forgetCarried(session, asked)
        val answering = answersWithoutTests(asked, session.userProperties::getProperty)
        // Before every return below: the goal answers in a build yoriwake is switched off in, too.
        if (answering) session.request.executionListener = ChainedListener(session.request.executionListener, listOf(SkippedTests))
        if (replay) {
            // A replayed commit's POM may declare its own copy of the plugin: the replay's copy alone wires the build.
            if (!ReplayWiring.ours(session) || !session.repositorySession.data.set(ReplayWiring.CLAIMED, null, true)) return
        } else if (!Settings.of(session).enabled) {
            return
        }
        val version = runtime.mavenVersion
        val token = ScopeOutcome.NotApplied.Kind.MAVEN_VERSION.token
        if (!runtime.isMavenVersion("[$MAVEN_FLOOR,)")) {
            log.warn("[yoriwake] $token: Maven $version is older than $MAVEN_FLOOR; yoriwake does nothing in this build")
            return
        }
        if (PRE_RELEASE.matches(version) && !allowsPreRelease(session)) {
            log.warn("[yoriwake] $token: Maven $version is not a release; yoriwake does nothing in this build")
            return
        }
        log.info("[yoriwake] attached to Maven $version")
        warnLicencePlugins(session)
        val trial = ReplayWiring.trialDir(session)?.let(::ReplayTrial)
        if (replay) {
            if (ReplayWiring.rerun(session)) {
                // A filtered re-run reports its tests' results and leaves every map as it was.
                trial?.let { session.request.executionListener = ChainedListener(session.request.executionListener, listOf(it)) }
                return
            }
            session.projects.filter { TestExecutions.of(session, listOf(it)).isNotEmpty() }.forEach { ReplayWiring.addJacoco(it, session) }
        }

        val facts = ReactorFacts(session)
        val wired = mutableMapOf<String, ScopeOutcome>()
        val agentScope = AgentScope()
        val cached = BuildCache.decline(session)
        BuildCache.optOutDevelocity(session)
        val addedAgent = if (replay) null else AddedAgent(session, plugins, asked, facts.scope != null)
        for (project in session.projects) {
            val declared = TestExecutions.of(session, listOf(project)).map { found ->
                found to (DevelocityDetection.decline(project, found.execution, session)
                    ?: Declines.of(project, found.plugin, found.execution, session) ?: cached)
            }
            // Before the agent's goal is looked up, which it may be the one to add.
            val runsNone = addedAgent?.addTo(project, declared) == false
            val runs = declared.map { (found, decline) ->
                // Failsafe's JVMs take `prepare-agent`'s argLine when the build has no integration goal.
                val agentGoal = found.ownAgentGoal.takeIf { JacocoAdoption.executions(project, it).isNotEmpty() }
                    ?: JacocoAdoption.PREPARE_AGENT
                Run(
                    found.name, found.key, agentGoal, found.inOwnPhase,
                    // A module that got no agent because no test of it runs has nothing to be told.
                    decline ?: if (runsNone) null else JacocoAdoption.decline(project, agentGoal, session),
                )
            }
            for ((agentGoal, sharing) in runs.groupBy(Run::agentGoal)) {
                // A declined execution keeps the agent its host configured, and so does every other
                // execution that agent reaches. In-process ones are reached by no agent.
                val blocking = sharing.firstOrNull { it.decline != null && it.decline.kind != ScopeOutcome.NotApplied.Kind.SUREFIRE_IN_PROCESS }
                val scoped = if (blocking == null && sharing.any { it.decline == null }) {
                    JacocoAdoption.outcome(project, agentGoal, facts.scope).also {
                        if (it !is ScopeOutcome.NotApplied) {
                            agentScope.add(project, agentGoal, facts.scope, inOrder = sharing.all { run -> run.decline != null || run.inOwnPhase })
                            JacocoAdoption.ignoredLoaders(project, agentGoal, session)?.let { line -> log.warn("[yoriwake] ${project.artifactId}: $line") }
                        }
                    }
                } else {
                    null
                }
                for (run in sharing) {
                    val outcome = run.decline
                        ?: blocking?.let {
                            ScopeOutcome.NotApplied(
                                "its JaCoCo agent also reaches ${it.name}, which is declined, so it is left as configured",
                                requireNotNull(it.decline).kind,
                            )
                        }
                        ?: requireNotNull(scoped)
                    wired[run.key] = outcome
                    if (outcome is ScopeOutcome.NotApplied) {
                        log.warn("[yoriwake] ${run.name} declined, ${outcome.kind.token}: ${outcome.detail}; every test runs and nothing is captured" + outcome.remedy?.let { ". $it" }.orEmpty())
                    } else {
                        log.debug("[yoriwake] ${run.name}: scope $outcome")
                    }
                }
            }
        }
        addedAgent?.describe()?.let { log.info("[yoriwake] $it") }
        if (replay) ReplayWiring.writeExecutions(session, wired)
        if (answering) {
            // No test runs, so there is nothing to record.
            if (wired.values.any { it is ScopeOutcome.NotApplied && it.kind == ScopeOutcome.NotApplied.Kind.JACOCO_DISABLED }) {
                log.warn(
                    "[yoriwake] JaCoCo is switched off in this build. If the POM ties that to skipTests, ask with " +
                        "-Dmaven.test.skip.exec=true instead of -DskipTests, or the answer is not the selecting run's",
                )
            }
            session.request.executionListener = ChainedListener(session.request.executionListener, listOf(AddedAgent.Argument(session, always = true)))
            return
        }
        val records = wired.values.any { it !is ScopeOutcome.NotApplied }
        val argument = AddedAgent.Argument(session, always = false)
        val hooks = listOfNotNull(
            agentScope.takeIf { records },
            argument.takeIf { records },
            // With nothing to record it still tells whoever asks that each execution was declined.
            if (records || session.userProperties.getProperty(RunAnswers.PROPERTY) != null) {
                Recording(session, wired, facts.packages, argument).also { recordings[session.request] = it }
            } else null,
            trial,
        )
        if (hooks.isNotEmpty()) session.request.executionListener = ChainedListener(session.request.executionListener, hooks)
    }

    /**
     * Lets `yoriwake:<goal>` resolve, to this copy of the plugin, in each project that does not
     * inherit the plugin's entry or gives it no version: Maven looks the prefix and the version up in
     * the project it is asked in, the first of the reactor to begin with, which may be the parent of
     * the one that has the entry. Only for such a goal, so no other build sees another effective POM.
     */
    private fun manageOwnVersion(session: MavenSession) {
        val own = McpJar.bundledVersion()
        for (project in session.projects) {
            val build = project.build ?: continue
            val management = build.pluginManagement ?: PluginManagement().also { build.pluginManagement = it }
            val entries = (build.plugins + management.plugins).filter { it.key == Settings.PLUGIN_KEY }
            entries.filter { it.version == null }.forEach { it.version = own }
            if (entries.isNotEmpty()) continue
            val (group, artifact) = Settings.PLUGIN_KEY.split(':')
            // First: Maven 3.9.0 reads every managed plugin's descriptor in turn until one has the prefix.
            management.plugins.add(0, Plugin().apply { groupId = group; artifactId = artifact; version = own })
        }
    }

    /** This invocation's recording, for its end; by the request, which every session of it shares. */
    private val recordings: MutableMap<MavenExecutionRequest, Recording> = Collections.synchronizedMap(WeakHashMap())

    /** Says what each setting would change, after Maven's own result: it is over every module of the invocation. */
    override fun afterSessionEnd(session: MavenSession) {
        try {
            AfterSession.run(session, recordings.remove(session.request)?.settingsTable().orEmpty()) { log.info("[yoriwake] $it") }
        } catch (_: Throwable) {
            // A report: whatever stopped it, the build's result stands.
        }
    }

    /** A test execution, the JaCoCo goal whose agent reaches its JVMs, [TestExecutions.Found.inOwnPhase], and why it is declined, if it is. */
    private class Run(val name: String, val key: String, val agentGoal: String, val inOwnPhase: Boolean, val decline: ScopeOutcome.NotApplied?)

    /**
     * Names each licence plugin of the module `.yoriwake/` lives in that would check the files
     * under it, which fails or rewrites them, with the exclude to add. Only the declaration is read,
     * so a plugin skipped by its own switch is named too: the next build without it fails.
     */
    private fun warnLicencePlugins(session: MavenSession) {
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val project = session.projects.firstOrNull { it.basedir?.absoluteFile == root } ?: return
        fun values(node: Xpp3Dom?, list: String) = node?.getChild(list)?.children.orEmpty().mapNotNull { it.value }
        // Each `licenseSet` checks its own files; the configuration's own excludes are counted for
        // every set, so an exclude written there silences them all.
        fun sets(configuration: Xpp3Dom): List<LicenceFileSet> {
            val shared = values(configuration, "excludes")
            val declared = configuration.getChild("licenseSets")?.children.orEmpty()
            return if (declared.isEmpty()) {
                listOf(LicenceFileSet(values(configuration, "includes"), shared))
            } else {
                declared.map { LicenceFileSet(values(it, "includes"), values(it, "excludes") + shared) }
            }
        }
        fun configurations(plugin: Plugin) = (listOf(plugin.configuration) + plugin.executions.map { it.configuration }).filterIsInstance<Xpp3Dom>()
        fun read(path: String?) = path?.let { runCatching { root.resolve(it).readText() }.getOrNull() }
        fun ratRefuses(plugin: Plugin): Boolean {
            fun setting(name: String) = configurations(plugin).mapNotNull { it.getChild(name)?.value } + listOfNotNull(Declines.property(project, session, "rat.$name"))
            // RAT takes the root's `.gitignore` as excludes unless told not to, and never the one yoriwake writes below it.
            val gitignore = if (setting("parseSCMIgnoresAsExcludes").any { it.trim() == "false" }) null else read(".gitignore")
            return ratRefusesState(plugin.version, gitignore, setting("excludesFile").mapNotNull(::read))
        }
        val plugins = project.buildPlugins.filter { it.key != RAT || ratRefuses(it) }.associate { plugin ->
            val configurations = configurations(plugin)
            plugin.key to configurations.flatMap(::sets).ifEmpty { listOf(LicenceFileSet(emptyList(), emptyList())) }
        }
        for (key in licencePluginsListingState(plugins)) {
            log.warn(
                "[yoriwake] $key lists every file under $root, ${Recording.MAPS_HOME}/ included; " +
                    "add <exclude>${Recording.MAPS_HOME}/**</exclude> to its configuration (docs/reference.md#maven)",
            )
        }
    }

    internal companion object {
        /** Set on the repository session once this participant runs. */
        const val ATTACHED = "io.github.zeuspizza.yoriwake.attached"

        const val MAVEN_FLOOR = "3.9.0"
        const val PRE_RELEASE_PROPERTY = "yoriwake.internal.mavenPreRelease"

        /** An alpha, beta or release candidate: a version with a qualifier after its numbers. */
        val PRE_RELEASE = Regex("""\d+(\.\d+)*-.+""")

        /** For the functional suite, which runs Maven 4 before its release. */
        fun allowsPreRelease(session: MavenSession) =
            (session.userProperties.getProperty(PRE_RELEASE_PROPERTY) ?: session.systemProperties.getProperty(PRE_RELEASE_PROPERTY)) == "true"

        val log = LoggerFactory.getLogger(YoriwakeLifecycle::class.java)
    }
}
