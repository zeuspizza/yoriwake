package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SettingsTest {

    @TempDir
    File dir;

    private static final String CATALOG = "optimistic\tselection\ttrue\t\n"
            + "isolatedCapture\trecording\ttrue\t\n"
            + "isolatedCaptureBudget\trecording\ttrue\t\n"
            + "recordSequentially\tlisted\tfalse\tnot a row: it decides whether the build records at all\n"
            + "narrowPlainRunners\tselection\tfalse\tno test task runs plain JUnit 4, so it cannot change which tests run\n"
            + "narrowDependencies\tselection\ttrue\t\n"
            + "narrowLineOnlyChanges\tselection\ttrue\t\n";

    private Settings read(String catalog, String request) throws IOException {
        File file = new File(dir, "catalog.tsv");
        Files.write(file.toPath(), catalog.getBytes(StandardCharsets.UTF_8));
        return Settings.read(file, request);
    }

    private static List<String> names(List<Settings.Setting> settings) {
        List<String> names = new ArrayList<>();
        settings.forEach(s -> names.add(s.name));
        return names;
    }

    @Test
    void withoutARequestEverySettingTheBuildAllowsIsMeasuredAndTheBudgetAtTwice() throws IOException {
        Settings settings = read(CATALOG, null);

        assertEquals(List.of("optimistic", "narrowDependencies", "narrowLineOnlyChanges"), names(settings.measured(Settings.Kind.SELECTION)));
        assertEquals(List.of("isolatedCapture", "isolatedCaptureBudget=2x"), names(settings.measured(Settings.Kind.RECORDING)));
        assertEquals(List.of("-Pyoriwake.isolatedCaptureBudget=2x"), settings.measured(Settings.Kind.RECORDING).get(1).flags());
        assertEquals(7, settings.all.size(), "every catalog setting is named");
    }

    @Test
    void aSettingLeftOutOfTheRequestIsListedNotRequested() throws IOException {
        Settings settings = read(CATALOG, "narrowDependencies,isolatedCaptureBudget=3,isolatedCaptureBudget=1.5x");

        assertEquals(List.of("narrowDependencies"), names(settings.measured(Settings.Kind.SELECTION)));
        assertEquals(List.of("isolatedCaptureBudget=1.5x", "isolatedCaptureBudget=3x"), names(settings.measured(Settings.Kind.RECORDING)));
        Settings.Setting optimistic = settings.all.stream().filter(s -> s.name.equals("optimistic")).findFirst().orElseThrow();
        assertEquals(Settings.NOT_REQUESTED, optimistic.reason);
        Settings.Setting plain = settings.all.stream().filter(s -> s.name.equals("narrowPlainRunners")).findFirst().orElseThrow();
        assertTrue(plain.reason.startsWith("no test task runs plain JUnit 4"), plain.reason);
    }

    @Test
    void aSettingThisPluginVersionDoesNotHaveIsRefused() throws IOException {
        String older = CATALOG.replace("isolatedCaptureBudget\trecording\ttrue\t\n", "");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> read(older, "isolatedCaptureBudget=2x"));
        assertTrue(refused.getMessage().startsWith("isolatedCaptureBudget is not in this plugin version's settings"), refused.getMessage());
        assertThrows(IllegalArgumentException.class, () -> read(CATALOG, "isolatedCaptureBudget=1x"));
        assertThrows(IllegalArgumentException.class, () -> read(CATALOG, "narrowDependencies=2"));
    }

    @Test
    void theWalkDecidesEverySetOfTheCombinableFlagsAndOptimisticAlone() throws IOException {
        Settings settings = read(CATALOG, null);

        assertEquals(List.of("default", "optimistic", "narrowDependencies", "narrowLineOnlyChanges",
                "narrowDependencies+narrowLineOnlyChanges"), settings.walkVariants());
        assertEquals(List.of("default", "narrowDependencies", "narrowLineOnlyChanges",
                "narrowDependencies+narrowLineOnlyChanges"), settings.mapVariants());
        assertEquals("narrowDependencies+narrowLineOnlyChanges", Settings.normalized("narrowLineOnlyChanges+narrowDependencies"));
    }

    @Test
    void aClosingSettingIsDecidedByTheWalkAloneNeverCombined() throws IOException {
        Settings settings = read(CATALOG + "pathIgnoreNodeStrict\tclosing\ttrue\t\n", null);

        assertEquals(List.of("default", "optimistic", "narrowDependencies", "narrowLineOnlyChanges",
                "narrowDependencies+narrowLineOnlyChanges", "pathIgnoreNodeStrict"), settings.walkVariants());
        assertEquals(List.of("default", "narrowDependencies", "narrowLineOnlyChanges",
                "narrowDependencies+narrowLineOnlyChanges"), settings.mapVariants());
    }
}
