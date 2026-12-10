package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.List;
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
}
