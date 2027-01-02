package io.github.zeuspizza.yoriwake.mcp;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * Runs the build's own query and reads its answers. Decides nothing itself: the plugin in the build
 * decides every answer, and this only starts it, waits, and gathers the files it wrote.
 *
 * <p>The build is fixed when the server starts. No request can name another directory, because every
 * call runs that directory's wrapper and build scripts.
 */
final class BuildQuery {

    /** Which build tool the root is, and so how the query runs. */
    enum Host { GRADLE, MAVEN }

    /** What a call asks; every value is checked before any process starts. */
    static final class Request {
        final List<String> files;
        final List<String> classes;
        final String patch;
        final String base;
        final String testTask;

        Request(List<String> files, List<String> classes, String patch, String base, String testTask) {
            this.files = files;
            this.classes = classes;
            this.patch = patch;
            this.base = base;
            this.testTask = testTask;
        }
    }

    /** A failure the caller reports as a tool error, never as an empty answer. */
    static class Failure extends Exception {
        Failure(String message) {
            super(message);
        }
    }

    /** The build ran and failed: what it printed last is apart from the reason, since any test may have written it. */
    static final class BuildFailed extends Failure {
        final String reason;
        final List<String> lines;

        BuildFailed(String reason, List<String> lines) {
            super(reason + (lines.isEmpty() ? "" : "; its last lines:\n" + String.join("\n", lines)));
            this.reason = reason;
            this.lines = lines;
        }
    }

    /** A build that ran to its end, and what it printed last. */
    static final class Ended {
        final int exit;
        final List<String> lines;

        Ended(int exit, List<String> lines) {
            this.exit = exit;
            this.lines = lines;
        }
    }

    /** One test task the query answers for, with what its own project says of it. */
    static final class TestTask {
        /** As the build names it, and by its project where two would share a name. */
        String name;
        final String project;
        /** What a run's answer of it is called, which no two tasks share. */
        final String file;
        final boolean selectable;
        /** Whether its failures do not fail the build. */
        final boolean failuresIgnored;
        /** Whether {@code mvn verify} does not come to it. */
        final boolean unreached;

        TestTask(String name, String project, String file, boolean selectable, boolean failuresIgnored, boolean unreached) {
            this.name = name;
            this.project = project;
            this.file = file;
            this.selectable = selectable;
            this.failuresIgnored = failuresIgnored;
            this.unreached = unreached;
        }
    }

    /**
     * The answer files a run left: one per test task, and one per project naming what it answers and what
     * it knows of the build beside. Each set holds what any project said.
     */
    static final class Answers {
        final List<Map<String, Object>> tasks;
        final List<String> unanswered;
        final List<TestTask> testTasks = new ArrayList<>();
        /** Those of {@link #tasks} a run of the whole build comes to. */
        final List<Map<String, Object>> reached = new ArrayList<>();
        /** Directories below the root whose untracked files are no change. */
        final TreeSet<String> buildOutput = new TreeSet<>();
        /** Test tasks whose failures do not fail the build, of projects without the plugin too. */
        final TreeSet<String> failuresIgnored = new TreeSet<>();
        /** Test tasks that run no JVM tests, such as Kotlin Multiplatform's for JavaScript. */
        final TreeSet<String> otherTestTasks = new TreeSet<>();
        final TreeSet<String> includedBuilds = new TreeSet<>();
        /** Modules of a Maven reactor this build is told to leave out. */
        final TreeSet<String> leftOut = new TreeSet<>();
        /** Modules only a Maven profile that is off adds, by directory. */
        final TreeSet<String> profileModules = new TreeSet<>();
        /** Those of {@link #profileModules} that hold a change, as {@link UnbuiltModules} finds them. */
        final TreeSet<String> changedUnbuilt = new TreeSet<>();
        /** Those of {@link #profileModules} of which nothing tells whether they changed. */
        final TreeSet<String> unknownUnbuilt = new TreeSet<>();
        /** Test tasks Develocity runs or chooses the tests of, or may. */
        final TreeSet<String> chosenElsewhere = new TreeSet<>();
        /** Where each project of the build is: its directory, and on Maven its POM. */
        final TreeSet<String> directories = new TreeSet<>();
        /** What {@link #buildOutput} is below; null when no project says. */
        String root;

        Answers(List<Map<String, Object>> tasks, List<String> unanswered) {
            this.tasks = tasks;
            this.unanswered = unanswered;
        }

        @SuppressWarnings("unchecked")
        private void add(Map<String, Object> project) {
            if (project.get("root") instanceof String) {
                root = (String) project.get("root");
            }
            for (Map.Entry<String, TreeSet<String>> each : Map.of(
                    "buildOutput", buildOutput, "failuresIgnored", failuresIgnored, "otherTestTasks", otherTestTasks,
                    "includedBuilds", includedBuilds, "leftOut", leftOut, "profileModules", profileModules,
                    "chosenElsewhere", chosenElsewhere, "directories", directories).entrySet()) {
                if (project.get(each.getKey()) instanceof List) {
                    each.getValue().addAll((List<String>) project.get(each.getKey()));
                }
            }
        }

        /** Two modules may share an artifact id, and so two of their executions a name. */
        private void tellApart() {
            testTasks.sort(Comparator.comparing((TestTask task) -> task.name).thenComparing(task -> task.file));
            Map<String, Integer> shared = new HashMap<>();
            testTasks.forEach(task -> shared.merge(task.name, 1, Integer::sum));
            testTasks.stream().filter(task -> shared.get(task.name) > 1).forEach(task -> task.name += " of " + task.project);
        }
    }

    final File root;
    /** Where the search for it began. */
    private final File start;
    final Host host;
    private final long timeoutMillis;
    private final PrintStream log;
    private volatile Process running;
    /** The directory the running build writes its answers into, which goes with this process. */
    volatile File scratch;
    private volatile boolean cancelRequested;

    private BuildQuery(File start, File root, Host host, long timeoutMillis, PrintStream log) {
        this.start = start;
        this.root = root;
        this.host = host;
        this.timeoutMillis = timeoutMillis;
        this.log = log;
    }

    /**
     * The build at or above {@code start}: the nearest directory with a Gradle wrapper beside its
     * settings file, else, from the nearest directory holding a {@code pom.xml}, the outermost of
     * those above it that hold one too. Null when there is neither.
     */
    static BuildQuery find(File start, long timeoutMillis, PrintStream log) {
        File dir = start.getAbsoluteFile();
        for (File at = dir; at != null; at = at.getParentFile()) {
            boolean settings = new File(at, "settings.gradle.kts").isFile() || new File(at, "settings.gradle").isFile();
            if (settings && (new File(at, "gradlew").isFile() || new File(at, "gradlew.bat").isFile())) {
                return new BuildQuery(dir, at, Host.GRADLE, timeoutMillis, log);
            }
        }
        File at = dir;
        while (at != null && !new File(at, "pom.xml").isFile()) {
            at = at.getParentFile();
        }
        File reactor = null;
        for (; at != null && new File(at, "pom.xml").isFile(); at = at.getParentFile()) {
            reactor = at;
        }
        return reactor == null ? null : new BuildQuery(dir, reactor, Host.MAVEN, timeoutMillis, log);
    }

    /**
     * The project the search began in, where {@code answers} knows no such project: a build of its own, or
     * a module this one does not hold, whose tests this build does not run. Null when it does.
     */
    File stranger(Answers answers) {
        // Of either tool: a Maven project below a Gradle build is none of that build's.
        List<String> files = List.of("pom.xml", "build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle");
        // The root is this build's, whatever it holds.
        for (File at = start; at != null && !same(at, root); at = at.getParentFile()) {
            File here = at;
            if (files.stream().anyMatch(name -> new File(here, name).isFile())) {
                return answers.directories.stream().anyMatch(known -> same(new File(known), here)) ? null : here;
            }
        }
        return null;
    }

    private static boolean same(File one, File other) {
        try {
            return one.getCanonicalFile().equals(other.getCanonicalFile());
        } catch (IOException e) {
            return false;
        }
    }

    /** What the server tells a user to run when its jar and the build's plugin are not one version. */
    String setupCommand() {
        return host == Host.GRADLE ? "./gradlew yoriwakeMcpSetup" : "mvn yoriwake:mcp-setup";
    }

    /** The jar's own directory in the build, which `clean` leaves alone. */
    File directory() {
        return lastAnswer().getParentFile();
    }

    /** Where a full answer goes when the one returned was cut; under a directory `clean` leaves alone. */
    File lastAnswer() {
        return new File(new File(new File(root, host == Host.GRADLE ? ".gradle" : ".yoriwake"), "yoriwake-mcp"), "last-query.json");
    }

    /**
     * The command a person runs to execute the selecting run of {@code tasks}, or of the whole reactor. The build
     * itself knows whether it is configured on demand, and says so in the commands of its {@code answers}.
     */
    String runCommand(List<String> tasks, String base, Answers answers) {
        if (host == Host.MAVEN) {
            return "mvn verify -Dyoriwake.select" + (base == null ? "" : " -Dyoriwake.base=" + base);
        }
        return "./gradlew " + tasks.stream().map(BuildQuery::quoted).collect(java.util.stream.Collectors.joining(" ")) + " -Pyoriwake.select" + (base == null ? "" : " -Pyoriwake.base=" + base)
                + wholeBuild(answers) + " " + NO_WATCHING;
    }

    /** {@code task} as the build answered, its own command made one for somebody who has just edited a file. */
    Map<String, Object> handedOn(Map<String, Object> task) {
        Map<String, Object> handed = new LinkedHashMap<>(task);
        if (host == Host.GRADLE) {
            handed.computeIfPresent("runCommand", (name, command) -> command + " " + NO_WATCHING);
        }
        return handed;
    }

    /** The switch a build needs that would otherwise configure only what is asked for, as its own commands have it. */
    private static String wholeBuild(Answers answers) {
        return (answers.tasks.stream().anyMatch(task -> String.valueOf(task.get("runCommand")).endsWith(" " + WHOLE_BUILD)) ? " " + WHOLE_BUILD : "");
    }

    /** What reports the changed lines no recorded test executes, compared with {@code base}. */
    String coverageCommand(String base, Answers answers) {
        return host == Host.MAVEN ? "mvn package -DskipTests yoriwake:changed-coverage -Dyoriwake.base=" + quoted(base)
                : "./gradlew yoriwakeChangedCoverage -Pyoriwake.base=" + quoted(base) + wholeBuild(answers) + " " + NO_WATCHING;
    }

    /** As a shell takes it for one argument, a project's name may hold a space; as the plugin's {@code LeftOutTests.quoted}. */
    static String quoted(String argument) {
        return argument.chars().allMatch(c -> Character.isLetterOrDigit(c) || "_.:,-/".indexOf(c) >= 0) ? argument
                : "'" + argument.replace("'", "'\\''") + "'";
    }

    /** Forgets an earlier call's cancel, before the next call starts. */
    void clearCancel() {
        cancelRequested = false;
    }

    /** Stops the running build, its child processes first; the daemon it talked to finishes on its own. */
    void cancel() {
        // Kept, so a build the cancel arrived just before is stopped as it starts.
        cancelRequested = true;
        Process process = running;
        if (process != null) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    /** Runs the query for {@code request} and returns what it answered; any failure is a {@link Failure}. */
    Answers run(Request request) throws Failure {
        return run(request, List.of(), timeoutMillis);
    }

    /**
     * Has Gradle look at the files itself. While it watches them, it knows of an edit what the system reports.
     * On a Mac that report can come after the next build has begun, which then takes the old classes for up to
     * date: a check said yes over an edit made just before. An agent edits and builds in the same moment, so
     * every build started here has it, and so has every command handed on.
     */
    static final String NO_WATCHING = "--no-watch-fs";

    /**
     * What the query says of the build a {@link #safeRun} runs, which switches Maven's build cache off. With
     * Gradle's `--continue` as that run has it: a build script may ignore failing tests under it alone.
     */
    Answers testTasks(long timeout) throws Failure {
        return run(new Request(List.of(), List.of(), null, null, null), host == Host.MAVEN ? List.of(NO_BUILD_CACHE) : List.of("--continue"), timeout);
    }

    /**
     * The command that runs the safe selection in every test task: on Gradle each task of {@code names}
     * wherever a project has one, on Maven the whole reactor. Each leaves its answer in {@code answers}.
     */
    List<String> safeRun(Collection<String> names, File answers) {
        List<String> command = new ArrayList<>(tool());
        if (host == Host.GRADLE) {
            command.add("--continue");
            for (String name : names) {
                command.add(name);
                // Up to date or from the cache it would run nothing, and leave no answer.
                command.add("--rerun");
            }
            command.add("-Pyoriwake.select");
            command.add("-Pyoriwake.internal.doneCheck");
            command.add("-Pyoriwake.internal.runAnswers=" + answers.getAbsolutePath());
        } else {
            command.add("--fail-at-end");
            command.add("verify");
            command.add("-Dyoriwake.select");
            command.add("-Dyoriwake.internal.runAnswers=" + answers.getAbsolutePath());
            command.add(NO_BUILD_CACHE);
        }
        return command;
    }

    /** Runs {@code command} to its end; one that does not start or end is a {@link Failure}. */
    Ended execute(List<String> command, long timeout) throws Failure {
        Deque<String> tail = new ArrayDeque<>();
        int exit = start(command, tail, timeout);
        if (cancelRequested) {
            throw new Failure("the call was cancelled");
        }
        return new Ended(exit, copy(tail));
    }

    private Answers run(Request request, List<String> more, long timeout) throws Failure {
        // One owner-only directory per call holds the answer, the request and the patch, and goes with it.
        File call;
        try {
            call = Files.createTempDirectory("yoriwake-query").toFile();
        } catch (IOException e) {
            throw new Failure("could not create a directory for the answer: " + e);
        }
        scratch = call;
        File out = new File(call, "answer");
        try {
            if (!out.mkdir()) {
                throw new Failure("could not create a directory for the answer in " + call);
            }
            List<String> command = command(request, out);
            command.addAll(more);
            Deque<String> tail = new ArrayDeque<>();
            int exit = start(command, tail, timeout);
            if (cancelRequested) {
                throw new Failure("the call was cancelled");
            }
            if (exit != 0) {
                throw new BuildFailed("the build failed (exit " + exit + ")" + (host == Host.MAVEN && missingOffline(tail)
                        ? "; it runs offline and something it needs was never downloaded: run mvn package -DskipTests once" : ""), copy(tail));
            }
            return read(out, tail);
        } finally {
            delete(call);
        }
    }

    /** As the plugin's own {@code SelectingCommand} has it; a test holds the two together. */
    static final String WHOLE_BUILD = "-Dorg.gradle.configureondemand=false";

    /** The build tool, told to run offline and to say no more than it must. */
    private List<String> tool() {
        if (host == Host.GRADLE) {
            boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
            // yoriwake declines a build configured on demand, so the query would not be there to ask.
            return List.of(new File(root, windows ? "gradlew.bat" : "gradlew").getAbsolutePath(), "--offline", "-q", "--console=plain",
                    WHOLE_BUILD, NO_WATCHING);
        }
        // Windows starts neither the shell script nor a bare name that is a batch file.
        String suffix = System.getProperty("os.name", "").toLowerCase().contains("win") ? ".cmd" : "";
        File wrapper = new File(root, "mvnw" + suffix);
        return List.of(wrapper.isFile() ? wrapper.getAbsolutePath() : "mvn" + suffix, "-o", "-q", "-B");
    }

    List<String> command(Request request, File out) throws Failure {
        List<String> command = new ArrayList<>(tool());
        // Every value but the base goes through a file, so none reaches the command line: on Windows
        // the wrappers are batch files, and cmd.exe reads & | " ^ in any argument however it is quoted.
        boolean gradle = host == Host.GRADLE;
        File file = writeRequest(request, out, gradle ? "testTask" : "execution");
        if (gradle) {
            command.add("yoriwakeQuery");
            command.add("--request=" + file.getAbsolutePath());
        } else {
            // The jars a selecting `mvn verify` has on a module's classpath; without them every test of a
            // module behind another one runs. Not -DskipTests, which a POM may tie JaCoCo or a profile to.
            command.add("package");
            command.add("-Dmaven.test.skip.exec=true");
            command.add("yoriwake:query");
            command.add("-Dyoriwake.query.request=" + file.getAbsolutePath());
        }
        // The base is a setting the selecting run reads too; the tool admits only a ref's characters.
        if (request.base != null) {
            command.add((gradle ? "-P" : "-D") + "yoriwake.base=" + request.base);
        }
        return command;
    }

    private static File writeRequest(Request request, File out, String testTaskKey) throws Failure {
        Properties properties = new Properties();
        properties.setProperty("outputDir", out.getAbsolutePath());
        properties.setProperty("files", String.join("\n", request.files));
        properties.setProperty("classes", String.join("\n", request.classes));
        if (request.patch != null) {
            properties.setProperty("patch", writePatch(out.getParentFile(), out, request.patch).getAbsolutePath());
        }
        if (request.testTask != null) {
            properties.setProperty(testTaskKey, request.testTask);
        }
        File file = new File(out.getParentFile(), out.getName() + ".request.properties");
        try (Writer writer = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
            properties.store(writer, null);
            writer.write("#end\n");
        } catch (IOException e) {
            throw new Failure("could not write the request: " + e);
        }
        return file;
    }

    private static File writePatch(File parent, File out, String patch) throws Failure {
        File file = new File(parent, out.getName() + ".patch");
        try {
            Files.write(file.toPath(), patch.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new Failure("could not write the patch: " + e);
        }
        return file;
    }

    private int start(List<String> command, Deque<String> tail, long timeout) throws Failure {
        Process process;
        try {
            process = new ProcessBuilder(command).directory(root).redirectErrorStream(true).start();
        } catch (IOException e) {
            throw new Failure("could not start " + command.get(0) + ": " + e.getMessage());
        }
        running = process;
        // Killed with its terminal or its client, this process would leave the build to run on unseen.
        Thread end = new Thread(() -> {
            cancel();
            delete(scratch);
        }, "yoriwake-build-end");
        try {
            Runtime.getRuntime().addShutdownHook(end);
        } catch (IllegalStateException ending) {
            cancel();
        }
        try {
            if (cancelRequested) {
                cancel();
            }
            process.getOutputStream().close();
            // The build's output is never the server's: stdout carries only protocol messages.
            Thread drain = new Thread(() -> drain(process.getInputStream(), tail), "yoriwake-build-output");
            drain.setDaemon(true);
            drain.start();
            if (!process.waitFor(timeout, TimeUnit.MILLISECONDS)) {
                cancel();
                // Ended, or whoever waits for this one's end would start beside it.
                process.waitFor(10, TimeUnit.SECONDS);
                throw new Failure("the build did not answer within " + timeout / 1000 + " seconds and was stopped" + lastLines(tail));
            }
            drain.join(5000);
            return process.exitValue();
        } catch (InterruptedException e) {
            cancel();
            Thread.currentThread().interrupt();
            throw new Failure("the call was cancelled");
        } catch (IOException e) {
            throw new Failure("could not talk to the build: " + e);
        } finally {
            running = null;
            try {
                Runtime.getRuntime().removeShutdownHook(end);
            } catch (IllegalStateException ending) {
                // It runs now.
            }
        }
    }

    private void drain(InputStream stream, Deque<String> tail) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                log.println(line);
                synchronized (tail) {
                    tail.addLast(line);
                    if (tail.size() > TAIL) {
                        tail.removeFirst();
                    }
                }
            }
        } catch (IOException ignored) {
            // The process ended; what was read is what there is.
        }
    }

    /** Whether the build stopped for an artifact it could not download offline. */
    private static boolean missingOffline(Deque<String> tail) {
        synchronized (tail) {
            return tail.stream().anyMatch(line -> line.contains("offline mode"));
        }
    }

    private static List<String> copy(Deque<String> tail) {
        synchronized (tail) {
            return new ArrayList<>(tail);
        }
    }

    private static String lastLines(Deque<String> tail) {
        List<String> lines = copy(tail);
        return lines.isEmpty() ? "" : "; its last lines:\n" + String.join("\n", lines);
    }

    /**
     * Every answer and project file in {@code out}. A project file whose answer is missing, or a build
     * that wrote no project file at all, is a failure: an answer left out would read as no tests.
     */
    @SuppressWarnings("unchecked")
    private Answers read(File out, Deque<String> tail) throws Failure {
        File[] written = out.listFiles();
        List<Map<String, Object>> tasks = new ArrayList<>();
        TreeSet<String> projects = new TreeSet<>();
        TreeSet<String> answered = new TreeSet<>();
        List<Map<String, Object>> said = new ArrayList<>();
        List<TestTask> testTasks = new ArrayList<>();
        List<Map<String, Object>> reached = new ArrayList<>();
        boolean anyProject = false;
        for (File file : written == null ? new File[0] : written) {
            if (!file.getName().startsWith("project-") || !file.getName().endsWith(".json")) {
                continue;
            }
            anyProject = true;
            Map<String, Object> project = (Map<String, Object>) readJson(file);
            said.add(project);
            answered.add((String) project.get("project"));
            projects.addAll((List<String>) project.get("projects"));
            for (Map.Entry<String, Object> answer : ((Map<String, Object>) project.get("answers")).entrySet()) {
                File task = new File(out, (String) answer.getValue());
                if (!task.isFile()) {
                    throw new Failure("the build wrote no answer for " + answer.getKey() + lastLines(tail));
                }
                Map<String, Object> told = (Map<String, Object>) readJson(task);
                tasks.add(told);
                if (!names(project, "unreached").contains(answer.getKey())) {
                    reached.add(told);
                }
                testTasks.add(new TestTask(answer.getKey(), (String) project.get("project"), (String) answer.getValue(),
                        !Boolean.FALSE.equals(told.get("selectable")), names(project, "failuresIgnored").contains(answer.getKey()),
                        names(project, "unreached").contains(answer.getKey())));
            }
        }
        if (!anyProject) {
            throw new Failure("the build wrote no answer at all; is the yoriwake plugin applied?" + lastLines(tail));
        }
        projects.removeAll(answered);
        tasks.sort((a, b) -> String.valueOf(a.get("task")).compareTo(String.valueOf(b.get("task"))));
        Answers answers = new Answers(tasks, new ArrayList<>(projects));
        said.forEach(answers::add);
        answers.testTasks.addAll(testTasks);
        answers.reached.addAll(reached);
        // Those of projects without the plugin, which each project that has it names.
        TreeMap<String, String> unwatched = new TreeMap<>();
        for (Map<String, Object> project : said) {
            if (project.get("unwatched") instanceof Map) {
                unwatched.putAll((Map<String, String>) project.get("unwatched"));
            }
        }
        unwatched.forEach((task, file) -> answers.testTasks.add(new TestTask(task, "", file, false, answers.failuresIgnored.contains(task), false)));
        answers.tellApart();
        return answers;
    }

    private static List<?> names(Map<String, Object> project, String of) {
        return project.get(of) instanceof List ? (List<?>) project.get(of) : List.of();
    }

    private static Object readJson(File file) throws Failure {
        try {
            return Json.parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            throw new Failure("the answer " + file.getName() + " could not be read: " + e.getMessage());
        }
    }

    /** {@code dir} and all in it; nothing for null. */
    static void delete(File dir) {
        if (dir == null) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                delete(child);
            }
        }
        dir.delete();
    }

    /** Apache's build cache would restore an execution instead of running it, and yoriwake declines beside it. */
    private static final String NO_BUILD_CACHE = "-Dmaven.build.cache.enabled=false";

    /** How many of the build's last lines a failure quotes. */
    private static final int TAIL = 30;

    static Map<String, Object> map(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }
}
