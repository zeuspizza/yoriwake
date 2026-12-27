package io.github.zeuspizza.yoriwake.mcp;

import java.util.ArrayList;
import java.util.List;

/**
 * What a recorded test id tells a reader: the test class to open, the class that declares the test
 * inside it, and the test's own names.
 */
final class TestId {

    /** The outermost test class, or, for an engine without classes, what stands under the engine. */
    final String testClass;
    /** The nested class the test is declared in, by its binary name; {@link #testClass} when none. */
    final String declaring;
    /** What the id holds below the class, outermost first: a method, an invocation, a dynamic test. */
    final List<String> names;

    private TestId(String testClass, String declaring, List<String> names) {
        this.testClass = testClass;
        this.declaring = declaring;
        this.names = names;
    }

    static TestId of(String id) {
        List<String> segments = segments(id);
        String testClass = null;
        String runner = null;
        StringBuilder declaring = new StringBuilder();
        List<String> names = new ArrayList<>();
        for (String segment : segments) {
            int colon = segment.indexOf(':');
            String type = colon < 0 ? "" : segment.substring(0, colon);
            String value = value(segment);
            if (testClass == null) {
                if (type.equals("class") || type.equals("class-template") || type.equals("spec") || type.equals("runner")) {
                    testClass = value;
                    runner = type.equals("runner") ? value : null;
                    declaring.append(value);
                }
            } else if (type.equals("nested-class") || type.equals("nested-class-template")) {
                declaring.append('$').append(value);
            } else if (type.equals("fq-nested-class")) {
                // One the class inherits, by the binary name it has in its supertype.
                declaring.append('$').append(value.substring(value.lastIndexOf('$') + 1));
            } else if (type.equals("class") && value.startsWith(declaring + "$")) {
                declaring.setLength(0);
                declaring.append(value);
            } else {
                names.add(value);
            }
        }
        if (testClass == null) {
            String under = segments.size() > 1 ? value(segments.get(1)) : id;
            for (String segment : segments.subList(Math.min(2, segments.size()), segments.size())) {
                names.add(value(segment));
            }
            return new TestId(under, under, names);
        }
        if (runner != null && !names.isEmpty()) {
            // A suite's runner is no class to read: each of its tests names its own.
            String last = names.get(names.size() - 1);
            int open = last.lastIndexOf('(');
            String own = open < 0 || !last.endsWith(")") ? "" : last.substring(open + 1, last.length() - 1);
            if (own.indexOf('.') > 0 && own.chars().allMatch(c -> c == '.' || Character.isJavaIdentifierPart(c))) {
                int nested = own.indexOf('$');
                return new TestId(nested > 0 && !own.equals(runner) ? own.substring(0, nested) : own, own, List.of(last.substring(0, open)));
            }
        }
        return new TestId(testClass, declaring.toString(), names);
    }

    /** The test classes a set-up record names: the class that ended and the one that began. */
    static List<String> setUpClasses(String recordId) {
        List<String> classes = new ArrayList<>();
        for (String uid : recordId.substring(MapFiles.CLASS_SCOPED_RECORD_PREFIX.length()).split("\\|(?=\\[engine:)")) {
            String testClass = of(uid).testClass;
            if (!testClass.isEmpty() && !classes.contains(testClass)) {
                classes.add(testClass);
            }
        }
        return classes;
    }

    /** {@code com.acme.FooTest.adds()}, with an invocation or a dynamic test after {@code >}. */
    String display() {
        return names.isEmpty() ? declaring : declaring + "." + String.join(" > ", names);
    }

    /**
     * The test's class, or one it is nested in, whose name is {@code asked} or ends in it; null when
     * none is. Nested classes are told by a dot, as {@code asked} has to.
     */
    String enclosing(String asked) {
        for (int end = declaring.indexOf('$', declaring.lastIndexOf('.') + 2);; end = declaring.indexOf('$', end + 1)) {
            String outer = end < 0 ? declaring : declaring.substring(0, end);
            if (Lookup.endsWithName(Lookup.dotted(outer), asked)) {
                return outer;
            }
            if (end < 0) {
                return null;
            }
        }
    }

    /** Whether one of the test's names is {@code method}, given with or without its parameters. */
    boolean hasName(String method) {
        return names.stream().anyMatch(name -> name.equals(method) || bare(name).equals(method));
    }

    /** A method's name without its parameters, or an invocation's without its index. */
    private static String bare(String name) {
        for (int i = 1; i < name.length(); i++) {
            if (name.charAt(i) == '(' || name.charAt(i) == '[') {
                return name.substring(0, i);
            }
        }
        return name;
    }

    private static String value(String segment) {
        return decode(segment.substring(segment.indexOf(':') + 1));
    }

    /** The id's segments without their brackets, by depth: not every engine escapes one inside a value. */
    private static List<String> segments(String id) {
        List<String> segments = new ArrayList<>();
        int depth = 0;
        int start = -1;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (c == '[' && depth++ == 0) {
                start = i + 1;
            } else if (c == ']' && depth > 0 && --depth == 0) {
                segments.add(id.substring(start, i));
            }
        }
        if (depth > 0) {
            // A value with a bracket of its own that nothing closes: the rest is its text.
            segments.add(id.substring(start, id.endsWith("]") ? id.length() - 1 : id.length()));
        }
        return segments;
    }

    /** The JUnit Platform's escapes inside an id's segment undone. */
    private static String decode(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        return value.replace("%5B", "[").replace("%5D", "]").replace("%3A", ":").replace("%2F", "/").replace("%2B", "+").replace("%25", "%");
    }
}
