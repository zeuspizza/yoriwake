package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.report.Doctor.Finding
import io.github.zeuspizza.yoriwake.gradle.report.Doctor.Severity
import java.io.File
import java.util.Locale
import java.util.SortedMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong

/**
 * The doctor's answer from a replay of this build's own history: the settings `yoriwakeReplay
 * --per-setting` measured together without a miss, read from its `replay.json`, never recomputed.
 * A count of missed failures always stands beside the failures that could have been missed; a table
 * that cannot back a recommendation (no failure at risk, a miss, another plugin version, a chain off
 * HEAD's history) yields no line to add. What the table cannot decide is asked, with each answer's lines.
 */
internal object DoctorReplay {

    const val DEFAULT_COMMITS = 10
    const val MAX_COMMITS = 200

    /** The command that runs the replay the doctor reads. */
    const val COMMAND = "./gradlew yoriwakeDoctor --replay"
    const val MAVEN_COMMAND = "mvn package -DskipTests yoriwake:doctor -D${SettingNames.REPLAY}"

    private fun command(host: Doctor.Host) = if (host == Doctor.Host.MAVEN) MAVEN_COMMAND else COMMAND

    /** The doctor's replay option [name] (`commits`, `resume`, `yes`) as [host] spells it. */
    private fun option(host: Doctor.Host, name: String, value: String? = null) =
        if (host == Doctor.Host.MAVEN) "-D${SettingNames.REPLAY}.$name" + (value?.let { "=$it" } ?: "")
        else "--$name" + (value?.let { " $it" } ?: "")

    const val HEADING = "From a replay of this build's history"

    /** What precedes the wizard's command where only settings that close a gap are offered. */
    const val CLOSES_WIZARD = "To add the settings that close a gap one at a time: "
    const val QUESTIONS_HEADING = "Questions the replay cannot decide"

    /** One trade-off the table leaves to the user, with the lines each answer adds to [Section.recommended]'s. */
    data class Question(val token: String, val question: String, val yes: List<String>, val no: List<String>)

    /**
     * What the doctor says from the replay: [findings] what was found, [recommended] the measured
     * set (each `narrows`, its cost before its line), [questions] what only the user can decide.
     */
    data class Section(
        val state: State,
        val findings: List<Finding>,
        val recommended: List<Finding> = emptyList(),
        val questions: List<Question> = emptyList(),
    )

    enum class State(val token: String) {
        RECOMMENDED("recommended"),
        NO_SET("no-set"),
        CANNOT_TELL("cannot-tell"),
        STALE("stale"),
        NO_TABLE("no-table"),
        NOT_CHECKED("not-checked"),
        ;

        /** Whether the replay's own table says what each setting did, so that no estimate is needed. */
        val measured: Boolean get() = this == RECOMMENDED || this == NO_SET
    }

    /** The `-P` (Maven: `-D`) flag a replayed setting is turned on with, by its name in the table (`isolatedCaptureBudget=2x`). */
    private fun flag(name: String, entry: SettingsCatalog.Entry<*>, host: Doctor.Host): String {
        val value = name.substringAfter('=', "")
        val prefix = if (host == Doctor.Host.MAVEN) "-D" else "-P"
        return when {
            entry.property == SettingNames.MODE -> "$prefix${SettingNames.MODE}=optimistic"
            value.isNotEmpty() -> "$prefix${entry.property}=$value"
            else -> "$prefix${entry.property}"
        }
    }

    private fun entry(name: String): SettingsCatalog.Entry<*>? =
        SettingsCatalog.ENTRIES.firstOrNull {
            it.replay != null && it.replay != SettingsCatalog.Replay.LISTED && it.replay != SettingsCatalog.Replay.CLOSING &&
                it.replayName == name.substringBefore('=')
        }

    /**
     * The line to add for a replayed setting, in the form the catalog gives it: on Maven, an element
     * of the plugin's `<configuration>` where the plugin reads one, else the `-D` property.
     */
    fun line(name: String, host: Doctor.Host = Doctor.Host.GRADLE): String? {
        val entry = entry(name) ?: return null
        val prefix = if (host == Doctor.Host.MAVEN) "-D" else "-P"
        return when {
            entry.extension != null -> Doctor.settingLine(entry, "true", host)
            entry.property == SettingNames.MODE -> "${flag(name, entry, host)}  (beside $prefix${SettingNames.SELECT}, on the selecting job)"
            entry.read == SettingsCatalog.Read.RECORDING -> "${flag(name, entry, host)}  (on the recording job)"
            else -> "${flag(name, entry, host)}  (on the selecting job)"
        }
    }

    private val ISOLATED_LINES = Doctor.Host.entries.mapNotNull { line(SettingsCatalog.isolatedCapture.name, it) }

    private fun optIn(name: String, host: Doctor.Host): Finding? {
        val entry = entry(name) ?: return null
        return Finding(
            Doctor.Token.OPT_IN.token, Severity.NARROWS, "$name narrows: ${entry.cost}",
            source = Doctor.Source.REPLAY, line = line(name, host),
        )
    }

    /** One row of the table, as `replay.json` holds it. */
    private class Row(private val json: Map<*, *>) {
        val name = json["name"] as? String ?: throw IllegalArgumentException("a row without a name")
        val absent = json["absent"] as? String

        // An absent combined row carries its reason only.
        private fun count(field: String): Long = (json[field] as? Number)?.toLong()
            ?: if (absent != null) 0 else throw IllegalArgumentException("$name has no $field")

        val missed = count("missed")
        val atRisk = count("inducedAtRisk")
        val testsRun = (json["testsRunMedian"] as? Number)?.toDouble()
        val share = (json["shareMedian"] as? Number)?.toDouble()
        val recordingCost = json["recordingCost"] as? String
        val settings = (json["settings"] as? List<*>)?.filterIsInstance<String>().orEmpty()

        fun missedText() = "$missed of $atRisk"

        fun runText() = if (testsRun == null) "no commit judged" else
            "a median ${testsRun.roundToLong()} tests per commit" + (share?.let { " (${percent(it)} of the suite)" } ?: "")
    }

    /**
     * Reads `replay.json` in [dir]. [pluginVersion] is the applied plugin's, [inHistory] answers
     * whether a commit is HEAD or an ancestor of it, [catalog] the settings a replay would judge
     * for this build (null when it could not be read), [defaultOutput] whether [dir] is the replay's
     * default output, which `clean` deletes.
     */
    fun read(
        dir: File,
        pluginVersion: String,
        inHistory: (String) -> Boolean,
        catalog: List<SettingsCatalog.ReplaySetting>?,
        defaultOutput: Boolean,
        host: Doctor.Host = Doctor.Host.GRADLE,
    ): Section {
        val file = File(dir, "replay.json")
        if (!file.isFile) return withoutTable("no replay of this build's history was found in $dir", catalog, defaultOutput, host)
        return runCatching { fromTable(file, pluginVersion, inHistory, catalog, defaultOutput, host) }.getOrElse {
            Section(State.NOT_CHECKED, listOf(Doctor.notChecked("The replay in $dir", it.message ?: it.toString(), Doctor.Source.REPLAY)))
        }
    }

    /**
     * The last commit and the commit count of the replay in [dir], when [read] would not judge it
     * stale (same plugin version, its last commit in HEAD's history); null otherwise, or when there
     * is none.
     */
    fun window(dir: File, pluginVersion: String, inHistory: (String) -> Boolean): Pair<String, Int>? = runCatching {
        val file = File(dir, "replay.json")
        if (!file.isFile) return null
        val key = (Json.parse(file.readText()) as? Map<*, *>)?.get("key") as? Map<*, *> ?: return null
        val last = key["chainLast"] as? String ?: return null
        val commits = (key["commits"] as? Number)?.toInt()?.takeIf { it > 0 } ?: return null
        if (key["pluginVersion"] != pluginVersion || !inHistory(last)) return null
        last to commits
    }.getOrNull()

    private fun fromTable(
        file: File,
        pluginVersion: String,
        inHistory: (String) -> Boolean,
        catalog: List<SettingsCatalog.ReplaySetting>?,
        defaultOutput: Boolean,
        host: Doctor.Host,
    ): Section {
        val json = Json.parse(file.readText()) as? Map<*, *> ?: throw IllegalArgumentException("replay.json is not an object")
        val key = json["key"] as? Map<*, *> ?: throw IllegalArgumentException("replay.json has no key")
        val settings = json["settings"] as? Map<*, *>
            ?: return withoutTable(
                "the replay in ${file.parentFile} did not decide each setting (it ran without " +
                    "${if (host == Doctor.Host.MAVEN) "-D${SettingNames.REPLAY}.perSetting" else "--per-setting"})",
                catalog, defaultOutput, host,
            )
        val ranVersion = key["pluginVersion"] as? String
        val last = key["chainLast"] as? String ?: throw IllegalArgumentException("replay.json names no last commit")
        val commits = (key["commits"] as? Number)?.toLong() ?: throw IllegalArgumentException("replay.json names no commit count")
        val stale = when {
            ranVersion != pluginVersion -> "it ran plugin $ranVersion, and this build applies $pluginVersion"
            !inHistory(last) -> "its last commit ${last.take(12)} is not in HEAD's history"
            else -> null
        }
        if (stale != null) {
            return Section(
                State.STALE,
                listOf(
                    Finding(
                        Doctor.Token.REPLAY_STALE.token, Severity.INFO, "the replay in ${file.parentFile} is stale: $stale",
                        remedy = "replay again: ${command(host)}", source = Doctor.Source.REPLAY,
                    ),
                ),
            )
        }
        val rows = (settings["rows"] as? List<*>)?.map { Row(it as? Map<*, *> ?: throw IllegalArgumentException("a row is not an object")) }
            ?: throw IllegalArgumentException("the settings table has no rows")
        val combined = (settings["combined"] as? List<*>)?.map { Row(it as? Map<*, *> ?: throw IllegalArgumentException("a combined row is not an object")) }.orEmpty()
        val default = rows.firstOrNull() ?: throw IllegalArgumentException("the settings table has no default row")
        val a = combined.firstOrNull { it.name == "A" }
        val b = combined.firstOrNull { it.name == "B" }
        val heading = "measured on $commits commits up to ${last.take(12)}"
        val m = default.atRisk
        if (m == 0L || (a != null && a.absent == null && a.atRisk == 0L)) {
            return Section(
                State.CANNOT_TELL,
                listOf(
                    Finding(
                        Doctor.Token.REPLAY_CANNOT_TELL.token, Severity.INFO,
                        "$heading: no replayed commit broke a test, so the replay cannot tell whether a setting misses",
                        remedy = "replay more commits: ${command(host)} ${option(host, "commits", "<N>")}, up to $MAX_COMMITS",
                        source = Doctor.Source.REPLAY,
                    ),
                ),
            )
        }
        val questions = optimisticQuestion(rows, default, host)
        if (a == null || a.absent != null || a.missed > 0) {
            val why = when {
                a == null -> "the table has no combined row"
                a.absent != null -> a.absent
                else -> "the selection-time settings together missed ${a.missedText()} failures the commits caused"
            }
            val clean = rows.drop(1).filter {
                it.missed == 0L && it.atRisk > 0 && it.name != SettingsCatalog.OPTIMISTIC && entry(it.name) != null
            }
            return Section(
                State.NO_SET,
                listOf(
                    Finding(
                        Doctor.Token.REPLAY_NO_SET.token, Severity.INFO, "$heading: no set of settings is recommended: $why",
                        details = clean.map { "${it.name} alone missed ${it.missedText()}, ran ${it.runText()}" },
                        source = Doctor.Source.REPLAY,
                    ),
                ),
                questions = questions,
            )
        }
        val recommended = a.settings.map { optIn(it, host) ?: throw IllegalArgumentException("$it is not a setting of this plugin version") }
        // Row B is asked only when it, measured together, missed none of the failures at risk too.
        val rowB = if (b != null && b.absent == null && b.missed == 0L && b.atRisk > 0) rowBQuestion(a, b, host) else null
        return Section(
            State.RECOMMENDED,
            listOf(
                Finding(
                    Doctor.Token.REPLAY_MEASURED.token, Severity.NARROWS,
                    "$heading: ${a.settings.joinToString(" + ")} together missed ${a.missedText()} failures the commits caused " +
                        "and ran ${a.runText()}, against the default's ${default.runText()}",
                    details = listOfNotNull(settings["statement"] as? String),
                    source = Doctor.Source.REPLAY,
                ),
            ),
            recommended = recommended,
            questions = questions + listOfNotNull(rowB),
        )
    }


    /** Optimistic mode, never combined and never recommended outright: asked when it ran fewer tests than the default. */
    private fun optimisticQuestion(rows: List<Row>, default: Row, host: Doctor.Host): List<Question> {
        val optimistic = rows.firstOrNull { it.name == SettingsCatalog.OPTIMISTIC } ?: return emptyList()
        val ran = optimistic.testsRun ?: return emptyList()
        val byDefault = default.testsRun ?: return emptyList()
        if (optimistic.atRisk == 0L || byDefault <= 0 || ran >= byDefault) return emptyList()
        val fewer = percent(1 - ran / byDefault)
        val entry = entry(SettingsCatalog.OPTIMISTIC) ?: return emptyList()
        return listOf(
            Question(
                Doctor.Token.REPLAY_OPTIMISTIC.token,
                "would you accept ${optimistic.missed} missed of ${optimistic.atRisk} failures for $fewer fewer tests? " +
                    "Optimistic mode ${entry.cost}",
                yes = listOfNotNull(line(SettingsCatalog.OPTIMISTIC, host)),
                no = emptyList(),
            ),
        )
    }

    /** Row B: row A's settings with a recording-time one, whose cost is a longer recording. */
    private fun rowBQuestion(a: Row, b: Row, host: Doctor.Host): Question? {
        val added = b.settings.filter { it !in a.settings }
        val lines = added.map { line(it, host) ?: return null }
        val fewer = if (a.testsRun != null && b.testsRun != null) (a.testsRun - b.testsRun).roundToLong() else null
        val costs = added.joinToString("; ") { "$it narrows: ${entry(it)?.cost}" }
        return Question(
            Doctor.Token.REPLAY_RECORDING.token,
            "row B adds ${added.joinToString(" + ")}: ${fewer?.let { "a median $it fewer tests per commit" } ?: "its tests run were not judged"}, " +
                "recording at ${b.recordingCost ?: "an unmeasured cost"}; its map was recorded once, so its misses are a lower bound. " +
                "$costs. Does your recording job afford it?",
            yes = lines,
            no = emptyList(),
        )
    }

    /** Without a table: which settings a replay would decide for this build, what it costs, and the command. */
    private fun withoutTable(found: String, catalog: List<SettingsCatalog.ReplaySetting>?, defaultOutput: Boolean, host: Doctor.Host): Section {
        if (catalog == null) {
            return Section(
                State.NO_TABLE,
                listOf(
                    Finding(Doctor.Token.REPLAY_NONE.token, Severity.INFO, found, remedy = command(host), source = Doctor.Source.REPLAY),
                    Doctor.notChecked("Which settings a replay would decide", "the build's projects could not be read", Doctor.Source.REPLAY),
                ),
            )
        }
        // A closing setting's row tells what closing a gap costs, which `--gap-history` reads: no setting to decide.
        val listed = catalog.filter { it.replay != SettingsCatalog.Replay.CLOSING }
        val judged = listed.filter { it.judged }
        val recordings = judged.count { it.replay == SettingsCatalog.Replay.RECORDING }
        val cost = "the last $DEFAULT_COMMITS commits: ${DEFAULT_COMMITS + 1} full runs plus re-runs, and " +
            "$recordings recording${if (recordings == 1) "" else "s"}; it prints its own estimate after the first full run"
        return Section(
            State.NO_TABLE,
            listOf(
                Finding(
                    Doctor.Token.REPLAY_NONE.token, Severity.INFO,
                    "$found; a replay would decide ${judged.joinToString(", ") { it.name }.ifEmpty { "no setting" }} for this build",
                    remedy = "${command(host)}  ($cost)",
                    details = listed.filter { !it.judged }.map { "${it.name}: ${it.reason}" } +
                        listOfNotNull(
                            if (!defaultOutput) null
                            else if (host == Doctor.Host.MAVEN) "the replay writes to target/yoriwake-replay, which mvn clean deletes"
                            else "the replay writes to build/yoriwake-replay, which clean deletes",
                        ),
                    source = Doctor.Source.REPLAY,
                ),
            ),
        )
    }

    /** The catalog lines `yoriwakeReplay` passes on, back as settings. */
    fun catalog(lines: List<String>): List<SettingsCatalog.ReplaySetting> = lines.mapNotNull { line ->
        val fields = line.split('\t')
        if (fields.size < 4) return@mapNotNull null
        SettingsCatalog.ReplaySetting(
            fields[0], SettingsCatalog.Replay.valueOf(fields[1].uppercase(Locale.ROOT)), fields[2] == "true", fields[3].ifEmpty { null },
        )
    }

    /**
     * A `--replay` asked for in this build that did not finish leaves no table of its own: one
     * written before [started] is not the answer to it, so the doctor names the stop and recommends
     * nothing from an older table. A replay [refused] before it started has nothing to resume.
     */
    fun unfinished(dir: File, started: Long, why: String, host: Doctor.Host = Doctor.Host.GRADLE, refused: Boolean = false): Section? {
        val file = File(dir, "replay.json")
        if (file.isFile && file.lastModified() >= started) return null
        return Section(
            State.NOT_CHECKED,
            listOf(
                Finding(
                    Doctor.Token.REPLAY_NONE.token, Severity.INFO, "the replay asked for did not finish: $why; nothing is recommended",
                    remedy = if (refused) null else "${command(host)} ${option(host, "resume")} ${option(host, "yes")}, with the same " +
                        "${option(host, "commits")}, continues a replay that stopped",
                    source = Doctor.Source.REPLAY,
                ),
            ),
        )
    }

    /** Refuses a `--commits` outside 1-[MAX_COMMITS], before the replay starts; null when it is in range. */
    fun refuseCommits(commits: String?, host: Doctor.Host = Doctor.Host.GRADLE): String? {
        if (commits == null) return null
        val n = commits.toIntOrNull()
        val all = if (host == Doctor.Host.MAVEN) "mvn yoriwake:replay -D${SettingNames.REPLAY}.all" else "yoriwakeReplay --all"
        return if (n == null || n < 1 || n > MAX_COMMITS) {
            "${option(host, "commits")} takes 1 to $MAX_COMMITS, not $commits; the replay did not start ($MAX_COMMITS is the doctor's limit; " +
                "$all replays the whole history)"
        } else null
    }

    /**
     * The replay section's lines; [wizard], the command that answers its questions and offers the
     * closing settings, follows the questions, or stands alone when only [closes] are offered. [ci] is
     * the build's CI configuration.
     */
    fun lines(section: Section, wizard: String?, closes: Boolean = false, ci: List<Doctor.CiFile>? = null): List<String> = buildList {
        add(HEADING)
        section.findings.forEach { f ->
            add("  ${f.sentence}")
            f.details.forEach { add("    $it") }
            f.remedy?.let { add("    -> $it") }
        }
        if (section.recommended.isNotEmpty()) {
            add("  $OPT_INS_HEADING")
            add("    $OPT_INS_LEAD")
            section.recommended.forEach { o ->
                add("    ${o.sentence}")
                o.line?.let { add("      if you accept that: $it") }
            }
        }
        if (section.questions.isNotEmpty()) {
            add("  $QUESTIONS_HEADING")
            section.questions.forEach { q ->
                add("    ${q.question}")
                add("      yes: ${q.yes.joinToString("; ").ifEmpty { "nothing to add" }}")
                add("      no: ${q.no.joinToString("; ").ifEmpty { "nothing to add" }}")
                if (q.yes.any { it in ISOLATED_LINES }) Doctor.nightlyIsolation(ci).forEach { add("      $it") }
            }
            wizard?.let { add("  To answer them one at a time: $it") }
        } else if (closes) {
            wizard?.let { add("  $CLOSES_WIZARD$it") }
        }
    }

    /**
     * The map root's `doctor.json` as one build writes it: the replay section once it is known, and
     * every task's and the build's closing settings, merged as each doctor task adds its own, so the
     * file is complete once the last one finished, whatever order they ran in. Rewritten whole, under
     * this object's lock, each time either changes once the section is known.
     *
     * A build that loads the plugin through several classloaders has one of these per copy, writing
     * the same file. Every copy of one build passes the same [build], so each keeps the closes the
     * others wrote; a file another build left is replaced. Each close carries the tasks that showed it
     * as `shownBy`, which a copy reads back rather than the detail that names them.
     */
    class RootFile(
        private val file: File,
        private val build: String = UUID.randomUUID().toString(),
        private val host: Doctor.Host = Doctor.Host.GRADLE,
    ) {
        private var section: Section? = null
        private var wizardNamed = false
        private val merged = LinkedHashMap<Triple<String?, String?, String?>, Finding>()

        /** Each close's details by the task that gave them, so that their order never follows which task ran first. */
        private val details = HashMap<Triple<String?, String?, String?>, SortedMap<String, List<String>>>()
        private val tasks = HashMap<Triple<String?, String?, String?>, MutableSet<String>>()
        private val histories = HashMap<Triple<String?, String?, String?>, DoctorHistory.History>()

        /** The closes collected so far, one per setting, gap and line, the tasks that showed each in its details. */
        val closes: List<Finding>
            @Synchronized get() = shown().map { it.first }

        private fun shown(): List<Pair<Finding, Set<String>>> = merged.map { (key, first) ->
            val by = tasks[key].orEmpty()
            val all = details[key].orEmpty().values.flatten().distinct() + listOfNotNull(shownBy(by))
            first.copy(details = all, history = histories[key] ?: first.history) to by
        }

        /** The closes collected so far, each with the tasks that showed it. */
        val shownCloses: List<Pair<Finding, Set<String>>>
            @Synchronized get() = shown()

        /** Sets [history] on the collected close [close] names; rewrites the file once the section is known. */
        @Synchronized
        fun history(close: Finding, history: DoctorHistory.History) {
            histories[Triple(close.setting, close.gap, close.line)] = history
            section?.let(::flush)
        }

        /**
         * Writes [section] with the closes collected so far, and answers whether the wizard is to be
         * named with it: when the section has questions or a close was collected. Then it is named
         * once, here.
         */
        @Synchronized
        fun write(section: Section): Boolean {
            this.section = section
            flush(section)
            val named = !wizardNamed && (section.questions.isNotEmpty() || merged.isNotEmpty())
            if (named) wizardNamed = true
            return named
        }

        /**
         * Adds [found], [task]'s closes or, with no task, the build's; rewrites the file once the
         * section is known. True when these are the first closes to arrive after the section was
         * written without naming the wizard, so the caller names it now.
         */
        @Synchronized
        fun add(task: String?, found: List<Finding>): Boolean {
            if (found.isEmpty()) return false
            found.forEach { merge(it, listOfNotNull(task), task.orEmpty()) }
            val written = section ?: return false
            flush(written)
            if (wizardNamed) return false
            wizardNamed = true
            return true
        }

        /** [from] places [f]'s details among the others: the task's path, or [ANOTHER_COPY]. */
        private fun merge(f: Finding, by: Collection<String>, from: String) {
            val key = Triple(f.setting, f.gap, f.line)
            merged.getOrPut(key) { f }
            details.getOrPut(key) { sortedMapOf() }.merge(from, f.details) { had, more -> (had + more).distinct() }
            if (by.isNotEmpty()) tasks.getOrPut(key) { sortedSetOf() } += by
        }

        /**
         * Writes the file under a lock every copy of the plugin in this JVM shares (an interned
         * string, since each copy has its own classes), first taking in what another copy of this
         * [build] wrote.
         */
        private fun flush(section: Section) = synchronized(key(file).intern()) {
            val property = key(file)
            if (System.getProperty(property) == build) read(file).forEach { (f, by) -> merge(f, by, ANOTHER_COPY) }
            System.setProperty(property, build)
            write(file, section, shown(), host)
        }

        companion object {
            /** The system property that names the build that last wrote a root file, by the file's path. */
            private const val PROPERTY = "yoriwake.doctor.rootFile:"

            private const val SHOWN_BY = "shown by "

            /** Sorts after every task path: what the file holds adds only details no task of this copy gave. */
            private const val ANOTHER_COPY = "\uFFFF"

            /** The mark the builds now running in this JVM write a file under, and how many hold it, by the file's path. */
            private const val MARK = "yoriwake.doctor.rootFile.mark:"
            private const val HOLDERS = "yoriwake.doctor.rootFile.holders:"

            private fun shownBy(by: Collection<String>) = by.takeIf { it.isNotEmpty() }?.joinToString(", ", SHOWN_BY)

            /** One key per file however its path is spelled, as two copies may reach the map root differently. */
            private fun path(file: File) = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

            private fun key(file: File) = PROPERTY + path(file)

            /**
             * A hold on the mark the builds now writing [file] share, for a host that cannot name its
             * build otherwise (Gradle): a new mark when no build holds one, else theirs, so a build
             * nested in another (a `GradleBuild` task) shares the outer one's. Two unrelated builds
             * running at once in one JVM on one map root (in-process test builds of one fixture) share
             * it too, and merge each other's closes.
             */
            fun join(file: File): Hold {
                val path = path(file)
                val marks = MARK + path
                val holders = HOLDERS + path
                return synchronized((PROPERTY + path).intern()) {
                    val count = System.getProperty(holders)?.toIntOrNull() ?: 0
                    val mark = System.getProperty(marks)?.takeIf { count > 0 } ?: UUID.randomUUID().toString()
                    System.setProperty(marks, mark)
                    System.setProperty(holders, (count + 1).toString())
                    Hold(mark, path)
                }
            }

            /**
             * The closes [file] holds, each with the tasks that showed it; a close
             * this copy cannot read (another release's, or edited by hand) is left out alone.
             */
            private fun read(file: File): List<Pair<Finding, List<String>>> {
                val root = runCatching { Json.parse(file.readText()) as? Map<*, *> }.getOrNull() ?: return emptyList()
                return (root["closes"] as? List<*>).orEmpty().mapNotNull { item -> runCatching { close(item as Map<*, *>) }.getOrNull() }
            }

            private fun close(m: Map<*, *>): Pair<Finding, List<String>> {
                val details = (m["details"] as List<*>).map { it as String }
                val by = (m["shownBy"] as? List<*>).orEmpty().map { it as String }
                val rendered = shownBy(by)
                return Finding(
                    token = m["token"] as String,
                    severity = Severity.entries.first { it.token == m["severity"] },
                    sentence = m["sentence"] as String,
                    remedy = m["remedy"] as String?,
                    source = Doctor.Source.entries.first { it.token == m["source"] },
                    details = if (rendered != null && details.lastOrNull() == rendered) details.dropLast(1) else details,
                    line = m["line"] as String?,
                    setting = m["setting"] as String?,
                    gap = m["gap"] as String?,
                ) to by
            }
        }

        /**
         * One build's hold on a root file's [mark], from [join]. [leave] ends it, once however often
         * it is called; once no build holds the mark it is forgotten, so the next build replaces the
         * file. Kept by the path [join] used, which the file's creation may change the spelling of.
         */
        class Hold internal constructor(val mark: String, private val path: String) {
            private val left = AtomicBoolean()

            fun leave() {
                if (left.getAndSet(true)) return
                val property = PROPERTY + path
                val holders = HOLDERS + path
                synchronized(property.intern()) {
                    val count = (System.getProperty(holders)?.toIntOrNull() ?: 0) - 1
                    if (count > 0) {
                        System.setProperty(holders, count.toString())
                    } else {
                        System.clearProperty(holders)
                        System.clearProperty(MARK + path)
                        System.clearProperty(property)
                    }
                }
            }
        }
    }

    /** Writes the section and [closes], each with the tasks that showed it, as the root `doctor.json`, which the wizard reads. */
    fun write(
        file: File,
        section: Section,
        closes: List<Pair<Finding, Collection<String>>> = emptyList(),
        host: Doctor.Host = Doctor.Host.GRADLE,
    ) {
        val covers = Doctor.strictCovers(closes.map { it.first })
        fun array(items: List<String>) = if (items.isEmpty()) "[]" else items.joinToString(",\n      ", "[\n      ", "\n    ]")
        val text = buildString {
            append("{\n")
            append("  \"version\": ").append(Doctor.PAYLOAD_VERSION).append(",\n")
            append("  \"replay\": {\n")
            append("    \"state\": ").append(Json.string(section.state.token)).append(",\n")
            append("    \"findings\": ").append(array(section.findings.map(::json))).append(",\n")
            append("    \"recommended\": ").append(array(section.recommended.map(::json))).append(",\n")
            append("    \"questions\": ").append(
                array(
                    section.questions.map { q ->
                        "{\"token\": ${Json.string(q.token)}, \"question\": ${Json.string(q.question)}, " +
                            "\"yes\": ${Json.strings(q.yes)}, \"no\": ${Json.strings(q.no)}}"
                    },
                ),
            ).append("\n")
            append("  },\n")
            append("  \"closes\": ").append(
                if (closes.isEmpty()) "[]" else closes.joinToString(",\n    ", "[\n    ", "\n  ]") { (f, by) -> json(f, by) },
            ).append(",\n")
            append("  \"strict\": ").append(
                if (covers.isEmpty()) "null"
                else "{\"line\": ${Json.string(Doctor.strictLine(host))}, \"place\": ${Json.string(Doctor.strictPlace(host))}, " +
                    "\"covers\": ${Json.strings(covers)}" +
                    (DoctorHistory.strictLine(closes.map { it.first })?.let { ", \"history\": ${Json.string(it)}" } ?: "") + "}",
            ).append(",\n")
            // Added as the build ends, once every task was looked at (SettingsTable.addTo).
            append("  $NO_TABLE_YET\n")
            append("}\n")
        }
        file.parentFile.mkdirs()
        writeAtomically(file, text)
    }
}
