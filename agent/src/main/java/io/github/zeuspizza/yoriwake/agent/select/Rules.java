package io.github.zeuspizza.yoriwake.agent.select;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Every rule that would run each test under one change, and every full-run kind that held, for the
 * decision record. Recording only: {@link Selector#decide} never reads it, so what runs cannot
 * depend on it. Computed beneath a full run too, so a record says what coverage alone would have
 * selected.
 */
public final class Rules {

    private final String basis;
    private final List<Selector.Decision.FullRunKind> forcing;
    private final Map<String, EnumSet<Rule>> byTest;
    private final Set<String> knownTestIds;
    private final Map<String, Set<String>> reachedBy;
    // Built on first lookup: the rules, changed classes and knownness of every id that has recorded
    // children.
    private Map<String, EnumSet<Rule>> beneath;
    private Map<String, Set<String>> classesBeneath;
    private Set<String> knownParents;

    Rules(String basis, List<Selector.Decision.FullRunKind> forcing, Map<String, EnumSet<Rule>> byTest,
            Set<String> knownTestIds, Map<String, Set<String>> reachedBy) {
        this.basis = basis;
        this.forcing = Collections.unmodifiableList(new ArrayList<>(forcing));
        this.byTest = byTest;
        this.knownTestIds = knownTestIds;
        this.reachedBy = reachedBy;
    }

    static Rules notComputed(String basis, List<Selector.Decision.FullRunKind> forcing) {
        return new Rules(basis, forcing, null, Collections.<String>emptySet(),
                Collections.<String, Set<String>>emptyMap());
    }

    /** One of the {@code AgentContract.RULES_*} values. */
    public String basis() {
        return basis;
    }

    /** Whether each test's rules are known, so rule lines are worth writing. */
    public boolean computed() {
        return byTest != null;
    }

    /** {@code AgentContract.FORCING_KINDS_NOTE}'s value. */
    public String forcingKinds() {
        if (forcing.isEmpty()) {
            return AgentContract.RULE_NONE;
        }
        List<String> tokens = new ArrayList<>();
        for (Selector.Decision.FullRunKind kind : forcing) {
            tokens.add(kind.token());
        }
        return String.join(",", tokens);
    }

    /**
     * Every rule that runs this test, including those its recorded children carry, as they would
     * run it through the subtree fallback. The filter-level rules come from the row's verdict.
     */
    public synchronized Set<Rule> rulesFor(String id, Verdict verdict) {
        EnumSet<Rule> found = EnumSet.noneOf(Rule.class);
        if (!computed()) {
            return found;
        }
        indexChildren();
        EnumSet<Rule> own = byTest.get(id);
        if (own != null) {
            found.addAll(own);
        }
        EnumSet<Rule> children = beneath.get(id);
        if (children != null) {
            found.addAll(children);
        }
        if (!knownTestIds.contains(id) && !knownParents.contains(id)) {
            found.add(Rule.NOT_IN_MAP);
        }
        if (FilterRule.engineRunsEverything(id)) {
            found.add(Rule.ENGINE_RUNS_EVERYTHING);
        }
        if (verdict == Verdict.ALWAYS_RUN) {
            found.add(Rule.ALWAYS_RUN);
        }
        if (verdict == Verdict.DECLARES_CHANGED_PATH) {
            found.add(Rule.DECLARES_CHANGED_PATH);
        }
        if (verdict == Verdict.CLASS_GRANULARITY) {
            found.add(Rule.CLASS_GRANULARITY);
        }
        if (verdict == Verdict.CLASS_RUNS_WHOLE) {
            found.add(Rule.CLASS_RUNS_WHOLE);
        }
        if (verdict == Verdict.DEPENDED_ON) {
            found.add(Rule.DEPENDED_ON);
        }
        return found;
    }

    /** A rule line's value: the rules' tokens in declaration order, or {@code none}. */
    public String tokensFor(String id, Verdict verdict) {
        Set<Rule> rules = rulesFor(id, verdict);
        if (rules.isEmpty()) {
            return AgentContract.RULE_NONE;
        }
        List<String> tokens = new ArrayList<>();
        for (Rule rule : rules) {
            tokens.add(rule.token());
        }
        return String.join(",", tokens);
    }

    /**
     * The changed classes behind this test's coverage rules, its recorded children's included: what
     * its coverage, its class's setup coverage or its own changed class matched. Empty for a test
     * only a non-coverage rule runs.
     */
    public synchronized Set<String> classesFor(String id) {
        Set<String> found = new TreeSet<>();
        if (!computed()) {
            return found;
        }
        indexClasses();
        Set<String> own = reachedBy.get(id);
        if (own != null) {
            found.addAll(own);
        }
        Set<String> recordedBeneath = classesBeneath.get(id);
        if (recordedBeneath != null) {
            found.addAll(recordedBeneath);
        }
        return found;
    }

    /**
     * {@link #classesFor} of each id in {@code named} that has any, in {@code named}'s order, each
     * list widest first: by how many of {@code selected} each class reaches, ties by name.
     */
    public Map<String, List<String>> widestFirst(Collection<String> named, Collection<String> selected) {
        Map<String, Integer> reach = new HashMap<>();
        for (String id : selected) {
            for (String name : classesFor(id)) {
                reach.merge(name, 1, Integer::sum);
            }
        }
        Comparator<String> widest = Comparator.<String>comparingInt(name -> -reach.getOrDefault(name, 0))
                .thenComparing(Comparator.naturalOrder());
        Map<String, List<String>> ordered = new LinkedHashMap<>();
        for (String id : named) {
            List<String> names = new ArrayList<>(classesFor(id));
            if (!names.isEmpty()) {
                names.sort(widest);
                ordered.put(id, names);
            }
        }
        return ordered;
    }

    /** Every id that is a parent of a recorded one, as the subtree rule matches it: a prefix ending at a '/'. */
    private void indexChildren() {
        if (beneath != null) {
            return;
        }
        Map<String, EnumSet<Rule>> index = new HashMap<>();
        Set<String> parents = new HashSet<>();
        for (String known : knownTestIds) {
            EnumSet<Rule> rules = byTest.get(known);
            for (int slash = known.indexOf('/'); slash >= 0; slash = known.indexOf('/', slash + 1)) {
                String parent = known.substring(0, slash);
                parents.add(parent);
                if (rules != null) {
                    index.computeIfAbsent(parent, key -> EnumSet.noneOf(Rule.class)).addAll(rules);
                }
            }
        }
        knownParents = parents;
        beneath = index;
    }

    /**
     * As {@link #indexChildren}, for the changed classes. Apart from it, so a failure naming them
     * never reaches the rule lines.
     */
    private void indexClasses() {
        if (classesBeneath != null) {
            return;
        }
        Map<String, Set<String>> classes = new HashMap<>();
        for (String known : knownTestIds) {
            Set<String> names = reachedBy.get(known);
            if (names == null) {
                continue;
            }
            for (int slash = known.indexOf('/'); slash >= 0; slash = known.indexOf('/', slash + 1)) {
                classes.computeIfAbsent(known.substring(0, slash), key -> new HashSet<>()).addAll(names);
            }
        }
        classesBeneath = classes;
    }
}
