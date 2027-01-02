package io.github.zeuspizza.yoriwake.pitest.gradle;

import io.github.zeuspizza.yoriwake.pitest.Handover;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Delete;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.process.CommandLineArgumentProvider;

/**
 * Hands {@code pitest} (the plugin {@code info.solidsoft.pitest}) yoriwake's answer for the
 * {@code test} task: puts the PIT plugin on PIT's classpath and has the query run first.
 */
public final class YoriwakePitestPlugin implements Plugin<Project> {

    private static final String PITEST = "pitest";
    private static final String PITEST_PLUGIN = "info.solidsoft.pitest";
    private static final String YORIWAKE_PLUGIN = "io.github.zeuspizza.yoriwake";
    private static final String QUERY = "yoriwakeQueryTest";

    /** The test task and the one that writes its map. */
    private static final Set<String> RECORDING = Set.of("test", "yoriwakeDecodeTest");

    /** The extra property yoriwake's own plugin puts on a query task: the file it answers into. */
    private static final String ANSWER_FILE = "yoriwakeAnswer";

    @Override
    public void apply(Project project) {
        project.getPluginManager().withPlugin(PITEST_PLUGIN, pitest ->
                project.getPluginManager().withPlugin(YORIWAKE_PLUGIN, yoriwake -> wire(project)));
        project.afterEvaluate(evaluated -> {
            for (String needed : List.of(PITEST_PLUGIN, YORIWAKE_PLUGIN)) {
                if (!evaluated.getPluginManager().hasPlugin(needed)) {
                    throw new GradleException("io.github.zeuspizza.yoriwake-pitest joins two plugins, and " + evaluated
                            + " does not apply " + needed);
                }
            }
        });
    }

    private static void wire(Project project) {
        project.getDependencies().add(PITEST, "io.github.zeuspizza:yoriwake-pitest:" + version());
        // An answer of an earlier build would name another change's tests, and `-x yoriwakeQueryTest` leaves it.
        TaskProvider<Delete> forget = project.getTasks().register("yoriwakePitestForget", Delete.class, task -> {
            task.setDescription("Deletes the answer an earlier build left for pitest");
            task.delete((Callable<Object>) () -> answerFiles(project));
        });
        project.getTasks().matching(task -> task.getName().equals(QUERY)).configureEach(task -> {
            // After a recording in the same build, whose map it would otherwise read half written.
            task.mustRunAfter(forget, project.getTasks().matching(other -> RECORDING.contains(other.getName())));
        });
        project.getTasks().withType(JavaExec.class).matching(task -> task.getName().equals(PITEST)).configureEach(task -> {
            task.dependsOn(forget, (Callable<Object>) () -> queryTasks(project));
            AnswerArguments arguments = project.getObjects().newInstance(AnswerArguments.class);
            arguments.getAnswer().from((Callable<Object>) () -> answerFiles(project));
            arguments.getFacts().set(project.provider(() -> facts(project)));
            task.getJvmArgumentProviders().add(arguments);
        });
    }

    private static List<Task> queryTasks(Project project) {
        Task query = project.getTasks().findByName(QUERY);
        return query == null ? List.of() : List.of(query);
    }

    private static List<File> answerFiles(Project project) {
        List<File> files = new ArrayList<>();
        for (Task query : queryTasks(project)) {
            Object file = query.getExtensions().getExtraProperties().has(ANSWER_FILE)
                    ? query.getExtensions().getExtraProperties().get(ANSWER_FILE) : null;
            if (file instanceof File) {
                files.add((File) file);
            }
        }
        return files;
    }

    /** What PIT is told besides the answer, as arguments; read once the build script has run. */
    private static List<String> facts(Project project) {
        String unanswered = unanswered(project);
        return unanswered == null ? List.of() : List.of("-D" + Handover.UNANSWERED + "=" + unanswered);
    }

    /** Why there is no answer for the tests PIT runs, or null. */
    private static String unanswered(Project project) {
        if (answerFiles(project).isEmpty()) {
            return "yoriwake answers for no test task " + project.absoluteProjectPath("test") + " in this build";
        }
        Set<?> sourceSets = testSourceSets(project);
        if (sourceSets == null || sourceSets.size() != 1
                || !SourceSet.TEST_SOURCE_SET_NAME.equals(((SourceSet) sourceSets.iterator().next()).getName())) {
            return "pitest runs the tests of other source sets than test, and the answer is for the test task alone";
        }
        return null;
    }

    /** The source sets PIT takes its tests from; null when its plugin does not say. By name, so that no version of it is compiled against. */
    private static Set<?> testSourceSets(Project project) {
        Object extension = project.getExtensions().findByName(PITEST);
        try {
            return (Set<?>) ((Provider<?>) extension.getClass().getMethod("getTestSourceSets").invoke(extension)).getOrNull();
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static String version() {
        try (InputStream version = YoriwakePitestPlugin.class.getResourceAsStream("/yoriwake-pitest-version")) {
            return new String(version.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The answer's path and {@link #facts}, as arguments of PIT's process. The answer's content is an input, so another one runs PIT again. */
    public abstract static class AnswerArguments implements CommandLineArgumentProvider {

        @InputFiles
        @PathSensitive(PathSensitivity.NONE)
        public abstract ConfigurableFileCollection getAnswer();

        @Input
        public abstract ListProperty<String> getFacts();

        @Override
        public Iterable<String> asArguments() {
            List<String> arguments = new ArrayList<>(getFacts().get());
            for (File answer : getAnswer()) {
                arguments.add("-D" + Handover.ANSWER + "=" + answer);
            }
            return arguments;
        }
    }
}
