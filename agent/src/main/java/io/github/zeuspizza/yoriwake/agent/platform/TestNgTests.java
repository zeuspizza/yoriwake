package io.github.zeuspizza.yoriwake.agent.platform;

import io.github.zeuspizza.yoriwake.agent.capture.ClassAnnotations;
import io.github.zeuspizza.yoriwake.agent.engines.TestNgDependencies;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.MethodSource;

/**
 * The tests of the JUnit Platform's TestNG engine that must run because one that runs depends on
 * them, by {@code dependsOnMethods} or {@code dependsOnGroups}, directly or through others.
 *
 * <p>The engine hands TestNG the tests the filters left, and TestNG refuses to run any of them when
 * one depends on a test it was not given.
 */
final class TestNgTests {

    /** What a class file holds when an annotation in it declares a dependency. */
    private static final String DECLARES = "dependsOn";

    // The engine whose tests were last settled. Settled at the first test that would be left out,
    // while the tree still holds every test: the launcher removes each one as it is left out.
    private TestDescriptor settledEngine;
    /** The ids another test needs; null when what the tests depend on is unknown, and each is needed. */
    private Set<String> needed;

    /**
     * Whether {@code test} is one of TestNG's that must run for the sake of another. {@code runs} says
     * of a test whether it is to run for a reason of its own.
     */
    boolean needed(TestDescriptor test, Predicate<TestDescriptor> runs) {
        TestDescriptor engine = engineOf(test);
        if (engine == null) {
            return false;
        }
        if (engine != settledEngine) {
            needed = settle(engine, runs);
            settledEngine = engine;
        }
        return needed == null || needed.contains(test.getUniqueId().toString());
    }

    /** Whether what the engine asked about last has its tests depend on is unknown, so each is needed. */
    boolean unknown() {
        return settledEngine != null && needed == null;
    }

    /** The TestNG engine {@code test} runs on, a {@code @Suite}'s own included, or null. */
    private static TestDescriptor engineOf(TestDescriptor test) {
        for (TestDescriptor at = test; at != null; at = at.getParent().orElse(null)) {
            List<UniqueId.Segment> segments = at.getUniqueId().getSegments();
            UniqueId.Segment last = segments.get(segments.size() - 1);
            if ("engine".equals(last.getType())) {
                return "testng".equals(last.getValue()) ? at : null;
            }
        }
        return null;
    }

    private static Set<String> settle(TestDescriptor engine, Predicate<TestDescriptor> runs) {
        Map<TestDescriptor, TestNgDependencies.Method> tests = new LinkedHashMap<>();
        Set<String> unheard = new HashSet<>();
        boolean declared = false;
        for (TestDescriptor test : engine.getDescendants()) {
            TestSource source = test.getSource().orElse(null);
            if (!(source instanceof MethodSource)) {
                continue;
            }
            String testClass = ((MethodSource) source).getClassName();
            TestNgDependencies.Method method = TestNgDependencies.of(testClass, ((MethodSource) source).getMethodName());
            tests.put(test, method);
            if (method == null) {
                unheard.add(testClass);
            } else {
                declared |= method.dependsOnAny();
            }
        }
        // Groups matter only to a test that depends on one.
        boolean transformed = transformedBy("setDependsOn") || declared && transformedBy("setGroups");
        if (!unheard.isEmpty() || transformed) {
            declared |= transformed;
            for (String testClass : unheard) {
                declared = declared || ClassAnnotations.JVM.mayHold(testClass, DECLARES);
            }
            // With none to run, none can miss what it depends on.
            return declared && tests.keySet().stream().anyMatch(runs) ? null : new HashSet<>();
        }
        return declared ? neededBy(tests, runs) : new HashSet<>();
    }

    /**
     * Whether a listener named in {@code testng.listeners} may call {@code setter}, as an annotation
     * transformer can: the engine loads those only to run the tests, so its discovery told of none.
     */
    private static boolean transformedBy(String setter) {
        String listeners = RequestFilters.parameter("testng.listeners");
        if (listeners != null) {
            for (String listener : listeners.split("[,;]")) {
                if (!listener.trim().isEmpty() && ClassAnnotations.JVM.mayHold(listener.trim(), setter)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Set<String> neededBy(
            Map<TestDescriptor, TestNgDependencies.Method> tests, Predicate<TestDescriptor> runs) {
        // TestNG is given neither side of a dependency the build's own filters leave out.
        tests.keySet().removeIf(RequestFilters::exclude);
        Deque<TestNgDependencies.Method> open = new ArrayDeque<>();
        Set<TestNgDependencies.Method> seen = new HashSet<>();
        tests.forEach((test, method) -> {
            if (method.dependsOnAny() && !seen.contains(method) && runs.test(test)) {
                seen.add(method);
                open.add(method);
            }
        });
        Set<String> needed = new HashSet<>();
        Set<String> groups = new HashSet<>();
        while (!open.isEmpty()) {
            for (TestDescriptor test : dependenciesOf(open.poll(), tests, groups)) {
                needed.add(test.getUniqueId().toString());
                TestNgDependencies.Method method = tests.get(test);
                if (method.dependsOnAny() && seen.add(method)) {
                    open.add(method);
                }
            }
        }
        return needed;
    }

    /** The tests {@code dependent} depends on, but for those of the {@code groups} already looked up, which it adds to. */
    private static List<TestDescriptor> dependenciesOf(TestNgDependencies.Method dependent,
            Map<TestDescriptor, TestNgDependencies.Method> tests, Set<String> groups) {
        List<TestDescriptor> found = new ArrayList<>();
        for (String group : dependent.onGroups) {
            if (!groups.add(group)) {
                continue;
            }
            Pattern pattern = Pattern.compile(group);
            tests.forEach((test, method) -> {
                if (method.groups.stream().anyMatch(name -> pattern.matcher(name).matches())) {
                    found.add(test);
                }
            });
        }
        for (String name : dependent.onMethods) {
            found.addAll(named(name, dependent, tests));
        }
        return found;
    }

    /**
     * The methods {@code name} gives, a regular expression: those of the dependent's own class if it has
     * one, as TestNG takes them, else those of any. The name may give the class that declares the
     * dependent while this one overrides the method, so TestNG tries it with this class too.
     */
    private static List<TestDescriptor> named(String name, TestNgDependencies.Method dependent,
            Map<TestDescriptor, TestNgDependencies.Method> tests) {
        int dot = Math.max(name.lastIndexOf('.'), 0);
        String here = dependent.testClass + name.substring(dot);
        List<TestDescriptor> found = matching(name, dependent, tests, true);
        // In "Login.log.*" the last dot is the pattern's: with this class it would name all of its methods.
        if (found.isEmpty() && !name.substring(dot).matches("\\.[*+?{].*")) {
            found = matching(here, dependent, tests, true);
            // Yet a name that gives another class than the one declaring the dependent means that class's,
            // and TestNG orders by it.
            if (!found.isEmpty() && dependent.names.stream().noneMatch(own -> classIn(own).equals(classIn(name)))) {
                found.addAll(matching(name, dependent, tests, false));
            }
        }
        if (found.isEmpty()) {
            found = matching(name, dependent, tests, false);
        }
        return found.isEmpty() ? matching(here, dependent, tests, false) : found;
    }

    private static String classIn(String name) {
        return name.substring(0, Math.max(name.lastIndexOf('.'), 0));
    }

    private static List<TestDescriptor> matching(String name, TestNgDependencies.Method dependent,
            Map<TestDescriptor, TestNgDependencies.Method> tests, boolean inItsClass) {
        // As TestNG reads one: a dollar sign names a nested class.
        Pattern pattern = Pattern.compile(name.replace("$", "\\$"));
        List<TestDescriptor> found = new ArrayList<>();
        tests.forEach((test, method) -> {
            if (method != dependent && (!inItsClass || method.testClass.equals(dependent.testClass))
                    && method.names.stream().anyMatch(full -> pattern.matcher(full).matches())) {
                found.add(test);
            }
        });
        return found;
    }
}
