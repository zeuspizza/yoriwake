package io.github.zeuspizza.yoriwake.mcp.replay;

import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The decisions one step makes from what its builds left: whether the map may judge the commit,
 * whether a selecting run would have run a test, and each re-run's result for a test id.
 */
final class Step {

    private static final Pattern CLASS = Pattern.compile("\\[class:([^\\]]+)\\]");
    // fq-: how JUnit 5.14.5 and 6.2 name a nested class declared in a supertype, by its binary name.
    private static final Pattern NESTED = Pattern.compile("\\[(?:nested-class:|fq-nested-class:(?:[^\\]]*\\$)?)([^\\]]+)\\]");
    private static final Pattern METHOD = Pattern.compile("\\[(?:method|test-template|test-factory):([^\\]]+)\\]");

    private Step() {
    }

    /**
     * The index in {@code chain} of the commit the map may judge step {@code k} from, or -1 when it
     * may not. The map must have been captured at a commit before {@code k} on the chain, and every
     * step after that one must have left it current: a build that did not compile, or a full run
     * that found nothing to record anew ({@code leftMapCurrent}). Otherwise the map is older than
     * real use would have it, and judging from it would flatter or wrong the step.
     */
    static int datedBase(String captureCommit, List<String> chain, int k, IntPredicate leftMapCurrent) {
        if (captureCommit == null) {
            return -1;
        }
        int at = chain.subList(0, k).lastIndexOf(captureCommit);
        if (at < 0) {
            return -1;
        }
        for (int step = at + 1; step < k; step++) {
            if (!leftMapCurrent.test(step)) {
                return -1;
            }
        }
        return at;
    }

    /**
     * Why a task's step cannot be judged, or null when it can: the plugin declined the task (a
     * guest's own selection would make its "full" run a subset), its tests did not run, its map was
     * not dated for this commit ({@code datedBase} below 0), or there is no prediction to judge.
     */
    static String notJudged(Map<String, Object> trialTask, int datedBase, Map<String, Object> answer, String queryError) {
        if ("declined".equals(trialTask.get("state"))) {
            return "guest-selection";
        }
        if (trialTask.get("tests") == null) {
            return "not-executed";
        }
        if (datedBase < 0) {
            return "map-not-dated";
        }
        if (answer == null) {
            return queryError == null ? "no-prediction" : "no-prediction: " + queryError;
        }
        return null;
    }

    /**
     * Whether the query's answer, or one of its variants, runs the test: a full run, the listed
     * tests, or a class only the run can add.
     */
    @SuppressWarnings("unchecked")
    static boolean selected(Map<String, Object> answer, String id) {
        if (Boolean.TRUE.equals(answer.get("fullRun"))) {
            return true;
        }
        Object tests = answer.get("tests");
        if (tests instanceof List) {
            // An answer lists each test with its verdict; a variant of it, by its id alone.
            for (Object test : (List<Object>) tests) {
                Object listed = test instanceof Map ? ((Map<String, Object>) test).get("id") : test;
                if (id.equals(listed)) {
                    return true;
                }
            }
        }
        String className = className(id);
        Object also = answer.get("alsoRuns");
        if (className != null && also instanceof Map) {
            for (String key : List.of("notInMapClasses", "changedTestClasses")) {
                Object classes = ((Map<String, Object>) also).get(key);
                if (classes instanceof List) {
                    for (Object c : (List<Object>) classes) {
                        if (className.equals(c) || className.startsWith(c + "$")) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /** The class the test runs under, nested classes joined by {@code $}; null when the id has none. */
    static String className(String id) {
        Matcher top = CLASS.matcher(id);
        if (!top.find()) {
            return null;
        }
        StringBuilder name = new StringBuilder(top.group(1));
        Matcher nested = NESTED.matcher(id);
        while (nested.find()) {
            name.append('$').append(nested.group(1));
        }
        return name.toString();
    }

    /**
     * The class a build's own filter names to run the test alone: as {@link #className}, but without
     * a nested class declared in a supertype, whose test Gradle 9 finds by the subclass only.
     */
    static String filterClass(String id) {
        int inherited = id.indexOf("/[fq-nested-class:");
        return className(inherited < 0 ? id : id.substring(0, inherited));
    }

    /** The method part of the id as written there, such as {@code adds()}; null for a class-level id. */
    static String method(String id) {
        Matcher method = METHOD.matcher(id);
        return method.find() ? method.group(1) : null;
    }

    /** The {@code --tests} filter that runs the test alone: its class, and its method by name. */
    static String filter(String id) {
        String className = filterClass(id);
        String method = method(id);
        if (className == null) {
            return null;
        }
        int paren = method == null ? -1 : method.indexOf('(');
        return method == null ? className : className + "." + (paren < 0 ? method : method.substring(0, paren));
    }

    /**
     * The re-run's result for {@code id} from the trial's per-test lines ({@code result \t class \t
     * name}): failed when any matching line failed, passed when one passed, else no result. None
     * for a nested class declared in a supertype: a line names the declaring class, so it does not
     * say which subclass ran the test.
     */
    static Classify.Outcome outcome(List<String> trialTests, String id) {
        String className = className(id);
        String method = method(id);
        // The trial writes Gradle's name for the test, which spells parameter types by their simple
        // name and adds [n] for each invocation of a parameterized or factory test; the id has the
        // full names. The method's name is what both agree on.
        String name = method == null ? null : method.indexOf('(') < 0 ? method : method.substring(0, method.indexOf('('));
        boolean passed = false;
        for (String line : trialTests) {
            String[] fields = line.split("\t", -1);
            if (fields.length < 3 || !fields[1].equals(className) || (name != null && !sameMethod(fields[2], name))) {
                continue;
            }
            if (fields[0].equals("FAILURE")) {
                return Classify.Outcome.FAILED;
            }
            passed |= fields[0].equals("SUCCESS");
        }
        return passed ? Classify.Outcome.PASSED : Classify.Outcome.NO_RESULT;
    }

    private static boolean sameMethod(String reported, String name) {
        return reported.equals(name) || reported.startsWith(name + "(") || reported.startsWith(name + "[");
    }
}
