package io.github.zeuspizza.yoriwake.agent.platform;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.launcher.LauncherDiscoveryListener;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.PostDiscoveryFilter;

/**
 * The filters the build itself gave the discovery running on this thread: its tags and its method
 * patterns. JUnit asks a filter found by {@code ServiceLoader}, as {@link SelectionFilter} is, before
 * them and stops at the first that excludes a test, so without asking them here a test the build
 * never runs could not be told from one selection left out.
 */
public final class RequestFilters implements LauncherDiscoveryListener {

    // A stack: an engine may start a discovery of its own while it is asked for its tests.
    private static final ThreadLocal<Deque<Running>> RUNNING = ThreadLocal.withInitial(ArrayDeque::new);

    private static final class Running {
        final LauncherDiscoveryRequest request;

        /** The suites selection left a test out of. */
        final Set<TestDescriptor> narrowed = Collections.newSetFromMap(new IdentityHashMap<>());

        Running(LauncherDiscoveryRequest request) {
            this.request = request;
        }
    }

    @Override
    public void launcherDiscoveryStarted(LauncherDiscoveryRequest request) {
        RUNNING.get().push(new Running(request));
    }

    /**
     * Every filter has been asked by now, a library's too, and what is left on the tree runs. A suite one
     * of those emptied after its last test was asked about here goes only now.
     */
    @Override
    public void launcherDiscoveryFinished(LauncherDiscoveryRequest request) {
        Running running = RUNNING.get().peek();
        RUNNING.get().poll();
        if (running != null) {
            running.narrowed.forEach(suite -> PlatformSuites.removeEmptied(suite, left -> false));
        }
    }

    /** Has {@code suites} looked at again once every filter was asked, as selection left a test out of each. */
    static void narrowed(Collection<TestDescriptor> suites) {
        Running running = RUNNING.get().peek();
        if (running != null) {
            running.narrowed.addAll(suites);
        }
    }

    private static LauncherDiscoveryRequest request() {
        Running running = RUNNING.get().peek();
        return running == null ? null : running.request;
    }

    /**
     * Whether every filter the build gave this discovery keeps {@code test}; false when that cannot be
     * told. One a library registered is not asked: the launcher asked it before yoriwake's, whose jar
     * is last on the class path unless the build adds to that as the task starts.
     */
    static boolean keep(TestDescriptor test) {
        LauncherDiscoveryRequest request = request();
        if (request == null) {
            return false;
        }
        try {
            for (PostDiscoveryFilter filter : request.getPostDiscoveryFilters()) {
                if (filter.apply(test).excluded()) {
                    return false;
                }
            }
            return true;
        } catch (Throwable unknown) {
            // An Error too: thrown on, it would turn a test left out into one selection failed on.
            return false;
        }
    }

    /** The configuration parameter {@code name} of the discovery running on this thread, or null. */
    static String parameter(String name) {
        LauncherDiscoveryRequest request = request();
        return request == null ? null : request.getConfigurationParameters().get(name).orElse(null);
    }

    /** Whether the build's filters for this discovery are known: the JUnit Platform tells of it from 1.8 on. */
    static boolean known() {
        return request() != null;
    }

    /** Whether the build leaves {@code test} out itself; false when that cannot be told. */
    static boolean exclude(TestDescriptor test) {
        LauncherDiscoveryRequest request = request();
        if (request == null) {
            return false;
        }
        for (PostDiscoveryFilter filter : request.getPostDiscoveryFilters()) {
            try {
                if (filter.apply(test).excluded()) {
                    return true;
                }
            } catch (RuntimeException unknown) {
                // JUnit never got to ask it. Listing a test too many beats leaving one out unsaid.
            }
        }
        return false;
    }
}
