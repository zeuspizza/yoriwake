package io.github.zeuspizza.yoriwake.agent.select;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A test's declared dependency: {@code @Tag("yoriwake-depends-on:<glob>")} on a test class or
 * method says the test depends on the paths the glob matches, in a way coverage cannot see (a file
 * handed to a container, a migration a database runs). A changed path it matches always selects
 * the test.
 *
 * <p>It can only ever include, as {@link AlwaysRun} does. A tag, not an annotation: a JUnit Platform
 * {@code @Tag} needs no new dependency in the host build. The build can declare the same without a
 * tag: a {@code dependsOn} entry scoped to test patterns ({@link Declared}).
 */
public final class DependsOn {

    /** Namespaced so it cannot collide with a tag the host build already filters on. */
    public static final String TAG_PREFIX = "yoriwake-depends-on:";

    private DependsOn() {
    }

    /** The glob a tag declares, or null when it is not a declaration. */
    public static String globOf(String tag) {
        return tag != null && tag.startsWith(TAG_PREFIX) ? tag.substring(TAG_PREFIX.length()) : null;
    }

    /**
     * The build's {@code dependsOn} entries scoped to tests: a changed path an entry's glob matches
     * selects the tests its patterns name, matched as {@link AlwaysRun} patterns are. Each pattern
     * remembers whether it named a test this JVM discovered, so the build can report one that names
     * none.
     */
    public static final class Declared {

        private static final Declared NONE = new Declared(Collections.<Entry>emptyList());

        private final List<Entry> entries;

        private Declared(List<Entry> entries) {
            this.entries = entries;
        }

        /**
         * One entry for the property: its patterns, {@code ;}-separated, {@code =} and its glob over
         * root-relative paths, escaped as a changed path is so a glob holding a comma survives.
         */
        public static String encode(String resolvedGlob, List<String> patterns) {
            String item = String.join(";", patterns) + "=" + resolvedGlob;
            return item.replace("%", "%25").replace(",", "%2C");
        }

        /**
         * The property's entries, comma-separated {@link #encode} items.
         *
         * @throws IllegalArgumentException for an item that is not one, or a glob {@link
         *     PathGlob#problem} refuses
         */
        public static Declared from(String raw) {
            if (raw == null || raw.isEmpty()) {
                return NONE;
            }
            List<Entry> entries = new ArrayList<>();
            for (String escaped : raw.split(",")) {
                String item = FilterRule.unescape(escaped);
                int equals = item.indexOf('=');
                if (equals <= 0) {
                    throw new IllegalArgumentException("not a scoped dependsOn entry: " + item);
                }
                String glob = item.substring(equals + 1);
                String problem = PathGlob.problem(glob);
                if (problem != null) {
                    throw new IllegalArgumentException("scoped dependsOn glob '" + glob + "' " + problem);
                }
                List<String> patterns = new ArrayList<>();
                for (String pattern : item.substring(0, equals).split(";")) {
                    patterns.add(pattern.trim());
                }
                entries.add(new Entry(glob, patterns, AlwaysRun.from(String.join(",", patterns))));
            }
            return new Declared(entries);
        }

        /** Whether any entry is declared. */
        public boolean isEmpty() {
            return entries.isEmpty();
        }

        /**
         * Marks each pattern that matches one of {@code names}, and says whether an entry whose glob
         * matches one of {@code changedPaths} has such a pattern. Every entry is matched, not only
         * until one selects, so each pattern that names a test counts.
         */
        public boolean selects(List<String> changedPaths, String... names) {
            boolean selects = false;
            for (Entry entry : entries) {
                boolean named = false;
                for (String name : names) {
                    named |= entry.patterns.matches(name);
                }
                selects |= named && entry.hits(changedPaths);
            }
            return selects;
        }

        /** {@code glob \t pattern} of every pattern, each with whether it named a discovered test. */
        public List<String[]> outcomes() {
            List<String[]> out = new ArrayList<>();
            for (Entry entry : entries) {
                Set<String> unmatched = entry.patterns.unmatched();
                for (String pattern : new LinkedHashSet<>(entry.sources)) {
                    out.add(new String[] {entry.glob, pattern, unmatched.contains(pattern) ? "0" : "1"});
                }
            }
            return out;
        }

        private static final class Entry {
            final String glob;
            final List<String> sources;
            final AlwaysRun patterns;
            private volatile Boolean hits;

            Entry(String glob, List<String> sources, AlwaysRun patterns) {
                this.glob = glob;
                this.sources = sources;
                this.patterns = patterns;
            }

            /**
             * Whether the glob matches a changed path; the paths are a run's, so asked once. Null
             * paths, a run not handed them, count as a match: an entry only adds, so doubt runs it.
             */
            boolean hits(List<String> changedPaths) {
                if (changedPaths == null) {
                    return true;
                }
                Boolean known = hits;
                if (known == null) {
                    boolean found = false;
                    for (String path : changedPaths) {
                        found |= !path.isEmpty() && PathGlob.matches(glob, path);
                    }
                    hits = known = found;
                }
                return known;
            }
        }
    }
}
