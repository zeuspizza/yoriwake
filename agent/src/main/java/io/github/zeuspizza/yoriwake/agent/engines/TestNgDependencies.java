package io.github.zeuspizza.yoriwake.agent.engines;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What each TestNG test depends on, as TestNG itself resolved it while the JUnit Platform's engine
 * discovered the tests, an annotation on the class or a superclass counted. Not what a transformer in
 * {@code testng.listeners} changes: the engine loads it only to run the tests.
 *
 * <p>Names neither TestNG nor the JUnit Platform, so the listener that hears it and the filter that
 * asks for it can each load without the other's library.
 */
public final class TestNgDependencies {

    private static final Map<String, Method> HEARD = new ConcurrentHashMap<>();

    private TestNgDependencies() {
    }

    /**
     * One test method of one test class. A factory gives a class several instances, which share it, as
     * the names TestNG is asked to run do.
     */
    public static final class Method {
        /** The class it runs in, which may inherit it. */
        public final String testClass;
        /** Each name a dependency may give it: by the class it runs in, and by the one that declares it. */
        public final Set<String> names;
        public final Set<String> groups;
        /** The methods it depends on, each a regular expression. */
        public final Set<String> onMethods;
        /** The groups it depends on, each a regular expression. */
        public final Set<String> onGroups;

        private Method(String testClass, Set<String> names, Set<String> groups,
                Set<String> onMethods, Set<String> onGroups) {
            this.testClass = testClass;
            this.names = names;
            this.groups = groups;
            this.onMethods = onMethods;
            this.onGroups = onGroups;
        }

        public boolean dependsOnAny() {
            return !onMethods.isEmpty() || !onGroups.isEmpty();
        }

        private static Method union(Method one, Method other) {
            return new Method(one.testClass, union(one.names, other.names), union(one.groups, other.groups),
                    union(one.onMethods, other.onMethods), union(one.onGroups, other.onGroups));
        }

        private static Set<String> union(Set<String> one, Set<String> other) {
            if (one.containsAll(other)) {
                return one;
            }
            Set<String> both = new LinkedHashSet<>(one);
            both.addAll(other);
            return Collections.unmodifiableSet(both);
        }
    }

    /** Notes the method {@code name} that {@code declaring} declares and {@code testClass} runs. */
    static void heard(String testClass, String declaring, String name,
            String[] groups, String[] onMethods, String[] onGroups) {
        String key = testClass + "." + name;
        Method method = new Method(testClass, setOf(key, declaring + "." + name), setOf(groups),
                setOf(onMethods), setOf(onGroups));
        HEARD.merge(key, method, Method::union);
    }

    /** What was heard of {@code testClass}'s method {@code name}, or null when nothing was. */
    public static Method of(String testClass, String name) {
        return HEARD.get(testClass + "." + name);
    }

    private static Set<String> setOf(String... values) {
        return values == null || values.length == 0 ? Collections.<String>emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(values)));
    }
}
