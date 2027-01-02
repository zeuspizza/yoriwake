package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.capture.ReviewedLibraries
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathScope
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.change.LooseSources
import io.github.zeuspizza.yoriwake.gradle.change.NotRead
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.UntrackedUnread
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import java.io.File
import java.util.zip.GZIPOutputStream

/**
 * `yoriwakeDoctor`: whether yoriwake can help this build and how to set it up, before any test runs.
 * Every answer is a finding the rest of the plugin already computes (the audit's blockers and its
 * map statistics, the run's parallelism detector, the reviewed native libraries, the forcing-path
 * origins), formatted, never recomputed, so the doctor cannot disagree with the run that acts on it.
 * What it adds of its own, the gaps the build shows ([DoctorGaps]) and what the recent commits tell
 * ([DoctorFeatures], [DoctorHistory]), is judged by the run's own path rules where a path is judged.
 *
 * A setting that makes a run select fewer tests than the safe rule is never a plain recommendation:
 * it is listed apart, with what it can skip, and with severity `narrows`.
 */
internal object Doctor {

    const val DOCTOR_FILE = "doctor.json"

    /** Bumped when the payload's shape changes. */
    const val PAYLOAD_VERSION = 3

    /** The oldest test JVM the agent runs in. */
    const val AGENT_JAVA_FLOOR = 11

    const val REFERENCE = "https://github.com/zeuspizza/yoriwake/blob/main/docs/reference.md"

    enum class Severity(val token: String) { BLOCKS("blocks"), WIDENS("widens"), NARROWS("narrows"), INFO("info") }

    enum class Source(val token: String) { STATIC("static"), RECORDED("recorded"), MAP("map"), REPLAY("replay") }

    /** Every finding token the doctor writes besides the audit's blocker tokens, which it reuses. */
    enum class Token(val token: String) {
        SUPPORTED("supported"),
        GRADLE_VERSION("gradle-version"),
        MAVEN_VERSION("maven-version"),
        NOT_ATTACHED("not-attached"),
        TEST_JVM_JAVA("test-jvm-java"),
        FRAMEWORK("framework"),
        ENGINE("engine"),
        ENGINE_UNKNOWN("engine-unknown"),
        ENGINE_RUNS_EVERY_SPEC("engine-runs-every-spec"),
        PARALLELISM("parallelism"),
        NATIVE_REVIEWED("native-reviewed"),
        NATIVE_LEFT_OFF("native-left-off"),
        NATIVE_UNREVIEWED("native-unreviewed"),
        NATIVE_SCAN_LIMITS("native-scan-limits"),
        GIT("git"),
        SHALLOW_CLONE("shallow-clone"),
        BASE("base"),
        NO_BASE("no-base"),
        FORCING_PATH("forcing-path"),
        TRACKED_EDITS("tracked-edits"),
        CI_RECIPE("ci-recipe"),
        CI_NO_CACHE("ci-no-cache"),
        RECORDED_DIFFERS("recorded-differs"),
        NO_MAP("no-map"),
        WIDENING("widening"),
        ONE_CLASS_WIDTH("one-class-width"),
        SHARED_JVMS("shared-jvms"),
        CACHE_SIZE("cache-size"),
        CACHE_STEP("cache-step"),
        ALWAYS_RUN("always-run"),
        OPT_IN("opt-in"),
        CLOSES_GAP("closes-gap"),
        REPLAY_NONE("replay-none"),
        REPLAY_STALE("replay-stale"),
        REPLAY_CANNOT_TELL("replay-cannot-tell"),
        REPLAY_NO_SET("replay-no-set"),
        REPLAY_MEASURED("replay-measured"),
        REPLAY_OPTIMISTIC("replay-optimistic"),
        REPLAY_RECORDING("replay-recording"),
        NOT_CHECKED("not-checked"),
        OUTSIDE_BUILD_PATHS("outside-build-paths"),
        COMMITS_OUTSIDE_CLASSPATH("commits-outside-classpath"),
        UNTRUSTED_TEST_ACTION("untrusted-test-action"),
        SECRET_DIGESTED("secret-digested"),
        NO_TESTS("no-tests"),
    }

    /**
     * One answer: [sentence] says what was found, [remedy] what to do about it, [details] any
     * listing that belongs under it, and [line] the line to add, for a recommendation or an opt-in.
     * [setting] and [gap] name the catalog setting a finding offers and the gap it closes, where it
     * offers one.
     */
    data class Finding(
        val token: String,
        val severity: Severity,
        val sentence: String,
        val remedy: String? = null,
        val source: Source = Source.STATIC,
        val details: List<String> = emptyList(),
        val line: String? = null,
        val setting: String? = null,
        val gap: String? = null,
        /** How often a `closes-gap` entry's case came up recently and what closing it cost, with `--gap-history`. */
        val history: DoctorHistory.History? = null,
    )

    /** A task's findings, and the three blocks a user adds lines from, kept apart. */
    data class Report(
        val task: String,
        val findings: List<Finding>,
        val recommended: List<Finding>,
        val optIns: List<Finding>,
        /** The settings that close a gap this task shows ([DoctorGaps]). */
        val closes: List<Finding> = emptyList(),
        /** The line that turns on `strict` and where it goes, when [closes] offers two or more settings it covers ([strictCovers]). */
        val strict: String? = null,
        /** Each close's evidence by gap token, which `--gap-history` reads; not written. */
        val evidence: Map<String, DoctorGaps.Evidence> = emptyMap(),
    )

    /** What the build as a whole answers, printed once per build. */
    data class Build(val findings: List<Finding>, val recommended: List<Finding>, val closes: List<Finding> = emptyList())

    /** A fact the doctor could not read, with why: never an absent line (an unread fact is not "none"). */
    fun notChecked(what: String, cause: String, source: Source = Source.STATIC) =
        Finding(Token.NOT_CHECKED.token, Severity.INFO, "$what could not be checked: $cause", source = source)

    /** The JUnit Platform engines this tool knows, by implementation class, with the id the map records. */
    val KNOWN_ENGINES = mapOf(
        "org.junit.jupiter.engine.JupiterTestEngine" to "junit-jupiter",
        "org.junit.vintage.engine.VintageTestEngine" to "junit-vintage",
        "org.junit.platform.suite.engine.SuiteTestEngine" to "junit-platform-suite",
        "org.spockframework.runtime.SpockEngine" to "spock",
        "io.kotest.runner.junit.platform.KotestJunitPlatformTestEngine" to "kotest",
        "com.tngtech.archunit.junit.internal.ArchUnitTestEngine" to "archunit",
        "net.jqwik.engine.JqwikTestEngine" to "jqwik",
    )

    /** How a selecting run's base resolves, the way `yoriwakeExplain` resolves it. */
    sealed interface Git {
        data class Checkout(val shallow: Boolean?, val base: String?, val origin: String?) : Git
        object NotACheckout : Git
        data class Unreadable(val cause: String) : Git
    }

    /**
     * The CI configuration found at the root: each file's path, whether it runs the build and caches
     * the map, whether it runs on pull or merge requests, whether it runs the build through
     * zeuspizza/yoriwake-action, and whether it names a trusted-maps list.
     */
    data class CiFile(
        val path: String,
        val github: Boolean,
        val runsBuild: Boolean,
        val cachesMap: Boolean,
        /** Null where the doctor does not read the CI system's triggers (only GitHub's and GitLab's). */
        val pullRequests: Boolean? = false,
        val viaAction: Boolean = false,
        /** Whether it sets the action's `isolated-capture` input. */
        val isolatedInput: Boolean = false,
        val trustsMaps: Boolean = false,
        /** Whether it runs on a schedule (GitHub `schedule:`, GitLab's `schedule` pipeline source, Jenkins `cron`). */
        val scheduled: Boolean = false,
        /** Whether it names `yoriwake.select`, so a build it runs selects. */
        val selects: Boolean = false,
        /** Whether it names `yoriwake.complement`, and does so without `complementStampStrict` or `strict`. */
        val complementsUnstamped: Boolean = false,
    )

    /** What differs between the two build tools in what the doctor says. */
    enum class Host(
        val tool: String,
        val versionToken: Token,
        /** How a property is passed on the command line. */
        val flag: String,
        val cacheDir: String,
        val runsBuild: Regex,
        /** Where the test JVM's Java is chosen. */
        val javaFrom: String,
        /** Why the test JVM's Java version was not read. */
        val javaUnread: String,
        val alwaysRunLine: String,
        /** Whether settings have a build-script form beside the command-line property. */
        val extensionDsl: Boolean,
    ) {
        GRADLE(
            "Gradle", Token.GRADLE_VERSION, "-P", ".gradle/yoriwake", Regex("gradlew|gradle "),
            "the test task's javaLauncher", "the test task's launcher did not say",
            "yoriwake { alwaysRun.add(\"<test class or glob>\") }", extensionDsl = true,
        ),
        MAVEN(
            "Maven", Token.MAVEN_VERSION, "-D", ".yoriwake", Regex("mvnw|mvn "),
            "Surefire's or Failsafe's jvm, or a toolchain",
            "the POM or the command line names another JDK (Surefire's or Failsafe's jvm, or a toolchain), whose version is not read here",
            "-D${SettingsCatalog.ALWAYS_RUN}=<test class or glob>  (or the module's <alwaysRun>)",
            extensionDsl = false,
        ),
    }

    /**
     * What of [changed] would force a selecting run, classified as the run classifies it, and how
     * many changed paths are tracked edits. Sources compile to classes the map knows; the rest is
     * what can force a run. Fails when git cannot tell tracked from untracked.
     */
    fun forcing(rootDir: File, mapDir: File, changed: List<String>, sourceDirs: List<String>, base: String): Pair<ForcingPaths.Classified, Int> {
        val (sources, rest) = changed.partition { it.substringAfterLast('.') in SOURCE_EXTENSIONS }
        val classified = ForcingPaths.classify(rootDir, mapDir, rest, sourceDirs, base)
        // classify answers NONE when it fails, and `untold` when git cannot list the tracked tree:
        // either way these paths are unknown, never edits that force nothing.
        check(rest.isEmpty() || !classified.untold && (classified.origins.isNotEmpty() || classified.unnamed > 0)) {
            "git could not tell tracked from untracked for ${rest.size} changed paths"
        }
        // Its tracked paths are counted as edits, not as forcing.
        val untracked = ForcingPaths.Classified(
            classified.origins, classified.moves, classified.sourceDirOf, 0, classified.names, untold = false,
            holdingSources = classified.holdingSources, underSources = classified.underSources,
        )
        return untracked to classified.unnamed + sources.size
    }

    private val SOURCE_EXTENSIONS = setOf("java", "kt", "groovy", "scala")

    /** Whether [rootDir] is a git checkout, and the base a selecting run diffs against: [explicit], else the run's own fallback. */
    fun git(runner: ChangeDetection.Runner, explicit: ChangeDetection.Base?): Git = runCatching {
        val inside = runner.run(listOf("rev-parse", "--is-inside-work-tree"))?.firstOrNull()
        if (inside != "true") return@runCatching Git.NotACheckout
        val shallow = runner.run(listOf("rev-parse", "--is-shallow-repository"))?.firstOrNull()?.toBooleanStrictOrNull()
        val base = explicit ?: ChangeDetection.defaultBase(runner)
        Git.Checkout(shallow, base?.ref, base?.origin)
    }.getOrElse { Git.Unreadable(it.toString()) }

    /** The CI configuration files at [root], and what each says about running [host]'s build and caching the map. */
    fun ciFiles(root: File, host: Host): List<CiFile>? = runCatching {
        val workflows = File(root, ".github/workflows").listFiles { f -> f.isFile && (f.extension == "yml" || f.extension == "yaml") }
            .orEmpty().sortedBy { it.name }.map { it to true }
        val others = listOf(".gitlab-ci.yml", "Jenkinsfile", "azure-pipelines.yml", ".circleci/config.yml")
            .map { File(root, it) }.filter(File::isFile).map { it to false }
        (workflows + others).map { (file, github) ->
            val text = file.readText()
            CiFile(
                path = file.relativeTo(root).invariantSeparatorsPath,
                github = github,
                runsBuild = host.runsBuild.containsMatchIn(text),
                cachesMap = text.contains(host.cacheDir) || text.contains(ACTION),
                pullRequests = when {
                    github -> PULL_REQUEST.containsMatchIn(text)
                    file.name == ".gitlab-ci.yml" -> text.contains("merge_request")
                    else -> null
                },
                viaAction = text.contains(ACTION),
                isolatedInput = ISOLATED_INPUT.containsMatchIn(text),
                trustsMaps = text.contains("trustedMaps"),
                scheduled = SCHEDULED.containsMatchIn(text),
                selects = text.contains(SettingNames.SELECT),
                complementsUnstamped = COMPLEMENT.containsMatchIn(text) && !STAMPS_STRICTLY.containsMatchIn(text),
            )
        }
    }.getOrNull()

    /**
     * How a build that runs through zeuspizza/yoriwake-action, whose `isolated-capture` input no
     * [ci] file sets, records with `isolatedCapture` once a night; nothing for any other build.
     */
    fun nightlyIsolation(ci: List<CiFile>?): List<String> {
        val files = ci.orEmpty().filter { it.github && it.viaAction }
        if (files.isEmpty() || files.any { it.isolatedInput }) return emptyList()
        return listOf(
            "${files.joinToString { it.path }} ${if (files.size == 1) "runs" else "run"} yoriwake-action, which can record with isolatedCapture once a night instead",
            "of on every merge: set isolated-capture: nightly on that step, in a workflow with an on: schedule trigger. That needs",
            "yoriwake-action 0.15.0 or later; an older one records as if it were not set. See $REFERENCE#when-to-record-in-isolation",
        )
    }

    private const val ACTION = "yoriwake-action"

    /** The input itself, not `isolated-capture-forks`, which does nothing without it. */
    private val ISOLATED_INPUT = Regex("""\bisolated-capture\b(?!-)""")

    private val PULL_REQUEST = Regex("""\bpull_request(_target)?\b""")

    /** The run's flag alone, not a setting whose name starts with it. */
    private val COMPLEMENT = Regex(Regex.escape(SettingNames.COMPLEMENT) + """\b""")

    private val STAMPS_STRICTLY = Regex("""yoriwake\.(complementStampStrict|strict)\b(?!=false)""")

    private val SCHEDULED = Regex("""(?m)^\s*schedule\s*:|CI_PIPELINE_SOURCE\s*==\s*["']schedule["']|\bcron\s*\(""")

    /**
     * The line that turns `strict` on for the whole build on [host], pasted as it is into [strictPlace]:
     * a Gradle property, since an extension is per project, and on Maven an element every module
     * inherits.
     */
    fun strictLine(host: Host): String = when (host) {
        Host.GRADLE -> "${SettingNames.STRICT}=true"
        Host.MAVEN -> "<strict>true</strict>"
    }

    /** Where [strictLine] goes on [host]. */
    fun strictPlace(host: Host): String = when (host) {
        Host.GRADLE -> "the root gradle.properties (an included build reads its own)"
        Host.MAVEN -> "the yoriwake plugin's <configuration> in the parent POM every module inherits"
    }

    /** The settings among [closes] that `strict` turns on, when there are two or more: one line then saves lines. */
    fun strictCovers(closes: List<Finding>): List<String> {
        val covered = SettingsCatalog.COVERED_BY_STRICT.map { it.name }
        return closes.mapNotNull { it.setting }.filter { it in covered }.distinct().takeIf { it.size >= 2 }.orEmpty()
    }

    /**
     * The line that sets [entry] to [shown] on [host]: on Gradle the extension's property where it
     * has one, else the `-P` property; on Maven the plugin's `<configuration>` element where it has
     * one, else the `-D` property.
     */
    fun settingLine(entry: SettingsCatalog.Entry<*>, shown: String, host: Host): String {
        val element = entry.mavenElement ?: entry.extension
        return when {
            host == Host.MAVEN && element != null -> "<$element>$shown</$element>  (in the yoriwake plugin's <configuration>)"
            host == Host.GRADLE && entry.extension != null -> "yoriwake { ${entry.extension} = $shown }"
            else -> "${host.flag}${entry.property}=$shown"
        }
    }

    fun build(
        host: Host,
        version: String,
        floor: String,
        git: Git,
        ci: List<CiFile>?,
        mapRoot: File,
        /** False for a pre-release the build declines. */
        released: Boolean = true,
        /** Why yoriwake does not join this build at all, when it does not. */
        notAttached: Finding? = null,
        /** What the recent commits tell of the repository ([DoctorFeatures.build]). */
        features: List<Finding> = emptyList(),
        /** The settings of the first task or module looked at, which a build-wide setting is read from; null when none was. */
        settings: SettingValues? = null,
    ): Build {
        val cacheDir = host.cacheDir
        val baseFlag = "${host.flag}${SettingNames.BASE}"
        val findings = mutableListOf<Finding>()
        val recommended = mutableListOf<Finding>()
        findings += if (!released) {
            Finding(
                host.versionToken.token, Severity.BLOCKS,
                "${host.tool} $version is not a release: every task is declined",
                "run the build on a released ${host.tool}, $floor or later",
            )
        } else if (versionAtLeast(version, floor)) {
            Finding(
                host.versionToken.token, Severity.INFO,
                "${host.tool} $version, at or above the oldest this plugin is tested on ($floor)",
            )
        } else {
            Finding(
                host.versionToken.token, Severity.BLOCKS,
                "${host.tool} $version is older than $floor, the oldest this plugin supports: every task is declined",
                "upgrade to ${host.tool} $floor or later",
            )
        }
        notAttached?.let { findings += it }
        when (git) {
            Git.NotACheckout -> findings += Finding(
                Token.GIT.token, Severity.BLOCKS,
                "this is not a git checkout, so a selecting run has no change set and runs every test",
                "run from a git clone with history",
            )
            is Git.Unreadable -> findings += notChecked("Git", git.cause)
            is Git.Checkout -> {
                when (git.shallow) {
                    true -> findings += Finding(
                        Token.SHALLOW_CLONE.token, Severity.WIDENS,
                        "this clone is shallow: a base outside its history leaves a selecting run no change set, and it runs every test",
                        "fetch enough history to reach the base (on GitHub Actions, `fetch-depth: 0`)",
                    )
                    false -> findings += Finding(Token.GIT.token, Severity.INFO, "a git checkout with full history")
                    null -> findings += notChecked("Whether this clone is shallow", "git did not answer")
                }
                findings += if (git.base != null) {
                    Finding(
                        Token.BASE.token, Severity.INFO,
                        "a selecting run diffs against ${git.base} (${git.origin}), widened to the map's age",
                    )
                } else {
                    Finding(
                        Token.NO_BASE.token, Severity.BLOCKS,
                        "no base resolves: no upstream, no origin/HEAD and no main or master to diff against, so a " +
                            "selecting run has no change set and runs every test",
                        "name one with $baseFlag=<ref>",
                    )
                }
            }
        }
        when {
            ci == null -> findings += notChecked("The CI configuration", "the root directory could not be listed")
            ci.isEmpty() -> findings += Finding(
                Token.CI_RECIPE.token, Severity.INFO,
                "no CI configuration found at the root; on any CI system, cache $cacheDir between builds",
                "see $REFERENCE#without-the-action",
            )
            else -> {
                findings += Finding(
                    Token.CI_RECIPE.token, Severity.INFO,
                    "CI configuration: ${ci.joinToString(", ") { it.path }}",
                    if (ci.any(CiFile::github)) {
                        "on GitHub Actions, run the build through zeuspizza/yoriwake-action, which caches the map; see $REFERENCE#ci"
                    } else {
                        "cache $cacheDir between builds and restore the newest; see $REFERENCE#without-the-action"
                    },
                )
                ci.filter { it.github && it.runsBuild && !it.cachesMap }.forEach { file ->
                    findings += Finding(
                        Token.CI_NO_CACHE.token, Severity.WIDENS,
                        "${file.path} runs the build and no step caches $cacheDir, so the map will not survive " +
                            "between builds and every CI run records instead of selecting",
                    )
                }
                if (ci.any { it.github && it.runsBuild && !it.cachesMap }) {
                    recommended += Finding(
                        Token.CACHE_STEP.token, Severity.INFO,
                        "keep the map between CI builds: it changes which tests run on no build, only whether a map exists to select from",
                        line = "uses: zeuspizza/yoriwake-action (or a cache step for $cacheDir; $REFERENCE#without-the-action)",
                    )
                }
            }
        }
        findings += cacheSize(mapRoot, cacheDir)
        findings += features
        val gaps = DoctorGaps.build(DoctorGaps.BuildGapFacts(ci, host, settings))
        return Build(findings + gaps.notChecked, recommended, gaps.closes)
    }

    /** What a cache entry of this build's maps holds, records excluded, as measured here. */
    private fun cacheSize(mapRoot: File, cacheDir: String): Finding {
        val none = Finding(Token.CACHE_SIZE.token, Severity.INFO, "no map in $cacheDir yet: nothing to cache until a recording run", source = Source.MAP)
        return runCatching {
            // The doctor's own reports are left out, as is the file that keeps the directory out of git, so a second doctor run reads the same size as the first.
            val files = mapRoot.walkTopDown()
                .onEnter { it.name != AgentContract.RAW_DIR }
                .filter { it.isFile && it.name != DOCTOR_FILE && it.name != ".gitignore" }
                .toList()
            if (files.isEmpty()) return none
            val bytes = files.sumOf(File::length)
            val gzip = CountingSink().use { sink ->
                GZIPOutputStream(sink).use { z -> files.forEach { f -> f.inputStream().use { it.copyTo(z) } } }
                sink.count
            }
            // A provider's own compression differs, hence an estimate; the limit is the reference's.
            val entries = if (gzip > 0) (10L * 1024 * 1024 * 1024 / gzip) else null
            Finding(
                Token.CACHE_SIZE.token, Severity.INFO,
                "$cacheDir holds ${mb(bytes)} without raw records (measured here), about ${mb(gzip)} gzip-compressed " +
                    "(an estimate: the cache compresses on its own)" +
                    (entries?.let { "; GitHub's default 10 GB per repository holds about $it entries of this size, one per default-branch commit" } ?: ""),
                "see $REFERENCE#how-much-cache-it-takes",
                source = Source.MAP,
            )
        }.getOrElse { notChecked("The size of $cacheDir", it.toString(), Source.MAP) }
    }

    private class CountingSink : java.io.OutputStream() {
        var count = 0L
        override fun write(b: Int) { count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { count += len }
    }

    private fun mb(bytes: Long) = String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1_000_000.0)

    /** Whether [version] is at least [floor], comparing numeric parts; an unparsable one is not. */
    fun versionAtLeast(version: String, floor: String): Boolean {
        fun parts(v: String): List<Int>? = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: return null }
        val a = parts(version) ?: return false
        val b = parts(floor) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return true
    }

    /**
     * The settings [task] reads, which a host that reads its settings per module reads before asking:
     * the ones its blocks name, and every setting that closes a gap, read to tell whether it is already set.
     */
    val SETTINGS: List<SettingsCatalog.Entry<*>> = listOf(
        SettingsCatalog.recordSequentially, SettingsCatalog.narrowPlainRunners, SettingsCatalog.narrowDependencies,
        SettingsCatalog.narrowLineOnlyChanges, SettingsCatalog.testWrittenPathsUnread,
        SettingsCatalog.looseSourcesUnread,
        SettingsCatalog.secretNames, SettingsCatalog.environmentInclude,
        SettingsCatalog.systemPropertyIgnore, SettingsCatalog.stampedFiles, SettingsCatalog.notReadByTests,
        SettingsCatalog.alwaysRun,
    ) + SettingsCatalog.ENTRIES.filter { it.closes != null }

    /** What the task's configuration settled, read once configuration is finished. */
    data class TaskFacts(
        val taskPath: String,
        val captureTask: String,
        val scopeRefusal: ScopeOutcome.NotApplied?,
        /** The test JVM's Java language version, or null when the launcher could not say. */
        val testJava: Int?,
        /** [Audit.TaskFacts.PLATFORM], [Audit.TaskFacts.JUNIT4], `TestNG`, or another options type. */
        val framework: String?,
        /** Where in-JVM parallelism is enabled, from the run's own detector; null when it is not. */
        val parallelism: String?,
        /** The task's settings as its runs read them. */
        val settings: SettingValues,
        val scan: DoctorScan.Result?,
        val scanFailure: String?,
        /** The forcing-path origins of the change set's untracked paths, and how many tracked paths changed. */
        val forcing: ForcingPaths.Classified?,
        val trackedEdits: Int?,
        val forcingFailure: String?,
        val host: Host = Host.GRADLE,
        /** Whether `narrowPlainRunners` can leave out this task's plain JUnit 4 classes; Surefire's JUnit 4.7 provider cannot. */
        val judgesPlainRunners: Boolean = true,
        /** A run's own decline beyond [scopeRefusal], read from the configuration: its token and sentence. */
        val runDecline: Pair<String, String>? = null,
        /** Why in-JVM parallelism could not be read, when it could not. */
        val parallelismUnread: String? = null,
        /**
         * The `pathIgnore` declaration a selecting run of this task applies, built by the run's own
         * code; null when the host read none, then [pathIgnoreUnread] says why if it tried.
         */
        val pathIgnore: PathIgnore.Declaration? = null,
        val pathIgnoreUnread: String? = null,
        /** The paths the test task hands its test JVM; null when they could not be read. */
        val handed: Set<File>? = null,
        /** Which of the given paths a compiled class of the task names, as the run asks it; null keeps them all. */
        val namedInClasses: (Collection<String>) -> Set<String>? = { null },
        /** The test task's input files under the root beyond its classpath and test classes (Gradle only). */
        val taskInputs: List<String> = emptyList(),
        /** What `looseSourcesUnread` is judged by; null when the host read none or could not tell. */
        val looseSources: LooseSources? = null,
        /** The tracked class sources under no `src` ([DoctorGaps.Tracked.sources]). */
        val trackedSources: List<String> = emptyList(),
        /** Whether the task runs code in JVMs the agent cannot see. */
        val unobservedJvms: () -> Boolean = { false },
        /** One tracked path per directory of the checkout, root-relative; null when the host read none. */
        val trackedDirs: List<String>? = null,
        /** What the host's build model shows of a gap, by its token: each a line of evidence. */
        val hostEvidence: Map<String, List<String>> = emptyMap(),
        /** The test classes that look like they ask after a class or source file unopened; null when they could not be read. */
        val attributeQueries: () -> List<String>? = { emptyList() },
        /** The recent commits ([CommitWindow]); null when they were not read. */
        val window: CommitWindow.Window? = null,
        /** Each module's root-relative directory to its module path, the root's `""` among them. */
        val moduleDirs: Map<String, String> = emptyMap(),
        /** The module paths whose output is on the task's classpath; empty when that could not be told. */
        val presentModules: Set<String> = emptySet(),
        /** The first action of the test task no rule trusts, as a selecting run reads it (Gradle only). */
        val untrustedAction: String? = null,
        /** What the tasks before the tests get to read after a run asked them; null where it was not looked for (Gradle only). */
        val lateInputs: DoctorGaps.LateInputs? = null,
        /** Whether the tasks the test task depends on could not be found (Gradle only). */
        val tasksBeforeUnread: Boolean = false,
        /** The root-relative directories of the task's test sources, where an edited test class lies. */
        val testSourceDirs: List<String> = emptyList(),
        /** The base a selecting run diffs against and the paths changed since; null when they were not read. */
        val change: Pair<String, List<String>>? = null,
        /** The paths the task's map records its test JVMs read ([PathIgnore.recordedReads]); null when it does not say. */
        val mapReads: () -> List<String>? = { null },
        /** Why a test of the task's map runs whatever changed ([DoctorGaps.runsWhateverChanged]); null where none is known to. */
        val runsWhateverChanged: () -> String? = { null },
        /** The tracked resources of the task git wrote with `\r\n` here ([DoctorGaps.convertedText]); null when git could not say. */
        val convertedText: () -> List<String>? = { emptyList() },
        /** The build output the task's map records its tests reading by path ([ReadByPath.readsNow]); null when it does not say. */
        val buildOutputReads: () -> List<String>? = { emptyList() },
        /** The other names this machine gives a directory of the task's built classpath ([InnerDirectories.aliases]). */
        val innerAliases: () -> List<String> = { emptyList() },
        /** The variables the task's map records its tests read ([EnvironmentFingerprint.variableReads]); null when it does not say. */
        val variableReads: () -> List<String>? = { emptyList() },
        /** Whether the test classes are there to search for the names a path is kept by; on Maven the doctor compiles nothing. */
        val testsCompiled: Boolean = true,
        /** What the map's test JVMs were let into of the JDK's loading internals ([CoverageDecoder.jdkInternalsReached]); null when it does not say. */
        val jdkInternals: () -> List<String>? = { emptyList() },
        /** The names of the system properties the task passes its test JVM. */
        val systemProperties: Collection<String> = emptyList(),
        /** What tells whether the test JVM is handed the commit id ([CommitStamps]); null outside a git checkout. */
        val commitStamps: CommitStamps.Facts? = null,
        /** Whether the task has no test class, so that there is nothing to record or select. */
        val noTests: Boolean = false,
        /** The command that runs this task and so records it, where the build's usual test command may not (Gradle only). */
        val ownCommand: String? = null,
    ) {
        /** Whether a run declines this task, so that nothing is recorded or selected for it. */
        val declined: Boolean get() = scopeRefusal != null || runDecline != null
    }

    fun task(facts: TaskFacts, mapDir: File): Report {
        val findings = mutableListOf<Finding>()
        val recorded = Audit.TaskFacts.read(mapDir)
        // Nothing else about it is worth a line: no finding could change what it runs.
        if (facts.noTests) {
            findings += Finding(Token.NO_TESTS.token, Severity.INFO, "no test classes, so there is nothing to record or select")
            return Report(facts.taskPath, findings, emptyList(), emptyList())
        }
        findings += support(facts)
        findings += engines(facts)
        findings += natives(facts)
        findings += forcing(facts, mapDir)
        findings += recorded(facts, recorded)
        findings += map(facts, mapDir, recorded)
        findings += DoctorFeatures.task(facts)
        val gaps = DoctorGaps.task(facts)
        findings += gaps.notChecked
        val strict = "${strictLine(facts.host)} in ${strictPlace(facts.host)}".takeIf { strictCovers(gaps.closes).isNotEmpty() }
        return Report(facts.taskPath, findings, recommended(facts, findings), optIns(facts, findings, unreadWrites(facts, mapDir), looseSources(facts, mapDir)) + commitStamps(facts, mapDir), gaps.closes, strict, gaps.evidence)
    }

    /** The task's declines, framework and parallelism, worded by the audit's own blockers. */
    private fun support(facts: TaskFacts): List<Finding> = buildList {
        facts.testJava?.let { java ->
            add(
                if (java >= AGENT_JAVA_FLOOR) {
                    Finding(Token.TEST_JVM_JAVA.token, Severity.INFO, "the test JVM runs Java $java (the agent needs $AGENT_JAVA_FLOOR or later)")
                } else {
                    Finding(
                        Token.TEST_JVM_JAVA.token, Severity.BLOCKS,
                        "the test JVM runs Java $java, older than $AGENT_JAVA_FLOOR, which the agent needs",
                        "run the tests on Java $AGENT_JAVA_FLOOR or later (${facts.host.javaFrom})",
                    )
                },
            )
        } ?: add(notChecked("The test JVM's Java version", facts.host.javaUnread))
        val platform = facts.framework == Audit.TaskFacts.PLATFORM
        val plainNarrowed = facts.framework == Audit.TaskFacts.JUNIT4 && facts.judgesPlainRunners &&
            facts.settings[SettingsCatalog.narrowPlainRunners]
        // The run's own facts, as the audit reads them after a run, so its blockers word each one.
        val asRun = Audit.TaskFacts(
            framework = facts.framework,
            parallelism = facts.parallelism,
            plainNarrowed = if (plainNarrowed) true else null,
            parallelismOverride = if (platform && facts.settings[SettingsCatalog.recordSequentially] && facts.parallelism != null) "recordSequentially" else null,
        )
        val blockers = Audit.blockers(asRun, facts.scopeRefusal, maven = facts.host == Host.MAVEN).filter {
            it.token in STATIC_BLOCKERS || facts.scopeRefusal != null && it.token == Audit.BlockerKind.SCOPE_NOT_APPLIED.token
        }
        blockers.forEach { add(Finding(it.token, Severity.BLOCKS, it.detail, remedyFor(it.remedy))) }
        facts.runDecline?.let { (token, sentence) -> add(Finding(token, Severity.BLOCKS, sentence.removePrefix("$token: "))) }
        if (!facts.declined) {
            val own = facts.ownCommand?.let { ", whenever it runs (`$it`; `./gradlew test` may not run it)" }.orEmpty()
            add(Finding(Token.SUPPORTED.token, Severity.INFO, "yoriwake configures ${facts.taskPath}: it records and selects for it$own"))
        }
        facts.framework?.let {
            add(Finding(Token.FRAMEWORK.token, Severity.INFO, "framework: $it"))
        }
        when {
            facts.parallelism == null -> add(
                facts.parallelismUnread?.let { notChecked("In-JVM parallelism", it) }
                    ?: Finding(Token.PARALLELISM.token, Severity.INFO, "no in-JVM parallelism enabled"),
            )
            asRun.parallelismOverride != null -> add(
                Finding(
                    Token.PARALLELISM.token, Severity.INFO,
                    "in-JVM parallelism is enabled via ${facts.parallelism}; recordSequentially records the map one test at a time",
                ),
            )
        }
        if (plainNarrowed) {
            add(Finding(Token.FRAMEWORK.token, Severity.INFO, "narrowPlainRunners is on: selection leaves out whole plain JUnit 4 classes"))
        }
    }

    /** The blockers a static reading can establish, before any run. */
    private val STATIC_BLOCKERS: Set<String> =
        Audit.BlockerKind.entries.filter { it.declined }.map { it.token }.toSet() + setOf(
            Audit.BlockerKind.IN_JVM_PARALLELISM.token,
            Audit.BlockerKind.NOT_ON_JUNIT_PLATFORM.token,
            Audit.BlockerKind.FRAMEWORK_UNKNOWN.token,
        )

    /**
     * The audit's remedy without its routes through a setting that runs fewer tests: those are
     * offered only in the opt-ins block, with what they can skip before them, never as the fix for
     * a blocker. The safe routes the same remedy names stay.
     */
    private fun remedyFor(remedy: String?): String? {
        remedy ?: return null
        val narrowing = SettingsCatalog.ENTRIES.filter { it.narrowing }
        fun narrows(part: String) =
            narrowing.any { e -> e.property?.let { part.contains(it) } == true || e.extension?.let { part.contains("`$it") } == true }
        // The audit joins its routes as sentences, or as "...; or ..." alternatives.
        val parts = remedy.split(Regex("""(?<=\.)\s+|;\s+or\s+"""))
        val safe = parts.filterNot(::narrows)
        if (safe.size == parts.size) return remedy
        val pointer = "an opt-in lifts this at a cost; see \"Opt-ins that run fewer tests\""
        return if (safe.isEmpty()) pointer else (safe + "Or $pointer").joinToString(" ")
    }

    private fun engines(facts: TaskFacts): List<Finding> = buildList {
        val scan = facts.scan ?: return@buildList
        scan.engines.forEach { engine ->
            val id = KNOWN_ENGINES[engine]
            when {
                id == "kotest" -> add(
                    Finding(
                        Token.ENGINE_RUNS_EVERY_SPEC.token, Severity.WIDENS,
                        "JUnit Platform engine $engine (Kotest): known, and every Kotest spec runs under selection, " +
                            "since the engine runs its own spec list",
                    ),
                )
                id != null -> add(Finding(Token.ENGINE.token, Severity.INFO, "JUnit Platform engine $engine ($id): known"))
                else -> add(
                    Finding(
                        Token.ENGINE_UNKNOWN.token, Severity.WIDENS,
                        "JUnit Platform engine $engine: unknown, so a test JVM that runs it applies the wider rule " +
                            "to test-class edits",
                    ),
                )
            }
        }
    }

    private fun natives(facts: TaskFacts): List<Finding> = buildList {
        val scan = facts.scan ?: run {
            add(notChecked("The test runtime classpath", facts.scanFailure ?: "it could not be read"))
            return@buildList
        }
        scan.natives.groupBy { it.fileName to it.holder }.keys.forEach { key ->
            val native = scan.natives.first { (it.fileName to it.holder) == key }
            val name = "${native.fileName} in ${native.holder}"
            add(
                when (native.verdict.standing) {
                    ReviewedLibraries.Standing.REVIEWED ->
                        Finding(Token.NATIVE_REVIEWED.token, Severity.INFO, "native library $name: reviewed (${native.verdict.reason})")
                    ReviewedLibraries.Standing.LEFT_OFF -> Finding(
                        Token.NATIVE_LEFT_OFF.token, Severity.WIDENS,
                        "native library $name: reviewed and left off (${native.verdict.reason}); a test JVM that loads " +
                            "it may run every later test after any change",
                    )
                    ReviewedLibraries.Standing.UNCHECKED ->
                        notChecked("Whether native library $name is reviewed", "${native.verdict.reason}; the capture decides when it loads")
                    ReviewedLibraries.Standing.UNREVIEWED -> Finding(
                        Token.NATIVE_UNREVIEWED.token, Severity.WIDENS,
                        "native library $name: not reviewed (${native.verdict.reason}); a test JVM that loads it may " +
                            "run every later test after any change",
                    )
                },
            )
        }
        if (scan.unread.isNotEmpty()) {
            add(notChecked("${scan.unread.size} classpath entries", "not read (${scan.unread.take(3).joinToString()}${if (scan.unread.size > 3) ", ..." else ""})"))
        }
        add(
            Finding(
                Token.NATIVE_SCAN_LIMITS.token, Severity.INFO,
                "the classpath scan cannot see system libraries, or files a loader extracts from elsewhere; the " +
                    "capture records every native load it sees",
            ),
        )
    }

    /** The changed paths git does not track that would make a selecting run run everything now, with their origins. */
    private fun forcing(facts: TaskFacts, mapDir: File): List<Finding> = buildList {
        facts.forcingFailure?.let { add(notChecked("The change set", it)); return@buildList }
        val classified = facts.forcing?.let { it.without(leftOut(facts, mapDir, it.origins.keys)) } ?: return@buildList
        val elsewhere = classified.origins.keys.filterTo(mutableSetOf()) { elsewhere(facts, it) }
        val lines = ForcingPaths.lines(facts.taskPath, classified.without(elsewhere))
        lines.forEach { add(Finding(Token.FORCING_PATH.token, Severity.WIDENS, it)) }
        if (elsewhere.isNotEmpty()) {
            val explain = if (facts.host == Host.MAVEN) "mvn package -DskipTests yoriwake:explain" else ForcingPaths.explainTask(facts.taskPath)
            add(Finding(Token.FORCING_PATH.token, Severity.INFO, ForcingPaths.elsewhereLine(facts.taskPath, classified, elsewhere, explain)))
        }
        facts.trackedEdits?.takeIf { it > 0 }?.let {
            add(Finding(Token.TRACKED_EDITS.token, Severity.INFO, "$it tracked ${if (it == 1) "path differs" else "paths differ"} from the base"))
        }
    }

    /**
     * Whether [path] is of a module the task does not run with, which a selecting run may leave out: on Maven
     * only below its `src`, as [ClasspathScope] keeps every other file there. None where the modules it runs
     * with could not be told, or under `otherModulesStrict`.
     */
    private fun elsewhere(facts: TaskFacts, path: String): Boolean {
        if (facts.presentModules.isEmpty() || facts.settings[SettingsCatalog.otherModulesStrict]) return false
        val (dir, module) = ClasspathScope.ownerOf(path, facts.moduleDirs) ?: return false
        return module !in facts.presentModules && (facts.host != Host.MAVEN || path.startsWith("$dir/src/"))
    }

    /**
     * Which of [untracked], changed paths git does not track, a selecting run of this task leaves out as no
     * change: an IDE's own state, and what the build's settings leave out. None by a setting that could not be read.
     */
    private fun leftOut(facts: TaskFacts, mapDir: File, untracked: Set<String>): Set<String> {
        if (untracked.isEmpty()) return emptySet()
        val declared = NotRead.declared(facts.settings[SettingsCatalog.notReadByTests])
        // These two need nothing of what may not have been read.
        val unread = untracked.filterTo(mutableSetOf()) { NotRead.isIdeState(it) || declared(it) }
        val declaration = facts.pathIgnore?.takeIf { facts.pathIgnoreUnread == null && facts.testsCompiled } ?: return unread
        val asRun = if (facts.settings[SettingsCatalog.testWrittenPathsUnread]) declaration.withUntrackedUnread() else declaration
        val ignored = runCatching { ignored(facts, mapDir, facts.change?.second ?: untracked.toList(), asRun) }.getOrDefault(emptyList())
        return unread + ignored.map { it.path }.filter(untracked::contains)
    }

    /** What of the changed [paths] a selecting run of this task leaves out by [declaration], judged as the run judges it. */
    private fun ignored(facts: TaskFacts, mapDir: File, paths: List<String>, declaration: PathIgnore.Declaration): List<PathIgnore.Ignored> =
        PathIgnore.gated(
            PathIgnore.apply(
                paths, declaration, { facts.handed },
                // Without a base or a map's commit nothing is judged, so nothing is left out.
                judged = { candidates ->
                    val stamp = File(mapDir, AgentContract.CAPTURE_COMMIT_FILE).readText().trim()
                    facts.change?.let { (base, _) -> UntrackedUnread.judge(declaration.rootDir, mapDir, listOf(base, stamp), paths, candidates) }
                },
                namedInClasses = facts.namedInClasses,
            ),
            { PathIgnore.recordsEveryJvm(mapDir) },
            { facts.taskInputs },
        ).ignored

    /** A recorded fact that disagrees with the static reading: both printed, the run's trusted. */
    private fun recorded(facts: TaskFacts, recorded: Audit.TaskFacts): List<Finding> = buildList {
        if (recorded.framework != null && facts.framework != null && recorded.framework != facts.framework) {
            add(
                Finding(
                    Token.RECORDED_DIFFERS.token, Severity.INFO,
                    "the last run recorded framework ${recorded.framework}, where the configuration reads ${facts.framework}: " +
                        "the run's is what happened",
                    source = Source.RECORDED,
                ),
            )
        }
        // Only once a run recorded its facts: before that, the file is absent and says nothing.
        if (recorded.framework != null && recorded.parallelism != facts.parallelism) {
            add(
                Finding(
                    Token.RECORDED_DIFFERS.token, Severity.INFO,
                    "the last run recorded in-JVM parallelism ${recorded.parallelism?.let { "via $it" } ?: "off"}, where the " +
                        "configuration reads ${facts.parallelism?.let { "via $it" } ?: "off"}: the run's is what happened",
                    source = Source.RECORDED,
                ),
            )
        }
    }

    /** What the map adds once a recording run wrote one: the audit's own figures, read, not recomputed. */
    private fun map(facts: TaskFacts, mapDir: File, recorded: Audit.TaskFacts): List<Finding> = buildList {
        if (facts.declined) return@buildList
        if (!File(mapDir, AgentContract.COVERAGE_FILE).isFile) {
            // Classes there and none run (integration tests bound where there are none): another run changes nothing.
            if (recorded.noTests == true && facts.host == Host.MAVEN) {
                add(Finding(Token.NO_TESTS.token, Severity.INFO, "no tests ran here in the last build, so there is no map", source = Source.RECORDED))
                return@buildList
            }
            add(
                Finding(
                    Token.NO_MAP.token, Severity.INFO,
                    "no map yet: run ${facts.captureTask} once with the plugin applied, then run the doctor again for " +
                        "what widens selection and how wide a one-class change is",
                    source = Source.MAP,
                ),
            )
            return@buildList
        }
        val result = runCatching {
            Audit.audit(mapDir, facts.taskPath, facts.captureTask, Audit.DEFAULT_UNATTRIBUTABLE_CEILING, null, emptyList())
        }.getOrElse {
            add(notChecked("The map", it.toString(), Source.MAP))
            return@buildList
        }
        result.widening?.let { widening ->
            val lines = wideningLines(widening)
            if (widening.unavailable == Audit.Widening.Unavailable.NO_POSITIONS) {
                add(notChecked("What widens selection", "the map holds no record of which test JVM ran each test", Source.MAP))
            } else {
                val widens = widening.unavailable == null && widening.classes.isNotEmpty()
                add(
                    Finding(
                        Token.WIDENING.token, if (widens) Severity.WIDENS else Severity.INFO, lines.first(),
                        source = Source.MAP, details = lines.drop(1),
                    ),
                )
            }
        } ?: add(notChecked("What widens selection", result.headline, Source.MAP))
        result.distribution?.let { add(oneClassWidth(it)) }
            ?: add(notChecked("How wide a one-class change is", result.headline, Source.MAP))
        sharedJvms(mapDir)?.let(::add)
        GuessableDigests.finding(facts, mapDir)?.let(::add)
    }

    /** The audit's one-class distribution, and what can make a real change wider. */
    fun oneClassWidth(d: Audit.Distribution): Finding = Finding(
        Token.ONE_CLASS_WIDTH.token, Severity.INFO,
        "a change to one class reaches a median ${percent(d.medianShare)} of this suite (p90 ${percent(d.p90Share)}, " +
            "max ${percent(d.maxShare)}), from this map's recorded coverage, for a change to one class; a real " +
            "change set selects the union, and the byte rules (a changed compile-time constant, a copied inline " +
            "body) and the windows listed under what widens selection can widen it",
        source = Source.MAP,
        details = d.hubs.take(3).map { "${percent(it.share).padStart(6)}  ${it.className}" },
    )

    /** How many of the map's test JVMs were recorded shared: a count, with no verdict on isolating them. */
    private fun sharedJvms(mapDir: File): Finding? {
        val file = File(mapDir, AgentContract.JVM_MODE_FILE)
        if (!file.isFile) return notChecked("Which test JVMs were recorded shared", "the map has no ${AgentContract.JVM_MODE_FILE}", Source.MAP)
        val modes = runCatching { file.readLines().filter(String::isNotBlank).map { it.substringAfterLast('\t') } }
            .getOrElse { return notChecked("Which test JVMs were recorded shared", it.toString(), Source.MAP) }
        val shared = modes.count { it == AgentContract.MODE_SHARED }
        if (shared == 0) return null
        return Finding(
            Token.SHARED_JVMS.token, Severity.INFO,
            "$shared of ${modes.size} test JVMs of this map were recorded shared, where one class's first touch can " +
                "widen selection to the tests after it",
            "the table of the settings at the end of this output, or the replay's where one measured them, says what recording test " +
                "classes in their own JVM may change; see " +
                "$REFERENCE#recording-each-test-class-in-its-own-jvm",
            source = Source.MAP,
        )
    }

    /**
     * The changed files a selecting run of this task would leave out with `testWrittenPathsUnread` on,
     * by the run's own judgement; none where it is on already, or the map or git cannot say.
     */
    private fun unreadWrites(facts: TaskFacts, mapDir: File): List<String> = runCatching {
        val declaration = facts.pathIgnore
        val changed = facts.change?.second ?: return emptyList()
        if (facts.declined || declaration == null || facts.pathIgnoreUnread != null || facts.settings[SettingsCatalog.testWrittenPathsUnread]) {
            return emptyList()
        }
        val snapshot = WorkingTree.parse(File(mapDir, WorkingTree.SNAPSHOT_FILE).readText()) ?: return emptyList()
        // As a run takes them: the diff, and what moved since the capture.
        val paths = (changed + WorkingTree.moved(declaration.rootDir, snapshot, emptyList())).distinct()
        ignored(facts, mapDir, paths, declaration.withUntrackedUnread()).filter { it.default && it.entry == PathIgnore.UNTRACKED_UNREAD }.map { it.path }
    }.getOrDefault(emptyList())

    /**
     * The tracked files a selecting run of this task would leave out with `looseSourcesUnread` on, were
     * each changed, by the run's own judgement: the change in hand rarely holds a script edited once a
     * month. None where it is on already, or the map or git cannot say.
     */
    private fun looseSources(facts: TaskFacts, mapDir: File): List<String> = runCatching {
        val declaration = facts.pathIgnore ?: return emptyList()
        val sources = facts.looseSources ?: return emptyList()
        if (facts.declined || facts.pathIgnoreUnread != null || facts.settings[SettingsCatalog.looseSourcesUnread]) return emptyList()
        val candidates = facts.trackedSources.filter { sources.mayMatch(declaration.rootDir, it) }
        // Asked first: without it nothing is left out, and searching the classes for the names is the costly part.
        if (candidates.isEmpty() || !PathIgnore.recordsEveryJvm(mapDir)) return emptyList()
        PathIgnore.gated(
            PathIgnore.apply(
                candidates, declaration.withLooseSources(sources), { facts.handed },
                judged = { null },
                loose = { sources.judge(declaration.rootDir, emptyList(), it, mapDir) },
                namedInClasses = facts.namedInClasses,
            ),
            { true },
            { facts.taskInputs },
            facts.unobservedJvms,
        ).ignored.filter { it.default && it.entry == PathIgnore.LOOSE_SOURCE }.map { it.path }
    }.getOrDefault(emptyList())

    /** Settings that change which tests run on no build: never one the catalog marks narrowing. */
    private fun recommended(facts: TaskFacts, findings: List<Finding>): List<Finding> = buildList {
        if (findings.any { it.token == Token.SUPPORTED.token }) {
            add(
                Finding(
                    Token.ALWAYS_RUN.token, Severity.INFO,
                    "pin any test whose dependencies the map cannot see (state outside the JVM, a file a build step " +
                        "writes, an order dependence) so it is never skipped; the doctor has no evidence to name one",
                    line = facts.host.alwaysRunLine,
                ),
            )
        }
    }

    /**
     * The narrowing settings that apply to this task, from the catalog, each with what it can skip.
     * Bypass modes are never offered. [unreadWrites] are the files `testWrittenPathsUnread` would leave
     * out, [looseSources] those `looseSourcesUnread` would.
     */
    private fun optIns(facts: TaskFacts, findings: List<Finding>, unreadWrites: List<String>, looseSources: List<String>): List<Finding> {
        val blocked = findings.map { it.token }.toSet()
        val selects = !facts.declined
        val applies = mapOf(
            SettingNames.RECORD_SEQUENTIALLY to (selects && facts.framework == Audit.TaskFacts.PLATFORM &&
                Audit.BlockerKind.IN_JVM_PARALLELISM.token in blocked),
            SettingsCatalog.NARROW_PLAIN_RUNNERS to (selects && facts.judgesPlainRunners &&
                facts.framework == Audit.TaskFacts.JUNIT4 && !facts.settings[SettingsCatalog.narrowPlainRunners]),
            SettingNames.NARROW_DEPENDENCIES to (selects && !facts.settings[SettingsCatalog.narrowDependencies]),
            SettingNames.NARROW_LINE_ONLY_CHANGES to (selects && !facts.settings[SettingsCatalog.narrowLineOnlyChanges]),
            SettingNames.TEST_WRITTEN_PATHS_UNREAD to unreadWrites.isNotEmpty(),
            SettingNames.LOOSE_SOURCES_UNREAD to looseSources.isNotEmpty(),
        )
        return SettingsCatalog.ENTRIES
            .filter { it.narrowing && !it.bypass && it.property?.let { p -> applies[p] } == true }
            .map { entry ->
                Finding(
                    Token.OPT_IN.token, Severity.NARROWS,
                    "${entry.extension ?: entry.property} narrows: ${entry.cost}",
                    details = when (entry) {
                        SettingsCatalog.testWrittenPathsUnread -> unreadWrites
                        SettingsCatalog.looseSourcesUnread -> looseSources
                        else -> emptyList()
                    },
                    line = if (entry.extension != null && facts.host.extensionDsl) {
                        "yoriwake { ${entry.extension} = true }  (or ${facts.host.flag}${entry.property})"
                    } else {
                        "${facts.host.flag}${entry.property}"
                    },
                )
            }
    }

    /**
     * `systemPropertyIgnore` and `stampedFiles` where the build hands its tests the commit id: both
     * take a list, so each is offered with what it would hold here, and every name or path that leaves out.
     */
    private fun commitStamps(facts: TaskFacts, mapDir: File): List<Finding> {
        val stamps = facts.commitStamps?.takeUnless { facts.declined } ?: return emptyList()
        fun offer(setting: SettingsCatalog.Entry<List<String>>, element: String, there: List<String>, offer: CommitStamps.Offer?) = offer?.let {
            Finding(
                Token.OPT_IN.token, Severity.NARROWS, "${setting.name} narrows: ${setting.cost}",
                details = it.leftOut, line = CommitStamps.line(setting, element, it.values, there, facts.host),
            )
        }
        val ignored = facts.settings[SettingsCatalog.systemPropertyIgnore]
        val stamped = facts.settings[SettingsCatalog.stampedFiles]
        return listOfNotNull(
            offer(SettingsCatalog.systemPropertyIgnore, "property", ignored, CommitStamps.properties(stamps, ignored, EnvironmentFingerprint.knownPropertyReads(mapDir))),
            offer(SettingsCatalog.stampedFiles, "path", stamped, CommitStamps.files(stamps, stamped, facts.mapReads)),
        )
    }
}
