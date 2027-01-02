package io.github.zeuspizza.yoriwake.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The changed classes no recorded test of the build executes, from the {@code changedCode} of its answers.
 * The rule is the plugin's own ({@code ChangedCode.uncovered}), which this jar cannot call; both are held
 * to the cases of {@code uncovered-cases.json}.
 */
final class Uncovered {

    private Uncovered() {
    }

    private static final int NAMED = 3;

    /** One line for the answer's text, or null when no class is named. */
    static String line(BuildQuery build, BuildQuery.Request request, BuildQuery.Answers answers) {
        // A test task that was not asked, or that nothing watches, may run any of them.
        boolean open = request.testTask != null || !answers.unanswered.isEmpty() || answers.testTasks.size() != answers.tasks.size()
                || !answers.leftOut.isEmpty();
        TreeMap<String, List<Map<String, Object>>> found = open ? new TreeMap<>() : of(answers.reached);
        if (found.isEmpty()) {
            return null;
        }
        TreeSet<String> commits = new TreeSet<>();
        TreeSet<String> bases = new TreeSet<>();
        found.values().forEach(said -> said.forEach(answer -> {
            commits.add(shortened(String.valueOf(answer.get("mapCommit"))));
            bases.add(String.valueOf(answer.get("base")));
        }));
        List<String> names = new ArrayList<>(found.keySet());
        List<String> commands = new ArrayList<>();
        bases.forEach(base -> commands.add(build.coverageCommand(base, answers)));
        return "UNCOVERED: " + names.size() + (names.size() == 1 ? " changed class" : " changed classes") + " no recorded test executes ("
                + (commits.size() == 1 ? "map at " : "maps at ") + String.join(", ", commits) + "): "
                + String.join(", ", names.subList(0, Math.min(NAMED, names.size())))
                + (names.size() > NAMED ? " and " + (names.size() - NAMED) + " more, in changedCode" : "")
                + ". Which lines: " + String.join("; ", commands);
    }

    private static String shortened(String commit) {
        return commit.substring(0, Math.min(12, commit.length()));
    }

    /** Each such class, with the answers that say no test of their task executed it. */
    @SuppressWarnings("unchecked")
    static TreeMap<String, List<Map<String, Object>>> of(List<Map<String, Object>> answers) {
        TreeMap<String, List<Map<String, Object>>> negative = new TreeMap<>();
        TreeSet<String> spokenFor = new TreeSet<>();
        for (Map<String, Object> answer : answers) {
            if (!(answer.get("changedCode") instanceof List)) {
                return new TreeMap<>();
            }
            for (Map<String, Object> entry : (List<Map<String, Object>>) answer.get("changedCode")) {
                String name = String.valueOf(entry.get("class"));
                if ("class-not-executed".equals(entry.get("state"))) {
                    negative.computeIfAbsent(name, ignored -> new ArrayList<>()).add(answer);
                } else if (!"new-since-recording".equals(entry.get("reason"))) {
                    spokenFor.add(name);
                }
            }
        }
        negative.keySet().removeAll(spokenFor);
        negative.entrySet().removeIf(each -> answers.stream().anyMatch(answer -> !names(answer).contains(each.getKey()) && !holdsNoTest(answer)
                && each.getValue().stream().anyMatch(said -> !Objects.equals(said.get("mapCommit"), answer.get("mapCommit")))));
        return negative;
    }

    /** Whether the answer is of a task without a test: it has no map, and judged nothing for that alone. */
    private static boolean holdsNoTest(Map<String, Object> answer) {
        return answer.get("mapCommit") == null && names(answer).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static List<String> names(Map<String, Object> answer) {
        List<String> names = new ArrayList<>();
        ((List<Map<String, Object>>) answer.get("changedCode")).forEach(entry -> names.add(String.valueOf(entry.get("class"))));
        return names;
    }
}
