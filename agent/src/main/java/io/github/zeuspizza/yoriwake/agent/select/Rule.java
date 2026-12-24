package io.github.zeuspizza.yoriwake.agent.select;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;

/**
 * One rule that runs a test. A test can be run by several at once, and the decision record names
 * them all, so the effect of dropping one rule can be measured on recorded runs.
 */
public enum Rule {
    REACHES_CHANGE(AgentContract.RULE_REACHES_CHANGE),
    OWN_CLASS_CHANGED(AgentContract.RULE_OWN_CLASS_CHANGED),
    CHANGED_BYTES(AgentContract.RULE_CHANGED_BYTES),
    CLASS_SETUP(AgentContract.RULE_CLASS_SETUP),
    SHARES_JVM_CHANGED_CLASS(AgentContract.RULE_SHARES_JVM_CHANGED_CLASS),
    SHARES_JVM_CHANGED_BYTES(AgentContract.RULE_SHARES_JVM_CHANGED_BYTES),
    SHARES_JVM_MOVED_CLASSPATH_FILE(AgentContract.RULE_SHARES_JVM_MOVED_CLASSPATH_FILE),
    SHARES_JVM_IGNORED_PATH(AgentContract.RULE_SHARES_JVM_IGNORED_PATH),
    SHARES_JVM_CHANGED_JAR(AgentContract.RULE_SHARES_JVM_CHANGED_JAR),
    SHARES_JVM_UNOBSERVED(AgentContract.RULE_SHARES_JVM_UNOBSERVED),
    SHARES_JVM_UNPOSITIONED(AgentContract.RULE_SHARES_JVM_UNPOSITIONED),
    SHARES_JVM_LINES_OBSERVED(AgentContract.RULE_SHARES_JVM_LINES_OBSERVED),
    NOT_KNOWN_TO_PASS(AgentContract.RULE_NOT_KNOWN_TO_PASS),
    NOT_IN_MAP(AgentContract.RULE_NOT_IN_MAP),
    ALWAYS_RUN(AgentContract.RULE_ALWAYS_RUN),
    DECLARES_CHANGED_PATH(AgentContract.RULE_DECLARES_CHANGED_PATH),
    ENGINE_RUNS_EVERYTHING(AgentContract.RULE_ENGINE_RUNS_EVERYTHING),
    CLASS_GRANULARITY(AgentContract.RULE_CLASS_GRANULARITY),
    CLASS_RUNS_WHOLE(AgentContract.RULE_CLASS_RUNS_WHOLE),
    DEPENDED_ON(AgentContract.RULE_DEPENDED_ON);

    private final String token;

    Rule(String token) {
        this.token = token;
    }

    /** The spelling in a rule line of {@code decisions.tsv}. */
    public String token() {
        return token;
    }
}
