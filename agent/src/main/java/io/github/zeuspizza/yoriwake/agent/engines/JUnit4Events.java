package io.github.zeuspizza.yoriwake.agent.engines;

import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUNNER_JUNIT4;

import io.github.zeuspizza.yoriwake.agent.capture.JvmSession;
import io.github.zeuspizza.yoriwake.agent.platform.OutcomeJournal;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Where the instrumented {@code RunNotifier} calls back to.
 *
 * <p>{@link JUnit4Hook} writes calls to these methods into JUnit's bytecode, so their names and
 * signatures are a contract no compiler checks. They take {@code Object} so this agent never
 * depends on a JUnit version. Everything is wrapped: a throw would fail the host's tests.
 */
public final class JUnit4Events {

    private static final String ENGINE = "[engine:junit4]";

    /** What JUnit 4 calls the one test of a class it could not make a runner for. */
    private static final String NOT_INITIALIZED = "/[method:initializationError]";

    private JUnit4Events() {}

    /** Called at the head of {@code RunNotifier.fireTestStarted}. */
    public static void started(Object description) {
        try {
            String id = idOf(description);
            if (id != null) {
                if (!id.endsWith(NOT_INITIALIZED)) {
                    OutcomeJournal.testStarted(RUNNER_JUNIT4, id);
                }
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
                OutcomeJournal.testFinished(RUNNER_JUNIT4, id, null, null);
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
            OutcomeJournal.runFinished(RUNNER_JUNIT4);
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
        journal(failure, aborted);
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
                String container = ENGINE + "/[class:" + classNameOf(description) + "]";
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

    /** Apart from the capture, so a failure that one cannot read is still in the other. */
    private static void journal(Object failure, boolean aborted) {
        try {
            Object description = failure.getClass().getMethod("getDescription").invoke(failure);
            Throwable thrown = thrownOf(failure);
            String id = idOf(description);
            if (id != null && !id.endsWith(NOT_INITIALIZED)) {
                OutcomeJournal.testNotPassed(RUNNER_JUNIT4, id, aborted ? "ABORTED" : "FAILED", thrown);
            } else if (!aborted) {
                String container = id == null ? containerOf(description)
                        : id.substring(0, id.length() - NOT_INITIALIZED.length());
                OutcomeJournal.containerFailed(RUNNER_JUNIT4, container, thrown);
                if (container.equals(ENGINE)) {
                    // Listed, but nothing names it, so nothing can compare it with the build's own report.
                    OutcomeJournal.unseen(RUNNER_JUNIT4);
                }
            }
        } catch (Throwable unread) {
            OutcomeJournal.unseen(RUNNER_JUNIT4);
        }
    }

    private static Throwable thrownOf(Object failure) {
        try {
            return (Throwable) failure.getClass().getMethod("getException").invoke(failure);
        } catch (Exception | LinkageError unread) {
            return null;
        }
    }

    /**
     * The id of a class or suite that failed as a whole. Its description may hold any text a test wrote,
     * as the parameters of one run of a parameterized class: then the class its tests are of, if it is
     * one, and else no class at all.
     */
    private static String containerOf(Object description) {
        Object type = null;
        try {
            type = description.getClass().getMethod("getTestClass").invoke(description);
        } catch (Exception | LinkageError unread) {
            // An older JUnit 4 has no such method.
        }
        if (type != null) {
            return ENGINE + "/[class:" + ((Class<?>) type).getName() + "]";
        }
        try {
            Set<String> classes = new HashSet<>();
            for (String test : testsBeneath(description)) {
                classes.add(test.substring(0, test.indexOf("]/[method:") + 1));
            }
            return classes.size() == 1 ? classes.iterator().next() : ENGINE;
        } catch (RuntimeException unread) {
            return ENGINE;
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
        return ENGINE + "/[class:" + className + "]/[method:" + methodName + "]";
    }
}
