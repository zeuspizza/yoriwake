package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.Strictness
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable
import io.github.zeuspizza.yoriwake.gradle.report.TrialReport
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugin.AbstractMojo
import org.apache.maven.plugin.MojoFailureException
import org.apache.maven.plugins.annotations.Mojo
import org.apache.maven.plugins.annotations.Parameter
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.Properties
import org.codehaus.plexus.util.xml.Xpp3Dom

/**
 * `mvn io.github.zeuspizza:yoriwake-maven-plugin:<version>:trial`: whether yoriwake records this
 * reactor's tests, without editing the build. HEAD is built once in a git worktree under the
 * output directory, with this plugin and JaCoCo added as the replay adds them, every Surefire and
 * Failsafe execution run in full and the doctor after it; the goal then judges, per execution,
 * the evidence that build left, and fails unless at least one recorded and none failed to. The
 * checkout is not built in, and must be as it was afterwards.
 */
@Mojo(name = "trial", aggregator = true, requiresProject = true, threadSafe = true)
class TrialMojo : AbstractMojo() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    override fun execute() {
        val root = ReplayMojo.root(session)
        val git = ChangeDetection.directRunner(root)
        val top = git.run(listOf("rev-parse", "--show-toplevel"))?.firstOrNull()?.takeIf(String::isNotBlank)?.let { File(it).canonicalFile }
            ?: refuse("the trial needs a git work tree: it builds HEAD in a worktree of its own")
        val output = output(root)
        val mavenVersion = session.systemProperties.getProperty("maven.version") ?: "unknown"
        TrialChecks.refusal(mavenVersion, YoriwakeLifecycle.PRE_RELEASE.matches(mavenVersion) && !YoriwakeLifecycle.allowsPreRelease(session))
            ?.let { refuse(it) }
        if (TrialChecks.inside(output, top) && git.run(listOf("check-ignore", "-q", output.path)) == null) {
            refuse("the trial's output $output is inside the work tree and not ignored by git; ignore it, or give -D$OUTPUT a directory outside the tree")
        }
        // The trial deletes what it wrote under its output, so the output must be its own.
        if (TrialChecks.inside(top, output) || TrialChecks.inside(root, output)) {
            refuse("the trial's output $output holds the repository; give -D$OUTPUT a directory of its own")
        }
        if (output.list()?.isNotEmpty() == true && !File(output, MARKER).isFile) {
            refuse("the trial's output $output already holds files no trial wrote; give -D$OUTPUT a new or empty directory")
        }
        output.mkdirs()
        File(output, MARKER).writeText("written by yoriwake's trial, which deletes what it wrote here\n")
        // A second trial on the same output would delete this one's evidence and worktree mid-build.
        val channel = FileChannel.open(File(output, LOCK).toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        val lock = runCatching { channel.tryLock() }.getOrNull() ?: run {
            channel.close()
            refuse("another trial is running on $output")
        }
        try {
            // What an earlier trial left must not stand in for this one's evidence or verdict.
            for (name in listOf(BUILD_FILE, "cache", "cache.trial", TrialReport.JSON_FILE, TrialReport.MARKDOWN_FILE)) {
                File(output, name).deleteRecursively()
            }
            SELECTING.firstOrNull { session.userProperties.getProperty(it) != null }?.let {
                refuse("-D$it would leave tests out, and the trial runs every test; run it without -D$it")
            }
            val keep = session.userProperties.getProperty(KEEP)?.let { it.isEmpty() || Settings.parseFlag("-D$KEEP", it.trim()) } ?: false
            val before = TrialReport.snapshot(git, top) ?: refuse("git could not list the working tree's status")
            // The trial's own worktree is left out: one an interrupted or kept trial left is replaced.
            val ownWorktree = File(output, "worktree")
            fun worktrees() = git.run(listOf("worktree", "list", "--porcelain"))
                ?.filter { it.startsWith("worktree ") && File(it.removePrefix("worktree ")).canonicalFile != ownWorktree }
            val worktreesBefore = worktrees()
            val head = ChangeDetection.head(git) ?: refuse("the repository has no commit to try")
            val version = McpJar.bundledVersion()
            log.info("[yoriwake] trial: yoriwake $version on HEAD ${head.take(10)}, built in a worktree under $output")
            if (before.isNotEmpty()) {
                val pom = before.keys.map(::path).filter { it == "pom.xml" || it.endsWith("/pom.xml") }
                log.info(
                    "[yoriwake] trial: it tries HEAD, and leaves out ${before.size} uncommitted path(s)" +
                        (if (pom.isEmpty()) "" else "; the yoriwake configuration of ${pom.joinToString(", ")} applies as it is in the working tree"),
                )
            }
            declaredVersions(version).takeIf { it.isNotEmpty() }?.let {
                log.info("[yoriwake] trial: the POM declares yoriwake ${it.joinToString(", ")}; the trial's $version ran in its place, under the POM's configuration")
            }

            val args = buildList {
                addAll(listOf("replay", "--trial", "--project", root.path, "--output", output.path, "--plugin-version", version))
                if (keep) add("--keep")
                profiles().forEach { addAll(listOf("--maven-arg", it)) }
            }
            val exit = ReplayMojo.fork(session, output, args, "trial") { log.info(it) }
            val build = File(output, BUILD_FILE).takeIf { exit == 0 && it.isFile }?.let { file -> Properties().apply { file.reader().use(::load) } }
                ?: throw MojoFailureException("[yoriwake] the trial's build did not run (exit $exit); its reason is printed above")

            val cache = File(output, "cache")
            val trialDir = File(output, "cache.trial")
            val rows = executions(trialDir, before.keys.map(::path).toSet(), top).map { (key, decline) -> TrialReport.classify(evidence(key, decline, cache, trialDir, build.getProperty("head"))) }
            val after = TrialReport.snapshot(git, top)
            val changed = (after?.let { TrialReport.changedPaths(before, it) } ?: listOf("(git could not list the working tree's status)")) +
                if (worktrees() != worktreesBefore || (!keep && ownWorktree.exists())) listOf("(git worktree list${if (!keep && ownWorktree.exists()) ": the trial's own worktree $ownWorktree was not removed" else ""})") else emptyList()
            val verdict = TrialReport.Verdict(rows, changed, Doctor.Host.MAVEN)
            TrialReport.write(output, verdict)
            build.getProperty("firstError")?.let {
                log.info("[yoriwake] trial: the build failed: $it. ${build.getProperty("cause").orEmpty()}")
            }
            settingsTable(rows, cache).forEach { log.info("[yoriwake] $it") }
            TrialReport.lines(verdict).forEach { log.info("[yoriwake] $it") }
            log.info("[yoriwake] trial: ${File(output, TrialReport.MARKDOWN_FILE)}")
            verdict.failure?.let { throw MojoFailureException("[yoriwake] ${verdict.lastLine}") }
        } finally {
            lock.release()
            channel.close()
        }
    }

    /** What each setting would change, as the first recording the trial's build made of the executions in [rows]. */
    private fun settingsTable(rows: List<TrialReport.Row>, cache: File): List<String> = runCatching {
        val found = TestExecutions.of(session).associateBy { it.key }
        val optimistic = Settings.modeOf(session) == Strictness.OPTIMISTIC
        val (recorded, without) = rows.mapNotNull { found[it.evidence.task] }.map { each ->
            SettingsTable.Task(
                each.name, MapLocation.forTask(cache, each.key), SettingsTable.On.of(ModuleSettings.of(each.project, session), optimistic),
                // Whether its JUnit provider lets a setting leave classes out is not known here, so none is offered.
                judgesPlainRunners = false,
                forks = Declines.forksOf(each.project, session, each.execution.configuration as? Xpp3Dom ?: Xpp3Dom("configuration")),
            )
        }.partition { SettingsTable.hasMap(it.mapDir) }
        // The trial's build ran one module at a time.
        SettingsTable.afterRecording(recorded.map { SettingsTable.Recorded(it, first = true) }, without, Doctor.Host.MAVEN, atOnce = 1, SettingsTable.Where.TRIAL)
    }.getOrDefault(emptyList())

    private fun refuse(reason: String): Nothing = throw MojoFailureException("[yoriwake] trial refused: $reason")

    private fun output(root: File): File =
        (session.userProperties.getProperty(OUTPUT)?.trim()?.ifEmpty { null }?.let { File(it).let { f -> if (f.isAbsolute) f else File(root, it) } }
            ?: File(root, DEFAULT_OUTPUT)).canonicalFile

    /** The invocation's `-P` profiles, active and inactive, which the trial's build takes too. */
    private fun profiles(): List<String> {
        val request = session.request
        val profiles = request.activeProfiles.orEmpty() + request.inactiveProfiles.orEmpty().map { "!$it" }
        return if (profiles.isEmpty()) emptyList() else listOf("-P" + profiles.joinToString(","))
    }

    /** Versions of the plugin the reactor's POMs declare other than [version]. */
    private fun declaredVersions(version: String): List<String> =
        session.allProjects.mapNotNull { it.getPlugin(Settings.PLUGIN_KEY)?.version }.filter { it != version }.distinct()

    /** Each test execution the build listed, in its order, with the decline token it reported, empty when wired. */
    private fun executions(trialDir: File, dirty: Set<String>, top: File): List<Pair<String, String?>> {
        val listed = File(trialDir, ReplayWiring.EXECUTIONS_FILE).takeIf(File::isFile)?.readLines().orEmpty()
            .map { it.split('\t') }.filter { it.size >= 3 && it[0].isNotEmpty() }
            .associate { it[0] to it[1] }
        // An execution the build never listed was not wired: the plugin did not join that build.
        // One HEAD does not have (a new module, or an execution of an uncommitted POM edit) was not
        // tried: it is among the uncommitted paths the trial left out.
        val git = ChangeDetection.directRunner(top)
        val known = TestExecutions.of(session).filter { found ->
            val pom = found.project.file?.canonicalFile ?: return@filter true
            val relative = pom.toRelativeString(top).replace(File.separatorChar, '/')
            relative !in dirty && git.run(listOf("ls-tree", "--name-only", "HEAD", "--", relative))?.isNotEmpty() ?: true
        }.map { it.key }
        return listed.map { (key, decline) -> key to decline } + known.filter { it !in listed }.map { it to null }
    }

    /** What the build left for one execution; [decline] null when the build did not list it. */
    private fun evidence(key: String, decline: String?, cache: File, trialDir: File, head: String?): TrialReport.Evidence {
        val mapDir = MapLocation.forTask(cache, key)
        val tests = File(trialDir, MapLocation.sanitize(key) + ReplayWiring.TESTS_SUFFIX).takeIf(File::isFile)?.readLines()?.filter(String::isNotBlank)
        val doctorFile = File(mapDir, Doctor.DOCTOR_FILE)
        val findings = if (doctorFile.isFile) TrialReport.doctorFindings(doctorFile.readText()) else emptyList()
        val classes = File(mapDir, TrialReport.CLASSES_FILE).takeIf(File::isFile)?.readText()?.trim()?.toIntOrNull()
        return TrialReport.Evidence(
            task = key,
            configured = decline != null,
            declined = decline?.ifEmpty { null },
            // The build writes `.tests` only from a reports directory it could resolve, so an empty
            // one is an execution that ran no test.
            taskFactsFresh = tests != null,
            doctorFresh = doctorFile.isFile,
            testClasses = classes,
            doctorDecline = TrialReport.doctorDecline(findings),
            doctorFindings = findings.map { it.first }.distinct(),
            mapExists = mapDir.isDirectory,
            coverageRecords = TrialReport.coverageRecords(mapDir),
            captureCommit = File(mapDir, AgentContract.CAPTURE_COMMIT_FILE).takeIf(File::isFile)?.readLines()?.firstOrNull()?.trim()?.ifEmpty { null },
            head = head,
            tests = tests?.size,
            failures = tests?.count { it.startsWith("FAILURE\t") },
        )
    }

    internal companion object {
        const val OUTPUT = "yoriwake.trial.output"
        const val KEEP = "yoriwake.trial.keep"
        const val DEFAULT_OUTPUT = "target/yoriwake-trial"

        /** Marks an output directory as the trial's, which alone lets it delete there (`Runner.TRIAL_MARKER`). */
        const val MARKER = ".yoriwake-trial"

        /** Held while a trial runs on an output. */
        const val LOCK = "trial.lock"

        /** Surefire's and Failsafe's properties that run fewer tests than the build declares. */
        val SELECTING = listOf(
            "test", "it.test", "groups", "excludedGroups", "skipTests", "skipITs", "maven.test.skip",
            "surefire.includesFile", "surefire.excludesFile", "failsafe.includesFile", "failsafe.excludesFile",
        )

        /** Written by the entry jar's trial beside its maps (`Runner.TRIAL_BUILD_FILE`): its first error, its likely cause and the commit it built. */
        const val BUILD_FILE = "trial-build.properties"

        private fun path(statusLine: String) = statusLine.drop(3).substringAfter(" -> ").trim('"')
    }
}
