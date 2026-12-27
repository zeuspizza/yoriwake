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
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Every Maven build the replay starts, and nothing else. Each is HEAD's Maven with the plugin at the
 * replay's version loaded through {@code .mvn/extensions.xml}, so a commit from before the POM
 * declared it is recorded too, under HEAD's configuration; a copy the commit's POM declares is
 * switched off. A recording build runs the reactor to {@code verify} with test failures ignored, a
 * query stops at {@code package} and runs no Surefire or Failsafe test, and a re-run builds only the execution's module and those it
 * needs; each with the build cache off, and the maps of this build's directory moved in as the
 * reactor's {@code .yoriwake} for the build and out again after, so the worktree holds only what git
 * checked out between builds.
 */
final class MavenBuild implements Build {

    /** How the replay starts Maven: what the user's own invocation ran with. */
    static final class Launch {
        /** The {@code mvn} the replay runs, HEAD's: the one that started the replay. */
        String mvn;
        String mavenVersion;
        /** The arguments every build takes besides the replay's own: settings, local repository. */
        List<String> args = new ArrayList<>();
        /** HEAD's plugin configuration, per module, written by the replay's goal. */
        File settings;
    }

    static final String EXTENSIONS = ".mvn/extensions.xml";
    private static final String MAPS_HOME = ".yoriwake";
    private static final String PLUGIN_GROUP = "io.github.zeuspizza";
    private static final String PLUGIN_ARTIFACT = "yoriwake-maven-plugin";
    private static final String EXECUTIONS_FILE = "executions.tsv";
    private static final String TESTS_SUFFIX = ".tests";
    private static final String CAPTURE_COMMIT_FILE = "capture-commit";
    private static final int TAIL = 400;

    /** Maven's first {@code [ERROR]} line that says something. */
    static final Build.ErrorLine FIRST_ERROR = lines -> {
        for (String line : lines) {
            if (line.startsWith("[ERROR]") && !line.substring("[ERROR]".length()).isBlank()) {
                return line.substring("[ERROR]".length()).trim();
            }
        }
        return null;
    };

    /**
     * Licence checks that list the files the trial and the replay add, and the property that skips
     * each. RAT leaves hidden directories out from 0.16.1 on, as the plugin's LicenceWalk.kt has it.
     */
    private static final Map<Pattern, String> LICENCE_CHECKS = Map.of(
            Pattern.compile("Failed to execute goal org\\.apache\\.rat:apache-rat-plugin:0\\.(?:[0-9]|1[0-6])(?![0-9.])"), "rat.skip",
            Pattern.compile("Failed to execute goal com\\.mycila:license-maven-plugin:"), "license.skip");

    /**
     * What probably failed a build whose last lines are {@code lines}, for {@code who} (the trial or
     * the replay) to say after its first error: the goal Maven names first as failed decides.
     */
    static String likelyCause(List<String> lines, String who) {
        for (String line : lines) {
            if (!line.startsWith("[ERROR]") || !line.contains("Failed to execute goal ")) {
                continue;
            }
            for (Map.Entry<Pattern, String> check : LICENCE_CHECKS.entrySet()) {
                if (check.getKey().matcher(line).find()) {
                    return "A licence check that lists files git does not track refuses those the " + who + " adds to its worktree ("
                            + EXTENSIONS + ", " + MAPS_HOME + "/), never written into your checkout: unless it names files of"
                            + " your own, run it again with -D" + check.getValue() + "=true.";
                }
            }
            break;
        }
        return "A worktree holds only what git tracks, so a file the build reads but git ignores"
                + " (local.properties, a secret) is a likely cause.";
    }

    final File worktree;
    final File cacheDir;
    private final Launch launch;
    private final String pluginVersion;
    private final String javaHome;
    private final PrintStream log;
    private volatile Process running;
    private volatile boolean stopped;
    private volatile long deadlineMillis;
    /** The last build's exit code, -1 for one stopped at its deadline: a reactor that did not build leaves no verdict. */
    volatile int lastExit = -1;
    /** The commit's own {@code .mvn/extensions.xml}, as checked out, when it has one. */
    private byte[] ownExtensions;

    MavenBuild(File worktree, File cacheDir, Launch launch, String pluginVersion, String javaHome, PrintStream log) {
        this.worktree = worktree;
        this.cacheDir = cacheDir;
        this.launch = launch;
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

    /** The replay's copy alone acts; a copy the commit's POM declares is switched off, so none is another release's. */
    @Override
    public Map<String, String> ownCopies() {
        return Map.of();
    }

    private File trialDir() {
        return new File(cacheDir.getPath() + ".trial");
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Map<String, Object>> query(String base, File out, List<String> variants) throws IOException {
        GradleBuild.deleteTree(out);
        Files.createDirectories(out.toPath());
        List<String> args = new ArrayList<>(List.of(
                // Another plugin's tests bound to a phase before it still run; the full run ignores their failures too.
                "package", "-Dmaven.test.skip.exec=true", "-Dmaven.test.failure.ignore=true", PLUGIN_GROUP + ":" + PLUGIN_ARTIFACT + ":" + pluginVersion + ":query",
                "-Dyoriwake.query.outputDir=" + out.getAbsolutePath(), "-Dyoriwake.base=" + base));
        List<String> asked = new ArrayList<>();
        for (String variant : variants) {
            // A setting Maven's query cannot decide is answered as the build's own decision, never asked.
            if (!variant.contains("narrowPlainRunners")) {
                asked.add(variant);
            }
        }
        if (!asked.isEmpty()) {
            args.add("-Dyoriwake.query.variants=" + String.join(",", asked));
        }
        Result result = run(args, false);
        if (result.failed()) {
            throw new IOException(result.firstError());
        }
        Map<String, Map<String, Object>> answers = new LinkedHashMap<>();
        File[] files = out.listFiles();
        for (File file : files == null ? new File[0] : files) {
            if (!file.getName().startsWith("project-") || !file.getName().endsWith(".json")) {
                continue;
            }
            Map<String, Object> project = (Map<String, Object>) Json.parse(read(file));
            for (Map.Entry<String, Object> answer : ((Map<String, Object>) project.get("answers")).entrySet()) {
                File task = new File(out, (String) answer.getValue());
                if (task.isFile()) {
                    Map<String, Object> parsed = (Map<String, Object>) Json.parse(read(task));
                    answers.put(keyOf(answer.getKey(), (String) answer.getValue()), parsed);
                }
            }
        }
        return answers;
    }

    /**
     * An answer's execution by the key its map is named for. The project file names each answer by
     * the execution's console name and its file by the map's directory name, which is the key's.
     */
    private String keyOf(String name, String file) throws IOException {
        String dir = file.endsWith(".json") ? file.substring(0, file.length() - ".json".length()) : file;
        for (String key : executions().keySet()) {
            if (MapFiles.sanitize(key).equals(dir)) {
                return key;
            }
        }
        return name;
    }

    @Override
    public Result trial(List<String> flags) throws IOException {
        List<String> args = new ArrayList<>(List.of("verify", "-Dmaven.test.failure.ignore=true"));
        for (String flag : flags) {
            args.add(flag.startsWith("-P") ? "-D" + flag.substring(2) : flag);
        }
        return run(args, true);
    }

    @Override
    public Map<String, Object> trialJson() throws IOException {
        File file = new File(trialDir(), EXECUTIONS_FILE);
        if (!file.isFile() || lastExit != 0) {
            return null;
        }
        List<Object> tasks = new ArrayList<>();
        String failure = null;
        String head = Runner.git(worktree, "rev-parse", "HEAD").trim();
        for (Map.Entry<String, String[]> execution : executions().entrySet()) {
            String key = execution.getKey();
            String decline = execution.getValue()[0];
            File tests = new File(trialDir(), MapFiles.sanitize(key) + TESTS_SUFFIX);
            Long count = tests.isFile() ? (long) Files.readAllLines(tests.toPath(), StandardCharsets.UTF_8).size() : null;
            String state;
            if (decline.startsWith("develocity")) {
                state = "declined";
            } else if (!decline.isEmpty() || count == null) {
                state = "not-recorded";
            } else if (count == 0) {
                state = "no-tests";
            } else {
                // A map an earlier commit dated is not this build's recording.
                File stamp = new File(mapDir(key), CAPTURE_COMMIT_FILE);
                state = stamp.isFile() && read(stamp).trim().split("\n")[0].trim().equals(head) ? "recorded" : "not-recorded";
            }
            if (failure == null && state.equals("not-recorded")) {
                failure = key + ": " + (decline.isEmpty() ? count == null ? "its tests did not run" : "it recorded nothing" : decline + ", " + execution.getValue()[1]);
            }
            Map<String, Object> task = new LinkedHashMap<>();
            task.put("task", key);
            task.put("state", state);
            task.put("tests", count);
            tasks.add(task);
        }
        Map<String, Object> trial = new LinkedHashMap<>();
        trial.put("pass", failure == null);
        trial.put("failure", failure);
        trial.put("tasks", tasks);
        return trial;
    }

    /** Each test execution the last build listed, by key: its decline kind and detail, empty when wired. */
    private Map<String, String[]> executions() throws IOException {
        Map<String, String[]> executions = new LinkedHashMap<>();
        File file = new File(trialDir(), EXECUTIONS_FILE);
        if (!file.isFile()) {
            return executions;
        }
        for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
            String[] fields = line.split("\t", -1);
            if (fields.length >= 3 && !fields[0].isEmpty()) {
                executions.put(fields[0], new String[] {fields[1], fields[2]});
            }
        }
        return executions;
    }

    /**
     * The execution alone, in its module and those it needs: Surefire's {@code test} filtered by
     * {@code -Dtest}, or Failsafe's {@code verify} filtered by {@code -Dit.test} with Surefire's
     * tests matched by none. Under the re-run property the plugin records nothing, so no map moves.
     */
    @Override
    public Rerun rerun(String task, List<String> ids) throws IOException {
        File tests = new File(trialDir(), MapFiles.sanitize(task) + TESTS_SUFFIX);
        tests.delete();
        Result result = run(rerunArgs(task, ids), true);
        List<String> lines = tests.isFile() ? Files.readAllLines(tests.toPath(), StandardCharsets.UTF_8) : null;
        return new Rerun(result, lines);
    }

    /** The arguments of a build that runs only {@code ids} of the execution {@code task}, in its own module. */
    static List<String> rerunArgs(String task, List<String> ids) throws IOException {
        String[] parts = task.split(":", -1);
        if (parts.length != 4) {
            throw new IOException("not a Maven test execution: " + task);
        }
        Set<String> filters = new LinkedHashSet<>();
        for (String id : ids) {
            String className = Step.filterClass(id);
            String method = Step.method(id);
            if (className != null) {
                int paren = method == null ? -1 : method.indexOf('(');
                filters.add(method == null ? className : className + "#" + (paren < 0 ? method : method.substring(0, paren)));
            }
        }
        String pattern = String.join(",", filters);
        boolean failsafe = parts[2].equals("maven-failsafe-plugin");
        List<String> args = new ArrayList<>(List.of("-pl", parts[0] + ":" + parts[1], "-am", "-Dyoriwake.internal.replayRerun=true",
                "-Dmaven.test.failure.ignore=true", "-Dsurefire.failIfNoSpecifiedTests=false", "-Dfailsafe.failIfNoSpecifiedTests=false"));
        if (failsafe) {
            args.addAll(List.of("verify", "-Dit.test=" + pattern, "-Dtest=YoriwakeReplayNoSuchTest"));
        } else {
            args.addAll(List.of("test", "-Dtest=" + pattern));
        }
        return args;
    }

    /**
     * Writes {@code .mvn/extensions.xml} naming the plugin at the replay's version, merged into the
     * commit's own when it has one.
     */
    @Override
    public void checkedOut() throws IOException {
        File file = new File(worktree, EXTENSIONS);
        ownExtensions = file.isFile() ? Files.readAllBytes(file.toPath()) : null;
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(), extensions(ownExtensions == null ? null : new String(ownExtensions, StandardCharsets.UTF_8), pluginVersion)
                .getBytes(StandardCharsets.UTF_8));
        if (ownExtensions != null && tracked(EXTENSIONS)) {
            // In this worktree's index alone: git then compares the commit's own file, so the copy merged
            // here is no change, and a commit that edits the file still is one.
            Runner.git(worktree, "update-index", "--assume-unchanged", EXTENSIONS);
        }
    }

    /** Puts back the commit's own {@code .mvn/extensions.xml}, or removes the one the replay wrote, before git checks out another commit. */
    @Override
    public void beforeCheckout() throws IOException {
        File file = new File(worktree, EXTENSIONS);
        boolean tracked = tracked(EXTENSIONS);
        if (ownExtensions != null) {
            Files.write(file.toPath(), ownExtensions);
        } else if (file.isFile() && !tracked) {
            file.delete();
        }
        if (tracked) {
            // Also when an earlier process hid it, which a resume finds: git refuses to check out a commit
            // that changes a file it was told to assume unchanged.
            Runner.git(worktree, "update-index", "--no-assume-unchanged", EXTENSIONS);
        }
        ownExtensions = null;
    }

    private boolean tracked(String path) {
        try {
            Runner.git(worktree, "ls-files", "--error-unmatch", path);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The extensions file with the plugin at {@code version}: {@code own}'s extensions kept, any
     * other version of the plugin it names replaced.
     */
    static String extensions(String own, String version) {
        String ours = "  <extension>\n    <groupId>" + PLUGIN_GROUP + "</groupId>\n    <artifactId>" + PLUGIN_ARTIFACT
                + "</artifactId>\n    <version>" + version + "</version>\n  </extension>\n";
        if (own == null || !own.contains("</extensions>")) {
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<extensions>\n" + ours + "</extensions>\n";
        }
        String kept = own.replaceAll("(?s)<extension>(?:(?!</extension>).)*<artifactId>\\s*" + PLUGIN_ARTIFACT
                + "\\s*</artifactId>(?:(?!</extension>).)*</extension>\\s*", "");
        int end = kept.lastIndexOf("</extensions>");
        return kept.substring(0, end) + ours + kept.substring(end);
    }

    @Override
    public void key(Map<String, Object> key, File top) {
        key.put("maven", launch.mavenVersion);
        key.put("mavenSettings", digest(launch.settings));
    }

    @Override
    public void conditions(Map<String, Object> conditions, Map<String, Object> key) {
        conditions.put("Maven", key.get("maven") + ", HEAD's, with the plugin and JaCoCo added to each commit's build and HEAD's"
                + " yoriwake configuration");
    }

    private static String digest(File file) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(file == null ? new byte[0] : Files.readAllBytes(file.toPath()));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", hash[i]));
            }
            return hex.toString();
        } catch (IOException | NoSuchAlgorithmException e) {
            return "unreadable";
        }
    }

    /**
     * One Maven build in the worktree, with this build's maps in place as the reactor's
     * {@code .yoriwake} while it runs. {@code trial} clears what the last build reported first.
     */
    Result run(List<String> args, boolean trial) throws IOException {
        File trialDir = trialDir();
        if (trial) {
            // A report left by an earlier build would count an execution that did not run in this one.
            GradleBuild.deleteTree(trialDir);
        }
        Files.createDirectories(trialDir.toPath());
        List<String> command = new ArrayList<>();
        command.add(launch.mvn);
        command.add("-B");
        command.add("--no-transfer-progress");
        command.addAll(launch.args);
        command.add("-Dyoriwake.internal.replayWiring=" + pluginVersion);
        command.add("-Dyoriwake.internal.replaySettings=" + launch.settings.getAbsolutePath());
        command.add("-Dyoriwake.internal.replayTrial=" + trialDir.getAbsolutePath());
        command.add("-Dyoriwake.enabled=false");
        command.add("-Dmaven.build.cache.enabled=false");
        command.addAll(args);
        log.println("[yoriwake] replay: mvn " + String.join(" ", args));
        ProcessBuilder builder = new ProcessBuilder(command).directory(worktree).redirectErrorStream(true);
        if (javaHome != null) {
            builder.environment().put("JAVA_HOME", javaHome);
        }
        File home = new File(worktree, MAPS_HOME);
        moveIn(home);
        try {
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
                            GradleBuild.destroyTree(process);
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
                    throw new IOException("the replay stopped");
                }
                lastExit = timedOut.get() ? -1 : exit;
                return new Result(exit, new ArrayList<>(tail), System.currentTimeMillis() - started, timedOut.get() ? deadline : 0, FIRST_ERROR);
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
        } finally {
            moveOut(home);
        }
    }

    /** This build's maps into the worktree as its {@code .yoriwake}, taking back any an interrupted build left there. */
    void moveIn(File home) throws IOException {
        if (home.exists()) {
            File owner = new File(home, ".replay-owner");
            if (!owner.isFile()) {
                throw new IOException("the commit has its own " + MAPS_HOME + " directory, where the plugin keeps its maps");
            }
            File back = new File(new String(Files.readAllBytes(owner.toPath()), StandardCharsets.UTF_8).trim());
            owner.delete();
            if (back.exists()) {
                // A resume has already put back the maps its step starts from; the interrupted build's are stale.
                GradleBuild.deleteTree(home);
            } else {
                Files.move(home.toPath(), back.toPath(), StandardCopyOption.ATOMIC_MOVE);
            }
        }
        Files.createDirectories(cacheDir.toPath());
        Files.write(new File(cacheDir, ".replay-owner").toPath(), cacheDir.getAbsolutePath().getBytes(StandardCharsets.UTF_8));
        Files.move(cacheDir.toPath(), home.toPath(), StandardCopyOption.ATOMIC_MOVE);
    }

    private void moveOut(File home) throws IOException {
        if (!home.isDirectory()) {
            return;
        }
        Files.move(home.toPath(), cacheDir.toPath(), StandardCopyOption.ATOMIC_MOVE);
        new File(cacheDir, ".replay-owner").delete();
    }

    @Override
    public void stop() {
        Process process;
        synchronized (this) {
            stopped = true;
            process = running;
        }
        if (process != null) {
            GradleBuild.destroyTree(process);
        }
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }
}
