package io.github.zeuspizza.yoriwake.agent.platform;

import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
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
 * Vintage does drop the runner itself, whatever it lists, so the filter may leave out all of it.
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

    /** Memo: a test's class name -> whether only JUnit 3 can run it. */
    private final Map<String, Boolean> onlyJUnit3 = new ConcurrentHashMap<>();

    /** The runner last read, since discovery visits one runner's tests before the next's. */
    private Listed listed;

    /** What one runner lists, read before any of its tests is left out. */
    private static final class Listed {
        final TestDescriptor runner;
        /** Whether a class in it is run by a runner of {@link Kind#UNKNOWN}. */
        boolean unknown;
        final ClassLoader loader;
        final List<TestDescriptor> all = new ArrayList<>();
        /** The classes the runner's own names as members, itself included, and those they name. */
        final Set<Class<?>> held = new LinkedHashSet<>();
        /** Those of them that are a JUnit 3 suite. Vintage shows only the name each suite was given. */
        final Set<Class<?>> suites = new LinkedHashSet<>();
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
            TestSource source = runner.getSource().orElse(null);
            if (source instanceof ClassSource) {
                hold(((ClassSource) source).getJavaClass(), read);
            }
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

    /** Notes a class the runner holds and, for a suite of classes, each one it names. */
    private void hold(Class<?> type, Listed into) {
        if (!into.held.add(type)) {
            return;
        }
        if (kinds.computeIfAbsent(type.getName(), name -> kindOf(type)) == Kind.JUNIT3_SUITE) {
            into.suites.add(type);
        }
        try {
            Class<?> runWith = runnerOf(type);
            if (runWith != null) {
                for (Class<?> member : membersOf(runWith, type)) {
                    hold(member, into);
                }
            }
        } catch (Throwable unreadable) {
            // Its members stay unknown, as before they were read.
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

    /**
     * Every test {@code at} lists when it is a vintage runner that runs one of them whatever the
     * filter answers, else none. Read before any of them is left out. Never throws.
     */
    List<TestDescriptor> underSuiteRunner(TestDescriptor at) {
        try {
            int engineDepth = vintageDepth(at.getUniqueId());
            if (engineDepth == 0 || at.getUniqueId().getSegments().size() != engineDepth + 1) {
                return Collections.emptyList();
            }
            List<TestDescriptor> all = listedWith(at).all;
            for (TestDescriptor leaf : all) {
                if (runsAnyway(leaf)) {
                    return all;
                }
            }
            return Collections.emptyList();
        } catch (Throwable unreadable) {
            return Collections.emptyList();
        }
    }

    /**
     * Whether what the map holds of this leaf may be less than the test does. JUnit 4 reports a test
     * an assumption aborted as passed when a JUnit 3 suite adapts its class, so its coverage may
     * stop at the assumption, and a runner that is not known may run it in any way. JUnit 3 itself
     * reports an assumption a {@code TestCase} fails as a failure. Never throws.
     */
    boolean mayHideAnAbort(TestDescriptor leaf) {
        try {
            if (!runsAnyway(leaf)) {
                return false;
            }
            Listed in = listedWith(leaf);
            for (TestDescriptor at = leaf; at != null; at = at == in.runner ? null : at.getParent().orElse(null)) {
                Kind kind = kindOfClass(classNameOf(at), in.loader);
                if (kind == Kind.NOT_FILTERABLE || kind == Kind.UNKNOWN) {
                    return true;
                }
            }
            return !isOnlyJUnit3(classNameOf(leaf), in.loader);
        } catch (Throwable unreadable) {
            return true;
        }
    }

    /**
     * Whether a JUnit 3 suite the leaf's runner holds adapts the leaf's class. Such a member of a
     * {@code Suite} that is the adapter itself shows as the adapted class, like a plain member: only
     * a class the {@code Suite} does not name tells them apart.
     */
    private boolean adapted(TestDescriptor leaf, Listed in) {
        String className = classNameOf(leaf);
        if (in.suites.isEmpty() || className == null || isOnlyJUnit3(className, in.loader)) {
            return false;
        }
        for (Class<?> member : in.held) {
            if (member.getName().equals(className)) {
                return false;
            }
        }
        return true;
    }

    /** The JUnit 3 suites held by the vintage runner {@code at} is or runs under, by class. Never throws. */
    Set<Class<?>> suitesHeldBy(TestDescriptor at) {
        try {
            Listed in = listedWith(at);
            return in == null ? Collections.<Class<?>>emptySet() : in.suites;
        } catch (Throwable unreadable) {
            return Collections.emptySet();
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
                    && testCases.computeIfAbsent(className, name -> isTestCase(name, from))
                    || adapted(leaf, listedWith(leaf));
        } catch (Throwable unreadable) {
            return false;
        }
    }

    /**
     * Whether vintage runs this leaf though one of the build's own filters excludes it. As
     * {@link #runsAnyway}, but for a test right in a JUnit 3 suite, in no sub-suite, which its runner does
     * drop; one a {@code TestSetup} wraps looks the same and counts as dropped. Leaves the tree as it
     * is, unlike {@link #runWithoutSelection}, which knows. Never throws.
     */
    boolean runsExcluded(TestDescriptor leaf) {
        try {
            return runsAnyway(leaf)
                    && kindOfClass(classNameOf(leaf.getParent().get()), listedWith(leaf).loader) != Kind.JUNIT3_SUITE;
        } catch (Throwable unreadable) {
            return false;
        }
    }

    /**
     * Those of {@code tests}, all the {@code runner} lists, that run without selection. Vintage answers:
     * the tests the build's filters exclude are taken off the tree and the runner pruned, as the
     * launcher does, and what is left runs. One of two tests with one description may be left though
     * neither runs. All of them when vintage cannot answer. Changes the tree, also for a suite that then
     * stays: only by what the launcher itself would take off it. Never throws.
     */
    static List<TestDescriptor> runWithoutSelection(TestDescriptor runner, List<TestDescriptor> tests) {
        try {
            // All asked first: a test off the tree has lost the tags the class above gave it.
            List<TestDescriptor> excluded = new ArrayList<>();
            for (TestDescriptor test : tests) {
                if (RequestFilters.exclude(test)) {
                    excluded.add(test);
                }
            }
            if (excluded.isEmpty()) {
                return tests;
            }
            excluded.forEach(TestDescriptor::removeFromHierarchy);
            runner.prune();
            if (!runner.getParent().isPresent()) {
                return Collections.emptyList();
            }
            // A test nobody excluded stays listed though it is off the tree: an unnamed suite that drops
            // one test takes a new name, and vintage then runs the others under other ids.
            excluded.removeAll(runner.getDescendants());
            List<TestDescriptor> left = new ArrayList<>(tests);
            left.removeAll(excluded);
            return left;
        } catch (Throwable unanswered) {
            return tests;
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
        for (Class<?> member : membersOf(runner, type)) {
            if (kindOf(member, seen) == Kind.UNKNOWN) {
                return true;
            }
        }
        return false;
    }

    /** The classes a suite's class names. */
    private static Class<?>[] membersOf(Class<?> runner, Class<?> type) throws ReflectiveOperationException {
        Class<?>[] members = {};
        if (runner.getName().equals(ENCLOSED_RUNNER)) {
            members = type.getClasses();
        }
        for (Annotation annotation : type.getAnnotations()) {
            if (annotation.annotationType().getName().equals(SUITE_CLASSES)) {
                members = (Class<?>[]) annotation.annotationType().getMethod("value").invoke(annotation);
            }
        }
        return members;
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

    /**
     * Whether JUnit 3 runs the class, adapted or not: a {@code TestCase} that names no JUnit 4 runner
     * and no JUnit 4 test, for a runner around it may build one for those.
     */
    private boolean isOnlyJUnit3(String className, ClassLoader loader) {
        return className != null && onlyJUnit3.computeIfAbsent(className, name -> {
            try {
                ClassLoader from = loader != null ? loader : Thread.currentThread().getContextClassLoader();
                Class<?> type = Class.forName(name, false, from);
                return extendsNamed(type, TEST_CASE) && runnerOf(type) == null && !declaresJUnit4Tests(type);
            } catch (Throwable unreadable) {
                return false;
            }
        });
    }

    private static boolean declaresJUnit4Tests(Class<?> type) {
        for (Method method : type.getMethods()) {
            for (Annotation annotation : method.getAnnotations()) {
                if (annotation.annotationType().getName().equals("org.junit.Test")) {
                    return true;
                }
            }
        }
        return false;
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
