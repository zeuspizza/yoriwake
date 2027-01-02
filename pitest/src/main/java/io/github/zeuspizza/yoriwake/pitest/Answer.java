package io.github.zeuspizza.yoriwake.pitest;

import io.github.zeuspizza.yoriwake.mcp.Json;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What one {@code query.json} says about mutating the change: the classes to mutate, and every test
 * class that can reach one of them. Or why it cannot be used for that, in which case both are empty.
 */
final class Answer {

    /** The segments of a JUnit Platform id that name a class a test runs under, a suite's included. */
    private static final Pattern CLASS_SEGMENT = Pattern.compile("\\[(?:class|runner|suite|spec):([^\\]]+)]");

    /** Pins a test whose recording its author does not trust. */
    private static final String PINNED = "yoriwake-always-run";

    /** Why PIT has to run as it is configured, or null. */
    final String unusable;

    /** The binary names of the changed classes of the module's own. */
    final Collection<String> mutable;

    /** The top-level classes of the tests that can reach them. */
    final Collection<String> tests;

    /** The directories {@link #mutable} was read from. */
    final Collection<String> outputs;

    /** The commit the change is counted from. */
    final String base;

    private Answer(String unusable, String base, Collection<String> mutable, Collection<String> outputs, Collection<String> tests) {
        this.unusable = unusable;
        this.base = base;
        this.mutable = mutable;
        this.outputs = outputs;
        this.tests = tests;
    }

    private static Answer unusable(String why) {
        return new Answer(why, null, List.of(), List.of(), List.of());
    }

    static Answer read(File file) {
        if (!file.isFile()) {
            return unusable("there is no answer at " + file + ", so the query did not run in this build");
        }
        try {
            return parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return unusable("the answer at " + file + " cannot be read: " + e);
        }
    }

    static Answer parse(String json) {
        Map<?, ?> answer = (Map<?, ?>) Json.parse(json);
        if (!Long.valueOf(1).equals(answer.get("version"))) {
            return unusable("the answer has version " + answer.get("version") + ", and this plugin reads version 1");
        }
        if (!Boolean.TRUE.equals(answer.get("selectable")) || !Boolean.FALSE.equals(answer.get("fullRun"))) {
            Object reason = answer.get("reason");
            return unusable("a selecting run would run every test: " + (reason == null ? "no reason given" : reason));
        }
        if (!Boolean.FALSE.equals(answer.get("truncated"))) {
            return unusable("the answer does not list every test");
        }
        Object narrowings = answer.get("narrowings");
        if (!(narrowings instanceof List) || !(answer.get("mutableClasses") instanceof List)
                || !(answer.get("mainOutputs") instanceof List)) {
            return unusable("the answer does not name the classes to mutate; the project has no main source set, or yoriwake and yoriwake-pitest are not of the same version");
        }
        if (!((List<?>) narrowings).isEmpty()) {
            return unusable("the build sets " + join(strings(answer, "narrowings"))
                    + ", under which a test that reaches a changed class can be left out");
        }
        Map<?, ?> alsoRuns = (Map<?, ?>) answer.get("alsoRuns");
        if (strings(alsoRuns, "tags").contains(PINNED) || alsoRuns.get("tagScanIncomplete") != null) {
            return unusable("a test may carry the tag " + PINNED + ", and which one is known only when the tests run; "
                    + "pin it with alwaysRun instead");
        }
        TreeSet<String> tests = new TreeSet<>();
        for (Object each : (List<?>) answer.get("tests")) {
            Map<?, ?> test = (Map<?, ?>) each;
            if (!(test.get("className") instanceof String)) {
                return unusable("the change reaches a test that no class holds: " + test.get("id"));
            }
            tests.add(topLevel((String) test.get("className")));
            Matcher segment = CLASS_SEGMENT.matcher((String) test.get("id"));
            while (segment.find()) {
                tests.add(topLevel(segment.group(1)));
            }
        }
        for (String field : List.of("notInMapClasses", "changedTestClasses", "partlyRecordedClasses")) {
            for (String name : strings(alsoRuns, field)) {
                tests.add(topLevel(name));
            }
        }
        return new Answer(null, shortened(String.valueOf(answer.get("base"))), new TreeSet<>(strings(answer, "mutableClasses")),
                strings(answer, "mainOutputs"), tests);
    }

    /**
     * The top-level class around {@code name}. PIT finds a nested test class through it alone, and a
     * class whose own name holds a {@code $} is found with its neighbours, which only adds tests.
     */
    static String topLevel(String name) {
        int nested = name.indexOf('$', name.lastIndexOf('.') + 2);
        return nested < 0 ? name : name.substring(0, nested);
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Map<?, ?> of, String field) {
        List<?> values = (List<?>) of.get(field);
        for (Object value : values) {
            if (!(value instanceof String)) {
                throw new IllegalArgumentException(field + " holds " + value);
            }
        }
        return (List<String>) values;
    }

    private static String shortened(String base) {
        return base.matches("[0-9a-f]{40,}") ? base.substring(0, 10) : base;
    }

    private static String join(List<String> names) {
        return String.join(", ", names);
    }
}
