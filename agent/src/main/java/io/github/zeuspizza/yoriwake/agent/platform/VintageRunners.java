package io.github.zeuspizza.yoriwake.agent.platform;

import java.lang.annotation.Annotation;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;

/**
 * Which vintage tests their JUnit 4 runner runs whatever the Platform filter answers.
 *
 * <p>The vintage engine hands each exclusion to the runners above the test; one they cannot honour
 * makes vintage run the test anyway. The runner of a JUnit 3 {@code suite()} class filters only its
 * suite's top-level tests: a test in a sub-suite or an adapted JUnit 4 class is never dropped, a
 * {@code TestSetup} drops nothing, and an unnamed suite that did drop one no longer matches its own
 * description, so its other tests do not run at all. A runner that is not {@code Filterable} drops
 * nothing. The same holds for such a class reached as a member of a {@code Suite}, and for a JUnit 3
 * test reached through a sub-suite, which vintage shows as a container with no class. Leaving out such
 * a test changes nothing that runs and only makes the record claim it was left out, so it is kept.
 *
 * <p>Read from the test classes by reflection, as JUnit 4's own runner builder chooses; no JUnit 4
 * class is linked. Anything that cannot be read answers no, which keeps the verdict selection gave.
 */
final class VintageRunners {

    /** The runner of a {@code suite()} method; {@code AllTests} extends it. */
    private static final String SUITE_RUNNER = "org.junit.internal.runners.SuiteMethod";
    private static final String FILTERABLE = "org.junit.runner.manipulation.Filterable";
    private static final String TEST_CASE = "junit.framework.TestCase";

    /** What the runner JUnit 4 builds for a class does with an exclusion it is handed. */
    private enum Kind {
        /** Honours it, or the class is ignored and nothing runs. */
        FILTERS,
        /** A JUnit 3 suite: honours it only for a top-level test of the suite. */
        JUNIT3_SUITE,
        /** Not {@code Filterable}: honours none. */
        NOT_FILTERABLE,
    }

    /** Memo: a container's class name -> what its runner does. */
    private final Map<String, Kind> kinds = new ConcurrentHashMap<>();

    /** Memo: a test's class name -> whether it is a JUnit 3 test case. */
    private final Map<String, Boolean> testCases = new ConcurrentHashMap<>();

    /** Whether vintage runs this leaf though the filter leaves it out. Never throws. */
    boolean runsWhole(TestDescriptor leaf) {
        try {
            int engineDepth = vintageDepth(leaf.getUniqueId());
            if (engineDepth == 0) {
                return false;
            }
            ClassLoader loader = null;
            boolean classless = false;
            boolean aboveClass = false;
            for (TestDescriptor at = leaf.getParent().orElse(null); at != null; at = at.getParent().orElse(null)) {
                if (at.getUniqueId().getSegments().size() <= engineDepth) {
                    break; // the engine; above it, a Platform suite drops nothing itself
                }
                TestSource source = at.getSource().orElse(null);
                if (source instanceof ClassSource) {
                    Class<?> type = ((ClassSource) source).getJavaClass();
                    loader = type.getClassLoader();
                    if (kinds.computeIfAbsent(type.getName(), name -> kindOf(type)) != Kind.FILTERS) {
                        return true;
                    }
                    aboveClass = true;
                } else if (aboveClass) {
                    // Only a JUnit 3 suite lists classes in a container without one: an adapted
                    // JUnit 4 class in a suite() that is itself a member of a Suite.
                    return true;
                } else {
                    classless = true;
                }
            }
            // A JUnit 3 suite's own sub-suites carry no class, and nothing below one is dropped. A JUnit 4
            // runner's classless containers, such as Parameterized's, filter at every depth.
            String className = classNameOf(leaf);
            ClassLoader from = loader;
            return classless && className != null
                    && testCases.computeIfAbsent(className, name -> isTestCase(name, from));
        } catch (Throwable unreadable) {
            return false;
        }
    }

    /**
     * How many segments the vintage engine's own id has when that engine runs this test, else 0. The
     * innermost engine runs a test: a Platform {@code @Suite} puts its own engine and class before it.
     */
    private static int vintageDepth(UniqueId id) {
        List<UniqueId.Segment> segments = id.getSegments();
        for (int depth = segments.size(); depth > 0; depth--) {
            UniqueId.Segment segment = segments.get(depth - 1);
            if ("engine".equals(segment.getType())) {
                return "junit-vintage".equals(segment.getValue()) ? depth : 0;
            }
        }
        return 0;
    }

    /** In JUnit 4's builder order: ignored, then {@code @RunWith}, then a {@code suite()} method. */
    private static Kind kindOf(Class<?> type) {
        try {
            Class<?> runWith = null;
            for (Annotation annotation : type.getAnnotations()) {
                String name = annotation.annotationType().getName();
                if (name.equals("org.junit.Ignore")) {
                    return Kind.FILTERS;
                }
                if (name.equals("org.junit.runner.RunWith")) {
                    runWith = (Class<?>) annotation.annotationType().getMethod("value").invoke(annotation);
                }
            }
            if (runWith != null) {
                if (extendsNamed(runWith, SUITE_RUNNER)) {
                    return Kind.JUNIT3_SUITE;
                }
                return implementsNamed(runWith, FILTERABLE) ? Kind.FILTERS : Kind.NOT_FILTERABLE;
            }
            try {
                type.getMethod("suite");
                return Kind.JUNIT3_SUITE;
            } catch (NoSuchMethodException none) {
                return Kind.FILTERS;
            }
        } catch (Throwable unreadable) {
            return Kind.FILTERS;
        }
    }

    private static String classNameOf(TestDescriptor leaf) {
        TestSource source = leaf.getSource().orElse(null);
        if (source instanceof MethodSource) {
            return ((MethodSource) source).getClassName();
        }
        if (source instanceof ClassSource) {
            return ((ClassSource) source).getClassName();
        }
        return null;
    }

    private static boolean isTestCase(String className, ClassLoader loader) {
        try {
            ClassLoader from = loader != null ? loader : Thread.currentThread().getContextClassLoader();
            return extendsNamed(Class.forName(className, false, from), TEST_CASE);
        } catch (Throwable unreadable) {
            return false;
        }
    }

    private static boolean extendsNamed(Class<?> type, String name) {
        for (Class<?> at = type; at != null; at = at.getSuperclass()) {
            if (at.getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean implementsNamed(Class<?> type, String name) {
        for (Class<?> at = type; at != null; at = at.getSuperclass()) {
            if (at.getName().equals(name)) {
                return true;
            }
            for (Class<?> face : at.getInterfaces()) {
                if (implementsNamed(face, name)) {
                    return true;
                }
            }
        }
        return false;
    }
}
