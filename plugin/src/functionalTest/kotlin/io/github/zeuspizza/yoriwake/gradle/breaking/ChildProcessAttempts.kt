package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Attempts on the point from which a child process makes a JVM's touches unobservable. What a child
 * reads or runs is out of the agent's sight, so every later test in that JVM runs after any change.
 */
class ChildProcessAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    private val codec = source(
        "src/main/java/dev/sample/Codec.java",
        "package dev.sample;\npublic class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }",
    )

    private val other = source(
        "src/main/java/dev/sample/Other.java",
        "package dev.sample;\npublic class Other { public int one() { return 1; } }",
    )

    private val first = source(
        "src/test/java/dev/sample/A0UnrelatedTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """,
    )

    /** Executes Codec, so the change to it is covered and does not force a full run. */
    private val codecTest = source(
        "src/test/java/dev/sample/A9CodecTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A9CodecTest { @Test void reverses() { assertEquals("cba", new Codec().encode("abc")); } }
        """,
    )

    /** Codec's class file copied to a name that is not a class file: reading it dates nothing. */
    private val copiedCodecBuild = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        val copyCodec = tasks.register<Copy>("copyCodec") {
            dependsOn(tasks.compileJava)
            from(layout.buildDirectory.file("classes/java/main/dev/sample/Codec.class"))
            rename { "Codec.bytes" }
            into(layout.buildDirectory.dir("copies"))
        }
        tasks.test {
            useJUnitPlatform()
            dependsOn(copyCodec)
            systemProperty("codec.copy", layout.buildDirectory.file("copies/Codec.bytes").get().asFile.absolutePath)
        }
        """.trimIndent(),
    )

    /** Reads Codec's bytes as data and fails once the change adds "append" to them: never executes Codec. */
    private val reader = source(
        "src/test/java/dev/sample/A2ReaderTest.java",
        """
        package dev.sample;
        import java.nio.charset.StandardCharsets;
        import java.nio.file.Files;
        import java.nio.file.Paths;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertFalse;
        class A2ReaderTest {
            @Test void noAppend() throws Exception {
                byte[] bytes = Files.readAllBytes(Paths.get(System.getProperty("codec.copy")));
                assertFalse(new String(bytes, StandardCharsets.ISO_8859_1).contains("append"));
            }
        }
        """,
    )

    private fun changeCodec(dir: File) {
        val file = File(dir, codec.first)
        file.writeText(file.readText().replace("reverse()", "reverse().append(\"!\")"))
    }

    // Track: code reading. Boundary: ReadHooks.PROCESSES hooks only ProcessImpl.start, the one place
    // every child start bottoms out. ProcessBuilder.startPipeline is a third public entry, distinct
    // from ProcessBuilder.start and Runtime.exec, and it too reaches ProcessImpl.start, so a
    // pipeline of children makes the JVM unobserved as a single child does.
    @Test
    fun `a pipeline of child processes makes its JVM unobserved from that point`(@TempDir dir: File) {
        val pipeline = source(
            "src/test/java/dev/sample/A1PipelineTest.java",
            """
            package dev.sample;
            import java.lang.ProcessBuilder;
            import java.util.List;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1PipelineTest {
                @Test void runs() throws Exception {
                    List<Process> stages = ProcessBuilder.startPipeline(List.of(
                        new ProcessBuilder("/bin/echo", "hi"),
                        new ProcessBuilder("/bin/cat")));
                    for (Process p : stages) assertEquals(0, p.waitFor());
                }
            }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A2ReaderTest", Aim.Row("shares-jvm-unobserved"),
            listOf(codec, other, first, pipeline, reader, codecTest, classOrderByName),
            buildScript = copiedCodecBuild,
        ) { changeCodec(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    private val greeter = source(
        "src/main/java/dev/sample/Greeter.java",
        "package dev.sample;\npublic class Greeter { public static String greet() { return \"hello\"; } }",
    )

    /** Serves Greeter's answer on a loopback port, written with its pid to the file it is given. */
    private val greeterServer = source(
        "src/main/java/dev/sample/GreeterServer.java",
        """
        package dev.sample;
        import java.io.OutputStreamWriter;
        import java.io.Writer;
        import java.net.InetAddress;
        import java.net.ServerSocket;
        import java.net.Socket;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import java.nio.file.Paths;
        import java.nio.file.StandardCopyOption;
        public class GreeterServer {
            public static void main(String[] a) throws Exception {
                try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
                    Path handle = Paths.get(a[0]);
                    Path written = Paths.get(a[0] + ".tmp");
                    Files.writeString(written, server.getLocalPort() + " " + ProcessHandle.current().pid());
                    Files.move(written, handle, StandardCopyOption.ATOMIC_MOVE);
                    // Ends on its own if nothing stops it.
                    server.setSoTimeout(120_000);
                    while (true) {
                        try (Socket s = server.accept(); Writer w = new OutputStreamWriter(s.getOutputStream())) {
                            w.write(Greeter.greet());
                        }
                    }
                }
            }
        }
        """,
    )

    /** Asks the server the build started for its greeting: the test JVM never loads Greeter. */
    private fun serverTest(tag: String? = null) = source(
        "src/test/java/dev/sample/A1ServerTest.java",
        """
        package dev.sample;
        import java.net.InetAddress;
        import java.net.Socket;
        import java.nio.file.Files;
        import java.nio.file.Paths;
        import org.junit.jupiter.api.Tag;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        ${tag?.let { "@Tag(\"$it\")" }.orEmpty()}
        class A1ServerTest {
            @Test void greets() throws Exception {
                String handle = Files.readString(Paths.get(System.getProperty("greeter.handle")));
                int port = Integer.parseInt(handle.split(" ")[0]);
                try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
                    assertEquals("hello", new String(s.getInputStream().readAllBytes()));
                }
            }
        }
        """,
    )

    /**
     * A JVM the build starts from the main classpath before `test` and stops after it: a server, or
     * a container made from the build's image, which the test JVM only talks to over a socket.
     */
    private fun serverBuild(declaration: String = "") = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        abstract class StartGreeter : DefaultTask() {
            @get:Classpath abstract val classpath: ConfigurableFileCollection
            @get:Internal abstract val handle: RegularFileProperty
            @TaskAction fun start() {
                val file = handle.get().asFile
                file.delete()
                file.parentFile.mkdirs()
                val java = ProcessHandle.current().info().command().get()
                ProcessBuilder(java, "-cp", classpath.asPath, "dev.sample.GreeterServer", file.absolutePath)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                val deadline = System.currentTimeMillis() + 30_000
                while (!file.exists()) {
                    check(System.currentTimeMillis() < deadline) { "the server did not start" }
                    Thread.sleep(50)
                }
            }
        }
        abstract class StopGreeter : DefaultTask() {
            @get:Internal abstract val handle: RegularFileProperty
            @TaskAction fun stop() {
                val file = handle.get().asFile
                if (!file.exists()) return
                ProcessHandle.of(file.readText().trim().split(" ")[1].toLong()).ifPresent { it.destroy() }
                file.delete()
            }
        }
        val greeterHandle = layout.buildDirectory.file("greeter/handle")
        val stopGreeter = tasks.register<StopGreeter>("stopGreeter") { handle.set(greeterHandle) }
        val startGreeter = tasks.register<StartGreeter>("startGreeter") {
            classpath.from(sourceSets.main.get().runtimeClasspath)
            handle.set(greeterHandle)
        }
        tasks.test {
            useJUnitPlatform()
            dependsOn(startGreeter)
            finalizedBy(stopGreeter)
            systemProperty("greeter.handle", greeterHandle.get().asFile.absolutePath)
        }
        stopGreeter { mustRunAfter(tasks.test) }
        $declaration
        """.trimIndent(),
    )

    private val serverSuite = listOf(greeter, greeterServer, other, first, codec, codecTest, classOrderByName)

    private fun changeGreeter(dir: File) {
        val file = File(dir, greeter.first)
        file.writeText(file.readText().replace("\"hello\"", "\"hello!\""))
    }

    // Track: code run outside the test JVM. Boundary: a JVM the build starts before `test` runs the
    // project's classes where no agent sees them, and a socket says nothing about which classes the
    // other side runs. Greeter is loaded by no test JVM, so its change selects nothing: the test
    // that drives the server is skipped. A limit, closed by the declarations below.
    @Test
    fun `a server the build starts before the test task runs a changed class no test JVM sees`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ServerTest", Aim.Row("DECLARES_CHANGED_PATH"),
            serverSuite + serverTest(), buildScript = serverBuild(),
        ) { changeGreeter(it) }

        assertOutcome(Outcome.GAP, result)
    }

    @Test
    fun `a depends-on tag over the main sources selects the test that drives the server`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ServerTest", Aim.Row("DECLARES_CHANGED_PATH"),
            serverSuite + serverTest(tag = "yoriwake-depends-on:src/main/**"), buildScript = serverBuild(),
        ) { changeGreeter(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }

    @Test
    fun `dependsOn over the main sources runs the task that drives the server in full`(@TempDir dir: File) {
        val result = attempt(
            dir, "dev.sample.A1ServerTest", Aim.Forced("declared-path-changed"),
            serverSuite + serverTest(), buildScript = serverBuild("yoriwake { dependsOn(\"test\", \"src/main/**\") }"),
        ) { changeGreeter(it) }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** Runs its argument class's main in a JVM of its own once, when it is first loaded. */
    private val launcher = source(
        "src/main/java/dev/sample/Launcher.java",
        """
        package dev.sample;
        public class Launcher {
            public static final String OUTPUT;
            static {
                try {
                    String java = ProcessHandle.current().info().command().orElseThrow();
                    String main = new StringBuilder("looT.elpmas.ved").reverse().toString();
                    Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), main).start();
                    OUTPUT = new String(child.getInputStream().readAllBytes());
                    if (child.waitFor() != 0) throw new IllegalStateException("the tool failed");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            public static String output() { return OUTPUT; }
        }
        """,
    )

    private val tool = source(
        "src/main/java/dev/sample/Tool.java",
        "package dev.sample;\npublic class Tool { public static void main(String[] a) { System.out.print(\"tool\"); } }",
    )

    // Track: code reading. Boundary: a changed class no test JVM loaded is proved untested only when
    // no capturing JVM touched it, and a child process is a touch of every class from that point.
    // Here the child starts in a main class's static initialiser, not in test code, and runs the
    // changed class by a name no class constant holds: no test JVM loads it, so nothing dates it
    // and nothing may prove it absent.
    @Test
    fun `a child JVM a main class's initialiser starts runs a changed class no test JVM loads`(@TempDir dir: File) {
        val target = source(
            "src/test/java/dev/sample/A1LauncherTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1LauncherTest { @Test void toolRan() { assertEquals("tool", Launcher.output()); } }
            """,
        )
        val result = attempt(
            dir, "dev.sample.A1LauncherTest", Aim.Forced("no-coverage-for-changed"),
            listOf(launcher, tool, other, first, target, classOrderByName),
        ) {
            val file = File(it, tool.first)
            file.writeText(file.readText().replace("\"tool\"", "\"tool!\""))
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: an archive read counts as a read of each class file in it, so
    // a test that hands the project's jar to another process is dated by the classes in it. Here
    // the jar is stored uncompressed, opened as a file channel and memory-mapped rather than read
    // through a stream, and written to a Unix-domain socket, as a container daemon is talked to;
    // the other end checks the bytes, so the test fails when a class in the jar changes.
    @Test
    fun `a stored jar memory-mapped and written to a Unix socket is held by the classes in it`(@TempDir dir: File) {
        val image = source(
            "src/test/java/dev/sample/A1ImageTest.java",
            """
            package dev.sample;
            import java.net.StandardProtocolFamily;
            import java.net.UnixDomainSocketAddress;
            import java.nio.ByteBuffer;
            import java.nio.MappedByteBuffer;
            import java.nio.channels.FileChannel;
            import java.nio.channels.ServerSocketChannel;
            import java.nio.channels.SocketChannel;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.nio.file.Paths;
            import java.nio.file.StandardOpenOption;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertFalse;
            class A1ImageTest {
                @Test void handsTheJarOver() throws Exception {
                    Path socket = Files.createTempDirectory("daemon").resolve("d.sock");
                    UnixDomainSocketAddress address = UnixDomainSocketAddress.of(socket);
                    try (ServerSocketChannel daemon = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                        daemon.bind(address);
                        String[] received = new String[1];
                        Thread sink = new Thread(() -> {
                            try (SocketChannel s = daemon.accept()) {
                                ByteBuffer buffer = ByteBuffer.allocate(1 << 20);
                                StringBuilder all = new StringBuilder();
                                while (s.read(buffer) > 0) {
                                    buffer.flip();
                                    all.append(StandardCharsets.ISO_8859_1.decode(buffer));
                                    buffer.clear();
                                }
                                received[0] = all.toString();
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                        });
                        sink.start();
                        try (FileChannel jar = FileChannel.open(Paths.get(System.getProperty("app.jar")), StandardOpenOption.READ);
                             SocketChannel client = SocketChannel.open(address)) {
                            MappedByteBuffer bytes = jar.map(FileChannel.MapMode.READ_ONLY, 0, jar.size());
                            while (bytes.hasRemaining()) client.write(bytes);
                        }
                        sink.join();
                        assertFalse(received[0].contains("hello!"));
                    }
                }
            }
            """,
        )
        val greeterTest = source(
            "src/test/java/dev/sample/A9GreeterTest.java",
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A9GreeterTest { @Test void greets() { assertEquals("hello", Greeter.greet()); } }
            """,
        )
        val storedJar = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            """
            tasks.jar { entryCompression = ZipEntryCompression.STORED }
            tasks.test {
                useJUnitPlatform()
                dependsOn(tasks.jar)
                systemProperty("app.jar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
            }
            """.trimIndent(),
        )
        val result = attempt(
            dir, "dev.sample.A1ImageTest", Aim.Row("shares-jvm-changed-class"),
            listOf(greeter, other, first, image, greeterTest, classOrderByName),
            buildScript = storedJar,
        ) { changeGreeter(it) }

        assertOutcome(Outcome.HELD_BY_RULE, result)
    }
}
