package io.github.zeuspizza.yoriwake.mcp.replay;

import io.github.zeuspizza.yoriwake.mcp.Json;
import io.github.zeuspizza.yoriwake.mcp.MapFiles;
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
 * daemon, so none outlives its step and none is shared with the user's own builds. Each configures
 * anew, without the configuration cache, so the init script sees which projects apply their own
 * copy of the plugin. A build that runs past its deadline is stopped with everything it started.
 */
final class GradleBuild implements Build {

    /** Gradle's own first line under "What went wrong". */
    static final Build.ErrorLine WHAT_WENT_WRONG = lines -> {
        for (int i = 0; i < lines.size() - 1; i++) {
            if (lines.get(i).startsWith("* What went wrong:")) {
                return lines.get(i + 1).trim();
            }
        }
        return null;
    };

    private static final int TAIL = 400;

    final File worktree;
    final File cacheDir;
    private final List<String> initScripts;
    private final String pluginVersion;
    private final String javaHome;
    private final PrintStream log;
    private volatile Process running;
    private volatile boolean stopped;
    /** How long a build may run before it is stopped; 0 for no limit. */
    private volatile long deadlineMillis;

    GradleBuild(File worktree, File cacheDir, List<String> initScripts, String pluginVersion, String javaHome, PrintStream log) {
        this.worktree = worktree;
        this.cacheDir = cacheDir;
        this.initScripts = initScripts;
        this.pluginVersion = pluginVersion;
        this.javaHome = javaHome;
        this.log = log;
    }

    @Override
    public File mapRoot() {
        return new File(cacheDir, MapFiles.MAP_ROOT_DIR);
    }

    @Override
    public File mapDir(String task) {
        return MapFiles.forTask(cacheDir, task);
    }

    @Override
    public void deadline(long millis) {
        deadlineMillis = millis;
    }

    /**
     * The projects of the last build that applied their own copy of the plugin, each with that
     * copy's release, as the init script wrote them; empty when none did.
     */
    @Override
    public Map<String, String> ownCopies() throws IOException {
        Map<String, String> copies = new LinkedHashMap<>();
        if (!pluginVersions().isFile()) {
            return copies;
        }
        for (String line : Files.readAllLines(pluginVersions().toPath(), StandardCharsets.UTF_8)) {
            int at = line.lastIndexOf('=');
            if (at > 0) {
                copies.put(line.substring(0, at), line.substring(at + 1));
            }
        }
        return copies;
    }

    private File pluginVersions() {
        return new File(cacheDir.getPath() + ".plugin-versions");
    }

    /** Which tests a selecting run of the commit would run, judged from {@code base}: one answer per test task. */
    Map<String, Map<String, Object>> query(String base, File out) throws IOException {
        return query(base, out, List.of());
    }

    /** As {@link #query(String, File)}, each answer also deciding {@code variants} (its {@code variants} field). */
    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Map<String, Object>> query(String base, File out, List<String> variants) throws IOException {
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

    /** A full, recording run of every test task in trial mode, whatever its tests do, with a setting's {@code flags} on. */
    @Override
    public Result trial(List<String> flags) throws IOException {
        deleteTree(trialDir());
        List<String> args = new ArrayList<>(List.of("-Pyoriwake.trial", "--continue"));
        args.addAll(flags);
        args.add("yoriwakeTrial");
        return run(args);
    }

    /** The trial's verdict the last {@link #trial} wrote, or null when it wrote none. */
    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> trialJson() throws IOException {
        File file = new File(trialDir(), "trial.json");
        return file.isFile() ? (Map<String, Object>) Json.parse(read(file)) : null;
    }

    /** The test task alone, filtered to {@code filters}, in trial mode so it runs and reports each test. */
    @Override
    public Rerun rerun(String taskPath, List<String> ids) throws IOException {
        java.util.Set<String> filters = new java.util.LinkedHashSet<>();
        ids.forEach(id -> filters.add(Step.filter(id)));
        File tests = new File(mapDir(taskPath), MapFiles.TRIAL_TESTS_FILE);
        tests.delete();
        List<String> args = new ArrayList<>(List.of("-Pyoriwake.trial", "--continue", taskPath));
        for (String filter : filters) {
            args.add("--tests");
            args.add(filter);
        }
        Result result = run(args);
        List<String> lines = MapFiles.trialTests(mapDir(taskPath));
        // No test matched any filter: the test is not there, which is an answer, not a failed run.
        boolean ran = !lines.isEmpty() || result.printed("No tests found for given includes");
        return new Rerun(result, ran ? lines : null);
    }

    @Override
    public void checkedOut() {
        // The init script applies the plugin; nothing is written into the worktree.
    }

    @Override
    public void beforeCheckout() {
    }

    @Override
    public void key(Map<String, Object> key, File top) {
        key.put("gradleWrapper", wrapperVersion(top));
    }

    @Override
    public void conditions(Map<String, Object> conditions, Map<String, Object> key) {
        conditions.put("Gradle", key.get("gradleWrapper"));
    }

    private static String wrapperVersion(File top) {
        File file = new File(top, "gradle/wrapper/gradle-wrapper.properties");
        java.util.Properties properties = new java.util.Properties();
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            properties.load(in);
            String url = properties.getProperty("distributionUrl", "");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("gradle-([^/]+?)-(bin|all)\\.zip").matcher(url);
            return m.find() ? m.group(1) : url;
        } catch (IOException e) {
            return "unknown";
        }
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
        command.add("--no-configuration-cache");
        command.add("--project-cache-dir");
        command.add(cacheDir.getAbsolutePath());
        for (String script : initScripts) {
            command.add("-I");
            command.add(script);
        }
        if (pluginVersion != null) {
            command.add("-Dyoriwake.initScriptVersion=" + pluginVersion);
        }
        File versions = pluginVersions();
        versions.delete();
        command.add("-Dyoriwake.replay.pluginVersions=" + versions.getAbsolutePath());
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
        long deadline = deadlineMillis;
        java.util.concurrent.atomic.AtomicBoolean timedOut = new java.util.concurrent.atomic.AtomicBoolean();
        Thread watchdog = null;
        if (deadline > 0) {
            watchdog = new Thread(() -> {
                try {
                    if (!process.waitFor(deadline, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        timedOut.set(true);
                        log.println("[yoriwake] replay: " + Build.timedOutMessage(deadline));
                        destroyTree(process);
                    }
                } catch (InterruptedException ignored) {
                    // The build ended first.
                }
            }, "yoriwake-replay-deadline");
            watchdog.setDaemon(true);
            watchdog.start();
        }
        Deque<String> tail = new ArrayDeque<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            process.getOutputStream().close();
            try {
                for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                    tail.addLast(line);
                    if (tail.size() > TAIL) {
                        tail.removeFirst();
                    }
                }
            } catch (IOException e) {
                // Killing a process closes its output, which a read under way can see as an error
                // rather than its end; the lines read until then are what it printed.
                if (!timedOut.get() && !stopped) {
                    throw e;
                }
            }
            int exit = process.waitFor();
            if (stopped) {
                // A build the replay killed has no result to keep.
                throw new IOException("the replay stopped");
            }
            return new Result(exit, new ArrayList<>(tail), System.currentTimeMillis() - started, timedOut.get() ? deadline : 0, WHAT_WENT_WRONG);
        } catch (InterruptedException e) {
            stop();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        } finally {
            running = null;
            if (watchdog != null) {
                watchdog.interrupt();
            }
        }
    }

    @Override
    public void stop() {
        Process process;
        synchronized (this) {
            stopped = true;
            process = running;
        }
        if (process != null) {
            destroyTree(process);
        }
    }

    /** The process and everything it started, listed before any is killed so none is orphaned first. */
    static void destroyTree(Process process) {
        List<ProcessHandle> descendants = process.descendants().collect(java.util.stream.Collectors.toList());
        descendants.forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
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
