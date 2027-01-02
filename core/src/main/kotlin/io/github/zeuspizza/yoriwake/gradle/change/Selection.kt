package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.AbsenceCheck
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.gradle.bytecode.DigestScan
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.InlineScan
import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.facts.DirectorySpelling
import io.github.zeuspizza.yoriwake.gradle.facts.RealPaths
import io.github.zeuspizza.yoriwake.gradle.facts.modulesHolding
import io.github.zeuspizza.yoriwake.gradle.facts.modulesOnClasspath
import java.io.File

/**
 * What the daemon can establish about a change set, using the classpath and the compiled output.
 *
 * Nothing here may hold a reference to a `Task`: [ClasspathView] is the host-neutral view each
 * front end backs (on Gradle, from `ClasspathFacts`, which the configuration cache serialises).
 */

/** What the daemon could establish about a change set, for the rules that need bytecode. */
internal data class Established(
    /** Changed classes whose absence from the map means untested, as far as this side can tell. */
    val provable: Set<String>,
    /** Changed classes that are this task's own test classes, which discovery already runs. */
    val testClasses: Set<String>,
    /** Why each class the daemon could not vouch for was refused, for `yoriwakeExplain` to report. */
    val refusals: Map<String, String> = emptyMap(),
    /**
     * Of [testClasses], those that declare a test and that no other compiled class or resource
     * names, so their discovery-time loading opens no JVM-shared window.
     */
    val exemptTestClasses: Set<String> = emptySet(),
    /** Why each changed class of this task's test output is not among [testClasses]. */
    val testClassRefusals: Map<String, String> = emptyMap(),
    /**
     * Changed files of only `inline` functions ([ChangeDetection.Change.inlineOnly]) whose class no
     * test could have depended on unseen: it would have fired a probe had one executed it, the map
     * records no coverage of it, no capturing JVM touched it, and a loaded-class union that speaks
     * for it does not hold it. The classes that inlined one stand in for it; see [widenForInlining].
     */
    val inlinedAway: Set<String> = emptySet(),
    /** What [UnfoundClasses] made of the changed files with a class the capture did not hold. */
    val unfound: UnfoundClasses.Verdict = UnfoundClasses.Verdict.NONE,
    /** The check behind each of [refusals], for the test JVM to name when the class runs everything. */
    val refusedBy: Map<String, AbsenceCheck> = emptyMap(),
)

/** The check behind each refusal of these verdicts. */
private fun Map<String, AbsenceEvidence.Verdict>.refusedBy(): Map<String, AbsenceCheck> =
    filterValues { !it.provable }.mapValues { (_, verdict) -> verdict.check ?: AbsenceCheck.NOT_JUDGED }

internal fun establish(
    report: (String) -> Unit,
    mapDir: File,
    change: ChangeDetection.Change,
    facts: ClasspathView,
    /** The selecting run's build-script filter digest, or null when it runs unfiltered. */
    unionFilter: String? = null,
    /** The name a class was recorded under: a moved file's ([ChangeDetection.Change.movedFrom]) is the old file's. */
    recordedAs: (String) -> String = { it },
    /** Whether `editedTestClassStrict` is on: no edited test class is exempt. */
    editedTestClassStrict: Boolean = false,
    letterCase: LetterCase = LetterCase.of(facts.rootDir),
): Established {
    val artifacts = runCatching {
        TaskArtifacts(facts.classpathFiles(), facts.buildDirs.values, facts.testOutputFiles())
    }.getOrNull() ?: return Established(emptySet(), emptySet())

    // A task that runs builds in child JVMs is one the union cannot speak for; the reason belongs
    // to the task, not to any one class.
    val runner = artifacts.unobservedJvmRunner()
    var unfound = UnfoundClasses.Verdict.NONE
    val verdicts = if (runner != null) {
        report(
            "this task runs code in child JVMs the agent cannot observe ($runner is on " +
                "its classpath), so a class absent from the loaded-class union proves nothing " +
                "and every changed class the map does not mention still forces a full run"
        )
        change.classPrefixes.associateWith {
            AbsenceEvidence.Verdict.no(AbsenceCheck.UNOBSERVED_JVMS, "this task runs code in JVMs the agent cannot see")
        }
    } else {
        val absent = absenceVerdicts(report, mapDir, change.classPrefixes, artifacts)
        unfound = unfoundOf(absent, mapDir, artifacts, change, facts, unionFilter)
        AbsenceEvidence.unannotated(
            absent, artifacts::classesFor, { prefix -> artifacts.onlyInTestOutput(artifacts.classesFor(prefix)) }, unfound.newClasses,
        )
    }
    // Living in the test output is not enough: a constants-only fixture is discovered by nothing,
    // inlined into every test that reads it and never covered. So a test class must clear the same
    // recordability and resource gates as a main class; only the loaded-class union is waived.
    val inTestOutput = verdicts.filterKeys { prefix -> artifacts.onlyInTestOutput(artifacts.classesFor(prefix)) }
    val testClasses = inTestOutput.filterValues { it.provable }.keys
    // A test class JUnit alone instantiates can reach another test only through a lookup, a read
    // or an execution the agent sees. One that anything else names can be reached without any.
    val exemptTestClasses = if (editedTestClassStrict) mutableSetOf() else testClasses.filterTo(mutableSetOf()) { prefix ->
        val own = artifacts.classesFor(prefix)
        own?.firstOrNull { (name, _) -> name == prefix }?.let { (_, bytes) -> Recordability.declaresTestMethod(bytes) } == true &&
            !artifacts.namedOutsideItself(prefix)
    }
    // A test class discovery runs is judged by its own tests, so a new one is no absence at all;
    // any other class the capture did not hold forces unless no test could have found it.
    val unheld = unheldAtCapture(mapDir, verdicts.filterValues { it.provable }.keys - exemptTestClasses, artifacts, recordedAs, unfound)
    val gated = verdicts + unheld
    // The same gates with the Kotlin refusal waived, which only the inlining classes can answer for.
    val inlineOnly = change.inlineOnly.intersect(change.classPrefixes)
    val inlinedAway = if (inlineOnly.isEmpty() || artifacts.runsCodeInUnobservedJvms()) {
        emptySet()
    } else {
        val candidates = AbsenceEvidence.unannotated(
            absenceVerdicts({}, mapDir, inlineOnly, artifacts, inlinesAccountedFor = true),
            artifacts::classesFor,
            { prefix -> artifacts.onlyInTestOutput(artifacts.classesFor(prefix)) },
        )
            .filterValues { it.provable }.keys
            .let { it - unheldAtCapture(mapDir, it, artifacts, recordedAs).keys }
        if (candidates.isEmpty()) emptySet() else runCatching {
            val map = io.github.zeuspizza.yoriwake.agent.select.MapReader.read(mapDir, unionFilter).comparedIn(letterCase, change.classPrefixes)
            candidates.filterTo(sortedSetOf()) { prefix ->
                io.github.zeuspizza.yoriwake.agent.select.Selector.leftNoTrace(map, prefix, change.classPrefixes)
            }
        }.getOrDefault(emptySet())
    }
    return Established(
        provable = gated.filterValues { it.provable }.keys,
        testClasses = testClasses,
        exemptTestClasses = exemptTestClasses,
        testClassRefusals = (inTestOutput - testClasses).mapValues { (_, verdict) -> verdict.reason.orEmpty() },
        inlinedAway = inlinedAway,
        refusals = gated
            .filterValues { !it.provable }
            .mapValues { (_, verdict) -> verdict.reason.orEmpty() },
        unfound = unfound,
        refusedBy = gated.refusedBy(),
    )
}

/**
 * Why a class annotated in its class file only is not judged by its absence, by name and bytes, or null.
 * Asked once, after the widening, which judges every class refused before it again.
 * The test JVM knows who loaded the class or read its file. Left are the annotation processors and other
 * tools of the build: what they write on the class path is compared, so this asks that they saw the
 * same annotations as at the capture, and that no test read a file they could have written elsewhere.
 */
private fun classFileOnlyRule(
    mapDir: File,
    artifacts: TaskArtifacts,
    facts: ClasspathView,
    unionFilter: String?,
    recordedAs: (String) -> String,
): (String, ByteArray) -> String? {
    val recorded by lazy { CoverageDecoder.readAnnotationDigests(mapDir) }
    val buildCouldTell by lazy {
        UnfoundClasses.whatTheBuildCouldTell(mapDir, runCatching { MapReader.read(mapDir, unionFilter) }.getOrNull(), artifacts, facts)
    }
    /** A nested class of the source file of [name] that carried an annotation and is gone, or carries another now. */
    fun goneBeside(name: String): String? {
        val outer = name.substringBefore('$')
        // One whose annotations moved counts as gone.
        val now = artifacts.classesFor(outer).orEmpty().map { (nested, bytes) -> recordedAs(nested) to bytes }
            .filter { (nested, bytes) -> recorded?.get(nested) == Recordability.annotationDigest(bytes).value }.mapTo(HashSet()) { it.first }
        return recorded.orEmpty().entries.filter { it.key.startsWith(recordedAs(outer) + "$") && it.value != Recordability.NO_ANNOTATIONS }
            .map { it.key }.filterNot { it in now }.minOrNull()
    }
    return { name, bytes ->
        val before = recorded?.get(recordedAs(name))
        when {
            recorded == null -> "the map records no annotations to compare"
            before == null -> "the map was recorded without this class"
            // It holds whether each can be read at run time, so a changed retention differs too.
            before != Recordability.annotationDigest(bytes).value -> "its annotations, or those of its members, differ from the capture's"
            else -> goneBeside(name)?.let { "$it, which carried an annotation, is gone or carries another" } ?: buildCouldTell
        }
    }
}

/** [UnfoundClasses.judge] over the files [absent] vouches for that are not this task's own test output. */
private fun unfoundOf(
    absent: Map<String, AbsenceEvidence.Verdict>,
    mapDir: File,
    artifacts: TaskArtifacts,
    change: ChangeDetection.Change,
    facts: ClasspathView,
    unionFilter: String?,
    /** An earlier answer, whose refused files keep their reasons. */
    earlier: UnfoundClasses.Verdict = UnfoundClasses.Verdict.NONE,
): UnfoundClasses.Verdict {
    val candidates = absent.filter { (prefix, verdict) -> verdict.provable && !artifacts.onlyInTestOutput(artifacts.classesFor(prefix)) }.keys - earlier.reasons.keys
    val held = (if (candidates.isEmpty()) null else CoverageDecoder.readClassDigests(mapDir))
        ?: return UnfoundClasses.Verdict(emptySet(), emptySet(), earlier.reasons)
    val now = UnfoundClasses.judge(candidates, mapDir, artifacts, change, facts, unionFilter, held)
    return UnfoundClasses.Verdict(now.unfound, now.newClasses, earlier.reasons + now.reasons)
}

/**
 * [established] once [widening] has run: every class of its change set [establish] did not vouch
 * for, the classes that inlined a changed source among them, assessed with the Kotlin refusal
 * waived. A widening that did not force added every own class whose SMAP names a changed Kotlin
 * source, and compared every class's bytes with the capture's: an inliner the scan cannot name
 * (its SMAP stripped, a renamed facade) was recompiled with the new body, so its bytes moved and
 * its recorders run. Either way the copies select or force on their own, so an inlined copy is no
 * longer a reason to refuse. A forced widening has no change set to assess, and a line-only prefix left it
 * before the scan. A file of only `inline` functions ([inlineOnly]) stays with
 * [Established.inlinedAway], which waives it only when some class was found inlining it: with
 * none found, a root whose SMAP was stripped cannot be told from a file nothing calls.
 * Unchanged when the task runs code in JVMs the agent cannot see, or the artifacts cannot be read.
 */
internal fun establishAfterWidening(
    established: Established,
    mapDir: File,
    facts: ClasspathView,
    widening: InlineWidening,
    /** [ChangeDetection.Change.inlineOnly]. */
    inlineOnly: Set<String>,
    /** The name a class was recorded under, as for [establish]. */
    recordedAs: (String) -> String = { it },
    /** The change and the union filter [establish] was given. */
    change: ChangeDetection.Change,
    unionFilter: String?,
): Established {
    val candidates = widening.prefixes.toSet() - established.provable - inlineOnly
    if (candidates.isEmpty()) return established
    val artifacts = runCatching {
        TaskArtifacts(facts.classpathFiles(), facts.buildDirs.values, facts.testOutputFiles())
    }.getOrNull() ?: return established
    if (artifacts.runsCodeInUnobservedJvms()) {
        return established.copy(refusedBy = candidates.associateWith { AbsenceCheck.UNOBSERVED_JVMS } + established.refusedBy)
    }
    val absent = absenceVerdicts({}, mapDir, candidates, artifacts, inlinesAccountedFor = true)
    val unfound = unfoundOf(absent, mapDir, artifacts, change, facts, unionFilter, established.unfound)
    val verdicts = AbsenceEvidence.unannotated(
        absent, artifacts::classesFor, { prefix -> artifacts.onlyInTestOutput(artifacts.classesFor(prefix)) }, unfound.newClasses,
        classFileOnlyRule(mapDir, artifacts, facts, unionFilter, recordedAs),
    )
    val gated = verdicts + unheldAtCapture(mapDir, verdicts.filterValues { it.provable }.keys, artifacts, recordedAs, unfound)
    return established.copy(
        provable = established.provable + gated.filterValues { it.provable }.keys,
        refusals = established.refusals - candidates + gated
            .filterValues { !it.provable }
            .mapValues { (_, verdict) -> verdict.reason.orEmpty() },
        refusedBy = established.refusedBy - candidates + gated.refusedBy(),
    )
}

/**
 * Of [changedBytes], the test classes whose own known tests are all that could see them: a constant
 * copied into a test class moves its bytes with no source change, and discovery, which loads it, is
 * recorded by no test. Each is a top-level class of this task's own test output that declares a test
 * and that nothing else names, as for an exempt test class; a nested class's tests carry its outer
 * class's id, and a base class's run under its subclass's. Empty when the artifacts cannot be read.
 * A class some test recorded is left out: its recorders already run, and asking whether anything
 * names it walks every class file on the classpath.
 */
internal fun ownTestClassesByBytes(facts: ClasspathView, changedBytes: Set<String>, mapDir: File): Set<String> {
    if (changedBytes.isEmpty()) return emptySet()
    val recorded = runCatching {
        io.github.zeuspizza.yoriwake.agent.select.MapReader.read(mapDir).entries().flatMapTo(HashSet()) { it.coveredClasses() }
    }.getOrDefault(emptySet())
    val unrecorded = changedBytes - recorded
    if (unrecorded.isEmpty()) return emptySet()
    val artifacts = runCatching {
        TaskArtifacts(facts.classpathFiles(), facts.buildDirs.values, facts.testOutputFiles())
    }.getOrNull() ?: return emptySet()
    if (artifacts.runsCodeInUnobservedJvms()) return emptySet()
    return unrecorded.filterTo(sortedSetOf()) { name ->
        '$' !in name && runCatching {
            val own = artifacts.classesFor(name)
            artifacts.onlyInTestOutput(own) &&
                own?.firstOrNull { (compiled, _) -> compiled == name }
                    ?.let { (_, bytes) -> Recordability.declaresTestMethod(bytes) } == true &&
                !artifacts.namedOutsideItself(name)
        }.getOrDefault(false)
    }
}

/** What a metadata read of a changed class can tell; see [metadataVerdicts]. */
internal data class MetadataVerdicts(
    /** Classes whose metadata digest is the capture's, by binary name: a metadata read of one dates nothing. */
    val unchanged: Set<String>,
    /**
     * Of the changed bytes no changed source accounts for, those of [unchanged] that clear every
     * absence gate but the class-level annotation one: a framework acting on an annotation reads it
     * through a metadata read, which the agent records, and the annotation did not change.
     */
    val absenceProvable: Set<String>,
) {
    companion object {
        val NONE = MetadataVerdicts(emptySet(), emptySet())
    }
}

/**
 * Which classes of [prefixes] and [changedBytes] a metadata reader sees as the capture did, by the
 * map's metadata digests. Nothing, when the map has no digests or the artifacts cannot be read.
 * With [springAot], no changed bytes are provably absent: Spring's AOT mode loads the generated
 * classes a scan otherwise only reads.
 */
internal fun metadataVerdicts(
    mapDir: File,
    facts: ClasspathView,
    prefixes: Collection<String>,
    changedBytes: Collection<String>,
    /** The name a class was recorded under, as for [establish]. */
    recordedAs: (String) -> String = { it },
    springAot: Boolean = false,
): MetadataVerdicts = runCatching {
    if (prefixes.isEmpty() && changedBytes.isEmpty()) return MetadataVerdicts.NONE
    val recorded = CoverageDecoder.readMetadataDigests(mapDir) ?: return MetadataVerdicts.NONE
    val artifacts = TaskArtifacts(facts.classpathFiles(), facts.buildDirs.values, facts.testOutputFiles())
    val bytesOnly = Selector.bytesOnly(changedBytes, prefixes)
    val classes = prefixes.flatMap { artifacts.classesFor(it).orEmpty() } +
        bytesOnly.mapNotNull { name -> artifacts.classesFor(name)?.firstOrNull { (compiled, _) -> compiled == name } }
    val unchanged = classes.filter { (name, bytes) ->
        val now = Recordability.metadataDigest(bytes).value
        now != null && recorded[recordedAs(name)] == now
    }.mapTo(sortedSetOf()) { it.first }
    val candidates = bytesOnly.filterTo(sortedSetOf()) { it in unchanged }
    if (candidates.isEmpty() || springAot || artifacts.runsCodeInUnobservedJvms()) return MetadataVerdicts(unchanged, emptySet())
    val verdicts = absenceVerdicts({}, mapDir, candidates, artifacts)
    val provable = verdicts.filterValues { it.provable }.keys
    MetadataVerdicts(unchanged, provable - unheldAtCapture(mapDir, provable, artifacts, recordedAs).keys)
}.getOrDefault(MetadataVerdicts.NONE)

/**
 * Whether the test JVM runs Spring in AOT mode: `spring.aot.enabled` among its [jvmArgs], or in a
 * `spring.properties` at the root of a directory or jar of its [classpath], where Spring reads it.
 * Anything that cannot be read counts as set.
 */
internal fun springAotEnabled(jvmArgs: List<String>, classpath: Collection<File>): Boolean = runCatching {
    if (jvmArgs.any { it == "-D$SPRING_AOT" || it.startsWith("-D$SPRING_AOT=") }) return true
    classpath.any { entry ->
        val text = when {
            entry.isDirectory -> File(entry, "spring.properties").takeIf { it.isFile }?.readText()
            entry.isFile && entry.name.endsWith(".jar") -> java.util.zip.ZipFile(entry).use { zip ->
                zip.getEntry("spring.properties")?.let { zip.getInputStream(it).reader().readText() }
            }
            else -> null
        }
        text != null && java.util.Properties().apply { load(text.reader()) }.getProperty(SPRING_AOT) != null
    }
}.getOrDefault(true)

private const val SPRING_AOT = "spring.aot.enabled"

/**
 * The change set widened by every class that inlined it, or a refusal to narrow this run at all.
 *
 * One helper for every call site, so selection and `yoriwakeExplain` never answer different
 * questions.
 */
internal class InlineWidening private constructor(
    /** The changed classes, unioned with the classes that inlined them. Empty when [forces]. */
    val prefixes: List<String>,
    val inliners: Set<String>,
    /** Why nothing may be deselected this run, or null. */
    val refusal: String?,
    /** Whether the refusal was the inline scan failing to finish, as opposed to a constant holder. */
    val scanExhausted: Boolean,
    /** Which refusal this is, as a token rather than as English. See [RefusalKind]. */
    val refusalKind: RefusalKind? = null,
    /** The scan's own account of the branch it stopped on, kept apart from the prose. */
    val refusalDetail: String? = null,
    /** What comparing the compiled bytes against the map found, or null when nothing compared. */
    val digest: DigestWidening? = null,
    /** Build-produced classpath files that moved, for the selector to run their readers. */
    val movedFiles: List<String> = emptyList(),
    /**
     * Changed files of only `inline` functions left out of [prefixes] because the classes that
     * inlined them stand in for them ([Established.inlinedAway]). Still changed sources to
     * [changedBytes]: their recompiled class moved, and that is no change of its own.
     */
    val accountedByInliners: Set<String> = emptySet(),
    /** What `narrowLineOnlyChanges` made of the change set; null with the flag off. */
    val lines: LineOnly? = null,
) {
    val forces: Boolean get() = refusal != null

    /**
     * Classes whose bytes changed with no changed source behind them, for the selector's separate
     * set. Never part of [prefixes]: those are also the anchor set for `Selector.isNestedUnder`,
     * where an added name can certify a prefix nothing covers.
     */
    val changedBytes: Set<String>
        get() = digest?.added
            ?.let { it - lines?.bytes.orEmpty() }
            ?.let { io.github.zeuspizza.yoriwake.agent.select.Selector.bytesOnly(it, prefixes + accountedByInliners) }
            .orEmpty()

    fun withDigest(digest: DigestWidening?): InlineWidening =
        if (digest == null) this
        else InlineWidening(prefixes, inliners, refusal, scanExhausted, refusalKind, refusalDetail, digest, movedFiles, accountedByInliners, lines)

    fun withMovedFiles(movedFiles: List<String>): InlineWidening =
        InlineWidening(prefixes, inliners, refusal, scanExhausted, refusalKind, refusalDetail, digest, movedFiles, accountedByInliners, lines)

    fun withLines(lines: LineOnly?): InlineWidening =
        InlineWidening(prefixes, inliners, refusal, scanExhausted, refusalKind, refusalDetail, digest, movedFiles, accountedByInliners, lines)

    companion object {
        fun widened(
            prefixes: List<String>,
            inliners: Set<String>,
            digest: DigestWidening? = null,
            accountedByInliners: Set<String> = emptySet(),
        ) = InlineWidening(prefixes, inliners, null, false, digest = digest, accountedByInliners = accountedByInliners)

        fun refuse(
            reason: String,
            scanExhausted: Boolean,
            kind: RefusalKind? = null,
            detail: String? = null,
            digest: DigestWidening? = null,
        ) = InlineWidening(emptyList(), emptySet(), reason, scanExhausted, kind, detail, digest)
    }
}

/** [ListedDirectories.changed] once [widening] compared the classes with those of the map, recorded at [stamp]; empty when it forces. */
internal fun changedDirectories(mapDir: File, facts: ClasspathView, scoped: ScopedChange, widening: InlineWidening, stamp: String): Set<String> =
    if (widening.forces) emptySet()
    else ListedDirectories.changed(
        ListedDirectories.Changes(
            scoped.change, scoped.offClasspath, widening.digest?.takeIf { it.silence == null },
            CoverageDecoder.readClassDigests(mapDir)?.keys.orEmpty(), WorkingTree.atCapture(facts.rootDir, mapDir, stamp, scoped.change.prefixesByPath.keys + scoped.offClasspath) { treeOf(facts.rootDir, stamp, it) },
        ),
        facts, TaskArtifacts(facts.classpathFiles(), facts.buildDirs.values, facts.testOutputFiles()), MapReader.listingsOf(mapDir),
    )

/** git's answer to [arguments], which list the tree of [commit]; kept where that is a commit's own name, whose tree never moves. */
private fun treeOf(rootDir: File, commit: String, arguments: List<String>): String? {
    if (!COMMIT_NAME.matches(commit)) return ChangeDetection.rawGit(rootDir, arguments)
    if (treesOfCommits.size > MOST_TREES) treesOfCommits.clear()
    val key = listOf(rootDir.path) + arguments
    return treesOfCommits[key] ?: ChangeDetection.rawGit(rootDir, arguments)?.also { treesOfCommits[key] = it }
}

private val treesOfCommits = java.util.concurrent.ConcurrentHashMap<List<String>, String>()
private val COMMIT_NAME = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
private const val MOST_TREES = 100

/** What the bytes comparison compares against on this call. */
internal class DigestRule(
    /** The map's recorded table, from `CoverageDecoder.readClassDigests`. Null when it has none. */
    val recorded: Map<String, String>?,
    /** Whether the bytes to walk come from this run's compile tasks. */
    val bytesAreFresh: Boolean,
    /** Which constants moved with no source change, and what `stampedConstants` leaves out; null asks nothing. */
    val constants: StampedConstants.Rule? = null,
    /** The map's unordered digests, from `CoverageDecoder.readUnorderedDigests`; null leaves nothing out. */
    val unordered: Map<String, String>? = null,
)

/**
 * What comparing this build's compiled bytes against the map's recorded digests produced.
 * [added] names classes whose bytecode moved where `git diff` cannot see it (a constant, an inline
 * body); [silence] tells "nothing compared" apart from "everything matched".
 */
internal data class DigestWidening(
    /** Classes whose current digest differs from the recorded one, or that one side does not hold. */
    val added: Set<String> = emptySet(),
    /** Of [added], those the recorded side alone holds. */
    val gone: Set<String> = emptySet(),
    /** Why nothing was compared, as a [DigestSilence] token. Null when the comparison actually ran. */
    val silence: String? = null,
    /** What the silence happened to: a file, a directory, a throwable. */
    val detail: String? = null,
    /** Class files the walk reached, digests it produced, and files it could not read. */
    val considered: Int = 0,
    val digested: Int = 0,
    val unreadable: Int = 0,
    val recorded: Int = 0,
    /** See [DigestRule.bytesAreFresh]. */
    val bytesAreFresh: Boolean = true,
    /** What [StampedConstants] found; [added] is already less the classes it left out. */
    val stamped: StampedConstants.Found? = null,
    /** Classes whose bytes differ only in where synthetic methods sit; [added] is already less them. */
    val reordered: Set<String> = emptySet(),
)

/** The comparison every selecting call site runs. Top-level: a task action may not reach Project. */
internal fun digestRule(
    mapDir: File,
    bytesAreFresh: Boolean,
    /** The build's `stampedConstants`. */
    stampedConstants: List<String> = emptyList(),
    /** Whether a class, by its name and `SourceFile`, was compiled from a tracked source file. */
    tracked: (className: String, sourceFile: String) -> Boolean = { _, _ -> false },
): DigestRule = DigestRule(
    CoverageDecoder.readClassDigests(mapDir), bytesAreFresh,
    StampedConstants.Rule(
        CoverageDecoder.readConstantFields(mapDir), CoverageDecoder.readMaskedDigests(mapDir), stampedConstants, tracked,
    ),
    CoverageDecoder.readUnorderedDigests(mapDir),
)

/** What comparing the build-produced files on the classpath against the map found. */
internal sealed interface ClasspathFilesVerdict {
    data object Unchanged : ClasspathFilesVerdict
    data class Moved(val moved: ClasspathFiles.Moved) : ClasspathFilesVerdict
    /**
     * Every moved file is one whose readers the map records: [files] go to the selector, which
     * runs the tests from each file's first read on in every JVM that read it.
     */
    data class Handed(val moved: ClasspathFiles.Moved, val files: List<String>) : ClasspathFilesVerdict
    /** No table to compare against, or no walk to compare with. */
    data class Unrecorded(val why: String) : ClasspathFilesVerdict
    /** A jar or directory the classpath takes from outside the build moved: [moved] holds those rows only. */
    data class DependenciesMoved(val moved: ClasspathFiles.Moved) : ClasspathFilesVerdict
}

/**
 * The comparison every selecting call site runs after the test task's inputs are built, so it
 * reads what the test JVM will read. Top-level: a task action may not reach Project. [walked]
 * receives the files it walked, under the paths they have now, when it walked them.
 */
internal fun classpathFilesRule(
    mapDir: File,
    facts: ClasspathView,
    /** Which copies of tracked text files git wrote with `\r\n`; shared within one Maven execution. */
    text: TrackedText = TrackedText(facts.rootDir),
    /** Rows a moved dependency module accounts for, which `narrowDependencies` judged already. */
    discount: (String) -> Boolean = { false },
    /** The build's `stampedFiles`: a moved file one matches is no move ([ClasspathFiles.stamped]). */
    stamped: List<String> = emptyList(),
    /** Each file [stamped] left out, with its digest at capture and now. */
    leftOut: (Map<String, Pair<String, String>>) -> Unit = {},
    /** The build's runtime classpath normalization: a moved file it ignores is no move ([ClasspathFiles.normalized]). */
    normalization: ClasspathFiles.Normalization? = null,
    /** Each file [normalization] left out, with its digest at capture and now. */
    normalizedOut: (Map<String, Pair<String, String>>) -> Unit = {},
    /** Each built jar an edit judged by its effect renamed, by its path now to its recorded one: compared under the recorded one. */
    renamed: Map<String, String> = emptyMap(),
    /** Whether `buildOutputStrict` is on: what the map's tests read by path under a build directory counts too ([ReadByPath]). */
    buildOutputStrict: Boolean = false,
    /** The files among those that were written while the map's tests ran, but for those [stamped] lists. */
    writtenByTests: (List<String>) -> Unit = {},
    walked: (Map<String, String>) -> Unit = {},
): ClasspathFilesVerdict {
    val table = CoverageDecoder.readClasspathFiles(mapDir)
        ?: return ClasspathFilesVerdict.Unrecorded("the map records no digests of this task's classpath files")
    val readByPath = ReadByPath.of(table)
    // Without the setting a map made with it serves as one made without it.
    val byPath = readByPath?.takeIf { buildOutputStrict }?.digests.orEmpty()
    val recorded = ReadByPath.without(table) + byPath
    if (ClasspathFiles.DEPENDENCY_ORDER !in recorded) {
        return ClasspathFilesVerdict.Unrecorded(
            "the map records no dependencies of this task's classpath; a map recorded before they were looks like this"
        )
    }
    // Without the setting a map made with it still serves: its digests move only where bytes differ.
    if (text.byBytes && ClasspathFiles.BY_BYTES !in recorded) {
        return ClasspathFilesVerdict.Unrecorded(
            "the map was recorded without lineEndingsStrict, so its digests leave line endings out"
        )
    }
    if (buildOutputStrict && readByPath == null) {
        return ClasspathFilesVerdict.Unrecorded(
            "the map was recorded without buildOutputStrict, so it holds no digest of the files its tests read by path under a build directory"
        )
    }
    if (buildOutputStrict) {
        writtenByTests(readByPath?.writtenBut(stamped).orEmpty())
    }
    val walk = runCatching {
        ClasspathFiles.table(
            facts.classpathFiles(), facts.buildDirs.values, facts.rootDir, facts.dependencyHomes, text = text,
            digests = facts.digestMemo(),
        )
    }.getOrElse { ClasspathFiles.Walk.Refused(it.toString()) }
    return when (walk) {
        is ClasspathFiles.Walk.Refused ->
            ClasspathFilesVerdict.Unrecorded("this task's classpath files could not be digested (${walk.reason})")
        is ClasspathFiles.Walk.Found -> ReadByPath.now(byPath.keys, facts.rootDir, text).let { now ->
            walked(walk.digests + ReadByPath.rows(now))
            ClasspathFiles.renamedRows(walk.digests, renamed) + ReadByPath.goneLeftOut(now, byPath)
        }.let { current ->
            current to ClasspathFiles.compare(recorded - ClasspathFiles.BY_BYTES, current - ClasspathFiles.BY_BYTES)
        }.let { (current, all) ->
            val counted = all.files.filterKeys { !discount(it) }
            val declared = ClasspathFiles.stamped(ClasspathFiles.Moved(counted, byPath.keys), stamped, facts.rootDir)
            if (declared.isNotEmpty()) leftOut(declared.associateWith { recorded.getValue(it) to current.getValue(it) })
            val normalized = ClasspathFiles.normalized(
                ClasspathFiles.Moved(counted - declared), recorded, current, normalization, facts.classpathFiles(), facts.rootDir, renamed,
            )
            if (normalized.isNotEmpty()) normalizedOut(normalized.associateWith { recorded.getValue(it) to current.getValue(it) })
            val moved = (counted - declared - normalized).let { ClasspathFiles.Moved(it, byPath.keys) }
            val handed = moved.traceable(facts.rootDir)
            val dependencies = moved.files.filterKeys { it.startsWith(ClasspathFiles.DEPENDENCY_PREFIX) }
            when {
                moved.isEmpty -> ClasspathFilesVerdict.Unchanged
                dependencies.isNotEmpty() -> ClasspathFilesVerdict.DependenciesMoved(
                    ClasspathFiles.Moved(dependencies.mapKeys { it.key.removePrefix(ClasspathFiles.DEPENDENCY_PREFIX) })
                )
                handed != null && CoverageDecoder.recordsResourceReads(mapDir) ->
                    ClasspathFilesVerdict.Handed(moved, handed)
                else -> ClasspathFilesVerdict.Moved(moved)
            }
        }
    }
}

/**
 * Names what `stampedFiles` left out of a run: each file with its digest at capture and now, and how
 * many tests the map shows reading one, which this run does not select for it. A wrong declaration
 * skips them, so every run that leaves a file out says so.
 */
internal fun stampedFilesLine(
    leftOut: Map<String, Pair<String, String>>,
    mapDir: File,
    by: String = "stampedFiles",
    why: String = "declared to change on every build with no test depending on them",
    letterCase: LetterCase = LetterCase.TOLD_APART,
): String {
    val readers = runCatching {
        MapReader.read(mapDir).comparedIn(letterCase, emptyList()).takeIf { it.isUsable }?.let { Selector.movedFileReaders(it, leftOut.keys) }?.takeIf { it >= 0 }
    }.getOrNull()
    val files = leftOut.entries.take(STAMPED_NAMED).joinToString { (path, digests) ->
        "$path (${digests.first.take(DIGEST_SHOWN)} -> ${digests.second.take(DIGEST_SHOWN)})"
    } + if (leftOut.size > STAMPED_NAMED) " and ${leftOut.size - STAMPED_NAMED} more" else ""
    val read = when (readers) {
        null -> "the map cannot say which tests read them"
        0 -> "no test read them when the map was captured"
        else -> "the $readers test(s) that read them when the map was captured do not run for them"
    }
    return "$by left out ${leftOut.size} changed file(s) of build output, $why: $files; $read"
}

/**
 * Names what the build's runtime classpath normalization left out of a run, as [stampedFilesLine]
 * names what `stampedFiles` did: the build's own up-to-date check of the test task ignores the
 * same change.
 */
internal fun normalizedFilesLine(leftOut: Map<String, Pair<String, String>>, mapDir: File, letterCase: LetterCase = LetterCase.TOLD_APART): String =
    stampedFilesLine(
        leftOut, mapDir, "the build's runtime classpath normalization",
        "which it leaves out of the test task's up-to-date check", letterCase,
    )

/** What a run whose build output moved with no change behind it can do about a file stamped on every build. */
private const val STAMPED_REMEDY =
    "A file the build stamps with the time or the commit on every build changes with no change behind it: " +
        "make its value fixed for test builds, or list it in stampedFiles if no test depends on it."

private const val STAMPED_NAMED = 5
private const val DIGEST_SHOWN = 12

/**
 * [this] refused on what the classpath-files comparison found, unless it already refuses (its own
 * token stays) or [forcedByPaths], the changed paths the map cannot see, already run everything:
 * then the moved files are only logged, so the reason stays the source path's. Files whose readers
 * the map records are handed to the selector instead.
 */
internal fun InlineWidening.withClasspathFiles(
    verdict: ClasspathFilesVerdict,
    forcedByPaths: Boolean,
    log: (String) -> Unit,
): InlineWidening {
    if (verdict == ClasspathFilesVerdict.Unchanged || forces) return this
    if (forcedByPaths) {
        if (verdict is ClasspathFilesVerdict.DependenciesMoved) {
            log("dependencies on this task's classpath also changed since the map was captured: ${verdict.moved.named()}")
        }
        val moved = (verdict as? ClasspathFilesVerdict.Moved)?.moved ?: (verdict as? ClasspathFilesVerdict.Handed)?.moved
        if (moved != null) {
            log("${moved.subject} also changed since the map was captured: ${moved.named()}")
        }
        return this
    }
    if (verdict is ClasspathFilesVerdict.Handed) {
        log(
            "${verdict.moved.subject} changed since the map was captured: " +
                "${verdict.moved.named()}; the tests that read it run. $STAMPED_REMEDY"
        )
        return withMovedFiles(verdict.files)
    }
    val refusal = when (verdict) {
        is ClasspathFilesVerdict.Moved -> InlineWidening.refuse(
            "${verdict.moved.subject} changed since the map was captured: " +
                "${verdict.moved.named()}. A file generated from the commit, a property or the clock " +
                "reaches a test through no tracked path. The whole suite runs. $STAMPED_REMEDY",
            scanExhausted = false,
            kind = RefusalKind.CLASSPATH_FILES_CHANGED,
            detail = verdict.moved.named(),
        )
        is ClasspathFilesVerdict.DependenciesMoved -> InlineWidening.refuse(
            "dependencies on this task's classpath changed since the map was captured: " +
                "${verdict.moved.named()}. A dependency that resolves to another jar reaches every test, " +
                "whatever changed it. The whole suite runs.",
            scanExhausted = false,
            kind = RefusalKind.DEPENDENCIES_CHANGED,
            detail = verdict.moved.named(),
        )
        is ClasspathFilesVerdict.Unrecorded -> InlineWidening.refuse(
            "${verdict.why}, so a generated file that changed since the capture cannot be ruled out. " +
                "The whole suite runs.",
            scanExhausted = false,
            kind = RefusalKind.CLASSPATH_FILES_UNRECORDED,
            detail = verdict.why,
        )
        ClasspathFilesVerdict.Unchanged, is ClasspathFilesVerdict.Handed -> return this
    }
    return refusal.withDigest(digest)
}

/** Says what the bytes comparison found; a comparison that could not run forces and says so. */
internal fun reportDigest(widening: InlineWidening, log: (String) -> Unit) {
    val digest = widening.digest ?: return
    if (digest.silence != null || widening.forces) return
    val stale =
        if (digest.bytesAreFresh) ""
        else " -- read from whatever bytes the build directory held, which no compile task in this " +
            "invocation produced"
    val changed = widening.changedBytes
    log(
        "compared ${digest.digested} compiled classes against ${digest.recorded} the map recorded: " +
            "${changed.size} changed with no source change behind them" +
            (if (changed.isEmpty()) "" else " (" +
                changed.sorted().take(REPORTED_BYTES).joinToString(", ") +
                (if (changed.size > REPORTED_BYTES) ", ..." else "") + "). A test that recorded " +
                "one runs, and one no test recorded runs everything") +
            stale +
            (if (changed.any { it.startsWith(ANVIL_MERGED) }) ". $ANVIL_REMEDY" else "")
    )
}

private const val REPORTED_BYTES = 5

/** The package Anvil generates its merged components into. */
private const val ANVIL_MERGED = "anvil.component."

/**
 * Why Anvil-merged components, and the Dagger code generated from them, change bytes between
 * machines with no change behind them, and the only lever a user has: their bytes really differ.
 */
private const val ANVIL_REMEDY =
    "Anvil can merge contributions in the order the build lists files on disk, which differs between " +
        "machines, and the Dagger components generated from them follow that order: record the map on " +
        "the machine, or the kind of machine with the same file system, that runs the selecting builds"

/**
 * The refusal for a comparison that could not run: a class rewritten after compilation, with no
 * source change, cannot then be ruled out.
 */
private fun bytesRefusal(digest: DigestWidening?): InlineWidening {
    val silence = digest?.silence
    val why = when (silence) {
        DigestSilence.TABLE_ABSENT.token -> "the map records no digest of this build's compiled classes"
        null -> "this build's compiled classes could not be established"
        else -> "this build's compiled classes could not be compared against the map ($silence" +
            (digest.detail?.let { ": $it" } ?: "") + ")"
    }
    return InlineWidening.refuse(
        "$why, so a class whose bytes changed with no source change -- a weaver's or a " +
            "post-processor's output -- cannot be ruled out. The whole suite runs.",
        scanExhausted = false,
        kind = when (silence) {
            DigestSilence.TABLE_ABSENT.token -> RefusalKind.BYTES_UNRECORDED
            DigestSilence.WALK_NOTHING_TO_SCAN.token, null -> RefusalKind.SCAN_REFUSED
            else -> RefusalKind.SCAN_EXHAUSTED
        },
        detail = digest?.detail ?: silence,
        digest = digest,
    )
}

/** Why the digest rule compared nothing, as the token `explain.json` reports in `digestSilence`. */
internal enum class DigestSilence(val token: String) {
    /** No table: the map predates the digest walk, or its last capture could not finish one. */
    TABLE_ABSENT("digest-table-absent"),

    /** The walk over this build's output did not finish; one value per [DigestScan.Kind]. */
    WALK_NOTHING_TO_SCAN("digest-walk-nothing-to-scan"),
    WALK_UNACCOUNTED_OUTPUT("digest-walk-unaccounted-output"),
    WALK_UNREADABLE("digest-walk-unreadable"),
    WALK_BUDGET_SPENT("digest-walk-budget-spent"),
    ;

    companion object {
        fun walk(kind: DigestScan.Kind): DigestSilence = when (kind) {
            DigestScan.Kind.NOTHING_TO_SCAN -> WALK_NOTHING_TO_SCAN
            DigestScan.Kind.UNACCOUNTED_OUTPUT -> WALK_UNACCOUNTED_OUTPUT
            DigestScan.Kind.UNREADABLE -> WALK_UNREADABLE
            DigestScan.Kind.BUDGET_SPENT -> WALK_BUDGET_SPENT
        }
    }
}

/** Parenthesised because every other key in [Established.refusals] is a class name. */
internal const val INLINE_REFUSAL_KEY: String = "(inline widening)"

internal const val INLINE_SCAN_REFUSAL: String =
    "the classes that inline the changed sources could not be read, so the whole suite runs. " +
        "An inline body is copied into its call sites, and coverage cannot see that edge."

/**
 * Widens a change set to the classes that inlined it, and refuses when it cannot.
 *
 * - The scan did not finish: "nothing inlines this" from an unfinished scan would be a silent skip.
 * - A changed class declares a compile-time constant whose value moved or the map never recorded,
 *   and the bytes comparison did not run: the value is copied into every consumer, so a test that
 *   baked in the old value records no coverage edge to the holder. A comparison that ran names every
 *   consumer compiled with the new value, and the selector runs the tests that recorded one.
 */
internal fun widenForInlining(
    prefixes: Collection<String>,
    facts: ClasspathView,
    /** The map's recorded constant digests; empty forces on every holder only without the bytes comparison. */
    recordedConstants: Map<String, String> = emptyMap(),
    /** False only for a Java-only change set, which skips the missing-SMAP refusal. */
    inlinableSourceChanged: Boolean = true,
    /**
     * The bytes comparison, which every selecting call site passes; null compares nothing and is
     * for tests of the other rules only.
     */
    digestRule: DigestRule? = null,
    /**
     * The map's annotation digests, from `CoverageDecoder.readAnnotationDigests`; null forces. Only
     * its class names are read: a class it does not name is new since the capture.
     */
    recordedAnnotations: Map<String, String>? = null,
    /** [Established.testClasses], whose new test classes the annotation refusal does not force on. */
    ownTestClasses: Set<String> = emptySet(),
    /** [Established.inlinedAway]: each one found inlined by some class leaves the prefixes. */
    inlinedAway: Set<String> = emptySet(),
    /** `narrowLineOnlyChanges`'s inputs; null with the flag off. */
    lineOnly: LineOnlyRule? = null,
    /** [ChangeDetection.Change.inlineSources]: source names the inline scan asks about besides the prefixes. */
    inlineSources: Set<String> = emptySet(),
    /** The oldest JaCoCo that recorded the map, from `CoverageDecoder.readJacocoVersion`; null takes the host's. */
    recordedJacoco: String? = null,
    /** The name a class was recorded under: a moved file's ([ChangeDetection.Change.movedFrom]) is the old file's. */
    recordedAs: (String) -> String = { it },
    /** [Established.testClassRefusals], for the annotation refusal to say why a test class is not exempt. */
    testClassRefusals: Map<String, String> = emptyMap(),
    /** [Established.unfound], whose files the annotation refusal does not force on. */
    unfound: UnfoundClasses.Verdict = UnfoundClasses.Verdict.NONE,
): InlineWidening = widen(
    prefixes, facts, recordedConstants, inlinableSourceChanged, digestRule, recordedAnnotations, ownTestClasses,
    inlinedAway, lineOnly, inlineSources, recordedJacoco, recordedAs, testClassRefusals, unfound,
).let { widening -> if (lineOnly == null) widening else widening.withLines(widening.lines ?: LineOnly.NONE) }

private fun widen(
    asked: Collection<String>,
    facts: ClasspathView,
    recordedConstants: Map<String, String>,
    inlinableSourceChanged: Boolean,
    digestRule: DigestRule?,
    recordedAnnotations: Map<String, String>?,
    ownTestClasses: Set<String>,
    inlinedAway: Set<String>,
    lineOnly: LineOnlyRule?,
    inlineSources: Set<String>,
    recordedJacoco: String?,
    recordedAs: (String) -> String,
    testClassRefusals: Map<String, String>,
    unfound: UnfoundClasses.Verdict,
): InlineWidening {
    val artifacts = runCatching {
        TaskArtifacts(facts.classpathFiles(), facts.buildDirs.values, facts.testOutputFiles())
    }.getOrNull()
    if (artifacts == null) {
        if (asked.isEmpty() && digestRule != null) return bytesRefusal(null)
        // An empty change set widens to nothing.
        return if (asked.isEmpty()) InlineWidening.widened(emptyList(), emptySet())
        else InlineWidening.refuse(
            INLINE_SCAN_REFUSAL,
            scanExhausted = true,
            kind = RefusalKind.SCAN_REFUSED,
        )
    }

    // First, and without the digest table: a class no reader of it can take is what leaves a map
    // without one, and its cause would otherwise surface as an unreadable digest or no coverage.
    classFileCeiling(facts, artifacts, recordedJacoco)?.let { ceiling ->
        return InlineWidening.refuse(ceiling.reason, scanExhausted = false, kind = ceiling.kind)
    }

    // Computed before the refusals so a forced run still records what the comparison found.
    val digest = digestRule?.let { rule -> compareDigests(rule, artifacts) }?.let { compared ->
        val rule = digestRule.constants
        if (rule == null || compared.silence != null) compared
        else runCatching { StampedConstants.apply(rule, compared.added, asked, artifacts) }.getOrNull()
            ?.let { compared.copy(added = it.added, stamped = it) } ?: compared
    }?.let { compared -> withoutReorderedSynthetics(digestRule.unordered, compared, asked, artifacts) }
    val bytesUnknown = digest != null && digest.silence != null
    // Before every rule that reads the changed classes: a class whose line digest matches has the
    // same constants, annotations and inline bodies, and its inliners reach the bytes rule.
    val lines = lineOnly?.let { classifyLineOnly(it, asked, artifacts, digest) }
    val prefixes = asked - lines?.prefixes.orEmpty()

    if (prefixes.isEmpty()) {
        // No digest-derived prefixes: an empty change set nobody accounted for forces on its own
        // account, and one that was accounted for selects on the changed bytes alone.
        return if (bytesUnknown) bytesRefusal(digest).withLines(lines)
        else InlineWidening.widened(emptyList(), emptySet(), digest).withLines(lines)
    }

    constantHolderRefusal(prefixes, recordedConstants, digest, recordedAs, artifacts::classesFor)
        ?.let { return it.withDigest(digest).withLines(lines) }

    // The throwable is kept as the only account of why the scan failed.
    var threw: Throwable? = null
    val scan = runCatching { artifacts.classesInlining(prefixes + inlineSources, inlinableSourceChanged) }
        .getOrElse { problem ->
            threw = problem
            InlineScan.Refused(
                "the scan threw ${problem::class.java.name}" +
                    (problem.message?.let { ": $it" } ?: " with no message"),
                InlineScan.Kind.INCOMPLETE,
            )
        }
    val inliners = when (scan) {
        is InlineScan.Found -> scan.classes
        // The scan's own kind: missing SMAP, an unowned classpath directory and a spent budget
        // need telling apart, and only the last is fixed by raising a number.
        is InlineScan.Refused -> return InlineWidening.refuse(
            "$INLINE_SCAN_REFUSAL Refused because: ${scan.reason}",
            scanExhausted = true,
            kind = if (threw != null) RefusalKind.SCAN_THREW else kindOf(scan.kind),
            detail = scan.reason,
            digest = digest,
        ).withLines(lines)
    }
    // Last, so every refusal above keeps its own token when both apply.
    annotationRefusal(prefixes, recordedAnnotations, ownTestClasses, recordedAs, testClassRefusals, unfound, artifacts::classesFor)
        ?.let { return it.withDigest(digest).withLines(lines) }
    if (bytesUnknown) return bytesRefusal(digest).withLines(lines)
    // Asked per file, since the scan above answers for the change set as a whole. A scan that
    // cannot answer keeps the file.
    val accounted = if (inliners.isEmpty()) emptySet() else inlinedAway.filterTo(sortedSetOf()) { prefix ->
        prefix in prefixes && runCatching {
            (artifacts.classesInlining(listOf(prefix), exact = true) as? InlineScan.Found)?.classes?.isNotEmpty() == true
        }.getOrDefault(false)
    }
    // Digest-derived names stay out of the prefixes, which are also the anchor set for
    // `Selector.isNestedUnder`; they reach the selector as [InlineWidening.changedBytes].
    return InlineWidening.widened(
        (prefixes - accounted + inliners).distinct().sorted(),
        inliners,
        digest,
        accounted,
    ).withLines(lines)
}

/**
 * Which classes of this build's output no longer digest the way the map recorded them. Never
 * refuses: [DigestWidening.silence] tells the ways of knowing nothing apart from agreement.
 */
internal fun compareDigests(rule: DigestRule, artifacts: TaskArtifacts): DigestWidening {
    val recorded = rule.recorded ?: return DigestWidening(
        silence = DigestSilence.TABLE_ABSENT.token,
        bytesAreFresh = rule.bytesAreFresh,
    )
    val scan = runCatching { artifacts.classDigests() }.getOrElse { problem ->
        DigestScan.Refused(
            "the walk threw ${problem::class.java.name}" +
                (problem.message?.let { ": $it" } ?: " with no message"),
            DigestScan.Kind.UNREADABLE,
            DigestScan.Counts(),
        )
    }
    return when (scan) {
        is DigestScan.Refused -> DigestWidening(
            silence = DigestSilence.walk(scan.kind).token,
            detail = scan.reason,
            considered = scan.counts.considered,
            digested = scan.counts.digested,
            unreadable = scan.counts.unreadable,
            recorded = recorded.size,
            bytesAreFresh = rule.bytesAreFresh,
        )
        is DigestScan.Found -> {
            val added = sortedSetOf<String>()
            for ((name, value) in scan.digests) {
                // A class the map never recorded is new, and new is not agreement.
                if (recorded[name] != value) added += name
            }
            // A recorded class this output no longer holds is not evidence of anything unchanged,
            // so it is added. Refusing on a deletion is left to the rules that already do.
            val gone = recorded.keys - scan.digests.keys
            added += gone
            DigestWidening(
                added = added,
                gone = gone,
                considered = scan.counts.considered,
                digested = scan.counts.digested,
                unreadable = scan.counts.unreadable,
                recorded = recorded.size,
                bytesAreFresh = rule.bytesAreFresh,
            )
        }
    }
}

/**
 * [compared] less each class whose source did not change and whose bytes differ from the capture's
 * only in where synthetic methods with a name of their own sit (`Recordability.unorderedDigest`):
 * no test can observe that order, so the class runs what the capture ran. A class this build no
 * longer holds, or one the table does not name, stays.
 */
internal fun withoutReorderedSynthetics(
    recorded: Map<String, String>?,
    compared: DigestWidening,
    asked: Collection<String>,
    artifacts: TaskArtifacts,
): DigestWidening {
    if (recorded == null || compared.silence != null) return compared
    val reordered = runCatching {
        // A class with a multi-release variant: its base's bytes alone say nothing of the variant's.
        val versioned = artifacts.versionedNames() ?: return compared
        io.github.zeuspizza.yoriwake.agent.select.Selector.bytesOnly(compared.added, asked).filterTo(HashSet()) { name ->
            if (name in versioned) return@filterTo false
            val then = recorded[name] ?: return@filterTo false
            val bytes = artifacts.classesFor(name.substringBefore('$'))?.firstOrNull { it.first == name }?.second
                ?: return@filterTo false
            Recordability.unorderedDigest(bytes).value == then
        }
    }.getOrDefault(emptySet())
    return if (reordered.isEmpty()) compared else compared.copy(added = compared.added - reordered, reordered = reordered)
}

private fun kindOf(kind: InlineScan.Kind): RefusalKind = when (kind) {
    InlineScan.Kind.NOTHING_TO_SCAN -> RefusalKind.SCAN_REFUSED
    // Grouped with `NOTHING_TO_SCAN`: the scan never began, and raising a budget fixes neither.
    InlineScan.Kind.CLASSPATH_UNRESOLVED -> RefusalKind.SCAN_REFUSED
    InlineScan.Kind.SMAP_ABSENT -> RefusalKind.SMAP_ABSENT
    InlineScan.Kind.UNACCOUNTED_OUTPUT, InlineScan.Kind.INCOMPLETE ->
        RefusalKind.SCAN_EXHAUSTED
}

/**
 * The constant-holder refusal, or null when no changed class declares one. Classes that cannot
 * be established, or a throw, refuse: empty is not unknown.
 *
 * A constant whose value moved, or one the map never recorded, refuses only when [comparison] did
 * not run. One that ran walked every class the test JVM can load from this build, so a class
 * compiled with the new value is among its changed bytes, and a class that was not recompiled runs
 * the bytes the capture ran. A constant the capture never recorded did not exist then, or the map
 * predates the table: either way no class the capture ran can hold a copy the comparison misses.
 */
internal fun constantHolderRefusal(
    prefixes: Collection<String>,
    /** Recorded constant digests; empty forces on every holder only without [comparison]. [classesOf] stays last. */
    recordedConstants: Map<String, String> = emptyMap(),
    /** The bytes comparison of this call; null when none was asked for. */
    comparison: DigestWidening? = null,
    /** The name a class's constants were recorded under. */
    recordedAs: (String) -> String = { it },
    classesOf: (String) -> List<Pair<String, ByteArray>>?,
): InlineWidening? = runCatching {
    val compared = comparison != null && comparison.silence == null
    for (prefix in prefixes.sorted()) {
        val classes = classesOf(prefix)
            ?: return@runCatching InlineWidening.refuse(
                INLINE_SCAN_REFUSAL,
                scanExhausted = true,
                kind = RefusalKind.SCAN_REFUSED,
                detail = "no compiled class could be established for $prefix",
            )
        for ((name, bytes) in classes) {
            val digest = Recordability.constantDigest(bytes)
            if (digest == null && !Recordability.declaresConstant(bytes)) {
                continue
            }
            // A constant that cannot leave the class cannot have been copied anywhere; see
            // `declaresEscapableConstant` for what escapes. Asked before the digest comparison so
            // it suppresses `constant-unrecorded` too.
            if (!Recordability.declaresEscapableConstant(bytes)) {
                continue
            }
            // The question is whether a constant changed, not whether one exists. Without the bytes
            // comparison only an exact match licenses skipping; a digest that cannot be computed now
            // forces either way.
            val recorded = recordedConstants[recordedAs(name)]
            if (digest != null && recorded == digest) {
                continue
            }
            if (compared && digest != null) {
                continue
            }
            return@runCatching InlineWidening.refuse(
                if (recorded == null) {
                    "$prefix declares a compile-time constant the map did not record, so whether it " +
                        "changed cannot be established. The compiler copies such a value into every " +
                        "consumer, and a test that baked in the old one names the holder nowhere, and " +
                        "this build's compiled classes " +
                        (comparison?.silence?.let { "could not be compared with the map's ($it)" }
                            ?: "were not compared with the map's") +
                        ", which would have named the classes compiled with it. The whole suite runs."
                } else {
                    "$prefix declares a compile-time constant whose value differs from the one the " +
                        "map was captured under. The compiler copies it into every consumer, so a " +
                        "test that baked in the old value names the holder nowhere and coverage " +
                        "records no edge to it, and this build's compiled classes " +
                        (comparison?.silence?.let { "could not be compared with the map's ($it)" }
                            ?: "were not compared with the map's") +
                        ", which would have named the classes compiled with the new value. " +
                        "The whole suite runs."
                },
                scanExhausted = false,
                // Capturing fixes the first; the second needs the bytes comparison to run.
                kind = if (recorded == null) RefusalKind.CONSTANT_UNRECORDED
                else RefusalKind.CONSTANT_CHANGED,
                detail = name,
            )
        }
    }
    null
}.getOrElse {
    InlineWidening.refuse(
        INLINE_SCAN_REFUSAL,
        scanExhausted = true,
        kind = RefusalKind.SCAN_REFUSED,
        detail = it.toString(),
    )
}

internal fun absenceVerdicts(
    report: (String) -> Unit,
    mapDir: File,
    prefixes: Set<String>,
    artifacts: TaskArtifacts,
    inlinesAccountedFor: Boolean = false,
): Map<String, AbsenceEvidence.Verdict> {
    if (prefixes.isEmpty()) {
        return emptyMap()
    }
    val provenance = io.github.zeuspizza.yoriwake.agent.select.MapReader.scopeProvenanceOf(mapDir)
    if (provenance != io.github.zeuspizza.yoriwake.agent.select.MapReader.ScopeProvenance.RECORDED) {
        // Lifecycle, not info: a rule that switched itself off must say so, or the run looks
        // like a tool with nothing to narrow.
        report(
            "the map does not record the scope it was captured under, so a changed class it " +
                "does not mention still forces a full run. A full capture records it; a map " +
                "built before this version of the plugin does not have it."
        )
        return prefixes.associateWith {
            AbsenceEvidence.Verdict.no(AbsenceCheck.SCOPE_UNRECORDED, "the map's instrumentation scope is $provenance")
        }
    }
    // The scopes the map was captured under, not this build's current configuration.
    val recorded = io.github.zeuspizza.yoriwake.agent.select.MapReader.recordedScopeOf(mapDir)
        ?: return prefixes.associateWith {
            AbsenceEvidence.Verdict.no(AbsenceCheck.SCOPE_UNRECORDED, "the map records no instrumentation scope")
        }
    val scopes = EffectiveScope.parseAll(recorded)
    return AbsenceEvidence
        .assess(prefixes, scopes, artifacts::classesFor, artifacts::namedInResources, inlinesAccountedFor) { prefix ->
            artifacts.onlyInTestOutput(artifacts.classesFor(prefix))
        }
}

/**
 * Of [prefixes], those with a class the map's digest table does not hold, each with its refusal.
 *
 * The union and the touches speak for the classes the capture held. One added since is absent from
 * both whatever depends on it: a test that lists the classes' directory would see it without having
 * read a file that existed then. One of [unfound] is let through, since no test could have. Without the
 * table, nothing is known to have been held.
 */
private fun unheldAtCapture(
    mapDir: File,
    prefixes: Set<String>,
    artifacts: TaskArtifacts,
    /** The name a class was held under: a moved file's class was held under the old file's. */
    recordedAs: (String) -> String,
    unfound: UnfoundClasses.Verdict = UnfoundClasses.Verdict.NONE,
): Map<String, AbsenceEvidence.Verdict> {
    if (prefixes.isEmpty()) {
        return emptyMap()
    }
    val held = CoverageDecoder.readClassDigests(mapDir)
        ?: return prefixes.associateWith {
            AbsenceEvidence.Verdict.no(
                AbsenceCheck.CLASSES_UNRECORDED, "the map records no class digests, so the capture's classes are unknown",
            )
        }
    return (prefixes - unfound.unfound).mapNotNull { prefix ->
        artifacts.classesFor(prefix)?.firstOrNull { (name, _) -> recordedAs(name) !in held }?.let { (name, _) ->
            val why = unfound.reasons[prefix]?.let { ", and $it" }.orEmpty()
            prefix to AbsenceEvidence.Verdict.no(AbsenceCheck.NEW_CLASS, "the capture did not hold $name$why")
        }
    }.toMap()
}

/**
 * Whether the change set emptied because every changed path was accounted for (a class source off
 * this task's classpath, an IDE's state, a path notReadByTests lists, one pathIgnore took out, or a
 * class narrowLineOnlyChanges found changed in line information only),
 * rather than git reporting nothing, which forces. [paths] is the change set before any of them.
 */
internal fun accountedFor(
    paths: List<String>,
    scoped: ScopedChange,
    /** [LineOnly.prefixes]: changed classes that left the change set as line-only, which accounts for them. */
    linesOnly: Set<String> = emptySet(),
): Boolean = paths.isNotEmpty() &&
    (scoped.change.classPrefixes - linesOnly).isEmpty() &&
    scoped.change.unmappablePaths.isEmpty()

/**
 * The change set the three daemon-side `Selector.decide` sites hand it, built one way so they cannot
 * disagree. The checks behind the refusals ([refusedAsJudged]) are not in it: they name a full run's cause,
 * and these sites ask only whether there is one. [changed] is the caller's: widened by inlining at some sites and not at others.
 */
internal fun changeSet(
    changed: List<String>,
    paths: List<String>,
    scoped: ScopedChange,
    established: Established,
    /** [InlineWidening.changedBytes]: kept apart from [changed], which the selector anchors on. */
    changedBytes: Collection<String>,
    /** [InlineWidening.movedFiles]. */
    movedFiles: Collection<String>,
    /** [InlineWidening.lines]; null with `narrowLineOnlyChanges` off. */
    lines: LineOnly? = null,
    /** [metadataVerdicts] of the change; none leaves every metadata read a touch. */
    metadata: MetadataVerdicts = MetadataVerdicts.NONE,
): io.github.zeuspizza.yoriwake.agent.select.ChangeSet =
    io.github.zeuspizza.yoriwake.agent.select.ChangeSet.of(
        changed.map(scoped.change::movedFrom).distinct(), scoped.change.unmappablePaths.sorted(),
    )
        .withAccountedFor(accountedFor(paths, scoped, lines?.prefixes.orEmpty()))
        .withLinesOnly(lines?.classes.orEmpty())
        .withAbsenceProvable(provableAsJudged(established, scoped.change))
        .withOwnTestClasses(established.testClasses)
        .withExemptTestClasses(established.exemptTestClasses)
        .withChangedBytes(changedBytes.sorted())
        .withMovedFiles(movedFiles.sorted())
        .withIgnoredPaths(scoped.ignore.ignored.map { it.path })
        .withLetterCase(scoped.letterCase)
        .withMetadata(metadata.unchanged.sorted(), metadata.absenceProvable.sorted())

/** What the daemon can say about the run the test JVM is about to perform. */
internal data class FullRunOutlook(
    val fullRun: Boolean,
    /** Whether `MapReader` could read a map at all. An unusable map is never current. */
    val mapUsable: Boolean,
)

/**
 * The decision the test JVM is about to reach, reached here instead, through the same
 * `Selector.decide` and inputs `yoriwakeExplain` uses. Anything that cannot be established is a
 * full run, which also makes capture happen, so an error here costs time and never coverage.
 */
internal fun wouldRunEverything(
    mapDir: File,
    changed: Collection<String>,
    scoped: ScopedChange,
    established: Established,
    widening: InlineWidening,
    paths: List<String>,
    bump: DependencyRule.Verdict.Accepted? = null,
    unionFilter: String? = null,
    metadata: MetadataVerdicts = MetadataVerdicts.NONE,
): FullRunOutlook = runCatching {
    val map = io.github.zeuspizza.yoriwake.agent.select.MapReader.read(mapDir, unionFilter)
    if (!map.isUsable) return FullRunOutlook(fullRun = true, mapUsable = false)
    FullRunOutlook(
        fullRun = io.github.zeuspizza.yoriwake.agent.select.Selector.decide(
            map,
            changeSet(changed.sorted(), paths, scoped, established, widening.changedBytes, widening.movedFiles, widening.lines, metadata)
                .withChangedJars(bump?.modules.orEmpty(), bump?.directories.orEmpty())
                .withDaemonRefusal(widening.refusal),
            emptyList(),
        ).isFullRun,
        mapUsable = true,
    )
}.getOrDefault(FullRunOutlook(fullRun = true, mapUsable = false))

/** A change set narrowed to this task's classpath, and how much was dropped. */
internal data class ScopedChange(
    val change: ChangeDetection.Change,
    val dropped: Int,
    /** Changed paths that are an IDE's state, no change. */
    val ideState: Int = 0,
    /** Changed paths `notReadByTests` declares unread, no change. */
    val notReadByTests: Int = 0,
    /** What `pathIgnore` took out of the change set, and what it matched and could not. */
    val ignore: PathIgnore.Applied = PathIgnore.Applied.none(emptyList()),
    /** The dropped paths that are not class sources: build files and other files, named on the console. */
    val droppedFiles: List<String> = emptyList(),
    /** Class sources of modules on the classpath whose classes no classpath entry carries ([ClasspathScope.unloadable]). */
    val unloadable: Int = 0,
    /** How the file system the change was judged on tells names apart; the test JVM and an explanation compare alike. */
    val letterCase: LetterCase = LetterCase.TOLD_APART,
    /** The names tracked links give changed paths, each to the one it stands for; see [LinkedPaths]. */
    val linked: Map<String, String> = emptyMap(),
    /** The changed paths this run counts, and each a link gives another name, which a declaration may match too. */
    val counted: Set<String> = emptySet(),
    /** Every class source dropped, since the task's classpath carries no class of it: a test can still list where one lies. */
    val offClasspath: List<String> = emptyList(),
    /**
     * Each directory a path was left out by, as the task hands its test JVM none in or above it (a
     * module's, another build's, a Node project's), root-relative, to the first such path.
     */
    val leftOutUnder: Map<String, String> = emptyMap(),
) {
    /** Whether every path was dropped as off-classpath, as opposed to an empty change set. */
    val everythingWasOffClasspath: Boolean
        get() = dropped > 0 &&
            change.classPrefixes.isEmpty() &&
            change.unmappablePaths.isEmpty()
}

/**
 * Whether a moved Kotlin file's path name may be judged as the old file's: no class of this build
 * carries it (another file's class of that name is that class's own), and the map, recorded by
 * [held], never held its file class, as one captured after the move did. Unknown is no.
 */
internal fun movedNamePairable(
    pathName: String,
    classesFor: (String) -> List<Pair<String, ByteArray>>?,
    held: Map<String, String>?,
): Boolean = held != null && pathName + "Kt" !in held &&
    classesFor(pathName)?.none { (name, _) -> name == pathName } == true

/**
 * [Established.provable] under the names the selector judges: a moved file's name is provable as
 * the old file's only while no name judged as that one was refused.
 */
internal fun provableAsJudged(established: Established, change: ChangeDetection.Change): List<String> {
    val refused = established.refusals.keys.mapTo(HashSet(), change::movedFrom)
    return established.provable.map(change::movedFrom).filterNot { it in refused }.distinct()
}

/** [Established.refusedBy] under the names the selector judges, as tokens: the first of two names judged as one. */
internal fun refusedAsJudged(established: Established, change: ChangeDetection.Change): Map<String, String> =
    established.refusedBy.entries.sortedBy { it.key }.reversed().associate { (prefix, check) -> change.movedFrom(prefix) to check.token() }

/**
 * Each module directory's build directory as a test would spell it: relative to the root when it
 * lies inside it, absolute otherwise. Normalised, since Maven reports `lib/../build/lib` as written.
 */
private fun moduleBuildDirs(facts: ClasspathView): Map<String, String> {
    val root = facts.rootDir.absoluteFile.normalize()
    return facts.moduleDirs.mapNotNull { (moduleDir, module) ->
        val dir = facts.buildDirs[module]?.let { File(it).absoluteFile.normalize() } ?: return@mapNotNull null
        moduleDir to (if (dir.startsWith(root)) dir.relativeTo(root) else dir).invariantSeparatorsPath
    }.toMap()
}

/**
 * The modules with an entry of the test runtime classpath, or this task's test output, under their
 * build directory: a module present only at compile time or through a task is not among them.
 */
private fun runtimeModules(facts: ClasspathView): Set<String> = runCatching {
    val entries = (facts.classpathFiles() + facts.testOutputFiles()).map { it.absoluteFile.normalize().path }
    facts.buildDirs.filterValues { dir ->
        val prefix = File(dir).absoluteFile.normalize().path + File.separator
        entries.any { it.startsWith(prefix) }
    }.keys
}.getOrDefault(emptySet())

/**
 * The build directory of the module whose directory holds [path] (the longest match; the root
 * module only for a path under its own `src`), or null when none does.
 */
internal fun compiledOutputOf(path: String, facts: ClasspathView, moduleDirs: Map<String, String> = facts.moduleDirs): String? {
    val module = ClasspathScope.ownerOf(path, moduleDirs)?.second
        ?: moduleDirs[""]?.takeIf { path.startsWith("src/") }
        ?: return null
    return facts.buildDirs[module]
}

/**
 * Of [pathNames], those a capturing test JVM may have read as a source file: a JVM that read
 * `pkg/utils.kt` touched `pkg.utils`, which no compiled class carries. All of them when the map
 * cannot say: no map, no touches recorded, or a JVM whose touches are incomplete.
 */
private fun readAsSource(mapDir: File?, pathNames: Collection<String>, letterCase: LetterCase): Set<String> = runCatching {
    val touched = touchedNames(mapDir)?.mapTo(HashSet(), letterCase::fold) ?: return pathNames.toSet()
    pathNames.filterTo(mutableSetOf()) {
        val name = letterCase.fold(it)
        // A dotted Kotlin file name: `Platform.jvm.kt` is read as `pkg.Platform.jvm`, named `pkg.Platform_jvm`.
        val fileStart = name.lastIndexOf('.') + 1
        name in touched || touched.any { touch ->
            touch.length == name.length && touch.regionMatches(0, name, 0, fileStart) &&
                touch.substring(fileStart).replace('.', '_') == name.substring(fileStart)
        }
    }
}.getOrDefault(pathNames.toSet())

/** Every class name the map at [mapDir] recorded a touch of; null when it cannot say, so [readAsSource] counts all of them. */
private fun touchedNames(mapDir: File?): Set<String>? = runCatching {
    val map = io.github.zeuspizza.yoriwake.agent.select.MapReader.read(mapDir ?: return null)
    val touches = map.firstTouches() + map.namedTouches()
    if (!map.isUsable || touches.isEmpty() ||
        touches.any { it.className() == io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FIRST_TOUCH_ANY }
    ) {
        null
    } else {
        touches.mapTo(HashSet()) { it.className() }
    }
}.getOrNull()

/**
 * The paths of [namings] (each path to the names of it an own resource holds) that only resources
 * no test JVM read name: every resource holding one of its names lies under [rootDir], is not an
 * own jar's manifest, a source file or a multi-release variant, and is not read in the map at
 * [mapDir], which recorded every JVM's reads; no file a JVM did read holds one of the names now;
 * and no test runs code in a JVM the agent cannot see. Empty when any of that is unknown.
 */
private fun unreadNamings(namings: Map<String, List<String>>, artifacts: TaskArtifacts, rootDir: File, mapDir: File?, letterCase: LetterCase): Set<String> {
    if (namings.isEmpty() || mapDir == null || artifacts.runsCodeInUnobservedJvms()) return emptySet()
    val found = artifacts.ownResourceLocations(namings.values.flatten().distinct()) ?: return emptySet()
    val root = rootDir.absoluteFile.toPath().normalize()
    // Root-relative as the map records reads. Null for one outside the root; for an own jar's
    // manifest, whose reads by the JDK's loader the map does not keep as reads; for a source file,
    // which a jar's reader records by class name; and for a multi-release variant, read under its
    // base name.
    fun relative(location: String): String? {
        val archive = location.substringBefore("!/")
        val entry = location.substringAfter("!/", "")
        if (entry == "META-INF/MANIFEST.MF" || entry.startsWith("META-INF/versions/")) return null
        if (SOURCE_SUFFIXES.any(location::endsWith)) return null
        val path = File(archive).absoluteFile.toPath().normalize()
        if (!path.startsWith(root) || path == root) return null
        return root.relativize(path).joinToString("/") + location.removePrefix(archive)
    }
    val locations = namings.mapValues { (_, names) ->
        names.flatMap { name -> found[name]?.takeIf { it.isNotEmpty() } ?: return emptySet() }.map { relative(it) ?: return emptySet() }
    }
    val reads = PathIgnore.recordedReads(mapDir) ?: return emptySet()
    val read = PathIgnore.readLocations(reads, locations.values.flatten().distinct(), letterCase)
    val unread = locations.filterValues { it.none(read::contains) }
    // A test can read another copy of the same text: the resource's source, a root file the build
    // copies, an archive's entry. Any file a JVM read that holds one of the names keeps them all.
    val readFiles = reads.filter { it != AgentContract.FIRST_TOUCH_ANY }.map { row ->
        // The archive's path in this platform's form, its entry as recorded.
        val archive = row.substringBefore("!/")
        File(rootDir, archive).path + row.removePrefix(archive)
    }
    if (unread.isEmpty() || artifacts.anyHolds(readFiles, unread.keys.flatMap(namings::getValue).distinct())) return emptySet()
    return unread.keys
}

private fun looseSource(kept: PathIgnore.Kept) = kept.default && kept.entry == PathIgnore.LOOSE_SOURCE

internal val SOURCE_SUFFIXES = listOf(".java", ".kt", ".groovy", ".scala")

/**
 * The change set with what [ignore] declares, an IDE's state, what [notReadByTests] declares, and
 * other modules' sources removed, computed at execution time. The classpath part keeps every path
 * whenever the classpath or its classes cannot be established. A path a default entry matches
 * also stays unless the map at [mapDir] recorded every test JVM's reads and [taskInputs] answers
 * none ([PathIgnore.gated]).
 */
internal fun scopedChange(
    changed: List<String>,
    facts: ClasspathView,
    notReadByTests: List<String> = emptyList(),
    ignore: PathIgnore.Declaration? = null,
    mapDir: File? = null,
    /** The bases the change set was taken against, each an earlier text of a build file; none keeps every build file. */
    bases: List<String> = emptyList(),
    /** Changed paths whose earlier text no base holds: the working tree's drift since the capture. */
    moved: Set<String> = emptySet(),
    /** The test task's input files under the root beyond its classpath and test classes, root-relative. */
    taskInputs: () -> List<String> = { emptyList() },
    /** Each Kotlin source git pairs as moved, to the path it moved from ([ChangeDetection.movedKotlinSources]). */
    movedFrom: Map<String, String> = emptyMap(),
    /** Where the step's log goes. */
    report: (String) -> Unit = {},
    /** Whether `otherModulesStrict` is on: no other module's file is left out as one the task cannot reach. */
    otherModulesStrict: Boolean = false,
    /** Which paths are an IDE's state, no change; see [NotRead.ideStateFilter]. */
    isIdeState: (String) -> Boolean = NotRead::isIdeState,
    /** How the project's file system tells names apart, which decides whether a read is one of a changed path. */
    letterCase: LetterCase = LetterCase.of(facts.rootDir),
): ScopedChange {
    // The build may name a module's directory in another letter case than the changed paths, which would then lie in no module of it.
    val spelling = DirectorySpelling(changed, letterCase)
    @Suppress("NAME_SHADOWING") val facts = spelling.of(facts)
    @Suppress("NAME_SHADOWING") val ignore = ignore?.spelledAs(spelling)
    // The same artifacts `establish` builds, so a path this task's classes name is kept. Lazy: most
    // change sets have no path to ask about.
    val artifacts by lazy {
        TaskArtifacts(facts.classpathFiles(), facts.buildDirs.values, facts.testOutputFiles(), moduleBuildDir = moduleBuildDirs(facts))
    }
    // A file a tracked link leads to is changed at the link's place too, as if it lay there.
    val linked = LinkedPaths.of(facts.rootDir, changed, letterCase)
    if (linked.isNotEmpty()) {
        report(
            "counts ${linked.size} changed file(s) at the place of a link that leads to them as well: " +
                linked.entries.take(5).joinToString { (name, path) -> "$path as $name" } + if (linked.size > 5) ", ..." else ""
        )
    }
    val applied = PathIgnore.gated(
        PathIgnore.apply(
            changed + linked.keys, ignore, facts::handedPaths,
            // git knows no file at a link's place, which is no evidence against it.
            judged = { candidates -> mapDir?.let { UntrackedUnread.judge(facts.rootDir, it, bases, changed, candidates - linked.keys, letterCase = letterCase) } },
            loose = { candidates -> ignore?.looseSources?.judge(facts.rootDir, bases, candidates - linked.keys, mapDir, letterCase = letterCase).orEmpty() },
        ) { candidates ->
            // A changed file a class names is found under another letter case too; a directory's or a tool's name would be in too many classes.
            val inAnyCase = if (letterCase.ignored()) candidates.intersect(changed.toSet()) else emptySet()
            artifacts.pathsNamedInClasses(candidates - inAnyCase, TaskArtifacts.Naming.FILE_NAME) +
                artifacts.pathsNamedInClasses(inAnyCase, TaskArtifacts.Naming.FILE_NAME, ignoringCase = true)
        },
        { mapDir?.let { PathIgnore.recordsEveryJvm(it) } ?: false },
        taskInputs,
        unobservedJvms = { artifacts.runsCodeInUnobservedJvms() },
    )
    val declared = NotRead.declared(notReadByTests)
    val leftOut = applied.ignored.associateBy { it.path }
    fun addsNothing(name: String, path: String): Boolean {
        val owner = ClasspathScope.ownerOf(name, facts.moduleDirs)
        val ignored = leftOut[path]
        return when {
            declared(path) || isIdeState(path) -> true
            // Named by its class, which another name in its own module does not change.
            ignored == null -> SOURCE_SUFFIXES.any(path::endsWith) && owner == ClasspathScope.ownerOf(path, facts.moduleDirs)
            // What the build declares of a file holds for its other names; what a default takes it for,
            // such as documentation, only for a name among no module's and no source set's files.
            else -> !ignored.default || owner == null && "src" !in name.split('/')
        }
    }
    val paths = applied.kept.filterNot { name -> linked[name]?.let { path -> addsNothing(name, path) } ?: false }
    val ideState = paths.count(isIdeState)
    val read = paths.filterNot { isIdeState(it) || declared(it) }
    // No module counts as present under otherModulesStrict, so neither scope below leaves a path out.
    val present = if (otherModulesStrict) emptySet() else modulesOnClasspath(facts)
    val rootDir = facts.rootDir
    val sourcesOpened by lazy { PathIgnore.sourcesRead(mapDir, read.filter { path -> SOURCE_SUFFIXES.any(path::endsWith) }, letterCase) }
    val looseFiles = LooseFiles(
        // A loose source kept by its own rule may still be no change by this one, which asks stricter questions.
        facts, present, ignore, applied.notIgnored.filterNot(::looseSource).mapTo(mutableSetOf()) { it.path },
        // A JVM the agent cannot see reads files no map holds.
        recordedReads = { mapDir?.takeUnless { artifacts.runsCodeInUnobservedJvms() }?.let(PathIgnore::recordedReads) },
        sourceRead = { path -> sourcesOpened?.contains(path) },
        letterCase = letterCase,
    )
    val others = ClasspathScope.Others(
        buildFiles = facts.buildFiles,
        reached = facts::reachedModules,
        // By a class source's forms or its file name alone, in a class or in a resource of the
        // build's own: a dependency knows no path of this repository. A resource hands a test a
        // path only when read, so one no test JVM read names nothing.
        named = { candidates ->
            fun looseIn(path: String) = ClasspathScope.looseDir(path, facts.moduleDirs, facts.buildFiles)
            val forms = candidates.associateWith { path ->
                (artifacts.needles(path, TaskArtifacts.Naming.CLASS_SOURCE, looseIn(path)) + path.substringAfterLast('/')).filter { it.isNotEmpty() }
            }
            val inResources = artifacts.namedInOwnResources(forms.values.flatten().distinct())
            val inClasses = artifacts.pathsNamedInClasses(candidates, TaskArtifacts.Naming.CLASS_SOURCE, letterCase.ignored(), ::looseIn) +
                artifacts.pathsNamedInClasses(candidates, TaskArtifacts.Naming.FILE_NAME, ignoringCase = letterCase.ignored())
            val byResources = candidates.filter { path -> path !in inClasses && forms.getValue(path).any { it in inResources } }
            val unread = unreadNamings(byResources.associateWith { path -> forms.getValue(path).filter { it in inResources } }, artifacts, rootDir, mapDir, letterCase)
            inClasses + (byResources - unread)
        },
        refusal = { path, module, buildFile ->
            BuildFileReach.refusal(
                path, module, buildFile, facts, BuildFileReach.reader(rootDir), { File(rootDir, it).isFile },
                BuildFileReach.bases(rootDir, bases, moved), letterCase,
            )
        },
        ownBuild = { dir -> BuildFileReach.SETTINGS.any { File(rootDir, "$dir/$it").exists() } },
        looseRefusal = looseFiles::refusal,
    )
    fun groovyOrScala(candidates: Collection<String>) = candidates.filter { it.endsWith(".groovy") || it.endsWith(ChangeDetection.SCALA) }
    // The Groovy and Scala sources a test JVM opened or, when the map does not say, those a resource
    // of the build's own names.
    fun opened(candidates: Collection<String>): Set<String> {
        val sources = groovyOrScala(candidates)
        if (sources.isEmpty()) return emptySet()
        PathIgnore.sourcesRead(mapDir, sources, letterCase)?.let { return it }
        val forms = sources.associateWith { path ->
            (artifacts.needles(path, TaskArtifacts.Naming.CLASS_SOURCE) + path.substringAfterLast('/')).filter { it.isNotEmpty() }
        }
        val named = artifacts.namedInOwnResources(forms.values.flatten().distinct())
        return forms.filterValues { it.any(named::contains) }.keys
    }
    val restriction = ClasspathScope.restrict(read, facts.moduleDirs, present, { candidates ->
        artifacts.pathsNamedInClasses(candidates, TaskArtifacts.Naming.CLASS_SOURCE, ignoringCase = letterCase.ignored()) + opened(candidates)
    }, others)
    val sourceSets by lazy { runCatching { facts.sourceSets() }.getOrNull() }
    val uncompiled = mutableSetOf<String>()
    val real by lazy { RealPaths(rootDir.toPath()) }
    val judged = ClasspathScope.judgeUnloadable(
        restriction.kept, facts.moduleDirs, if (otherModulesStrict) emptySet() else runtimeModules(facts) - facts.ownPath,
        ClasspathScope.Loadability(
            compiled = { path ->
                val buildDir = compiledOutputOf(path, facts)
                if (buildDir == null) null
                else CompiledNames.classesOf(rootDir, path) { _, packageName, fileName -> artifacts.classesCompiledUnder(buildDir, packageName, fileName) }
            },
            carried = artifacts::carried,
            namedInClasses = { candidates -> artifacts.pathsNamedInClasses(candidates, TaskArtifacts.Naming.CLASS_SOURCE, ignoringCase = letterCase.ignored()) },
            namedInResources = { names ->
                val found = artifacts.namedInResources(names + names.map { it.replace('.', '/') })
                names.filterTo(mutableSetOf()) { it in found || it.replace('.', '/') in found }
            },
            loaded = { names -> readAsSource(mapDir, names, letterCase) },
            readAsSource = { candidates ->
                val names = candidates.associateWith { ChangeDetection.readNames(it) }
                if (names.values.any { it.isEmpty() }) null
                else readAsSource(mapDir, names.values.flatten(), letterCase).let { read ->
                    val sources = groovyOrScala(candidates)
                    names.filterValues { it.any(read::contains) }.keys +
                        if (sources.isEmpty()) emptySet() else PathIgnore.sourcesRead(mapDir, sources, letterCase) ?: sources.toSet()
                }
            },
            handsOver = { moduleDir ->
                facts.handedPaths()?.let { handed ->
                    val classpath = facts.classpathFiles().map { it.absoluteFile.normalize() }.toSet()
                    modulesHolding(handed.filter { it.absoluteFile.normalize() !in classpath }, rootDir, mapOf(moduleDir to moduleDir), real)
                        .isNotEmpty()
                }
            },
            unobservedJvm = { artifacts.runsCodeInUnobservedJvms() },
            uncompiled = { path ->
                sourceSets?.let { sets ->
                    ClasspathScope.uncompiledNames(
                        path, ChangeDetection.packageOf(rootDir, path), facts.moduleDirs, sets,
                        facts.classpathFiles() + facts.testOutputFiles(), facts.buildDirs.values, artifacts::classesCompiledFrom,
                    )
                }?.also { uncompiled += path }
            },
            touchesComplete = { touchedNames(mapDir) != null },
        ),
    )
    val unloadable = judged.dropped
    val (neverBuilt, compiledUnloadable) = unloadable.partition { it in uncompiled }
    if (compiledUnloadable.isNotEmpty()) {
        report(
            "${compiledUnloadable.size} changed class source(s) compiled to classes no entry of this task's classpath carries, " +
                "which no class, resource or handed path of it names, are no change: " +
                compiledUnloadable.take(5).joinToString() + if (compiledUnloadable.size > 5) ", ..." else ""
        )
    }
    if (neverBuilt.isNotEmpty()) {
        report(
            "${neverBuilt.size} changed class source(s) of which no compiled class was found, whose source set's output no " +
                "entry of this task's classpath holds, which no class, resource or handed path of it names, are no change: " +
                neverBuilt.take(5).joinToString() + if (neverBuilt.size > 5) ", ..." else ""
        )
    }
    // A changed main class of a dependency (`main`, or a multiplatform `jvmMain`, `commonMain`) is
    // kept as carried on nearly every multi-module run.
    val stillChanged = judged.kept.filterKeys { path ->
        ClasspathScope.ownerOf(path, facts.moduleDirs)?.let { (dir, _) ->
            path.removePrefix("$dir/src/").substringBefore('/').let { set -> set != "main" && !set.endsWith("Main") }
        } == true
    }
    if (stillChanged.isNotEmpty()) {
        val counts = stillChanged.values.flatten().groupingBy { it }.eachCount()
        report(
            "${stillChanged.size} changed class source(s) of other modules' non-main source sets on this task's runtime " +
                "classpath still count as changes (" + counts.entries.joinToString { (reason, n) -> "$reason $n" } + "): " +
                stillChanged.entries.take(5).joinToString("; ") { (path, reasons) -> "$path: ${reasons.joinToString()}" } +
                if (stillChanged.size > 5) "; ..." else ""
        )
    }
    val compileRoots = facts.compileRoots()
    val resolved = CompiledNames.resolve(
        ChangeDetection.split(restriction.kept - unloadable.toSet(), facts.rootDir, compileRoots),
        rootDir,
        { path, packageName, fileName ->
            compiledOutputOf(path, facts)?.let { buildDir -> artifacts.classesCompiledFrom(buildDir, packageName, fileName) }
        },
        { pathNames -> readAsSource(mapDir, pathNames, letterCase) },
        movedFrom,
        { pathName -> movedNamePairable(pathName, artifacts::classesFor, mapDir?.let(CoverageDecoder::readClassDigests)) },
        compileRoots = compileRoots,
        opened = { path -> PathIgnore.sourcesRead(mapDir, listOf(path), letterCase)?.contains(path) ?: true },
    )
    if (resolved.replaced + resolved.routed > 0) {
        report(
            "named ${resolved.replaced + resolved.routed} changed file(s) by the classes compiled from them " +
                "(${resolved.dropped} name(s) no class carries dropped, ${resolved.routed} file(s) their classes alone can name): " +
                resolved.change.classPrefixes.sorted().joinToString()
        )
    }
    if (resolved.change.movedNames.isNotEmpty()) {
        report(
            "judged ${resolved.change.movedNames.size} moved Kotlin file(s) as the file they moved from: " +
                resolved.change.movedNames.entries.sortedBy { it.key }.joinToString { (moved, old) -> "$moved as $old" }
        )
    }
    val left = restriction.dropped.toSet() + unloadable
    return ScopedChange(
        resolved.change,
        restriction.dropped.size,
        ideState = ideState,
        unloadable = unloadable.size,
        offClasspath = (restriction.dropped - restriction.droppedFiles.toSet() + unloadable).distinct(),
        notReadByTests = paths.size - read.size - ideState,
        ignore = restriction.dropped.toSet().let { dropped ->
            PathIgnore.Applied(applied.kept, applied.ignored, applied.notIgnored.filterNot { looseSource(it) && it.path in dropped })
        },
        droppedFiles = restriction.droppedFiles,
        leftOutUnder = leftOutUnder(restriction.dropped + unloadable, applied.ignored, facts.moduleDirs, ignore),
        linked = linked,
        counted = paths.toSet() - left + linked.values,
        letterCase = letterCase,
    )
}

/** [ScopedChange.leftOutUnder]: by module for the [dropped] paths, by the other build or Node project for the [ignored]. */
private fun leftOutUnder(
    dropped: List<String>, ignored: List<PathIgnore.Ignored>, moduleDirs: Map<String, String>, ignore: PathIgnore.Declaration?,
): Map<String, String> {
    val byModule = dropped.mapNotNull { path -> ClasspathScope.ownerOf(path, moduleDirs)?.let { (dir, _) -> dir to path } }
    val byDefault = ignored.mapNotNull { left -> ignore?.let { PathIgnore.unhandedRoot(left, it) }?.let { dir -> dir to left.path } }
    return (byModule + byDefault).groupBy({ it.first }, { it.second }).mapValues { (_, paths) -> paths.min() }
}

/**
 * The annotation refusal, or null when no changed class can be reached through an annotation the
 * map never saw. A test that depends on a class through a framework's scan (`@Profile`,
 * `@Component`, `@ConditionalOn...`) reads its annotations without executing it, so coverage holds
 * no edge.
 *
 * [recorded] holds every own class at capture; null (an older map, or a walk that did not finish)
 * forces. A class it holds never forces here, whatever its annotations are now, and neither does
 * one that is gone: an annotation acts only through a class someone loaded or a class file someone
 * read, both of which the map records per test, and the comparison of compiled classes selects
 * those tests. A class it lacks is new: a scan can find it by listing a directory, so it forces if it
 * carries an annotation someone wrote ([Recordability.carriesOnlyCompilerWrittenAnnotations]), unless
 * its file is one of [unfound].
 *
 * A new test class this task runs is exempt, because its own tests are selected anyway, as tests
 * the map has no record of. That is a class from [ownTestClasses] that itself declares a test
 * method, or a Groovy closure of such a class that only its tests reach
 * ([closureOfFeatures]); a new helper, base class or nested configuration beside it still forces.
 */
internal fun annotationRefusal(
    prefixes: Collection<String>,
    recorded: Map<String, String>?,
    /** [Established.testClasses]: the changed sources in this task's own test output. */
    ownTestClasses: Set<String> = emptySet(),
    /** The name a class's annotations were recorded under. */
    recordedAs: (String) -> String = { it },
    /** [Established.testClassRefusals]: named in the refusal of a new class that declares a test. */
    testClassRefusals: Map<String, String> = emptyMap(),
    /** [Established.unfound] as [establish] judged it; a Kotlin file is judged only after this. */
    unfound: UnfoundClasses.Verdict = UnfoundClasses.Verdict.NONE,
    classesOf: (String) -> List<Pair<String, ByteArray>>?,
): InlineWidening? = runCatching {
    fun refuse(kind: RefusalKind, name: String, why: String) = InlineWidening.refuse(
        "$name $why. A test that reads annotations, as a framework's scan does, never executes " +
            "the class and coverage records no edge to it. The whole suite runs.",
        scanExhausted = false,
        kind = kind,
        detail = name,
    )
    for (prefix in prefixes.sorted()) {
        if (recorded == null) {
            return@runCatching refuse(
                RefusalKind.ANNOTATIONS_UNRECORDED, prefix,
                "changed and the map records no annotations, so whether they changed cannot be established",
            )
        }
        val classes = classesOf(prefix)
            ?: return@runCatching InlineWidening.refuse(
                INLINE_SCAN_REFUSAL,
                scanExhausted = true,
                kind = RefusalKind.SCAN_REFUSED,
                detail = "no compiled class could be established for $prefix",
            )
        for ((name, bytes) in classes) {
            val compilerWritten = Recordability.carriesOnlyCompilerWrittenAnnotations(bytes)
                ?: return@runCatching InlineWidening.refuse(
                    INLINE_SCAN_REFUSAL,
                    scanExhausted = true,
                    kind = RefusalKind.SCAN_REFUSED,
                    detail = "the annotations of $name could not be read",
                )
            if (recordedAs(name) in recorded) continue
            if (prefix in ownTestClasses && Recordability.declaresTestMethod(bytes)) continue
            if (prefix in ownTestClasses && closureOfFeatures(name, bytes, prefix, classes)) continue
            if (compilerWritten) continue
            if (prefix in unfound.unfound) continue
            val notExempt = testClassRefusals[prefix]?.takeIf { Recordability.declaresTestMethod(bytes) }
            return@runCatching refuse(
                RefusalKind.ANNOTATIONS_UNRECORDED, name,
                "is new and carries annotations the map did not record" +
                    notExempt?.let { "; the new-test exemption does not apply: $it" }.orEmpty() +
                    unfound.reasons[prefix]?.let { "; $it" }.orEmpty(),
            )
        }
    }
    null
}.getOrElse {
    InlineWidening.refuse(
        INLINE_SCAN_REFUSAL,
        scanExhausted = true,
        kind = RefusalKind.SCAN_REFUSED,
        detail = it.toString(),
    )
}

/**
 * Whether [name] is a Groovy closure of the test class [prefix] that only its tests reach: the
 * outer class declares a test method, and no class compiled from its source names any class as an
 * annotation's `Class` value. Spock runs a closure so named (an `@IgnoreIf` or `@Requires`
 * condition) at discovery, before any test. Any such value rules the exemption out, not only one
 * naming [name]: adding a condition renumbers the file's closures, so a recorded name can come to
 * hold the condition while the body closure it used to be turns up new.
 */
private fun closureOfFeatures(
    name: String,
    bytes: ByteArray,
    prefix: String,
    classes: List<Pair<String, ByteArray>>,
): Boolean {
    if (!name.startsWith("$prefix$") || !Recordability.isGroovyClosure(bytes)) return false
    val outer = classes.firstOrNull { it.first == prefix }?.second ?: return false
    if (!Recordability.declaresTestMethod(outer)) return false
    return classes.all { (_, each) -> Recordability.annotationClassValues(each)?.isEmpty() == true }
}

/** Whether [name] is a class the source behind [prefix] compiles to; mirrors `classesFor`, wider. */
internal fun compiledFrom(name: String, prefix: String): Boolean {
    if (name.substringBeforeLast('.', "") != prefix.substringBeforeLast('.', "")) return false
    val simple = prefix.substringAfterLast('.')
    val own = name.substringAfterLast('.')
    return own == simple || own == simple + "Kt" || own.startsWith("$simple$") ||
        own.startsWith("${simple}Kt$") || own.endsWith("$$simple")
}
