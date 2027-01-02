package io.github.zeuspizza.yoriwake.mcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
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
        // No such file: the machine's own list may well name `target/`.
        git(top, "config", "core.excludesFile", new File(top, ".git/no-excludes").getAbsolutePath());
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
        // git names the submodule alone, whatever changed below it.
        String content = digest("sub/module");
        String whole = digest("sub");
        assertEquals(Set.of("sub/module"), TreeState.of(top, List.of()).changedIn(top, List.of("sub/module", "src"), List.of()));
        write("sub/module/x", "x");
        String edited = digest("sub/module");
        assertNotEquals(content, edited);
        String all = digest("sub");
        assertNotEquals(whole, all);
        String base = TreeState.of(top, List.of()).commit();
        git(new File(top, "sub"), "add", ".");
        git(new File(top, "sub"), "commit", "-q", "-m", "next");
        git(top, "config", "--file", ".gitmodules", "submodule.sub.ignore", "all");
        git(top, "add", "-f", "sub", ".gitmodules");
        git(top, "commit", "-q", "-m", "the submodule's next");
        assertEquals(List.of(edited, all), List.of(digest("sub/module"), digest("sub")));
        assertEquals(Set.of("sub/module"), TreeState.of(top, List.of()).changedIn(top, List.of("sub/module", "src"), List.of(base)));
    }

    /** However it got there: an edit, a commit, a deletion git still names. */
    @Test
    void theContentOfADirectoryIsTheSameWhateverIsCommitted() throws IOException {
        String base = digest("src");
        write("other/x", "x");
        write("src/out/x", "x");
        assertEquals(base, digest("src", "src/out"));
        assertTrue(new File(top, "src/out/x").delete());
        write("src/C.java", "c");
        assertTrue(new File(top, "src/A.java").delete());
        String edited = digest("src");
        assertNotEquals(base, edited);
        git(top, "add", ".");
        git(top, "commit", "-q", "-m", "next");
        assertEquals(edited, digest("src"));
    }

    private String digest(String module, String... output) throws IOException {
        return new ModuleFiles(top).digest(module, List.of(output));
    }

    private void repositoryAt(File directory) throws IOException {
        Files.createDirectories(directory.toPath());
        Files.writeString(new File(directory, "x").toPath(), "x");
        git(directory, "init", "-q");
        git(directory, "add", ".");
        git(directory, "commit", "-q", "-m", "base");
    }

    @Test
    void anEditGitSaysNothingOfInASubmoduleShows() throws IOException {
        File inner = new File(top, "ignored/inner");
        File middle = new File(top, "ignored/middle");
        repositoryAt(inner);
        repositoryAt(middle);
        git(middle, "submodule", "--quiet", "add", inner.getAbsolutePath(), "inner");
        git(middle, "config", "--file", ".gitmodules", "submodule.inner.ignore", "all");
        git(middle, "commit", "-q", "-a", "-m", "a submodule");
        git(top, "submodule", "--quiet", "add", middle.getAbsolutePath(), "mid");
        git(top, "submodule", "--quiet", "update", "--init", "--recursive");
        git(top, "commit", "-q", "-m", "a submodule");
        TreeState clean = TreeState.of(top, List.of());
        assertEquals(Set.of(), clean.changedIn(top, List.of("mid", "src"), List.of(clean.commit())));

        assertEquals(Set.of("mid"), movedBy(() -> write("mid/inner/x", "x2")));
        assertEquals(Set.of("mid"), TreeState.of(top, List.of()).changedIn(top, List.of("mid", "src"), List.of()));
        write("mid/inner/x", "x");
        git(new File(top, "mid"), "update-index", "--assume-unchanged", "x");
        assertEquals(Set.of("mid"), movedBy(() -> write("mid/x", "x2")));
    }

    /** git passes over a `.git` that is no repository, and answers for the one around it. */
    @Test
    @Timeout(60)
    void aSubmoduleWithoutARepositoryOfItsOwnEndsTheReading() throws IOException {
        File fresh = new File(top, "ignored/fresh");
        repositoryAt(new File(top, "ignored/other"));
        assertTrue(fresh.mkdirs());
        git(fresh, "init", "-q");
        git(fresh, "submodule", "--quiet", "add", new File(top, "ignored/other").getAbsolutePath(), "sub");
        assertTrue(new File(fresh, "sub/.git").delete() && new File(fresh, "sub/.git").mkdir());

        assertThrows(IOException.class, () -> TreeState.of(fresh, List.of()));
    }

    @Test
    void whatTheBuildWritesInAModuleThatIsASubmoduleIsNoEdit() throws IOException {
        repositoryAt(new File(top, "ignored/other"));
        git(top, "submodule", "--quiet", "add", new File(top, "ignored/other").getAbsolutePath(), "sub");
        git(top, "commit", "-q", "-m", "a submodule");
        TreeState before = TreeState.of(top, List.of("sub/build"));
        write("sub/build/report.txt", "1");
        assertEquals(Set.of(), TreeState.of(top, List.of("sub/build")).movedSince(before));
        write("sub/builder.txt", "1");
        assertEquals(Set.of("sub"), TreeState.of(top, List.of("sub/build")).movedSince(before));
    }

    @Test
    void whereGitComparesAnotherDirectoryThereIsNoState(@TempDir File other) throws IOException {
        git(top, "config", "core.worktree", other.getAbsolutePath());
        IOException refused = assertThrows(IOException.class, () -> TreeState.of(top, List.of()));
        assertTrue(refused.getMessage().contains("core.worktree"), refused.getMessage());
    }

    /** Java takes the letters of a file name from the locale it starts in, but for macOS and Windows. */
    @Test
    @EnabledOnOs(value = OS.LINUX, disabledReason = "Java writes every file name there, whatever the locale")
    void aNameTheLocaleHasNoLettersForIsRefusedAsUnreadable() throws IOException, InterruptedException {
        write("docs/stra\u00dfe.md", "a");
        ProcessBuilder posix = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(), "-cp", System.getProperty("java.class.path"),
                Fingerprint.class.getName(), top.getPath()).redirectErrorStream(true);
        posix.environment().put("LC_ALL", "C");

        Process process = posix.start();
        String told = new String(process.getInputStream().readAllBytes());

        assertEquals(1, process.waitFor());
        assertTrue(told.contains("java.io.IOException: Java cannot write the name of a file here"), told);
    }

    /** Prints the fingerprint of the files of the build in its argument. */
    static final class Fingerprint {
        public static void main(String[] args) throws IOException {
            System.out.print(TreeState.of(new File(args[0]), List.of()).fingerprint());
        }
    }

    /** git gives a hook in a linked worktree a {@code GIT_DIR}, by which it answers for the directory it is asked in alone. */
    @Test
    void startedByAHookInALinkedWorktreeTheWholeRepositoryIsSeen() throws IOException, InterruptedException {
        write("service/pom.xml", "<project/>");
        git(top, "add", ".");
        git(top, "commit", "-q", "-m", "service");
        git(top, "worktree", "add", "-q", "ignored/linked");
        File linked = new File(top, "ignored/linked");
        File service = new File(linked, "service");
        Files.writeString(new File(linked, "src/A.java").toPath(), "a2");
        ProcessBuilder hook = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(), "-cp", System.getProperty("java.class.path"),
                Fingerprint.class.getName(), service.getPath()).redirectError(ProcessBuilder.Redirect.INHERIT);
        hook.environment().put("GIT_DIR", new File(top, ".git/worktrees/linked").getPath());

        Process process = hook.start();
        String told = new String(process.getInputStream().readAllBytes());

        assertEquals(0, process.waitFor());
        assertEquals(TreeState.of(service, List.of()).fingerprint(), told);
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

    @Test
    void anotherWorktreeInsideTheRepositoryIsNoneOfItsFiles() throws IOException {
        assertEquals(Set.of(), movedBy(() -> {
            git(top, "worktree", "add", "-q", "trees/one");
            write("trees/one/src/A.java", "a2");
        }));
        // One of another repository may well be a part of the build.
        File other = new File(top, "ignored/other");
        assertTrue(other.mkdirs());
        Files.writeString(new File(other, "x").toPath(), "x");
        git(other, "init", "-q");
        git(other, "add", ".");
        git(other, "commit", "-q", "-m", "base");
        git(other, "worktree", "add", "-q", "../../library");
        assertEquals(Set.of("library/"), movedBy(() -> write("library/x", "x2")));
    }

    /** {@code edit} changes {@code path}, which must show in the same run, and after a commit, and be gone when undone. */
    private void assertShows(String path, IoAction edit, IoAction undo) throws IOException {
        TreeState before = TreeState.of(top, List.of());
        assertEquals(Set.of(), TreeState.of(top, List.of()).movedSince(before));
        edit.run();
        assertEquals(Set.of(path), TreeState.of(top, List.of()).movedSince(before));
        assertNotEquals(before.fingerprint(), TreeState.of(top, List.of(), before.commit()).fingerprint());
        undo.run();
        assertEquals(before.fingerprint(), TreeState.of(top, List.of(), before.commit()).fingerprint());
    }

    @Test
    void anEditShowsThroughEveryKindOfIndex() throws IOException {
        IoAction edit = () -> write("src/A.java", "a2");
        IoAction undo = () -> write("src/A.java", "a");

        // Named in the index alone, without its content.
        write("src/Later.java", "l");
        git(top, "add", "--intent-to-add", "src/Later.java");
        assertShows("src/Later.java", () -> write("src/Later.java", "l2"), () -> write("src/Later.java", "l"));
        assertShows("src/A.java", edit, undo);

        // Most of it in a second file, beside the first and not beside its copy.
        git(top, "update-index", "--split-index");
        git(top, "add", "src/Later.java");
        assertTrue(new File(top, ".git").list((directory, name) -> name.startsWith("sharedindex.")).length > 0);
        assertShows("src/A.java", edit, undo);
        assertShows("src/Later.java", () -> write("src/Later.java", "l2"), () -> write("src/Later.java", "l"));
        git(top, "update-index", "--no-split-index");
        git(top, "commit", "-q", "-m", "later");

        git(top, "update-index", "--skip-worktree", "src/A.java");
        assertShows("src/A.java", edit, undo);
        git(top, "update-index", "--no-skip-worktree", "src/A.java");
    }

    @Test
    void whatASparseCheckoutLeavesOutShowsWhenItComesUp() throws IOException {
        write("docs/one.txt", "1");
        git(top, "add", ".");
        git(top, "commit", "-q", "-m", "docs");
        git(top, "sparse-checkout", "set", "--cone", "--sparse-index", "src");
        assertFalse(new File(top, "docs/one.txt").exists());
        assertShows("src/A.java", () -> write("src/A.java", "a2"), () -> write("src/A.java", "a"));
        assertShows("docs/one.txt", () -> write("docs/one.txt", "other"), () -> assertTrue(new File(top, "docs/one.txt").delete()));
    }

    @Test
    void anEditOfTheSameLengthInTheSameInstantShows() throws IOException, InterruptedException {
        write("src/A.java", "z");
        git(top, "commit", "-q", "-a", "-m", "z");
        TreeState before = TreeState.of(top, List.of());
        File file = new File(top, "src/A.java");
        File index = new File(top, ".git/index");
        // git compares whole seconds, so in the second it read the file only the index's own time tells it to read it again.
        long second;
        int tries = 0;
        do {
            assertTrue(tries++ < 20, "no second was long enough");
            Thread.sleep(1_010 - System.currentTimeMillis() % 1_000);
            second = System.currentTimeMillis() / 1_000;
            write("src/A.java", "z");
            git(top, "update-index", "--refresh");
            write("src/A.java", "y");
        } while (index.lastModified() / 1_000 != second || file.lastModified() / 1_000 != second);
        Thread.sleep(1_010 - System.currentTimeMillis() % 1_000);

        assertEquals(Set.of("src/A.java"), TreeState.of(top, List.of()).movedSince(before));
    }

    @Test
    void theRepositorysOwnIndexIsLeftAlone() throws IOException {
        File index = new File(top, ".git/index");
        // Only touched, so git must read it to see that it is the same.
        assertTrue(new File(top, "src/A.java").setLastModified(System.currentTimeMillis() - 86_400_000));
        byte[] before = Files.readAllBytes(index.toPath());
        assertEquals(Set.of(), movedBy(() -> { }));
        assertArrayEquals(before, Files.readAllBytes(index.toPath()));
    }

    @Test
    void toldAgainstOneCommitTheFilesAreTheSameWhateverWasCommitted() throws IOException {
        write("src/A.java", "a2");
        write("src/New.java", "n");
        assertTrue(new File(top, "src/B.java").delete());
        TreeState before = TreeState.of(top, List.of());
        git(top, "add", ".");
        git(top, "commit", "-q", "-m", "next");
        assertEquals(before.fingerprint(), TreeState.of(top, List.of(), before.commit()).fingerprint());
        write("src/B.java", "b");
        assertNotEquals(before.fingerprint(), TreeState.of(top, List.of(), before.commit()).fingerprint());
        assertNull(TreeState.of(top, List.of(), "ab".repeat(20)));
        assertNull(TreeState.of(top, List.of(), "--output=x"));
    }

    @Test
    void aRepositoryWithoutACommitIsToldTheSameAfterItsFirst() throws IOException {
        File fresh = new File(top, "ignored/fresh");
        assertTrue(fresh.mkdirs());
        Files.writeString(new File(fresh, "x").toPath(), "x");
        git(fresh, "init", "-q");
        TreeState before = TreeState.of(fresh, List.of());
        git(fresh, "add", ".");
        git(fresh, "commit", "-q", "-m", "first");
        assertEquals(before.fingerprint(), TreeState.of(fresh, List.of(), before.commit()).fingerprint());
    }
}
