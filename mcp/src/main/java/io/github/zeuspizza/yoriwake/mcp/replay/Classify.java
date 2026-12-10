package io.github.zeuspizza.yoriwake.mcp.replay;

import java.util.List;
import java.util.regex.Pattern;

/**
 * What a test that failed in a commit's full run says about the commit, from re-running it alone:
 * twice at the commit and three times at the commit the prediction was judged from. Only a failure
 * shown broken before the commit leaves view; anything the re-runs cannot settle stays listed.
 */
public final class Classify {

    /** One re-run's result for the test. */
    public enum Outcome { PASSED, FAILED, NO_RESULT }

    /** What the failure is, as the report names it. */
    public enum Kind {
        INDUCED("induced"),
        PRE_EXISTING("pre-existing"),
        ORDER_DEPENDENT("undetermined: order-dependent"),
        UNSTABLE("undetermined: unstable"),
        IDENTITY("undetermined: identity"),
        RERUN_FAILED("undetermined: rerun-failed");

        private final String token;

        Kind(String token) {
            this.token = token;
        }

        public String token() {
            return token;
        }

        /** Every kind but a failure that was already there stays in the report. */
        public boolean keptInView() {
            return this != PRE_EXISTING;
        }

        public static Kind of(String token) {
            for (Kind kind : values()) {
                if (kind.token.equals(token)) {
                    return kind;
                }
            }
            throw new IllegalArgumentException("not a failure class: " + token);
        }
    }

    /** How many times the test is re-run at the commit, and at the commit it was judged from. */
    public static final int RERUNS_AT_COMMIT = 2;
    public static final int RERUNS_AT_BASE = 3;

    /** A display name holding an object's identity hash, which no other run can reproduce. */
    private static final Pattern IDENTITY_HASH = Pattern.compile("@[0-9a-f]{4,}\\b");

    private Classify() {
    }

    /**
     * The class of a failure of {@code id}. {@code absentAtBase} is true when the base has no such
     * test (the commit added it); {@code atBase} and {@code atCommit} are the re-runs' results.
     */
    public static Kind classify(String id, boolean absentAtBase, List<Outcome> atBase, List<Outcome> atCommit) {
        if (IDENTITY_HASH.matcher(id).find()) {
            return Kind.IDENTITY;
        }
        if (atCommit.contains(Outcome.NO_RESULT)) {
            return Kind.RERUN_FAILED;
        }
        if (absentAtBase) {
            // A selecting run always runs a test the map has never seen, so it is checked like any other.
            return Kind.INDUCED;
        }
        if (atBase.size() < RERUNS_AT_BASE || atBase.contains(Outcome.NO_RESULT)) {
            return Kind.RERUN_FAILED;
        }
        long failedBefore = atBase.stream().filter(o -> o == Outcome.FAILED).count();
        if (failedBefore >= 2) {
            return Kind.PRE_EXISTING;
        }
        if (failedBefore == 1) {
            return Kind.UNSTABLE;
        }
        // A commit that made a test intermittent caused that failure, so one failure alone counts.
        return atCommit.contains(Outcome.FAILED) ? Kind.INDUCED : Kind.ORDER_DEPENDENT;
    }

    /** A failure the commit caused that a selecting run would not have run. */
    public static boolean missed(Kind kind, boolean selected) {
        return kind == Kind.INDUCED && !selected;
    }

    /** A failure only the suite's order showed, that a selecting run would not have run. */
    public static boolean possibleMiss(Kind kind, boolean selected) {
        return kind == Kind.ORDER_DEPENDENT && !selected;
    }
}
