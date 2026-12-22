package io.github.zeuspizza.yoriwake.agent.platform;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * <p>Any other runner may answer an exclusion in its own way: drop a test it was not asked to, or
 * describe itself differently afterwards, and vintage then runs none of its tests. So only the
 * runners seen to drop one test and leave the rest as they were are filtered, and every other runs
 * whole, or not at all when none of its tests is to run: then whatever it drops is right. One of the others as a member of a {@code Suite} keeps the whole suite, which hands each
 * exclusion to every member.
 *
 * <p>Read from the test classes by reflection, as JUnit 4's own runner builder chooses; no JUnit 4
 * class is linked. Anything that cannot be read answers no, which keeps the verdict selection gave.
 */
final class VintageRunners {

    /** The runner of a {@code suite()} method; {@code AllTests} extends it. */
    private static final String SUITE_RUNNER = "org.junit.internal.runners.SuiteMethod";
    private static final String FILTERABLE = "org.junit.runner.manipulation.Filterable";
    private static final String TEST_CASE = "junit.framework.TestCase";

    private static final String ENCLOSED_RUNNER = "org.junit.experimental.runners.Enclosed";
    private static final String SUITE_CLASSES = "org.junit.runners.Suite$SuiteClasses";
    private static final String POWERMOCK_RUNNER = "org.powermock.modules.junit4.PowerMockRunner";
    private static final String POWERMOCK_DELEGATE = "org.powermock.modules.junit4.PowerMockRunnerDelegate";
    private static final String POWERMOCK_ANNOTATIONS = "org.powermock.core.classloader.annotations.";

    /**
     * Runners seen to drop one test and leave the rest as they were, on the vintage engine, in the
     * versions in use. By exact name: a subclass may filter, name or build its tests in its own way.
     * Missing on purpose: {@code cucumber.api.junit.Cucumber}, whose 1.x drops a scenario when only
     * its background is kept, and {@code DataProviderRunner}, whose 1.x reads an exclusion as a
     * request for that test. Their class names do not tell the version.
     */
    private static final Set<String> FILTER_ONE_TEST = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "org.junit.runners.BlockJUnit4ClassRunner",
            "org.junit.runners.JUnit4",
            "org.junit.internal.runners.JUnit4ClassRunner",
            "org.junit.internal.runners.JUnit38ClassRunner",
            "org.junit.runners.Suite",
            "org.junit.runners.Parameterized",
            ENCLOSED_RUNNER,
            "org.junit.experimental.categories.Categories",
            "org.junit.experimental.theories.Theories",
            "org.mockito.junit.MockitoJUnitRunner",
            "org.mockito.junit.MockitoJUnitRunner$Silent",
            "org.mockito.junit.MockitoJUnitRunner$Strict",
            "org.mockito.junit.MockitoJUnitRunner$StrictStubs",
            "org.mockito.runners.MockitoJUnitRunner",
            "org.mockito.runners.ConsoleSpammingMockitoJUnitRunner",
            "org.mockito.runners.VerboseMockitoJUnitRunner",
            POWERMOCK_RUNNER,
            "org.springframework.test.context.junit4.SpringJUnit4ClassRunner",
            "org.springframework.test.context.junit4.SpringRunner",
            "org.robolectric.RobolectricTestRunner",
            "org.robolectric.ParameterizedRobolectricTestRunner",
            "org.robolectric.RobolectricTestParameterInjector",
            "androidx.test.ext.junit.runners.AndroidJUnit4",
            "androidx.test.runner.AndroidJUnit4",
            "junitparams.JUnitParamsRunner",
            "com.googlecode.zohhak.api.runners.ZohhakRunner",
            "org.concordion.integration.junit4.ConcordionRunner",
            "net.serenitybdd.junit.runners.SerenityRunner",
            "net.serenitybdd.junit.runners.SerenityParameterizedRunner",
            "io.cucumber.junit.Cucumber",
            "com.carrotsearch.randomizedtesting.RandomizedRunner",
            "org.scalatestplus.junit.JUnitRunner",
            "org.scalatest.junit.JUnitRunner",
            "org.specs2.runner.JUnitRunner",
            "org.spockframework.runtime.Sputnik",
            "org.jboss.arquillian.junit.Arquillian",
            "com.pholser.junit.quickcheck.runner.JUnitQuickcheck",
            "org.jukito.JukitoRunner",
            "com.google.testing.junit.testparameterinjector.TestParameterInjector",
            "io.vertx.ext.unit.junit.VertxUnitRunner",
            "org.easymock.EasyMockRunner",
            "org.unitils.UnitilsJUnit4TestClassRunner",
            "org.unitils.UnitilsBlockJUnit4ClassRunner",
            "com.google.gwtmockito.GwtMockitoTestRunner",
            "mockit.integration.junit4.JMockit",
            "org.jglue.cdiunit.CdiRunner",
            "org.apache.deltaspike.testcontrol.api.junit.CdiTestRunner",
            "com.googlecode.junittoolbox.ParallelRunner")));

    private static final String PARAMETERS_FACTORY =
            "org.junit.runners.Parameterized$UseParametersRunnerFactory";
    private static final String DEFAULT_PARAMETERS_FACTORY =
            "org.junit.runners.parameterized.BlockJUnit4ClassRunnerWithParametersFactory";

    /** What the runner JUnit 4 builds for a class does with an exclusion it is handed. */
    private enum Kind {
        /** Honours it, or the class is ignored and nothing runs. */
        FILTERS,
        /** A JUnit 3 suite: honours it only for a top-level test of the suite. */
        JUNIT3_SUITE,
        /** Not {@code Filterable}: honours none. */
        NOT_FILTERABLE,
        /** Not known: may drop or rename more than it is asked to. */
        UNKNOWN,
    }

    /** Memo: a container's class name -> what its runner does. */
    private final Map<String, Kind> kinds = new ConcurrentHashMap<>();

    /** Memo: a test's class name -> whether it is a JUnit 3 test case. */
    private final Map<String, Boolean> testCases = new ConcurrentHashMap<>();

    /** The runner last read, since discovery visits one runner's tests before the next's. */
    private Listed listed;

    /** What one runner lists, read before any of its tests is left out. */
    private static final class Listed {
        final TestDescriptor runner;
        /** Whether a class in it is run by a runner of {@link Kind#UNKNOWN}. */
        boolean unknown;
        final ClassLoader loader;
        final List<TestDescriptor> all = new ArrayList<>();
        /** The tests of each description. */
        final Map<String, List<TestDescriptor>> tests = new HashMap<>();

        Listed(TestDescriptor runner) {
            this.runner = runner;
            TestSource source = runner.getSource().orElse(null);
            this.loader = source instanceof ClassSource ? loaderOf((ClassSource) source) : null;
        }

        private static ClassLoader loaderOf(ClassSource source) {
            try {
                return source.getJavaClass().getClassLoader();
            } catch (Throwable unloadable) {
                return null;
            }
        }
    }

    /**
     * The other tests the leaf's runner lists under the same description, as when two suites of a
     * suite hold one class. Vintage excludes by description, so leaving one out leaves out all.
     * Never throws.
     */
    List<TestDescriptor> twins(TestDescriptor leaf) {
        try {
            Listed in = listedWith(leaf);
            List<TestDescriptor> same = in == null ? null : in.tests.get(described(leaf));
            if (same == null || same.size() < 2) {
                return Collections.emptyList();
            }
            List<TestDescriptor> others = new ArrayList<>(same);
            others.removeIf(other -> other == leaf);
            return others;
        } catch (Throwable unreadable) {
            return Collections.emptyList();
        }
    }

    /** What the vintage runner above the leaf lists, or null when vintage does not run it. */
    private Listed listedWith(TestDescriptor leaf) {
        int engineDepth = vintageDepth(leaf.getUniqueId());
        if (engineDepth == 0) {
            return null;
        }
        TestDescriptor runner = leaf;
        for (TestDescriptor at = leaf; at != null; at = at.getParent().orElse(null)) {
            if (at.getUniqueId().getSegments().size() == engineDepth + 1) {
                runner = at;
            }
        }
        if (listed == null || listed.runner != runner) {
            Listed read = new Listed(runner);
            read(runner, read);
            listed = read;
        }
        return listed;
    }

    private void read(TestDescriptor at, Listed into) {
        if (at.getChildren().isEmpty()) {
            into.all.add(at);
            into.tests.computeIfAbsent(described(at), none -> new ArrayList<>()).add(at);
        }
        // A test's class too: a runner that names its class in its own way shows no class of its own.
        if (kindOfClass(classNameOf(at), into.loader) == Kind.UNKNOWN) {
            into.unknown = true;
        }
        for (TestDescriptor child : at.getChildren()) {
            read(child, into);
        }
    }

    /** A test's description as its id carries it; vintage numbers those of one parent that are equal. */
    private static String described(TestDescriptor test) {
        List<UniqueId.Segment> segments = test.getUniqueId().getSegments();
        return segments.get(segments.size() - 1).getValue().replaceFirst("\\[\\d+]$", "");
    }

    private Kind kindOfClass(String className, ClassLoader loader) {
        if (className == null) {
            return Kind.FILTERS;
        }
        return kinds.computeIfAbsent(className, name -> {
            try {
                ClassLoader from = loader != null ? loader : Thread.currentThread().getContextClassLoader();
                return kindOf(Class.forName(name, false, from));
            } catch (Throwable unreadable) {
                return Kind.FILTERS;
            }
        });
    }

    /**
     * Every test the leaf's runner lists, the leaf included, when how it filters is not known; else
     * none. The same list for each of them, until discovery builds a new tree. Never throws.
     */
    List<TestDescriptor> underUnknownRunner(TestDescriptor leaf) {
        try {
            Listed in = listedWith(leaf);
            return in == null || !in.unknown ? Collections.<TestDescriptor>emptyList() : in.all;
        } catch (Throwable unreadable) {
            return Collections.emptyList();
        }
    }

    /** Whether vintage may run this leaf though the filter leaves it out. Never throws. */
    boolean runsWhole(TestDescriptor leaf) {
        return !underUnknownRunner(leaf).isEmpty() || runsAnyway(leaf);
    }

    /** Whether vintage runs this leaf though the filter leaves out every test beside it too. Never throws. */
    boolean runsAnyway(TestDescriptor leaf) {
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
                    Kind kind = kinds.computeIfAbsent(type.getName(), name -> kindOf(type));
                    if (kind == Kind.JUNIT3_SUITE || kind == Kind.NOT_FILTERABLE) {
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

    private static Kind kindOf(Class<?> type) {
        return kindOf(type, new HashSet<>());
    }

    /** In JUnit 4's builder order: ignored, then {@code @RunWith}, then a {@code suite()} method. */
    private static Kind kindOf(Class<?> type, Set<Class<?>> seen) {
        try {
            for (Annotation annotation : type.getAnnotations()) {
                if (annotation.annotationType().getName().equals("org.junit.Ignore")) {
                    return Kind.FILTERS;
                }
            }
            Class<?> runWith = runnerOf(type);
            if (runWith != null) {
                if (extendsNamed(runWith, SUITE_RUNNER)) {
                    return Kind.JUNIT3_SUITE;
                }
                if (!implementsNamed(runWith, FILTERABLE)) {
                    return Kind.NOT_FILTERABLE;
                }
                try {
                    return FILTER_ONE_TEST.contains(runWith.getName())
                            && !buildsOwnParameters(type) && !splitsTests(runWith, type)
                            && !holdsUnknown(runWith, type, seen) ? Kind.FILTERS : Kind.UNKNOWN;
                } catch (Throwable unreadable) {
                    return Kind.UNKNOWN;
                }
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

    /** The class's {@code @RunWith}; an inner class without one takes that of the class around it. */
    private static Class<?> runnerOf(Class<?> type) throws ReflectiveOperationException {
        for (Class<?> at = type; at != null; ) {
            for (Annotation annotation : at.getAnnotations()) {
                if (annotation.annotationType().getName().equals("org.junit.runner.RunWith")) {
                    return (Class<?>) annotation.annotationType().getMethod("value").invoke(annotation);
                }
            }
            at = at.isMemberClass() && !Modifier.isStatic(at.getModifiers()) ? at.getEnclosingClass() : null;
        }
        return null;
    }

    /**
     * Whether a class this suite holds has a runner that is not known. Asked of the classes the suite
     * names, since a runner may show its tests under names that lead to no class.
     */
    private static boolean holdsUnknown(Class<?> runner, Class<?> type, Set<Class<?>> seen)
            throws ReflectiveOperationException {
        if (!seen.add(type)) {
            return false;
        }
        Class<?>[] members = {};
        if (runner.getName().equals(ENCLOSED_RUNNER)) {
            members = type.getClasses();
        }
        for (Annotation annotation : type.getAnnotations()) {
            if (annotation.annotationType().getName().equals(SUITE_CLASSES)) {
                members = (Class<?>[]) annotation.annotationType().getMethod("value").invoke(annotation);
            }
        }
        for (Class<?> member : members) {
            if (kindOf(member, seen) == Kind.UNKNOWN) {
                return true;
            }
        }
        return false;
    }

    /** Whether a {@code Parameterized} class names a factory of its own for the runner of each set. */
    private static boolean buildsOwnParameters(Class<?> type) throws ReflectiveOperationException {
        for (Annotation annotation : type.getAnnotations()) {
            if (annotation.annotationType().getName().equals(PARAMETERS_FACTORY)) {
                Class<?> factory = (Class<?>) annotation.annotationType().getMethod("value").invoke(annotation);
                return !factory.getName().equals(DEFAULT_PARAMETERS_FACTORY);
            }
        }
        return false;
    }

    /**
     * Whether PowerMock runs the class through another runner that is not known, or in several parts,
     * as an annotation of its on a method makes it: a part left empty ends the filtering of the rest.
     */
    private static boolean splitsTests(Class<?> runner, Class<?> type) throws ReflectiveOperationException {
        if (!runner.getName().equals(POWERMOCK_RUNNER)) {
            return false;
        }
        for (Annotation annotation : type.getAnnotations()) {
            if (annotation.annotationType().getName().equals(POWERMOCK_DELEGATE)
                    && !FILTER_ONE_TEST.contains(
                            ((Class<?>) annotation.annotationType().getMethod("value").invoke(annotation)).getName())) {
                return true;
            }
        }
        for (Class<?> at = type; at != null; at = at.getSuperclass()) {
            for (Method method : at.getDeclaredMethods()) {
                for (Annotation annotation : method.getAnnotations()) {
                    if (annotation.annotationType().getName().startsWith(POWERMOCK_ANNOTATIONS)) {
                        return true;
                    }
                }
            }
        }
        return false;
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
