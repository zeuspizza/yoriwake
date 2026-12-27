package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.zeuspizza.yoriwake.mcp.MapFiles;
import java.io.File;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MavenBuildTest {

    @Test
    void aCommitWithoutExtensionsGetsTheReplaysPluginAlone() {
        String written = MavenBuild.extensions(null, "1.2.3");
        assertTrue(written.contains("<artifactId>yoriwake-maven-plugin</artifactId>\n    <version>1.2.3</version>"), written);
        assertEquals(1, written.split("<extension>", -1).length - 1, written);
    }

    @Test
    void aCommitsOwnExtensionsAreKeptAndItsCopyOfThePluginReplaced() {
        String own = "<extensions>\n  <extension>\n    <groupId>io.github.zeuspizza</groupId>\n"
                + "    <artifactId>yoriwake-maven-plugin</artifactId>\n    <version>0.1.0</version>\n  </extension>\n"
                + "  <extension>\n    <groupId>org.apache.maven.extensions</groupId>\n"
                + "    <artifactId>maven-build-cache-extension</artifactId>\n    <version>1.2.0</version>\n  </extension>\n</extensions>\n";
        String written = MavenBuild.extensions(own, "1.2.3");
        assertTrue(written.contains("maven-build-cache-extension"), written);
        assertFalse(written.contains("0.1.0"), written);
        assertTrue(written.contains("<version>1.2.3</version>"), written);
        assertEquals(2, written.split("<extension>", -1).length - 1, written);
    }

    @Test
    void theFirstErrorIsMavensFirstErrorLineThatSaysSomething() {
        Build.Result result = new Build.Result(1, List.of("[INFO] Building lib", "[ERROR] ", "[ERROR] COMPILATION ERROR :", "[ERROR] x"),
                10, 0, MavenBuild.FIRST_ERROR);
        assertEquals("COMPILATION ERROR :", result.firstError());
    }

    @Test
    void aFailedLicenceCheckIsNamedAsTheCauseWithTheSwitchThatSkipsIt() {
        String rat = MavenBuild.likelyCause(List.of("[INFO] Building shenyu", "[ERROR] Failed to execute goal "
                + "org.apache.rat:apache-rat-plugin:0.15:check (default) on project shenyu: Too many files with unapproved license: 4"), "trial");
        assertTrue(rat.contains("refuses those the trial adds to its worktree (.mvn/extensions.xml, .yoriwake/)"), rat);
        assertTrue(rat.contains("-Drat.skip=true"), rat);
        // A line the check logs before Maven names the goal does not hide it.
        String mycila = MavenBuild.likelyCause(List.of("[ERROR] Missing header in: .mvn/extensions.xml", "[ERROR] Failed to execute goal "
                + "com.mycila:license-maven-plugin:5.1.2:check (default) on project demo: Some files do not have the expected license header."), "replay");
        assertTrue(mycila.contains("those the replay adds to its worktree"), mycila);
        assertTrue(mycila.contains("-Dlicense.skip=true"), mycila);
    }

    @Test
    void anotherFailureNamesTheFilesGitIgnoresAsTheLikelyCause() {
        String compile = MavenBuild.likelyCause(List.of("[ERROR] COMPILATION ERROR :", "[ERROR] Failed to execute goal "
                + "org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile (default-compile) on project lib: Compilation failure",
                "[ERROR] Failed to execute goal org.apache.rat:apache-rat-plugin:0.15:check (default) on project app: Too many files"), "trial");
        assertTrue(compile.startsWith("A worktree holds only what git tracks"), compile);
        assertFalse(compile.contains("rat.skip"), compile);
        // From 0.16.1 on RAT leaves hidden directories out, so what it refuses is the project's own.
        for (Map.Entry<String, Boolean> version : Map.of("0.13", true, "0.16", true, "0.16.1", false, "0.17", false, "1.0", false).entrySet()) {
            String cause = MavenBuild.likelyCause(List.of("[ERROR] Failed to execute goal org.apache.rat:apache-rat-plugin:" + version.getKey()
                    + ":check (default) on project demo: Too many files with unapproved license: 2"), "trial");
            assertEquals(version.getValue(), cause.contains("rat.skip"), version.getKey());
        }
    }

    @Test
    void eachExecutionTheBuildListedIsATaskInTheTrialsVerdict(@TempDir File dir) throws Exception {
        File cache = new File(dir, "cache");
        MavenBuild build = new MavenBuild(dir, cache, new MavenBuild.Launch(), "1.2.3", null, new PrintStream(OutputStream.nullOutputStream()));
        File trial = new File(dir, "cache.trial");
        Files.createDirectories(trial.toPath());
        String recorded = "g:lib:maven-surefire-plugin:default-test";
        String declined = "g:app:maven-surefire-plugin:default-test";
        String empty = "g:api:maven-surefire-plugin:default-test";
        String stale = "g:web:maven-surefire-plugin:default-test";
        Runner.git(dir, "init", "-q");
        Runner.git(dir, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "c");
        String head = Runner.git(dir, "rev-parse", "HEAD").trim();
        Files.write(new File(trial, "executions.tsv").toPath(), List.of(
                recorded + "\t\t", declined + "\tno-jacoco-plugin\tapp has no jacoco-maven-plugin prepare-agent execution", empty + "\t\t",
                stale + "\t\t"));
        Files.write(new File(trial, MapFiles.sanitize(recorded) + ".tests").toPath(), List.of("SUCCESS\tg.ATest\tadds"));
        Files.write(new File(trial, MapFiles.sanitize(empty) + ".tests").toPath(), new byte[0]);
        Files.write(new File(trial, MapFiles.sanitize(stale) + ".tests").toPath(), List.of("FAILURE\tg.WTest\tserves"));
        Files.createDirectories(build.mapDir(recorded).toPath());
        Files.write(new File(build.mapDir(recorded), "capture-commit").toPath(), (head + "\n").getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(build.mapDir(stale).toPath());
        Files.write(new File(build.mapDir(stale), "capture-commit").toPath(), "0123abc\n".getBytes(StandardCharsets.UTF_8));

        // A reactor that did not build leaves no verdict, whatever an earlier build reported.
        assertNull(build.trialJson());

        build.lastExit = 0;
        Map<String, Object> verdict = build.trialJson();
        assertEquals(false, verdict.get("pass"));
        assertEquals(List.of(
                Map.of("task", recorded, "state", "recorded", "tests", 1L),
                Map.of("task", empty, "state", "no-tests", "tests", 0L),
                // A map an earlier commit dated is not this build's recording.
                Map.of("task", stale, "state", "not-recorded", "tests", 1L)), only(verdict.get("tasks"), recorded, empty, stale));
        assertTrue(((String) verdict.get("failure")).startsWith(declined + ": no-jacoco-plugin"), (String) verdict.get("failure"));
    }

    @Test
    void aBuildStoppedWhilePrintingEndsInItsTimedOutResult(@TempDir File dir) throws Exception {
        assumeFalse(System.getProperty("os.name", "").toLowerCase().contains("win"), "the stand-in mvn is a shell script");
        // Killing a build closes its output, so a read under way can fail rather than end.
        File mvn = new File(dir, "mvn");
        Files.write(mvn.toPath(), List.of("#!/bin/sh", "while :; do echo working; done"));
        assertTrue(mvn.setExecutable(true));
        File worktree = new File(dir, "worktree");
        Files.createDirectories(worktree.toPath());
        MavenBuild.Launch launch = new MavenBuild.Launch();
        launch.mvn = mvn.getAbsolutePath();
        launch.settings = new File(dir, "settings.xml");
        MavenBuild build = new MavenBuild(worktree, new File(dir, "cache"), launch, "1.2.3", null, new PrintStream(OutputStream.nullOutputStream()));
        build.deadline(300);

        // A race, so several tries.
        for (int i = 0; i < 10; i++) {
            Build.Result result = build.run(List.of("test"), false);
            assertTrue(result.timedOut());
            assertTrue(result.failed());
        }
    }

    @Test
    void anInterruptedBuildsMapsGoBackUnlessAResumeAlreadyRestoredThem(@TempDir File dir) throws Exception {
        File cache = new File(dir, "cache");
        File worktree = new File(dir, "worktree");
        File home = new File(worktree, ".yoriwake");
        MavenBuild build = new MavenBuild(worktree, cache, new MavenBuild.Launch(), "1.2.3", null, new PrintStream(OutputStream.nullOutputStream()));

        Files.createDirectories(home.toPath());
        Files.write(new File(home, ".replay-owner").toPath(), cache.getAbsolutePath().getBytes(StandardCharsets.UTF_8));
        Files.write(new File(home, "partial").toPath(), new byte[0]);
        Files.createDirectories(cache.toPath());
        Files.write(new File(cache, "held").toPath(), new byte[0]);
        build.moveIn(home);
        assertTrue(new File(home, "held").isFile());
        assertFalse(new File(home, "partial").exists());

        GradleBuild.deleteTree(home);
        Files.createDirectories(home.toPath());
        Files.write(new File(home, ".replay-owner").toPath(), cache.getAbsolutePath().getBytes(StandardCharsets.UTF_8));
        Files.write(new File(home, "partial").toPath(), new byte[0]);
        build.moveIn(home);
        assertTrue(new File(home, "partial").isFile());
    }

    @Test
    void aRerunRunsOnlyTheFailedMethodsInTheirOwnModuleUnderTheirOwnPlugin() throws Exception {
        List<String> ids = List.of("[engine:junit-jupiter]/[class:g.ATest]/[method:adds()]",
                "[engine:junit-jupiter]/[class:g.BTest]", "[engine:junit-jupiter]/[method:orphan()]");
        List<String> surefire = MavenBuild.rerunArgs("g:lib:maven-surefire-plugin:default-test", ids);
        assertEquals(List.of("-pl", "g:lib", "-am"), surefire.subList(0, 3));
        assertTrue(surefire.containsAll(List.of("test", "-Dtest=g.ATest#adds,g.BTest")), surefire.toString());

        // Failsafe's tests run in verify; Surefire is pointed at a test no module has so it runs none.
        List<String> failsafe = MavenBuild.rerunArgs("g:lib:maven-failsafe-plugin:integration-test", ids);
        assertTrue(failsafe.containsAll(List.of("verify", "-Dit.test=g.ATest#adds,g.BTest", "-Dtest=YoriwakeReplayNoSuchTest",
                "-Dsurefire.failIfNoSpecifiedTests=false", "-Dfailsafe.failIfNoSpecifiedTests=false")), failsafe.toString());
    }

    @SuppressWarnings("unchecked")
    private static List<Object> only(Object tasks, String... keys) {
        return ((List<Map<String, Object>>) tasks).stream().filter(t -> List.of(keys).contains(t.get("task")))
                .map(t -> (Object) Map.copyOf(t)).collect(java.util.stream.Collectors.toList());
    }
}
