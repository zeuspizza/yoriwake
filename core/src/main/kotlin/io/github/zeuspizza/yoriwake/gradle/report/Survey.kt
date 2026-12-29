package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import java.io.File

/**
 * Where a suite has room to tidy up, as far as recorded coverage tells: which tests and production
 * classes stand alone, and which take long. A report; nothing reads it to decide what runs.
 *
 * Coverage is per class, so no list says what a test is worth, and none may be worded as if it did.
 */
internal class Survey(
    /** The tests every production class of which another test, or another test class's set-up, also ran. */
    val shared: List<Shared>,
    /** How many tests ran test classes only, so have no production class to share. */
    val testClassesOnly: Int,
    /** The tests with a record that names no class of the build. */
    val uncovered: List<Uncovered>,
    /** Each class two or more tests ran, by its slowest test. */
    val slowest: List<Slowest>,
    /** Each class one test, or one test class's set-up, ran. */
    val single: List<Single>,
    /** Each class whose every test is a slow one; null when too few tests are timed to say what slow is. */
    val slowOnly: List<SlowOnly>?,
    /** What a slow test takes longer than here: the 90th percentile. */
    val slowNanos: Long?,
    /** Classes [slowOnly] cannot judge: the duration of a test that runs them is not known whole. */
    val slowUnjudged: Int,
    /** Production classes that ran only where no test class could be named: as a test JVM started, or between tests. */
    val outsideTestsOnly: Int,
    /** Classes that ran in the window between two test classes, which may be either's: neither shared nor one test's. */
    val eithers: Int,
    /** Whether the task's compiled test classes were there to be told from production classes. */
    val testClassesKnown: Boolean,
) {
    /** [fewest] is how many tests and other classes' set-ups ran the least shared of its classes. */
    class Shared(val test: String, val classes: Int, val fewest: Int)

    /** [records] of the test's [of] records name no class; [skipped] when each of those was skipped. */
    class Uncovered(val test: String, val nanos: Long?, val records: Int, val of: Int, val skipped: Boolean)
    class Timed(val test: String, val nanos: Long)
    class Slowest(val className: String, val tests: Int, val slowest: List<Timed>, val fastest: Timed)
    /** [outsideTests] when the class also ran where no test class could be named. */
    class Single(
        val className: String, val coverer: String, val setup: Boolean, val nanos: Long?, val firstInItsJvm: Boolean, val outsideTests: Boolean,
    )

    class SlowOnly(val className: String, val tests: Int, val fastest: Timed)

    private class Method(val name: TestNames.Method) {
        val ids = ArrayList<String>()
        val classes = HashSet<String>()
        var uncovered = 0
        var skipped = 0
        var nanos: Long? = null
        val type: String? = name.type?.let(TestNames::outermost)
    }

    /** What the tests of one test class take: the least any of them does, and whether that is known of each. */
    private class Quickest(tests: List<Method>) {
        val nanos: Long? = tests.mapNotNull { it.nanos }.minOrNull()
        val known: Boolean = tests.all { it.nanos != null && it.uncovered == 0 }
    }

    /** What ran a class: a test, or the set-up of the test classes named. */
    private class Coverers {
        val methods = ArrayList<Method>()
        val setups = LinkedHashSet<Set<String>>()

        /** How many of [setups] each test class is one of; asked for every test, of which a large suite has many. */
        val setupsOf: Map<String, Int> by lazy { setups.flatten().groupingBy { it }.eachCount() }

        /** The set-ups of other classes than [method]'s; its own goes with it, and one of both may be only its own. */
        fun setupsBeside(method: Method) = setups.size - (setupsOf[method.type] ?: 0)

        fun isShared(method: Method) = methods.size > 1 || setupsBeside(method) > 0

        /** The one test that ran the class, but for its own class's set-up; null when there is none, or may be another. */
        fun only(): Method? = methods.singleOrNull()?.takeIf { method -> setups.all { it == setOf(method.type) } }

        /** Whether only a window between two test classes keeps the class from being one test's or one set-up's. */
        fun isEithers() = setups.any { it.size > 1 } && (methods.singleOrNull()?.let { !isShared(it) } ?: (methods.isEmpty() && setups.size == 1))
    }

    companion object {
        /** Below this many timed tests, the slowest tenth is one test or none. */
        const val FEWEST_TIMED = 10
        private const val SLOWEST_LISTED = 3

        /** Classes a mocking or proxy library writes at run time, which no source of the build holds. */
        private val GENERATED = Regex(
            """[$]MockitoMock[$]|[$]ByteBuddy[$]|[$][$](EnhancerBy|FastClassBy|KeyFactoryBy|SpringCGLIB|Lambda)|_[$][$]_|[$]Proxy\d+|[$]HibernateProxy|[$]Subclass\d+$""",
        )

        fun of(map: RecordedMap, mapDir: File, testClasses: Collection<File>): Survey {
            val records = map.records
            val compiled = compiledIn(testClasses)
            val production = production(records, compiled)
            val methods = LinkedHashMap<TestNames.Method, Method>()
            records.tests.forEach { (id, classes) ->
                val spelled = Tsv.unescape(id)
                val method = TestNames.of(spelled).let { methods.getOrPut(it) { Method(it) } }
                method.ids += spelled
                classes.mapNotNullTo(method.classes, production)
                val outcomes = records.outcomes.getValue(id)
                if (classes.isEmpty() || AgentContract.OUTCOME_UNKNOWN in outcomes) {
                    method.uncovered++
                    if (outcomes == setOf(AgentContract.OUTCOME_SKIPPED)) method.skipped++
                }
                records.ownDurations[id]?.let { method.nanos = (method.nanos ?: 0L) + it }
            }

            val coverers = HashMap<String, Coverers>()
            methods.values.forEach { method -> method.classes.forEach { coverers.getOrPut(it, ::Coverers).methods += method } }
            val outside = HashSet<String>()
            records.nonTests.forEach { (id, classes) ->
                val ran = classes.mapNotNullTo(HashSet(), production)
                val owners = TestNames.ownersOf(Tsv.unescape(id)).mapTo(HashSet(), TestNames::outermost)
                if (owners.isEmpty()) outside += ran else ran.forEach { coverers.getOrPut(it, ::Coverers).setups += owners }
            }

            // One with a record that names no class may have run more than the map says.
            val whole = methods.values.filter { it.uncovered == 0 }
            val shared = whole.filter { it.classes.isNotEmpty() }
                .filter { method -> method.classes.all { coverers.getValue(it).isShared(method) } }
                .map { method ->
                    Shared(method.name.label, method.classes.size, method.classes.minOf { name -> coverers.getValue(name).let { it.methods.size + it.setupsBeside(method) } })
                }
                .sortedWith(compareByDescending<Shared> { it.fewest }.thenBy { it.test })
            val uncovered = methods.values.filter { it.uncovered > 0 }
                .map { Uncovered(it.name.label, it.nanos, it.uncovered, it.ids.size, it.skipped == it.uncovered) }
                .sortedWith(compareByDescending<Uncovered> { it.nanos ?: -1L }.thenBy { it.test })

            val slowNanos = methods.values.mapNotNull { it.nanos }.takeIf { it.size >= FEWEST_TIMED }?.let(::ninetieth)
            val byType = methods.values.groupBy { it.type }
            val quickest = byType.mapValues { Quickest(it.value) }
            val slowest = ArrayList<Slowest>()
            val slowOnly = ArrayList<SlowOnly>()
            var slowUnjudged = 0
            coverers.forEach { (name, by) ->
                val timed = by.methods.mapNotNull { method -> method.nanos?.let { Timed(method.name.label, it) } }
                    .sortedWith(compareByDescending<Timed> { it.nanos }.thenBy { it.test })
                if (timed.size > 1) slowest += Slowest(name, by.methods.size, timed.take(SLOWEST_LISTED), timed.last())
                if (slowNanos == null) return@forEach
                // A set-up runs with every test of its class, the quick ones too.
                val behind = by.setupsOf.keys.mapNotNull(quickest::get) + Quickest(by.methods)
                if (behind.any { tests -> tests.nanos.let { it != null && it <= slowNanos } }) return@forEach
                val waiting = by.setupsOf.keys.flatMapTo(LinkedHashSet(by.methods)) { byType[it].orEmpty() }
                if (waiting.isEmpty() || behind.any { !it.known }) {
                    slowUnjudged++
                } else {
                    val fastest = waiting.minWith(compareBy<Method> { it.nanos }.thenBy { it.name.label })
                    slowOnly += SlowOnly(name, waiting.size, Timed(fastest.name.label, fastest.nanos!!))
                }
            }
            return Survey(
                shared,
                testClassesOnly = whole.count { it.classes.isEmpty() },
                uncovered,
                slowest.sortedWith(compareByDescending<Slowest> { it.slowest.first().nanos }.thenBy { it.className }),
                single(coverers, outside, mapDir),
                slowOnly.sortedWith(compareByDescending<SlowOnly> { it.fastest.nanos }.thenBy { it.className }).takeIf { slowNanos != null },
                slowNanos,
                slowUnjudged,
                outsideTestsOnly = outside.count { it !in coverers },
                eithers = coverers.values.count(Coverers::isEithers),
                testClassesKnown = compiled.isNotEmpty(),
            )
        }

        private fun single(coverers: Map<String, Coverers>, outside: Set<String>, mapDir: File): List<Single> {
            val alone = coverers.filterValues { it.only() != null || it.methods.isEmpty() && it.setups.singleOrNull()?.size == 1 }
            val first = firstTouched(alone.mapNotNull { (name, by) -> by.only()?.let { name to it } }.toMap(), mapDir)
            return alone.map { (name, by) ->
                val method = by.only()
                Single(name, method?.name?.label ?: by.setups.single().single(), method == null, method?.nanos, name in first, name in outside)
            }.sortedBy { it.className }
        }

        /**
         * The classes of [alone] that were first loaded or read in some test JVM while their one test ran:
         * what ran of them may then be work done once per JVM, which other tests rely on and do not show.
         * A JVM whose touches were not all observed says nothing.
         */
        private fun firstTouched(alone: Map<String, Method>, mapDir: File): Set<String> {
            val wanted = alone.values.flatMapTo(HashSet()) { it.ids }
            // jvm -> sequence -> the test there.
            val places = HashMap<String, HashMap<Int, String>>()
            rows(mapDir, AgentContract.POSITIONS_FILE) { (jvm, sequence, id) ->
                if (id in wanted) places.getOrPut(jvm, ::HashMap)[sequence.toIntOrNull() ?: return@rows] = id
            }
            val unobserved = HashSet<String>()
            val first = HashMap<Pair<String, String>, Int>()
            rows(mapDir, AgentContract.FIRST_TOUCH_FILE) { (jvm, sequence, name) ->
                if (name == AgentContract.FIRST_TOUCH_ANY) unobserved += jvm
                val outermost = TestNames.outermost(name)
                if (jvm in places && outermost in alone) first.merge(jvm to outermost, sequence.toIntOrNull() ?: return@rows, ::minOf)
            }
            return first.filter { (at, sequence) ->
                val (jvm, name) = at
                jvm !in unobserved && places.getValue(jvm)[sequence]?.let { it in alone.getValue(name).ids } == true
            }.mapTo(HashSet()) { it.key.second }
        }

        private inline fun rows(mapDir: File, name: String, crossinline row: (Array<String>) -> Unit) {
            File(mapDir, name).takeIf(File::isFile)?.forEachLine { line -> Tsv.split(line).takeIf { it.size >= 3 }?.let { row(it) } }
        }

        /** The outermost production class a recorded class belongs to, or null for a test class or a generated one. */
        private fun production(records: CoverageRecords, compiled: Set<String>): (String) -> String? {
            val tests = HashSet(compiled)
            (records.tests.keys.asSequence().map { listOfNotNull(TestNames.of(Tsv.unescape(it)).type) } +
                records.nonTests.keys.asSequence().map { TestNames.ownersOf(Tsv.unescape(it)) })
                .flatten().map(TestNames::outermost).forEach {
                    tests += it
                    // Where Kotlin puts what the file declares beside the class.
                    tests += it + "Kt"
                }
            val known = HashMap<String, String?>()
            return { name ->
                known.getOrPut(name) { if (GENERATED.containsMatchIn(name)) null else TestNames.outermost(name).takeIf { it !in tests } }
            }
        }

        private fun compiledIn(testClasses: Collection<File>): Set<String> = testClasses.filter(File::isDirectory).flatMapTo(HashSet()) { dir ->
            dir.walkTopDown().filter { it.isFile && it.extension == "class" }
                .map { TestNames.outermost(it.relativeTo(dir).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.')) }
        }

        /** Nearest rank: at least nine tenths of [values] are no longer. */
        private fun ninetieth(values: List<Long>): Long = values.sorted().let { it[(it.size * 9 + 9) / 10 - 1] }
    }
}
