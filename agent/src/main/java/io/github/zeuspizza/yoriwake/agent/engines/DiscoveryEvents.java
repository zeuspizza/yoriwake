package io.github.zeuspizza.yoriwake.agent.engines;

import org.junit.platform.launcher.LauncherDiscoveryListener;
import org.junit.platform.launcher.LauncherDiscoveryRequest;

/**
 * Tells {@link PlatformEvents} when a launcher discovers tests, so that a launcher started meanwhile,
 * such as by an engine's {@code discover()}, can be told from the one that runs the task's tests.
 * Discovered by {@code ServiceLoader} from JUnit Platform 1.8 on; an older Platform never loads it.
 */
public class DiscoveryEvents implements LauncherDiscoveryListener {

    /** Required by {@link java.util.ServiceLoader}: JUnit instantiates listeners with no arguments. */
    public DiscoveryEvents() {
    }

    @Override
    public void launcherDiscoveryStarted(LauncherDiscoveryRequest request) {
        PlatformEvents.discoveryStarted();
    }

    @Override
    public void launcherDiscoveryFinished(LauncherDiscoveryRequest request) {
        PlatformEvents.discoveryFinished();
    }
}
