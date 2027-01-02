package io.github.zeuspizza.yoriwake.mcp;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code yoriwake_select_tests}: which tests a selecting run of the pending change, plus what the call adds, would
 * run, and why. Its answer never looks narrower than the run: a failure is a tool error, a full run
 * has no list, and whatever only the run can add is named with {@code complete: false}.
 */
final class SelectTestsTool {

    private SelectTestsTool() {
    }

    private static final List<String> ARGUMENTS = Arrays.asList("files", "classes", "patch", "base", "testTask", "limit");

    static Map<String, Object> definition() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("files", BuildQuery.map("type", "array", "items", BuildQuery.map("type", "string"),
                "description", "Paths that join the pending change, relative to the build's root or the repository."));
        properties.put("classes", BuildQuery.map("type", "array", "items", BuildQuery.map("type", "string"),
                "description", "Fully qualified classes whose source files join the pending change."));
        properties.put("patch", BuildQuery.map("type", "string",
                "description", "A unified diff whose files join the pending change."));
        properties.put("base", BuildQuery.map("type", "string",
                "description", "The commit or branch to compare against, as the selecting run's base."));
        properties.put("testTask", BuildQuery.map("type", "string",
                "description", "Only test tasks (Gradle) or test executions (Maven) of this name."));
        properties.put("limit", BuildQuery.map("type", "integer", "minimum", 1L,
                "description", "At most this many tests per task in the answer (default " + ServeEntry.DEFAULT_LIMIT + ")."));
        Map<String, Object> input = BuildQuery.map("type", "object", "properties", properties, "additionalProperties", false);
        Map<String, Object> output = BuildQuery.map("type", "object",
                "properties", BuildQuery.map(
                        "tasks", BuildQuery.map("type", "array", "items", BuildQuery.map("type", "object")),
                        "unanswered", BuildQuery.map("type", "array", "items", BuildQuery.map("type", "string")),
                        "complete", BuildQuery.map("type", "boolean"),
                        "runCommand", BuildQuery.map("type", Arrays.asList("string", "null")),
                        "fullAnswer", BuildQuery.map("type", "string")),
                "required", Arrays.asList("tasks", "unanswered", "complete", "runCommand"));
        return BuildQuery.map(
                "name", ServeEntry.TOOL,
                "title", "Which tests does this change need?",
                "description", DESCRIPTION,
                "inputSchema", input,
                "outputSchema", output,
                // Not read-only: a call runs the build's own scripts, which can do anything the build can.
                "annotations", BuildQuery.map("readOnlyHint", false, "destructiveHint", false,
                        "idempotentHint", true, "openWorldHint", true));
    }

    /** Runs the query for {@code arguments} against {@code build}; every failure is a tool error. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> call(BuildQuery build, Object arguments) {
        if (!(arguments instanceof Map)) {
            return toolError("arguments must be an object", null);
        }
        Map<String, Object> args = (Map<String, Object>) arguments;
        for (String name : args.keySet()) {
            if (!ARGUMENTS.contains(name)) {
                return toolError("unknown argument '" + name + "'; the build is fixed when the server starts", null);
            }
        }
        BuildQuery.Request request;
        int limit;
        try {
            request = new BuildQuery.Request(strings(args, "files"), strings(args, "classes"),
                    string(args, "patch", true), string(args, "base", false), string(args, "testTask", false));
            limit = limit(args.get("limit"), ServeEntry.DEFAULT_LIMIT);
            // The one value that reaches the command line: a ref's characters only, none cmd.exe reads
            // (so no ^: HEAD~1, not HEAD^).
            if (request.base != null && !request.base.matches("[A-Za-z0-9._/~@{}:+-]+")) {
                throw new IllegalArgumentException("base must be a commit or branch name, not '" + request.base + "'");
            }
        } catch (IllegalArgumentException invalid) {
            return toolError(invalid.getMessage(), null);
        }
        if (build == null) {
            return toolError("the server found no Gradle or Maven build where it started; start it in the project", null);
        }
        BuildQuery.Answers answers;
        try {
            answers = build.run(request);
        } catch (BuildQuery.Failure failure) {
            return toolError(told(failure), null);
        }
        String mismatch = otherVersion(build, answers);
        return mismatch != null ? toolError(mismatch, null) : answer(build, request, answers, limit);
    }

    /** The reason, and what the build printed last only in a block that says whose words they are. */
    private static String told(BuildQuery.Failure failure) {
        String[] lines = failure.getMessage().split("\n");
        return UntrustedText.plain(lines[0]) + (lines.length == 1 ? "" : "\n" + UntrustedText.fence(Arrays.asList(lines).subList(1, lines.length)));
    }

    /** What to say when this jar and the build's plugin are not one version, or null when they are. */
    static String otherVersion(BuildQuery build, BuildQuery.Answers answers) {
        String own = ownVersion();
        for (Map<String, Object> task : answers.tasks) {
            Object version = task.get("pluginVersion");
            if (!"unknown".equals(own) && !own.equals(version)) {
                return "this server is version " + own + " but the build's plugin is " + version
                        + "; run " + build.setupCommand() + " and restart the server";
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> answer(BuildQuery build, BuildQuery.Request request, BuildQuery.Answers answers, int limit) {
        if (answers.tasks.isEmpty() && answers.unanswered.isEmpty()) {
            return toolError(request.testTask == null ? "the build has no test task yoriwake answers for"
                    : "no test task of the build is named '" + request.testTask + "'", null);
        }
        boolean complete = answers.unanswered.isEmpty();
        List<String> everything = new ArrayList<>();
        List<String> toRun = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        List<String> unresolved = new ArrayList<>();
        boolean truncated = false;
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (Map<String, Object> task : answers.tasks) {
            String path = String.valueOf(task.get("task"));
            boolean all = "everything".equals(task.get("run"));
            if (all) {
                everything.add(path);
                toRun.add(path);
            } else if (task.get("tests") instanceof List && !((List<Object>) task.get("tests")).isEmpty()
                    || Boolean.FALSE.equals(task.get("complete"))) {
                // An open answer may run tests no list names (a new test class), so its task runs too.
                toRun.add(path);
            }
            if (Boolean.FALSE.equals(task.get("complete"))) {
                complete = false;
                for (Object reason : (List<Object>) task.getOrDefault("incompleteReasons", new ArrayList<>())) {
                    if (!reasons.contains(reason)) {
                        reasons.add(String.valueOf(reason));
                    }
                }
            }
            Object inputs = task.get("inputs");
            if (inputs instanceof Map) {
                for (Object name : (List<Object>) ((Map<String, Object>) inputs).getOrDefault("unresolved", new ArrayList<>())) {
                    if (!unresolved.contains(name)) {
                        unresolved.add(String.valueOf(name));
                    }
                }
            }
            Map<String, Object> listed = build.handedOn(task);
            if (listed.get("tests") instanceof List && ((List<Object>) listed.get("tests")).size() > limit) {
                listed.put("tests", new ArrayList<>(((List<Object>) listed.get("tests")).subList(0, limit)));
                listed.put("truncated", true);
                listed.put("complete", false);
                truncated = true;
                complete = false;
            }
            tasks.add(listed);
        }
        if (!answers.unanswered.isEmpty()) {
            reasons.add("every test of a project without an answer runs, which the run command leaves out: "
                    + String.join(", ", answers.unanswered));
        }
        // Nothing to run is said as such, never as a command that names no task.
        String runCommand = toRun.isEmpty() ? null : build.runCommand(toRun, request.base, answers);
        Map<String, Object> structured = BuildQuery.map(
                "tasks", tasks, "unanswered", answers.unanswered, "complete", complete, "runCommand", runCommand);
        String first;
        if (!everything.isEmpty()) {
            first = "FULL RUN: every test of " + String.join(", ", everything) + " runs";
        } else if (!complete) {
            first = "INCOMPLETE: the selecting run also runs " + (reasons.isEmpty() ? "what the cut list leaves out" : String.join("; ", reasons));
        } else {
            first = "COMPLETE: the selecting run runs the listed tests";
        }
        StringBuilder text = new StringBuilder("Nothing has run yet. ").append(first).append('\n')
                .append(runCommand == null ? "Run: nothing; no test of an answered task reaches the change" : "Run: " + runCommand).append('\n');
        String uncovered = Uncovered.line(build, request, answers);
        if (uncovered != null) {
            text.append(uncovered).append('\n');
        }
        if (truncated) {
            Map<String, Object> full = BuildQuery.map(
                    "tasks", answers.tasks.stream().map(build::handedOn).collect(java.util.stream.Collectors.toList()), "unanswered", answers.unanswered, "complete", complete, "runCommand", runCommand);
            File last = build.lastAnswer();
            try {
                last.getParentFile().mkdirs();
                File partial = new File(last.getParentFile(), last.getName() + ".part");
                Files.write(partial.toPath(), Json.write(full).getBytes(StandardCharsets.UTF_8));
                Files.move(partial.toPath(), last.toPath(), StandardCopyOption.REPLACE_EXISTING);
                structured.put("fullAnswer", last.getAbsolutePath());
                text.append("The list is cut at ").append(limit).append(" tests per task; the full answer is in ")
                        .append(last.getAbsolutePath()).append('\n');
            } catch (IOException e) {
                text.append("The list is cut at ").append(limit).append(" tests per task, and the full answer could not be saved: ")
                        .append(e).append('\n');
            }
        }
        text.append(Json.write(structured));
        Map<String, Object> result = BuildQuery.map(
                "content", List.of(BuildQuery.map("type", "text", "text", text.toString())),
                "structuredContent", structured,
                "isError", false);
        if (!unresolved.isEmpty()) {
            // An agent that asked about a class must not read "no tests" as its answer.
            result.put("isError", true);
            result.put("content", List.of(BuildQuery.map("type", "text", "text",
                    "No project's sources hold " + String.join(", ", unresolved) + "; the answer below does not cover them.\n" + text)));
        }
        return result;
    }

    static Map<String, Object> toolError(String message, Map<String, Object> structured) {
        Map<String, Object> result = BuildQuery.map(
                "content", List.of(BuildQuery.map("type", "text", "text", message)),
                "isError", true);
        if (structured != null) {
            result.put("structuredContent", structured);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    static List<String> strings(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value == null) {
            return new ArrayList<>();
        }
        if (!(value instanceof List)) {
            throw new IllegalArgumentException("'" + name + "' must be an array of strings");
        }
        List<String> found = new ArrayList<>();
        for (Object item : (List<Object>) value) {
            if (!(item instanceof String)) {
                throw new IllegalArgumentException("'" + name + "' must be an array of strings");
            }
            found.add(checked(name, (String) item));
        }
        return found;
    }

    static String string(Map<String, Object> args, String name, boolean multiline) {
        Object value = args.get(name);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String)) {
            throw new IllegalArgumentException("'" + name + "' must be a string");
        }
        // A patch is written to a file and never reaches a command line, so it may hold anything.
        return multiline ? (String) value : checked(name, (String) value);
    }

    /**
     * A value that starts with '-', or holds a line break or NUL, could be read as a build tool's own
     * switch (a property that narrows the answer, an init script that runs code): refused before
     * anything starts.
     */
    private static String checked(String name, String value) {
        if (value.isEmpty() || value.startsWith("-") || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("'" + name + "' value " + Json.write(value)
                    + " is refused: empty, starting with '-', or holding a line break or NUL");
        }
        return value;
    }

    static Integer limit(Object value, Integer byDefault) {
        if (value == null) {
            return byDefault;
        }
        if (!(value instanceof Long) || (Long) value < 1 || (Long) value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("'limit' must be a positive integer");
        }
        return (int) (long) (Long) value;
    }

    /** Stands in for the manifest's version in tests, which run from classes. */
    static volatile String versionForTests;

    /** The plugin version this jar came with; "unknown" when run from classes. */
    static String ownVersion() {
        if (versionForTests != null) {
            return versionForTests;
        }
        String version = Main.class.getPackage().getImplementationVersion();
        return version == null ? "unknown" : version;
    }

    private static final String DESCRIPTION =
            "Which tests a selecting run of the pending change (every edit since the map's capture, plus "
                    + "the files, classes or patch given) would run, and the rule behind each. Runs no test, but "
                    + "runs the project's own build to compile and configure it (on Maven, to package it). Execute the answer's runCommand; "
                    + "never turn the list into --tests filters. complete: false is the normal state and means "
                    + "the run also runs tests the list cannot name (new test classes, pins by tag); a task with "
                    + "run: \"everything\" runs its whole suite and has no tests field. The answer covers what the "
                    + "build settles at configuration. Whether the tests pass is yoriwake_done_check's to say.";
}
