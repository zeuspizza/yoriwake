package io.github.zeuspizza.yoriwake.agent.select;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * What a test JVM's selection is handed, as one digest: the build computes it before a run that it
 * expects to run no test, and the test JVM from what it read. Two runs over the same classes and map
 * whose digests are equal leave out the same tests, unless one of them asked for the changed paths.
 */
public final class HandOver {

    private HandOver() {}

    /** Every property not shown to change nothing. */
    static final List<String> DIGESTED = Arrays.asList(
            AgentContract.SELECT_PROPERTY, AgentContract.MODE_PROPERTY, AgentContract.OBSERVE_PROPERTY,
            AgentContract.FAIL_FAST_ORDER_PROPERTY, AgentContract.CLASS_GRANULARITY_PROPERTY,
            AgentContract.NARROW_PLAIN_RUNNERS_PROPERTY, AgentContract.NATIVE_TEST_IDS_PROPERTY,
            AgentContract.REPORT_DESELECTED_PROPERTY,
            AgentContract.NATIVE_REVIEWED_STRICT_PROPERTY, AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY,
            AgentContract.ATTRIBUTE_READS_STRICT_PROPERTY, AgentContract.JDK_INTERNALS_STRICT_PROPERTY,
            AgentContract.JUNIT4_HOOK_PROPERTY, AgentContract.CHANGED_CLASSES_PROPERTY,
            AgentContract.UNMAPPABLE_PATHS_PROPERTY, AgentContract.DEPENDS_ON_TESTS_PROPERTY,
            AgentContract.TALLY_BY_DECODE_PROPERTY, AgentContract.PROJECT_DIR_PROPERTY,
            AgentContract.ACCOUNTED_PROPERTY, AgentContract.ABSENCE_PROVABLE_PROPERTY,
            AgentContract.ABSENCE_REFUSED_PROPERTY, AgentContract.OWN_TEST_CLASSES_PROPERTY,
            AgentContract.EXEMPT_TEST_CLASSES_PROPERTY, AgentContract.CHANGED_BYTES_PROPERTY,
            AgentContract.METADATA_UNCHANGED_PROPERTY, AgentContract.METADATA_ABSENCE_PROVABLE_PROPERTY,
            AgentContract.MOVED_FILES_PROPERTY, AgentContract.CHANGED_JARS_PROPERTY,
            AgentContract.MISS_DIRECTORIES_PROPERTY, AgentContract.LINES_ONLY_PROPERTY,
            AgentContract.IGNORED_PATHS_PROPERTY, AgentContract.IGNORES_CASE_PROPERTY,
            AgentContract.BASE_FLAG_PROPERTY, AgentContract.UNION_FILTER_PROPERTY,
            AgentContract.CHANGE_SET_MAP_PROPERTY, AgentContract.HOST_PROPERTY,
            AgentContract.REFUSED_PROPERTY, AgentContract.REFUSED_KIND_PROPERTY,
            AgentContract.DECLINES_PROPERTY, AgentContract.FINGERPRINT_IGNORED_PROPERTY,
            AgentContract.COMPLEMENT_RECORD_PROPERTY, AgentContract.ALWAYS_RUN_PROPERTY,
            AgentContract.AGENT_ASM_CEILING_PROPERTY, AgentContract.PARALLELISM_OVERRIDE_PROPERTY,
            AgentContract.PARALLELISM_PROPERTY);

    // The two lists below take no part in the digest. They say why each of theirs is not in it, so that a property added to
    // the contract has to be put somewhere.

    /**
     * Who runs it and where its files lie, which decides no test: a fresh value per run or build, a
     * path the build chose, and what the change-set file holds for the build's own reading.
     */
    static final List<String> WHO_RUNS = Arrays.asList(
            AgentContract.RUN_TOKEN_PROPERTY, AgentContract.BUILD_PROPERTY, AgentContract.ATTESTATION_DIR_PROPERTY,
            AgentContract.MAP_DIR_PROPERTY, AgentContract.RECORDS_DIR_PROPERTY, AgentContract.LOADED_DIR_PROPERTY,
            AgentContract.CAPTURE_ROOT_PROPERTY, AgentContract.JAR_MODULES_PROPERTY,
            AgentContract.INNER_DIRECTORIES_PROPERTY, AgentContract.CHANGE_SET_FILE_PROPERTY,
            AgentContract.RUN_FILE_PROPERTY, AgentContract.CHANGE_SOURCES_PROPERTY,
            AgentContract.CHANGE_LISTS_EMPTIED_PROPERTY);

    /**
     * Another list for every change, and read by nothing but a {@code yoriwake-depends-on:} tag and a
     * {@code dependsOn} entry scoped to tests. A run in which one of them asked says so and is no
     * other run's answer.
     */
    static final List<String> ASKED_FOR = Arrays.asList(AgentContract.CHANGED_PATHS_PROPERTY);

    /** The digest of what {@code inputs} answers for each of {@link #DIGESTED}. */
    public static String digest(UnaryOperator<String> inputs) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException absent) {
            throw new IllegalStateException(absent);
        }
        for (String name : DIGESTED) {
            String value = inputs.apply(name);
            digest.update((name + (value == null ? "\u0000unset" : "\u0000" + value.length() + "\u0000" + value))
                    .getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
        }
        StringBuilder text = new StringBuilder();
        for (byte part : digest.digest()) {
            text.append(Character.forDigit(part >> 4 & 15, 16)).append(Character.forDigit(part & 15, 16));
        }
        return text.toString();
    }
}
