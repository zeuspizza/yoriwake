package io.github.zeuspizza.yoriwake.mcp;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Whether somebody who changed the code may say that the tests pass: runs the safe selection over
 * every test task of the build, and believes that run's own answers alone. Whatever is missing or in
 * doubt is a no. It never says yes of a run it did not start.
 */
final class DoneCheck {

    /** Far more than a full run of a large suite takes; a run that hangs ends some day. */
    static final long TIMEOUT_MILLIS = 5_300_000;

    /** How many names a sentence lists, and how many failed tests the block. */
    private static final int NAMED = 5;
    private static final int FAILED = 20;
    private static final int LONGEST_NAME = 100;

    /** What a build tool's command line can hold on every system, cmd.exe among them. */
    private static final String PLAIN_NAME = "[A-Za-z0-9_.-]+";

    private static final String NAME_THE_PROFILE = "; name the profile in .mvn/maven.config or MAVEN_ARGS and check again";

    private DoneCheck() {
    }

    /** The answer, in the words to pass on, and whether there is one at all. */
    static final class Result {
        final boolean done;
        /** Whether the check could judge: its tests ran to their end, or the build failed before them. */
        final boolean ran;
        final String statement;
        final List<String> reasons;
        final List<Map<String, Object>> tasks;
        /** Written by the build and its tests, for {@link UntrustedText} alone. */
        final List<String> output;

        Result(boolean done, boolean ran, String statement, List<String> reasons, List<Map<String, Object>> tasks, List<String> output) {
            this.done = done;
            this.ran = ran;
            this.statement = statement;
            // Names of the build's own stand in both, and its scripts may give them any character.
            this.reasons = new ArrayList<>();
            reasons.forEach(reason -> this.reasons.add(UntrustedText.plain(reason)));
            this.tasks = tasks;
            this.output = output;
        }

        int exitCode() {
            return done ? 0 : ran ? 1 : 2;
        }

        Map<String, Object> structured() {
            Map<String, Object> answer = BuildQuery.map("done", done, "ran", ran, "statement", statement, "reasons", reasons, "tasks", tasks);
            if (!output.isEmpty()) {
                answer.put("untrustedOutput", UntrustedText.fence(output));
            }
            return answer;
        }

        String text() {
            StringBuilder text = new StringBuilder(statement).append('\n');
            for (String reason : reasons) {
                text.append("- ").append(reason).append('\n');
            }
            if (!output.isEmpty()) {
                text.append(UntrustedText.fence(output)).append('\n');
            }
            return text.toString();
        }
    }

    static Result run(BuildQuery build) {
        if (build == null) {
            return unjudged("there is no Gradle or Maven build where it started", List.of());
        }
        try (RunLock lock = RunLock.take(build.directory())) {
            return lock == null ? unjudged("a yoriwake run is in progress in this build", List.of()) : locked(build);
        } catch (IOException e) {
            return unjudged("its lock could not be taken: " + e, List.of());
        }
    }

    private static Result locked(BuildQuery build) {
        BuildQuery.Answers asked;
        StoredTree asking = found(build);
        try {
            asked = build.testTasks(TIMEOUT_MILLIS);
        } catch (BuildQuery.BuildFailed failed) {
            StoredTree now = found(build);
            // An edit while the build was failing is none it failed on.
            record(build, now, false, asking == null || now == null || !asking.fingerprint.equals(now.fingerprint));
            return failed(List.of(failed.reason), List.of(), failed.lines);
        } catch (BuildQuery.Failure failure) {
            return unjudged(failure.getMessage(), List.of());
        }
        String mismatch = SelectTestsTool.otherVersion(build, asked);
        if (mismatch != null) {
            return unjudged(mismatch, List.of());
        }
        File stranger = build.stranger(asked);
        if (stranger != null) {
            return unjudged("the build at " + build.root + " does not hold the project at " + stranger, List.of());
        }
        if (asked.tasks.isEmpty()) {
            return unjudged("the build has no test task yoriwake answers for", List.of());
        }
        Set<String> names = new TreeSet<>();
        for (BuildQuery.TestTask task : asked.testTasks) {
            names.add(nameOf(task.name));
        }
        if (build.host == BuildQuery.Host.GRADLE) {
            for (String name : names) {
                if (!name.matches(PLAIN_NAME)) {
                    return unjudged("a test task has a name no command line can hold on every system: " + UntrustedText.plain(name), List.of());
                }
            }
        }
        File answers = null;
        try {
            answers = Files.createTempDirectory("yoriwake-done").toFile();
            build.scratch = answers;
            // Taken after the query, which compiles, so what that writes into the tree is no edit.
            File base = asked.root == null ? build.root : new File(asked.root);
            TreeState before = TreeState.of(base, asked.buildOutput);
            UnbuiltModules unbuilt = UnbuiltModules.in(build.directory());
            unbuilt.judge(base, before, asked, mapCommits(asked));
            BuildQuery.Ended ended = build.execute(build.safeRun(names, answers), TIMEOUT_MILLIS);
            TreeState after = TreeState.of(base, asked.buildOutput);
            Set<String> moved = after.movedSince(before);
            Result result = judge(build.host, asked, names, ended, moved, read(answers), skipped(answers));
            record(build, new StoredTree(base, asked.buildOutput, after), result.done, !moved.isEmpty());
            if (result.done) {
                settle(unbuilt);
            }
            return result;
        } catch (BuildQuery.Failure failure) {
            return unjudged(failure.getMessage(), List.of());
        } catch (IOException e) {
            return unjudged("the project's files could not be read: " + e.getMessage(), List.of());
        } finally {
            BuildQuery.delete(answers);
        }
    }

    /**
     * What a check that could judge leaves beside the jar: the files as its run left them, whether it said
     * yes, and whether they moved under it, so that it ran on others.
     */
    static final String RECORD = "last-done-check.json";

    /** Beside the jar that runs, wherever the build put it, as the hook looks beside the same one. */
    private static File recordOf(BuildQuery build) {
        try {
            File running = new File(DoneCheck.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return new File(running.isFile() ? running.getParentFile() : build.directory(), RECORD);
        } catch (URISyntaxException e) {
            return new File(build.directory(), RECORD);
        }
    }

    /** The files as they are, before the build says which directories it writes; null when they cannot be read. */
    private static StoredTree found(BuildQuery build) {
        try {
            Map<String, Object> last = StoredTree.readFile(recordOf(build));
            StoredTree tree = last == null ? null : StoredTree.read(last.get("tree"));
            // Those it named last time.
            return tree != null && tree.root.getCanonicalFile().equals(build.root.getCanonicalFile()) ? tree.fresh() : StoredTree.of(build.root, List.of());
        } catch (IOException unreadable) {
            return null;
        }
    }

    private static void record(BuildQuery build, StoredTree tree, boolean done, boolean moved) {
        if (tree == null) {
            return;
        }
        try {
            StoredTree.write(recordOf(build), BuildQuery.map("version", 1, "done", done, "moved", moved, "tree", tree.structured()));
        } catch (IOException unwritten) {
            // The answer stands without it; whoever asks later finds no check of these files.
        }
    }

    private static void settle(UnbuiltModules unbuilt) {
        try {
            unbuilt.settle();
        } catch (IOException unwritten) {
            // This answer stands; the next one with the profile off is still a no.
        }
    }

    /** Each answer the run left, by its file's name; one that cannot be read is null, as a missing one. */
    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> read(File directory) {
        Map<String, Map<String, Object>> answers = new TreeMap<>();
        File[] files = directory.listFiles((dir, name) -> name.endsWith(".json"));
        for (File file : files == null ? new File[0] : files) {
            Object answer = null;
            try {
                answer = Json.parse(Files.readString(file.toPath()));
            } catch (IOException | RuntimeException unreadable) {
                // Said of its task below.
            }
            answers.put(file.getName(), answer instanceof Map ? (Map<String, Object>) answer : null);
        }
        return answers;
    }

    /** Why Gradle skipped a task, by the task's path; one that is missing here was not skipped but never came up. */
    private static Map<String, String> skipped(File directory) throws IOException {
        Map<String, String> skipped = new TreeMap<>();
        File file = new File(directory, "skipped.tsv");
        for (String line : file.isFile() ? Files.readAllLines(file.toPath()) : List.<String>of()) {
            int tab = line.indexOf('\t');
            if (tab > 0) {
                skipped.put(line.substring(0, tab), line.substring(tab + 1));
            }
        }
        return skipped;
    }

    /** The commits the build's maps were recorded at. */
    private static Set<String> mapCommits(BuildQuery.Answers asked) {
        Set<String> commits = new TreeSet<>();
        for (Map<String, Object> task : asked.tasks) {
            if (task.get("mapCommit") != null) {
                commits.add(String.valueOf(task.get("mapCommit")));
            }
        }
        return commits;
    }

    /** The parts of the answer, gathered task by task. */
    private static final class Judged {
        final List<String> reasons = new ArrayList<>();
        final List<Map<String, Object>> tasks = new ArrayList<>();
        final List<String> failed = new ArrayList<>();
        final List<String> skipped = new ArrayList<>();
        final List<String> declined = new ArrayList<>();
        final List<String> unreached = new ArrayList<>();
        /** Those already refused as Develocity's. */
        final Set<String> elsewhere = new HashSet<>();
        int passed;
        long executed;
        long aborted;
        long leftOut;
        long notExecuted;
        long retried;
        boolean countUnknown;
    }

    /**
     * What a run that ended says, from {@code asked}, the tasks the build has, and {@code run}, what each
     * left. {@code names} are those the run was asked for, {@code skipped} the tasks Gradle skipped and why.
     */
    static Result judge(BuildQuery.Host host, BuildQuery.Answers asked, Set<String> names, BuildQuery.Ended ended, Set<String> moved, Map<String, Map<String, Object>> run, Map<String, String> skipped) {
        Judged judged = new Judged();
        if (ended.exit != 0) {
            judged.reasons.add("the build failed (exit " + ended.exit + ")");
        }
        if (!moved.isEmpty()) {
            judged.reasons.add((moved.size() == 1 ? "a file" : moved.size() + " files") + " changed during the check; have git ignore what the tests write");
        }
        if (!asked.leftOut.isEmpty()) {
            judged.reasons.add("Maven left out modules (-pl or -rf): " + list(asked.leftOut));
        }
        // Maven asks every module it builds, so one without an answer failed on the way, which `-fn` passes over.
        List<String> unbuilt = host == BuildQuery.Host.MAVEN ? new ArrayList<>(asked.unanswered) : new ArrayList<>();
        unbuilt.removeAll(asked.leftOut);
        if (!unbuilt.isEmpty()) {
            judged.reasons.add("Maven could not build modules: " + list(unbuilt));
        }
        if (!asked.changedUnbuilt.isEmpty()) {
            judged.reasons.add("the change is in modules whose Maven profile is off, so their tests did not run: " + list(asked.changedUnbuilt) + NAME_THE_PROFILE);
        }
        if (!asked.unknownUnbuilt.isEmpty()) {
            judged.reasons.add("nothing tells whether modules changed whose Maven profile is off, and their tests did not run: " + list(asked.unknownUnbuilt) + NAME_THE_PROFILE);
        }
        Set<String> expected = new HashSet<>();
        for (BuildQuery.TestTask task : asked.testTasks) {
            expected.add(task.file);
            Map<String, Object> answer = run.get(task.file);
            if (answer != null) {
                judgeTask(task.name, answer, task.failuresIgnored, judged);
            } else if (task.unreached) {
                judged.unreached.add(task.name);
            } else if (!task.selectable && "SKIPPED".equals(skipped.get(task.name))) {
                // Of these Gradle says it, of one yoriwake watches its answer, and on Maven always that.
                judged.skipped.add(task.name);
            } else if (task.selectable || !"NO-SOURCE".equals(skipped.get(task.name))) {
                judged.reasons.add(task.name + " left no answer: it did not run, or its answer cannot be read");
            }
        }
        for (Map.Entry<String, Map<String, Object>> other : run.entrySet()) {
            if (!expected.contains(other.getKey())) {
                if (other.getValue() == null) {
                    judged.reasons.add("an answer cannot be read: " + other.getKey());
                } else {
                    // What its own build does with a failure is not known here.
                    judgeTask(other.getValue().get("task") + " (an included build's)", other.getValue(), true, judged);
                }
            }
        }
        for (String task : asked.chosenElsewhere) {
            if (names.contains(nameOf(task)) && !judged.elsewhere.contains(task)) {
                judged.reasons.add(elsewhere(task));
            }
        }
        if (judged.reasons.isEmpty() && judged.passed == 0 && judged.declined.isEmpty()) {
            List<String> besides = new ArrayList<>(judged.skipped);
            besides.addAll(judged.unreached);
            besides.addAll(asked.otherTestTasks);
            besides.addAll(asked.includedBuilds);
            besides.addAll(asked.profileModules);
            // With none of them the build holds no test at all.
            if (!besides.isEmpty()) {
                judged.reasons.add("no test ran that yoriwake can speak for: tests may be in " + list(besides));
            }
        }
        List<String> output = new ArrayList<>(judged.failed);
        moved.stream().limit(FAILED).forEach(path -> output.add("CHANGED " + path));
        output.addAll(ended.lines);
        return judged.reasons.isEmpty() ? passed(judged, asked)
                : failed(judged.reasons, judged.tasks, output);
    }

    @SuppressWarnings("unchecked")
    private static void judgeTask(String name, Map<String, Object> answer, boolean failuresIgnored, Judged judged) {
        if (Boolean.FALSE.equals(answer.get("ran"))) {
            String why = String.valueOf(answer.get("why"));
            if (why.equals("skipped")) {
                judged.skipped.add(name);
            } else if (why.equals("switched-off")) {
                judged.reasons.add(name + " was switched off for this run, by " + answer.get("by"));
            } else if (why.equals("filtered")) {
                judged.reasons.add(name + " ran only some of its tests, by " + answer.get("by"));
            } else if (why.equals("declined")) {
                // The build may ignore them on this run alone, as one that asks whether it is `--continue`.
                Boolean said = answer.get("failuresIgnored") instanceof Boolean ? (Boolean) answer.get("failuresIgnored") : null;
                judgeDeclined(name, String.valueOf(answer.get("by")), failuresIgnored ? Boolean.TRUE : said, judged);
            } else if (!why.equals("no-test-classes")) {
                judged.reasons.add(name + " did not run (" + why + ")");
            }
            return;
        }
        Map<String, Object> status = map(answer.get("status"));
        Map<String, Object> counts = map(answer.get("counts"));
        Map<String, Object> notRun = map(status.get("notRun"));
        String kind = status.get("kind") == null ? "no kind said" : String.valueOf(status.get("kind"));
        long failures = 0;
        for (Object each : answer.get("failures") instanceof List ? (List<Object>) answer.get("failures") : List.of()) {
            Map<String, Object> failure = map(each);
            if (!Boolean.TRUE.equals(failure.get("passedOnRetry"))) {
                failures++;
                if (judged.failed.size() < FAILED) {
                    judged.failed.add("FAILED " + failure.get("id") + " (" + failure.get("throwable") + ")");
                }
            }
        }
        boolean safe = kind.equals("safe-selection") || kind.equals("full-run");
        boolean passed = safe && failures == 0 && Boolean.TRUE.equals(status.get("taskPassed"));
        judged.tasks.add(BuildQuery.map("task", UntrustedText.plain(name), "kind", kind, "taskPassed", passed, "statement", String.valueOf(status.get("statement")), "failed", failures));
        if (passed) {
            judged.passed++;
        } else if (failures > 0) {
            judged.reasons.add(name + ": " + count(failures, "failure"));
        } else if (!safe) {
            Object by = status.get("bypass") == null ? status.get("filter") : status.get("bypass");
            judged.reasons.add(name + " did not run everything the change needs: " + kind + (by == null ? "" : " (" + UntrustedText.plain(String.valueOf(by)) + ")"));
        } else {
            judged.reasons.add(name + ": " + (Boolean.FALSE.equals(answer.get("complete")) ? "a failure may be missing from its answer (" + kinds(answer) + ")" : "it did not pass (" + UntrustedText.plain(String.valueOf(status.get("statement"))) + ")"));
        }
        judged.executed += number(counts.get("executed"));
        judged.aborted += number(counts.get("aborted"));
        judged.leftOut += number(notRun.get("count"));
        judged.notExecuted += number(notRun.get("notExecuted"));
        judged.retried += number(counts.get("passedOnRetry"));
        judged.countUnknown |= kind.equals("safe-selection") && notRun.get("count") == null;
    }

    /**
     * Its tests ran without yoriwake, so the build's exit code alone speaks for them, where it does:
     * {@code failuresIgnored} is null when nothing says.
     */
    private static void judgeDeclined(String name, String kind, Boolean failuresIgnored, Judged judged) {
        if (kind.startsWith("develocity")) {
            judged.elsewhere.add(name);
            judged.reasons.add(elsewhere(name));
        } else if (failuresIgnored == null) {
            judged.reasons.add(name + " ran without yoriwake, and nothing says whether the build ignores its failures");
        } else if (failuresIgnored) {
            judged.reasons.add(ignores(name));
        } else {
            judged.declined.add(name);
        }
    }

    private static String elsewhere(String task) {
        return "Develocity runs the tests of " + task + ", and may leave some out";
    }

    private static String ignores(String task) {
        return task + " ran without yoriwake, and the build ignores its failures, so nothing says whether it passed";
    }

    private static Result passed(Judged judged, BuildQuery.Answers asked) {
        StringBuilder text = new StringBuilder("Done check passed: ");
        if (judged.passed > 0) {
            text.append(count(judged.executed, "test")).append(" ran in ").append(count(judged.passed, "test task")).append(" and none failed; ")
                    .append(judged.countUnknown ? "how many were left out could not be counted" : judged.leftOut + " left out, as no change since the map reaches them")
                    .append('.');
        } else {
            text.append(judged.declined.isEmpty() ? "the build holds no test." : "yoriwake selected in no test task.");
        }
        if (judged.aborted > 0) {
            text.append(' ').append(judged.aborted).append(" of those that ran were ended by an assumption.");
        }
        if (judged.notExecuted > 0) {
            text.append(' ').append(count(judged.notExecuted, "selected test")).append(" did not execute: disabled, or never reached.");
        }
        if (judged.retried > 0) {
            text.append(' ').append(judged.retried).append(" failed first and passed on a retry.");
        }
        say(text, "Run without yoriwake, by the build's exit code alone", judged.declined);
        say(text, "Skipped by the build", judged.skipped);
        say(text, "Not part of `mvn verify`", judged.unreached);
        say(text, "Not built, as their Maven profile is off", asked.profileModules);
        say(text, "Not run, as they are no JVM test tasks", asked.otherTestTasks);
        say(text, "Tests of included builds not run", asked.includedBuilds);
        return new Result(true, true, text.toString(), List.of(), judged.tasks, List.of());
    }

    private static void say(StringBuilder text, String what, Collection<String> names) {
        if (!names.isEmpty()) {
            text.append(' ').append(what).append(": ").append(list(names)).append('.');
        }
    }

    private static Result failed(List<String> reasons, List<Map<String, Object>> tasks, List<String> output) {
        return new Result(false, true, "Done check failed: do not report that the tests pass. " + sentence(reasons.get(0))
                + (reasons.size() == 1 ? "" : " " + (reasons.size() - 1) + " more below."), reasons, tasks, output);
    }

    private static Result unjudged(String why, List<String> output) {
        // A build's own words, where it has any, only in the block.
        int lines = why.indexOf('\n');
        List<String> said = new ArrayList<>(output);
        if (lines >= 0) {
            said.addAll(List.of(why.substring(lines + 1).split("\n")));
        }
        String first = lines < 0 ? why : why.substring(0, lines).replaceAll("[;:] ?(its last lines:)?$", "");
        return new Result(false, false, "Done check could not judge, so nothing is verified: " + sentence(first), List.of(first), List.of(), said);
    }

    private static String sentence(String text) {
        return UntrustedText.plain(text) + (text.endsWith(".") ? "" : ".");
    }

    /** The task's name: what follows the last colon of a Gradle path. */
    private static String nameOf(String task) {
        return task.substring(task.lastIndexOf(':') + 1);
    }

    private static String kinds(Map<String, Object> answer) {
        Set<String> kinds = new TreeSet<>();
        if (answer.get("incomplete") instanceof List) {
            for (Object each : (List<?>) answer.get("incomplete")) {
                kinds.add(String.valueOf(map(each).get("kind")));
            }
        }
        return String.join(", ", kinds);
    }

    private static String list(Collection<String> names) {
        List<String> first = new ArrayList<>();
        names.stream().sorted().limit(NAMED).forEach(name -> first.add(quoted(name)));
        return String.join(", ", first) + (names.size() <= NAMED ? "" : " and " + (names.size() - NAMED) + " more");
    }

    /** A name the build gave, marked as one: a build script may name a task with a whole sentence. */
    private static String quoted(String name) {
        String plain = UntrustedText.plain(name).replace('"', '\'');
        return '"' + (plain.length() <= LONGEST_NAME ? plain : plain.substring(0, LONGEST_NAME) + "...") + '"';
    }

    private static String count(long of, String one) {
        return of + " " + one + (of == 1 ? "" : "s");
    }

    private static long number(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : new LinkedHashMap<>();
    }
}
