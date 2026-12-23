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
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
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
    static final class Failure extends Exception {
        Failure(String message) {
            super(message);
        }
    }

    /** The answer files a run left: one per test task, and one per project naming what it answers. */
    static final class Answers {
        final List<Map<String, Object>> tasks;
        final List<String> unanswered;

        Answers(List<Map<String, Object>> tasks, List<String> unanswered) {
            this.tasks = tasks;
            this.unanswered = unanswered;
        }
    }

    final File root;
    final Host host;
    private final long timeoutMillis;
    private final PrintStream log;
    private volatile Process running;
    private volatile boolean cancelRequested;

    private BuildQuery(File root, Host host, long timeoutMillis, PrintStream log) {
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
                return new BuildQuery(at, Host.GRADLE, timeoutMillis, log);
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
        return reactor == null ? null : new BuildQuery(reactor, Host.MAVEN, timeoutMillis, log);
    }

    /** What the server tells a user to run when its jar and the build's plugin are not one version. */
    String setupCommand() {
        return host == Host.GRADLE ? "./gradlew yoriwakeMcpSetup" : "mvn yoriwake:mcp-setup";
    }

    /** Where a full answer goes when the one returned was cut; under a directory `clean` leaves alone. */
    File lastAnswer() {
        return new File(new File(new File(root, host == Host.GRADLE ? ".gradle" : ".yoriwake"), "yoriwake-mcp"), "last-query.json");
    }

    /** The command a person runs to execute the selecting run of {@code tasks}, or of the whole reactor. */
    String runCommand(List<String> tasks, String base) {
        if (host == Host.MAVEN) {
            return "mvn verify -Dyoriwake.select" + (base == null ? "" : " -Dyoriwake.base=" + base);
        }
        return "./gradlew " + String.join(" ", tasks) + " -Pyoriwake.select" + (base == null ? "" : " -Pyoriwake.base=" + base);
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
        // One owner-only directory per call holds the answer, the request and the patch, and goes with it.
        File call;
        try {
            call = Files.createTempDirectory("yoriwake-query").toFile();
        } catch (IOException e) {
            throw new Failure("could not create a directory for the answer: " + e);
        }
        File out = new File(call, "answer");
        try {
            if (!out.mkdir()) {
                throw new Failure("could not create a directory for the answer in " + call);
            }
            List<String> command = command(request, out);
            Deque<String> tail = new ArrayDeque<>();
            int exit = start(command, tail);
            if (exit != 0) {
                throw new Failure("the build failed (exit " + exit + ")" + (host == Host.MAVEN && missingOffline(tail)
                        ? "; it runs offline and something it needs was never downloaded: run mvn package -DskipTests once" : "")
                        + lastLines(tail));
            }
            return read(out, tail);
        } finally {
            delete(call);
        }
    }

    List<String> command(Request request, File out) throws Failure {
        List<String> command = new ArrayList<>();
        // Every value but the base goes through a file, so none reaches the command line: on Windows
        // the wrappers are batch files, and cmd.exe reads & | " ^ in any argument however it is quoted.
        boolean gradle = host == Host.GRADLE;
        File file = writeRequest(request, out, gradle ? "testTask" : "execution");
        if (gradle) {
            boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
            command.add(new File(root, windows ? "gradlew.bat" : "gradlew").getAbsolutePath());
            command.add("--offline");
            command.add("-q");
            command.add("--console=plain");
            command.add("yoriwakeQuery");
            command.add("--request=" + file.getAbsolutePath());
        } else {
            File wrapper = new File(root, "mvnw");
            command.add(wrapper.isFile() ? wrapper.getAbsolutePath() : "mvn");
            command.add("-o");
            command.add("-q");
            command.add("-B");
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

    private int start(List<String> command, Deque<String> tail) throws Failure {
        Process process;
        try {
            process = new ProcessBuilder(command).directory(root).redirectErrorStream(true).start();
        } catch (IOException e) {
            throw new Failure("could not start " + command.get(0) + ": " + e.getMessage());
        }
        running = process;
        try {
            if (cancelRequested) {
                cancel();
            }
            process.getOutputStream().close();
            // The build's output is never the server's: stdout carries only protocol messages.
            Thread drain = new Thread(() -> drain(process.getInputStream(), tail), "yoriwake-build-output");
            drain.setDaemon(true);
            drain.start();
            if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                cancel();
                throw new Failure("the build did not answer within " + timeoutMillis / 1000 + " seconds and was stopped" + lastLines(tail));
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

    private static String lastLines(Deque<String> tail) {
        synchronized (tail) {
            return tail.isEmpty() ? "" : "; its last lines:\n" + String.join("\n", tail);
        }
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
        boolean anyProject = false;
        for (File file : written == null ? new File[0] : written) {
            if (!file.getName().startsWith("project-") || !file.getName().endsWith(".json")) {
                continue;
            }
            anyProject = true;
            Map<String, Object> project = (Map<String, Object>) readJson(file);
            answered.add((String) project.get("project"));
            projects.addAll((List<String>) project.get("projects"));
            for (Map.Entry<String, Object> answer : ((Map<String, Object>) project.get("answers")).entrySet()) {
                File task = new File(out, (String) answer.getValue());
                if (!task.isFile()) {
                    throw new Failure("the build wrote no answer for " + answer.getKey() + lastLines(tail));
                }
                tasks.add((Map<String, Object>) readJson(task));
            }
        }
        if (!anyProject) {
            throw new Failure("the build wrote no answer at all; is the yoriwake plugin applied?" + lastLines(tail));
        }
        projects.removeAll(answered);
        tasks.sort((a, b) -> String.valueOf(a.get("task")).compareTo(String.valueOf(b.get("task"))));
        return new Answers(tasks, new ArrayList<>(projects));
    }

    private static Object readJson(File file) throws Failure {
        try {
            return Json.parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            throw new Failure("the answer " + file.getName() + " could not be read: " + e.getMessage());
        }
    }

    private static void delete(File dir) {
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                delete(child);
            }
        }
        dir.delete();
    }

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
