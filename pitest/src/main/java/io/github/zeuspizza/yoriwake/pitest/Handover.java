package io.github.zeuspizza.yoriwake.pitest;

/**
 * What the build hands the PIT plugin, by property name: in PIT's own {@code pluginConfiguration} on
 * Maven, as system properties of PIT's process on Gradle. The Maven plugin names them too.
 */
public final class Handover {

    /** The query's answer for the test task PIT runs the tests of. */
    public static final String ANSWER = "yoriwake.pitest.answer";

    /** Why the build has no answer to hand over; set in place of {@link #ANSWER}. */
    public static final String UNANSWERED = "yoriwake.pitest.unanswered";

    private Handover() {
    }
}
