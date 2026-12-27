package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.zeuspizza.yoriwake.mcp.MapFiles;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunnerTest {

    @Test
    void aBuildMayRunFiveTimesStepZeroAndAtLeastHalfAnHourUnlessALimitIsAskedFor() {
        long minute = 60_000L;
        assertEquals(0, Runner.deadline(null, 0), "before step 0 is measured there is no limit");
        assertEquals(30 * minute, Runner.deadline(null, minute));
        assertEquals(50 * minute, Runner.deadline(null, 10 * minute));
        assertEquals(7 * minute, Runner.deadline(7, 10 * minute));
        assertEquals(0, Runner.deadline(0, 10 * minute), "0 lifts the limit");
    }

    @Test
    void aStopReachesEveryBuildTheReplayMadeAndOneMadeAfterIt(@TempDir File dir) {
        Runner runner = new Runner(new Runner.Options(), new PrintStream(OutputStream.nullOutputStream()));
        GradleBuild recording = (GradleBuild) runner.newBuild(dir, new File(dir, "cache"));

        runner.interrupted();
        GradleBuild later = (GradleBuild) runner.newBuild(dir, new File(dir, "cache"));

        for (GradleBuild build : List.of(recording, later)) {
            IOException stopped = assertThrows(IOException.class, () -> build.run(List.of("help")));
            assertEquals("the replay stopped", stopped.getMessage());
        }
    }

    private static final String TASK = "g:lib:maven-surefire-plugin:default-test";

    /** What initialising the submodule in a linked worktree writes to the repository's config. */
    private static final List<String> ADDED = List.of("submodule.specs.active", "submodule.specs.update", "submodule.specs.url");

    /** Of a submodule the user initialised before. */
    private static final List<String> OWN = List.of("submodule.own.active", "submodule.own.url");

    /**
     * Two commits holding a submodule, {@code specs}, that {@code update = none} registers without
     * cloning, and the user's own keys of another in the config.
     */
    private static File repository(File dir) throws IOException {
        File project = new File(dir, "project");
        Files.createDirectories(project.toPath());
        Runner.git(project, "init", "-q");
        Files.write(new File(project, ".gitmodules").toPath(),
                List.of("[submodule \"specs\"]", "\tpath = specs", "\turl = https://example.invalid/specs.git", "\tupdate = none"));
        Files.write(new File(project, "pom.xml").toPath(), List.of("<project/>"));
        Runner.git(project, "add", ".gitmodules", "pom.xml");
        Runner.git(project, "update-index", "--add", "--cacheinfo", "160000," + "1".repeat(40) + ",specs");
        commit(project, "one");
        commit(project, "two");
        Runner.git(project, "config", "submodule.own.url", "https://example.invalid/own.git");
        Runner.git(project, "config", "submodule.own.active", "true");
        return project;
    }

    private static void commit(File project, String message) throws IOException {
        Runner.git(project, "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false", "commit", "-q", "--allow-empty", "-m", message);
    }

    @Test
    void theReplayReadsTheCommitsThatAreThere(@TempDir File dir) throws IOException {
        File project = repository(dir);
        String first = Runner.git(project, "rev-parse", "HEAD~1").trim();
        String last = Runner.git(project, "rev-parse", "HEAD").trim();
        Runner.git(project, "replace", first, last);
        Files.createDirectories(new File(project, ".git/info").toPath());
        Files.writeString(new File(project, ".git/info/grafts").toPath(), last + "\n");

        assertEquals("one", Runner.git(project, "log", "-1", "--format=%s", first).trim());
        assertEquals(List.of(last, first), List.of(Runner.git(project, "rev-list", "--first-parent", "HEAD").trim().split("\n")));
    }

    private static List<String> submoduleKeys(File project) throws IOException {
        List<String> keys = new java.util.ArrayList<>(
                List.of(Runner.git(project, "config", "--local", "--name-only", "--get-regexp", "^submodule\\.").trim().split("\n")));
        java.util.Collections.sort(keys);
        return keys;
    }

    private static List<String> ownAndAdded() {
        List<String> keys = new java.util.ArrayList<>(OWN);
        keys.addAll(ADDED);
        return keys;
    }

    /** A replay or a trial of {@code project}, built by a stand-in {@code mvn} that records one execution and answers no query. */
    private static Runner.Options options(File dir, File project) throws IOException {
        File mvn = new File(dir, "mvn");
        String name = MapFiles.sanitize(TASK);
        Files.write(mvn.toPath(), List.of("#!/bin/sh",
                "for a in \"$@\"; do case \"$a\" in",
                "  *:query) exit 1 ;;",
                "  -Dyoriwake.internal.replayTrial=*) trial=\"${a#*=}\" ;;",
                "esac; done",
                "printf '" + TASK + "\\t\\t\\n' > \"$trial/executions.tsv\"",
                "printf 'SUCCESS\\tg.ATest\\tadds\\n' > \"$trial/" + name + ".tests\"",
                "mkdir -p '.yoriwake/yoriwake/" + name + "'",
                "git rev-parse HEAD > '.yoriwake/yoriwake/" + name + "/capture-commit'"));
        assertTrue(mvn.setExecutable(true));
        File settings = new File(dir, "settings.properties");
        Files.write(settings.toPath(), new byte[0]);
        Runner.Options options = new Runner.Options();
        options.project = project;
        options.output = new File(dir, "output");
        options.commits = 1;
        options.yes = true;
        options.pluginVersion = "1.2.3";
        options.maven = new MavenBuild.Launch();
        options.maven.mvn = mvn.getAbsolutePath();
        options.maven.settings = settings;
        return options;
    }

    private static void assumeShell() {
        assumeFalse(System.getProperty("os.name", "").toLowerCase().contains("win"), "the stand-in mvn is a shell script");
    }

    private static PrintStream silent() {
        return new PrintStream(OutputStream.nullOutputStream());
    }

    /** Runs {@code action} on the line that starts with {@code prefix}, in place of printing it. */
    private static PrintStream at(String prefix, Runnable action) {
        return new PrintStream(OutputStream.nullOutputStream()) {
            @Override
            public void println(String line) {
                if (line.startsWith(prefix)) {
                    action.run();
                }
            }
        };
    }

    @Test
    void aReplayThatEndsTakesItsSubmoduleKeysOutOfTheConfigAndLeavesTheUsersOwn(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        List<List<String>> during = new java.util.ArrayList<>();
        PrintStream out = at("[yoriwake] replay: step 1", () -> {
            try {
                during.add(submoduleKeys(project));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });

        assertEquals(0, new Runner(options(dir, project), out).run());

        assertEquals(List.of(ownAndAdded()), during, "the first checkout registered the submodule");
        assertEquals(OWN, submoduleKeys(project));
    }

    @Test
    void aReplayStoppedPartWayKeepsItsSubmoduleKeysUntilTheResumedOneEnds(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        Runner stopped = new Runner(options(dir, project), at("[yoriwake] replay: step 1", () -> {
            throw new IllegalStateException("stopped");
        }));
        assertThrows(IllegalStateException.class, stopped::run);
        assertEquals(ownAndAdded(), submoduleKeys(project), "its worktree is kept");

        Runner.Options resumed = options(dir, project);
        resumed.resume = true;
        assertEquals(0, new Runner(resumed, silent()).run());

        assertEquals(OWN, submoduleKeys(project));
    }

    @Test
    void aFreshReplayTakesOutTheSubmoduleKeysOfAKeptOneEvenWhenItsWorktreeIsGone(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        for (boolean gone : new boolean[] {false, true}) {
            Runner.Options kept = options(dir, project);
            kept.keep = true;
            String[] worktree = new String[1];
            String line = "[yoriwake] replay: the worktree is kept at ";
            PrintStream out = new PrintStream(OutputStream.nullOutputStream()) {
                @Override
                public void println(String printed) {
                    if (printed.startsWith(line)) {
                        worktree[0] = printed.substring(line.length());
                    }
                }
            };
            assertEquals(0, new Runner(kept, out).run());
            assertEquals(ownAndAdded(), submoduleKeys(project));
            if (gone) {
                GradleBuild.deleteTree(new File(worktree[0]).getParentFile());
            }

            assertEquals(0, new Runner(options(dir, project), silent()).run());

            assertEquals(OWN, submoduleKeys(project), "worktree gone: " + gone);
            assertFalse(new File(worktree[0]).exists());
        }
    }

    @Test
    void aSubmoduleTheUserChecksOutDuringAReplayKeepsItsKeys(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        PrintStream out = at("[yoriwake] replay: step 1", () -> assertTrue(new File(project, "specs/.git").mkdirs()));

        assertEquals(0, new Runner(options(dir, project), out).run());

        assertEquals(ownAndAdded(), submoduleKeys(project));
    }

    @Test
    void aSubmoduleAnotherWorktreeChecksOutDuringAReplayKeepsItsKeys(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        File other = new File(dir, "other");
        Runner.git(project, "worktree", "add", "-q", "--detach", other.getPath());
        PrintStream out = at("[yoriwake] replay: step 1", () -> assertTrue(new File(other, "specs/.git").mkdirs()));

        assertEquals(0, new Runner(options(dir, project), out).run());

        assertEquals(ownAndAdded(), submoduleKeys(project));
    }

    @Test
    void aSubmoduleTheUserSwitchedOffIsOffAgainAndAValueTheUserSetSinceStays(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        Runner.git(project, "config", "submodule.specs.active", "false");
        PrintStream out = at("[yoriwake] replay: step 1", () -> {
            try {
                assertEquals("true", Runner.git(project, "config", "submodule.specs.active").trim());
                Runner.git(project, "config", "submodule.specs.url", "https://mirror.invalid/specs.git");
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });

        assertEquals(0, new Runner(options(dir, project), out).run());

        assertEquals("false", Runner.git(project, "config", "submodule.specs.active").trim());
        assertEquals("https://mirror.invalid/specs.git", Runner.git(project, "config", "submodule.specs.url").trim());
        assertEquals(List.of("submodule.own.active", "submodule.own.url", "submodule.specs.active", "submodule.specs.url"), submoduleKeys(project));
    }

    @Test
    void aSubmoduleSwitchedOffBeforeAndCheckedOutDuringAReplayStaysOn(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        Runner.git(project, "config", "submodule.specs.active", "false");
        PrintStream out = at("[yoriwake] replay: step 1", () -> assertTrue(new File(project, "specs/.git").mkdirs()));

        assertEquals(0, new Runner(options(dir, project), out).run());

        assertEquals("true", Runner.git(project, "config", "submodule.specs.active").trim());
    }

    @Test
    void aSubmoduleSwitchedOffWhileCheckedOutIsOffAgain(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        assertTrue(new File(project, "specs/.git").mkdirs());
        Runner.git(project, "config", "submodule.specs.active", "false");

        assertEquals(0, new Runner(options(dir, project), silent()).run());

        assertEquals("false", Runner.git(project, "config", "submodule.specs.active").trim());
    }

    @Test
    void aSubmoduleSwitchedOffSinceAKeptReplayIsOffAfterTheNext(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        Runner.Options kept = options(dir, project);
        kept.keep = true;
        assertEquals(0, new Runner(kept, silent()).run());
        Runner.git(project, "config", "submodule.specs.active", "false");

        assertEquals(0, new Runner(options(dir, project), silent()).run());

        assertEquals("false", Runner.git(project, "config", "submodule.specs.active").trim());
    }

    @Test
    void keysThatCouldNotBeTakenOutAreTakenOutByTheNextReplay(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        File lock = new File(project, ".git/config.lock");
        PrintStream out = at("[yoriwake] replay: step 1", () -> {
            try {
                assertTrue(lock.createNewFile());
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        assertEquals(0, new Runner(options(dir, project), out).run());
        assertEquals(ownAndAdded(), submoduleKeys(project));
        assertTrue(lock.delete());

        assertEquals(0, new Runner(options(dir, project), silent()).run());

        assertEquals(OWN, submoduleKeys(project));
    }

    @Test
    void aStateFileOfAnotherRepositoryTakesNothingOut(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        File output = new File(dir, "output");
        Files.createDirectories(output.toPath());
        Files.write(new File(output, "replay.state").toPath(), List.of("dir=" + new File(dir, "gone").getPath(),
                "repository=" + new File(dir, "elsewhere").getPath(), "wrote.submodule.own.active=true"));

        assertEquals(0, new Runner(options(dir, project), silent()).run());

        assertEquals(OWN, submoduleKeys(project));
    }

    @Test
    void aTrialTakesOutTheSubmoduleKeysOfAKeptOne(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        Runner.Options kept = options(dir, project);
        kept.keep = true;
        new Runner(kept, silent()).trial();
        assertEquals(ownAndAdded(), submoduleKeys(project));

        new Runner(options(dir, project), silent()).trial();

        assertEquals(OWN, submoduleKeys(project));
    }

    /** A trial whose process exits as its build starts: the exit blocks this thread, so only the shutdown hook cleans up. */
    static final class StoppedTrial {
        public static void main(String[] args) throws IOException {
            new Runner(options(new File(args[0]), new File(args[1])), at("[yoriwake] replay: mvn ", () -> System.exit(3))).trial();
        }
    }

    @Test
    void aStoppedTrialTakesItsSubmoduleKeysOutOfTheConfigAndLeavesTheUsersOwn(@TempDir File dir) throws Exception {
        assumeShell();
        File project = repository(dir);
        File printed = new File(dir, "trial.log");
        Process trial = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(), "-cp",
                System.getProperty("java.class.path"), StoppedTrial.class.getName(), dir.getPath(), project.getPath())
                .redirectErrorStream(true).redirectOutput(printed).start();
        assertTrue(trial.waitFor(60, TimeUnit.SECONDS), "the trial did not stop");

        assertEquals(3, trial.exitValue(), new String(Files.readAllBytes(printed.toPath()), StandardCharsets.UTF_8));
        assertFalse(new File(dir, "output/worktree").exists());
        assertEquals(OWN, submoduleKeys(project));
    }
}
