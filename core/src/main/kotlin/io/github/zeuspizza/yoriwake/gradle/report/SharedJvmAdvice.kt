package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.Rule
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.IsolatedPick
import java.io.File
import java.util.EnumSet

/**
 * Tells a user in plain words that most tests ran only because they share a test JVM with the
 * change, and which setting of their build tool may narrow that. A report: it decides nothing.
 */
internal object SharedJvmAdvice {

    /** Of [discovered] tests, [ran] ran, [shared] of them only because their JVM had met the change. */
    class Counts(val shared: Int, val ran: Int, val discovered: Int)

    /** Fewer such tests than this are a suite too small to pay for a longer recording. */
    private const val FEWEST = 50

    /** One in this many of the tests discovered: below it, selection already skips most of the suite. */
    private const val ONE_IN = 4

    /** Under this much test time a test left out saves less than the build tool's own start. */
    val leastSeconds: Double get() = System.getProperty(LEAST_SECONDS_PROPERTY)?.toDoubleOrNull() ?: 30.0

    /** For the functional suites, whose fixtures' tests take no such time. */
    const val LEAST_SECONDS_PROPERTY = "yoriwake.internal.leastTestSeconds"

    /** The least drop in the share of tests run for which a longer recording is worth naming. */
    private const val LEAST_GAIN = 1.0 / ONE_IN

    /**
     * Whether the share of tests that runs falls clearly from [now] to [then]: when so for the lower end
     * of what a setting that records test classes alone would run, that setting may be worth trying.
     */
    fun clearlyFewer(now: Double, then: Double): Boolean = now - then >= LEAST_GAIN - 1e-9

    private const val EXPLAINED = "${Doctor.REFERENCE}#recording-each-test-class-in-its-own-jvm"
    private const val FAILS_ALONE = "${Doctor.REFERENCE}#when-a-test-fails-only-in-its-own-jvm"

    /**
     * The rules by which a test runs because its JVM had met the change. Not those by which it runs
     * because yoriwake could not tell what its JVM met: such a test may share nothing with the change.
     */
    private val MET_THE_CHANGE = EnumSet.of(
        Rule.SHARES_JVM_CHANGED_CLASS, Rule.SHARES_JVM_CHANGED_BYTES, Rule.SHARES_JVM_MOVED_CLASSPATH_FILE,
        Rule.SHARES_JVM_IGNORED_PATH, Rule.SHARES_JVM_CHANGED_JAR, Rule.SHARES_JVM_LINES_OBSERVED,
    ).mapTo(HashSet()) { it.token() }

    /** Whether a test decided `shares-jvm-with-change` under [rules], comma-separated tokens, met the change. */
    fun metTheChange(rules: String): Boolean = rules.split(',').any(MET_THE_CHANGE::contains)

    /** What [decision] would run, [ids] being the tests its map records; null when it would run everything or named no rule. */
    fun countsOf(decision: Selector.Decision, ids: Collection<String>): Counts? {
        val rules = decision.rules()
        if (decision.isFullRun || rules == null) return null
        val shared = ids.count {
            decision.reasonFor(it) == Selector.Decision.Reason.SHARES_JVM_WITH_CHANGE &&
                metTheChange(rules.tokensFor(it, Verdict.SHARES_JVM_WITH_CHANGE))
        }
        return Counts(shared, ran = decision.selectedCount(), discovered = decision.knownTests())
    }

    /**
     * The line for the task or execution [name], or null when it would not help: these tests are not
     * most of what ran, or too few, or the map in [mapDir] is recorded with test classes alone, or
     * under a budget, already, or cannot be read. [wouldRun] words it for a run explained and not made.
     */
    fun line(name: String, counts: Counts?, mapDir: File, host: Doctor.Host, wouldRun: Boolean = false): String? =
        if (counts == null) null else runCatching { advise(name, counts, mapDir, host, wouldRun) }.getOrNull()

    private fun advise(name: String, counts: Counts, mapDir: File, host: Doctor.Host, wouldRun: Boolean): String? {
        // The counts first: a run they rule out reads no file of the map.
        if (counts.shared < FEWEST || counts.shared * 2 <= counts.ran || counts.shared * ONE_IN < counts.discovered) return null
        if (recordedApart(mapDir) || !classesShareAJvm(mapDir)) return null
        // Each whole, as the reference quotes the line.
        val these = if (wouldRun) "${counts.shared} of the ${counts.ran} tests that would run were not seen to use the code you changed. "
        else "${counts.shared} of the ${counts.ran} tests that ran were not seen to use the code you changed. "
        val setting = when (host) {
            Doctor.Host.GRADLE -> "${SettingNames.ISOLATED_CAPTURE_BUDGET}=2x"
            // A budget has no effect on Maven.
            Doctor.Host.MAVEN -> SettingNames.ISOLATED_CAPTURE
        }
        val cost = if (host == Doctor.Host.GRADLE) "longer" else "several times longer"
        return "[yoriwake] $name: ${these}They share a Java process (a test JVM) with it, so it may still affect them. " +
            "You may be able to skip more of them: add ${host.flag}$setting to the test run that records, the one without " +
            "${host.flag}${SettingNames.SELECT}. That run then takes $cost. Why, and what it costs: $EXPLAINED"
    }

    /**
     * Why [counts]'s tests that share a test JVM with the change would run, for a run that observes and has
     * no [line]. One whose tests take so few [seconds] that no setting would pay is told that this is usual.
     */
    fun why(counts: Counts, seconds: Double): String {
        val these = if (counts.shared == 1) "${if (counts.ran == 1) "It" else "1 of them"} was not seen to use the code you changed. It shares a Java process (a " +
            "test JVM) with it, so it may still be affected."
        else "${counts.shared} of them were not seen to use the code you changed. They share a Java process (a test JVM) " +
            "with it, so it may still affect them."
        val next = if (seconds < leastSeconds) " This is usual in a small suite, where there is little time to save: you need not change anything."
        else ""
        return "$these$next More: $EXPLAINED"
    }

    /** How many classes [failedAlone] names. */
    private const val NAMED = 5

    /**
     * The line for the task or execution [name] whose recording gave test classes a JVM of their own,
     * and in which some of them failed there; null when none did. Such a class may need what others
     * leave behind, or be failing anyway, and only a run without the setting tells: the class run by
     * itself is alone again. [picked] are the classes a budget gave one, null under `isolatedCapture`,
     * which gives it to each. [budgetBeside] says that a budget is set as well, [includedBuild] that
     * the task is an included build's, whose path means another task where the build was started.
     */
    fun failedAlone(
        name: String, outcomes: Outcomes, picked: Set<String>?, host: Doctor.Host, budgetBeside: Boolean = false, includedBuild: Boolean = false,
    ): String? {
        fun classesOf(ids: Collection<String>) = ids.mapNotNullTo(sortedSetOf(), IsolatedPick::classOf)
        // A test that was cut off with its JVM says nothing of the order.
        val failed = classesOf(outcomes.failures.filter { it.alone && it.finished }.map { it.id })
            .filter { picked == null || it in picked }
        // The only class there is runs after no other, whatever the setting; a run stopped early may not have reached the rest.
        val ran = classesOf(outcomes.tests + outcomes.failures.map { it.id })
        if (failed.isEmpty() || ran.size < 2 && outcomes.incomplete.none { it.kind == Outcomes.STOPPED_EARLY }) return null
        val setting = if (picked == null) SettingNames.ISOLATED_CAPTURE else SettingNames.ISOLATED_CAPTURE_BUDGET
        val flags = listOfNotNull(
            "${host.flag}${SettingNames.ISOLATED_CAPTURE}=false".takeIf { picked == null },
            "${host.flag}${SettingNames.ISOLATED_CAPTURE_BUDGET}=1x".takeIf { picked != null || budgetBeside },
            // A properties file may turn it on, and the class that is needed could then be skipped.
            "${host.flag}${SettingNames.SELECT}=false",
        ).joinToString(" ")
        val command = if (host == Doctor.Host.GRADLE) "./gradlew $name --rerun $flags" else "mvn verify $flags"
        val where = if (includedBuild) ", in the directory of the included build they belong to" else ""
        val names = failed.take(NAMED).joinToString() + if (failed.size > NAMED) " and ${failed.size - NAMED} more" else ""
        val explained = if (failed.size == 1) {
            "$names failed in a Java process (a test JVM) of its own, as the setting $setting asks for. Without the setting, other test classes " +
                "can run first in the same process, and this one may need something they leave behind, such as a static field or a " +
                "system property. Or it may simply be broken. "
        } else {
            "${failed.size} test classes failed, each in a Java process (a test JVM) of its own, as the setting $setting asks for: $names. " +
                "Without the setting, other test classes can run first in the same process, and these may need something they leave behind, " +
                "such as a static field or a system property. Or they may simply be broken. "
        }
        val then = if (failed.size == 1) {
            "If it fails there too, the setting is not the reason. If it passes, it probably needs the other tests: leave the setting off until you have fixed it. "
        } else {
            "Those that fail there too are not failing because of the setting. Those that pass probably need the other tests: leave the setting off until you have fixed them. "
        }
        return "[yoriwake] $name: ${explained}To find out, run all the tests without the setting$where: $command. ${then}More: $FAILS_ALONE"
    }

    /** Whether the map holds a test class recorded alone, or was recorded under a budget that found none to pick. */
    fun recordedApart(mapDir: File): Boolean =
        CoverageDecoder.captureMode(mapDir) != AgentContract.MODE_SHARED ||
            (IsolatedPick.Stamp.read(File(mapDir, IsolatedPick.STAMP_FILE))?.budget ?: 1.0) > 1.0

    /** Whether a test JVM of the map ran two test classes: one that ran a single class has nothing to separate. */
    private fun classesShareAJvm(mapDir: File): Boolean {
        val first = HashMap<String, String>()
        return File(mapDir, AgentContract.POSITIONS_FILE).takeIf(File::isFile)?.useLines { lines ->
            lines.filter(String::isNotBlank).map(Tsv::split).filter { it.size >= 3 }.any { row ->
                val owner = IsolatedPick.classOf(row[2]) ?: return@any false
                first.putIfAbsent(row[0], owner).let { it != null && it != owner }
            }
        } == true
    }
}
