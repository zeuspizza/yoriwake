package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GradleBuildTest {

    @Test
    void noBuildStartsOnceTheReplayIsStopping(@TempDir File dir) {
        GradleBuild build = new GradleBuild(dir, new File(dir, "cache"), List.of(), null, null, new PrintStream(OutputStream.nullOutputStream()));
        build.stop();
        IOException stopped = assertThrows(IOException.class, () -> build.run(List.of("help")));
        assertEquals("the replay stopped", stopped.getMessage());
    }

    @Test
    void aHeldMapIsCopiedBackAsItWas(@TempDir File dir) throws Exception {
        File map = new File(dir, "map");
        Files.createDirectories(map.toPath());
        Files.write(new File(map, "coverage.tsv").toPath(), List.of("SUCCESSFUL\t1\tA\tid"));
        File held = new File(dir, "held");
        GradleBuild.copyTree(map, held);
        Files.write(new File(map, "coverage.tsv").toPath(), List.of("changed by a re-run"));
        GradleBuild.deleteTree(map);
        GradleBuild.copyTree(held, map);
        assertEquals(List.of("SUCCESSFUL\t1\tA\tid"), Files.readAllLines(new File(map, "coverage.tsv").toPath()));
    }

    /** A stand-in for the checkout's wrapper: a shell script, so these run where a shell does. */
    private static File wrapper(File dir, String body) throws IOException {
        assumeFalse(System.getProperty("os.name", "").toLowerCase().contains("win"), "the stand-in wrapper is a shell script");
        File gradlew = new File(dir, "gradlew");
        Files.write(gradlew.toPath(), List.of("#!/bin/sh", body));
        assertTrue(gradlew.setExecutable(true));
        return gradlew;
    }

    @Test
    void aBuildPastItsDeadlineIsStoppedWithWhatItStartedAndSaysWhy(@TempDir File dir) throws Exception {
        // The child sleeps in the background, as a test JVM a hung build waits on would.
        wrapper(dir, "sleep 120 &\necho $! > child.pid\nwait");
        GradleBuild build = new GradleBuild(dir, new File(dir, "cache"), List.of(), null, null, new PrintStream(OutputStream.nullOutputStream()));
        build.deadline(1500);

        long started = System.currentTimeMillis();
        Build.Result result = build.run(List.of("test"));

        assertTrue(System.currentTimeMillis() - started < 60_000, "the build was not stopped at its deadline");
        assertTrue(result.timedOut());
        assertTrue(result.failed());
        assertEquals("the build ran past the replay's deadline of 1 min and was stopped (--build-timeout sets it)", result.firstError());
        long child = Long.parseLong(Files.readAllLines(new File(dir, "child.pid").toPath()).get(0).trim());
        Thread.sleep(500);
        assertFalse(ProcessHandle.of(child).map(ProcessHandle::isAlive).orElse(false), "the build's child outlived it");
    }

    @Test
    void aBuildStoppedWhilePrintingEndsInItsTimedOutResult(@TempDir File dir) throws Exception {
        // Killing a build closes its output, so a read under way can fail rather than end.
        wrapper(dir, "while :; do echo working; done");
        GradleBuild build = new GradleBuild(dir, new File(dir, "cache"), List.of(), null, null, new PrintStream(OutputStream.nullOutputStream()));
        build.deadline(300);

        // A race, so several tries.
        for (int i = 0; i < 10; i++) {
            Build.Result result = build.run(List.of("test"));
            assertTrue(result.timedOut());
            assertTrue(result.failed());
        }
    }

    @Test
    void aBuildTheReplayStopsWhilePrintingSaysSo(@TempDir File dir) throws Exception {
        wrapper(dir, "while :; do echo working; done");
        GradleBuild build = new GradleBuild(dir, new File(dir, "cache"), List.of(), null, null, new PrintStream(OutputStream.nullOutputStream()));
        Thread stopper = new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                return;
            }
            build.stop();
        });
        stopper.start();

        IOException stopped = assertThrows(IOException.class, () -> build.run(List.of("test")));
        stopper.join();
        assertEquals("the replay stopped", stopped.getMessage());
    }

    @Test
    void aBuildWithinItsDeadlineRunsToItsEnd(@TempDir File dir) throws Exception {
        wrapper(dir, "echo done");
        GradleBuild build = new GradleBuild(dir, new File(dir, "cache"), List.of(), null, null, new PrintStream(OutputStream.nullOutputStream()));
        build.deadline(60_000);

        Build.Result result = build.run(List.of("test"));

        assertFalse(result.timedOut());
        assertEquals(0, result.exit);
        assertEquals(List.of("done"), result.lines);
    }

    @Test
    void theProjectsThatApplyTheirOwnCopyAreReadFromWhereTheBuildWasToldToWriteThem(@TempDir File dir) throws Exception {
        wrapper(dir, "for a in \"$@\"; do case \"$a\" in -Dyoriwake.replay.pluginVersions=*) "
                + "printf ':=0.9.0\\n:lib=0.10.0\\n' > \"${a#*=}\";; esac; done");
        GradleBuild build = new GradleBuild(dir, new File(dir, "cache"), List.of(), null, null, new PrintStream(OutputStream.nullOutputStream()));

        build.run(List.of("help"));
        assertEquals(Map.of(":", "0.9.0", ":lib", "0.10.0"), build.ownCopies());

        // The next build that writes nothing leaves no earlier build's copies behind.
        wrapper(dir, "true");
        build.run(List.of("help"));
        assertEquals(Map.of(), build.ownCopies());
    }
}
