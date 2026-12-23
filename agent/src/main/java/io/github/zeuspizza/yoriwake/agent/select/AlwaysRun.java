package io.github.zeuspizza.yoriwake.agent.select;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Tests the user has told us never to skip, by tag or by name pattern.
 *
 * <p>Coverage cannot see a dependency held in shared state, so an order-dependent test needs a
 * way to be pinned without switching selection off for the whole task.
 *
 * <p>It can only ever include: a match is an unconditional include, so no configuration here can
 * drop a test. No annotation is shipped; a JUnit Platform {@code @Tag} or a pattern needs no new
 * dependency in the host build. An entry {@code @com.acme.Slow} names an annotation the host
 * already has: every test class carrying it is pinned.
 */
public final class AlwaysRun {

    /**
     * The opt-out tag: {@code @Tag("yoriwake-always-run")} on a class or a method.
     *
     * <p>Namespaced so it cannot collide with a tag the host build already filters on.
     */
    public static final String TAG = "yoriwake-always-run";

    /**
     * Among the annotations a class carries, says a supertype or enclosing class could not be read,
     * so an entry may be carried unseen. Not a name any annotation can have.
     */
    public static final String UNREAD_SUPERTYPE = "?unread-supertype";

    private static final AlwaysRun NOTHING = new AlwaysRun(
            Collections.<String>emptyList(), Collections.<Pattern>emptyList(), Collections.<String>emptyList());

    /** Every entry as written, globs and annotations, in order. */
    private final List<String> sources;
    /** The globs' patterns, each beside its entry in {@link #globs}. */
    private final List<String> globs;
    private final List<Pattern> patterns;
    /** The annotation entries as written, {@code @} included. */
    private final List<String> annotations;
    private final Set<String> matched = Collections.synchronizedSet(new LinkedHashSet<String>());
    private final Set<String> unreadable = Collections.synchronizedSet(new LinkedHashSet<String>());

    private AlwaysRun(List<String> globs, List<Pattern> patterns, List<String> annotations) {
        this.globs = globs;
        this.patterns = patterns;
        this.annotations = annotations;
        List<String> all = new ArrayList<>(globs);
        all.addAll(annotations);
        this.sources = all;
    }

    /**
     * Parses a comma-separated list of globs and {@code @}-prefixed annotation names.
     *
     * @throws IllegalArgumentException for a pattern that would pin the entire suite, which is
     *     selection switched off while still reporting that it narrowed, and for an annotation
     *     entry that names no single annotation.
     */
    public static AlwaysRun from(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return NOTHING;
        }
        List<String> globs = new ArrayList<>();
        List<Pattern> patterns = new ArrayList<>();
        List<String> annotations = new ArrayList<>();
        for (String part : raw.split(",")) {
            String glob = part.trim();
            // An empty entry (`a,,b`) would match every test; a stray comma must not switch
            // selection off.
            if (glob.isEmpty()) {
                continue;
            }
            if (glob.startsWith("@")) {
                String name = glob.substring(1).trim();
                // No globs: one would reach annotations the user never named, present and future.
                if (name.isEmpty() || name.contains("*")) {
                    throw new IllegalArgumentException(
                            "'" + glob + "' as an always-run annotation names no single annotation. Write "
                                    + "'@' and the annotation's full name, such as "
                                    + "'@org.testcontainers.junit.jupiter.Testcontainers'; it takes no '*'.");
                }
                annotations.add("@" + name);
                continue;
            }
            if (glob.replace("*", "").isEmpty()) {
                throw new IllegalArgumentException(
                        "'" + glob + "' as an always-run pattern would pin every test in the suite, "
                                + "which is not a configuration -- it is selection switched off, and "
                                + "it would keep reporting that it narrowed. Use -Pyoriwake.disabled if "
                                + "that is what you want, or name the tests you mean.");
            }
            globs.add(glob);
            patterns.add(compile(glob));
        }
        return globs.isEmpty() && annotations.isEmpty() ? NOTHING : new AlwaysRun(globs, patterns, annotations);
    }

    /**
     * Whether this name is pinned. {@code name} is {@code com.acme.Test} or
     * {@code com.acme.Test.method}.
     */
    public boolean matches(String name) {
        if (name == null || patterns.isEmpty()) {
            return false;
        }
        boolean hit = false;
        for (int i = 0; i < patterns.size(); i++) {
            if (patterns.get(i).matcher(name).matches()) {
                matched.add(globs.get(i));
                hit = true;
            }
        }
        return hit;
    }

    /** Whether an entry names an annotation, so classes must be read to decide a pin. */
    public boolean hasAnnotations() {
        return !annotations.isEmpty();
    }

    /**
     * Whether the class {@code className} carries an annotation an entry names. {@code
     * annotationsOf} answers the binary names a class carries, or null when its class file cannot
     * be read: such a class is pinned while an annotation entry is configured, since leaving out a
     * test the entry may have meant is the miss it exists to prevent. Each is counted in {@link
     * #unreadable()}.
     */
    public boolean matchesClass(String className, Function<String, Set<String>> annotationsOf) {
        if (className == null || annotations.isEmpty()) {
            return false;
        }
        Set<String> carried;
        try {
            carried = annotationsOf.apply(className);
        } catch (Throwable failure) {
            carried = null;
        }
        if (carried == null) {
            unreadable.add(className);
            return true;
        }
        boolean hit = false;
        for (String entry : annotations) {
            String name = entry.substring(1);
            for (String annotation : carried) {
                // A nested annotation is written with `$` or, as in source, with `.`.
                if (annotation.equals(name) || annotation.replace('$', '.').equals(name)) {
                    matched.add(entry);
                    hit = true;
                    break;
                }
            }
        }
        if (!hit && carried.contains(UNREAD_SUPERTYPE)) {
            // Doubt runs it: the unread supertype may carry an entry.
            unreadable.add(className);
            return true;
        }
        return hit;
    }

    /** The test classes pinned because their annotations could not be read. */
    public Set<String> unreadable() {
        synchronized (unreadable) {
            return new LinkedHashSet<>(unreadable);
        }
    }

    /**
     * The patterns that have matched nothing so far.
     *
     * <p>A pattern with a typo matches nothing while the build stays green, so the user would
     * believe their test is pinned. Tracked per pattern, so one working pin cannot vouch for a
     * broken one beside it.
     */
    public Set<String> unmatched() {
        Set<String> left = new LinkedHashSet<>(sources);
        synchronized (matched) {
            left.removeAll(matched);
        }
        if (!unreadable().isEmpty()) {
            // A class whose annotations could not be read may carry any annotation entry.
            left.removeAll(annotations);
        }
        return left;
    }

    /** Each entry with {@code 1} when it has matched something, {@code 0} when it has not. */
    List<String[]> outcomes() {
        List<String[]> out = new ArrayList<>();
        Set<String> unmatched = unmatched();
        for (String source : new LinkedHashSet<>(sources)) {
            out.add(new String[] {source, unmatched.contains(source) ? "0" : "1"});
        }
        return out;
    }

    /** How many entries were configured, patterns and annotations, matched or not. */
    public int size() {
        return sources.size();
    }

    /**
     * Globs, not regexes: a class name is full of dots and they must be literal.
     *
     * <p>A pattern naming a class pins its methods too, via the optional trailing group; otherwise
     * the pin would read as working and protect nothing. The suffix must begin at a dot, so naming
     * a method still pins only that method.
     */
    private static Pattern compile(String glob) {
        return Pattern.compile(Glob.regex(glob) + "(?:\\..*)?");
    }
}
