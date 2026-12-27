package io.github.zeuspizza.yoriwake.agent.host;

import java.util.ArrayList;
import java.util.List;

/**
 * Gradle as the host build. The only place the agent names Gradle's internals, which no Gradle
 * release promises to keep.
 */
public final class GradleHost implements HostBuild {

    static final GradleHost INSTANCE = new GradleHost();

    /** Set by Gradle on each forked test worker; absent outside a Gradle test task. */
    static final String WORKER_ID_PROPERTY = "org.gradle.test.worker";

    /**
     * Gradle's JUnit 4 processors, before and after Gradle 9 renamed them.
     *
     * <p>JUnit 4 has no end-of-run event under Gradle. The processor's {@code stop()} runs on the
     * test thread after the last test, and a JVM that dies first never reaches it. A processor with
     * neither name is not rewritten, and its maps are never dated.
     */
    private static final String[] JUNIT4_PROCESSORS = {
        "org/gradle/api/internal/tasks/testing/junit/AbstractJUnitTestClassProcessor",
        "org/gradle/api/internal/tasks/testing/junit/AbstractJUnitTestDefinitionProcessor",
    };

    /**
     * Set by the rewritten processor's {@code stop()}, read at shutdown.
     *
     * <p>A property rather than a call into this agent: Gradle's processor classloader filters the
     * application classpath, so a call from there would throw {@code NoClassDefFoundError} into
     * Gradle's worker.
     */
    public static final String RUN_FINISHED_PROPERTY = "yoriwake.junit4.runFinished";

    /**
     * Gradle's JUnit 4 executors, before and after Gradle 9 and from 9.10, each with the method that ends in
     * Gradle's own return for a class its filters emptied: the class, the method and its descriptor.
     */
    private static final String[][] JUNIT4_EXECUTORS = {
        {"org/gradle/api/internal/tasks/testing/junit/JUnitTestClassExecutor", "runTestClass",
            "(Ljava/lang/String;)V"},
        {"org/gradle/api/internal/tasks/testing/junit/JUnitTestExecutor", "buildFilteredRequest",
            "(Ljava/lang/Class;)Lorg/junit/runner/Request;"},
        // From 9.10, whose own retry names the class's tests to run again.
        {"org/gradle/api/internal/tasks/testing/junit/JUnitTestExecutor", "buildFilteredRequest",
            "(Ljava/lang/Class;Ljava/util/Set;)Lorg/junit/runner/Request;"},
    };

    /** The executors' check, followed by that return, that their filters left no test to run. */
    public static final String JUNIT4_ALL_FILTERED = "allTestsFiltered";

    private GradleHost() {}

    /** The process id when Gradle names no worker, so two such JVMs never share a directory. */
    @Override
    public String workerId() {
        String worker = System.getProperty(WORKER_ID_PROPERTY);
        return worker == null || worker.isEmpty() ? String.valueOf(ProcessHandle.current().pid()) : worker;
    }

    /** Gradle hands the plugin's properties to the test JVM as system properties. */
    @Override
    public String property(String name) {
        return System.getProperty(name);
    }

    @Override
    public boolean runFinished() {
        return Boolean.getBoolean(RUN_FINISHED_PROPERTY);
    }

    /** No: the processor's {@code stop()} ends the run, and Gradle's per-class notifiers must not. */
    @Override
    public boolean junit4RunFinishedEndsRun() {
        return false;
    }

    /**
     * The methods to rewrite, each with its descriptor, when a class, by internal name, is a JUnit 4
     * executor; it has one of them.
     */
    public static List<String[]> junit4Executor(String internalName) {
        List<String[]> methods = new ArrayList<>();
        for (String[] executor : JUNIT4_EXECUTORS) {
            if (executor[0].equals(internalName)) {
                methods.add(new String[] {executor[1], executor[2]});
            }
        }
        return methods;
    }

    /** Whether a class of this name is Gradle's own, its test worker's or Develocity's. */
    public static boolean isGradles(String name) {
        return name.startsWith("org.gradle.") || name.startsWith("worker.org.gradle.") || name.startsWith("com.gradle.");
    }

    /** Whether a class, by internal name, is one of Gradle's JUnit 4 processors. */
    public static boolean isJUnit4Processor(String internalName) {
        for (String processor : JUNIT4_PROCESSORS) {
            if (processor.equals(internalName)) {
                return true;
            }
        }
        return false;
    }
}
