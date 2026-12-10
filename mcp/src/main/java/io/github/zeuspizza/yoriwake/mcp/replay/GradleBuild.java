package io.github.zeuspizza.yoriwake.mcp.replay;

import io.github.zeuspizza.yoriwake.mcp.Json;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Every Gradle build the replay starts, and nothing else: the walk asks for a query, a trial run or
 * a filtered re-run and gets back what the build left. Each build is the checkout's own wrapper,
 * with the replay's project cache directory, the init script that applies the plugin, and no
 * daemon, so none outlives its step and none is shared with the user's own builds.
 */
final class GradleBuild {

    /** What one build did: its exit code, the last lines it printed and how long it took. */
    static final class Result {
        final int exit;
        final List<String> lines;
        final long millis;

        Result(int exit, List<String> lines) {
            this(exit, lines, 0);
        }

        Result(int exit, List<String> lines, long millis) {
            this.exit = exit;
            this.lines = lines;
            this.millis = millis;
        }

        boolean failed() {
            return exit != 0;
        }

        /** Gradle's own first line under "What went wrong", or the last line printed. */
        String firstError() {
            for (int i = 0; i < lines.size() - 1; i++) {
                if (lines.get(i).startsWith("* What went wrong:")) {
                    return lines.get(i + 1).trim();
                }
            }
            return lines.isEmpty() ? "the build printed nothing" : lines.get(lines.size() - 1).trim();
        }

        boolean printed(String text) {
            return lines.stream().anyMatch(l -> l.contains(text));
        }
    }

    private static final int TAIL = 400;

    final File worktree;
    final File cacheDir;
    private final List<String> initScripts;
    private final String pluginVersion;
    private final String javaHome;
    private final PrintStream log;
    private volatile Process running;
    private volatile boolean stopped;

    GradleBuild(File worktree, File cacheDir, List<String> initScripts, String pluginVersion, String javaHome, PrintStream log) {
        this.worktree = worktree;
        this.cacheDir = cacheDir;
        this.initScripts = initScripts;
        this.pluginVersion = pluginVersion;
        this.javaHome = javaHome;
        this.log = log;
    }

    /** Which tests a selecting run of the commit would run, judged from {@code base}: one answer per test task. */
    Map<String, Map<String, Object>> query(String base, File out) throws IOException {
        return query(base, out, List.of());
    }

    /** As {@link #query(String, File)}, each answer also deciding {@code variants} (its {@code variants} field). */
    @SuppressWarnings("unchecked")
    Map<String, Map<String, Object>> query(String base, File out, List<String> variants) throws IOException {
        deleteTree(out);
        Files.createDirectories(out.toPath());
        List<String> args = new ArrayList<>(List.of("yoriwakeQuery", "--output-dir=" + out.getAbsolutePath(), "-Pyoriwake.base=" + base));
        if (!variants.isEmpty()) {
            args.add("--variants=" + String.join(",", variants));
        }
        Result result = run(args);
        Map<String, Map<String, Object>> answers = new LinkedHashMap<>();
        if (result.failed()) {
            throw new IOException(result.firstError());
        }
        File[] files = out.listFiles();
        for (File file : files == null ? new File[0] : files) {
            if (!file.getName().startsWith("project-") || !file.getName().endsWith(".json")) {
                continue;
            }
            Map<String, Object> project = (Map<String, Object>) Json.parse(read(file));
            for (Map.Entry<String, Object> answer : ((Map<String, Object>) project.get("answers")).entrySet()) {
                File task = new File(out, (String) answer.getValue());
                if (task.isFile()) {
                    answers.put(answer.getKey(), (Map<String, Object>) Json.parse(read(task)));
                }
            }
        }
        return answers;
    }

    /** A full, recording run of every test task in trial mode, whatever its tests do. */
    Result trial() throws IOException {
        return trial(List.of());
    }

    /** As {@link #trial()}, with a setting's {@code flags} on. */
    Result trial(List<String> flags) throws IOException {
        deleteTree(trialDir());
        List<String> args = new ArrayList<>(List.of("-Pyoriwake.trial", "--continue"));
        args.addAll(flags);
        args.add("yoriwakeTrial");
        return run(args);
    }

    /** The trial's verdict the last {@link #trial} wrote, or null when it wrote none. */
    @SuppressWarnings("unchecked")
    Map<String, Object> trialJson() throws IOException {
        File file = new File(trialDir(), "trial.json");
        return file.isFile() ? (Map<String, Object>) Json.parse(read(file)) : null;
    }

    /** The test task alone, filtered to {@code filters}, in trial mode so it runs and reports each test. */
    Result rerun(String taskPath, List<String> filters) throws IOException {
        List<String> args = new ArrayList<>(List.of("-Pyoriwake.trial", "--continue", taskPath));
        for (String filter : filters) {
            args.add("--tests");
            args.add(filter);
        }
        return run(args);
    }

    private File trialDir() {
        return new File(new File(worktree, "build"), "yoriwake-trial");
    }

    Result run(List<String> args) throws IOException {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        List<String> command = new ArrayList<>();
        command.add(new File(worktree, windows ? "gradlew.bat" : "gradlew").getAbsolutePath());
        command.add("--no-daemon");
        command.add("--console=plain");
        command.add("--no-build-cache");
        command.add("--project-cache-dir");
        command.add(cacheDir.getAbsolutePath());
        for (String script : initScripts) {
            command.add("-I");
            command.add(script);
        }
        if (pluginVersion != null) {
            command.add("-Dyoriwake.initScriptVersion=" + pluginVersion);
        }
        command.addAll(args);
        log.println("[yoriwake] replay: " + String.join(" ", args));
        ProcessBuilder builder = new ProcessBuilder(command).directory(worktree).redirectErrorStream(true);
        if (javaHome != null) {
            builder.environment().put("JAVA_HOME", javaHome);
        }
        long started = System.currentTimeMillis();
        Process process;
        synchronized (this) {
            if (stopped) {
                throw new IOException("the replay stopped");
            }
            process = builder.start();
            running = process;
        }
        Deque<String> tail = new ArrayDeque<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            process.getOutputStream().close();
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                tail.addLast(line);
                if (tail.size() > TAIL) {
                    tail.removeFirst();
                }
            }
            int exit = process.waitFor();
            if (stopped) {
                // A build the replay killed has no result to keep.
                throw new IOException("the replay stopped");
            }
            return new Result(exit, new ArrayList<>(tail), System.currentTimeMillis() - started);
        } catch (InterruptedException e) {
            stop();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        } finally {
            running = null;
        }
    }

    /** Stops the running build and everything it started; no build starts after it. */
    void stop() {
        Process process;
        synchronized (this) {
            stopped = true;
            process = running;
        }
        if (process != null) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                if (!Files.isSymbolicLink(child.toPath())) {
                    deleteTree(child);
                } else {
                    child.delete();
                }
            }
        }
        file.delete();
    }

    /** Copies a directory tree; links are not followed. */
    static void copyTree(File from, File to) throws IOException {
        Path source = from.toPath();
        try (java.util.stream.Stream<Path> paths = Files.walk(source)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                Path target = to.toPath().resolve(source.relativize(path).toString());
                if (Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(target);
                } else if (!Files.isSymbolicLink(path)) {
                    Files.copy(path, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
