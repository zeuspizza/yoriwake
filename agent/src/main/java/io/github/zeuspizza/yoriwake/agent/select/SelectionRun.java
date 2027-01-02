package io.github.zeuspizza.yoriwake.agent.select;

import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CLASS_GRANULARITY_PROPERTY;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.COMPLEMENT_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.COMPLEMENT_RECORD_PROPERTY;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.DECLINES_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.DECLINES_PROPERTY;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FINGERPRINT_IGNORED_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FINGERPRINT_IGNORED_PROPERTY;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FULL_RUN_KIND_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FULL_RUN_REASON_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MAP_DIR_PROPERTY;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OBSERVED_OUTCOME_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OBSERVE_PROPERTY;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OUTCOME_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.PARALLELISM_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.PARALLELISM_OVERRIDE_UNCONFIRMED;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.PARALLELISM_PROPERTY;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.REFUSAL_KIND_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.REFUSED_KIND_PROPERTY;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUN_COMPLEMENTED;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUN_FULL;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUN_NARROWED;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUN_NOT_DECIDED;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUN_NOT_REQUESTED;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.SELECT_PROPERTY;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import io.github.zeuspizza.yoriwake.agent.platform.Attestation;
import io.github.zeuspizza.yoriwake.agent.platform.Concurrency;
import io.github.zeuspizza.yoriwake.agent.platform.DecisionRecord;
import io.github.zeuspizza.yoriwake.agent.platform.EarlierFailures;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * One test JVM's selection, apart from the framework that asks for it: the inputs, the decision made
 * once, the tally, the pins, the whole-run notes and the decision record written at exit.
 *
 * <p>Loads no JUnit Platform class, so a filter for a framework that runs outside the Platform can
 * use it as the Platform's filter does.
 */
public final class SelectionRun {

    // Written by each judgement, read as a whole by the shutdown hook.
    private final Map<Selector.Decision.Reason, Integer> tally =
            Collections.synchronizedMap(new EnumMap<>(Selector.Decision.Reason.class));
    private volatile Selector.Decision decision;
    // Kept so a decision that failed fails each later test at once: reading the map again for
    // every test cost a large map's run every test (an out-of-memory read, retried per test).
    private Throwable decisionFailure;
    // Made by decideEarly for a test to be judged by, and whether it ran out of what a map needs to be read.
    private Selector.Decision early;
    private Throwable earlyFailure;
    private boolean triedEarly;
    private final Supplier<Selector.Decision> decider;
    private volatile UnaryOperator<String> inputs;
    private volatile boolean reported;

    // Hooked separately from the tally: a run never asked to select never calls decide(), but
    // still needs its record written.
    private final DecisionRecord decisions = new DecisionRecord();

    private volatile boolean recordHookInstalled;

    private volatile boolean stoodDown;

    // A framework's own notes, added just before the record is written.
    private final Runnable beforeWrite;

    private volatile Supplier<String> order;

    // Pins are counted apart from the tally: a pin is selection told not to apply, not an outcome.
    private final AlwaysRun alwaysRun = AlwaysRun.from(orEmpty(HostBuild.current().property(AgentContract.ALWAYS_RUN_PROPERTY)));

    private final AtomicInteger pinned = new AtomicInteger();

    // The build's dependsOn entries scoped to tests, parsed once; and whether a test was judged
    // against them, without which their notes would claim every pattern named nothing.
    private volatile DependsOn.Declared declared;
    private volatile RuntimeException declaredFailure;
    private volatile List<String> changedPaths;
    private volatile boolean declaredJudged;

    // Apart from the tally, which counts the selector's reasons: the selector never judged these.
    private final AtomicInteger engineRunsEverything = new AtomicInteger();
    private final AtomicInteger classRunsWhole = new AtomicInteger();
    private final AtomicInteger dependedOn = new AtomicInteger();

    // A complement run's record, read once; and what it left out and ran, for its note.
    private volatile Complement complement;
    private final AtomicInteger leftOut = new AtomicInteger();
    private final AtomicInteger complementRan = new AtomicInteger();

    /** The tests a complement run may leave out, or why it leaves out none. */
    public static final class Complement {
        public final Map<String, String> ran;
        public final String mismatch;

        Complement(Map<String, String> ran, String mismatch) {
            this.ran = ran;
            this.mismatch = mismatch;
        }
    }

    /** A run whose record is written at JVM exit. */
    public SelectionRun() {
        this(() -> { });
    }

    /** A run whose record is written at JVM exit, after {@code beforeWrite} has added its notes. */
    public SelectionRun(Runnable beforeWrite) {
        this(beforeWrite, null);
    }

    /** A run deciding with {@code decider}, or from its inputs and map when null. */
    SelectionRun(Runnable beforeWrite, Supplier<Selector.Decision> decider) {
        this.beforeWrite = beforeWrite;
        this.decider = decider != null ? decider : () -> FilterRule.decisionFrom(inputs(), mapDir());
        // Installed at construction: a run that judges no tests must still record why.
        installRecordHook();
    }

    /** At JVM exit because there is no end-of-discovery callback. Safe to call again. */
    public void installRecordHook() {
        if (recordHookInstalled) {
            return;
        }
        synchronized (this) {
            if (recordHookInstalled) {
                return;
            }
            recordHookInstalled = true;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (stoodDown) {
                    return;
                }
                try {
                    beforeWrite.run();
                } catch (Throwable ignored) {
                    // A framework's note that cannot be written must not cost the record.
                }
                noteOutcome();
                if (order != null) {
                    decisions.note(AgentContract.ORDER_NOTE, order.get());
                }
                noteDeclared();
                noteTally();
                Selector.Decision current = decision;
                decisions.writeTo(mapDir(), current == null ? null : current.rules());
            }));
        }
    }

    /** Has the record hold {@code state} as it is when the JVM ends, as what came of {@code failFastOrder}. */
    public void noteOrder(Supplier<String> state) {
        order = state;
    }

    /** The record this run writes, for the notes a framework adds of its own. */
    public DecisionRecord decisions() {
        return decisions;
    }

    /**
     * Records why this run selected what it did, as a fact about the run: a refusal, an unrequested
     * selection, a full run and its reason, or a narrowed run. Written only, never read back. Called as
     * the record is written; not private for its test alone.
     */
    void noteOutcome() {
        try {
            String ignored = orEmpty(inputs().apply(FINGERPRINT_IGNORED_PROPERTY));
            if (!ignored.isEmpty()) {
                // Whatever the outcome: a build reading why a run narrowed sees what was not compared.
                decisions.note(FINGERPRINT_IGNORED_NOTE, ignored);
            }
            // Whatever the outcome too: what the test JVM found outranks what the plugin asked for.
            String parallelism = Concurrency.unconfirmed() != null
                    ? PARALLELISM_OVERRIDE_UNCONFIRMED
                    : orEmpty(inputs().apply(PARALLELISM_PROPERTY));
            if (!parallelism.isEmpty()) {
                decisions.note(PARALLELISM_NOTE, parallelism);
            }
            // Whatever the outcome too: a wrong declaration is found by reading what it took out.
            int pathsIgnored = FilterRule.ignoredPaths(orEmpty(inputs().apply(AgentContract.IGNORED_PATHS_PROPERTY))).size();
            if (pathsIgnored > 0) {
                decisions.note(AgentContract.PATHS_IGNORED_NOTE, String.valueOf(pathsIgnored));
            }
            // Whatever the outcome too, and only when the flag was on: the daemon sets it then alone.
            String linesOnly = inputs().apply(AgentContract.LINES_ONLY_PROPERTY);
            if (linesOnly != null) {
                int count = 0;
                for (String prefix : linesOnly.split(",")) {
                    if (!prefix.trim().isEmpty()) {
                        count++;
                    }
                }
                decisions.note(AgentContract.LINES_ONLY_NOTE, String.valueOf(count));
            }
            // Whatever the outcome too: a reader of any figure leaves out a run that asked to loosen.
            if (selectionRequested() && !observing() && !complementing()
                    && Strictness.of(inputs().apply(AgentContract.MODE_PROPERTY)) == Strictness.OPTIMISTIC) {
                decisions.note(AgentContract.MODE_NOTE, Strictness.OPTIMISTIC.token());
            }
            // From the properties, not the decision, so a refused run with no tests still records why.
            String refusal = daemonRefusal();
            if (refusal != null) {
                decisions.note(OUTCOME_NOTE, RUN_FULL);
                decisions.note(FULL_RUN_KIND_NOTE, Selector.Decision.FullRunKind.DAEMON_REFUSED.token());
                String kind = orEmpty(inputs().apply(REFUSED_KIND_PROPERTY));
                if (observing()) {
                    decisions.noteFields(OBSERVED_OUTCOME_NOTE,
                            RUN_FULL, Selector.Decision.FullRunKind.DAEMON_REFUSED.token(), kind);
                }
                if (!kind.isEmpty()) {
                    // DAEMON_REFUSED says which side refused; this says which refusal it was.
                    decisions.note(REFUSAL_KIND_NOTE, kind);
                }
                String declines = orEmpty(inputs().apply(DECLINES_PROPERTY));
                if (!declines.isEmpty()) {
                    // The refusal names one; this names every decline that held.
                    decisions.note(DECLINES_NOTE, declines);
                }
                decisions.note(FULL_RUN_REASON_NOTE, refusal);
                return;
            }
            if (complementing()) {
                Complement read = complement;
                if (read != null && read.mismatch != null) {
                    // The daemon's refusal channel was set before this JVM started, so the agent's
                    // own refusal is a note.
                    decisions.note(OUTCOME_NOTE, RUN_FULL);
                    decisions.note(REFUSAL_KIND_NOTE, COMPLEMENT_RECORD_MISMATCH_KIND);
                    decisions.note(FULL_RUN_REASON_NOTE, read.mismatch);
                    return;
                }
                decisions.note(OUTCOME_NOTE, RUN_COMPLEMENTED);
                decisions.noteFields(COMPLEMENT_NOTE, String.valueOf(leftOut.get()), String.valueOf(complementRan.get()));
                return;
            }
            if (observing()) {
                decisions.note(OUTCOME_NOTE, RUN_FULL);
                decisions.note(FULL_RUN_REASON_NOTE, "the run observes selection, so every test runs");
                decisions.noteFields(OBSERVED_OUTCOME_NOTE, selectedOutcome());
                noteUncovered();
                return;
            }
            if (!selectionRequested()) {
                decisions.note(OUTCOME_NOTE, RUN_NOT_REQUESTED);
                return;
            }
            Selector.Decision current = decision;
            if (current == null) {
                // Discovery never asked, so there is no decision to describe.
                decisions.note(OUTCOME_NOTE, RUN_NOT_DECIDED);
                return;
            }
            if (!current.isFullRun()) {
                decisions.note(OUTCOME_NOTE, RUN_NARROWED);
                return;
            }
            decisions.note(OUTCOME_NOTE, RUN_FULL);
            Selector.Decision.FullRunKind kind = current.fullRunKind();
            if (kind != null) {
                decisions.note(FULL_RUN_KIND_NOTE, kind.token());
            }
            decisions.note(FULL_RUN_REASON_NOTE, current.fullRunReason());
            noteUncovered();
        } catch (Throwable ignored) {
            // A diagnostic that cannot be written must cost information, never the host's build.
        }
    }

    /** Notes each changed class that alone runs everything for want of coverage, with its check. */
    private void noteUncovered() {
        Selector.Decision current = decision;
        if (current == null || current.uncovered().isEmpty()) {
            return;
        }
        StringBuilder named = new StringBuilder();
        for (Map.Entry<String, AbsenceCheck> entry : current.uncovered().entrySet()) {
            named.append(named.length() == 0 ? "" : ",").append(entry.getKey()).append('=').append(entry.getValue().token());
        }
        decisions.note(AgentContract.UNCOVERED_NOTE, named.toString());
    }

    /**
     * The outcome a selecting run of these inputs notes, as an observation records it: the outcome,
     * then the full-run kind when it ran everything. The daemon's refusal is noted before this.
     */
    private String[] selectedOutcome() {
        if (!selectionRequested()) {
            return new String[] {RUN_NOT_REQUESTED};
        }
        Selector.Decision current = decision;
        if (current == null) {
            return new String[] {RUN_NOT_DECIDED};
        }
        if (!current.isFullRun()) {
            return new String[] {RUN_NARROWED};
        }
        Selector.Decision.FullRunKind kind = current.fullRunKind();
        return new String[] {RUN_FULL, kind == null ? "" : kind.token()};
    }

    private final java.util.concurrent.atomic.AtomicBoolean leftOutOfTheBuild =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** Whether {@link #noteLeftOutOfTheBuild} was called: one such test says it for the whole run. */
    public boolean leftOutOfTheBuild() {
        return leftOutOfTheBuild.get();
    }

    /** Notes that a test was left out which the build's own filters let through. */
    public void noteLeftOutOfTheBuild() {
        if (leftOutOfTheBuild.compareAndSet(false, true)) {
            decisions.note(AgentContract.LEFT_OUT_OF_THE_BUILD_NOTE, "1");
        }
    }

    /**
     * Never throws: a row that cannot be recorded must not change what runs. On an observing run the
     * verdict is what a selecting run would have done, recorded beside the row of what ran.
     */
    public void record(String id, Verdict verdict) {
        try {
            if (observing()) {
                decisions.observe(id, verdict);
                return;
            }
            decisions.add(id, verdict);
        } catch (Throwable ignored) {
            // A row that cannot be recorded is not worth failing a build over.
        }
    }

    private EarlierFailures earlierFailures;

    /**
     * Whether {@code id} failed in an earlier test JVM of this run, or may have: a retry runs it again,
     * whatever made it run at first. Not on an observing run, which leaves nothing out.
     */
    public boolean failedEarlier(String id) {
        if (observing()) {
            return false;
        }
        EarlierFailures earlier;
        synchronized (this) {
            if (earlierFailures == null) {
                earlierFailures = EarlierFailures.in(mapDir());
                if (earlierFailures.unknown() != null) {
                    reportOnce("running everything: " + earlierFailures.unknown());
                }
            }
            earlier = earlierFailures;
        }
        return earlier.covers(id);
    }

    /** Counts one test under the selector's reason, for the console tally. */
    public void count(Selector.Decision.Reason reason) {
        tally.merge(reason, 1, Integer::sum);
    }

    /** Counts one test its engine forces to run. */
    public void countEngineRunsEverything() {
        engineRunsEverything.incrementAndGet();
    }

    /** Counts one test its class's runner runs whatever selection decides. */
    public void countClassRunsWhole() {
        classRunsWhole.incrementAndGet();
    }

    /** Counts one test that runs because another that runs depends on it. */
    public void countDependedOn() {
        dependedOn.incrementAndGet();
    }

    /** The configured always-run patterns, each remembering whether it matched. */
    public AlwaysRun alwaysRun() {
        return alwaysRun;
    }

    /**
     * Whether a build-declared {@code dependsOn} entry scoped to tests selects the test these names
     * give ({@code com.acme.Test} or {@code com.acme.Test.method}, each form tried): its glob
     * matches a changed path and one of its patterns names the test. Every pattern a name matches
     * is marked, whatever is answered. Entries that cannot be read select every test: they only
     * ever add, so doubt runs it.
     */
    public boolean declaredSelects(String... names) {
        try {
            DependsOn.Declared entries = declared();
            if (entries.isEmpty()) {
                return false;
            }
            declaredJudged = true;
            Attestation.askedForAPath();
            return entries.selects(changedPaths(), names);
        } catch (Throwable unreadable) {
            return true;
        }
    }

    private synchronized DependsOn.Declared declared() {
        if (declaredFailure != null) {
            throw declaredFailure;
        }
        if (declared == null) {
            try {
                declared = DependsOn.Declared.from(HostBuild.current().property(AgentContract.DEPENDS_ON_TESTS_PROPERTY));
            } catch (RuntimeException unreadable) {
                declaredFailure = unreadable;
                throw unreadable;
            }
        }
        return declared;
    }

    /** Every changed path, unescaped; null when the run was not handed them. */
    private List<String> changedPaths() {
        List<String> paths = changedPaths;
        if (paths == null) {
            String raw = inputs().apply(AgentContract.CHANGED_PATHS_PROPERTY);
            if (raw == null) {
                return null;
            }
            paths = new ArrayList<>();
            for (String path : raw.split(",")) {
                paths.add(FilterRule.unescape(path));
            }
            changedPaths = paths;
        }
        return paths;
    }

    /** Each scoped pattern and whether it named a test here, for the build to report one none named. */
    private void noteDeclared() {
        DependsOn.Declared entries = declared;
        if (!declaredJudged || entries == null) {
            return;
        }
        for (String[] outcome : entries.outcomes()) {
            decisions.noteFields(AgentContract.DEPENDS_ON_TESTS_NOTE, outcome);
        }
    }

    /** Counts one test kept by a pin. */
    public void countPinned() {
        pinned.incrementAndGet();
    }

    /** Counts one test a complement run left out. */
    public void countLeftOut() {
        leftOut.incrementAndGet();
    }

    /** Counts one test a complement run ran. */
    public void countComplementRan() {
        complementRan.incrementAndGet();
    }

    /** The complement record, read once; any doubt about it leaves out nothing. */
    public synchronized Complement complementRecord() {
        if (complement == null) {
            complement = readComplement(HostBuild.current().property(COMPLEMENT_RECORD_PROPERTY));
        }
        return complement;
    }

    private static Complement readComplement(String path) {
        String text;
        try {
            text = new String(Files.readAllBytes(new File(path).toPath()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return new Complement(Collections.<String, String>emptyMap(), "the selection record could not be read (" + e + ")");
        }
        SelectionRecordFile.Result record = SelectionRecordFile.read(text);
        if (record.failure() != null) {
            return new Complement(Collections.<String, String>emptyMap(), "the selection record is unusable: " + record.failure());
        }
        for (String property : AgentContract.JVM_IDENTITY_PROPERTIES.split(",")) {
            String recorded = record.notes().get(AgentContract.JVM_NOTE_PREFIX + property);
            String here = System.getProperty(property, "");
            if (!here.equals(recorded)) {
                return new Complement(Collections.<String, String>emptyMap(),
                        "the selection record was written on another test JVM: " + property + " was " + recorded
                                + " there and is " + here + " here");
            }
        }
        return new Complement(record.ran(), null);
    }

    // At JVM exit because there is no end-of-discovery callback and the count is only complete then.
    private void reportTallyOnExit() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> consoleLines().forEach(System.out::println)));
    }

    /** What this test JVM prints at exit; none when it judged no test, or when the build prints it. */
    List<String> consoleLines() {
        List<String> lines = new ArrayList<>();
        if (buildPrintsSummary()) {
            return lines;
        }
        String line = tallyLine();
        if (line == null) {
            return lines;
        }
        // An observing run's own line comes from the decode, which joins verdicts with outcomes.
        if (!observing()) {
            lines.add(line);
        }
        int count = pinned.get();
        if (count > 0) {
            java.util.Set<String> unreadable = alwaysRun.unreadable();
            lines.add(SelectionSummary.pinned("", count, alwaysRun.size(), unreadable.size(), first(unreadable)));
        }
        java.util.Set<String> missed = alwaysRun.unmatched();
        if (!missed.isEmpty()) {
            lines.add(SelectionSummary.unmatchedPins("", missed));
        }
        return lines;
    }

    /**
     * Whether the build prints one summary for the whole task from every test JVM's notes: a host may
     * lose what a test JVM prints as it exits.
     */
    public boolean buildPrintsSummary() {
        return Boolean.parseBoolean(HostBuild.current().property(AgentContract.TALLY_BY_DECODE_PROPERTY));
    }

    private static String first(java.util.Set<String> values) {
        return values.isEmpty() ? "" : values.iterator().next();
    }

    /** The {@code of N tests discovered} line, each test under one key; null when none was judged. */
    String tallyLine() {
        return SelectionSummary.tally("", 1, tallyCounts());
    }

    private Map<String, Integer> tallyCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Selector.Decision.Reason reason : Selector.Decision.Reason.values()) {
            counts.put(reason.token(), tally.getOrDefault(reason, 0));
        }
        counts.put(AgentContract.RULE_ENGINE_RUNS_EVERYTHING, engineRunsEverything.get());
        counts.put(AgentContract.RULE_CLASS_RUNS_WHOLE, classRunsWhole.get());
        counts.put(AgentContract.RULE_DEPENDED_ON, dependedOn.get());
        counts.values().removeIf(count -> count == 0);
        return counts;
    }

    /** Notes what {@link #consoleLines} counts, for the build to add up over the task's test JVMs. */
    void noteTally() {
        try {
            Map<String, Integer> counts = tallyCounts();
            // A test JVM whose every test is pinned counts none, yet its patterns matched.
            if (counts.isEmpty() && pinned.get() == 0) {
                return;
            }
            List<String> each = new ArrayList<>();
            counts.forEach((key, count) -> each.add(key + "=" + count));
            decisions.note(AgentContract.TALLY_NOTE, String.join(",", each));
            if (pinned.get() > 0) {
                java.util.Set<String> unreadable = alwaysRun.unreadable();
                decisions.noteFields(AgentContract.PINS_NOTE, String.valueOf(pinned.get()),
                        String.valueOf(alwaysRun.size()), String.valueOf(unreadable.size()), first(unreadable));
            }
            for (String[] outcome : alwaysRun.outcomes()) {
                decisions.noteFields(AgentContract.ALWAYS_RUN_NOTE, outcome);
            }
        } catch (Throwable ignored) {
            // A diagnostic that cannot be written must cost information, never the host's build.
        }
    }

    /**
     * The decision, made once: the map must not be parsed for each test. One that failed throws
     * the same failure for every later test without being attempted again.
     */
    public synchronized Selector.Decision decide() {
        if (decisionFailure != null) {
            throw new IllegalStateException("the decision failed earlier in this JVM: " + decisionFailure,
                    decisionFailure);
        }
        if (decision == null) {
            reportTallyOnExit();
            try {
                if (earlyFailure instanceof Error) {
                    throw (Error) earlyFailure;
                }
                Selector.Decision made = early != null ? early : decider.get();
                UnaryOperator<String> checked = FilterRule.refuseAnotherMap(inputs(), mapDir());
                if (checked != inputs()) {
                    inputs = checked;
                    made = decider.get();
                    // The build prints its own refusals; this one only the test JVM knows.
                    reportOnce("running everything: " + daemonRefusal());
                }
                noteInputs();
                decision = made;
            } catch (Throwable failure) {
                noteInputs();
                decisionFailure = failure;
                throw failure;
            }
        }
        return decision;
    }

    /**
     * The decision {@link #decide} will make, for something that must know it before any test is judged,
     * or null when the map was replaced since its change set was computed. Asking says and notes nothing: a run in which no test is judged
     * is recorded as one, whoever asked before.
     */
    public synchronized Selector.Decision decideEarly() {
        if (decision == null && decisionFailure == null && !triedEarly) {
            triedEarly = true;
            try {
                Selector.Decision made = decider.get();
                // One for a map that was replaced is made again, and said, once a test asks.
                early = FilterRule.refuseAnotherMap(inputs(), mapDir()) == inputs() ? made : null;
            } catch (RuntimeException | Error failure) {
                earlyFailure = failure;
            }
        }
        if (decision == null && earlyFailure != null) {
            throw new IllegalStateException("the decision failed: " + earlyFailure, earlyFailure);
        }
        return decision != null ? decision : early;
    }

    private void noteInputs() {
        for (String input : FilterRule.INPUTS) {
            decisions.note(AgentContract.INPUT_NOTE_PREFIX + input, orEmpty(inputs().apply(input)));
        }
    }

    /** Whether the run asked to select. A capture-only run must not, or the map would only describe tests it already knew. */
    public boolean selectionRequested() {
        return Boolean.parseBoolean(HostBuild.current().property(SELECT_PROPERTY));
    }

    /** Whether this run leaves out what a selecting run's record lists as ran. */
    public boolean complementing() {
        String path = HostBuild.current().property(COMPLEMENT_RECORD_PROPERTY);
        return path != null && !path.isEmpty();
    }

    /** Whether this run includes everything and records what selection would have done. */
    public boolean observing() {
        return Boolean.parseBoolean(HostBuild.current().property(OBSERVE_PROPERTY));
    }

    /** Whether a selection is rounded up to whole classes. See {@link AgentContract#CLASS_GRANULARITY_PROPERTY}. */
    public boolean classGranularity() {
        return Boolean.parseBoolean(HostBuild.current().property(CLASS_GRANULARITY_PROPERTY));
    }

    /** The daemon's own reason for refusing this run, or null when it did not refuse. */
    public String daemonRefusal() {
        return FilterRule.refusalFrom(inputs());
    }

    /** Writes no record: the launcher this run was made for turned out to serve a test, not the task. */
    public void standDown() {
        stoodDown = true;
    }

    /**
     * Refuses to leave any test out, for a reason only the test JVM can tell: every later test, the
     * record's notes and the decision read it as they read the daemon's own refusal.
     */
    public synchronized void refuse(String kind, String reason) {
        UnaryOperator<String> asked = inputs();
        early = null;
        inputs = name -> AgentContract.REFUSED_PROPERTY.equals(name) ? reason
                : REFUSED_KIND_PROPERTY.equals(name) ? kind : asked.apply(name);
        reportOnce("running everything: " + reason);
    }

    /** The decision's inputs, read once: the change-set file is the same for the whole run, and large. */
    public UnaryOperator<String> inputs() {
        UnaryOperator<String> resolved = inputs;
        if (resolved == null) {
            synchronized (this) {
                if (inputs == null) {
                    inputs = FilterRule.resolveInputs(HostBuild.current()::property);
                }
                resolved = inputs;
            }
        }
        return resolved;
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static File mapDir() {
        String configured = HostBuild.current().property(MAP_DIR_PROPERTY);
        return configured == null || configured.isEmpty() ? null : new File(configured);
    }

    /**
     * Says why {@code decision} runs every test. Not on an observing run that saw no change: there the
     * build says so in words once the tests ran, and this line would read as a fault.
     */
    public void reportFullRun(Selector.Decision decision) {
        if (!observing() || decision.fullRunKind() != Selector.Decision.FullRunKind.EMPTY_CHANGE_SET) {
            reportOnce("running everything: " + decision.fullRunReason());
        }
    }

    /**
     * Says once, on stdout, what the selector decided.
     *
     * <p>Deselected tests are invisible in Gradle's report — they are simply absent rather than
     * shown as skipped — so without this a developer cannot tell a selected run from a broken one.
     */
    public void reportOnce(String message) {
        if (!reported) {
            reported = true;
            System.out.println("[yoriwake] " + message);
        }
    }
}
