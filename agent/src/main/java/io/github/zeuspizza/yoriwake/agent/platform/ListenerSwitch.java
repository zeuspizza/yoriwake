package io.github.zeuspizza.yoriwake.agent.platform;

import java.io.InputStream;
import java.net.URL;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Whether {@value #PARAMETER} switches yoriwake's JUnit Platform listener off. The Platform reads it
 * from the JVM's system properties, then from the first {@value #CONFIG_FILE} on the class path; a
 * discovery request's own parameters, such as Surefire's {@code configurationParameters}, do not
 * reach it. Loads no JUnit Platform class, so the build reads it by the same rules.
 */
public final class ListenerSwitch {

    public static final String PARAMETER = "junit.platform.execution.listeners.deactivate";

    public static final String CONFIG_FILE = "junit-platform.properties";

    /** The listener whose class name the patterns are matched against. */
    static final String LISTENER = "io.github.zeuspizza.yoriwake.agent.engines.PlatformEvents";

    private ListenerSwitch() {
    }

    /**
     * Whether {@code patterns}, a value of {@link #PARAMETER}, matches yoriwake's listener, read as
     * the Platform reads it: {@code *} alone matches every listener; else comma-separated patterns,
     * each matched against the whole class name, {@code *} for one or more characters and {@code .}
     * for {@code .} or {@code $}. The Platform leaves every other character to the regular
     * expression it makes of the pattern, so this does too.
     */
    public static boolean matches(String patterns) {
        if (patterns == null || patterns.trim().isEmpty()) {
            return false;
        }
        if ("*".equals(patterns.trim())) {
            return true;
        }
        for (String pattern : patterns.split(",")) {
            String trimmed = pattern.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String expression = Matcher.quoteReplacement(trimmed).replace(".", "[.$]").replace("*", ".+");
            try {
                if (Pattern.matches(expression, LISTENER)) {
                    return true;
                }
            } catch (PatternSyntaxException unreadable) {
                // The Platform cannot start with it either; in doubt, off.
                return true;
            }
        }
        return false;
    }

    /** Where this JVM's configuration switches yoriwake's listener off, or null when it does not. */
    public static String here() {
        String property = System.getProperty(PARAMETER);
        if (property != null) {
            return matches(property) ? "the system property " + PARAMETER + "=" + property : null;
        }
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        URL file = (loader != null ? loader : ClassLoader.getSystemClassLoader()).getResource(CONFIG_FILE);
        if (file == null) {
            return null;
        }
        Properties properties = new Properties();
        try (InputStream in = file.openStream()) {
            properties.load(in);
        } catch (Exception unreadable) {
            // The Platform reads such a file as one that sets nothing.
            return null;
        }
        String value = properties.getProperty(PARAMETER);
        return matches(value) ? PARAMETER + "=" + value + " in " + CONFIG_FILE : null;
    }
}
