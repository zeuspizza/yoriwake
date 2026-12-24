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
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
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
            case "halt":
                Runtime.getRuntime().halt(0);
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
            case "query":
                query(args[1]);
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
        listing("open-through-handle", () -> {
            Files.write(Paths.get(root, "held.txt"), new byte[] {1});
            try (DirectoryStream<Path> directory = Files.newDirectoryStream(Paths.get(root))) {
                if (directory instanceof SecureDirectoryStream) {
                    ((SecureDirectoryStream<Path>) directory)
                            .newByteChannel(Paths.get("held.txt"), java.util.Collections.singleton(java.nio.file.StandardOpenOption.READ)).close();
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

    /**
     * One test for each way code asks after a file without opening it, each of a file named for the way,
     * which is there; and one that has the JDK's own class loader ask after a class directory's files.
     */
    private static void query(String root) throws Exception {
        listing("File.exists", () -> new File(root, "File.exists").exists());
        listing("File.length", () -> new File(root, "File.length").length());
        listing("File.lastModified", () -> new File(root, "File.lastModified").lastModified());
        listing("File.isFile", () -> new File(root, "File.isFile").isFile());
        listing("File.isDirectory", () -> new File(root, "File.isDirectory").isDirectory());
        listing("File.isHidden", () -> new File(root, "File.isHidden").isHidden());
        listing("File.canRead", () -> new File(root, "File.canRead").canRead());
        listing("File.canWrite", () -> new File(root, "File.canWrite").canWrite());
        listing("File.canExecute", () -> new File(root, "File.canExecute").canExecute());
        listing("Files.size", () -> Files.size(Paths.get(root, "Files.size")));
        listing("Files.exists", () -> Files.exists(Paths.get(root, "Files.exists")));
        listing("Files.notExists", () -> Files.notExists(Paths.get(root, "Files.notExists")));
        listing("Files.isRegularFile", () -> Files.isRegularFile(Paths.get(root, "Files.isRegularFile")));
        listing("Files.isDirectory", () -> Files.isDirectory(Paths.get(root, "Files.isDirectory")));
        listing("Files.isSymbolicLink", () -> Files.isSymbolicLink(Paths.get(root, "Files.isSymbolicLink")));
        listing("Files.isHidden", () -> Files.isHidden(Paths.get(root, "Files.isHidden")));
        listing("Files.isReadable", () -> Files.isReadable(Paths.get(root, "Files.isReadable")));
        listing("Files.isWritable", () -> Files.isWritable(Paths.get(root, "Files.isWritable")));
        listing("Files.isExecutable", () -> Files.isExecutable(Paths.get(root, "Files.isExecutable")));
        listing("Files.getLastModifiedTime", () -> Files.getLastModifiedTime(Paths.get(root, "Files.getLastModifiedTime")));
        listing("Files.getOwner", () -> Files.getOwner(Paths.get(root, "Files.getOwner")));
        listing("Files.getPosixFilePermissions", () -> {
            Path file = Paths.get(root, "Files.getPosixFilePermissions");
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.getPosixFilePermissions(file);
            } else {
                file.toFile().exists();
            }
        });
        listing("Files.getAttribute", () -> Files.getAttribute(Paths.get(root, "Files.getAttribute"), "size"));
        listing("Files.readAttributes", () -> Files.readAttributes(Paths.get(root, "Files.readAttributes"), "*"));
        listing("Files.readAttributes-class",
                () -> Files.readAttributes(Paths.get(root, "Files.readAttributes-class"), BasicFileAttributes.class));
        listing("Files.getFileAttributeView",
                () -> Files.getFileAttributeView(Paths.get(root, "Files.getFileAttributeView"), BasicFileAttributeView.class));
        Path direct = Paths.get(root, "provider");
        listing("provider", () -> direct.getFileSystem().provider().checkAccess(direct));
        listing("reflected", () -> File.class.getMethod("length").invoke(new File(root, "reflected")));
        try (URLClassLoader loader = new URLClassLoader(new URL[] {new File(root, "classes").toURI().toURL()}, null)) {
            listing("jdk", () -> loader.getResource("a/there.txt"));
        }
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
