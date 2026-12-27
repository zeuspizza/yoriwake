package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.bytecode.TestHolders
import io.github.zeuspizza.yoriwake.gradle.capture.IsolatedPick
import java.io.File
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import org.gradle.api.file.FileTree
import org.gradle.api.file.FileTreeElement
import org.gradle.api.internal.tasks.testing.JvmTestExecutionSpec
import org.gradle.api.internal.tasks.testing.TestCompleteEvent
import org.gradle.api.internal.tasks.testing.TestDescriptorInternal
import org.gradle.api.internal.tasks.testing.TestExecuter
import org.gradle.api.internal.tasks.testing.TestResultProcessor
import org.gradle.api.internal.tasks.testing.TestStartEvent
import org.gradle.api.logging.Logger
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestResult
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.initialization.BuildCancellationToken
import org.gradle.internal.service.ServiceRegistry
import org.gradle.util.GradleVersion

/** The rounds around Gradle's executer, given that and whether the build was cancelled. */
private typealias Around = (TestExecuter<JvmTestExecutionSpec>, () -> Boolean) -> TwoRounds

/** How a round starts its test JVMs. */
internal class Jvms(val forkEvery: Long, val atOnce: Int)

/**
 * Runs a recording's test task in two rounds of Gradle's own executer: first the class files that need no
 * JVM of their own, in JVMs as the build set them, then each of the others in a JVM of its own.
 * - An isolated recording: the first round is the class files that hold no test. With `forkEvery = 1`
 *   alone, Gradle starts a JVM for every class file, a helper or a nested one included.
 * - A budgeted one: the second round is the classes the budget picked.
 *
 * Every class file is handed over once, whatever [ownJvm] says of it: one wrongly taken for a helper
 * runs its tests in the first round.
 *
 * Gradle's executer is not public API. This is set only on the versions in [TESTED].
 */
internal class TwoRounds(
    private val gradles: TestExecuter<JvmTestExecutionSpec>,
    /** The paths, below their class directories, of the class files that get a JVM of their own. */
    private val ownJvm: (JvmTestExecutionSpec) -> Set<String>,
    /** The JVMs of the first round and of a test retry's; null for those the task is set to. */
    private val rest: Jvms?,
    /** The second round's; null for those the task is set to. */
    private val alone: Jvms?,
    /** Whether directories of test definitions, which `forkEvery` counts as a test class each, are in the second round. */
    private val definitionsAlone: Boolean,
    private val cancelled: () -> Boolean,
    private val logger: Logger,
    /** What this run does where the classes cannot be split, for its line. */
    private val undivided: String = "a test JVM for every class file, as the classes without a test could not be told apart",
    /** Told how many seconds the second round took, once it ended, or null when the classes could not be split. */
    private val tookAlone: (Double?) -> Unit = {},
) : TestExecuter<JvmTestExecutionSpec> {

    @Volatile
    private var stopped = false
    private var executed = false

    override fun stopNow() {
        stopped = true
        gradles.stopNow()
    }

    override fun execute(spec: JvmTestExecutionSpec, processor: TestResultProcessor) {
        stopped = false
        if (executed) return gradles.execute(retrying(spec), processor)
        executed = true
        val (rounds, receiver) = try {
            roundsOf(spec) to shielded(processor)
        } catch (e: Exception) {
            return asBefore(spec, processor, e)
        } catch (e: LinkageError) {
            return asBefore(spec, processor, e)
        }
        // Gradle's executer takes a stop only once a round has begun: one that came before is repeated.
        val events = JoinedEvents(receiver) { if (stopped) gradles.stopNow() }
        var failure: Throwable? = null
        try {
            for ((index, round) in rounds.withIndex()) {
                if (index > 0 && (stopped || cancelled())) break
                val began = System.nanoTime()
                try {
                    gradles.execute(round, events.processor)
                } catch (e: Throwable) {
                    // Gradle 8 throws when a test JVM crashes, after the other classes ran: so do the next round's.
                    failure?.addSuppressed(e) ?: run { failure = e }
                }
                if (index > 0) tookAlone((System.nanoTime() - began) / 1e9)
            }
        } finally {
            events.end()
        }
        failure?.let { throw it }
    }

    /**
     * What a test retry calls again with, in JVMs as the build set them. It hands over every class file and
     * says in its test framework alone which tests to repeat, so a JVM for each would mostly run none.
     */
    private fun retrying(spec: JvmTestExecutionSpec): JvmTestExecutionSpec {
        val jvms = rest ?: return spec
        return runCatching { copy(spec, spec.candidateClassFiles, directories = true, jvms) }.getOrElse {
            logger.info("[yoriwake] ${spec.path}: a test retry starts a test JVM for every class file ($it)")
            spec
        }
    }

    private fun asBefore(spec: JvmTestExecutionSpec, processor: TestResultProcessor, why: Throwable) {
        logger.info("[yoriwake] ${spec.path}: $undivided ($why)")
        tookAlone(null)
        gradles.execute(spec, processor)
    }

    private fun roundsOf(spec: JvmTestExecutionSpec): List<JvmTestExecutionSpec> {
        val own = ownJvm(spec)
        val files = spec.candidateClassFiles
        // "Not in the other round", so that no class file can be in neither.
        val rest = files.matching { it.exclude(Spec<FileTreeElement> { e -> !e.isDirectory && e.relativePath.pathString in own }) }
        val alone = files.matching { it.include(Spec<FileTreeElement> { e -> e.isDirectory || e.relativePath.pathString in own }) }
        return listOf(
            copy(spec, rest, directories = !definitionsAlone, this.rest),
            copy(spec, alone, directories = definitionsAlone, this.alone),
        )
    }

    private fun copy(spec: JvmTestExecutionSpec, files: FileTree, directories: Boolean, jvms: Jvms?) =
        copy(spec, files, directories, jvms?.forkEvery ?: spec.forkEvery, jvms?.atOnce ?: spec.maxParallelForks)

    companion object {

        /** The Gradle versions, by major and minor, on which a recording in two rounds was compared with one in JVMs per class file. */
        private val TESTED = setOf("8.14", "9.0", "9.1", "9.2", "9.3", "9.4", "9.5", "9.6", "9.7", "9.8", "9.9")

        private const val GRADLES_EXECUTER = "org.gradle.api.internal.tasks.testing.detection.DefaultTestExecuter"
        private const val ABSTRACT_TASK = "org.gradle.api.internal.AbstractTask"
        private const val RETRY_PROCESSOR = "org.gradle.testretry.internal.executer.RetryTestResultProcessor"
        private const val RETRY_SHIELD = "org.gradle.api.internal.tasks.testing.results.TestRetryShieldingTestResultProcessor"

        /** Whether [version] is a release of a [TESTED] line; a snapshot, milestone or candidate is not. */
        internal fun tested(version: String): Boolean =
            Regex("""(\d+\.\d+)(\.\d+)?""").matchEntire(version)?.let { it.groupValues[1] in TESTED } == true

        /**
         * Sets the two rounds on [test], which is about to execute with `forkEvery = 1`. [restForkEvery]
         * and [restForks] are the build's own values. Returns null, or why the task is left as it is.
         */
        fun install(
            test: Test, restForkEvery: Long, restForks: Int, mapDir: File, gradleVersion: String = GradleVersion.current().version,
        ): String? {
            // Any other framework is handed only the classes Gradle takes for tests.
            if (test.options !is JUnitPlatformOptions) return "it does not run on the JUnit Platform"
            if (restForkEvery == 1L) return "the build itself asks for forkEvery = 1"
            return install(test, gradleVersion) { inner, cancelled ->
                TwoRounds(
                    inner, { ownJvm(it, mapDir, test.logger) }, rest = Jvms(restForkEvery, restForks), alone = null, definitionsAlone = true,
                    cancelled, test.logger,
                )
            }
        }

        /**
         * Sets the two rounds on [test], which is about to execute, to run each of [picked] class files (paths
         * below their class directories) in a JVM of its own, [atOnce] at a time, and the rest as the build set
         * it. [took] is told how many seconds the picked ones took, or null if they ran like the rest after all. Returns null, or why the task is left as it is.
         */
        fun installPicked(
            test: Test, picked: Set<String>, atOnce: Int, gradleVersion: String = GradleVersion.current().version, took: (Double?) -> Unit,
        ): String? {
            // Set for the time the task takes without them, which its companion gets once more.
            // The picked classes come last, so a stop would always leave them out, also where the build passes
            // all the same: it ignores failures, or a retry passes the failed test.
            if (test.failFast) return "it stops at its first failure"
            if (test.timeout.isPresent) return "the build limits how long it may take"
            // JVMs at the same time would all listen on its one port.
            if (test.allJvmArgs.let { IsolatedPick.withoutDebugger(it).size < it.size }) return "a debugger is among its JVM arguments"
            return install(test, gradleVersion) { inner, cancelled ->
                TwoRounds(
                    inner, { spec -> picked.also { checkNoDebugger(spec) } }, rest = null, alone = Jvms(1, atOnce), definitionsAlone = false, cancelled, test.logger,
                    undivided = "every class in shared JVMs, as the picked ones could not be set apart", took,
                )
            }
        }

        /** Again, as the test JVMs are about to start: the build's own actions run after the one that set the rounds. */
        private fun checkNoDebugger(spec: JvmTestExecutionSpec) {
            val options = spec.javaForkOptions
            check(!options.debug && options.allJvmArgs.let { IsolatedPick.withoutDebugger(it).size == it.size }) { "a debugger is attached" }
        }

        private fun install(test: Test, gradleVersion: String, around: Around): String? {
            // Gradle then runs every class in one JVM, whatever is set, and each round would wait for a debugger.
            if (test.debug) return "Gradle runs every class in one JVM under --debug-jvm"
            if (!tested(gradleVersion)) return "this is not tested on Gradle $gradleVersion"
            return try {
                set(test, around)
            } catch (e: Exception) {
                "Gradle's test executer could not be read ($e)"
            } catch (e: LinkageError) {
                "Gradle's test executer could not be read ($e)"
            }
        }

        private fun set(test: Test, wrapped: Around): String? {
            val own = MethodHandles.privateLookupIn(Test::class.java, MethodHandles.lookup())
                .findSpecial(Test::class.java, "createTestExecuter", MethodType.methodType(TestExecuter::class.java), Test::class.java)
            val gradles = executer(own.invokeWithArguments(test))
            if (gradles.javaClass.name != GRADLES_EXECUTER) return "${gradles.javaClass.name} runs its tests"
            checkShape()
            val services = Class.forName(ABSTRACT_TASK, true, Test::class.java.classLoader).getDeclaredMethod("getServices")
                .apply { isAccessible = true }.invoke(test) as ServiceRegistry
            val token = services.get(BuildCancellationToken::class.java)
            val around = { inner: TestExecuter<JvmTestExecutionSpec> ->
                // A cancelled build ends a round as a crashed JVM does.
                wrapped(inner) { token.isCancellationRequested || Thread.currentThread().isInterrupted }
            }
            val setter = Test::class.java.getDeclaredMethod("setTestExecuter", TestExecuter::class.java).apply { isAccessible = true }
            // Kotlin Multiplatform's task puts its target into the test names by an executer around Gradle's
            // own class, and around no other. So ours goes around that one, unless it wraps ours as well.
            val asked = Test::class.java.getDeclaredMethod("createTestExecuter").apply { isAccessible = true }
            val outer = around(executer(asked.invoke(test)))
            setter.invoke(test, outer)
            if (asked.invoke(test) !== outer) setter.invoke(test, around(gradles))
            return null
        }

        @Suppress("UNCHECKED_CAST")
        private fun executer(value: Any?) = value as TestExecuter<JvmTestExecutionSpec>

        private fun ownJvm(spec: JvmTestExecutionSpec, mapDir: File, logger: Logger): Set<String> {
            val own = HashSet<String>()
            var all = 0
            TestHolders(spec.classpath + spec.modulePath, recordedClasses(mapDir)).use { holders ->
                spec.candidateClassFiles.visit { file ->
                    val path = file.relativePath.pathString
                    if (file.isDirectory || !path.endsWith(CLASS)) return@visit
                    all++
                    val name = path.removeSuffix(CLASS).replace('/', '.')
                    val bytes = runCatching { file.open().use { it.readBytes() } }.getOrNull()
                    if (bytes == null || holders.mayHoldTest(name, bytes)) own += path
                }
            }
            logger.info("[yoriwake] ${spec.path}: ${own.size} of $all class files may hold a test and get a test JVM each; the others share theirs")
            return own
        }

        /** Every class name in the test ids of the last map in [mapDir]; none without one. */
        private fun recordedClasses(mapDir: File): Set<String> {
            val positions = File(mapDir, AgentContract.POSITIONS_FILE).takeIf(File::isFile) ?: return emptySet()
            return positions.useLines { lines ->
                lines.flatMap { SEGMENT.findAll(it.substringAfterLast('\t')) }.mapTo(HashSet()) { it.groupValues[1] }
            }
        }

        /** Wider than a test's class: any segment that spells a class file's name keeps it out of the shared JVMs. */
        private val SEGMENT = Regex("""\[[a-z-]+:([^\[\]]+)]""")
        private const val CLASS = ".class"

        /** Fails before the task's executer is replaced where [copy] would fail later. */
        private fun checkShape() {
            constructor()
            isModule()
        }

        private fun definitionDirs(): Method? = JvmTestExecutionSpec::class.java.methods.find { it.name == "getCandidateTestDefinitionDirs" }

        private fun constructor() = (if (definitionDirs() == null) 13 else 14).let { count ->
            JvmTestExecutionSpec::class.java.constructors.single { it.parameterCount == count }
        }

        private fun isModule() = JvmTestExecutionSpec::class.java.getDeclaredField("testIsModule").apply { isAccessible = true }

        /** [spec] with other class files, `forkEvery` and forks, and its test definition [directories], where this Gradle has them, or none. */
        internal fun copy(spec: JvmTestExecutionSpec, files: FileTree, directories: Boolean, forkEvery: Long, forks: Int): JvmTestExecutionSpec {
            val arguments = listOf(spec.testFramework, spec.classpath, spec.modulePath, files, spec.isScanForTestClasses) +
                listOfNotNull(definitionDirs()?.let { if (directories) it.invoke(spec) else emptySet<File>() }) +
                listOf(
                    spec.testClassesDirs, spec.path, spec.identityPath, forkEvery, spec.javaForkOptions, forks,
                    spec.previousFailedTestClasses, isModule().getBoolean(spec),
                )
            return constructor().newInstance(*arguments.toTypedArray()) as JvmTestExecutionSpec
        }

        /**
         * Gradle keeps the "failures" of tests an assumption skipped from test-retry's processor, which it
         * knows by its class: ours would cover it.
         */
        private fun shielded(receiver: TestResultProcessor): TestResultProcessor {
            if (receiver.javaClass.canonicalName?.endsWith(RETRY_PROCESSOR) != true) return receiver
            val shield = Class.forName(RETRY_SHIELD, true, Test::class.java.classLoader).declaredConstructors.single()
            return shield.apply { isAccessible = true }.newInstance(receiver) as TestResultProcessor
        }
    }
}

/**
 * Passes the events of several rounds on to [receiver] as one run's: one start of the root suite and
 * one end. Gradle fails the task on the root's end alone, so [end] has to be called however the rounds end.
 */
internal class JoinedEvents(private val receiver: TestResultProcessor, private val onRoundStart: () -> Unit) : InvocationHandler {

    // A proxy, since later versions of Gradle have more methods than the one compiled against.
    val processor = Proxy.newProxyInstance(
        TestResultProcessor::class.java.classLoader, arrayOf(TestResultProcessor::class.java), this,
    ) as TestResultProcessor

    @Volatile
    private var root: Any? = null

    @Volatile
    private var held: TestCompleteEvent? = null

    override fun invoke(proxy: Any, method: Method, args: Array<Any?>?): Any? {
        val arguments: Array<out Any?> = args.orEmpty()
        if (method.declaringClass == Any::class.java) return method.invoke(this, *arguments)
        if (method.name == "started" && (arguments[1] as TestStartEvent).parentId == null) {
            val first = root == null
            root = (arguments[0] as TestDescriptorInternal).id
            if (first) pass(method, arguments)
            onRoundStart()
            return null
        }
        if (method.name == "completed" && arguments[0] == root) {
            val event = arguments[1] as TestCompleteEvent
            held = if (held?.resultType == TestResult.ResultType.FAILURE) TestCompleteEvent(event.endTime, TestResult.ResultType.FAILURE) else event
            return null
        }
        return pass(method, arguments)
    }

    private fun pass(method: Method, arguments: Array<out Any?>): Any? = try {
        method.invoke(receiver, *arguments)
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    /** The one end of the root suite, if it started. */
    fun end() {
        root?.let { receiver.completed(it, held ?: TestCompleteEvent(System.currentTimeMillis())) }
    }
}
