package io.github.zeuspizza.yoriwake.agent.platform;

import java.util.ArrayDeque;
import java.util.Deque;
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
    private static final ThreadLocal<Deque<LauncherDiscoveryRequest>> RUNNING = ThreadLocal.withInitial(ArrayDeque::new);

    @Override
    public void launcherDiscoveryStarted(LauncherDiscoveryRequest request) {
        RUNNING.get().push(request);
    }

    @Override
    public void launcherDiscoveryFinished(LauncherDiscoveryRequest request) {
        RUNNING.get().poll();
    }

    /**
     * Whether every filter the build gave this discovery keeps {@code test}; false when that cannot be
     * told. A filter found by {@code ServiceLoader}, which is not among them, is not asked.
     */
    static boolean keep(TestDescriptor test) {
        LauncherDiscoveryRequest request = RUNNING.get().peek();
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
        LauncherDiscoveryRequest request = RUNNING.get().peek();
        return request == null ? null : request.getConfigurationParameters().get(name).orElse(null);
    }

    /** Whether the build leaves {@code test} out itself; false when that cannot be told. */
    static boolean exclude(TestDescriptor test) {
        LauncherDiscoveryRequest request = RUNNING.get().peek();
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
