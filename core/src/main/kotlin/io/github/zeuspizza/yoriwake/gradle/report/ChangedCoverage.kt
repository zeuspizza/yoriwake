package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.bytecode.LeftByException
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.LineTable
import io.github.zeuspizza.yoriwake.gradle.capture.LineTable.Entered
import io.github.zeuspizza.yoriwake.gradle.capture.MapProvenance
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.report.RecordedCode.ClassState
import io.github.zeuspizza.yoriwake.gradle.report.RecordedCode.Reason
import java.io.File
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode

/**
 * Which lines a change added that no recorded test executes, and which recorded tests execute each
 * class it touches. Reads the maps, git and the compiled classes; it runs no test, and no run reads
 * what it writes. A line the maps cannot answer for is said to be that, never to be unexecuted.
 */
internal object ChangedCoverage {

    /** What is known of a line, the strongest first: a line several classes or test tasks speak for has the first that one of them says. */
    enum class State(val token: String, val negative: Boolean = false) {
        EXECUTED("executed"),
        UNJUDGED("unjudged"),
        NOT_EXECUTED("not-executed", negative = true),
        METHOD_NOT_ENTERED("method-not-entered", negative = true),
        CLASS_NOT_EXECUTED("class-not-executed", negative = true),
    }

    /** [atHead]: the recording ran these very bytes, at the checked-out commit. */
    data class Claim(val state: State, val reason: Reason? = null, val atHead: Boolean = false)

    /**
     * A module of the build. [sourceDirs] and [testDirs] are relative to the root; [testDirs] hold what
     * some test task runs as tests. Where the build tool does not say ([byLayout]), a directory below
     * `src` whose name holds "test" does. [threshold] is the module's `maxUncoveredChangedLines`.
     */
    class Module(
        val name: String, val dir: String, val buildDir: String, val sourceDirs: List<String>, val testDirs: List<String>,
        val byLayout: Boolean, val threshold: Int?,
    ) : java.io.Serializable

    /**
     * A test task and where its map is; null for one yoriwake does not watch, whose tests are recorded
     * nowhere.
     */
    class TestTask(val name: String, val mapDir: File?)

    class Build(
        val rootDir: File,
        /** The revision to compare with, null for the default base. */
        val base: String?,
        val modules: List<Module>,
        val testTasks: List<TestTask>,
        /** The compiled classes of the build, as the test tasks see them. */
        val classes: TaskArtifacts,
        /** The directories whose untracked files are no change. */
        val buildOutput: Collection<String>,
        val reachingCap: Int = REACHING_CAP,
        /** Whether whoever asked named [testTasks], and so answers for the tests that are not among them. */
        val chosen: Boolean = false,
        /** The digests of the trusted-map list by map directory name; null when no list was passed, and every map is then taken. */
        val trusted: Map<String, String>? = null,
    )

    /** One changed class: the recorded tests that execute it, by test task. */
    class Reaching(val className: String, val tasks: List<TaskTests>)

    /** [ids] are the first of [count], [changed] those among them whose source the change touches. */
    class TaskTests(val task: String, val commit: String, val count: Int, val ids: List<String>, val changed: Map<String, String>)

    /** One changed file: its lines with code by what is known of them, or why it has none to show. */
    class FileReport(
        val path: String, val claims: Map<Claim, Set<Int>>, val methods: Map<Claim, Set<String>>, val reaching: List<Reaching>,
        /** Set where no compiled class of the file with line numbers was found, so which of its lines hold code is unknown. */
        val unread: Boolean = false,
    )

    class ModuleReport(val name: String, val files: List<FileReport>, val threshold: Int?) {
        fun count(matches: (Claim) -> Boolean): Int = files.sumOf { file -> file.claims.filterKeys(matches).values.sumOf { it.size } }

        val lines: Int get() = count { true }

        /** What the gate counts: lines the recording at this very commit shows no test executes. */
        val counted: Int get() = count { it.state.negative && it.atHead }

        /** The verdict, null where the module sets no threshold. It never fails for what could not be judged. */
        fun gate(status: Status): Gate? = threshold?.let { limit ->
            when {
                status != Status.JUDGED -> Gate.NOT_EVALUATED
                counted > limit -> Gate.FAILED
                lines == 0 && files.none { it.unread } -> Gate.PASSED
                count { it.atHead } == 0 -> Gate.NOT_EVALUATED
                else -> Gate.PASSED
            }
        }
    }

    enum class Gate(val token: String) { PASSED("passed"), FAILED("failed"), NOT_EVALUATED("not-evaluated") }

    enum class Status(val token: String) { JUDGED("judged"), NOT_JUDGED("not-judged"), FAILED("failed") }

    class Report(
        val status: Status,
        /** Why nothing was judged, in words. */
        val reason: String?,
        val head: String?,
        val base: String?,
        val tasks: List<RecordedCode>,
        val modules: List<ModuleReport>,
        /** Test sources the change adds, which no map knows. */
        val addedTests: List<String>,
        val cap: Int,
    )

    const val REACHING_CAP = 20

    private val SOURCE = Regex(""".*\.(java|kt|groovy|scala)$""")
    private val NO_CLASS = setOf("package-info.java", "module-info.java")

    /** How many recorded tests to list, as [given]; null when that is no count. */
    fun capOf(given: String?): Int? = if (given == null) REACHING_CAP else given.trim().toIntOrNull()?.takeIf { it >= 1 }

    fun of(build: Build): Report = try {
        compute(build)
    } catch (failure: Exception) {
        unanswered(build, Status.FAILED, failure.message ?: failure.toString())
    }

    /** A report with no answer, whose modules keep their thresholds for the gate to say so. */
    fun unanswered(build: Build, status: Status, reason: String, head: String? = null, tasks: List<RecordedCode> = emptyList(), base: String? = null) =
        Report(status, reason, head, base, tasks, build.modules.filter { it.threshold != null }.map { ModuleReport(it.name, emptyList(), it.threshold) }, emptyList(), build.reachingCap)

    private fun compute(build: Build): Report {
        val git = ChangeDetection.directRunner(build.rootDir)
        val head = ChangeDetection.head(git) ?: return unanswered(build, Status.NOT_JUDGED, "git could not name the checked-out commit")
        val ref = build.base ?: ChangeDetection.defaultBase(git)?.ref
            ?: return unanswered(build, Status.NOT_JUDGED, "there is no branch to compare with; name one with yoriwake.base", head)
        val change = ChangedLines.since(build.rootDir, ref, build.buildOutput)
            ?: return unanswered(build, Status.NOT_JUDGED, "git could not compare with $ref; a shallow clone may not hold the merge base", head)
        val places = Places(build.modules)
        val tasks = read(build, places, git, head)
        if (tasks.isEmpty()) return unanswered(build, Status.NOT_JUDGED, "the build has no test task to judge by", head, tasks, change.base)
        if (tasks.all { it.problem != null }) {
            return unanswered(build, Status.NOT_JUDGED, tasks.first().problem!!.text.let { if (tasks.size == 1) it.replaceFirst("a test task", tasks.single().task) else it }, head, tasks, change.base)
        }
        val changedTests = change.lines.keys.filter(places::isTest).associateWith { "edited" } + change.deleted.filter(places::isTest).associateWith { "deleted" }
        val testNames = changedTests.filterKeys { it !in change.added }.mapNotNull { (path, kind) -> places.className(build.rootDir, path)?.let { it to kind } }.toMap()
        val modules = change.lines.filterKeys(places::isProduction).entries.groupBy { places.module(it.key)!! }.map { (module, files) ->
            ModuleReport(module.name, files.sortedBy { it.key }.map { (path, lines) -> judge(build, module, path, lines, tasks, testNames) }, module.threshold)
        }
        val untouched = build.modules.filter { it.threshold != null && modules.none { report -> report.name == it.name } }
            .map { ModuleReport(it.name, emptyList(), it.threshold) }
        return Report(
            Status.JUDGED, null, head, change.base, tasks, (modules + untouched).sortedBy { it.name },
            change.added.filter(places::isTest).sorted(), build.reachingCap,
        )
    }

    private fun read(build: Build, places: Places, git: ChangeDetection.Runner, head: String): List<RecordedCode> {
        val listed by lazy { WorkingTree.listing(build.rootDir, build.buildOutput) }
        val changedSince = HashMap<String, Boolean>()
        return build.testTasks.map { task ->
            if (task.mapDir == null) return@map RecordedCode(task.name, null, false, Reason.NO_MAP, emptyMap(), null, false)
            RecordedCode.read(
                task.name, task.mapDir, chosen = build.chosen,
                vouchedFor = build.trusted.let { list ->
                    list == null || MapProvenance.verify(task.mapDir, list[task.mapDir.name]).refusal == null || MapProvenance.isRecordedHere(build.rootDir, task.mapDir)
                },
                atHead = { commit ->
                    commit == head && (WorkingTree.driftOver(build.rootDir, task.mapDir, listed) as? WorkingTree.Drift.Moved)?.paths?.none(places::isSource) == true
                },
                testsChangedSince = { commit ->
                    changedSince.getOrPut(commit) {
                        ChangeDetection.changedPaths(git, build.rootDir, commit, build.buildOutput)?.any(places::isTest) ?: true
                    }
                },
            )
        }
    }

    private fun judge(
        build: Build, module: Module, path: String, changed: Set<Int>?, tasks: List<RecordedCode>, changedTests: Map<String, String>,
    ): FileReport {
        val classes = classesOf(build, module, path)
        // Without line numbers nothing says which of the lines are in it.
        if (classes.isNullOrEmpty() || classes.mapNotNull { LineTable.analyze(it.second, it.first) }.let { all -> all.isNotEmpty() && all.all { it.firstLine < 0 } }) return FileReport(path, emptyMap(), emptyMap(), emptyList(), unread = true)
        val claims = sortedMapOf<Int, MutableList<Pair<Claim, String>>>()
        val inline = inlineOf(classes)
        for ((name, bytes) in classes) {
            val shape = LineTable.analyze(bytes, name) ?: continue
            val head = Head(name, bytes, inline)
            for (method in shape.methods) {
                val key = method.name + method.desc
                for (line in method.firstLine..method.lastLine) {
                    if (changed != null && line !in changed || method.getLine(line).instructionCounter.totalCount == 0) continue
                    claims.getOrPut(line) { mutableListOf() } += judge(head, key, line, tasks) to method.name
                }
            }
        }
        val byClaim = LinkedHashMap<Claim, MutableSet<Int>>()
        val methods = LinkedHashMap<Claim, MutableSet<String>>()
        for ((line, said) in claims) {
            val claim = strongest(said.map { it.first })
            byClaim.getOrPut(claim) { sortedSetOf() } += line
            methods.getOrPut(claim) { sortedSetOf() } += said.filter { it.first.state == claim.state }.map { it.second }
        }
        val reaching = classes.map { it.first }.distinct().filter { changed == null || touches(it, classes, changed) }.sorted().map { name ->
            Reaching(name, tasks.mapNotNull { task -> testsOf(task, name, changedTests, build.reachingCap) })
        }.filter { it.tasks.isNotEmpty() }
        return FileReport(path, byClaim, methods, reaching)
    }

    /** Whether the change reaches [name]: one of its lines is among [changed], or none of its file's classes has one, as after an edit to a field or an annotation. */
    private fun touches(name: String, classes: List<Pair<String, ByteArray>>, changed: Set<Int>): Boolean {
        fun holds(bytes: ByteArray, of: String) = LineTable.analyze(bytes, of)?.let { shape -> changed.any { it in shape.firstLine..shape.lastLine } } == true
        return classes.any { it.first == name && holds(it.second, name) } || classes.none { holds(it.second, it.first) }
    }

    private fun testsOf(task: RecordedCode, name: String, changedTests: Map<String, String>, cap: Int): TaskTests? {
        val ids = task.testsOf(name).ifEmpty { return null }
        val shown = ids.take(cap)
        return TaskTests(
            task.task, task.commit ?: return null, ids.size, shown,
            shown.mapNotNull { id -> CoverageDecoder.ownersOf(id).firstNotNullOfOrNull { changedTests[it.substringBefore('$')] }?.let { id to it } }.toMap(),
        )
    }

    /** A class as it is compiled now. */
    private class Head(val name: String, private val bytes: ByteArray, private val inline: Set<String>) {
        val id = LineTable.idOf(bytes)

        private val left = HashMap<Set<Int>, Map<String, Set<Int>>>()

        /** Whether [line] of [method] may have run and been left by an exception, where a recording saw [ran] of the class. */
        fun mayHaveThrown(method: String, line: Int, ran: Set<Int>) = line in left.getOrPut(ran) { LeftByException.lines(bytes, ran) }[method].orEmpty()

        fun isInline(method: String) = name in inline || "$name.$method" in inline

        private val generated = generatedMethods(bytes)

        /** A lambda's method or another whose name the compiler counts out, so that no name of the recording stands for it. */
        fun isGenerated(method: String) = method in generated
    }

    private fun judge(head: Head, method: String, line: Int, tasks: List<RecordedCode>): Claim {
        val name = head.name
        val said = tasks.map { it.stateOf(name) to it }
        if (said.all { it.first == ClassState.Absent }) return Claim(State.UNJUDGED, Reason.NEW_SINCE_RECORDING)
        val claims = said.mapNotNull { (state, task) ->
            when (state) {
                is ClassState.Unknown -> Claim(State.UNJUDGED, state.reason)
                // Its tests cannot reach the class; that its map is of now still counts below.
                ClassState.Absent -> null
                ClassState.NotExecuted -> negative(
                    State.CLASS_NOT_EXECUTED, task, head, method, task.rowsOf(name).any { it is LineTable.Unexecuted && it.id == head.id },
                )
                ClassState.Executed -> executed(task, head, method, line)
            }
        }
        val claim = strongest(claims)
        return if (claim.state.negative) claim.copy(atHead = claim.atHead && tasks.all { it.atHead }) else claim
    }

    private fun executed(task: RecordedCode, head: Head, method: String, line: Int): Claim {
        val rows = task.rowsOf(head.name)
        val recorded = rows.filterIsInstance<LineTable.Executed>()
        val same = recorded.firstOrNull { it.id == head.id }
        if (same != null && line in same.lines) return Claim(State.EXECUTED, atHead = task.atHead)
        // Some tests ran it as other bytes, and what those ran of it is unknown.
        if (LineTable.Unread in rows || same == null && (task.atHead || rows.any { it is LineTable.Unexecuted && it.id == head.id })) {
            return Claim(State.UNJUDGED, Reason.CLASS_NOT_MATCHED)
        }
        if (same != null) {
            return if (head.mayHaveThrown(method, line, same.lines)) Claim(State.UNJUDGED, Reason.MAY_HAVE_THROWN)
            else negative(State.NOT_EXECUTED, task, head, method, sameBytes = true)
        }
        val entered = recorded.mapNotNull { it.methods[method] }.toSet()
        val known = recorded.all { method in it.methods }
        return when {
            head.isGenerated(method) -> Claim(State.UNJUDGED, Reason.GENERATED_METHOD)
            Entered.YES in entered -> Claim(State.UNJUDGED, Reason.METHOD_ENTERED)
            !known -> Claim(State.UNJUDGED, Reason.NEW_SINCE_RECORDING)
            Entered.MAYBE in entered -> Claim(State.UNJUDGED, Reason.MAY_HAVE_THROWN)
            else -> negative(State.METHOD_NOT_ENTERED, task, head, method, sameBytes = false)
        }
    }

    /** [state], unless something about the method or the map takes it back. */
    private fun negative(state: State, task: RecordedCode, head: Head, method: String, sameBytes: Boolean): Claim = when {
        head.isInline(method) -> Claim(State.UNJUDGED, Reason.INLINED)
        task.withheld != null -> Claim(State.UNJUDGED, task.withheld)
        // Recorded at this commit, yet not the class that is here now: another variant's, or not compiled again.
        task.atHead && !sameBytes -> Claim(State.UNJUDGED, Reason.CLASS_NOT_MATCHED)
        else -> Claim(state, atHead = task.atHead)
    }

    private fun strongest(claims: List<Claim>): Claim {
        val first = claims.minBy { it.state }
        val same = claims.filter { it.state == first.state }
        return when (first.state) {
            State.EXECUTED -> first.copy(atHead = same.any { it.atHead })
            State.UNJUDGED -> same.minBy { it.reason!! }
            else -> first.copy(atHead = claims.all { it.atHead })
        }
    }

    /** The compiled classes of the source file at [path]; null when none could be looked at. */
    private fun classesOf(build: Build, module: Module, path: String): List<Pair<String, ByteArray>>? {
        val packages = (if (path.endsWith(".scala")) ChangeDetection.scalaPackagesOf(build.rootDir, path) else ChangeDetection.packageOf(build.rootDir, path)?.let(::setOf))
            ?: return null
        val file = path.substringAfterLast('/')
        return packages.flatMap { each ->
            build.classes.classFilesCompiledFrom(module.buildDir, each, file) ?: return null
        }.distinctBy { it.first to LineTable.idOf(it.second) }
    }

    private fun generatedMethods(bytes: ByteArray): Set<String> = nodeOf(bytes).methods.filter { method ->
        !method.name.endsWith("\$default") && (method.access and Opcodes.ACC_SYNTHETIC != 0 || "lambda\$" in method.name || "\$lambda" in method.name)
    }.mapTo(HashSet()) { it.name + it.desc }

    private fun nodeOf(bytes: ByteArray) = ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_FRAMES) }

    /**
     * What of a source file's classes Kotlin copies to wherever it is called, so that the class it is
     * declared in is not what runs: `class.method(descriptor)` for an inline function and a lambda in one,
     * and the name of each class written in one. The compiler leaves a variable named for the function in
     * its own body. It leaves one in each caller too, named for what is called, not for the caller.
     */
    private fun inlineOf(classes: List<Pair<String, ByteArray>>): Set<String> {
        val nodes = classes.map { nodeOf(it.second) }
        val found = HashSet<String>()
        fun name(internal: String) = internal.replace('/', '.')
        for (node in nodes) {
            val functions = node.methods.filter { method ->
                // The compiler writes the name now whole, now without what it added to it for a value class or a file's part.
                val name = method.name.removeSuffix("\$default")
                val markers = setOf(name, name.substringBefore('-'), name.substringBefore('$')).map { "\$i\$f\$$it" }
                method.localVariables.orEmpty().any { it.name in markers }
            }
            functions.forEach { found += "${name(node.name)}.${it.name}${it.desc}" }
            val names = functions.map { it.name.removeSuffix("\$default") }
            node.methods.filter { method -> names.any { method.name.startsWith("$it\$lambda") } }.forEach { found += "${name(node.name)}.${it.name}${it.desc}" }
        }
        // Outward in: a class may be written in one that is itself written in such a function.
        repeat(nodes.size) {
            val more = nodes.filter { node ->
                name(node.name) !in found && (
                    node.outerClass != null && (name(node.outerClass) in found || "${name(node.outerClass)}.${node.outerMethod}${node.outerMethodDesc}" in found)
                    )
            }.ifEmpty { return found }
            more.forEach { found += name(it.name) }
        }
        return found
    }

    /** Which module a path belongs to, and whether its file is production code or a test's. */
    private class Places(modules: List<Module>) {
        private val byDir = modules.associateBy { it.dir }

        fun module(path: String): Module? =
            generateSequence(path.substringBeforeLast('/', "")) { if (it.isEmpty()) null else it.substringBeforeLast('/', "") }.firstNotNullOfOrNull(byDir::get)

        private fun under(path: String, dirs: List<String>) = dirs.any { path.startsWith("$it/") }

        private fun isCode(path: String) = SOURCE.matches(path) && path.substringAfterLast('/') !in NO_CLASS

        /** The source set a path below `src` names, for a module whose own the build tool does not say. */
        private fun sourceSet(module: Module, path: String): String? =
            path.removePrefix(if (module.dir.isEmpty()) "" else "${module.dir}/").takeIf { it.startsWith("src/") }?.split('/')?.getOrNull(1)

        private fun looksLikeTests(set: String) = (set == "it" || set.contains("test", ignoreCase = true)) && !set.contains("testFixtures", ignoreCase = true)

        /** Any file in a test source directory, resources too: what tells whether the tests changed. */
        fun isTest(path: String): Boolean {
            val module = module(path) ?: return false
            return under(path, module.testDirs) || module.byLayout && sourceSet(module, path)?.let(::looksLikeTests) == true
        }

        fun isProduction(path: String): Boolean {
            val module = module(path) ?: return false
            if (!isCode(path) || isTest(path)) return false
            return under(path, module.sourceDirs) || module.byLayout && sourceSet(module, path) != null
        }

        fun isSource(path: String): Boolean {
            val module = module(path) ?: return false
            return isTest(path) || under(path, module.sourceDirs) || module.byLayout && sourceSet(module, path) != null
        }

        /** The class a test source is named for: from its package, or for one no longer there its place below the source directory. */
        fun className(rootDir: File, path: String): String? {
            val simple = path.substringAfterLast('/').substringBeforeLast('.')
            ChangeDetection.packageOf(rootDir, path)?.let { return if (it.isEmpty()) simple else "$it.$simple" }
            val root = module(path)?.testDirs?.filter { path.startsWith("$it/") }?.maxByOrNull(String::length) ?: return null
            return path.removePrefix("$root/").substringBeforeLast('.').replace('/', '.')
        }
    }
}
