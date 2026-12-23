package io.github.zeuspizza.yoriwake.capturescript;

import io.github.zeuspizza.yoriwake.agent.capture.ClassAnnotations;
import io.github.zeuspizza.yoriwake.agent.engines.JUnit4Events;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReader;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SecureDirectoryStream;
import java.util.Arrays;
import java.util.zip.ZipFile;
import org.gradle.api.internal.tasks.testing.junit.JUnitTestClassExecutor;
import org.junit.runner.Description;

/**
 * Runs in a JVM the agent is attached to through its premain, as a host's test JVM is: the agent
 * installs what the command line asks for before this runs.
 */
public final class PremainScript {

    /** What Gradle's rewritten JUnit 4 processor sets when its {@code stop()} runs. */
    private static final String RUN_FINISHED_PROPERTY = "yoriwake.junit4.runFinished";

    private PremainScript() {}

    public static void main(String[] args) throws Exception {
        NoPlatform.check();
        switch (args[0]) {
            case "idle":
                break;
            case "read":
                read(args[1]);
                break;
            case "properties":
                properties();
                break;
            case "annotations":
                annotations();
                break;
            case "list":
                list(args[1]);
                break;
            case "internals":
                Internals.run();
                System.setProperty(RUN_FINISHED_PROPERTY, "true");
                break;
            case "relist":
                relist(args[1], args[2]);
                break;
            case "execute":
                execute(Arrays.copyOfRange(args, 1, args.length));
                break;
            default:
                throw new IllegalArgumentException(args[0]);
        }
    }

    /** One test, through the calls the rewritten {@code RunNotifier} makes, that reads a file. */
    private static void read(String file) throws IOException {
        Description test = Description.createTestDescription("com.acme.ReadTest", "reads");
        JUnit4Events.started(test);
        try (FileInputStream in = new FileInputStream(file)) {
            in.read();
        }
        JUnit4Events.finished(test);
        System.setProperty(RUN_FINISHED_PROPERTY, "true");
    }

    /**
     * One test that reads system properties every way the agent hooks, and has the JDK read one for
     * itself: the XML factory lookup reads its own property, the factory's name. A read before the
     * test plan starts is the host's, not a test's.
     */
    private static void properties() throws Exception {
        System.getProperty("before.plan");
        Description test = Description.createTestDescription("com.acme.PropertyTest", "reads");
        JUnit4Events.started(test);
        System.getProperty("a.b");
        System.getProperty("c.d", "default");
        Integer.getInteger("n");
        Long.getLong("l", 1L);
        Boolean.getBoolean("f");
        System.getProperties().forEach((name, value) -> { });
        javax.xml.parsers.DocumentBuilderFactory.newInstance();
        JUnit4Events.finished(test);
        System.setProperty(RUN_FINISHED_PROPERTY, "true");
    }

    /**
     * One test during which the agent reads a class's annotations, never loading it: what that
     * read touches is the agent's, not the test's.
     */
    private static void annotations() {
        Description test = Description.createTestDescription("com.acme.AnnotatedTest", "reads");
        JUnit4Events.started(test);
        System.out.println("carried " + ClassAnnotations.JVM.of("io.github.zeuspizza.yoriwake.capturescript.AnnotatedFixture"));
        JUnit4Events.finished(test);
        System.setProperty(RUN_FINISHED_PROPERTY, "true");
    }

    /**
     * One test for each way code lists a directory or an archive, or asks for a class file as a
     * resource. Each has a directory or name of its own beneath {@code root}, named for the way;
     * {@code exploded} holds a module's descriptor.
     */
    private static void list(String root) throws Exception {
        listing("file-list", () -> new File(root, "file-list").list());
        listing("file-listFiles", () -> new File(root, "file-listFiles").listFiles((dir, name) -> false));
        listing("files-list", () -> Files.list(Paths.get(root, "files-list")).close());
        listing("files-walk", () -> Files.walk(Paths.get(root, "files-walk")).close());
        listing("directory-stream", () -> Files.newDirectoryStream(Paths.get(root, "directory-stream"), "*.class").close());
        listing("file-url", () -> new File(root, "file-url").toURI().toURL().openStream().close());
        listing("jar-entries", () -> {
            try (ZipFile zip = new ZipFile(new File(root, "jar-entries.jar"))) {
                zip.entries();
            }
        });
        listing("jar-size", () -> {
            try (ZipFile zip = new ZipFile(new File(root, "jar-size.jar"))) {
                zip.size();
            }
        });
        // Each reaches one hook only: a loader that finds nothing itself asks no other.
        AskingLoader asking = new AskingLoader();
        listing("get-resource", () -> asking.getResource("a/GetResource.class"));
        listing("get-resources", () -> asking.getResources("a/GetResources.class"));
        listing("find-in-module", () -> asking.findResource("module", "a/FindInModule.class"));
        try (URLClassLoader own = new URLClassLoader(new URL[0], null)) {
            listing("child-first", () -> own.findResource("a/ChildFirst.class"));
            listing("child-first-all", () -> own.findResources("a/ChildFirstAll.class"));
        }
        // From a class of a named module.
        listing("module-resource", () -> java.sql.Driver.class.getResource("/a/ModuleResource.class"));
        listing("module-stream", () -> java.sql.Driver.class.getResourceAsStream("/a/ModuleStream.class"));
        try (ModuleReader reader = ModuleFinder.of(Paths.get(root, "exploded")).findAll().iterator().next().open()) {
            listing("reader-find", () -> reader.find("a/ReaderFind.class"));
            listing("reader-open", () -> open(reader));
            listing("reader-read", () -> reader.read("a/ReaderRead.class"));
        }
        listing("through-handle", () -> {
            try (DirectoryStream<Path> directory = Files.newDirectoryStream(Paths.get(root))) {
                if (directory instanceof SecureDirectoryStream) {
                    System.out.println("listed through a handle");
                    ((SecureDirectoryStream<Path>) directory).newDirectoryStream(Paths.get("file-list")).close();
                }
            }
        });
        System.setProperty(RUN_FINISHED_PROPERTY, "true");
    }

    /**
     * One test that lists a directory outside {@code root}, twice, then again once a link into the
     * root has its name, put there in one {@code way}. In a JVM of its own: after its first link none
     * remembers where a directory is.
     */
    private static void relist(String root, String way) throws Exception {
        Path outside = Files.createTempDirectory("outside");
        Path listed = Files.createDirectory(outside.resolve("listed"));
        Path target = Paths.get(root, way);
        // Made by a process, which no hook on this JVM's own links sees.
        Path ready = outside.resolve("ready");
        if (!way.equals("linked")) {
            new ProcessBuilder("ln", "-s", target.toString(), ready.toString()).start().waitFor();
        }
        listing(way, () -> {
            listed.toFile().list();
            listed.toFile().list();
            Files.delete(listed);
            switch (way) {
                case "linked":
                    Files.createSymbolicLink(listed, target);
                    break;
                case "copied":
                    Files.copy(ready, listed, LinkOption.NOFOLLOW_LINKS);
                    break;
                case "moved":
                    Files.move(ready, listed);
                    break;
                default:
                    ready.toFile().renameTo(listed.toFile());
            }
            listed.toFile().list();
        });
        System.setProperty(RUN_FINISHED_PROPERTY, "true");
    }

    private static void open(ModuleReader reader) throws IOException {
        try {
            reader.open("a/ReaderOpen.class");
        } catch (java.nio.file.NoSuchFileException absent) {
            // What it asked for is what counts.
        }
    }

    /** A loader with no parent that defines and finds nothing. */
    private static final class AskingLoader extends ClassLoader {
        AskingLoader() {
            super(null);
        }

        @Override
        public URL findResource(String module, String name) throws IOException {
            return super.findResource(module, name);
        }
    }

    interface Listing {
        void run() throws Exception;
    }

    static void listing(String way, Listing listing) throws Exception {
        Description test = Description.createTestDescription("com.acme.ListingTest", way);
        JUnit4Events.started(test);
        listing.run();
        JUnit4Events.finished(test);
    }

    /** Hands each class to Gradle's executor, and says which ran. */
    private static void execute(String[] classes) throws ClassNotFoundException {
        JUnitTestClassExecutor executor = new JUnitTestClassExecutor();
        for (String name : classes) {
            if (executor.execute(name)) {
                System.out.println("ran " + name);
            }
        }
    }
}
