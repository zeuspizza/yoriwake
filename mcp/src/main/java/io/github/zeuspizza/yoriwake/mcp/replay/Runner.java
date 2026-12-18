package io.github.zeuspizza.yoriwake.mcp.replay;

import io.github.zeuspizza.yoriwake.mcp.Json;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * The walk: a worktree at the oldest commit of the chain, a full recording run there, then one step
 * per first-parent commit, oldest first. Each step records what a selecting run would have run,
 * runs the whole suite as ground truth, re-runs every failure to tell what the commit caused, and
 * writes its row before the next step starts. The user's checkout and map are never touched.
 */
final class Runner {

    /** What the replay was asked to do. */
    static final class Options {
        File project;
        File output;
        Integer commits;
        boolean all;
        boolean resume;
        boolean keep;
        boolean yes;
        List<String> initScripts = new ArrayList<>();
        String pluginVersion;
        /** Also decides every setting at each commit, from the catalog the plugin wrote to {@link #catalog}. */
        boolean perSetting;
        File catalog;
        /** {@code --settings}: the settings asked for, or null for every one. */
        String settings;
        /** Passed on to each recording a setting makes. */
        String isolatedCaptureForks;
        /** {@code --build-timeout}: minutes a build may run, 0 for no limit; null derives it from step 0. */
        Integer buildTimeoutMinutes;
        /** How each Maven build is started; null for a Gradle build. */
        MavenBuild.Launch maven;
        /** {@code --trial}: one recording build of HEAD with the doctor, for Maven's trial goal; no walk. */
        boolean trial;

        /** A replay option as the user gives it: {@code --name} to Gradle, {@code -Dyoriwake.replay.name} to Maven. */
        String option(String name) {
            return maven != null ? "-Dyoriwake.replay." + name : "--" + name;
        }

        /** {@link #option} with a value. */
        String option(String name, String value) {
            return maven != null ? option(name) + "=" + value : option(name) + " " + value;
        }
    }

    /** A replay that cannot start or go on, with why; the walk's state is kept for a resume. */
    static final class Stop extends Exception {
        final int exit;

        Stop(String message, int exit) {
            super(message);
            this.exit = exit;
        }
    }

    static final int DEFAULT_COMMITS = 10;
    static final int LARGE_REPLAY = 50;
    static final long CONFIRM_ABOVE_MILLIS = 2 * 60 * 60 * 1000L;
    /**
     * A build after step 0 may take this many times step 0's full run before it is stopped as hung:
     * a re-run at another commit recompiles, and a commit may add tests, but not tenfold.
     */
    static final int DEADLINE_TIMES_STEP_ZERO = 5;
    static final long DEADLINE_AT_LEAST_MILLIS = 30 * 60 * 1000L;
    static final int EXIT_STOPPED_FOR_CONFIRMATION = 3;
    private static final String STATE_FILE = "replay.state";

    private final Options options;
    private final PrintStream out;
    private volatile Build build;
    /** Every build this replay made, so a stop reaches a recording or a query as well as the step's run; guarded by this runner. */
    private final List<Build> builds = new ArrayList<>();
    private volatile Checkpoint checkpoint;
    private volatile int current = -1;
    /** Set once the replay is stopping; guarded by this runner, so no row is written after the stop's own. */
    private boolean stopping;
    private List<String> chain;
    /** The per-setting mode's settings; null without it. */
    private Settings settings;
    /** How long each build may run; 0 for no limit. */
    private long deadline;

    Runner(Options options, PrintStream out) {
        this.options = options;
        this.out = out;
    }

    int run() throws Stop, IOException {
        File top = new File(git(options.project, "rev-parse", "--show-toplevel").trim());
        refuseUpFront(top);
        int n = options.all ? -1 : options.commits == null ? DEFAULT_COMMITS : options.commits;
        chain = chain(top, n);
        n = chain.size() - 1;
        if (options.perSetting) {
            try {
                settings = Settings.read(options.catalog, options.settings);
            } catch (IllegalArgumentException e) {
                throw new Stop(options.option("settings") + ": " + e.getMessage(), 2);
            }
        }
        int recordings = settings == null ? 0 : settings.measured(Settings.Kind.RECORDING).size();
        String runs = (n + 1) + " full runs" + (recordings == 0 ? "" : " plus " + recordings + " recordings for the settings that record");
        out.println("[yoriwake] replay: " + n + " commits from " + chain.get(0).substring(0, 10) + " to "
                + chain.get(n).substring(0, 10) + ": " + runs + ", plus re-runs of each failing test.");
        if (options.all || n > LARGE_REPLAY) {
            out.println("[yoriwake] replay: warning: " + n + " commits is about " + runs
                    + " of the suite; replay fewer with " + options.option("commits", "N") + ".");
        }
        Map<String, Object> key = key(top, n);
        File output = options.output;
        try (Checkpoint opened = Checkpoint.open(output, key, options.resume)) {
            checkpoint = opened;
            Thread hook = new Thread(this::interrupted, "yoriwake-replay-stop");
            Runtime.getRuntime().addShutdownHook(hook);
            try {
                return walk(top, output, key, n);
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (IllegalStateException ignored) {
                    // Already shutting down: the hook runs.
                }
            }
        } catch (Checkpoint.Refused e) {
            throw new Stop(e.getMessage().replace("--resume", options.option("resume")), 2);
        }
    }

    private int walk(File top, File output, Map<String, Object> key, int n) throws Stop, IOException {
        File state = new File(output, STATE_FILE);
        File base;
        if (options.resume) {
            Properties saved = new Properties();
            try (InputStream in = new FileInputStream(state)) {
                saved.load(in);
            } catch (IOException e) {
                throw new Stop("the replay's worktree is not recorded in " + state + "; start it again without " + options.option("resume"), 2);
            }
            base = new File(saved.getProperty("dir", ""));
            if (!new File(base, "worktree").isDirectory()) {
                throw new Stop("the replay's worktree " + base + " is gone; start it again without " + options.option("resume"), 2);
            }
        } else {
            removeKept(top, state);
            // Canonical: each build's project cache directory lies under it, which Gradle locks by its
            // canonical path but clears by the path given; on Windows a temp path in 8.3 form fails it.
            base = Files.createTempDirectory("yoriwake-replay-").toFile().getCanonicalFile();
            git(top, "worktree", "add", "--detach", new File(base, "worktree").getAbsolutePath(), chain.get(0));
            Properties saved = new Properties();
            saved.setProperty("dir", base.getAbsolutePath());
            try (java.io.Writer writer = Files.newBufferedWriter(state.toPath(), StandardCharsets.UTF_8)) {
                saved.store(writer, null);
            }
        }
        File worktree = new File(base, "worktree");
        File cache = new File(base, "cache");
        List<Map<String, Object>> rows = new ArrayList<>(checkpoint.rows());
        rows.removeIf(r -> "unresolved".equals(r.get("state")));
        // Step 0 has no measure of a build yet, so only an asked-for limit holds there.
        deadline = deadline(options.buildTimeoutMinutes, 0);
        build = newBuild(worktree, cache);
        boolean failed = true;
        try {
            if (rows.isEmpty()) {
                long started = System.currentTimeMillis();
                Map<String, Object> row = stepZero(worktree);
                append(row);
                rows.add(row);
                // The settings' recordings are made once, at step 0, so they are not a step's cost.
                long recorded = 0;
                for (Object r : row.get("recordings") instanceof List ? (List<?>) row.get("recordings") : List.of()) {
                    recorded += ((Number) ((Map<?, ?>) r).get("millis")).longValue();
                }
                // Step 0 timed one query, its own; a step also asks one per map recorded once.
                long onceQueries = ((Number) row.get("queryMillis")).longValue() * onceMaps(row).size();
                long stepZero = System.currentTimeMillis() - started - recorded;
                long estimate = (stepZero + onceQueries) * n;
                out.println("[yoriwake] replay: step 0 took " + minutes(stepZero)
                        + (recorded == 0 ? "" : ", and the settings' recordings " + minutes(recorded))
                        + "; the remaining " + n + " steps, about " + minutes(estimate) + ".");
                if (options.all || n > LARGE_REPLAY) {
                    out.println("[yoriwake] replay: warning: " + n + " commits, about " + hours(estimate) + "; replay fewer with " + options.option("commits", "N") + ".");
                }
                if (estimate > confirmAbove() && !options.yes) {
                    out.println("[yoriwake] replay: stopped after step 0: the estimate, " + hours(estimate)
                            + ", is over two hours. To go on, run the same command with " + options.option("resume") + " " + options.option("yes") + ".");
                    failed = false;
                    options.keep = true;
                    return EXIT_STOPPED_FOR_CONFIRMATION;
                }
            }
            deadline = deadline(options.buildTimeoutMinutes, ((Number) rows.get(0).get("recordingMillis")).longValue());
            build.deadline(deadline);
            for (int k = rows.size(); k <= n; k++) {
                synchronized (this) {
                    if (stopping) {
                        throw new IOException("the replay stopped");
                    }
                    current = k;
                }
                Map<String, Object> row = step(worktree, k, rows);
                append(row);
                rows.add(row);
            }
            writeReport(output, key);
            failed = false;
            return 0;
        } finally {
            if (!options.keep && !failed) {
                git(top, "worktree", "remove", "--force", worktree.getAbsolutePath());
                GradleBuild.deleteTree(base);
                state.delete();
            } else {
                out.println("[yoriwake] replay: the worktree is kept at " + worktree);
            }
        }
    }

    /** What the trial's build leaves beside its maps for Maven's trial goal, which reads it by this name: its first error and commit. */
    static final String TRIAL_BUILD_FILE = "trial-build.properties";

    /** Marks the output as the trial's: Maven's trial goal writes it (`TrialMojo.MARKER`). */
    static final String TRIAL_MARKER = ".yoriwake-trial";

    /**
     * Maven's trial: HEAD built once in a worktree under the output, from the reactor's place in
     * the repository, to {@code verify} with test failures ignored and at the end, then the doctor,
     * with the plugin and JaCoCo added as at a replay's step 0. Its maps stay under the output for
     * the goal to judge; the worktree is removed unless kept. No chain, so one commit is enough.
     */
    int trial() throws IOException {
        File top = new File(git(options.project, "rev-parse", "--show-toplevel").trim()).getCanonicalFile();
        String relative = top.toPath().relativize(options.project.getCanonicalFile().toPath()).toString();
        File base = options.output.getCanonicalFile();
        File worktree = new File(base, "worktree");
        boolean registered = false;
        for (String line : lines(git(top, "worktree", "list", "--porcelain"))) {
            registered |= line.startsWith("worktree ") && new File(line.substring("worktree ".length())).getCanonicalFile().equals(worktree);
        }
        if (registered && worktree.exists()) {
            // An interrupted or kept trial's worktree: git lets it go, so no stale entry is left.
            git(top, "worktree", "remove", "--force", worktree.getAbsolutePath());
        } else if (worktree.exists() && new File(base, TRIAL_MARKER).isFile()) {
            // What a cancelled trial's build left after its worktree was removed.
            GradleBuild.deleteTree(worktree);
        } else if (worktree.exists()) {
            throw new IOException(worktree + " is in the way and is no worktree of this repository; remove it or choose another output");
        }
        File cache = new File(base, "cache");
        GradleBuild.deleteTree(cache);
        GradleBuild.deleteTree(new File(base, TRIAL_BUILD_FILE));
        String head = git(top, "rev-parse", "HEAD").trim();
        // --force: a worktree an interrupted trial registered may be gone with its directory (mvn clean).
        git(top, "worktree", "add", "--force", "--detach", worktree.getAbsolutePath(), head);
        // A cancelled goal ends this process by exit, which skips the finally below.
        Thread hook = new Thread(() -> {
            Build running = build;
            if (running != null) {
                running.stop();
            }
            if (!options.keep) {
                try {
                    git(top, "worktree", "remove", "--force", worktree.getAbsolutePath());
                } catch (IOException ignored) {
                    // The next trial removes it.
                }
            }
        }, "yoriwake-trial-stop");
        Runtime.getRuntime().addShutdownHook(hook);
        // Initialising submodules in a linked worktree writes their url and active switch into the
        // repository's shared config; those the trial added are taken out again.
        Set<String> submoduleKeys = submoduleKeys(top);
        try {
            if (new File(worktree, ".gitmodules").isFile()) {
                git(worktree, "submodule", "update", "--init", "--recursive");
            }
            File reactor = relative.isEmpty() ? worktree : new File(worktree, relative);
            MavenBuild maven = new MavenBuild(reactor, cache, options.maven, options.pluginVersion, System.getProperty("java.home"), out);
            build = maven;
            maven.checkedOut();
            Build.Result result = maven.run(List.of("verify", "-Dmaven.test.failure.ignore=true", "--fail-at-end",
                    "io.github.zeuspizza:yoriwake-maven-plugin:" + options.pluginVersion + ":doctor"), true);
            Properties written = new Properties();
            written.setProperty("head", head);
            String error = result.firstError();
            if (result.failed() && error != null) {
                written.setProperty("firstError", error);
            }
            try (java.io.Writer writer = Files.newBufferedWriter(new File(base, TRIAL_BUILD_FILE).toPath(), StandardCharsets.UTF_8)) {
                written.store(writer, null);
            }
            return 0;
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // Already shutting down: the hook runs.
            }
            if (options.keep) {
                out.println("[yoriwake] trial: the worktree is kept at " + worktree);
            } else {
                try {
                    git(top, "worktree", "remove", "--force", worktree.getAbsolutePath());
                } catch (IOException e) {
                    // The goal finds it left and fails the trial saying so; the build's evidence still counts.
                    out.println("[yoriwake] trial: could not remove the worktree " + worktree + ": " + e.getMessage());
                }
                for (String key : submoduleKeys(top)) {
                    if (!submoduleKeys.contains(key)) {
                        try {
                            git(top, "config", "--unset-all", key);
                        } catch (IOException e) {
                            out.println("[yoriwake] trial: could not take " + key + " out of the repository's config: " + e.getMessage());
                        }
                    }
                }
            }
        }
    }

    /** The {@code submodule.*} keys of the repository's own config; none when it has none. */
    private static Set<String> submoduleKeys(File top) {
        Set<String> keys = new LinkedHashSet<>();
        try {
            for (String line : lines(git(top, "config", "--local", "--name-only", "--get-regexp", "^submodule\\."))) {
                keys.add(line.trim());
            }
        } catch (IOException e) {
            // git exits 1 when no key matches.
        }
        return keys;
    }

    /** The full recording run at the oldest commit: its failures are the baseline, its map the first. */
    private Map<String, Object> stepZero(File worktree) throws Stop, IOException {
        checkout(worktree, chain.get(0));
        Build.Result result = build.trial(List.of());
        Map<String, Object> trial = build.trialJson();
        if (trial == null) {
            throw new Stop("the first commit of the replay did not build: " + result.firstError()
                    + ". A worktree holds only what git tracks, so a file the build reads but git ignores"
                    + " (local.properties, a secret) is a likely cause.", 1);
        }
        if (!Boolean.TRUE.equals(trial.get("pass")) && recordedTasks(trial) == 0) {
            Map<String, String> own = build.ownCopies();
            throw new Stop("the first commit's run recorded no test task, so there is no map to replay from: " + trial.get("failure")
                    + (own.isEmpty() ? "" : ". The build applies its own copy of the plugin there: " + own), 1);
        }
        Map<String, Object> row = row(0, chain.get(0), null, "baseline");
        row.put("recordingMillis", result.millis);
        Map<String, String> own = build.ownCopies();
        versions(row, own);
        List<Object> tasks = new ArrayList<>();
        for (Map<String, Object> task : trialTasks(trial)) {
            String path = (String) task.get("task");
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("task", path);
            entry.put("trialState", task.get("state"));
            entry.put("pluginVersion", ranVersion(own, path));
            entry.put("captureAfter", MapFiles.captureCommit(build.mapDir(path)));
            entry.put("failures", new ArrayList<>(MapFiles.failures(build.mapDir(path))));
            tasks.add(entry);
        }
        row.put("tasks", tasks);
        // A step's queries are part of its cost, and step 0 runs none of its own: one is timed here.
        long started = System.currentTimeMillis();
        try {
            build.query(chain.get(0), new File(worktree.getParentFile(), "query"), settings == null ? List.of() : settings.walkVariants());
        } catch (IOException e) {
            // Only its time is wanted, and a query that fails takes about as long to configure.
        }
        row.put("queryMillis", System.currentTimeMillis() - started);
        if (settings != null) {
            row.put("recordings", recordSettings(worktree));
        }
        return row;
    }

    /**
     * The maps the per-setting mode decides from besides the walk's, made at the first commit: the
     * default's map kept as it is now, and one recording per recording-time setting, each in a
     * project cache directory of its own. A budget picks from the default's map, as it would from
     * a previous recording.
     */
    private List<Object> recordSettings(File worktree) throws IOException {
        File base = worktree.getParentFile();
        File maps = build.mapRoot();
        File c0 = cacheFor(base, SettingsTable.C0);
        GradleBuild.deleteTree(c0);
        GradleBuild.copyTree(maps, new File(c0, MapFiles.MAP_ROOT_DIR));
        List<Object> recorded = new ArrayList<>();
        for (Settings.Setting setting : settings.measured(Settings.Kind.RECORDING)) {
            File cache = cacheFor(base, setting.name);
            GradleBuild.deleteTree(cache);
            if (setting.name.startsWith(Settings.BUDGET)) {
                File copied = new File(cache, MapFiles.MAP_ROOT_DIR);
                GradleBuild.copyTree(maps, copied);
                // Without its capture commit the map is not current, so the run records anew.
                MapFiles.dropCaptureCommits(copied);
            }
            List<String> flags = new ArrayList<>(setting.flags());
            if (options.isolatedCaptureForks != null) {
                flags.add("-Pyoriwake.isolatedCaptureForks=" + options.isolatedCaptureForks);
            }
            out.println("[yoriwake] replay: recording " + setting.name + " at the first commit");
            Build recording = newBuild(worktree, cache);
            Build.Result result = recording.trial(flags);
            Map<String, Object> trial = recording.trialJson();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("setting", setting.name);
            entry.put("millis", result.millis);
            boolean ok = trial != null && recordedTasks(trial) > 0;
            entry.put("state", ok ? "recorded" : "failed");
            if (!ok) {
                entry.put("error", trial == null ? result.firstError() : "it recorded no test task");
            }
            if (options.isolatedCaptureForks != null) {
                entry.put("forks", options.isolatedCaptureForks);
            }
            recorded.add(entry);
        }
        return recorded;
    }

    /** The project cache directory of a map the per-setting mode keeps beside the walk's. */
    private static File cacheFor(File base, String name) {
        return new File(base, "cache-" + name.replaceAll("[^A-Za-z0-9._-]", "_"));
    }

    private Map<String, Object> step(File worktree, int k, List<Map<String, Object>> rows) throws IOException {
        long started = System.currentTimeMillis();
        String commit = chain.get(k);
        out.println("[yoriwake] replay: step " + k + " of " + (chain.size() - 1) + ", " + commit.substring(0, 10));
        checkout(worktree, commit);
        holdMaps(worktree.getParentFile(), k);
        // The base the query is judged from: the last commit whose full run built.
        int lastBuilt = k - 1;
        while (lastBuilt > 0 && leftMapsAlone(rows.get(lastBuilt))) {
            lastBuilt--;
        }
        Map<String, String> captureBefore = new LinkedHashMap<>();
        for (Map<String, Object> task : rowTasks(rows.get(lastBuilt))) {
            String path = (String) task.get("task");
            captureBefore.put(path, MapFiles.captureCommit(build.mapDir(path)));
        }
        Map<String, Map<String, Object>> answers;
        String queryError = null;
        try {
            answers = build.query(chain.get(lastBuilt), new File(worktree.getParentFile(), "query"),
                    settings == null ? List.of() : settings.walkVariants());
        } catch (IOException e) {
            answers = Map.of();
            queryError = e.getMessage();
        }
        // Each map recorded once at the first commit, decided over everything since it.
        Map<String, Map<String, Map<String, Object>>> onceAnswers = new LinkedHashMap<>();
        if (settings != null) {
            for (String map : onceMaps(rows.get(0))) {
                Build once = newBuild(worktree, cacheFor(worktree.getParentFile(), map));
                try {
                    onceAnswers.put(map, once.query(chain.get(0), new File(worktree.getParentFile(), "query-once"), settings.mapVariants()));
                } catch (IOException e) {
                    // Its rows read this commit as not judged; the reason is only here.
                    out.println("[yoriwake] replay: the query on " + map + "'s map at " + commit.substring(0, 10) + " failed: " + e.getMessage());
                    onceAnswers.put(map, Map.of());
                }
            }
        }
        Build.Result result = build.trial(List.of());
        Map<String, Object> trial = result.timedOut() ? null : build.trialJson();
        Map<String, String> own = build.ownCopies();
        boolean otherRelease = trial != null && trialTasks(trial).stream().anyMatch(t -> otherRelease(own, (String) t.get("task")));
        if (trial == null && !result.timedOut() && own.values().stream().anyMatch(this::otherRelease)) {
            // Another release of the plugin cannot run this one's trial, so no test ran under the
            // replay's release, whether or not the commit compiles (the error says which). Its
            // tasks, as the last build listed them, are not judged, and the maps are put back as
            // the step found them: the next step is judged from the last commit that dated them.
            holdMaps(worktree.getParentFile(), k);
            Map<String, Object> row = row(k, commit, chain.get(lastBuilt), "judged");
            versions(row, own);
            row.put("error", result.firstError());
            row.put("mapsKept", true);
            List<Object> tasks = new ArrayList<>();
            for (Map<String, Object> last : rowTasks(rows.get(lastBuilt))) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("task", last.get("task"));
                entry.put("pluginVersion", ranVersion(own, (String) last.get("task")));
                entry.put("state", "undetermined");
                entry.put("reason", "plugin-version");
                tasks.add(entry);
            }
            row.put("tasks", tasks);
            row.put("millis", System.currentTimeMillis() - started);
            return row;
        }
        if (trial == null || (recordedOrRan(trial) == 0 && !otherRelease)) {
            // A build stopped mid-run, or a reactor whose earlier modules ran their tests before a later
            // one failed, may have recorded part of the maps; the commit did not build, so they are as they were.
            holdMaps(worktree.getParentFile(), k);
            Map<String, Object> row = row(k, commit, chain.get(lastBuilt), "unbuildable");
            versions(row, own);
            row.put("error", result.failed() ? result.firstError() : queryError);
            row.put("millis", System.currentTimeMillis() - started);
            return row;
        }
        Map<String, Object> row = row(k, commit, chain.get(lastBuilt), "judged");
        versions(row, own);
        List<Object> tasks = new ArrayList<>();
        for (Map<String, Object> t : trialTasks(trial)) {
            String path = (String) t.get("task");
            File mapDir = build.mapDir(path);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("task", path);
            entry.put("trialState", t.get("state"));
            entry.put("captureAfter", MapFiles.captureCommit(mapDir));
            entry.put("pluginVersion", ranVersion(own, path));
            tasks.add(entry);
            if (otherRelease(own, path)) {
                // Its run and its prediction came from another release than the one being replayed.
                entry.put("state", "undetermined");
                entry.put("reason", "plugin-version");
                continue;
            }
            int dated = Step.datedBase(captureBefore.get(path), chain, k, step -> leftMapCurrent(rows, step, path));
            Map<String, Object> answer = answers.get(path);
            String undetermined = Step.notJudged(t, dated, answer, queryError);
            if (undetermined != null) {
                entry.put("state", "undetermined");
                entry.put("reason", undetermined);
                continue;
            }
            boolean full = Boolean.TRUE.equals(answer.get("fullRun"));
            entry.put("state", full ? "forced" : "judged");
            entry.put("fullRunKind", answer.get("fullRunKind"));
            entry.put("selected", answer.get("selected") == null ? 0L : answer.get("selected"));
            entry.put("known", answer.get("known") == null ? 0L : answer.get("known"));
            List<Object> failures = classify(worktree, path, k, lastBuilt, answer, new ArrayList<>(MapFiles.failures(mapDir)));
            entry.put("failures", failures);
            if (settings != null) {
                decide(entry, failures, path, answer, onceAnswers);
            }
        }
        row.put("tasks", tasks);
        row.put("millis", System.currentTimeMillis() - started);
        return row;
    }

    /** Each failure of the step's full run, re-run alone at the commit and at the base, then classified. */
    private List<Object> classify(File worktree, String task, int k, int base, Map<String, Object> answer, List<String> failures)
            throws IOException {
        List<Object> classified = new ArrayList<>();
        if (failures.isEmpty()) {
            return classified;
        }
        // The failures a re-run can name, by their class.
        Set<String> filters = new LinkedHashSet<>();
        failures.forEach(id -> {
            if (Step.filter(id) != null) {
                filters.add(id);
            }
        });
        File mapDir = build.mapDir(task);
        List<String> stopped = new ArrayList<>();
        List<List<String>> atCommit;
        List<List<String>> atBase;
        if (filters.isEmpty()) {
            // No failure names a class to run alone, and a run without a filter is the whole task again.
            atCommit = Collections.nCopies(Classify.RERUNS_AT_COMMIT, null);
            atBase = Collections.nCopies(Classify.RERUNS_AT_BASE, null);
        } else {
            // The re-runs record too; the next step must judge from the map the full run left.
            File held = new File(worktree.getParentFile(), "map-before-reruns");
            GradleBuild.deleteTree(held);
            GradleBuild.copyTree(mapDir, held);
            try {
                atCommit = reruns(task, filters, Classify.RERUNS_AT_COMMIT, stopped);
                checkout(worktree, chain.get(base));
                try {
                    atBase = reruns(task, filters, Classify.RERUNS_AT_BASE, stopped);
                } finally {
                    checkout(worktree, chain.get(k));
                }
            } finally {
                GradleBuild.deleteTree(mapDir);
                GradleBuild.copyTree(held, mapDir);
                GradleBuild.deleteTree(held);
            }
        }
        for (String id : failures) {
            List<Classify.Outcome> commitOutcomes = new ArrayList<>();
            atCommit.forEach(lines -> commitOutcomes.add(lines == null ? Classify.Outcome.NO_RESULT : Step.outcome(lines, id)));
            List<Classify.Outcome> baseOutcomes = new ArrayList<>();
            boolean absent = true;
            for (List<String> lines : atBase) {
                Classify.Outcome outcome = lines == null ? Classify.Outcome.NO_RESULT : Step.outcome(lines, id);
                baseOutcomes.add(outcome);
                absent &= lines != null && outcome == Classify.Outcome.NO_RESULT;
            }
            Classify.Kind kind = Classify.classify(id, absent, baseOutcomes, commitOutcomes);
            boolean selected = Step.selected(answer, id);
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("id", id);
            failure.put("class", kind.token());
            failure.put("selected", selected);
            failure.put("atCommit", tokens(commitOutcomes));
            failure.put("atBase", tokens(baseOutcomes));
            if (!stopped.isEmpty()) {
                failure.put("rerunError", stopped.get(0));
            }
            if (!selected) {
                failure.put("why", why(answer));
            }
            classified.add(failure);
        }
        return classified;
    }

    /**
     * Each setting's decision for the task, by {@code <map>/<variant>}, and whether each failure was
     * selected under it: from the walk's answer's variants and from each map recorded once.
     */
    @SuppressWarnings("unchecked")
    private static void decide(Map<String, Object> entry, List<Object> failures, String task, Map<String, Object> answer,
                               Map<String, Map<String, Map<String, Object>>> onceAnswers) {
        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
        variants(SettingsTable.WALK, answer, byKey);
        onceAnswers.forEach((map, answers) -> {
            Map<String, Object> once = answers.get(task);
            if (once != null) {
                variants(map, once, byKey);
            }
        });
        Map<String, Object> decisions = new LinkedHashMap<>();
        byKey.forEach((key, variant) -> {
            Map<String, Object> decision = new LinkedHashMap<>();
            boolean full = Boolean.TRUE.equals(variant.get("fullRun"));
            decision.put("fullRun", full);
            decision.put("fullRunKind", variant.get("fullRunKind"));
            decision.put("selected", full ? variant.get("known") : variant.get("selected"));
            decision.put("known", variant.get("known"));
            decisions.put(key, decision);
        });
        entry.put("decisions", decisions);
        for (Object f : failures) {
            Map<String, Object> failure = (Map<String, Object>) f;
            Map<String, Object> selectedBy = new LinkedHashMap<>();
            byKey.forEach((key, variant) -> selectedBy.put(key, Step.selected(variant, (String) failure.get("id"))));
            failure.put("selectedBy", selectedBy);
        }
    }

    /** An answer's variants into {@code byKey} as {@code <map>/<variant>}, in this replay's spelling of a variant. */
    @SuppressWarnings("unchecked")
    private static void variants(String map, Map<String, Object> answer, Map<String, Map<String, Object>> byKey) {
        Object variants = answer.get("variants");
        if (variants instanceof Map) {
            ((Map<String, Object>) variants).forEach((name, variant) ->
                    byKey.put(map + "/" + Settings.normalized(name), (Map<String, Object>) variant));
        }
    }

    /** The maps recorded once whose recording succeeded, the default's own first among them. */
    @SuppressWarnings("unchecked")
    private static List<String> onceMaps(Map<String, Object> baseline) {
        List<String> maps = new ArrayList<>();
        Object recordings = baseline.get("recordings");
        if (!(recordings instanceof List)) {
            return maps;
        }
        maps.add(SettingsTable.C0);
        for (Object r : (List<Object>) recordings) {
            Map<String, Object> recording = (Map<String, Object>) r;
            if ("recorded".equals(recording.get("state"))) {
                maps.add((String) recording.get("setting"));
            }
        }
        return maps;
    }

    /**
     * The trial's per-test lines of each re-run; null for a run that ran no test at all. A re-run
     * stopped at its deadline adds its reason to {@code stopped}, and those after it on the same
     * side are not started: each would hang the same way.
     */
    private List<List<String>> reruns(String task, Set<String> filters, int times, List<String> stopped) throws IOException {
        List<List<String>> runs = new ArrayList<>();
        boolean timedOut = false;
        for (int i = 0; i < times; i++) {
            if (timedOut) {
                runs.add(null);
                continue;
            }
            Build.Rerun rerun = build.rerun(task, new ArrayList<>(filters));
            // A re-run stopped at its deadline has no result, whatever it wrote before.
            if (rerun.result.timedOut()) {
                timedOut = true;
                stopped.add(rerun.result.firstError());
            }
            runs.add(rerun.result.timedOut() ? null : rerun.lines);
        }
        return runs;
    }

    /** The release of the plugin that ran {@code task}: the build's own copy in its project, else the replay's. */
    private String ranVersion(Map<String, String> own, String task) {
        String copy = own.get(projectOf(task));
        return copy != null ? copy : options.pluginVersion;
    }

    /** Whether {@code task}'s project applied its own copy of another release, or of one it could not name. */
    private boolean otherRelease(Map<String, String> own, String task) {
        String copy = own.get(projectOf(task));
        return copy != null && otherRelease(copy);
    }

    private boolean otherRelease(String copy) {
        return copy.equals("unknown") || !copy.equals(options.pluginVersion);
    }

    /** A build of the replay's builds, stopped at the replay's current deadline. */
    Build newBuild(File worktree, File cache) {
        Build built = options.maven != null
                ? new MavenBuild(worktree, cache, options.maven, options.pluginVersion, System.getProperty("java.home"), out)
                : new GradleBuild(worktree, cache, options.initScripts, options.pluginVersion, System.getProperty("java.home"), out);
        built.deadline(deadline);
        boolean late;
        synchronized (this) {
            builds.add(built);
            late = stopping;
        }
        if (late) {
            built.stop();
        }
        return built;
    }

    /**
     * How long a build may run: the asked-for minutes, 0 for no limit; else, once step 0's full
     * run is measured, that many times it and at least the floor; before that, no limit.
     */
    static long deadline(Integer askedMinutes, long stepZeroMillis) {
        if (askedMinutes != null) {
            return askedMinutes * 60_000L;
        }
        return stepZeroMillis <= 0 ? 0 : Math.max(DEADLINE_AT_LEAST_MILLIS, DEADLINE_TIMES_STEP_ZERO * stepZeroMillis);
    }

    /** A step that left the maps as it found them: a commit that did not build, or one no test ran under this release. */
    private static boolean leftMapsAlone(Map<String, Object> row) {
        return "unbuildable".equals(row.get("state")) || Boolean.TRUE.equals(row.get("mapsKept"));
    }

    private static String projectOf(String task) {
        int at = task.lastIndexOf(':');
        return at <= 0 ? ":" : task.substring(0, at);
    }

    /** The plugin release the step's builds applied, and the projects that applied a copy of their own. */
    private void versions(Map<String, Object> row, Map<String, String> own) {
        row.put("pluginVersion", options.pluginVersion);
        if (!own.isEmpty()) {
            row.put("buildPluginVersions", new LinkedHashMap<String, Object>(own));
        }
    }

    /** Two hours, or what a test sets in {@code YORIWAKE_REPLAY_CONFIRM_ABOVE_SECONDS} to reach the stop without a two-hour estimate. */
    private static long confirmAbove() {
        String seconds = System.getenv("YORIWAKE_REPLAY_CONFIRM_ABOVE_SECONDS");
        return seconds == null ? CONFIRM_ABOVE_MILLIS : Long.parseLong(seconds) * 1000L;
    }

    @SuppressWarnings("unchecked")
    private static String why(Map<String, Object> answer) {
        List<Object> open = answer.get("incompleteReasons") instanceof List ? (List<Object>) answer.get("incompleteReasons") : List.of();
        String reason = "the map recorded it reaching none of the changed classes";
        return open.isEmpty() ? reason : reason + " (the answer was open: " + String.join("; ", (List<String>) (List<?>) open) + ")";
    }

    private static List<Object> tokens(List<Classify.Outcome> outcomes) {
        List<Object> tokens = new ArrayList<>();
        outcomes.forEach(o -> tokens.add(o.name().toLowerCase(Locale.ROOT)));
        return tokens;
    }

    /** Whether step {@code step} left the task's map as it was: a commit that did not build, or nothing new to record. */
    private boolean leftMapCurrent(List<Map<String, Object>> rows, int step, String task) {
        Map<String, Object> row = rows.get(step);
        if (leftMapsAlone(row)) {
            return true;
        }
        for (Map<String, Object> t : rowTasks(row)) {
            if (task.equals(t.get("task"))) {
                return "recorded".equals(t.get("trialState")) && !chain.get(step).equals(t.get("captureAfter"));
            }
        }
        return false;
    }

    private void writeReport(File output, Map<String, Object> key) throws IOException {
        Map<String, Object> conditions = conditions(key);
        Report report = new Report(key, conditions, checkpoint.rows());
        if (settings != null) {
            SettingsTable table = new SettingsTable(settingsKey(), checkpoint.rows());
            report.settings(table.json());
            Files.write(new File(output, "settings.md").toPath(), table.markdown(conditions).getBytes(StandardCharsets.UTF_8));
        }
        Files.write(new File(output, "replay.md").toPath(), report.markdown().getBytes(StandardCharsets.UTF_8));
        Files.write(new File(output, "replay.json").toPath(), (Json.write(report.json()) + "\n").getBytes(StandardCharsets.UTF_8));
        out.println("[yoriwake] replay: " + report.judgedCommits() + " commits judged; the report is " + new File(output, "replay.md"));
    }

    /** Ctrl-C or a killed task: the running build stops and the step in progress is written as unresolved. */
    void interrupted() {
        int step;
        List<Build> made;
        synchronized (this) {
            stopping = true;
            step = current;
            made = new ArrayList<>(builds);
        }
        made.forEach(Build::stop);
        Checkpoint open = checkpoint;
        if (open != null && step > 0) {
            try {
                Map<String, Object> row = row(step, chain.get(step), null, "unresolved");
                row.put("error", "the replay stopped during this step");
                open.append(row);
            } catch (IOException ignored) {
                // Nothing more can be kept; the step runs again on a resume either way.
            }
        }
    }

    /** Writes a finished step's row, unless the replay is stopping: then the stop's unresolved row stands. */
    private synchronized void append(Map<String, Object> row) throws IOException {
        if (stopping) {
            throw new IOException("the replay stopped");
        }
        checkpoint.append(row);
        current = -1;
    }

    /**
     * The maps as the step found them. A step started again on a resume restores them, so it judges
     * from the maps it would have judged from, not from those its own interrupted run left.
     */
    private void holdMaps(File base, int k) throws IOException {
        File maps = build.mapRoot();
        File held = new File(base, "maps-before-step");
        File marker = new File(base, "maps-before-step.step");
        if (marker.isFile() && String.valueOf(k).equals(new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8).trim())) {
            GradleBuild.deleteTree(maps);
            if (held.isDirectory()) {
                GradleBuild.copyTree(held, maps);
            }
            return;
        }
        marker.delete();
        GradleBuild.deleteTree(held);
        if (maps.isDirectory()) {
            GradleBuild.copyTree(maps, held);
        }
        Files.write(marker.toPath(), String.valueOf(k).getBytes(StandardCharsets.UTF_8));
    }

    /** A fresh run over an output that kept an earlier replay's worktree removes it, so none is left behind. */
    private void removeKept(File top, File state) {
        Properties saved = new Properties();
        try (InputStream in = new FileInputStream(state)) {
            saved.load(in);
        } catch (IOException e) {
            return;
        }
        File kept = new File(saved.getProperty("dir", ""));
        File worktree = new File(kept, "worktree");
        if (!worktree.isDirectory()) {
            return;
        }
        try {
            // Only a worktree git knows is removed, and its directory only after git let it go.
            git(top, "worktree", "remove", "--force", worktree.getAbsolutePath());
            GradleBuild.deleteTree(kept);
            out.println("[yoriwake] replay: removed the earlier replay's worktree " + worktree);
        } catch (IOException e) {
            out.println("[yoriwake] replay: left the earlier replay's worktree " + worktree + ": " + e.getMessage());
        }
    }

    private void refuseUpFront(File top) throws Stop, IOException {
        if (options.all && options.commits != null) {
            throw new Stop(options.option("all") + " and " + options.option("commits") + " ask for two different chains; give one of them", 2);
        }
        if (options.commits != null && options.commits < 1) {
            throw new Stop(options.option("commits") + " must be at least 1", 2);
        }
        boolean shallow = "true".equals(git(top, "rev-parse", "--is-shallow-repository").trim());
        if (shallow && options.all) {
            throw new Stop("this clone is shallow, so its whole history is not here; run git fetch --unshallow first", 2);
        }
        File attributes = new File(top, ".gitattributes");
        if (attributes.isFile() && new String(Files.readAllBytes(attributes.toPath()), StandardCharsets.UTF_8).contains("filter=lfs")) {
            try {
                git(top, "lfs", "version");
            } catch (IOException e) {
                throw new Stop("the repository stores files with Git LFS, and git lfs is not installed, so a worktree would hold pointers instead of files", 2);
            }
        }
    }

    private List<String> chain(File top, int n) throws Stop, IOException {
        String head = git(top, "rev-parse", "HEAD").trim();
        List<String> all = lines(git(top, "rev-list", "--first-parent", head));
        if (n < 0) {
            n = all.size() - 1;
        }
        if (all.size() < n + 1) {
            boolean shallow = "true".equals(git(top, "rev-parse", "--is-shallow-repository").trim());
            throw new Stop(shallow
                    ? "this clone is shallow and holds " + all.size() + " commits, fewer than the " + (n + 1) + " the replay needs; run git fetch --unshallow first"
                    : "the history has " + all.size() + " first-parent commits, fewer than the " + (n + 1) + " a replay of " + n + " needs", 2);
        }
        if (n < 1) {
            throw new Stop("the history has one commit, so there is nothing to replay", 2);
        }
        List<String> chain = new ArrayList<>(all.subList(0, n + 1));
        java.util.Collections.reverse(chain);
        return chain;
    }

    private Map<String, Object> key(File top, int n) throws IOException {
        Map<String, Object> key = new LinkedHashMap<>();
        List<String> roots = lines(git(top, "rev-list", "--max-parents=0", "HEAD"));
        key.put("rootCommit", roots.isEmpty() ? null : roots.get(roots.size() - 1));
        key.put("chainFirst", chain.get(0));
        key.put("chainLast", chain.get(n));
        key.put("commits", (long) n);
        key.put("pluginVersion", options.pluginVersion);
        key.put("jdk", System.getProperty("java.vendor") + " " + System.getProperty("java.version"));
        newBuild(null, null).key(key, top);
        key.put("settings", settingsKey());
        return key;
    }

    /** The per-setting mode's settings as the key holds them: each measured, or with why not. Empty without the mode. */
    private List<Map<String, Object>> settingsKey() {
        List<Map<String, Object>> list = new ArrayList<>();
        if (settings != null) {
            for (Settings.Setting setting : settings.all) {
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("name", setting.name);
                one.put("kind", setting.kind.name().toLowerCase(Locale.ROOT));
                one.put("reason", setting.reason);
                list.add(one);
            }
        }
        return list;
    }

    private Map<String, Object> conditions(Map<String, Object> key) {
        Map<String, Object> conditions = new LinkedHashMap<>();
        conditions.put("Repository", options.project.getName());
        conditions.put("Chain", key.get("chainFirst") + ".." + key.get("chainLast") + ", " + key.get("commits") + " first-parent commits");
        conditions.put("Plugin", key.get("pluginVersion"));
        conditions.put("JDK", key.get("jdk"));
        newBuild(null, null).conditions(conditions, key);
        conditions.put("Machine", System.getProperty("os.name") + " " + System.getProperty("os.arch") + ", "
                + Runtime.getRuntime().availableProcessors() + " processors");
        conditions.put("Date", Instant.now().toString().substring(0, 10));
        conditions.put("Full runs", "recording, as every trial run is; a plain run of the suite is not instrumented");
        return conditions;
    }

    private void checkout(File worktree, String commit) throws IOException {
        build.beforeCheckout();
        git(worktree, "checkout", "--quiet", "--detach", "--force", commit);
        if (new File(worktree, ".gitmodules").isFile()) {
            git(worktree, "submodule", "update", "--init", "--recursive");
        }
        build.checkedOut();
    }

    private static Map<String, Object> row(int step, String commit, String base, String state) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("step", (long) step);
        row.put("commit", commit);
        row.put("base", base);
        row.put("state", state);
        return row;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> trialTasks(Map<String, Object> trial) {
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (Object task : (List<Object>) trial.getOrDefault("tasks", List.of())) {
            Map<String, Object> t = (Map<String, Object>) task;
            if (!"no-tests".equals(t.get("state"))) {
                tasks.add(t);
            }
        }
        return tasks;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rowTasks(Map<String, Object> row) {
        Object tasks = row.get("tasks");
        return tasks instanceof List ? (List<Map<String, Object>>) tasks : List.of();
    }

    private static long recordedTasks(Map<String, Object> trial) {
        return trialTasks(trial).stream().filter(t -> "recorded".equals(t.get("state"))).count();
    }

    private static long recordedOrRan(Map<String, Object> trial) {
        return trialTasks(trial).stream().filter(t -> t.get("tests") != null).count();
    }

    private static String minutes(long millis) {
        return Math.max(1, Math.round(millis / 60000.0)) + " min";
    }

    private static String hours(long millis) {
        return String.format(Locale.ROOT, "%.1f h", millis / 3600000.0);
    }

    private static List<String> lines(String text) {
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (!line.isBlank()) {
                lines.add(line.trim());
            }
        }
        return lines;
    }

    static String git(File dir, String... args) throws IOException {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(dir).redirectErrorStream(true).start();
        process.getOutputStream().close();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (process.waitFor() != 0) {
                throw new IOException("git " + String.join(" ", args) + " failed: " + output.trim());
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        return output;
    }
}
