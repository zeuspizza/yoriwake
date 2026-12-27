package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.TestClassIds
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import java.io.File
import kotlin.math.ceil

/**
 * `yoriwake.isolatedCaptureBudget`: which test classes a recording run gives a JVM of their own,
 * within a wall-clock budget over a shared recording. The classes are ranked from the map the run
 * is about to replace, by how many changes would reach their tests only through what a shared JVM
 * loaded before them, and what was picked is stamped beside the map ([STAMP_FILE]).
 */
internal object IsolatedPick {

    /** Beside the map: the budget, the JVM start cost and each picked class with its score. */
    const val STAMP_FILE = "isolated-pick"

    /** This run's pick, until its decode makes it the map's [STAMP_FILE]. */
    /** The start of [ChangeSetFile.isolatedPick]'s name. */
    const val PENDING_FILE = "isolated-pick.pending"

    /** What one more test JVM is taken to cost until a budgeted recording has measured it. */
    const val DEFAULT_START_SECONDS = 1.0

    /** The isolated part's parallel JVMs when `yoriwake.isolatedCaptureForks` does not say. */
    const val DEFAULT_FORKS = 4

    /** A budget of 1 or more, as `<n>x` or `<n>`; null for anything else. */
    fun parseBudget(value: String): Double? =
        value.trim().removeSuffix("x").removeSuffix("X").toDoubleOrNull()?.takeIf { it >= 1.0 && it.isFinite() }

    /** What a malformed [value], spelled [flag] (`-P` or `-D`), is told. */
    fun malformed(flag: String, value: String) =
        "[yoriwake] $flag${SettingNames.ISOLATED_CAPTURE_BUDGET}=$value is not a budget. Pass how many times a " +
            "shared recording the recording may take, 1 or more, such as 2x or 1.5x."

    /** [budget] as the flag spells it: `2x`, `1.5x`. */
    fun describe(budget: Double): String =
        (if (budget == Math.floor(budget)) budget.toLong().toString() else budget.toString()) + "x"

    /**
     * The class files of [className] for a test task's scan: its own, and those of the classes
     * nested in it that [nested] names (binary names, as test ids record them). Only those: each
     * class file a JVM-per-class task is handed starts a JVM, whether it holds tests or not.
     */
    fun scanPatterns(className: String, nested: Collection<String> = emptyList()): List<String> =
        (listOf(className) + nested.filter { it.startsWith("$className$") }.sorted()).map { it.replace('.', '/') + ".class" }

    /**
     * [arguments] without a debugger agent: the isolated JVMs run in parallel and would all listen on
     * its one port.
     */
    fun withoutDebugger(arguments: List<String>): List<String> =
        arguments.filterNot { it.startsWith("-agentlib:jdwp") || it.startsWith("-Xrunjdwp") }

    /**
     * [arguments] with JaCoCo's agent writing to a file named for [task] beside the test task's. That one
     * is an output of the test task, which Gradle has read by now: written again, it would never let the
     * task be up to date.
     */
    fun ownCoverageFile(arguments: List<String>, task: String): List<String> = arguments.map { argument ->
        if (!argument.startsWith("-javaagent:")) argument
        else JACOCO_FILE.replace(argument) { "${it.groupValues[1]}${it.groupValues[2].dropLastWhile { c -> c != '/' && c != '\\' }}$task.exec" }
    }

    /** The file JaCoCo's agent options name. A path may hold a comma: an option ends where the next one's name begins. */
    private val JACOCO_FILE = Regex("""([=,]destfile=)(.*?)(?=,[A-Za-z0-9_-]+=|$)""")

    /** The test class [testId] belongs to, outermost, or null when it names none. */
    fun classOf(testId: String): String? = testClassOf(testId)?.substringBefore('$')?.takeIf(String::isNotEmpty)

    /** The test class [testId] names, a nested one by its binary name, or null when it names none. */
    private fun testClassOf(testId: String): String? =
        TestClassIds.nameOf(TestClassIds.scopeOf(testId)) ?: RUNNER.find(testId)?.groupValues?.get(1)

    private val RUNNER = Regex("""\[runner:([^\]]+)]""")

    /**
     * What a pick needs from a map: each test class's score from the JVMs it shared, the classes
     * that ran only in JVMs of their own, and each class's recorded test seconds. Where the map
     * measured its JVMs ([CoverageDecoder.JVM_SECONDS_FILE]): what each class's own JVMs took, the
     * mean start overhead of a shared JVM (its time less its tests'), and the shared JVMs' time.
     * Per class, the nested classes its tests were recorded under ([nested], binary names), and
     * what each isolated JVM that ran no test took ([idleJvmSeconds]).
     */
    class Ranking(
        val scores: Map<String, Long>,
        val isolated: Set<String>,
        val seconds: Map<String, Double>,
        val isolatedSeconds: Map<String, Double> = emptyMap(),
        val startOverhead: Double? = null,
        val sharedJvmSeconds: Double? = null,
        val nested: Map<String, Set<String>> = emptyMap(),
        val idleJvmSeconds: List<Double> = emptyList(),
    )

    /**
     * Ranks the test classes of the map in [mapDir], or null when there is no map of this schema.
     * Per class, the sum over its tests in shared JVMs of the in-scope classes that JVM had first
     * touched at or before the test, less the classes the test's own coverage holds, never below 0:
     * how many one-class changes would reach the test only through its JVM. [check] is called as the
     * largest file is read, for a caller that has only so long.
     */
    fun rank(mapDir: File, check: () -> Unit = {}): Ranking? {
        val version = File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).takeIf(File::isFile)?.readText()?.trim()
        val coverageFile = File(mapDir, AgentContract.COVERAGE_FILE)
        if (version != "${AgentContract.MAP_SCHEMA_VERSION}" || !coverageFile.isFile) return null
        val rows = { name: String ->
            File(mapDir, name).takeIf(File::isFile)?.readLines().orEmpty().filter(String::isNotBlank).map(Tsv::split)
        }
        val scope = rows(AgentContract.SCOPE_FILE).map { it[0].trim() }.filter(String::isNotEmpty)
        val inScope = { name: String -> scope.isEmpty() || scope.any { name == it || name.startsWith("$it.") } }
        val isolatedJvms = rows(AgentContract.JVM_MODE_FILE)
            .filter { it.size == 2 && it[1] == AgentContract.MODE_ISOLATED }.mapTo(HashSet()) { it[0] }

        val covered = HashMap<String, MutableSet<String>>()
        val seconds = HashMap<String, Double>()
        val nested = HashMap<String, MutableSet<String>>()
        val nestedOf = { id: String ->
            val name = testClassOf(id)
            val owner = classOf(id)
            if (name != null && owner != null && name != owner) nested.getOrPut(owner) { HashSet() }.add(name)
        }
        val testNanos = HashMap<String, Long>()
        val names = HashMap<String, String>()
        // One row at a time, its class names shared: a large suite's file is over 100 MB, more than a daemon spares twice.
        coverageFile.useLines { lines ->
            lines.filter(String::isNotBlank).map(Tsv::split).filter { it.size >= 4 }.forEachIndexed { index, row ->
                if (index % 1000 == 0) check()
                val id = row[3]
                nestedOf(id)
                covered.getOrPut(id) { HashSet() }.let { own ->
                    row[2].splitToSequence(',').filter(String::isNotEmpty).forEach { name -> own.add(names.getOrPut(name) { name }) }
                }
                val nanos = row[1].toLongOrNull() ?: 0L
                testNanos.merge(id, nanos, Long::plus)
                val owner = classOf(id) ?: return@forEachIndexed
                seconds[owner] = (seconds[owner] ?: 0.0) + nanos / 1e9
            }
        }

        val touches = HashMap<String, MutableList<Long>>()
        rows(AgentContract.FIRST_TOUCH_FILE).filter { it.size >= 3 }.forEach { row ->
            val sequence = row[1].toLongOrNull() ?: return@forEach
            if (row[2] != AgentContract.FIRST_TOUCH_ANY && inScope(row[2])) touches.getOrPut(row[0]) { ArrayList() }.add(sequence)
        }
        touches.values.forEach { it.sort() }

        val scores = HashMap<String, Long>()
        val shared = HashSet<String>()
        val alone = HashSet<String>()
        val positions = rows(AgentContract.POSITIONS_FILE).filter { it.size >= 3 }
        positions.forEach { nestedOf(it[2]) }
        // A JVM that ran one class keeps no other class's windows, whatever its label: the decoder
        // labels a JVM shared when a test id names no class, as a parameterized one's does.
        val classesByJvm = HashMap<String, MutableSet<String?>>()
        positions.forEach { classesByJvm.getOrPut(it[0]) { HashSet() }.add(classOf(it[2])) }
        val oneClass = classesByJvm.filterValues { it.size == 1 && null !in it }.keys
        positions.forEach { row ->
            val owner = classOf(row[2]) ?: return@forEach
            val sequence = row[1].toLongOrNull() ?: return@forEach
            if (row[0] in isolatedJvms || row[0] in oneClass) {
                alone.add(owner)
                return@forEach
            }
            shared.add(owner)
            val before = touches[row[0]]?.let { atOrBefore(it, sequence) } ?: 0
            val own = covered[row[2]]?.size ?: 0
            scores[owner] = (scores[owner] ?: 0L) + maxOf(before - own, 0)
        }
        // Measured JVM time. A map recorded before a JVM's test plans were read as one has a row per
        // plan, folded here into the JVM that ran them.
        val jvmOf = { id: String -> id.replace(LATER_PLAN, "") }
        val uptime = HashMap<String, Double>()
        rows(CoverageDecoder.JVM_SECONDS_FILE).filter { it.size >= 2 }.forEach { row ->
            row[1].toDoubleOrNull()?.let { uptime.merge(jvmOf(row[0]), it, ::maxOf) }
        }
        val testsByJvm = HashMap<String, MutableSet<String>>()
        val classesOf = HashMap<String, MutableSet<String?>>()
        positions.forEach {
            testsByJvm.getOrPut(jvmOf(it[0])) { HashSet() }.add(it[2])
            classesOf.getOrPut(jvmOf(it[0])) { HashSet() }.add(classOf(it[2]))
        }
        val isolatedSeconds = HashMap<String, Double>()
        val overheads = ArrayList<Double>()
        var sharedJvmSeconds = 0.0
        val isolatedJvmIds = isolatedJvms.mapTo(HashSet(), jvmOf)
        val idle = ArrayList<Double>()
        uptime.forEach { (jvm, took) ->
            val classes = classesOf[jvm] ?: run {
                if (jvm in isolatedJvmIds) idle += took
                return@forEach
            }
            val only = classes.singleOrNull()
            if (only != null) {
                isolatedSeconds.merge(only, took, Double::plus)
            } else {
                sharedJvmSeconds += took
                overheads += maxOf(0.0, took - testsByJvm.getValue(jvm).sumOf { testNanos[it] ?: 0L } / 1e9)
            }
        }
        return Ranking(
            scores, alone - shared, seconds, isolatedSeconds,
            overheads.takeIf { it.isNotEmpty() }?.average(), sharedJvmSeconds.takeIf { overheads.isNotEmpty() }, nested, idle,
        )
    }

    /** Ends the id an older map gives a JVM's second and later test plans; see [AgentContract.PLAN_DIR_SUFFIX]. */
    private val LATER_PLAN = Regex("${Regex.escape(AgentContract.PLAN_DIR_SUFFIX)}\\d+$")

    /** How many of the sorted [sequences] are at or before [sequence]. */
    private fun atOrBefore(sequences: List<Long>, sequence: Long): Int {
        var low = 0
        var high = sequences.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (sequences[middle] <= sequence) low = middle + 1 else high = middle
        }
        return low
    }

    /**
     * What a recording picked: each class with its score, in pick order, the budget it was picked
     * under, the JVM start cost it assumed, the picked classes' recorded seconds, and the start cost
     * its own isolated run measured once it ran.
     */
    data class Stamp(
        val budget: Double,
        val startSeconds: Double,
        val pickedSeconds: Double,
        val classes: Map<String, Long>,
        val measuredStartSeconds: Double? = null,
        /** The shared recording the budget was a multiple of, kept while classes stay picked. */
        val sharedSeconds: Double? = null,
        /** What each picked class was costed at when it was picked, its JVM's start included. */
        val classSeconds: Map<String, Double> = emptyMap(),
        /** The test task's wall time outside its JVMs, kept while classes stay picked. */
        val overheadSeconds: Double? = null,
        /** The extra wall time the pick expected. */
        val predictedExtra: Double? = null,
        /** What one class took of an isolated JVM's time, its start and hand-back included, as last measured. */
        val slotSeconds: Double? = null,
        /** How many test classes the task could run when the pick was made from scratch. */
        val candidateClasses: Int? = null,
        /** The wall time the isolated task took, once it ran. */
        val isolatedWallSeconds: Double? = null,
        /** Each picked class's test seconds in a shared JVM, as the map it was picked from recorded them. */
        val warmSeconds: Map<String, Double> = emptyMap(),
        /**
         * Over every class recorded alone under this budget: what its own JVM took less a JVM's start
         * ([coldSeconds]), and its tests' seconds in a shared JVM ([warmTotalSeconds]). Their ratio is
         * how much slower a class's tests run alone than shared.
         */
        val coldSeconds: Double? = null,
        val warmTotalSeconds: Double? = null,
        /** What an isolated JVM took beyond its own clock, its start and hand-back, as last measured. */
        val beyondSeconds: Double? = null,
        /** What each class's own JVMs took, for every class a recording ran alone under this budget. */
        val measuredSeconds: Map<String, Double> = emptyMap(),
        /** The nested test classes (binary names) the picked classes are scanned with; see [scanPatterns]. */
        val nested: Set<String> = emptySet(),
        /** How many isolated JVMs of the recording before ran no test. */
        val idleJvms: Int? = null,
        /** Whether the pick was made from scratch, at estimated costs. */
        val fromScratch: Boolean = false,
        /** Whether the picked classes ran within the test task, whose wall time then holds [isolatedWallSeconds]. */
        val inTestTask: Boolean = false,
        /** The stamp's format; null for one written before its picks ran one JVM per test class. */
        val version: Int? = STAMP_VERSION,
    ) {
        fun encode(): String = buildString {
            version?.let { append(Tsv.join("stamp-version", it.toString())).append('\n') }
            append(Tsv.join("budget", budget.toString())).append('\n')
            append(Tsv.join("start-seconds", startSeconds.toString())).append('\n')
            append(Tsv.join("picked-seconds", pickedSeconds.toString())).append('\n')
            measuredStartSeconds?.let { append(Tsv.join("measured-start-seconds", it.toString())).append('\n') }
            sharedSeconds?.let { append(Tsv.join("shared-seconds", it.toString())).append('\n') }
            overheadSeconds?.let { append(Tsv.join("overhead-seconds", it.toString())).append('\n') }
            predictedExtra?.let { append(Tsv.join("predicted-extra", it.toString())).append('\n') }
            slotSeconds?.let { append(Tsv.join("slot-seconds", it.toString())).append('\n') }
            candidateClasses?.let { append(Tsv.join("candidate-classes", it.toString())).append('\n') }
            isolatedWallSeconds?.let { append(Tsv.join("isolated-wall-seconds", it.toString())).append('\n') }
            coldSeconds?.let { append(Tsv.join("factor-cold-seconds", it.toString())).append('\n') }
            warmTotalSeconds?.let { append(Tsv.join("factor-warm-seconds", it.toString())).append('\n') }
            beyondSeconds?.let { append(Tsv.join("beyond-seconds", it.toString())).append('\n') }
            idleJvms?.let { append(Tsv.join("idle-jvms", it.toString())).append('\n') }
            if (fromScratch) append(Tsv.join("from-scratch", "1")).append('\n')
            if (inTestTask) append(Tsv.join("in-test-task", "1")).append('\n')
            classes.forEach { (name, score) ->
                val seconds = classSeconds[name]
                val warm = warmSeconds[name]
                val row = when {
                    seconds == null -> Tsv.join("class", score.toString(), name)
                    warm == null -> Tsv.join("class", score.toString(), name, seconds.toString())
                    else -> Tsv.join("class", score.toString(), name, seconds.toString(), warm.toString())
                }
                append(row).append('\n')
            }
            nested.sorted().forEach { append(Tsv.join("nested", it)).append('\n') }
            measuredSeconds.toSortedMap().forEach { (name, seconds) -> append(Tsv.join("measured", name, seconds.toString())).append('\n') }
        }

        companion object {
            /** The stamp [file] holds, or null when it is missing or does not read as one. */
            fun read(file: File): Stamp? = runCatching {
                if (!file.isFile) return null
                val rows = file.readLines().filter(String::isNotBlank).map(Tsv::split)
                val value = { key: String -> rows.firstOrNull { it[0] == key }?.getOrNull(1)?.toDouble() }
                Stamp(
                    budget = value("budget") ?: return null,
                    startSeconds = value("start-seconds") ?: return null,
                    pickedSeconds = value("picked-seconds") ?: return null,
                    classes = rows.filter { it[0] == "class" && it.size >= 3 }.associate { it[2] to it[1].toLong() },
                    measuredStartSeconds = value("measured-start-seconds"),
                    sharedSeconds = value("shared-seconds"),
                    classSeconds = rows.filter { it[0] == "class" && it.size >= 4 }.associate { it[2] to it[3].toDouble() },
                    overheadSeconds = value("overhead-seconds"),
                    predictedExtra = value("predicted-extra"),
                    slotSeconds = value("slot-seconds"),
                    candidateClasses = value("candidate-classes")?.toInt(),
                    isolatedWallSeconds = value("isolated-wall-seconds"),
                    warmSeconds = rows.filter { it[0] == "class" && it.size >= 5 }
                        .mapNotNull { row -> row[4].toDoubleOrNull()?.let { row[2] to it } }.toMap(),
                    coldSeconds = value("factor-cold-seconds"),
                    warmTotalSeconds = value("factor-warm-seconds"),
                    beyondSeconds = value("beyond-seconds"),
                    measuredSeconds = rows.filter { it[0] == "measured" && it.size >= 3 }.associate { it[1] to it[2].toDouble() },
                    nested = rows.filter { it[0] == "nested" && it.size >= 2 }.mapTo(HashSet()) { it[1] },
                    idleJvms = value("idle-jvms")?.toInt(),
                    fromScratch = value("from-scratch") != null,
                    inTestTask = value("in-test-task") != null,
                    version = value("stamp-version")?.toInt(),
                )
            }.getOrNull()
        }
    }

    /**
     * The wall time of a task's recordings, beside the map ([WALL_FILE]): the last fully shared
     * recording's test task ([sharedSeconds], kept while classes stay picked), and the last
     * budgeted recording's test task, with its isolated task where that ran the pick, with the extra
     * its pick predicted and the picked classes' own wall time, which ties the record to that
     * recording's stamp.
     */
    data class Wall(
        val sharedSeconds: Double? = null,
        val budgetedSeconds: Double? = null,
        val predictedExtra: Double? = null,
        val isolatedWallSeconds: Double? = null,
    ) {
        fun encode(): String = listOfNotNull(
            sharedSeconds?.let { Tsv.join("shared-wall-seconds", it.toString()) },
            budgetedSeconds?.let { Tsv.join("budgeted-wall-seconds", it.toString()) },
            predictedExtra?.let { Tsv.join("predicted-extra", it.toString()) },
            isolatedWallSeconds?.let { Tsv.join("isolated-wall-seconds", it.toString()) },
        ).joinToString("") { "$it\n" }

        companion object {
            /** The record beside the map in [mapDir]; empty when there is none. */
            fun read(mapDir: File): Wall = runCatching {
                val rows = File(mapDir, WALL_FILE).takeIf(File::isFile)?.readLines().orEmpty()
                    .filter(String::isNotBlank).map(Tsv::split)
                val value = { key: String -> rows.firstOrNull { it[0] == key }?.getOrNull(1)?.toDoubleOrNull() }
                Wall(
                    value("shared-wall-seconds"), value("budgeted-wall-seconds"), value("predicted-extra"), value("isolated-wall-seconds"),
                )
            }.getOrDefault(Wall())
        }
    }

    /** Beside the map: see [Wall]. */
    const val WALL_FILE = "recording-wall"

    /**
     * Records the wall time of the recording that just wrote the map: [testWallSeconds], its test
     * task's, and [pick], what it ran alone and how long that took. A fully shared recording is the
     * new shared reference; a budgeted one whose picked classes ran is the calibration's next point.
     */
    fun recordWall(mapDir: File, pick: Stamp?, testWallSeconds: Double?) {
        testWallSeconds ?: return
        val old = Wall.read(mapDir)
        val next = when {
            pick == null || pick.classes.isEmpty() -> old.copy(sharedSeconds = testWallSeconds)
            pick.isolatedWallSeconds != null && pick.predictedExtra != null ->
                old.copy(
                    budgetedSeconds = testWallSeconds + (if (pick.inTestTask) 0.0 else pick.isolatedWallSeconds), predictedExtra = pick.predictedExtra,
                    isolatedWallSeconds = pick.isolatedWallSeconds,
                )
            else -> return
        }
        writeAtomically(File(mapDir, WALL_FILE), next.encode())
    }

    /**
     * The classes to record alone. A recording keeps what [last] picked, under the same budget,
     * unless the task's test classes changed by more than [REPICK] since the pick was made from
     * scratch, or [REPICK] of the picked ones are gone, or [last] picked classes whose isolated
     * run was never measured:
     * - when [last]'s recording (its [wall] record) took more than the budget, or, where [last] was
     *   picked from scratch, more than the budget less [HEADROOM], it drops the
     *   classes that free the fewest changes per second of their own JVM's time first, skipping one
     *   whose drop would not shorten the recording while another's would, until what it keeps is
     *   predicted under the budget less [HEADROOM]: its test task as measured, with the dropped
     *   classes' tests back in it at their shared seconds over [hostForks], plus the kept classes'
     *   costs, and as many of the JVMs that ran no test as they are of the pick, shared out over the
     *   isolated JVMs, and what else the isolated task took; nothing kept is predicted at the shared
     *   recording;
     * - when it took less than the budget less [ADD_MARGIN], it adds up to a tenth more classes (at
     *   least one), by score, each costing what it adds to the busiest isolated JVM less what its
     *   tests took in the test task, the time outside the JVMs included when the pick was empty,
     *   while that stays under the budget less [HEADROOM].
     *
     * From scratch (the first budgeted recording, or a changed task), classes are taken by score,
     * each that fits: they are taken to run on min([isolatedForks], [processors]) JVMs, each to the
     * least loaded, and to take as long as the slowest of those.
     *
     * A class costs what its own JVMs took when the map, or an earlier recording under this budget,
     * measured it alone, else a shared JVM's measured start overhead (1 second where nothing was
     * measured) plus its recorded test time times how much slower tests ran alone than shared, over
     * every class recorded alone under this budget (twice until one was); plus what an isolated JVM
     * took beyond its own clock, as the last isolated task measured it, isolated JVMs that ran no
     * test left out.
     *
     * A [last] stamp from before picks ran one JVM per test class ([Stamp.version]) carries only its
     * classes' scores, their shared seconds and the time outside the JVMs: its other measurements,
     * and the map's of the classes it ran alone, counted a JVM per class file.
     *
     * The budget allows (budget - 1) times the shared recording: its test task's wall time when
     * [wall] has it, else its JVMs' measured time, else its tests' recorded time, over [hostForks].
     * The test task's time outside its JVMs is charged once. A class [last] picked that ran alone
     * keeps the score it was picked with. Only classes [runnable] says the test task still has, and
     * whose score is above 0, are picked, and never all of those: the test task keeps tests to run.
     */
    fun pick(
        map: Ranking,
        last: Stamp?,
        budget: Double,
        hostForks: Int,
        isolatedForks: Int,
        processors: Int,
        wall: Wall = Wall(),
        runnable: (String) -> Boolean,
    ): Stamp {
        val previous = last?.takeIf { it.version == STAMP_VERSION }
        val ranking = if (last == null || previous != null) map else
            Ranking(map.scores, map.isolated, map.seconds, startOverhead = map.startOverhead, sharedJvmSeconds = map.sharedJvmSeconds, nested = map.nested)
        val startSeconds = ranking.startOverhead ?: DEFAULT_START_SECONDS
        val scores = HashMap(ranking.scores)
        last?.classes?.forEach { (name, score) -> if (name in ranking.isolated) scores[name] = score }
        val carried = previous?.classes?.keys.orEmpty().filter { it in ranking.isolated }.toSet()
        // The classes an older stamp ran alone: the map's shared JVMs lack them as well.
        val older = last?.takeIf { previous == null && it.classes.keys.any { name -> name in ranking.isolated } }
        val sameBudget = previous != null && previous.budget == budget
        // What each class's own JVMs took wherever a recording under this budget ran it alone.
        val measuredAlone = (previous?.measuredSeconds?.takeIf { sameBudget }.orEmpty() + ranking.isolatedSeconds).filterKeys(runnable)
        // How much slower tests run alone than shared, summed over every class measured alone under
        // this budget, so a later pick of a few cheap classes does not replace what a larger one measured.
        var coldSeconds = previous?.coldSeconds?.takeIf { sameBudget } ?: 0.0
        var warmTotalSeconds = previous?.warmTotalSeconds?.takeIf { sameBudget } ?: 0.0
        carried.sorted().forEach { name ->
            val warm = previous!!.warmSeconds[name] ?: return@forEach
            val alone = ranking.isolatedSeconds[name] ?: return@forEach
            coldSeconds += maxOf(0.0, alone - startSeconds)
            warmTotalSeconds += warm
        }
        val cold = if (warmTotalSeconds > 0) maxOf(1.0, coldSeconds / warmTotalSeconds) else COLD
        // A class's tests in a shared JVM: as the stamp kept them while it ran alone, else as the map recorded them shared.
        val warmOf = { name: String ->
            previous?.warmSeconds?.get(name)?.takeIf { name in carried }
                ?: older?.warmSeconds?.get(name)?.takeIf { name in ranking.isolated }
                ?: ranking.seconds[name]?.takeIf { name !in ranking.isolated }
        }
        val estimate = { name: String ->
            ranking.isolatedSeconds[name]
                ?: measuredAlone[name]
                ?: previous?.classSeconds?.get(name)?.takeIf { name in carried }
                ?: (startSeconds + (warmOf(name)?.let { cold * it } ?: (COLD * (ranking.seconds[name] ?: 0.0))))
        }
        val shared = wall.sharedSeconds
            ?: previous?.sharedSeconds?.takeIf { carried.isNotEmpty() }
            ?: ((ranking.sharedJvmSeconds ?: ranking.seconds.values.sum()) / maxOf(1, hostForks))
        // Outside the JVMs: what the shared recording's wall time holds beyond its JVMs' time, read
        // off the map it recorded, and kept while classes stay picked, since the map then holds fewer.
        val overhead = if (carried.isNotEmpty()) previous?.overheadSeconds ?: 0.0
        else if (older != null) older.overheadSeconds ?: 0.0
        else {
            val jvms = ranking.sharedJvmSeconds
            if (wall.sharedSeconds != null && jvms != null) maxOf(0.0, wall.sharedSeconds - jvms / maxOf(1, hostForks)) else 0.0
        }
        val parallel = maxOf(1, minOf(isolatedForks, processors))
        val left = (ranking.scores.keys + ranking.isolated).count(runnable)
        val slot = previous?.slotSeconds
        // What a picked class's own JVM took.
        val own = { name: String -> ranking.isolatedSeconds[name] ?: previous?.classSeconds?.get(name) ?: estimate(name) }
        // What an isolated JVM takes beyond its own clock: what the previous isolated task took beyond
        // its classes' own JVM times and the time a test task takes outside its JVMs, shared out over
        // them; else as last measured under this budget.
        val beyond = previous?.isolatedWallSeconds?.takeIf { carried.isNotEmpty() }?.let { took ->
            beyondOf(previous.classes.keys.map(own), took - overhead, parallel, ranking.idleJvmSeconds)
        } ?: previous?.beyondSeconds?.takeIf { sameBudget }
        // A class's share of an isolated JVM.
        val slotOf = { name: String -> estimate(name) + (beyond ?: 0.0) }
        // What a class's tests take back in the test task, warm and spread over its JVMs.
        val sharedPart = { warm: Double -> warm / maxOf(1, hostForks) }
        val order = compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key }
        val stamp = { picked: Map<String, Long>, costs: Map<String, Double>, extra: Double ->
            Stamp(
                budget, startSeconds, picked.keys.sumOf { ranking.seconds[it] ?: 0.0 }, picked, sharedSeconds = shared,
                classSeconds = costs, overheadSeconds = overhead, predictedExtra = extra, slotSeconds = slot,
                candidateClasses = previous?.candidateClasses?.takeIf { sameBudget } ?: left,
                warmSeconds = picked.keys.mapNotNull { name -> warmOf(name)?.let { name to it } }.toMap(),
                coldSeconds = coldSeconds.takeIf { warmTotalSeconds > 0 }, warmTotalSeconds = warmTotalSeconds.takeIf { it > 0 },
                beyondSeconds = beyond, measuredSeconds = measuredAlone,
                nested = picked.keys.flatMap { ranking.nested[it].orEmpty() }.filterTo(HashSet(), runnable),
                idleJvms = ranking.idleJvmSeconds.size,
            )
        }

        val kept = previous?.classes.orEmpty().filterKeys(runnable)
        val sticky = sameBudget && previous!!.candidateClasses != null &&
            Math.abs(left - previous.candidateClasses!!) <= REPICK * previous.candidateClasses &&
            previous.classes.size - kept.size <= REPICK * previous.classes.size &&
            (previous.classes.isEmpty() || previous.isolatedWallSeconds != null)
        if (sticky) {
            val ceiling = budget * shared
            // What a drop and an add stay under; halfway up to a budget so small that the headroom would
            // leave it nothing.
            val aim = maxOf(ceiling * (1 - HEADROOM), (shared + ceiling) / 2)
            // What the previous recording took: a fully shared one (an empty pick) its test task, a
            // budgeted one all it ran in either task, when the wall record is its own.
            val measured = when {
                previous!!.classes.isEmpty() -> wall.sharedSeconds
                previous.isolatedWallSeconds != null && wall.isolatedWallSeconds == previous.isolatedWallSeconds -> wall.budgetedSeconds
                else -> null
            }
            val picked = LinkedHashMap(kept)
            var took = measured ?: ceiling
            // The recording after a pick from scratch settles it: estimated costs can land just under the
            // budget, where the next recording of the same pick crosses it.
            val over = measured != null && previous.isolatedWallSeconds != null && measured > (if (previous.fromScratch) aim else ceiling)
            val dropOrder = kept.keys.sortedWith(compareBy<String> { kept.getValue(it) / maxOf(own(it), 1e-9) }.thenBy { it })
            if (over) {
                // Its tests go back to the test task at their shared seconds; an older stamp did not keep
                // them, so the seconds they took alone, halved.
                val returned = { name: String -> sharedPart(previous.warmSeconds[name] ?: ((ranking.seconds[name] ?: 0.0) / COLD)) }
                val testTask = measured!! - previous.isolatedWallSeconds!!
                val shareOf = { name: String -> own(name) + (beyond ?: 0.0) }
                // The JVMs that ran no test come once per picked class, as a test retry's round hands every
                // class file over again: a smaller pick brings as many fewer.
                val idle = ranking.idleJvmSeconds.sortedDescending()
                val idleBeside = { classes: Int -> idle.take(ceil(idle.size.toDouble() * classes / previous.classes.size).toInt()) }
                // What else the isolated task took, once all of these are shared out over its JVMs.
                val outside = maxOf(overhead, previous.isolatedWallSeconds - makespan(idle + previous.classes.keys.map(shareOf), parallel))
                val predict = { keep: Set<String> ->
                    if (keep.isEmpty()) shared else testTask + previous.classes.keys.filter { it !in keep }.sumOf(returned) +
                        outside + makespan(idleBeside(keep.size) + keep.map(shareOf), parallel)
                }
                // Where the test task alone, every class back in it, would still be over, the overrun
                // is not the pick's: only a drop that shortens the recording is made.
                val testTaskOver = testTask + previous.classes.keys.sumOf(returned) > aim
                took = predict(picked.keys)
                while (picked.isNotEmpty() && took > aim) {
                    val live = dropOrder.filter { it in picked }
                    val drop = live.firstOrNull { predict(picked.keys - it) < took } ?: live.first().takeUnless { testTaskOver } ?: break
                    picked.remove(drop)
                    took = predict(picked.keys)
                }
            }
            if (picked.size >= left) {
                for (name in dropOrder) {
                    if (picked.size < left) break
                    picked.remove(name)
                }
            } else if (!over && measured != null && measured <= ceiling * (1 - ADD_MARGIN)) {
                val cap = maxOf(1, picked.size / 10)
                // As a drop does, an add takes each class to bring its share of the JVMs that ran no test.
                val idleShare = if (previous.classes.isEmpty()) 0.0 else ranking.idleJvmSeconds.sum() / previous.classes.size
                var added = 0
                for ((name, score) in scores.entries.sortedWith(order)) {
                    if (added >= cap || picked.size + 1 >= left) break
                    if (name in picked || score <= 0 || !runnable(name)) continue
                    val slots = picked.keys.map(slotOf)
                    val cost = makespan(slots + (slotOf(name) + idleShare), parallel) - makespan(slots, parallel) -
                        sharedPart(ranking.seconds[name] ?: 0.0) + (if (picked.isEmpty()) overhead else 0.0)
                    if (took + cost > aim) break
                    took += cost
                    picked[name] = score
                    added++
                }
            }
            return stamp(picked, picked.keys.associateWith { previous.classSeconds[it] ?: own(it) }, took - shared)
        }

        val allowance = (budget - 1.0) * shared - overhead
        val picked = LinkedHashMap<String, Long>()
        val costs = LinkedHashMap<String, Double>()
        for ((name, score) in scores.entries.sortedWith(order)) {
            if (score <= 0 || !runnable(name)) continue
            if (picked.size + 1 >= left) break
            // One that does not fit leaves room for a cheaper one after it.
            if (makespan(costs.values + slotOf(name), parallel) > allowance) continue
            picked[name] = score
            costs[name] = slotOf(name)
        }
        return stamp(picked, costs, makespan(costs.values, parallel)).copy(candidateClasses = left, fromScratch = true)
    }

    /** How far the task's test classes, or the picked ones still there, may move before a pick starts over. */
    private const val REPICK = 0.25

    /**
     * Below the budget by this much of it, a recording that broke the budget drops classes to, and one
     * with room adds up to. Two recordings of one pick differ by up to about 5%; twice that keeps a pick
     * settled there within the budget, so that it is not dropped again.
     */
    private const val HEADROOM = 0.10

    /** Below the budget by this much of it, a recording leaves room to add classes. */
    private const val ADD_MARGIN = 0.15

    /** How long [costs] take on [parallel] JVMs, each in turn to the least loaded one. */
    private fun makespan(costs: Collection<Double>, parallel: Int): Double {
        val loads = DoubleArray(maxOf(1, parallel))
        costs.forEach { cost -> loads[loads.indices.minByOrNull { loads[it] }!!] += cost }
        return loads.maxOrNull() ?: 0.0
    }

    /**
     * What each of [own] JVM times takes beyond it for them, beside the [idle] JVMs, to take
     * [wallSeconds] on [parallel] JVMs: 0 when they take that long already.
     */
    private fun beyondOf(own: List<Double>, wallSeconds: Double, parallel: Int, idle: List<Double>): Double {
        if (own.isEmpty() || makespan(idle + own, parallel) >= wallSeconds) return 0.0
        var low = 0.0
        var high = wallSeconds
        repeat(50) {
            val middle = (low + high) / 2
            if (makespan(idle + own.map { it + middle }, parallel) < wallSeconds) low = middle else high = middle
        }
        return low
    }

    /** The [Stamp.version] this plugin writes: its picks are scanned one JVM per test class. */
    const val STAMP_VERSION = 2

    /** How much slower a class's tests are taken to run in a fresh JVM than in a warm shared one, until a recording measured it. */
    private const val COLD = 2.0

    /**
     * [stamp] with the JVM start cost its isolated run measured: [wallSeconds] over the [forks] JVMs
     * it ran at once (no more than it had classes), less the picked classes' own seconds, per class;
     * never below 0.
     */
    fun measured(stamp: Stamp, wallSeconds: Double, forks: Int): Stamp {
        if (stamp.classes.isEmpty()) return stamp
        val used = maxOf(1, minOf(forks, stamp.classes.size))
        return stamp.copy(
            measuredStartSeconds = maxOf(0.0, (wallSeconds * used - stamp.pickedSeconds) / stamp.classes.size),
            isolatedWallSeconds = wallSeconds,
            slotSeconds = wallSeconds * used / stamp.classes.size,
        )
    }

    /**
     * Reads and removes this run's pending pick. Its decode makes it the map's stamp once the map is
     * written ([commit]); any other outcome leaves the stamp the map had.
     */
    fun takePending(mapDir: File): Stamp? {
        val file = ChangeSetFile.isolatedPick(mapDir)
        return Stamp.read(file).also { runCatching { file.delete() } }
    }

    /**
     * Stamps the map just written with [pick], an empty one included, so the next pick starts from it;
     * removes its stamp when the run had no budget.
     */
    fun commit(mapDir: File, pick: Stamp?) {
        val file = File(mapDir, STAMP_FILE)
        if (pick == null) file.delete() else writeAtomically(file, pick.encode())
    }

    /** The line `yoriwakeExplain` prints about the map's stamp. */
    fun explain(stamp: Stamp): String =
        "${stamp.classes.size} test classes recorded in their own JVM, picked under budget ${describe(stamp.budget)}" +
            (stamp.idleJvms?.takeIf { it > 0 }?.let { "; $it isolated JVMs of the recording before ran no test" } ?: "")
}
