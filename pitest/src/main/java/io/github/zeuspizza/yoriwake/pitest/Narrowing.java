package io.github.zeuspizza.yoriwake.pitest;

import java.io.File;
import java.io.IOException;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.pitest.mutationtest.config.ReportOptions;

/** Applies an {@link Answer} to PIT's options, or leaves them as they are, and says which. */
final class Narrowing {

    private static final int NAMED = 5;

    private Narrowing() {
    }

    /** What to tell the user; {@code options} are untouched when the answer cannot be used. */
    static String apply(Answer answer, ReportOptions options) {
        String unusable = answer.unusable != null ? answer.unusable : otherClasses(answer.outputs, options.getCodePaths());
        if (unusable != null) {
            return asConfigured(unusable);
        }
        // Both read before either is set: without targetTests, PIT takes targetClasses for the tests as well.
        Predicate<String> userClasses = options.getTargetClassesFilter();
        Predicate<String> userTests = options.getTargetTestsFilter();
        List<String> mutated = answer.mutable.stream().filter(userClasses).collect(Collectors.toList());
        Set<String> reaching = new HashSet<>(answer.tests);
        options.setTargetClasses(mutated);
        options.setTargetTests(List.of(name -> reaching.contains(Answer.topLevel(name)) && userTests.test(name)));
        String since = "since " + answer.base;
        if (mutated.isEmpty()) {
            boolean failed = options.shouldFailWhenNoMutations();
            options.setFailWhenNoMutations(false);
            return "the change " + since + " touches no class PIT is configured to mutate, so nothing is mutated"
                    + (failed ? "; failWhenNoMutations is off for this run" : "");
        }
        return "PIT mutates " + counted(mutated.size(), "class", "classes") + " the change " + since + " touches ("
                + mutated.stream().limit(NAMED).collect(Collectors.joining(", ")) + (mutated.size() > NAMED ? ", ..." : "")
                + "), covered by " + counted(reaching.size(), "test class", "test classes") + " that can reach them. The result is that of "
                + "every test, unless a test runs other code under PIT than in the test task, or depends on those run before it";
    }

    private static String counted(int count, String one, String many) {
        return count + " " + (count == 1 ? one : many);
    }

    static String asConfigured(String why) {
        return "PIT runs as configured: " + why;
    }

    /** Why PIT may mutate a class the answer was not asked about, another module's, or null. */
    private static String otherClasses(Collection<String> outputs, Collection<String> mutated) {
        if (mutated == null || mutated.isEmpty()) {
            return "PIT is not told which directories to mutate";
        }
        Set<File> known = outputs.stream().map(Narrowing::canonical).collect(Collectors.toSet());
        return mutated.stream().filter(path -> !known.contains(canonical(path))).findFirst()
                .map(path -> "PIT mutates " + path + " too, and the answer is for this module's own classes alone").orElse(null);
    }

    private static File canonical(String path) {
        try {
            return new File(path).getCanonicalFile();
        } catch (IOException e) {
            return new File(path).getAbsoluteFile();
        }
    }
}
