package io.github.zeuspizza.yoriwake.agent.select;

/**
 * What the test-JVM filter did with one test, and which rule decided it: one row of
 * {@code decisions.tsv}. Only {@link #SKIPPED}, {@link #LOOSENED} and {@link #ALREADY_RAN} exclude;
 * every other verdict runs the test.
 */
public enum Verdict {
    /** The daemon refused this run, so nothing is deselected. */
    DAEMON_REFUSED,
    /** The run did not ask to select. */
    SELECTION_NOT_REQUESTED,
    /** The run observes selection, so the test runs; the verdict selection gave it is recorded apart. */
    OBSERVING,
    /** A complement run: the selecting run's record shows the test ran at this commit, so it is left out. */
    ALREADY_RAN,
    /** A complement run: the record does not show the test ran, or it is a leaf container, so it runs. */
    NOT_ALREADY_RAN,
    /** Selection threw, so the test runs. */
    SELECTION_FAILED,
    /** Pinned by pattern or tag. */
    ALWAYS_RUN,
    /** Its declared-dependency tag matches a changed path; see {@link DependsOn}. */
    DECLARES_CHANGED_PATH,
    /** Its engine cannot honour an exclusion; see {@link FilterRule#engineRunsEverything}. */
    ENGINE_RUNS_EVERYTHING,
    /** Excluded on its own, included because another test in its class is selected. */
    CLASS_GRANULARITY,
    /** Its class uses a runner or construct selection does not leave out, so the whole class runs. */
    CLASS_RUNS_WHOLE,
    /** Excluded on its own, included because a TestNG test that runs depends on it. */
    DEPENDED_ON,
    /** See {@link Selector.Decision.Reason#FULL_RUN}. */
    FULL_RUN,
    /** See {@link Selector.Decision.Reason#REACHES_CHANGE}. */
    REACHES_CHANGE,
    /** See {@link Selector.Decision.Reason#SHARES_JVM_WITH_CHANGE}. */
    SHARES_JVM_WITH_CHANGE,
    /** See {@link Selector.Decision.Reason#NOT_KNOWN_TO_PASS}. */
    NOT_KNOWN_TO_PASS,
    /** See {@link Selector.Decision.Reason#NOT_IN_MAP}. */
    NOT_IN_MAP,
    /** See {@link Selector.Decision.Reason#SKIPPED}. */
    SKIPPED,
    /**
     * Left out by optimistic mode although the safe rule runs it: a rule reached the test and the
     * invocation waived that rule, which {@link #SKIPPED} does not say.
     */
    LOOSENED;

    /** The selector's own reason, as the row it becomes. */
    public static Verdict of(Selector.Decision.Reason reason) {
        switch (reason) {
            case FULL_RUN: return FULL_RUN;
            case REACHES_CHANGE: return REACHES_CHANGE;
            case SHARES_JVM_WITH_CHANGE: return SHARES_JVM_WITH_CHANGE;
            case NOT_KNOWN_TO_PASS: return NOT_KNOWN_TO_PASS;
            case NOT_IN_MAP: return NOT_IN_MAP;
            case SKIPPED: return SKIPPED;
            default: throw new IllegalArgumentException("no verdict for " + reason);
        }
    }

    public boolean included() {
        return this != SKIPPED && this != LOOSENED && this != ALREADY_RAN;
    }

    /** The row's verdict column. */
    public String inclusionToken() {
        return included() ? "included" : "excluded";
    }

    /** The row's reason column. */
    public String reasonToken() {
        return name();
    }
}
