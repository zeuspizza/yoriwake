package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.capture.CaptureDecision
import io.github.zeuspizza.yoriwake.gradle.change.Established
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.change.InlineWidening
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.ScopedChange
import java.io.File

// The explain.json writer, apart from the decision it records.

/**
 * The decision `yoriwakeExplain` prints, as a file an agent can read instead of grepping the log.
 * Hand-rolled JSON: the plugin ships inside a foreign build and adds no dependency for it.
 */
internal fun writeExplanation(
    mapDir: File,
    taskPath: String,
    base: String,
    scoped: ScopedChange,
    established: Established,
    decision: io.github.zeuspizza.yoriwake.agent.select.Selector.Decision,
    /** The inline widening's decision states, as data rather than log prose. */
    widening: InlineWidening = InlineWidening.widened(emptyList(), emptySet()),
    capture: CaptureDecision? = null,
    forcing: ForcingPaths.Classified = ForcingPaths.Classified.NONE,
    /** What was checked out, written only when `fullRunBranches` is set. */
    branch: String? = null,
    /** What the map says about each path `pathIgnore` left out. */
    ignoredEvidence: Map<String, PathIgnore.Evidence> = emptyMap(),
    /** Why the last run's test JVM captured nothing over in-JVM parallelism, or null. */
    parallelismUnconfirmed: String? = null,
    /** The mode the explanation decided under, as `-Pyoriwake.mode` spells it. */
    mode: String = io.github.zeuspizza.yoriwake.agent.select.Strictness.SAFE.token(),
    /** Each test the safe rule runs and [mode] leaves out, with its rule line, from [loosenedTests]. */
    loosened: List<Pair<String, String>> = emptyList(),
    /** Each selected test with the changed classes behind its coverage rules, from [reachedByTests]. */
    reachedBy: List<Pair<String, List<String>>> = emptyList(),
    /** The task's `dependsOn` globs, as written, that match no file. */
    unmatchedEntries: List<String> = emptyList(),
    /** The last test run's depends-on tags that match no file. */
    unmatchedTags: List<UnmatchedDeclarations.Tag> = emptyList(),
) {
    val known = decision.knownTests()
    val selected = if (decision.isFullRun) known else decision.selectedCount()
    val json = buildString {
        append("{\n")
        append("""  "version": 1,""").append('\n')
        append("""  "task": ${Json.string(taskPath)},""").append('\n')
        append("""  "base": ${Json.string(base)},""").append('\n')
        append("""  "fullRun": ${decision.isFullRun},""").append('\n')
        append("""  "reason": ${Json.string(decision.fullRunReason())},""")
            .append('\n')
        // The same fact as `reason`, as a token.
        append("""  "fullRunKind": """)
            .append(Json.string(decision.fullRunKind()?.token()))
            .append(',').append('\n')
        append("""  "mode": ${Json.string(mode)},""").append('\n')
        append("""  "known": $known,""").append('\n')
        append("""  "selected": $selected,""").append('\n')
        append("""  "changedClasses": ${scoped.change.classPrefixes.size},""").append('\n')
        append("""  "unmappablePaths": ${scoped.change.unmappablePaths.size},""").append('\n')
        // The paths, not only how many: a build script and a README force for the same reason
        // but are not the same risk. Bounded, because a change set can be thousands long.
        append("""  "unmappablePathsSample": """)
        append(Json.strings(scoped.change.unmappablePaths.sorted().take(UNMAPPABLE_SAMPLE)))
        append(",").append('\n')
        // The paths that force, each with where it came from: null for one HEAD tracks, or when
        // git could not say.
        append("""  "forcingPathOrigins": [""")
        append(
            scoped.change.unmappablePaths.sorted().take(UNMAPPABLE_SAMPLE)
                .joinToString(", ") { path ->
                    """{ "path": ${Json.string(path)}, "origin": ${Json.string(forcing.origins[path]?.token)} }"""
                }
        )
        append("],").append('\n')
        append("""  "offClasspath": ${scoped.dropped},""").append('\n')
        // Every path, not a sample: a wrong declaration is found by reading this list.
        append("""  "ignoredPaths": [""")
        append(
            scoped.ignore.ignored.joinToString(", ") { (path, entry, default) ->
                """{ "path": ${Json.string(path)}, "entry": ${Json.string(entry)}, "evidence": ${Json.string(ignoredEvidence[path]?.token)}${defaultField(default)} }"""
            }
        )
        append("],").append('\n')
        append("""  "notIgnored": [""")
        append(
            scoped.ignore.notIgnored.joinToString(", ") { (path, entry, protection, default) ->
                """{ "path": ${Json.string(path)}, "entry": ${Json.string(entry)}, "protection": ${Json.string(protection.token)}${defaultField(default)} }"""
            }
        )
        append("],").append('\n')
        append("""  "provablyUntested": ${established.provable.size},""").append('\n')
        append("""  "ownTestClasses": ${established.testClasses.size},""").append('\n')
        append("""  "inlineScanExhausted": ${widening.scanExhausted},""").append('\n')
        append("""  "refusalKind": """)
            .append(Json.string(widening.refusalKind?.token))
            .append(',').append('\n')
        append("""  "refusalDetail": """)
            .append(Json.string(widening.refusalDetail))
            .append(',').append('\n')
        branch?.let { append("""  "branch": ${Json.string(it)},""").append('\n') }
        append("""  "parallelismUnconfirmed": ${Json.string(parallelismUnconfirmed)},""").append('\n')
        append("""  "capture": ${capture?.capture ?: false},""").append('\n')
        append("""  "mapCurrent": ${capture?.mapCurrent ?: false},""").append('\n')
        append("""  "captureReason": ${Json.string(capture?.reason)},""")
            .append('\n')
        append("""  "inliners": """).append(Json.strings(widening.inliners.sorted())).append(",\n")
        // Only with `narrowLineOnlyChanges` on, so a run without it explains what it did.
        widening.lines?.let { lines ->
            append("""  "linesOnly": """).append(Json.strings(lines.classes.toList())).append(",\n")
            append("""  "linesOnlyPaths": """).append(Json.strings(lines.paths.sorted())).append(",\n")
            append("""  "keptChanged": [""")
            append(
                lines.kept.entries.sortedBy { it.key }.joinToString(", ") { (path, why) ->
                    """{ "path": ${Json.string(path)}, "reason": ${Json.string(why.kind.token)}, "detail": ${Json.string(why.detail)} }"""
                }
            )
            append("],\n")
        }
        // The bytes comparison. `digestOn` false means the rest describe a comparison that did not
        // run; `digestAdded` beside the sample shows when the sample was cut short.
        append("""  "digestOn": ${widening.digest != null},""").append('\n')
        append("""  "digestSilence": """)
            .append(Json.string(widening.digest?.silence))
            .append(',').append('\n')
        append("""  "digestSilenceDetail": """)
            .append(Json.string(widening.digest?.detail))
            .append(',').append('\n')
        append("""  "digestAdded": ${widening.digest?.added?.size ?: 0},""").append('\n')
        append("""  "digestConsidered": ${widening.digest?.considered ?: 0},""").append('\n')
        append("""  "digestDigested": ${widening.digest?.digested ?: 0},""").append('\n')
        append("""  "digestUnreadable": ${widening.digest?.unreadable ?: 0},""").append('\n')
        append("""  "digestRecorded": ${widening.digest?.recorded ?: 0},""").append('\n')
        // True when the digest read bytes no compile task of this invocation produced.
        append("""  "digestBytesStale": ${widening.digest?.bytesAreFresh == false},""").append('\n')
        append("""  "digestAddedSample": """)
        append(Json.strings(widening.digest?.added.orEmpty().sorted().take(UNMAPPABLE_SAMPLE)))
        append(",").append('\n')
        append("""  "loosened": [""")
        append(loosened.joinToString(", ") { (test, rules) -> """{ "test": ${Json.string(test)}, "rules": ${Json.string(rules)} }""" })
        append("],").append('\n')
        append("""  "reachedBy": [""")
        append(reachedBy.joinToString(", ") { (test, classes) -> """{ "test": ${Json.string(test)}, "classes": ${Json.strings(classes)} }""" })
        append("],").append('\n')
        append("""  "unmatchedDeclarations": [""")
        append(
            (unmatchedEntries.map { """{ "kind": "dependsOn", "glob": ${Json.string(it)} }""" } +
                unmatchedTags.map {
                    """{ "kind": "tag", "glob": ${Json.string(it.glob)}, "testClass": ${Json.string(it.classes.first())}, "testClasses": ${it.classes.size} }"""
                }).joinToString(", ")
        )
        append("],").append('\n')
        append("""  "uncovered": [""")
        append(
            decision.uncovered().entries.joinToString(", ") { (name, check) ->
                """{ "class": ${Json.string(name)}, "check": ${Json.string(check.token())} }"""
            }
        )
        append("],").append('\n')
        append("""  "refusals": [""").append('\n')
        append(
            established.refusals.entries.sortedBy { it.key }.joinToString(",\n") { (prefix, reason) ->
                """    { "class": ${Json.string(prefix)}, "reason": ${Json.string(reason)} }"""
            }
        )
        append('\n').append("  ]\n").append("}\n")
    }
    runCatching { File(mapDir, EXPLANATION_FILE).also { it.parentFile.mkdirs() }.writeText(json) }
}

/**
 * The tests of [map] that [safe] runs and [decision] leaves out, each with the rule line [rules]
 * gives it, sorted; empty for a full run.
 */
internal fun loosenedTests(
    map: io.github.zeuspizza.yoriwake.agent.select.MapReader.Result,
    safe: io.github.zeuspizza.yoriwake.agent.select.Selector.Decision,
    decision: io.github.zeuspizza.yoriwake.agent.select.Selector.Decision,
    rules: io.github.zeuspizza.yoriwake.agent.select.Rules,
): List<Pair<String, String>> {
    if (decision.isFullRun) return emptyList()
    return testIdsOf(map)
        .filter { safe.includes(it) && !decision.includes(it) }
        .map { it to rules.tokensFor(it, io.github.zeuspizza.yoriwake.agent.select.Verdict.LOOSENED) }
}

/**
 * Each test of [map] that [decision] selects by a coverage rule, sorted, with the changed classes
 * behind it, widest first over the selected tests; empty for a full run, or when the names could
 * not be computed.
 */
internal fun reachedByTests(
    map: io.github.zeuspizza.yoriwake.agent.select.MapReader.Result,
    decision: io.github.zeuspizza.yoriwake.agent.select.Selector.Decision,
): List<Pair<String, List<String>>> {
    if (decision.isFullRun) return emptyList()
    val rules = decision.rules() ?: return emptyList()
    val selected = testIdsOf(map).filter { decision.includes(it) }
    return runCatching { rules.widestFirst(selected, selected).map { (test, classes) -> test to classes } }
        .getOrDefault(emptyList())
}

/** The map's test ids, sorted: its records of whole-JVM and class-scoped coverage left out. */
internal fun testIdsOf(map: io.github.zeuspizza.yoriwake.agent.select.MapReader.Result): List<String> =
    map.entries().map { it.testId() }
        .filter {
            it != io.github.zeuspizza.yoriwake.agent.contract.AgentContract.UNATTRIBUTED_RECORD_ID &&
                !it.startsWith(io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CLASS_SCOPED_RECORD_PREFIX)
        }
        .distinct().sorted()

/** Where `yoriwakeExplain` writes the decision for a machine to read. */
internal const val EXPLANATION_FILE = "explain.json"

/** How many unmappable paths an explanation lists before it stops. A sample, and it says so. */
internal const val UNMAPPABLE_SAMPLE = 40

internal fun writeUnanswered(
    mapDir: File,
    taskPath: String,
    base: String,
    kind: io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind,
    reason: String,
    /** The daemon's own finer token, in the same vocabulary the run channel carries. */
    refusalKind: String? = null,
    /** What was checked out, written only when `fullRunBranches` is set. */
    branch: String? = null,
) {
    val json = buildString {
        append("{\n")
        append("""  "version": 1,""").append('\n')
        append("""  "task": ${Json.string(taskPath)},""").append('\n')
        append("""  "base": ${Json.string(base)},""").append('\n')
        append("""  "fullRun": true,""").append('\n')
        append("""  "reason": ${Json.string(reason)},""").append('\n')
        append("""  "fullRunKind": ${Json.string(kind.token())},""").append('\n')
        append("""  "known": 0,""").append('\n')
        append("""  "selected": 0,""").append('\n')
        append("""  "changedClasses": 0,""").append('\n')
        append("""  "unmappablePaths": 0,""").append('\n')
        append("""  "unmappablePathsSample": [],""").append('\n')
        append("""  "forcingPathOrigins": [],""").append('\n')
        append("""  "offClasspath": 0,""").append('\n')
        append("""  "ignoredPaths": [],""").append('\n')
        append("""  "notIgnored": [],""").append('\n')
        append("""  "provablyUntested": 0,""").append('\n')
        append("""  "ownTestClasses": 0,""").append('\n')
        append("""  "inlineScanExhausted": false,""").append('\n')
        append("""  "refusalKind": """)
            .append(Json.string(refusalKind))
            .append(',').append('\n')
        append("""  "refusalDetail": null,""").append('\n')
        branch?.let { append("""  "branch": ${Json.string(it)},""").append('\n') }
        append("""  "capture": false,""").append('\n')
        append("""  "mapCurrent": false,""").append('\n')
        append("""  "captureReason": null,""").append('\n')
        append("""  "inliners": [],""").append('\n')
        // Nothing was computed, so the digest rule did not run, which differs from it finding
        // nothing.
        append("""  "digestOn": false,""").append('\n')
        append("""  "digestSilence": null,""").append('\n')
        append("""  "digestSilenceDetail": null,""").append('\n')
        append("""  "digestAdded": 0,""").append('\n')
        append("""  "digestConsidered": 0,""").append('\n')
        append("""  "digestDigested": 0,""").append('\n')
        append("""  "digestUnreadable": 0,""").append('\n')
        append("""  "digestRecorded": 0,""").append('\n')
        append("""  "digestBytesStale": false,""").append('\n')
        append("""  "digestAddedSample": [],""").append('\n')
        append("""  "reachedBy": [],""").append('\n')
        append("""  "unmatchedDeclarations": [],""").append('\n')
        append("""  "uncovered": [],""").append('\n')
        append("""  "refusals": [""").append('\n')
        append("  ]\n").append("}\n")
    }
    runCatching { File(mapDir, EXPLANATION_FILE).also { it.parentFile.mkdirs() }.writeText(json) }
}

/**
 * `selected of known` as a percentage, in `Locale.ROOT`: the share is pasted into issues and
 * grepped for, and a decimal comma breaks both.
 */
internal fun selectionShare(selected: Int, known: Int): String =
    String.format(java.util.Locale.ROOT, "(%.1f%%)", if (known == 0) 0.0 else 100.0 * selected / known)

/** Marks a `pathIgnore` entry that is one of the defaults; a build's own entry carries no field. */
private fun defaultField(default: Boolean) = if (default) """, "default": true""" else ""
