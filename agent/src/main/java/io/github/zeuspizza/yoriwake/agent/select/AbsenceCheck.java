package io.github.zeuspizza.yoriwake.agent.select;

/**
 * The first check that kept a changed class the map has no coverage for from being left out as one
 * no test depends on. A later check may refuse the same class. It names a refusal and decides nothing.
 */
public enum AbsenceCheck {
    /** The build handed over no verdict: the class path could not be read, or the class joined the change late. */
    NOT_JUDGED("not-judged", "the build could not judge it"),
    /** The task runs code in JVMs the agent is not in. */
    UNOBSERVED_JVMS("unobserved-jvms", "the task runs code in JVMs the agent cannot see"),
    /** The map does not say which classes JaCoCo was instrumenting. */
    SCOPE_UNRECORDED("scope-unrecorded", "the map does not say which classes were instrumented"),
    /** No compiled class was found for the changed file. */
    NO_COMPILED_CLASS("no-compiled-class", "no compiled class was found for it"),
    /** JaCoCo's includes or excludes left it out. */
    NOT_INSTRUMENTED("not-instrumented", "JaCoCo was not instrumenting it"),
    /** Kotlin copies inline bodies into their callers. */
    KOTLIN("kotlin", "it is Kotlin, whose inline code is copied into its callers"),
    /** The compiler copies a constant into the classes that use it. */
    CONSTANT("constant", "it declares a compile-time constant"),
    /** It has no code, so no probe could have fired. */
    NO_PROBE("no-probe", "it has no code that could be covered"),
    /** Its bytecode or its annotations could not be read. */
    UNREADABLE("unreadable", "its compiled class could not be read"),
    /** A resource on the class path holds its name. */
    NAMED_IN_RESOURCE("named-in-resource", "a resource names it"),
    /** It carries a class-level annotation a framework can act on. */
    ANNOTATED("annotated", "it carries a class-level annotation"),
    /** The map holds no class digests, so what the capture held is unknown. */
    CLASSES_UNRECORDED("classes-unrecorded", "the map does not list the classes it was recorded with"),
    /** The capture did not hold it, and a test could have found it since. */
    NEW_CLASS("new-class", "the map was recorded without it"),
    /** A capturing JVM loaded it or read its file, or could have, and no test can stand for that. */
    LOADED_OR_READ("loaded-or-read", "a test JVM loaded it or read its file, or could have"),
    /** The map holds no loaded-class list this run may trust. */
    LOADED_CLASSES_UNRECORDED("loaded-classes-unrecorded", "the map holds no list of loaded classes this run can trust"),
    /** The loaded-class list was not looking where the class lies. */
    LOADED_CLASSES_SILENT("loaded-classes-silent", "the map's list of loaded classes does not cover it"),
    /** The loaded-class list holds it. */
    LOADED("loaded", "a test JVM loaded it");

    private final String token;
    private final String phrase;

    AbsenceCheck(String token, String phrase) {
        this.token = token;
        this.phrase = phrase;
    }

    /** The stable spelling, for the decision record and the explanation. */
    public String token() {
        return token;
    }

    /** What the reason of a full run says of the class. */
    public String phrase() {
        return phrase;
    }

    /** The check of this token, {@link #NOT_JUDGED} for one this version does not know. */
    static AbsenceCheck of(String token) {
        for (AbsenceCheck check : values()) {
            if (check.token.equals(token)) {
                return check;
            }
        }
        return NOT_JUDGED;
    }
}
