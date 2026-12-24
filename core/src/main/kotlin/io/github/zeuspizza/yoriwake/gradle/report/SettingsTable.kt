package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.IsolatedPick
import java.io.File
import java.util.BitSet

/**
 * What each setting that runs fewer tests would change on this build, worked out from the maps of a
 * recording with no further test run: the share of the tests that runs after an edit to one class,
 * what the setting can miss and what it costs. A report: it decides nothing.
 *
 * A share is given only where a map can tell it. The default is arithmetic over what selection reads.
 * Recording each test class alone has a lower end only, and only where one test JVM ran every class:
 * what an earlier test had already loaded there is in no later test's record. The rest is said in words.
 */
internal object SettingsTable {

    /** A test task or execution of the build, as its run is set up. */
    class Task(
        val name: String,
        val mapDir: File,
        val on: On = On(),
        /** Whether `narrowPlainRunners` can leave out this task's plain JUnit 4 classes. */
        val judgesPlainRunners: Boolean = true,
        /** How many test JVMs it runs at once, where the host knows; else as many as the map says recorded it. */
        val forks: Int? = null,
    )

    /** Where the lines are read, which decides whether the commands in them work as printed. */
    enum class Where { HERE, TRIAL, INCLUDED_BUILD }

    /** The settings a task already has on that change what its table says. */
    data class On(
        /** Property names, of the settings that are on or off. */
        val settings: Set<String> = emptySet(),
        val isolatedCapture: Boolean = false,
        /** `isolatedCaptureBudget` as [IsolatedPick.describe] spells it, or null. */
        val budget: String? = null,
        val optimistic: Boolean = false,
    ) : java.io.Serializable {
        companion object {
            private const val serialVersionUID = 1L

            /** As [values] has them; [optimistic] is the host's own reading of `mode`. A budget Maven does not read is not on. */
            fun of(values: SettingValues, optimistic: Boolean) = On(
                READ.filter { values[it] }.mapNotNullTo(HashSet()) { it.property },
                values[SettingsCatalog.isolatedCapture],
                values[SettingsCatalog.isolatedCaptureBudget]?.let(IsolatedPick::parseBudget)?.takeIf { it > 1.0 }?.let(IsolatedPick::describe),
                optimistic,
            )
        }
    }

    /** A task that recorded in this build, and whether no map of the current schema was there before it. */
    class Recorded(val task: Task, val first: Boolean)

    /** What a cell of the column of tests run rests on. */
    enum class Basis(val token: String) { NUMBER("number"), AT_LEAST("at-least"), WORDS("words") }

    /** What a cell of the column of tests run says. */
    sealed interface Tests {
        val basis: Basis

        data class Share(val share: Double) : Tests {
            override val basis get() = Basis.NUMBER
        }

        /** The real share is this or more, at times far more. */
        data class AtLeast(val share: Double) : Tests {
            override val basis get() = Basis.AT_LEAST
        }

        data class Words(val text: String) : Tests {
            override val basis get() = Basis.WORDS
        }
    }

    /** Whether a setting can skip a test that would have failed. */
    enum class CanSkip(val token: String, val text: String) {
        NO("no", "no, except known limits (see docs)"),
        ORDER_DEPENDENT("order-dependent", "only one relying on test order"),
        YES("yes", "YES"),
    }

    /** A setting; [name] as the table shows it, [line] what turns it on, null for the build as it is now. */
    data class Row(val name: String, val tests: Tests, val canSkip: CanSkip, val cost: String?, val line: String?)

    /** What the table ends with. */
    enum class Advice {
        /** The one recommendation, [BUDGET]. */
        TRY_BUDGET,

        /** A setting may help and this recording cannot tell which. */
        MEASURE,

        /** Several test JVMs recorded it, so nothing can be said of the recording settings. */
        CANNOT_TELL,

        /** Nothing here would clearly skip more. */
        KEEP,

        /** Too little test time to gain from any setting. */
        SMALL,

        /** No test runs on the JUnit Platform, so all run whatever the map says. */
        OFF_THE_PLATFORM,

        /** A recording setting is on that this map was not recorded with: the next full run is. */
        STARTS_NEXT,
    }

    data class Table(
        val host: Doctor.Host,
        val tests: Int,
        val seconds: Double,
        /** How many classes of the build the shares are the median over. */
        val classes: Int,
        /** The build as it is now, first, then each setting it does not have. */
        val rows: List<Row>,
        val advice: Advice,
        /** The command that records again under [BUDGET], when that is the advice. */
        val command: String?,
        /** Below what a replay of the last commits takes. */
        val replayAtLeastSeconds: Long,
        /** Whether a replay stops to ask before going on: when its ten steps alone take its limit. */
        val replayAsks: Boolean,
        /** The tasks with no map to read, by name. */
        val leftOut: List<String>,
        /** How many tasks the table is over. */
        val tasks: Int,
    )

    const val BUDGET = "isolatedCaptureBudget=2x"

    private const val FEWER = "fewer, no estimate"
    private const val UNKNOWN = "cannot be estimated"

    /** The rarely useful settings, which the end of a build only counts. */
    val RARE = listOf("testWrittenPathsUnread", "looseSourcesUnread")

    /** Whether [mapDir] holds a map this version reads. */
    fun hasMap(mapDir: File): Boolean = currentSchema(mapDir) && File(mapDir, AgentContract.COVERAGE_FILE).isFile

    /** Whether the map in [mapDir] is of the current schema; any other is replaced by the next recording. */
    fun currentSchema(mapDir: File): Boolean = runCatching {
        File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).readText().trim() == "${AgentContract.MAP_SCHEMA_VERSION}"
    }.getOrDefault(false)

    /** How many tests the map in [mapDir] recorded. */
    private fun testsOf(mapDir: File, clock: Clock): Int {
        val tests = HashSet<String>()
        rows(mapDir, AgentContract.POSITIONS_FILE, 3, clock) { tests += it[2] }
        return tests.size
    }

    /** What recording [task] took, in seconds, its test JVMs side by side. */
    private fun secondsOf(task: Task, clock: Clock): Double {
        val wall = IsolatedPick.Wall.read(task.mapDir)
        (if (File(task.mapDir, IsolatedPick.STAMP_FILE).isFile) wall.budgetedSeconds ?: wall.sharedSeconds else wall.sharedSeconds)?.let { return it }
        val forks = maxOf(1, task.forks ?: Audit.TaskFacts.read(task.mapDir).workers ?: 1)
        var seconds = 0.0
        rows(task.mapDir, CoverageDecoder.JVM_SECONDS_FILE, 2, clock) { seconds += it[1].toDoubleOrNull() ?: 0.0 }
        if (seconds > 0) return seconds / forks
        rows(task.mapDir, AgentContract.COVERAGE_FILE, 4, clock) { seconds += (it[1].toLongOrNull() ?: 0L) / 1e9 }
        return seconds / forks
    }

    /** Told that the work took longer than its caller allows. */
    class TooLong : RuntimeException("the table of settings took too long")

    /**
     * The table over [tasks], those without a readable map left out by name; null when none has one.
     * [atOnce] is how many tasks the build may run at once. Throws [TooLong] once [deadline], a
     * [System.nanoTime], has passed.
     */
    fun of(tasks: List<Task>, host: Doctor.Host, atOnce: Int, deadline: Long? = null): Table? {
        val clock = Clock(deadline)
        val (mapped, without) = tasks.sortedBy { it.name }.partition { hasMap(it.mapDir) }
        val maps = mapped.map { MapView.read(it, clock) }
        val total = maps.sumOf { it.tests }
        if (total == 0) return null
        val seconds = mapped.map { secondsOf(it, clock) }
        val sum = seconds.sum()

        val testClasses = maps.flatMapTo(HashSet()) { it.testClasses }
        val classes = maps.flatMapTo(HashSet()) { it.reached }.filter { it !in testClasses }
        val allPlain = maps.all { it.plain }
        val optimistic = maps.count { it.task.on.optimistic }

        fun median(count: (MapView, String) -> Int): Double {
            val shares = classes.map { name ->
                clock.check()
                maps.sumOf { if (it.plain) it.tests else count(it, name) }.toDouble() / total
            }.sorted()
            if (shares.isEmpty()) return 1.0
            return (shares[(shares.size - 1) / 2] + shares[shares.size / 2]) / 2
        }

        // Whole plain JUnit 4 classes are left out by a rule of their own, which no map's arithmetic was
        // checked against, nor was what optimistic mode leaves out.
        val counted = maps.none { it.plainNarrowed } && (optimistic == 0 || allPlain)
        val default = if (!counted) null else if (allPlain) 1.0 else median(MapView::default)
        val advises = sum >= SharedJvmAdvice.leastSeconds
        // Optimistic mode already leaves out what a test shares its JVM for, all that recording classes alone could.
        val separable = !allPlain && optimistic < maps.size && maps.any { it.separable }
        val alone = if (!separable || !counted || maps.any { it.apart || it.pending || it.jvms != 1 }) null
        else median { map, name -> map.alone(name, null) }
        // The costly one: only where it can decide the advice.
        val budget = if (default == null || alone == null || host != Doctor.Host.GRADLE || !advises || !SharedJvmAdvice.clearlyFewer(default, alone)) null else {
            val picks = mapped.associate { it.mapDir to picked(it, clock) }
            median { map, name -> map.alone(name, picks.getValue(map.task.mapDir)) }
        }
        val advice = when {
            allPlain -> Advice.OFF_THE_PLATFORM
            maps.any { it.pending } && !separable -> Advice.STARTS_NEXT
            !advises -> Advice.SMALL
            !separable || default != null && !SharedJvmAdvice.clearlyFewer(default, 0.0) -> Advice.KEEP
            default == null || alone == null -> Advice.CANNOT_TELL
            budget != null && SharedJvmAdvice.clearlyFewer(default, budget) -> Advice.TRY_BUDGET
            SharedJvmAdvice.clearlyFewer(default, alone) -> Advice.MEASURE
            else -> Advice.KEEP
        }
        // Every commit's full run and the recordings under each recording setting, none faster than a
        // shared one, as far as the build can run its tasks side by side.
        val run = maxOf(sum / maxOf(1, atOnce), seconds.max())
        return Table(
            host, total, sum, classes.size,
            rows = rows(host, maps, default, alone, separable, allPlain),
            advice = advice,
            command = if (advice == Advice.TRY_BUDGET) recordAgain(maps) else null,
            replayAtLeastSeconds = (REPLAYED_RUNS.getValue(host) * run).toLong(),
            replayAsks = DoctorReplay.DEFAULT_COMMITS * run >= REPLAY_ASKS_SECONDS,
            leftOut = without.map { it.name },
            tasks = maps.size,
        )
    }

    /** The replay's limit, past which it stops after its first full run and asks. */
    private const val REPLAY_ASKS_SECONDS = 2 * 3600

    /** The replay's default ten commits and the one before them, and a recording under each setting that has one. */
    private val REPLAYED_RUNS = mapOf(Doctor.Host.GRADLE to 13, Doctor.Host.MAVEN to 12)

    private fun rows(host: Doctor.Host, maps: List<MapView>, default: Double?, alone: Double?, separable: Boolean, allPlain: Boolean): List<Row> {
        /** [name] for the first row, where any map has it. */
        fun on(name: String, has: (MapView) -> Boolean) = when (maps.count(has)) {
            0 -> null
            maps.size -> name
            else -> "$name in some modules"
        }
        val apart = listOfNotNull(on("isolatedCapture") { it.isolated }) +
            maps.mapNotNull { it.budget }.distinct().sorted().mapNotNull { budget -> on("isolatedCaptureBudget=$budget") { it.budget == budget } }
        val skipping = listOfNotNull(on("mode=optimistic") { it.task.on.optimistic }) +
            NARROWING.mapNotNull { (entry, _) -> on(entry.name) { entry.property in it.task.on.settings } }
        val named = apart + skipping
        val now = Row(
            if (named.isEmpty()) AS_IT_IS else "as it is now, with ${named.joinToString()}",
            default?.let(Tests::Share) ?: Tests.Words("no estimate"),
            if (skipping.isNotEmpty()) CanSkip.YES else if (apart.isNotEmpty()) CanSkip.ORDER_DEPENDENT else CanSkip.NO,
            cost = null, line = null,
        )
        fun offered(entry: SettingsCatalog.Entry<Boolean>) = maps.any { entry.property !in it.task.on.settings }
        val plainRow = listOf(NARROWING.first { it.first == SettingsCatalog.narrowPlainRunners })
            .filter { maps.any { map -> map.plain && map.junit4 && map.task.judgesPlainRunners } }
        if (allPlain) return listOf(now) + plainRow.map { narrowing(it, host) }
        return buildList {
            add(now)
            if (separable) {
                if (host == Doctor.Host.GRADLE) {
                    add(Row(BUDGET, Tests.Words(FEWER), CanSkip.ORDER_DEPENDENT, "the full run takes about twice as long, at times much more", DoctorReplay.line(BUDGET, host)))
                }
                add(
                    Row(
                        "isolatedCapture", alone?.let(Tests::AtLeast) ?: Tests.Words(FEWER), CanSkip.ORDER_DEPENDENT,
                        "the full run usually takes several times as long", DoctorReplay.line("isolatedCapture", host),
                    ),
                )
            }
            if (maps.any { !it.task.on.optimistic }) add(Row("mode=optimistic", Tests.Words(FEWER), CanSkip.YES, NO_TIME, DoctorReplay.line(SettingsCatalog.OPTIMISTIC, host)))
            addAll(plainRow.map { narrowing(it, host) })
            NARROWING.filter { it.first != SettingsCatalog.narrowPlainRunners && offered(it.first) }.forEach { add(narrowing(it, host)) }
        }
    }

    /** The first row's name where no setting is on. */
    const val AS_IT_IS = "none, as it is now"

    private fun narrowing(setting: Pair<SettingsCatalog.Entry<Boolean>, String>, host: Doctor.Host) =
        Row(setting.first.name, Tests.Words(UNKNOWN), CanSkip.YES, "$NO_TIME; ${setting.second}", Doctor.settingLine(setting.first, "true", host))

    private const val NO_TIME = "no extra time"

    /** The settings that leave out tests by another rule than one class's edit, and what each is for. */
    private val NARROWING: List<Pair<SettingsCatalog.Entry<Boolean>, String>> = listOf(
        SettingsCatalog.narrowPlainRunners to "leaves out whole JUnit 4 classes",
        SettingsCatalog.narrowDependencies to "for library version changes only",
        SettingsCatalog.narrowLineOnlyChanges to "for comments and blank lines only",
        SettingsCatalog.testWrittenPathsUnread to "for files your tests write only",
        SettingsCatalog.looseSourcesUnread to "for scripts outside the source folders only",
    )

    /** The settings [On.settings] is read from. */
    val READ: List<SettingsCatalog.Entry<Boolean>> = NARROWING.map { it.first }

    /** The classes a first recording under [BUDGET] would give a JVM of their own. */
    private fun picked(task: Task, clock: Clock): Set<String> {
        val ranking = IsolatedPick.rank(task.mapDir, clock::check) ?: return emptySet()
        val processors = Runtime.getRuntime().availableProcessors()
        return IsolatedPick.pick(
            ranking, null, IsolatedPick.parseBudget(BUDGET.substringAfter('='))!!, hostForks = 1,
            isolatedForks = IsolatedPick.DEFAULT_FORKS, processors = processors, wall = IsolatedPick.Wall.read(task.mapDir),
        ) { it in ranking.scores }.classes.keys
    }

    /**
     * The command that records again: `test` where every task has that name, else the task with the most
     * tests, since what gathers it does not pass `--rerun` on.
     */
    private fun recordAgain(maps: List<MapView>): String {
        val names = maps.map { it.task.name }
        val task = if (names.all { it.substringAfterLast(':') == "test" }) "test" else maps.maxBy { it.tests }.task.name
        return "./gradlew $task --rerun -P${SettingNames.ISOLATED_CAPTURE_BUDGET}=${BUDGET.substringAfter('=')}"
    }


    /**
     * What the end of a build says once [recorded] wrote their maps: the table over them, or one line
     * where their tests take too little time to gain from a setting. Nothing unless those that had no
     * map before hold more than half of all the tests recorded beside them, so that one new module, or
     * a first run of a small one, neither repeats the table nor uses it up. [without] are the tasks of
     * the build that recorded nothing. Never throws: a report must not cost a build.
     */
    fun afterRecording(
        recorded: List<Recorded>,
        without: List<Task>,
        host: Doctor.Host,
        atOnce: Int,
        where: Where = Where.HERE,
        mostSeconds: Double = MOST_SECONDS,
    ): List<String> = if (recorded.none { it.first }) emptyList() else try {
        val deadline = System.nanoTime() + (mostSeconds * 1e9).toLong()
        val clock = Clock(deadline)
        val tests = recorded.associate { it.task.mapDir to testsOf(it.task.mapDir, clock) }
        val first = recorded.filter { it.first }.sumOf { tests.getValue(it.task.mapDir) }
        val beside = recorded.mapNotNull { it.task.mapDir.parentFile }.distinct().flatMap { it.listFiles().orEmpty().toList() }
            .filter { it !in tests && hasMap(it) }.sumOf { testsOf(it, clock) }
        if (first * 2 <= tests.values.sum() + beside) emptyList() else {
            val tasks = recorded.map { it.task }
            val seconds = tasks.sumOf { secondsOf(it, clock) }
            if (seconds < SharedJvmAdvice.leastSeconds) listOf(small(host, tests.values.sum(), seconds, configured = tasks.any { it.on != On() }, where))
            else of(tasks + without, host, atOnce, deadline)?.let { lines(it, recording = true, where) }.orEmpty()
        }
    } catch (_: Throwable) {
        // Its message may name a path of this machine, and says nothing the user can act on.
        listOf(unavailable(host, where))
    }

    /** What the end of a build may take for the table; the doctor takes what it needs. */
    private const val MOST_SECONDS = 5.0

    private class Clock(private val deadline: Long?) {
        fun check() {
            if (deadline != null && System.nanoTime() - deadline >= 0) throw TooLong()
        }
    }

    /** Each row of [name] in [mapDir] with [fields] fields or more, one at a time: a large map's do not fit twice. */
    private inline fun rows(mapDir: File, name: String, fields: Int, clock: Clock? = null, each: (Array<String>) -> Unit) {
        val file = File(mapDir, name)
        if (!file.isFile) return
        var read = 0
        file.useLines { lines ->
            for (line in lines) {
                if (read++ % 1000 == 0) clock?.check()
                if (line.isBlank()) continue
                val row = Tsv.split(line)
                if (row.size >= fields) each(row)
            }
        }
    }

    private fun outermost(className: String) = className.substringBefore('$')

    /** A growing list of ints: a boxed one would take several times the map's own size. */
    private class Ints {
        private var values = IntArray(4)
        var size = 0
            private set

        fun add(value: Int) {
            if (size == values.size) values = values.copyOf(size * 2)
            values[size++] = value
        }

        operator fun get(index: Int) = values[index]

        inline fun each(action: (Int) -> Unit) {
            for (i in 0 until size) action(get(i))
        }
    }

    /**
     * One map, its tests numbered in the order their JVMs ran them. Each count is of the tests a
     * selecting run would run after an edit inside a class, by what selection reads: what ran
     * the class, what a test class's setup or teardown reached, the tests of a changed test class, and
     * what always runs.
     */
    private class MapView(
        val task: Task,
        val tests: Int,
        val jvms: Int,
        /** Whether it was recorded with test classes alone: every one, or those a budget picks. */
        val apart: Boolean,
        /** Whether a test JVM ran two test classes: one that ran a single class has nothing to separate. */
        val shares: Boolean,
        /** The budget it was recorded under, or null. */
        val budget: String?,
        /** Whether its tests run off the JUnit Platform, where selection leaves out none. */
        val plain: Boolean,
        /** Whether they are plain JUnit 4. */
        val junit4: Boolean,
        /** Whether they are, and `narrowPlainRunners` leaves out whole classes of them. */
        val plainNarrowed: Boolean,
        /** The outermost classes of the build a recorded test reached. */
        val reached: Set<String>,
        val testClasses: Set<String>,
        private val index: Index,
    ) {
        /** Whether every test class was recorded alone. */
        val isolated: Boolean get() = apart && budget == null

        /** Whether a setting is on that would record its test classes alone, and this recording could not. */
        val pending: Boolean get() = !apart && (task.on.isolatedCapture || task.on.budget != null)

        /** Whether recording test classes alone is left to turn on, and would change something. */
        val separable: Boolean get() = shares && !apart && !pending && !plain && !task.on.optimistic

        /** [always] did not pass when recorded, recorded no class, or runs on an engine that selection leaves alone. [order] is each test class's tests as they ran. */
        class Index(
            val always: BitSet,
            val passed: BitSet,
            val classOf: Array<String?>,
            val ran: Map<String, Ints>,
            val setupOf: Map<String, Set<String>>,
            val order: Map<String, Ints>,
            val first: Map<String, Map<Int, Int>>,
            val named: Map<String, Map<Int, Int>>,
            val sequences: List<IntArray>,
            val ids: List<IntArray>,
            /** By JVM, whether its tests are numbered in one unbroken run. */
            val unbroken: BooleanArray,
        )

        /** The tests that ran the class, however they were ordered. */
        private fun own(name: String): BitSet {
            val out = index.always.clone() as BitSet
            index.ran[name]?.each(out::set)
            index.setupOf[name]?.forEach { index.order[it]?.each(out::set) }
            if (name in testClasses) index.order[name]?.each(out::set)
            return out
        }

        /** Adds every test at or after the class's first touch in its JVM, or the JVM's first unobserved moment, but those of [apart]. */
        private fun addLater(name: String, apart: Set<String>, out: BitSet) {
            val touches = (if (name in testClasses) index.named else index.first)[name].orEmpty()
            val unobserved = index.first[AgentContract.FIRST_TOUCH_ANY].orEmpty()
            for (jvm in index.ids.indices) {
                val from = minOf(touches[jvm] ?: Int.MAX_VALUE, unobserved[jvm] ?: Int.MAX_VALUE)
                if (from == Int.MAX_VALUE) continue
                val ids = index.ids[jvm]
                var at = index.sequences[jvm].binarySearch(from)
                if (at < 0) at = -at - 1 else while (at > 0 && index.sequences[jvm][at - 1] == from) at--
                if (at > 0 && (at == ids.size || index.sequences[jvm][at] != from)) addTornDown(ids, at, out)
                if (at >= ids.size) continue
                if (apart.isEmpty() && index.unbroken[jvm]) out.set(ids[at], ids.last() + 1)
                else for (i in at until ids.size) if (index.classOf[ids[i]] !in apart) out.set(ids[i])
            }
        }

        /**
         * Adds the tests whose teardown may have made a touch between two tests, before the one at [at]: the
         * class of the test before it, which runs its teardown again with any of its tests, and so back to the
         * last test that passed, since one that did not may never have run. Every earlier test where one names no class.
         */
        private fun addTornDown(ids: IntArray, at: Int, out: BitSet) {
            for (i in at - 1 downTo 0) {
                val owner = index.classOf[ids[i]]
                if (owner == null) {
                    for (earlier in 0 until at) (index.classOf[ids[earlier]]?.let(index.order::get) ?: Ints().also { it.add(ids[earlier]) }).each(out::set)
                    return
                }
                index.order[owner]?.each(out::set)
                if (index.passed.get(ids[i])) return
            }
        }

        fun default(name: String): Int = own(name).also { addLater(name, emptySet(), it) }.cardinality()

        /** As [default], with the classes [only] names, or every class, recorded in a JVM of their own. */
        fun alone(name: String, only: Set<String>?): Int {
            val own = own(name)
            val out = own.clone() as BitSet
            val done = HashSet<String>()
            var test = own.nextSetBit(0)
            while (test >= 0) {
                val owner = index.classOf[test]
                if (owner != null && !index.always.get(test) && (only == null || owner in only) && done.add(owner)) {
                    var met = false
                    index.order.getValue(owner).each {
                        met = met || own.get(it) && !index.always.get(it)
                        if (met) out.set(it)
                    }
                }
                test = own.nextSetBit(test + 1)
            }
            if (only != null) addLater(name, only, out)
            return out.cardinality()
        }

        companion object {
            /** What a record that is no test's begins with. */
            private const val NOT_A_TEST = "[yoriwake:"

            fun read(task: Task, clock: Clock): MapView {
                val mapDir = task.mapDir
                val byJvm = sortedMapOf<String, MutableList<Pair<Int, String>>>()
                rows(mapDir, AgentContract.POSITIONS_FILE, 3, clock) { row ->
                    row[1].toIntOrNull()?.let { byJvm.getOrPut(row[0]) { ArrayList() }.add(it to row[2]) }
                }
                byJvm.values.forEach { positions -> positions.sortWith(compareBy({ it.first }, { it.second })) }
                val number = HashMap<String, Int>()
                val names = ArrayList<String>()
                val unbroken = BooleanArray(byJvm.size)
                val ids = byJvm.values.mapIndexed { jvm, positions ->
                    val start = names.size
                    IntArray(positions.size) { i ->
                        val id = positions[i].second
                        number.getOrPut(id) { names.add(id); names.size - 1 }
                    }.also { unbroken[jvm] = names.size - start == positions.size }
                }
                val jvmNumber = byJvm.keys.withIndex().associate { (i, jvm) -> jvm to i }
                val classOf = Array(names.size) { IsolatedPick.classOf(names[it]) }
                val order = HashMap<String, Ints>()
                ids.forEach { jvm -> jvm.forEach { id -> classOf[id]?.let { order.getOrPut(it, ::Ints).add(id) } } }

                val always = BitSet(names.size)
                val passed = BitSet(names.size)
                val withClasses = BitSet(names.size)
                val ran = HashMap<String, Ints>()
                val setupOf = HashMap<String, MutableSet<String>>()
                var records = 0
                rows(mapDir, AgentContract.COVERAGE_FILE, 4, clock) { row ->
                    records++
                    val id = row[3]
                    val covered = row[2].split(',').filter(String::isNotEmpty).mapTo(HashSet(), ::outermost)
                    if (id.startsWith(NOT_A_TEST)) {
                        IsolatedPick.classOf(id)?.let { owner -> covered.forEach { setupOf.getOrPut(it) { HashSet() }.add(owner) } }
                        return@rows
                    }
                    val test = number[id] ?: return@rows
                    if (row[0] != AgentContract.OUTCOME_SUCCESSFUL) always.set(test) else passed.set(test)
                    if (covered.isNotEmpty()) withClasses.set(test)
                    covered.forEach { ran.getOrPut(it, ::Ints).add(test) }
                }
                require(names.isEmpty() || records > 0) { "the map holds no record" }
                for (test in names.indices) if (!withClasses.get(test) || FilterRule.engineRunsEverything(names[test])) always.set(test)

                // A class whose first touch only read its declarations is met by its next, since an edit inside it
                // leaves those as they were; as in selection, not a class that no record holds.
                fun touches(file: String, metadata: String): Map<String, Map<Int, Int>> {
                    val next = HashMap<Pair<String, String>, Int?>()
                    rows(mapDir, metadata, 3, clock) { next[it[0] to it[2]] = it[1].toIntOrNull() }
                    val out = HashMap<String, HashMap<Int, Int>>()
                    rows(mapDir, file, 3, clock) { row ->
                        val jvm = jvmNumber[row[0]] ?: return@rows
                        val read = row[0] to row[2]
                        val recorded = outermost(row[2]).let { it in ran || it in setupOf || it in order }
                        val sequence = (if (recorded && read in next) next[read] else row[1].toIntOrNull()) ?: return@rows
                        out.getOrPut(outermost(row[2])) { HashMap() }.merge(jvm, sequence, ::minOf)
                    }
                    return out
                }
                val first = touches(AgentContract.FIRST_TOUCH_FILE, AgentContract.METADATA_FIRST_TOUCH_FILE)
                val own = HashSet<String>()
                rows(mapDir, CoverageDecoder.CLASS_DIGESTS_FILE, 1, clock) { own += outermost(it[0]) }
                val reached = (ran.keys + first.keys).filterTo(HashSet()) { it != AgentContract.FIRST_TOUCH_ANY && (own.isEmpty() || it in own) }
                // Off the JUnit Platform every test runs, but for the plain JUnit 4 classes a setting may leave out.
                val framework = Audit.TaskFacts.read(mapDir).framework
                val plain = framework != null && framework != Audit.TaskFacts.PLATFORM
                val junit4 = framework == Audit.TaskFacts.JUNIT4
                val narrowed = SettingsCatalog.narrowPlainRunners.property in task.on.settings
                return MapView(
                    task, names.size, byJvm.size,
                    apart = SharedJvmAdvice.recordedApart(mapDir),
                    shares = ids.any { jvm -> jvm.any { classOf[it] != classOf[jvm[0]] } },
                    budget = IsolatedPick.Stamp.read(File(mapDir, IsolatedPick.STAMP_FILE))?.budget?.takeIf { it > 1.0 }?.let(IsolatedPick::describe),
                    plain = plain && !(junit4 && narrowed),
                    junit4 = junit4,
                    plainNarrowed = junit4 && narrowed,
                    reached, order.keys,
                    Index(
                        always, passed, classOf, ran, setupOf, order, first, touches(AgentContract.NAMED_TOUCH_FILE, AgentContract.METADATA_NAMED_TOUCH_FILE),
                        byJvm.values.map { positions -> IntArray(positions.size) { positions[it].first } }, ids, unbroken,
                    ),
                )
            }
        }
    }
}
