package io.github.zeuspizza.yoriwake.pitest;

import java.io.File;
import java.util.Properties;
import org.pitest.mutationtest.config.ConfigurationUpdater;
import org.pitest.mutationtest.config.ReportOptions;
import org.pitest.plugin.Feature;
import org.pitest.plugin.FeatureSetting;
import org.pitest.util.Log;

/**
 * The PIT plugin: cuts a run down to the classes the pending change touches and, for PIT's coverage
 * stage, to the test classes that can reach them, as yoriwake's query answered in this build. PIT's
 * own coverage still chooses the tests of each mutant. Without an answer it can use, nothing changes.
 */
public final class YoriwakeConfigurationUpdater implements ConfigurationUpdater {

    @Override
    public void updateConfig(FeatureSetting setting, ReportOptions options) {
        String said;
        try {
            said = narrow(options);
        } catch (RuntimeException e) {
            said = Narrowing.asConfigured("the answer could not be applied: " + e);
        }
        Log.getLogger().info("[yoriwake] " + said);
    }

    private static String narrow(ReportOptions options) {
        Properties configured = options.getFreeFormProperties();
        String unanswered = property(configured, Handover.UNANSWERED);
        if (unanswered != null) {
            return Narrowing.asConfigured(unanswered);
        }
        String answer = property(configured, Handover.ANSWER);
        if (answer == null) {
            return Narrowing.asConfigured("the build handed over no answer of yoriwake's");
        }
        return Narrowing.apply(Answer.read(new File(answer)), options);
    }

    /** PIT's own configuration first: on Maven, system properties are shared by every module of the build. */
    private static String property(Properties configured, String name) {
        String value = configured == null ? null : configured.getProperty(name);
        return value != null ? value : System.getProperty(name);
    }

    /** On by default: having the plugin and an answer is the request. {@code -yoriwake} turns it off. */
    @Override
    public Feature provides() {
        return Feature.named("yoriwake").withOnByDefault(true).withDescription(description());
    }

    @Override
    public String description() {
        return "Mutates what the change touches, covered by the tests that can reach it";
    }
}
