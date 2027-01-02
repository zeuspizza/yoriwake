package io.github.zeuspizza.yoriwake.maven

// Whether doctor, explain, query and fetch-map see the build `mvn verify` runs its tests in, decided from the
// invocation alone, so a unit test can load it without Maven on its class path.

/** The lifecycle phases by which a module's jar is built. */
private val FROM_PACKAGE = setOf(
    "package", "pre-integration-test", "integration-test", "post-integration-test", "verify", "install", "deploy",
)

/** Those of [FROM_PACKAGE] by which JaCoCo's `prepare-agent-integration`, bound by default to the first, has run. */
private val FROM_INTEGRATION = FROM_PACKAGE - "package"

/** The lifecycle phases that run Surefire or Failsafe, or come after them. */
private val FROM_TEST = FROM_PACKAGE + setOf("test", "prepare-package")

private val ANSWERING_GOAL = Regex("""(?:yoriwake|io\.github\.zeuspizza:yoriwake-maven-plugin(?::[^:]+)?):(doctor|explain|query|related|fetch-map)(?:@.*)?""")

/** A goal by the prefix, with or without a version, or by coordinates without one; `@` and an execution's id may follow. */
private val LOOKED_UP_GOAL = Regex("""(?:yoriwake(?::[^:]+)?|io\.github\.zeuspizza:yoriwake-maven-plugin):[^:]+""")

/** Whether one of [goals] is yoriwake's and named so that Maven looks its prefix or version up in the project it is asked in. */
internal fun asksLookedUpGoal(goals: List<String>): Boolean = goals.any(LOOKED_UP_GOAL::matches)

/**
 * The properties by which an answering goal is asked to run no test. They are the command's own: the
 * selecting run it answers for has neither.
 */
internal val ANSWER_SKIPS = setOf("skipTests", "maven.test.skip.exec")

/** Whether one of [goals] is yoriwake's own, whichever way it is named. */
internal fun asksYoriwake(goals: List<String>): Boolean =
    goals.any { it.startsWith("yoriwake:") || it.startsWith("io.github.zeuspizza:yoriwake-maven-plugin:") }

/** Whether [goals] can run a test execution at all: a lifecycle phase from `test` on, or a Surefire or Failsafe goal. */
internal fun reachesTests(goals: List<String>): Boolean =
    goals.any { it in FROM_TEST || it.contains("surefire") || it.contains("failsafe") }

private fun answeringGoal(goals: List<String>): String? = goals.firstNotNullOfOrNull { ANSWERING_GOAL.matchEntire(it)?.groupValues?.get(1) }

/**
 * Whether this invocation packages the modules for an answer and asks for no test. Then none runs and
 * none is recorded, also where a POM's own `<skipTests>` outranks the property.
 */
internal fun answersWithoutTests(goals: List<String>, userProperty: (String) -> String?): Boolean =
    answeringGoal(goals) != null && ANSWER_SKIPS.any { skipsAnswerTests(it, userProperty(it)) }

/** Whether the user property [name], given as [value], is an answering command's request to run no test; an explicit `false` is not. */
internal fun skipsAnswerTests(name: String, value: String?): Boolean =
    name in ANSWER_SKIPS && value != null && (value.isEmpty() || value.equals("true", ignoreCase = true))

/** Whether the invocation of [goals] runs tests beside an answering goal. */
internal fun runsTests(goals: List<String>, userProperty: (String) -> String?): Boolean =
    !answersWithoutTests(goals, userProperty) && reachesTests(goals)

/** Whether the command itself asks for no test: what an earlier build's tests left is then still the last word on them. */
internal fun skipsEveryTest(userProperty: (String) -> String?): Boolean =
    (ANSWER_SKIPS + "maven.test.skip").any { name -> userProperty(name).let { it != null && (it.isEmpty() || it.equals("true", ignoreCase = true)) } }

/** Whether [goals] name a phase of the build, whose plugins then set the `argLine`; `clean` sets none. */
internal fun hasPhase(goals: List<String>): Boolean = goals.any { ':' !in it && it != "clean" }

/**
 * Whether [goals] name a phase by which JaCoCo's [agentGoal] has set the `argLine`. Before it, an
 * agent that is missing there cannot be told from one that is still to come.
 */
internal fun agentPrepared(goals: List<String>, agentGoal: String): Boolean =
    if (agentGoal == JacocoAdoption.PREPARE_AGENT_INTEGRATION) goals.any { it in FROM_INTEGRATION } else hasPhase(goals)

/**
 * What to warn before a doctor, explain, query or fetch-map goal among [goals] that runs before the jars exist,
 * or null when it needs none. A test's classpath holds its sibling modules' jars in `mvn verify` and
 * their class directories after `test-compile`, which compare as another classpath; with no phase at
 * all Maven finds neither, and no plugin has set the `argLine`. One module alone needs its classes only.
 */
internal fun packageWarning(goals: List<String>, modules: Int): String? {
    val goal = answeringGoal(goals) ?: return null
    if (goals.any { it in FROM_PACKAGE }) return null
    val phased = hasPhase(goals)
    if (phased && modules == 1) return null
    return "yoriwake:$goal answers for mvn verify only once the modules are packaged" +
        (if (goal == "doctor" && !phased) ", and without a phase it does not check JaCoCo's agent in the argLine" else "") +
        ": run ${packaged(goal)}, with this command's other options"
}

/** The one command that gives [goal] the build a selecting run has, on any reactor. */
internal fun packaged(goal: String) = "mvn package -DskipTests yoriwake:$goal"
