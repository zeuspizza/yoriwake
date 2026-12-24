package io.github.zeuspizza.yoriwake.agent.engines;

import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUNNER_TESTNG;

import io.github.zeuspizza.yoriwake.agent.capture.JvmSession;
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.platform.OutcomeJournal;
import java.util.List;
import org.testng.IConfigurationListener;
import org.testng.IExecutionListener;
import org.testng.ITestContext;
import org.testng.ITestListener;
import org.testng.ITestNGMethod;
import org.testng.ITestResult;
import org.testng.SkipException;

/**
 * Per-test capture for TestNG, discovered by {@code ServiceLoader} from the agent jar's
 * {@code META-INF/services}, so no instrumentation is needed.
 *
 * <p>TestNG is {@code compileOnly}: only TestNG ever loads this class, so it is always present then,
 * and the agent ships nothing a host could collide with. Boundaries feed {@link JvmSession}.
 */
public final class TestNgEvents implements ITestListener, IExecutionListener, IConfigurationListener {

    private static final String PASSED = AgentContract.OUTCOME_SUCCESSFUL;
    private static final String FAILED = "FAILED";
    private static final String ABORTED = "ABORTED";

    /** Whether a configuration method failed in this JVM, which skips the tests that need it. */
    private static volatile boolean configurationFailed;

    /**
     * TestNG's own switch for a run that reports every test without running one. The JUnit
     * Platform's TestNG engine sets it while it discovers, before the Platform's plan starts:
     * taken for real starts, that dry run would hand this listener the JVM's capture, and the
     * Platform's listener, which sees every engine, would record nothing.
     */
    private static final String DRY_RUN_PROPERTY = "testng.mode.dryrun";

    /** Declared rather than inherited: an older TestNG gives this method no default. */
    @Override
    public void onExecutionStart() {
        if (!dryRun()) {
            // Before any set-up, so a JVM that ends within one is seen.
            OutcomeJournal.runStarted(RUNNER_TESTNG);
        }
    }

    /** After every suite, and never on a JVM that exits first: the moment capture is complete. */
    @Override
    public void onExecutionFinish() {
        if (dryRun()) {
            return;
        }
        OutcomeJournal.runFinished(RUNNER_TESTNG);
        JvmSession.EVENTS.runFinished();
    }

    /**
     * Before the first test, with every test of the run: during the Platform engine's discovery, notes
     * what each depends on, for the filter that leaves tests out.
     */
    @Override
    public void onStart(ITestContext context) {
        if (!dryRun()) {
            return;
        }
        try {
            for (ITestNGMethod method : context.getAllTestMethods()) {
                TestNgDependencies.heard(method.getTestClass().getRealClass().getName(),
                        method.getRealClass().getName(), method.getMethodName(),
                        method.getGroups(), method.getMethodsDependedUpon(), method.getGroupsDependedUpon());
            }
        } catch (Throwable unread) {
            // The filter runs every test of a run it heard too little of, if one declares a dependency.
        }
    }

    /** Declared, as {@link #onExecutionStart} is, for an older TestNG. */
    @Override
    public void onFinish(ITestContext context) {}

    @Override
    public void onTestStart(ITestResult result) {
        if (dryRun()) {
            return;
        }
        String id = idOf(result);
        if (id != null) {
            OutcomeJournal.testStarted(RUNNER_TESTNG, id);
            JvmSession.EVENTS.started(id);
        }
    }

    @Override
    public void onTestSuccess(ITestResult result) {
        close(result, PASSED, PASSED);
    }

    @Override
    public void onTestFailure(ITestResult result) {
        close(result, FAILED, FAILED);
    }

    /**
     * A skipped test closes its window like any other.
     *
     * <p>{@code onTestStart} has already fired, so leaving it open would credit its coverage to the
     * next test. TestNG also reports a failed attempt that it runs again as skipped, and each test a
     * failed configuration method kept from running: neither is known to pass, nor was it left out.
     */
    @Override
    public void onTestSkipped(ITestResult result) {
        Boolean retried = retried(result);
        if (retried == null) {
            // Too old to say: a skip that is none of TestNG's own is the attempt of a test that failed.
            Throwable thrown = result.getThrowable();
            boolean attempt = thrown != null && !(thrown instanceof SkipException)
                    && thrown.getClass() != Throwable.class && !configurationFailed;
            close(result, attempt ? FAILED : ABORTED, attempt || configurationSkipped(result) ? FAILED : ABORTED);
        } else if (retried) {
            close(result, AgentContract.JOURNAL_RETRIED, FAILED);
        } else {
            close(result, ABORTED, configurationSkipped(result) ? FAILED : ABORTED);
        }
    }

    /** No failure of the run, as TestNG and the build count it; the map still never reads it as a pass. */
    @Override
    public void onTestFailedButWithinSuccessPercentage(ITestResult result) {
        close(result, PASSED, FAILED);
    }

    /** Declared, as every method of this listener, for an older TestNG that gives it no default. */
    @Override
    public void onConfigurationSuccess(ITestResult result) {}

    /** A failed {@code @BeforeClass}, {@code @AfterMethod} or the like: its class failed as a whole. */
    @Override
    public void onConfigurationFailure(ITestResult result) {
        if (dryRun()) {
            return;
        }
        configurationFailed = true;
        try {
            OutcomeJournal.containerFailed(RUNNER_TESTNG,
                    "[engine:testng]/[class:" + result.getTestClass().getName() + "]", result.getThrowable());
        } catch (Throwable unread) {
            OutcomeJournal.unseen(RUNNER_TESTNG);
        }
    }

    @Override
    public void onConfigurationSkip(ITestResult result) {}

    /**
     * Closes a test's window, {@code recorded} in the map as it ended. Both a failed and an aborted
     * test always run again, since neither is known to have passed.
     */
    private void close(ITestResult result, String journaled, String recorded) {
        if (dryRun()) {
            return;
        }
        String id = idOf(result);
        if (id == null) {
            if (!PASSED.equals(journaled)) {
                OutcomeJournal.unseen(RUNNER_TESTNG);
            }
            return;
        }
        OutcomeJournal.testFinished(RUNNER_TESTNG, id, journaled, thrownOf(result));
        if (FAILED.equals(recorded)) {
            JvmSession.EVENTS.failed(id);
        } else if (ABORTED.equals(recorded)) {
            JvmSession.EVENTS.aborted(id);
        }
        JvmSession.EVENTS.finished(id, null);
    }

    private static Throwable thrownOf(ITestResult result) {
        try {
            return result.getThrowable();
        } catch (Throwable unread) {
            return null;
        }
    }

    /** Whether TestNG runs this failed attempt again; null from one that does not say. */
    private static Boolean retried(ITestResult result) {
        try {
            return result.wasRetried();
        } catch (Throwable unknown) {
            return null;
        }
    }

    /** Whether a failed configuration method skipped the test, or may have. */
    private static boolean configurationSkipped(ITestResult result) {
        if (!configurationFailed || thrownOf(result) instanceof SkipException) {
            return false;
        }
        try {
            List<ITestNGMethod> causes = result.getSkipCausedBy();
            return causes.isEmpty() || causes.stream().anyMatch(cause -> !cause.isTest());
        } catch (Throwable unknown) {
            return true;
        }
    }

    private static boolean dryRun() {
        try {
            return Boolean.parseBoolean(System.getProperty(DRY_RUN_PROPERTY));
        } catch (Throwable ignored) {
            // Unreadable, it is treated as a real run: TestNG's own default.
            return false;
        }
    }

    /**
     * A stable id, shaped like the JUnit Platform's so one map format serves every runner.
     *
     * <p>Parameterised invocations share an id; the decoder keeps each record, so no parameter
     * set's coverage is dropped.
     */
    private static String idOf(ITestResult result) {
        try {
            String className = result.getTestClass().getName();
            String methodName = result.getMethod().getMethodName();
            if (className == null || methodName == null) {
                return null;
            }
            return "[engine:testng]/[class:" + className + "]/[method:" + methodName + "]";
        } catch (Throwable ignored) {
            // Costs a record rather than the run.
            return null;
        }
    }
}
