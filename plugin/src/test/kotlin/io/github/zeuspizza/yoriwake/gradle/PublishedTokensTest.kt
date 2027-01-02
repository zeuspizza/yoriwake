package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.AbsenceCheck
import io.github.zeuspizza.yoriwake.agent.select.Rule
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.capture.WorktreeMaps
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.change.DigestSilence
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.change.INLINE_REFUSAL_KEY
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.CarriedCoverage
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.wiring.FilterVerdict
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every refusal, reason, verdict, decline and origin token that can reach `explain.json`, `audit.json`,
 * `decisions.tsv`, `coverage.tsv`, `task-facts`, `jvm-mode.tsv` or the console, pinned byte for byte. Scripts and people match on
 * these spellings, so a rename is a breaking change even when every other test stays green.
 *
 * One `category<TAB>token` per line: the same spelling can mean different things in two outputs.
 * docs/contract.md publishes the same list, and is checked against it both ways.
 */
class PublishedTokensTest {

    private fun produced(): List<String> = buildList {
        fun add(category: String, tokens: Iterable<String>) = tokens.forEach { add("$category\t$it") }

        add("full-run-kind", Selector.Decision.FullRunKind.values().map { it.token() })
        add("uncovered-check", AbsenceCheck.values().map { it.token() })
        add("row-verdict", Verdict.values().map { it.inclusionToken() }.distinct())
        add("row-reason", Verdict.values().map { it.reasonToken() })
        add(
            "row-rule",
            Rule.values().map { it.token() } + listOf(AgentContract.RULE_NONE, AgentContract.RULE_UNKNOWN),
        )
        add(
            "rules-basis",
            listOf(
                AgentContract.RULES_COMPLETE, AgentContract.RULES_FROM_REFUSED_INPUTS,
                AgentContract.RULES_NO_CHANGE_SET, AgentContract.RULES_NO_MAP, AgentContract.RULES_FAILED,
            ),
        )
        add("console-tally", Selector.Decision.Reason.values().map { it.token() } + AgentContract.RULE_ENGINE_RUNS_EVERYTHING + AgentContract.RULE_CLASS_RUNS_WHOLE + AgentContract.RULE_DEPENDED_ON)
        add(
            "run-outcome",
            listOf(
                AgentContract.RUN_NARROWED, AgentContract.RUN_FULL, AgentContract.RUN_NOT_REQUESTED,
                AgentContract.RUN_NOT_DECIDED, AgentContract.RUN_COMPLEMENTED,
            ),
        )
        add("run-status-kind", io.github.zeuspizza.yoriwake.gradle.report.RunStatus.Kind.entries.map { it.token })
        add("run-status-reason", io.github.zeuspizza.yoriwake.gradle.report.RunStatus.Reason.entries.map { it.token })
        add(
            "plain-filter",
            listOf(AgentContract.PLAIN_FILTER_HOOKED, AgentContract.PLAIN_FILTER_UNHOOKED, AgentContract.PLAIN_FILTER_UNSUPPORTED),
        )
        add(
            "class-runs-whole",
            listOf(
                AgentContract.CLASS_RUNS_WHOLE_JUNIT4_RUNNER, AgentContract.CLASS_RUNS_WHOLE_JUNIT4_SHAPE,
                AgentContract.CLASS_RUNS_WHOLE_JUNIT4_NOT_FILTERABLE,
            ),
        )
        add("carry-refusal", CarriedCoverage.Refusal.entries.map { it.token })
        add("carry-left-out", CarriedCoverage.LeftOut.entries.map { it.token } + CarriedCoverage.CLASS_NOT_MATCHED + CarriedCoverage.NOT_INSTRUMENTED + CarriedCoverage.NOT_RECORDED)
        add(
            "left-out-name",
            listOf(
                AgentContract.LEFT_OUT_NAMED, AgentContract.LEFT_OUT_TEMPLATE, AgentContract.LEFT_OUT_UNNAMED, AgentContract.LEFT_OUT_NOT_REPORTED,
            ),
        )
        add("refusal-kind", RefusalKind.entries.map { it.token })
        add("decline-kind", ScopeOutcome.NotApplied.Kind.entries.map { it.token })
        add("audit-blocker", Audit.BlockerKind.entries.map { it.token })
        add("audit-state", Audit.State.entries.map { it.token })
        add("digest-silence", DigestSilence.entries.map { it.token })
        add("doctor-finding", Doctor.Token.entries.map { it.token })
        add("doctor-severity", Doctor.Severity.entries.map { it.token })
        add("doctor-source", Doctor.Source.entries.map { it.token })
        add("doctor-gap", SettingsCatalog.ENTRIES.mapNotNull { it.closes?.token })
        add("doctor-replay-state", io.github.zeuspizza.yoriwake.gradle.report.DoctorReplay.State.entries.map { it.token })
        add("settings-basis", io.github.zeuspizza.yoriwake.gradle.report.SettingsTable.Basis.entries.map { it.token })
        add("settings-can-skip", io.github.zeuspizza.yoriwake.gradle.report.SettingsTable.CanSkip.entries.map { it.token })
        add("trial-state", io.github.zeuspizza.yoriwake.gradle.report.TrialReport.State.entries.map { it.token })
        add("trial-reason", io.github.zeuspizza.yoriwake.gradle.report.TrialReport.Reason.entries.map { it.token })
        add("line-only-kept", io.github.zeuspizza.yoriwake.gradle.change.LineOnlyKept.entries.map { it.token })
        add("forcing-path-origin", ForcingPaths.Origin.entries.map { it.token })
        add("path-ignore-protection", PathIgnore.Protection.entries.map { it.token })
        add("path-ignore-evidence", PathIgnore.Evidence.entries.map { it.token })
        add("fetch-outcome", WorktreeMaps.Result.entries.map { it.token })
        add("filter-verdict", listOf(FilterVerdict.UNFILTERED, FilterVerdict.FILTERED))
        add("framework", listOf(Audit.TaskFacts.PLATFORM))
        add("refusals-key", listOf(INLINE_REFUSAL_KEY))
        add(
            "map-outcome",
            listOf(
                AgentContract.OUTCOME_SUCCESSFUL, AgentContract.OUTCOME_NOT_A_TEST, AgentContract.OUTCOME_UNKNOWN,
                AgentContract.OUTCOME_SKIPPED, AgentContract.OUTCOME_FLAKY,
            ),
        )
        add(
            "test-order",
            listOf(
                AgentContract.ORDER_FAIL_FAST, AgentContract.ORDER_OFF_RECORDING, AgentContract.ORDER_OFF_RUNS_EVERYTHING,
                AgentContract.ORDER_OFF_BUILD_ORDER, AgentContract.ORDER_OFF_NESTED_STRICT, AgentContract.ORDER_OFF_LISTENERS_OFF,
                AgentContract.ORDER_OFF_NO_JUPITER, AgentContract.ORDER_OFF_FAILED,
            ),
        )
        add(
            "capture-mode",
            listOf(AgentContract.MODE_ISOLATED, AgentContract.MODE_SHARED, CoverageDecoder.MIXED_MODES),
        )
    }

    private fun golden(): List<String> =
        checkNotNull(javaClass.getResourceAsStream("/golden/tokens.txt")) { "no golden tokens" }
            .use { it.readBytes().toString(Charsets.UTF_8) }
            .lines().filter(String::isNotEmpty)

    private val contract = File("../docs/contract.md").let { if (it.isFile) it else File("docs/contract.md") }

    /** The `category<TAB>token` pairs of the contract's Published tokens table. */
    private fun documented(): List<String> {
        assertTrue(contract.isFile, "contract not found at ${contract.absolutePath}")
        val lines = contract.readLines().dropWhile { it != "## Published tokens" }
        val rows = lines.dropWhile { !it.startsWith("| Category |") }.drop(2).takeWhile { it.startsWith("|") }
        assertTrue(rows.isNotEmpty(), "${contract.name} has no Published tokens table")
        return rows.flatMap { row ->
            val cells = row.trim().removePrefix("|").split("|").map(String::trim)
            Regex("`([^`]+)`").findAll(cells[1]).map { "${cells[0]}\t${it.groupValues[1]}" }.toList()
        }
    }

    @Test
    fun `every published token is spelled exactly as the golden list`() {
        val golden = golden()
        val produced = produced()
        assertEquals(produced.size, produced.toSet().size, "a token is produced twice in one category")
        assertEquals(golden, produced.sorted())
    }

    @Test
    fun `the contract lists every published token`() {
        val missing = golden() - documented().toSet()
        assertTrue(missing.isEmpty(), "${contract.name} does not list published tokens: $missing")
    }

    @Test
    fun `the contract lists no other token`() {
        val extra = documented() - golden().toSet()
        assertTrue(extra.isEmpty(), "${contract.name} lists tokens the golden list does not have: $extra")
    }

    @Test
    fun `the contract states the doctor payload's version`() {
        val stated = Regex("""the doctor payload version: (\d+)\.""").find(contract.readText())?.groupValues?.get(1)
        assertEquals(Doctor.PAYLOAD_VERSION.toString(), stated)
    }
}
