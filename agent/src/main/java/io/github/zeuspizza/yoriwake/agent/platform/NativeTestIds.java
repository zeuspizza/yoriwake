package io.github.zeuspizza.yoriwake.agent.platform;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.platform.engine.TestDescriptor;

/**
 * Where JUnit's {@code UniqueIdTrackingListener} lists the tests this JVM ran, for GraalVM's native
 * plugin to make the native test image from. The image holds the tests listed there and no other, so
 * a test selection leaves out must be listed beside them or it is never tested natively.
 *
 * <p>Only for GraalVM: a build that uses the listener for its own ends asked for the tests that ran.
 */
final class NativeTestIds {

    /** The listener's own names, which this agent cannot take from JUnit: the class came with 1.8. */
    static final String LISTENER_ENABLED = "junit.platform.listeners.uid.tracking.enabled";
    static final String LISTENER_DIR = "junit.platform.listeners.uid.tracking.output.dir";
    static final String LISTENER_PREFIX = "junit.platform.listeners.uid.tracking.output.file.prefix";
    static final String DEFAULT_PREFIX = "junit-platform-unique-ids";

    final File dir;
    private final String prefix;

    // A set: a test judged in two discoveries is listed once.
    private final Set<String> leftOut = Collections.synchronizedSet(new LinkedHashSet<String>());

    private NativeTestIds(File dir, String prefix) {
        this.dir = dir;
        this.prefix = prefix;
    }

    /**
     * This JVM's, or null when no image is made from its tests. Read before any test runs: a test may
     * replace the system properties, and the list is written after the last one.
     */
    static NativeTestIds ofThisJvm() {
        if (!Boolean.parseBoolean(HostBuild.current().property(AgentContract.NATIVE_TEST_IDS_PROPERTY))
                || !Boolean.parseBoolean(System.getProperty(LISTENER_ENABLED))) {
            return null;
        }
        String dir = System.getProperty(LISTENER_DIR);
        return dir == null || dir.isEmpty() ? null
                : new NativeTestIds(new File(dir).getAbsoluteFile(), System.getProperty(LISTENER_PREFIX, DEFAULT_PREFIX));
    }

    /**
     * Takes a test selection leaves out. One the build's own filters leave out as well is not run
     * without selection either, so it is no more the image's than the listener would make it. Nor is an
     * engine: JUnit asks about one that found no test here, keeps it whatever is answered, and an
     * engine need not accept its own id as a selector (ArchUnit's fails on it, and the image with it).
     */
    void leaveOut(TestDescriptor test) {
        leaveOut(listable(Collections.singletonList(test), at -> false));
    }

    /**
     * The ids of those of {@code tests} the image would hold: one the build's filters leave out only
     * when {@code runsExcluded} says its runner runs it all the same. For tests about to leave the tree
     * with a class above them: once off it, they no longer have the tags that class gave them.
     */
    static List<String> listable(List<TestDescriptor> tests, Predicate<TestDescriptor> runsExcluded) {
        List<String> ids = new ArrayList<>();
        for (TestDescriptor test : tests) {
            boolean runs = runsExcluded.test(test);
            if (!test.isRoot() && !RequestFilters.exclude(test)) {
                runs = true;
            }
            if (runs) {
                ids.add(test.getUniqueId().toString());
            }
        }
        return ids;
    }

    /** Takes the {@link #listable} ids of tests left out together. */
    void leaveOut(List<String> ids) {
        leftOut.addAll(ids);
    }

    /**
     * Lists the tests left out in a file of {@code writer}'s own, one a line as the listener does; no
     * file when there is none. Creates the directory: with every test left out, JUnit may run no plan
     * and never make it.
     */
    void write(String writer) throws IOException {
        List<String> ids;
        synchronized (leftOut) {
            ids = new ArrayList<>(leftOut);
        }
        if (ids.isEmpty()) {
            return;
        }
        String name = prefix + "-yoriwake-" + writer + ".txt";
        // Named outside the prefix, so one a killed JVM leaves behind is not read as a list.
        File staging = new File(dir, ".yoriwake-" + writer + ".writing");
        try {
            Files.createDirectories(dir.toPath());
            Files.write(staging.toPath(), ids, StandardCharsets.UTF_8);
            DecisionRecord.replace(staging, new File(dir, name));
        } catch (IOException | RuntimeException failed) {
            staging.delete();
            throw failed;
        }
    }
}
