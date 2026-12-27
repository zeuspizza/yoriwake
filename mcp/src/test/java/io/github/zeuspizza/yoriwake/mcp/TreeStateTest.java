package io.github.zeuspizza.yoriwake.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** An edit made while the tests ran must show, and what the build writes for itself must not. */
class TreeStateTest {

    @TempDir
    File top;

    static void git(File directory, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of("git", "-c", "user.name=t", "-c", "user.email=t@example.org", "-c", "commit.gpgsign=false",
                "-c", "protocol.file.allow=always"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(directory).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        try {
            assertEquals(0, process.waitFor(), output);
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    private void write(String path, String text) throws IOException {
        File file = new File(top, path);
        file.getParentFile().mkdirs();
        Files.writeString(file.toPath(), text);
    }

    @BeforeEach
    void repository() throws IOException {
        write("src/A.java", "a");
        write("src/B.java", "b");
        write(".gitignore", "ignored/\n");
        git(top, "init", "-q");
        git(top, "add", ".");
        git(top, "commit", "-q", "-m", "base");
    }

    private Set<String> movedBy(IoAction edit) throws IOException {
        TreeState before = TreeState.of(top, List.of("build"));
        edit.run();
        return TreeState.of(top, List.of("build")).movedSince(before);
    }

    private interface IoAction {
        void run() throws IOException;
    }

    @Test
    void anEditANewFileADeletionAndARenameShow() throws IOException {
        assertEquals(Set.of(), movedBy(() -> { }));
        assertEquals(Set.of("src/A.java"), movedBy(() -> write("src/A.java", "a2")));
        // Changed already, and once more.
        assertEquals(Set.of("src/A.java"), movedBy(() -> write("src/A.java", "a3")));
        assertEquals(Set.of("src/new one.java", "src/n\u00e4he.java"), movedBy(() -> {
            write("src/new one.java", "n");
            write("src/n\u00e4he.java", "n");
        }));
        assertEquals(Set.of("src/B.java", "src/C.java"), movedBy(() -> assertTrue(new File(top, "src/B.java").renameTo(new File(top, "src/C.java")))));
        assertEquals(Set.of("src/A.java"), movedBy(() -> assertTrue(new File(top, "src/A.java").delete())));
        assertEquals(Set.of("src/A.java"), movedBy(() -> write("src/A.java", "a")));
        assertEquals(Set.of("HEAD", "src/B.java", "src/C.java", "src/new one.java", "src/n\u00e4he.java"), movedBy(() -> {
            git(top, "add", ".");
            git(top, "commit", "-q", "-m", "next");
        }));
    }

    @Test
    void whatTheBuildWritesForItselfIsNoEdit() throws IOException {
        assertEquals(Set.of("builder/x"), movedBy(() -> {
            write("ignored/x", "x");
            write("build/x", "x");
            write(".gradle/x", "x");
            write("module/.yoriwake/x", "x");
            write("builder/x", "x");
        }));
    }

    @Test
    void aBuildBelowTheTopSeesTheWholeRepository() throws IOException {
        write("service/pom.xml", "<project/>");
        File service = new File(top, "service");
        TreeState before = TreeState.of(service, List.of("target"));
        write("service/target/x", "x");
        write("target/x", "x");
        write("src/A.java", "a2");
        assertEquals(Set.of("src/A.java", "target/x"), TreeState.of(service, List.of("target")).movedSince(before));
    }

    @Test
    void anEditInsideASubmoduleShows() throws IOException {
        File other = new File(top, "ignored/other");
        assertTrue(other.mkdirs());
        Files.writeString(new File(other, "x").toPath(), "x");
        git(other, "init", "-q");
        git(other, "add", ".");
        git(other, "commit", "-q", "-m", "base");
        git(top, "submodule", "--quiet", "add", other.getAbsolutePath(), "sub");
        git(top, "commit", "-q", "-m", "a submodule");
        assertEquals(Set.of("sub"), movedBy(() -> write("sub/x", "x2")));
        assertEquals(Set.of("sub"), movedBy(() -> write("sub/x", "x3")));
    }

    @Test
    void anEditGitWasToldToPassOverShows() throws IOException {
        git(top, "update-index", "--assume-unchanged", "src/A.java");
        git(top, "update-index", "--skip-worktree", "src/B.java");
        assertEquals(Set.of("src/A.java", "src/B.java"), movedBy(() -> {
            write("src/A.java", "a2");
            write("src/B.java", "b2");
        }));
    }

    @Test
    void outsideARepositoryThereIsNoState() {
        assertThrows(IOException.class, () -> TreeState.of(new File("/"), List.of()));
    }
}
