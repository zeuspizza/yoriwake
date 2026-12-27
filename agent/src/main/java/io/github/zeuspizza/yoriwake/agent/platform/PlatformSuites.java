package io.github.zeuspizza.yoriwake.agent.platform;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.UniqueId;

/**
 * Leaves out a JUnit Platform {@code @Suite} once every test in it is left out.
 *
 * <p>The launcher drops a class whose tests a filter excluded, but never a {@code @Suite}: it runs,
 * finds no test and fails the build. A suite goes only when selection left it empty: one with a test
 * left, or that may still register one, stays, and so does one that held no test to begin with.
 * One a library's filter empties goes too where selection left a test out of it: that is seen once the
 * launcher has asked every filter ({@link RequestFilters#launcherDiscoveryFinished}).
 */
final class PlatformSuites {

    private PlatformSuites() {
    }

    /**
     * Removes the suites around {@code parent} that hold no test but those {@code leftOut} names,
     * innermost first. Such a test may still be in the tree: the launcher removes it after it is
     * filtered, and vintage keeps one its runner did not drop, only to drop the class later.
     *
     * <p>Never throws: a suite that cannot be removed fails as it would have, and loses no test.
     */
    static void removeEmptied(TestDescriptor parent, Predicate<TestDescriptor> leftOut) {
        try {
            if (parent == null || !insideSuite(parent.getUniqueId())) {
                return;
            }
            // Ends at a root: an engine, or a suite removed already.
            for (TestDescriptor at = parent; at.getParent().isPresent(); ) {
                boolean suite = isSuite(at.getUniqueId());
                // The launcher keeps such a container though it has no child, so it may still run
                // tests. Every suite says it may register some, and registers only its children.
                if (!suite && (at.isTest() || at.mayRegisterTests())) {
                    return;
                }
                for (TestDescriptor child : at.getChildren()) {
                    if (holdsTest(child, leftOut)) {
                        return;
                    }
                }
                TestDescriptor above = at.getParent().get();
                if (suite) {
                    at.removeFromHierarchy();
                    if (at.getParent().isPresent()) {
                        return;
                    }
                }
                at = above;
            }
        } catch (Throwable unremovable) {
            // The suite then runs without a test and fails, as it does without this class.
        }
    }

    /** The suites {@code parent} is or lies in, however deep. Never throws: one missed stays, as it does without this class. */
    static List<TestDescriptor> around(TestDescriptor parent) {
        try {
            if (parent == null || !insideSuite(parent.getUniqueId())) {
                return Collections.emptyList();
            }
            List<TestDescriptor> suites = new ArrayList<>();
            for (TestDescriptor at = parent; at != null; at = at.getParent().orElse(null)) {
                if (isSuite(at.getUniqueId())) {
                    suites.add(at);
                }
            }
            return suites;
        } catch (Throwable unreadable) {
            return Collections.emptyList();
        }
    }

    private static boolean holdsTest(TestDescriptor at, Predicate<TestDescriptor> leftOut) {
        if (at.getChildren().isEmpty()) {
            return TestDescriptor.containsTests(at) && !leftOut.test(at);
        }
        if (at.isTest() || at.mayRegisterTests()) {
            return true;
        }
        for (TestDescriptor child : at.getChildren()) {
            if (holdsTest(child, leftOut)) {
                return true;
            }
        }
        return false;
    }

    private static boolean insideSuite(UniqueId id) {
        List<UniqueId.Segment> segments = id.getSegments();
        for (int depth = 2; depth <= segments.size(); depth++) {
            if (isSuite(segments, depth)) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code id} is a {@code @Suite} class's of the suite engine. */
    static boolean isSuite(UniqueId id) {
        List<UniqueId.Segment> segments = id.getSegments();
        return isSuite(segments, segments.size());
    }

    /** Whether the first {@code depth} segments name a {@code @Suite} class of the suite engine. */
    private static boolean isSuite(List<UniqueId.Segment> segments, int depth) {
        if (depth < 2) {
            return false;
        }
        UniqueId.Segment engine = segments.get(depth - 2);
        return "suite".equals(segments.get(depth - 1).getType())
                && "engine".equals(engine.getType())
                && "junit-platform-suite".equals(engine.getValue());
    }
}
