package io.github.zeuspizza.yoriwake.agent.engines;

import io.github.zeuspizza.yoriwake.agent.capture.JvmSession;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Where the instrumented {@code RunNotifier} calls back to.
 *
 * <p>{@link JUnit4Hook} writes calls to these methods into JUnit's bytecode, so their names and
 * signatures are a contract no compiler checks. They take {@code Object} so this agent never
 * depends on a JUnit version. Everything is wrapped: a throw would fail the host's tests.
 */
public final class JUnit4Events {

    private JUnit4Events() {}

    /** Called at the head of {@code RunNotifier.fireTestStarted}. */
    public static void started(Object description) {
        try {
            String id = idOf(description);
            if (id != null) {
                JvmSession.EVENTS.started(id);
            }
        } catch (Throwable ignored) {
            // Capture is best-effort; the host's test run is not.
        }
    }

    /** Called at the head of {@code RunNotifier.fireTestFinished}. */
    public static void finished(Object description) {
        try {
            String id = idOf(description);
            if (id != null) {
                JvmSession.EVENTS.finished(id, null);
            }
        } catch (Throwable ignored) {
            // As above.
        }
    }

    /**
     * Called at the head of {@code RunNotifier.fireTestRunFinished}, which takes a {@code Result},
     * on a host whose runner calls it at the end of the run; see
     * {@link io.github.zeuspizza.yoriwake.agent.host.HostBuild#junit4RunFinishedEndsRun}.
     */
    public static void runFinished(Object result) {
        try {
            JvmSession.EVENTS.runFinished();
        } catch (Throwable ignored) {
            // An undated map, which runs every test it would have left out.
        }
    }

    /**
     * Called at the head of {@code RunNotifier.fireTestFailure}, which takes a {@code Failure}.
     *
     * <p>Recorded because a test not known to have passed is always re-run. A class or a suite
     * fails against its own description when its {@code @BeforeClass}, {@code @AfterClass} or a
     * {@code @ClassRule} throws: before its tests, which then report nothing, or after they passed.
     * Every test beneath it is recorded failed, so none reads as known to pass.
     */
    public static void failed(Object failure) {
        ended(failure, false);
    }

    /**
     * Called at the head of {@code RunNotifier.fireTestAssumptionFailed}, which takes a
     * {@code Failure}. As {@link #failed}, a class's or a suite's own assumption covers every test
     * beneath it; none passed, and none failed.
     */
    public static void aborted(Object failure) {
        ended(failure, true);
    }

    private static void ended(Object failure, boolean aborted) {
        try {
            Method getDescription = failure.getClass().getMethod("getDescription");
            Object description = getDescription.invoke(failure);
            String id = idOf(description);
            if (id != null) {
                if (aborted) {
                    JvmSession.EVENTS.aborted(id);
                } else {
                    JvmSession.EVENTS.failed(id);
                }
            } else if (classNameOf(description) != null) {
                // Read inside the supplier: a description that cannot be listed counts as a capture
                // failure, and a worker with one is never marked complete.
                String container = "[engine:junit4]/[class:" + classNameOf(description) + "]";
                if (aborted) {
                    JvmSession.EVENTS.abortedByContainer(container, () -> testsBeneath(description));
                } else {
                    JvmSession.EVENTS.failedByContainer(container, () -> testsBeneath(description));
                }
            }
        } catch (Throwable ignored) {
            // Left as an unknown outcome, which the selector resolves toward running the test.
        }
    }

    private static Object classNameOf(Object description) throws Exception {
        return description.getClass().getMethod("getClassName").invoke(description);
    }

    /** The ids of every test beneath {@code description}, a suite's classes' tests included. */
    static List<String> testsBeneath(Object description) {
        List<String> into = new ArrayList<>();
        collect(description, into);
        return into;
    }

    private static void collect(Object description, List<String> into) {
        try {
            String id = idOf(description);
            if (id != null) {
                into.add(id);
            }
            for (Object child : (Iterable<?>) description.getClass().getMethod("getChildren").invoke(description)) {
                collect(child, into);
            }
        } catch (Exception e) {
            throw new IllegalStateException("listing the tests beneath " + description, e);
        }
    }

    /**
     * A stable id for a JUnit 4 test.
     *
     * <p>Shaped like the Platform's unique ids so one map format serves every runner, under its own
     * engine name so a project migrating to the Platform sees new tests and runs them. Selection
     * judges a test by the same id, so a record and a judgement cannot disagree on its shape.
     */
    public static String idOf(Object description) throws Exception {
        Class<?> type = description.getClass();
        Object className = type.getMethod("getClassName").invoke(description);
        Object methodName = type.getMethod("getMethodName").invoke(description);
        if (className == null) {
            return null;
        }
        if (methodName == null) {
            // A suite or a class-level notification, which owns no single test.
            return null;
        }
        // Not "junit-vintage": that engine's ids are [runner:X]/[test:m(X)], and a second shape
        // under the same name would be a record that silently matches nothing.
        return idOf((String) className, (String) methodName);
    }

    /** As {@link #idOf(Object)}, for a test no description names. */
    static String idOf(String className, String methodName) {
        return "[engine:junit4]/[class:" + className + "]/[method:" + methodName + "]";
    }
}
