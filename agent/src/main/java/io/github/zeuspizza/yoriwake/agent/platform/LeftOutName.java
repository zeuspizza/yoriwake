package io.github.zeuspizza.yoriwake.agent.platform;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import java.lang.annotation.Annotation;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.support.descriptor.ClassSource;

/**
 * What a build's JUnit XML report calls a test that is left out, as the fields of its
 * {@link AgentContract#LEFT_OUT_NAME_LINE_PREFIX} line. Read at discovery, the last time anything
 * sees the test.
 */
final class LeftOutName {

    private static final String DISPLAY_NAME = "org.junit.jupiter.api.DisplayName";

    private LeftOutName() {}

    /** Whether the build asked for the names of the tests this JVM leaves out. */
    static boolean asked() {
        return Boolean.parseBoolean(HostBuild.current().property(AgentContract.REPORT_DESELECTED_PROPERTY));
    }

    /**
     * The fields for {@code test}, which selection leaves out. One the build's own filters leave out too
     * is not selection's to report, nor is an engine, which is no test.
     */
    static String[] of(TestDescriptor test) {
        if (test.isRoot() || RequestFilters.exclude(test)) {
            return new String[] {AgentContract.LEFT_OUT_NOT_REPORTED};
        }
        if (!RequestFilters.known()) {
            return new String[] {AgentContract.LEFT_OUT_UNNAMED};
        }
        // Its invocations are named as they run, and a report lists those.
        if (test.getType() != TestDescriptor.Type.TEST) {
            return new String[] {AgentContract.LEFT_OUT_TEMPLATE};
        }
        TestDescriptor owner = ownerOf(test);
        if (owner == null) {
            return new String[] {AgentContract.LEFT_OUT_UNNAMED};
        }
        ClassSource source = (ClassSource) owner.getSource().get();
        return new String[] {AgentContract.LEFT_OUT_NAMED, source.getClassName(), owner.getDisplayName(),
                titleOf(owner, source), test.getDisplayName(), test.getLegacyReportingName()};
    }

    /**
     * The class a report files the test under, as Gradle finds it: the nearest container with a class of
     * its own, which one that repeats the class above it does not have. Null when there is none, or when
     * the test names a class itself, whose place in a report is not known.
     */
    private static TestDescriptor ownerOf(TestDescriptor test) {
        if (test.getSource().orElse(null) instanceof ClassSource) {
            return null;
        }
        for (TestDescriptor at = test.getParent().orElse(null); at != null; at = at.getParent().orElse(null)) {
            TestSource source = at.getSource().orElse(null);
            if (source instanceof ClassSource && !repeatsAnAncestor(at, source)) {
                return at;
            }
        }
        return null;
    }

    private static boolean repeatsAnAncestor(TestDescriptor descriptor, TestSource source) {
        for (TestDescriptor at = descriptor.getParent().orElse(null); at != null; at = at.getParent().orElse(null)) {
            if (source.equals(at.getSource().orElse(null))) {
                return true;
            }
        }
        return false;
    }

    /** The name a {@code @DisplayName} on the class gives it, else its legacy reporting name. */
    private static String titleOf(TestDescriptor owner, ClassSource source) {
        try {
            for (Annotation annotation : source.getJavaClass().getAnnotations()) {
                if (DISPLAY_NAME.equals(annotation.annotationType().getName())) {
                    return (String) annotation.annotationType().getMethod("value").invoke(annotation);
                }
            }
        } catch (Exception | LinkageError unreadable) {
            // As a class without one.
        }
        return owner.getLegacyReportingName();
    }
}
