package io.github.zeuspizza.yoriwake.capturescript;

import io.github.zeuspizza.yoriwake.agent.capture.ClassAnnotations;
import io.github.zeuspizza.yoriwake.agent.engines.JUnit4Events;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Arrays;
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
