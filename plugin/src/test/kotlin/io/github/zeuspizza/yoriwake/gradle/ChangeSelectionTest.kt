package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.AbsenceCheck
import io.github.zeuspizza.yoriwake.agent.select.ChangeSet
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.InstrumentationScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.MapAge
import io.github.zeuspizza.yoriwake.gradle.capture.decideCapture
import io.github.zeuspizza.yoriwake.gradle.capture.droppedInclude
import io.github.zeuspizza.yoriwake.gradle.capture.validCaptureStamp
import io.github.zeuspizza.yoriwake.gradle.capture.widenToMapAge
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathScope
import io.github.zeuspizza.yoriwake.gradle.change.DigestSilence
import io.github.zeuspizza.yoriwake.gradle.change.DigestRule
import io.github.zeuspizza.yoriwake.gradle.change.DigestWidening
import io.github.zeuspizza.yoriwake.gradle.change.Established
import io.github.zeuspizza.yoriwake.gradle.change.INLINE_SCAN_REFUSAL
import io.github.zeuspizza.yoriwake.gradle.change.InlineWidening
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.ScopedChange
import io.github.zeuspizza.yoriwake.gradle.change.accountedFor
import io.github.zeuspizza.yoriwake.gradle.change.annotationRefusal
import io.github.zeuspizza.yoriwake.gradle.change.compareDigests
import io.github.zeuspizza.yoriwake.gradle.change.constantHolderRefusal
import io.github.zeuspizza.yoriwake.gradle.change.digestRule
import io.github.zeuspizza.yoriwake.gradle.change.establish
import io.github.zeuspizza.yoriwake.gradle.change.establishAfterWidening
import io.github.zeuspizza.yoriwake.gradle.change.movedNamePairable
import io.github.zeuspizza.yoriwake.gradle.change.ownTestClassesByBytes
import io.github.zeuspizza.yoriwake.gradle.change.provableAsJudged
import io.github.zeuspizza.yoriwake.gradle.change.refusedAsJudged
import io.github.zeuspizza.yoriwake.gradle.change.widenForInlining
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.classpathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.isClasspathLike
import io.github.zeuspizza.yoriwake.gradle.facts.modulesOnClasspath
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import io.github.zeuspizza.yoriwake.gradle.facts.reachesOutsideModule
import io.github.zeuspizza.yoriwake.gradle.facts.resolvedProjectDependencies
import io.github.zeuspizza.yoriwake.gradle.report.Json
import io.github.zeuspizza.yoriwake.gradle.report.selectionShare
import io.github.zeuspizza.yoriwake.gradle.report.writeExplanation
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

// The parts of the change-selection support that need no real Gradle build.
class ChangeSelectionTest {

    private fun change(prefixes: Set<String> = emptySet(), unmappable: List<String> = emptyList()) =
        ChangeDetection.Change(prefixes, unmappable)

    private fun scoped(
        prefixes: Set<String> = emptySet(),
        unmappable: List<String> = emptyList(),
        dropped: Int = 0,
    ) = ScopedChange(change(prefixes, unmappable), dropped)

    private fun established() = Established(emptySet(), emptySet())

    private fun declaring(file: File, packageName: String) {
        file.parentFile.mkdirs()
        file.writeText("package $packageName\nclass Thing\n")
    }

    @Test
    fun `a multiplatform module contributes its own packages, not only its siblings'`(
        @TempDir dir: File,
    ) {
        // A multiplatform module has neither a SourceSetContainer nor `src/main/*`. A scope made
        // only of siblings' packages would write a map for classes it never saw, which is worse
        // than declining.
        val root = ProjectBuilder.builder().withProjectDir(dir).build()
        val core = ProjectBuilder.builder()
            .withName("core").withParent(root).withProjectDir(File(dir, "core")).build()
        ProjectBuilder.builder()
            .withName("integration").withParent(root).withProjectDir(File(dir, "integration")).build()

        declaring(File(dir, "core/src/jvmMain/kotlin/own/jvm/Thing.kt"), "own.jvm")
        declaring(File(dir, "core/src/commonMain/kotlin/own/common/Shared.kt"), "own.common")
        declaring(File(dir, "integration/src/main/kotlin/other/pkg/Sibling.kt"), "other.pkg")

        val scope = InstrumentationScope.derive(projectFacts(core, null).sourceDirs)

        assertContains(scope, "own.jvm", "the JVM target's own packages are missing from $scope")
        // commonMain too: a JVM target compiles both, and a scope holding only one of them
        // describes half of what the task runs.
        assertContains(scope, "own.common", "the shared source set is missing from $scope")
        // The union is build-global, so the sibling stays.
        assertContains(scope, "other.pkg")
    }

    @Test
    fun `a multiplatform module this plugin cannot scope is not attached to`(@TempDir dir: File) {
        // The attach gate must agree with the scope: a module that attaches but contributes none
        // of its own packages writes a map for classes it never saw.
        val root = ProjectBuilder.builder().withProjectDir(dir).build()
        val unscopable = ProjectBuilder.builder()
            .withName("unscopable").withParent(root).withProjectDir(File(dir, "unscopable")).build()
        val intermediate = ProjectBuilder.builder()
            .withName("intermediate").withParent(root)
            .withProjectDir(File(dir, "intermediate")).build()

        File(dir, "unscopable/src/jvmTest/kotlin").mkdirs()
        // The JVM half of the main sources is an intermediate source set.
        File(dir, "intermediate/src/androidAndJvmMain/kotlin").mkdirs()
        File(dir, "intermediate/src/jvmTest/kotlin").mkdirs()

        assertTrue(YoriwakePlugin.hasJvmTarget(unscopable), "it does have JVM tests")
        assertFalse(
            YoriwakePlugin.canAttachMultiplatform(unscopable),
            "a module with no <target>Main source directory contributes none of its own packages, "
                + "so attaching to it would scope it from directories that are not its own",
        )
        assertTrue(
            YoriwakePlugin.canAttachMultiplatform(intermediate),
            "an intermediate source set is still this module's own main sources",
        )
    }

    @Test
    fun `a multiplatform module with no JVM target is not mistaken for one that has`(
        @TempDir dir: File,
    ) {
        // The attach condition. A module with no JVM target has no JVM tests to select, so it must
        // decline by name rather than attach and silently do nothing.
        val root = ProjectBuilder.builder().withProjectDir(dir).build()
        val jvm = ProjectBuilder.builder()
            .withName("jvm").withParent(root).withProjectDir(File(dir, "jvm")).build()
        val native = ProjectBuilder.builder()
            .withName("native").withParent(root).withProjectDir(File(dir, "native")).build()

        File(dir, "jvm/src/jvmMain/kotlin").mkdirs()
        File(dir, "native/src/nativeMain/kotlin").mkdirs()
        File(dir, "native/src/commonMain/kotlin").mkdirs()
        // Main sources in an intermediate source set (`androidAndJvmMain`), so the only directory
        // with the `jvm` prefix is the test one.
        val testsOnly = ProjectBuilder.builder()
            .withName("testsOnly").withParent(root).withProjectDir(File(dir, "testsOnly")).build()
        File(dir, "testsOnly/src/androidAndJvmMain/kotlin").mkdirs()
        File(dir, "testsOnly/src/jvmTest/kotlin").mkdirs()

        assertTrue(YoriwakePlugin.hasJvmTarget(jvm), "a module with src/jvmMain has a JVM target")
        assertTrue(
            YoriwakePlugin.hasJvmTarget(testsOnly),
            "a module whose only jvm-prefixed directory is src/jvmTest still has JVM tests to select",
        )

        assertFalse(
            YoriwakePlugin.hasJvmTarget(native),
            "a module with only native and common sources has no JVM target this plugin can see",
        )
    }

    @Test
    fun `a change set that emptied because everything was off the classpath is accounted for`() {
        // The exception to "empty forces". The files really did change and every one of them was
        // a class source of a module this task's JVM cannot load.
        val accounted = accountedFor(
            paths = listOf("lib/src/main/java/com/acme/Lib.java"),
            scoped = scoped(dropped = 1),
        )

        assertTrue(accounted)
    }

    @Test
    fun `git having nothing to say is not the same as everything being explained`() {
        // The default base is HEAD, so committing and then testing yields an empty diff, which
        // must not read as "nothing needs to run".
        assertFalse(accountedFor(paths = emptyList(), scoped = scoped()))
    }

    @Test
    fun `a changed path nothing names keeps the change set unaccounted for`() {
        // A CI workflow no class or build script names may still be read: found by a pattern,
        // walked to, or listed in another file.
        val accounted = accountedFor(
            paths = listOf("lib/src/main/java/com/acme/Lib.java", ".github/workflows/ci.yml"),
            scoped = scoped(unmappable = listOf(".github/workflows/ci.yml"), dropped = 1),
        )

        assertFalse(accounted)
    }

    @Test
    fun `a changed class left in the set means it was not fully explained`() {
        val accounted = accountedFor(
            paths = listOf("core/src/main/java/com/acme/Thing.java"),
            scoped = scoped(prefixes = setOf("com.acme.Thing")),
        )

        assertFalse(accounted)
    }

    private val base = ChangeDetection.Base("base0000", "an explicit base")

    @Test
    fun `a map with no stamp refuses, and no map at all keeps the base`() {
        // A stampless map has an unknown age: selecting against the unwidened base misses every
        // change between the capture and the base. With no map the run forces anyway.
        val refused = widenToMapAge(base, null, mapPresent = true, dropped = null) { _, _ -> error("git was asked") }
        assertEquals(RefusalKind.STAMP_ABSENT, (refused as MapAge.Unknown).kind)
        assertEquals(MapAge.Known(base), widenToMapAge(base, null, mapPresent = false, dropped = null) { _, _ -> null })
    }

    @Test
    fun `a map that dropped the records of an include refuses, and one that kept them all does not`() {
        val scope = { includes: List<String> -> EffectiveScope(includes, emptyList()).serialize() }
        assertEquals("*.core.*", droppedInclude("com.acme.app\n*.core\n", scope(listOf("com.acme.app.*", "*.core.*"))))
        assertEquals("*", droppedInclude("com.acme.app\n", scope(listOf("com.acme.app.*", "*"))))
        assertEquals("*", droppedInclude("com.acme.app\n", scope(emptyList())))
        // A scope appended by a later capture counts as the first does.
        assertEquals("org.b.*", droppedInclude("org.a\n", scope(listOf("org.a.*")) + scope(listOf("org.b.*"))))
        assertEquals(null, droppedInclude("com.acme.app\norg.gen\n", scope(listOf("com.acme.app.*", "org.gen.*"))))
        assertEquals(null, droppedInclude(null, scope(listOf("com.acme.app.*", "*.core.*"))))
        assertEquals(null, droppedInclude("com.acme.app\n", null))
        // Slashes read as dots now; the prefix an earlier release cut from them kept no class.
        assertEquals(null, droppedInclude("com.acme.app\n", scope(listOf("com/acme/app/**"))))
        assertEquals("com/acme/app/*", droppedInclude("com/acme/app/\n", scope(listOf("com/acme/app/*"))))
        // JaCoCo matches nothing for an include that starts with a space, and its map must not refuse for ever.
        assertEquals(null, droppedInclude("com.acme.app\n org.gen\n", scope(listOf("com.acme.app.*", " org.gen.*"))))

        val refused = widenToMapAge(base, "abc1234", mapPresent = true, dropped = "*.core.*") { _, _ -> base.ref }
        assertEquals(RefusalKind.MAP_RECORDS_INCOMPLETE, (refused as MapAge.Unknown).kind)
        assertContains(refused.reason, "`*.core.*`")
    }

    @Test
    fun `a stamp is widened to, refused when unrelatable, and left alone when it is the base`() {
        val widened = widenToMapAge(base, "abc1234", mapPresent = true, dropped = null) { _, _ -> "anc0000" }
        assertEquals("anc0000", (widened as MapAge.Known).base.ref)
        val unrelatable = widenToMapAge(base, "abc1234", mapPresent = true, dropped = null) { _, _ -> null }
        assertEquals(RefusalKind.STAMP_UNRELATABLE, (unrelatable as MapAge.Unknown).kind)
        assertEquals(MapAge.Known(base, "abc1234"), widenToMapAge(base, "abc1234", mapPresent = true, dropped = null) { _, _ -> base.ref })
    }

    @Test
    fun `a quote or a backslash in a reason does not produce broken JSON`() {
        // The reason is free prose; hand-rolled JSON (the plugin adds no dependency to a foreign
        // build) is only safe if it escapes.
        assertEquals("""a \"quoted\" name""", Json.escape("""a "quoted" name"""))
        assertEquals("""C:\\path""", Json.escape("""C:\path"""))
    }

    @Test
    fun `the decision is written where something other than a person can read it`(@TempDir dir: File) {
        val decision = io.github.zeuspizza.yoriwake.agent.select.Selector.decide(
            io.github.zeuspizza.yoriwake.agent.select.MapReader.read(File(dir, "absent")),
            ChangeSet.of(listOf("com.acme.Thing"), emptyList()),
            emptyList(),
        )

        writeExplanation(dir, ":core:test", "HEAD~1", scoped(prefixes = setOf("com.acme.Thing")), established(), decision)

        val json = File(dir, YoriwakePlugin.EXPLANATION_FILE).readText()
        assertContains(json, """"version": 1""")
        assertContains(json, """"task": ":core:test"""")
        assertContains(json, """"base": "HEAD~1"""")
        assertContains(json, """"fullRun": true""")
        assertContains(json, """"changedClasses": 1""")
    }

    private fun bytesOf(name: String): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream(name.replace('.', '/') + ".class")) {
            "no class file for $name"
        }.use { it.readBytes() }

    @Test
    fun `a constant whose recorded value is unchanged does not force`() {
        // The rule asks whether a constant changed, not whether one exists; the broader question
        // forces on method changes that touch no constant.
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasConstant"
        val recorded = mapOf(name to Recordability.constantDigest(bytesOf(name))!!)

        val refusal = constantHolderRefusal(setOf(name), recorded) { prefix ->
            listOf(prefix to bytesOf(prefix))
        }

        assertNull(refusal, "the recorded value is identical, so nothing was copied anywhere new")
    }

    @Test
    fun `a constant whose recorded value differs still forces`() {
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasConstant"

        val refusal = constantHolderRefusal(setOf(name), mapOf(name to "LIMIT=999")) { prefix ->
            listOf(prefix to bytesOf(prefix))
        }

        assertNotNull(refusal)
        assertTrue(refusal.forces)
        assertContains(refusal.refusal!!, "differs from the one the map was captured under")
    }

    @Test
    fun `a constant the map never recorded forces, because absence is not proof`() {
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasConstant"

        val refusal = constantHolderRefusal(setOf(name), mapOf("some.other.Class" to "X=1")) { prefix ->
            listOf(prefix to bytesOf(prefix))
        }

        assertNotNull(refusal)
        assertContains(refusal.refusal!!, "the map did not record")
    }

    @Test
    fun `a changed class that declares a compile-time constant refuses to narrow`() {
        val refusal = constantHolderRefusal(setOf("io.github.zeuspizza.yoriwake.gradle.fixtures.HasConstant")) { prefix ->
            listOf(prefix to bytesOf(prefix))
        }

        assertNotNull(refusal)
        assertTrue(refusal.forces)
        assertFalse(refusal.scanExhausted, "a constant holder is not an exhausted scan")
        assertContains(refusal.refusal!!, "declares a compile-time constant")
    }

    @Test
    fun `a static final field computed at runtime is not a compile-time constant`() {
        // The exact question is the ConstantValue attribute, not the modifiers. A field initialised
        // in <clinit> is read from the holder at runtime, so coverage does record the edge.
        val refusal = constantHolderRefusal(setOf("io.github.zeuspizza.yoriwake.gradle.fixtures.HasComputedField")) { prefix ->
            listOf(prefix to bytesOf(prefix))
        }

        assertNull(refusal)
    }

    @Test
    fun `a changed class whose bytecode could not be found refuses rather than narrowing`() {
        // classesFor answers null when it could not look; collapsing that to false would narrow on
        // bytecode nobody had read.
        val refusal = constantHolderRefusal(setOf("com.acme.Thing")) { null }

        assertNotNull(refusal)
        assertTrue(refusal.forces)
        assertTrue(refusal.scanExhausted)
        assertEquals(INLINE_SCAN_REFUSAL, refusal.refusal)
    }

    @Test
    fun `a lookup that throws refuses rather than narrowing`() {
        // A throw must not read as "nothing declares a constant".
        val refusal = constantHolderRefusal(setOf("com.acme.Thing")) { error("disk gone") }

        assertNotNull(refusal)
        assertTrue(refusal.forces)
        assertEquals(INLINE_SCAN_REFUSAL, refusal.refusal)
    }

    private fun stamp(dir: File, value: String) =
        File(dir, CoverageDecoder.CAPTURE_COMMIT_FILE).also { it.parentFile.mkdirs() }.writeText(value)

    @Test
    fun `a full run whose map would learn nothing does not instrument`(@TempDir dir: File) {
        stamp(dir, "0123456789abcdef")

        val decision = decideCapture(dir, mapUsable = true, fullRun = true, learnable = emptySet())

        assertFalse(decision.capture)
        assertTrue(decision.mapCurrent)
    }

    @Test
    fun `a full run with something to learn instruments`(@TempDir dir: File) {
        stamp(dir, "0123456789abcdef")

        val decision = decideCapture(dir, mapUsable = true, fullRun = true, learnable = setOf("com.acme.Thing"))

        assertTrue(decision.capture)
        assertFalse(decision.mapCurrent)
    }

    @Test
    fun `a narrowed run never instruments, whatever the map knows`(@TempDir dir: File) {
        stamp(dir, "0123456789abcdef")

        assertFalse(decideCapture(dir, true, fullRun = false, learnable = setOf("com.acme.Thing")).capture)
        assertFalse(decideCapture(dir, true, fullRun = false, learnable = emptySet()).capture)
    }

    @Test
    fun `a stamp that is not a commit hash is not an age, so the map is not current`(@TempDir dir: File) {
        // widenBaseToMapAge does not widen on a stamp that is not a sha, so the capture decision
        // must not call such a map current, or it is never refreshed. In CI the stamp comes from a
        // restored cache.
        stamp(dir, "not-a-sha\n")

        val decision = decideCapture(dir, mapUsable = true, fullRun = true, learnable = emptySet())

        assertFalse(decision.mapCurrent, "a corrupt stamp is an unknown age, never a current map")
        assertTrue(decision.capture)
    }

    @Test
    fun `both readers agree on which stamps are ages`() {
        assertEquals("0123456", validCaptureStamp(" 0123456\n"))
        assertNull(validCaptureStamp("not-a-sha"))
        assertNull(validCaptureStamp(""))
        assertNull(validCaptureStamp(null))
    }

    @Test
    fun `an unusable map with a leftover stamp is not a current map`(@TempDir dir: File) {
        // A map MapReader refuses still has its capture-commit file beside it; read as current, it
        // would never be rebuilt.
        stamp(dir, "0123456789abcdef")

        val decision = decideCapture(dir, mapUsable = false, fullRun = true, learnable = emptySet())

        assertFalse(decision.mapCurrent)
        assertTrue(decision.capture, "an unreadable map must be rebuilt by the next full run")
    }

    /** A map of two JVMs, one per test, recorded in the given modes. */
    private fun recordedIn(dir: File, vararg modes: String) {
        stamp(dir, "0123456789abcdef")
        File(dir, AgentContract.POSITIONS_FILE).writeText(
            modes.indices.joinToString("") { "run/worker-$it\t1\t[engine:junit-jupiter]/[class:T$it]/[method:m()]\n" }
        )
        File(dir, AgentContract.JVM_MODE_FILE).writeText(
            modes.withIndex().joinToString("") { (i, mode) -> "run/worker-$i\t$mode\n" }
        )
    }

    @Test
    fun `a full run over a map recorded in isolation, wholly or in part, does not instrument`(@TempDir dir: File) {
        for (modes in listOf(arrayOf("isolated", "isolated"), arrayOf("isolated", "shared"))) {
            recordedIn(dir, *modes)

            val decision = decideCapture(dir, mapUsable = true, fullRun = true, learnable = setOf("com.acme.Thing"))

            assertFalse(decision.capture, "a fallback would overwrite a map recorded ${modes.toList()}")
            assertFalse(decision.mapCurrent)
            assertContains(decision.reason, "leaves it alone and nothing is instrumented")
        }
    }

    @Test
    fun `a full run over a map recorded in isolation names the flags as the host spells them`(@TempDir dir: File) {
        recordedIn(dir, "isolated", "isolated")

        val gradle = decideCapture(dir, mapUsable = true, fullRun = true, learnable = setOf("com.acme.Thing"))
        val maven = decideCapture(dir, mapUsable = true, fullRun = true, learnable = setOf("com.acme.Thing")) { "-D$it" }

        assertContains(gradle.reason, "Only a run without -Pyoriwake.select updates it; pass -Pyoriwake.isolatedCapture there")
        assertContains(maven.reason, "Only a run without -Dyoriwake.select updates it; pass -Dyoriwake.isolatedCapture there")
        assertFalse("-P" in maven.reason, maven.reason)
    }

    @Test
    fun `a full run over a shared map, or an unusable one labelled isolated, still instruments`(@TempDir dir: File) {
        recordedIn(dir, "shared", "shared")
        assertTrue(decideCapture(dir, mapUsable = true, fullRun = true, learnable = setOf("com.acme.Thing")).capture)

        recordedIn(dir, "isolated", "isolated")
        assertTrue(
            decideCapture(dir, mapUsable = false, fullRun = true, learnable = setOf("com.acme.Thing")).capture,
            "a map selection cannot read holds nothing isolation could keep, so a full run rebuilds it",
        )
    }

    @Test
    fun `the capture decision is written where yoriwakeExplain's readers can see it`(@TempDir dir: File) {
        val decision = io.github.zeuspizza.yoriwake.agent.select.Selector.decide(
            io.github.zeuspizza.yoriwake.agent.select.MapReader.read(File(dir, "absent")),
            ChangeSet.of(listOf("com.acme.Thing"), emptyList()),
            emptyList(),
        )

        writeExplanation(
            dir, ":core:test", "HEAD~1", scoped(prefixes = setOf("com.acme.Thing")), established(),
            decision, InlineWidening.widened(emptyList(), emptySet()),
            decideCapture(dir, mapUsable = false, fullRun = true, learnable = setOf("com.acme.Thing")),
        )

        val json = File(dir, YoriwakePlugin.EXPLANATION_FILE).readText()
        assertContains(json, """"capture": true""")
        assertContains(json, """"mapCurrent": false""")
        assertContains(json, """"captureReason": "running everything, so this run also captures""")
    }

    private val nested = mapOf("" to ":", "a" to ":a", "a/b" to ":a:b", "c" to ":c")

    @Test
    fun `a change in a nested module is outside its parent, so the parent resolves`() {
        // `:a:b` sits inside `:a`, so a raw path-prefix test would read its file as belonging to
        // `:a`, skip resolution and drop `:a:b`'s change as off-classpath.
        assertTrue(
            reachesOutsideModule("a", ":a", listOf("a/b/src/main/java/X.java"), nested),
            "a change in the nested module :a:b is not a change inside :a",
        )
    }

    @Test
    fun `a change in the module's own directory does not make it resolve`() {
        // Resolving is the most expensive step of selection, and a change entirely inside this
        // module cannot need it.
        assertFalse(reachesOutsideModule("a", ":a", listOf("a/src/main/java/X.java"), nested))
    }

    @Test
    fun `the nested module itself owns its own files`() {
        assertFalse(reachesOutsideModule("a/b", ":a:b", listOf("a/b/src/main/java/X.java"), nested))
    }

    @Test
    fun `a sibling module is outside`() {
        assertTrue(reachesOutsideModule("a", ":a", listOf("c/src/main/java/X.java"), nested))
    }

    @Test
    fun `a change in a nested module the build spells in another letter case reaches outside`() {
        assertTrue(reachesOutsideModule("a", ":a", listOf("a/b/src/main/java/X.java"), mapOf("a" to ":a", "A/B" to ":a:b")))
        assertFalse(reachesOutsideModule("a", ":a", listOf("a/c/src/main/java/X.java"), mapOf("a" to ":a", "A/B" to ":a:b")))
    }

    @Test
    fun `a path no module owns is not inside this module either`() {
        // A file at the repository root belongs to no module's directory. Unknown resolves to the
        // expensive, complete answer, as everything unknown does here.
        assertTrue(reachesOutsideModule("a", ":a", listOf("README.md"), nested))
    }

    @Test
    fun `a directory whose name merely starts with this module's is not inside it`() {
        // `a-extras/` is not `a/`.
        assertTrue(reachesOutsideModule("a", ":a", listOf("a-extras/src/main/java/X.java"),
            nested + mapOf("a-extras" to ":a-extras")))
    }

    @Test
    fun `a root project whose directory is the repository root always resolves`() {
        assertTrue(reachesOutsideModule("", ":", listOf("a/src/main/java/X.java"), nested))
    }

    @Test
    fun `a Windows-separated path is attributed to the same module`() {
        assertFalse(reachesOutsideModule("a", ":a", listOf("a\\src\\main\\java\\X.java"), nested))
    }

    @Test
    fun `nothing changed means nothing outside, so nothing is resolved`() {
        assertFalse(reachesOutsideModule("a", ":a", emptyList(), nested))
    }

    @Test
    fun `explain names which refusal it was, so nobody has to match English for it`(@TempDir dir: File) {
        // `constant-unrecorded` is fixed by recapturing and `constant-changed` is not, so the
        // refusals carry distinct tokens rather than prose.
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasConstant"
        val unrecorded = constantHolderRefusal(setOf(name), emptyMap()) { p -> listOf(p to bytesOf(p)) }!!
        val changed = constantHolderRefusal(setOf(name), mapOf(name to "not-the-digest")) { p ->
            listOf(p to bytesOf(p))
        }!!

        assertEquals(RefusalKind.CONSTANT_UNRECORDED, unrecorded.refusalKind)
        assertEquals(RefusalKind.CONSTANT_CHANGED, changed.refusalKind)

        val decision = io.github.zeuspizza.yoriwake.agent.select.Selector.decide(
            io.github.zeuspizza.yoriwake.agent.select.MapReader.read(File(dir, "absent")),
            ChangeSet.of(listOf(name), emptyList()),
            emptyList(),
        )
        writeExplanation(dir, ":core:test", "HEAD~1", scoped(prefixes = setOf(name)), established(),
            decision, changed)

        val json = File(dir, YoriwakePlugin.EXPLANATION_FILE).readText()
        assertContains(json, """"refusalKind": "constant-changed"""")
        assertTrue(
            json.contains(""""refusalDetail": "$name""""),
            "the per-branch detail belongs in its own field, not concatenated into the sentence: $json",
        )
    }

    @Test
    fun `a selection share never carries a decimal comma`() {
        // The share must print with a dot whatever the default locale (Italian prints "3,7%").
        // Tested here because `-Duser.language` does not reach the Gradle daemon.
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.ITALY)
            assertEquals("(3.7%)", selectionShare(29, 792))
            assertEquals("(100.0%)", selectionShare(1, 1))
            // A map with no known tests is 0%, not a division by zero.
            assertEquals("(0.0%)", selectionShare(0, 0))
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }

    @Test
    fun `a private constant does not force the whole suite`() {
        // javac copies a constant only into code that can reference it, so a private one (such as
        // serialVersionUID) has no stale consumer elsewhere.
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasPrivateConstant"

        // Both the branches that force on a public holder: an unrecorded digest, and one that moved.
        assertNull(
            constantHolderRefusal(setOf(name), emptyMap()) { p -> listOf(p to bytesOf(p)) },
            "an unrecorded PRIVATE constant still cannot reach a consumer",
        )
        assertNull(
            constantHolderRefusal(setOf(name), mapOf(name to "not-the-digest")) { p ->
                listOf(p to bytesOf(p))
            },
            "a private constant that genuinely moved still cannot reach a consumer",
        )
    }

    // A private constant can still escape through a field write; two shapes remain known limits.

    @Test
    fun `a private constant cached into a field forces, which closes the measured miss`() {
        // The value leaves the class inside a cached object, so no consumer names the holder and
        // no coverage edge reaches it.
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasCachedPrivateConstant"

        val changed = constantHolderRefusal(setOf(name), mapOf(name to "not-the-digest")) { p ->
            listOf(p to bytesOf(p))
        }
        assertNotNull(changed, "a private constant whose value moved, and did escape, must force")
        assertEquals(RefusalKind.CONSTANT_CHANGED, changed.refusalKind)
        assertEquals(name, changed.refusalDetail)

        // The visibility check must not suppress the unrecorded-digest branch.
        val unrecorded = constantHolderRefusal(setOf(name), emptyMap()) { p -> listOf(p to bytesOf(p)) }
        assertNotNull(unrecorded)
        assertEquals(RefusalKind.CONSTANT_UNRECORDED, unrecorded.refusalKind)
    }

    @Test
    fun `a private constant that escaped but did not move still does not force`() {
        // An exact digest match is still the only thing that licenses skipping.
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasCachedPrivateConstant"
        val recorded = mapOf(name to Recordability.constantDigest(bytesOf(name))!!)

        assertNull(
            constantHolderRefusal(setOf(name), recorded) { p -> listOf(p to bytesOf(p)) },
            "the recorded value is identical, so nothing was copied anywhere new",
        )
    }

    @Test
    fun `a private constant that escapes only by return does not force -- a KNOWN LIMIT`() {
        // A known limit: the value leaves through a method return and writes no field, so no rule
        // keyed on a field write can see it.
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasReturnedPrivateConstant"

        assertNull(
            constantHolderRefusal(setOf(name), mapOf(name to "not-the-digest")) { p ->
                listOf(p to bytesOf(p))
            },
        )
    }

    @Test
    fun `serialVersionUID beside a same-valued field does not force`() {
        // A value-matching rule cannot tell `counter = 1L` from the serial's own `1L`, so this
        // forces the moment the carve-out by name is missing.
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasSerialAndSameValueField"

        assertNull(
            constantHolderRefusal(setOf(name), mapOf(name to "not-the-digest")) { p ->
                listOf(p to bytesOf(p))
            },
            "serialVersionUID is read reflectively; no compile-time copy and no field write carries it out",
        )
    }

    @Test
    fun `one non-private constant still forces, whatever else the class declares`() {
        // Per class, not per constant: the digest covers the whole class and cannot tell which
        // constant moved.
        val mixed = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasMixedConstants"

        val refusal = constantHolderRefusal(setOf(mixed), mapOf(mixed to "not-the-digest")) { p ->
            listOf(p to bytesOf(p))
        }
        assertNotNull(refusal, "a class with a public constant must still force")
        assertEquals(RefusalKind.CONSTANT_CHANGED, refusal.refusalKind)
    }

    @Test
    fun `a class the scan could not read still forces, private or not`() {
        // `declaresEscapableConstant` answers false on unparseable bytecode (unsafe), but such a
        // class fails `classesOf` or `declaresConstant` first and forces there.
        assertNotNull(
            constantHolderRefusal(setOf("com.acme.Unreadable"), emptyMap()) { null },
            "a class that could not be established must force",
        )
    }

    @Test
    fun `a scan that could not finish is a different kind from a constant that moved`() {
        val refusal = constantHolderRefusal(setOf("com.acme.Gone"), emptyMap()) { null }!!

        assertEquals(RefusalKind.SCAN_REFUSED, refusal.refusalKind)
        assertTrue(refusal.scanExhausted)
    }

    @Test
    fun `a build with no SMAP signal is not reported as a spent budget`(@TempDir dir: File) {
        // Kotlin output with no SMAP anywhere is not a spent budget; no number can change it.
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val output = File(dir, "core/build/classes").also { it.mkdirs() }
        File(output, "io/github/zeuspizza/yoriwake/gradle/fixtures").mkdirs()
        File(output, "io/github/zeuspizza/yoriwake/gradle/fixtures/InlinesNothing.class").writeBytes(
            checkNotNull(
                javaClass.classLoader
                    .getResourceAsStream("io/github/zeuspizza/yoriwake/gradle/fixtures/InlinesNothing.class")
            ).use { it.readBytes() }
        )

        val widening = widenForInlining(
            listOf("io.github.zeuspizza.yoriwake.gradle.fixtures.KotlinShapes"),
            ClasspathFacts(
                rootDir = dir,
                moduleDirs = mapOf("core" to ":core"),
                buildDirs = mapOf(":core" to File(dir, "core/build").absolutePath),
                declared = project.provider { setOf(":core") },
                compileTime = project.files(),
                ownPath = ":core",
                testOutputs = project.files(output),
                classpath = project.files(output),
            ),
            recordedAnnotations = emptyMap(),
        )

        assertTrue(widening.forces)
        assertEquals(RefusalKind.SMAP_ABSENT, widening.refusalKind)
        assertNotNull(widening.refusalDetail, "the refusal that forces forever must name its cause")

        val decision = io.github.zeuspizza.yoriwake.agent.select.Selector.decide(
            io.github.zeuspizza.yoriwake.agent.select.MapReader.read(File(dir, "absent")),
            ChangeSet.of(listOf("io.github.zeuspizza.yoriwake.gradle.fixtures.KotlinShapes"), emptyList()),
            emptyList(),
        )
        writeExplanation(dir, ":core:test", "HEAD~1",
            scoped(prefixes = setOf("io.github.zeuspizza.yoriwake.gradle.fixtures.KotlinShapes")), established(),
            decision, widening)

        val json = File(dir, YoriwakePlugin.EXPLANATION_FILE).readText()
        assertContains(json, """"refusalKind": "smap-absent"""")
        assertFalse(
            json.contains(""""refusalDetail": null"""),
            "the one refusal that forces on every build of a project reported no detail at all: $json",
        )
    }

    @Test
    fun `explain names which kind of full run this was`(@TempDir dir: File) {
        // `reason` is prose; readers that need to know why a run forced match the token instead.
        val decision = io.github.zeuspizza.yoriwake.agent.select.Selector.decide(
            io.github.zeuspizza.yoriwake.agent.select.MapReader.read(File(dir, "absent")),
            ChangeSet.of(listOf("com.acme.Thing"), emptyList()),
            emptyList(),
        )

        writeExplanation(dir, ":core:test", "HEAD~1", scoped(prefixes = setOf("com.acme.Thing")),
            established(), decision)

        val json = File(dir, YoriwakePlugin.EXPLANATION_FILE).readText()
        assertContains(json, """"fullRunKind": "map-unusable"""")
    }

    @Test
    fun `a run that did not refuse names no kind at all`(@TempDir dir: File) {
        val decision = io.github.zeuspizza.yoriwake.agent.select.Selector.decide(
            io.github.zeuspizza.yoriwake.agent.select.MapReader.read(File(dir, "absent")),
            ChangeSet.of(listOf("com.acme.Thing"), emptyList()),
            emptyList(),
        )

        writeExplanation(dir, ":core:test", "HEAD~1", scoped(prefixes = setOf("com.acme.Thing")),
            established(), decision)

        val json = File(dir, YoriwakePlugin.EXPLANATION_FILE).readText()
        assertContains(json, """"refusalKind": null""")
        assertContains(json, """"refusalDetail": null""")
    }

    @Test
    fun `variant-aware classpath names are recognised, not just the six plain ones`() {
        // Android Gradle Plugin's classpaths are per-variant, so a fixed list of names matches none.
        listOf(
            "runtimeClasspath", "testRuntimeClasspath", "compileClasspath", "testCompileClasspath",
            "debugRuntimeClasspath", "releaseCompileClasspath", "debugUnitTestRuntimeClasspath",
            "freeStagingDebugRuntimeClasspath", "annotationProcessor", "kaptAnnotationProcessor",
        ).forEach { name ->
            assertTrue(isClasspathLike(name), "$name should be read as a classpath")
        }
        // And still narrow: resolution is not free, and these name nothing about dependencies.
        listOf("archives", "default", "implementation", "api", "coreLibraryDesugaring")
            .forEach { name ->
                assertFalse(isClasspathLike(name), "$name should not be resolved")
            }
    }

    @Test
    fun `a classpath question that could not be asked drops nothing`() {
        // Unknown must not collapse to empty, which reads as "depends on nothing" and drops every
        // sibling's change as off-classpath.
        val project = ProjectBuilder.builder().build()
        val library = File(project.projectDir, "library/build")
        library.mkdirs()
        val onClasspath = File(project.projectDir, "cache/transformed/lib.jar")
        onClasspath.parentFile.mkdirs()
        onClasspath.writeText("")

        fun facts(declared: Set<String>?) = ClasspathFacts(
            rootDir = project.projectDir,
            moduleDirs = mapOf("library" to ":library"),
            buildDirs = mapOf(":library" to library.absolutePath),
            declared = project.provider { declared },
            compileTime = project.files(),
            ownPath = ":app",
            testOutputs = project.files(),
            classpath = project.files(onClasspath),
            handed = project.provider { io.github.zeuspizza.yoriwake.gradle.wiring.HandedPaths(emptySet()) },
            closure = project.provider { emptySet() },
        )

        // Unknown -> empty -> restrict keeps everything.
        assertEquals(emptySet(), modulesOnClasspath(facts(null)))
        // A source-reading library on the classpath reads siblings by path: drop nothing.
        val konsist = File(project.projectDir, "cache/konsist-0.17.3.jar").apply { writeText("") }
        assertEquals(
            emptySet(),
            modulesOnClasspath(facts(emptySet()).copy(classpath = project.files(onClasspath, konsist))),
        )
        // Answered "none" -> the module itself is still present.
        assertContains(modulesOnClasspath(facts(emptySet())), ":app")

        val restriction = ClasspathScope.restrict(
            listOf("library/src/main/kotlin/com/acme/Lib.kt"),
            mapOf("library" to ":library"),
            emptySet(),
        ) { emptySet() }
        assertEquals(listOf("library/src/main/kotlin/com/acme/Lib.kt"), restriction.kept)
        assertEquals(emptyList(), restriction.dropped)
    }

    @Test
    fun `the init script reads the plugin's host-plugin list rather than copying it`() {
        // The host-plugin list has one home; the init script must read it, not copy it.
        val script = File("../scripts/yoriwake.init.gradle.kts").let {
            if (it.isFile) it else File("scripts/yoriwake.init.gradle.kts")
        }
        assertTrue(script.isFile, "init script not found at ${script.absolutePath}")
        val text = script.readText()
        assertContains(text, "YoriwakePlugin.HOST_PLUGINS")
        assertFalse(
            "\"com.android.library\"" in text,
            "the init script has a literal copy of the host-plugin list again",
        )
        // And Android is genuinely covered, so a later edit cannot quietly drop it.
        assertContains(YoriwakePlugin.HOST_PLUGINS, "com.android.application")
        assertContains(YoriwakePlugin.HOST_PLUGINS, "com.android.library")
        assertContains(YoriwakePlugin.HOST_PLUGINS, "com.android.kotlin.multiplatform.library")
    }

    @Test
    fun `a project dependency declared only through ksp or kapt is still seen`() {
        // kapt and KSP configurations end in neither RuntimeClasspath nor CompileClasspath and run
        // in no JavaCompile, so a `ksp(project(":codegen"))` dependency must be found another way.
        val root = ProjectBuilder.builder().build()
        val codegen = ProjectBuilder.builder().withName("codegen").withParent(root).build()
        val app = ProjectBuilder.builder().withName("app").withParent(root).build()
        val ksp = app.configurations.create("ksp")
        ksp.dependencies.add(app.dependencies.project(mapOf("path" to codegen.path)))

        val declared = resolvedProjectDependencies(app)

        assertNotNull(declared, "a declared project dependency must never read as unknown")
        assertContains(declared, codegen.path)
    }

    @Test
    fun `these configuration names are read as classpaths`() {
        listOf("kapt", "kaptDebug", "ksp", "kspDebugKotlin").forEach {
            assertTrue(isClasspathLike(it), "$it should be read as a classpath")
        }
    }

    @Test
    fun `an unknown change set resolves the classpath, an empty one does not`(@TempDir tmp: java.io.File) {
        // Empty asserts "nothing changed outside this module" and can drop a sibling's change;
        // null means unknown and must buy the complete answer.
        val rootDir = java.io.File(tmp, "root").apply { mkdirs() }
        // The user home outside the temporary directory: resolving the classpath leaves files in it
        // that Gradle holds open until the JVM exits, and Windows will not delete those.
        val root = ProjectBuilder.builder().withProjectDir(rootDir)
            .withGradleUserHomeDir(java.io.File("build/tmp/projectBuilderUserHome")).build()
        val app = ProjectBuilder.builder().withName("app").withParent(root).build()
        val codegen = ProjectBuilder.builder().withName("codegen").withParent(root).build()
        // The real plugin, so the `Test` task has the source sets and output directories
        // `classpathFacts` reads. A bare registered task has none and throws on the first of them.
        app.plugins.apply("java")
        app.dependencies.add("implementation", app.dependencies.project(mapOf("path" to codegen.path)))
        val test = app.tasks.named("test", org.gradle.api.tasks.testing.Test::class.java).get()

        val unknown = classpathFacts(app, test, changedPaths = null).declared.get()
        val empty = classpathFacts(app, test, changedPaths = emptyList()).declared.get()

        assertContains(
            assertNotNull(unknown), codegen.path,
            "an unknown change set did not resolve the classpath, so a sibling's changes can be dropped",
        )
        assertEquals(
            emptySet(), empty,
            "an empty change set paid for a resolution it asserted it did not need",
        )
    }

    @Test
    fun `one walk answers for every project in the build, and only for that build`(@TempDir tmp: java.io.File) {
        // Every module must reach the same answer whatever the evaluation order, and an included
        // build must never get the root build's module map.
        val rootDir = java.io.File(tmp, "root").apply { mkdirs() }
        val root = ProjectBuilder.builder().withProjectDir(rootDir).build()
        val app = ProjectBuilder.builder().withName("app").withParent(root).build()
        val lib = ProjectBuilder.builder().withName("lib").withParent(root).build()
        java.io.File(app.projectDir, "src/main/java").mkdirs()
        java.io.File(lib.projectDir, "src/main/kotlin").mkdirs()
        val memo = BuildMemo.of(root)

        val fromApp = projectFacts(app, memo)
        val fromLib = projectFacts(lib, memo)

        assertSame(fromApp, fromLib, "two modules of one build derived the build's facts twice")
        assertEquals(setOf("", "app", "lib"), fromApp.moduleDirs.keys)
        assertEquals(setOf(":", ":app", ":lib"), fromApp.moduleDirs.values.toSet())
        // No SourceSetContainer, as on an Android module, so the conventional directories are the
        // whole answer.
        assertTrue(
            fromApp.sourceDirs.any { it.endsWith(java.io.File("app", "src/main/java")) },
            "the conventional source directory fallback did not survive being hoisted",
        )
        assertTrue(fromApp.sourceDirs.any { it.endsWith(java.io.File("lib", "src/main/kotlin")) })

        val otherDir = java.io.File(tmp, "other").apply { mkdirs() }
        val other = ProjectBuilder.builder().withProjectDir(otherDir).build()
        assertTrue(
            projectFacts(other, BuildMemo.of(other)) !== fromApp,
            "a second build was handed the first build's module map",
        )
    }

    // The digest rule only widens: with the flag off nothing changes, and with it on nothing
    // forces a build that would not have forced.

    /** A one-module build whose output holds these classes, and a map directory beside it. */
    private fun oneModule(dir: File, vararg classes: Pair<String, ByteArray>): ClasspathFacts {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val output = File(dir, "core/build/classes").also { it.mkdirs() }
        classes.forEach { (name, bytes) ->
            val file = File(output, name.replace('.', '/') + ".class")
            file.parentFile.mkdirs()
            file.writeBytes(bytes)
        }
        return ClasspathFacts(
            rootDir = dir,
            moduleDirs = mapOf("core" to ":core"),
            buildDirs = mapOf(":core" to File(dir, "core/build").absolutePath),
            declared = project.provider { setOf(":core") },
            compileTime = project.files(),
            ownPath = ":core",
            testOutputs = project.files(output),
            classpath = project.files(output),
        )
    }

    private fun javaClassBytes(name: String, field: String, value: Int): ByteArray {
        val writer = org.objectweb.asm.ClassWriter(0)
        writer.visit(
            org.objectweb.asm.Opcodes.V1_8, org.objectweb.asm.Opcodes.ACC_PUBLIC,
            name.replace('.', '/'), null, "java/lang/Object", null,
        )
        writer.visitField(
            org.objectweb.asm.Opcodes.ACC_PUBLIC or org.objectweb.asm.Opcodes.ACC_STATIC or
                org.objectweb.asm.Opcodes.ACC_FINAL,
            field, "I", null, value,
        ).visitEnd()
        writer.visitEnd()
        return writer.toByteArray()
    }

    @Test
    fun `a class whose bytecode moved since the capture is handed to the selector apart from the change set`(
        @TempDir dir: File,
    ) {
        // `com.acme.Consumer`'s source did not change but its bytecode did, because the constant it
        // baked in moved; `git diff` cannot see that.
        val facts = oneModule(dir, "com.acme.Consumer" to javaClassBytes("com.acme.Consumer", "N", 2))
        val recorded = mapOf(
            "com.acme.Consumer" to Recordability.classDigest(
                javaClassBytes("com.acme.Consumer", "N", 1)
            ).value!!
        )

        val widening = widenForInlining(
            listOf("com.acme.Changed"), facts,
            digestRule = DigestRule(recorded, bytesAreFresh = true),
            recordedAnnotations = emptyMap(),
        )

        assertFalse(widening.forces, "a class the selector can judge must not force here")
        assertEquals(setOf("com.acme.Consumer"), widening.digest!!.added)
        assertEquals(setOf("com.acme.Consumer"), widening.changedBytes)
        assertEquals(listOf("com.acme.Changed"), widening.prefixes)
    }

    /** One method of `com.acme.Aspect`: what it returns, and whether a compiler or weaver wrote it. */
    private data class AspectMethod(val name: String, val returns: Int, val synthetic: Boolean = true, val descriptor: String = "()I")

    private val perform = AspectMethod("ajc\$inlineAccessMethod\$perform", 2)
    private val shouldSkip = AspectMethod("ajc\$inlineAccessFieldGet\$shouldSkip", 3)

    /** `com.acme.Aspect` holding [methods] in that order, as one build or another wrote them. */
    private fun aspectBytes(vararg methods: AspectMethod): ByteArray {
        val writer = org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS)
        writer.visit(org.objectweb.asm.Opcodes.V17, org.objectweb.asm.Opcodes.ACC_PUBLIC, "com/acme/Aspect", null, "java/lang/Object", null)
        for (m in methods) {
            val code = writer.visitMethod(
                org.objectweb.asm.Opcodes.ACC_PUBLIC or org.objectweb.asm.Opcodes.ACC_STATIC or
                    (if (m.synthetic) org.objectweb.asm.Opcodes.ACC_SYNTHETIC else 0),
                m.name, m.descriptor, null, null,
            )
            code.visitCode()
            code.visitLdcInsn(m.returns)
            code.visitInsn(org.objectweb.asm.Opcodes.IRETURN)
            code.visitMaxs(0, 0)
            code.visitEnd()
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    /** What a selecting run makes of `com.acme.Aspect`, recorded as [then] and compiled as [now]. */
    private fun aspectWidening(
        dir: File,
        then: ByteArray,
        now: ByteArray,
        asked: List<String> = listOf("com.acme.Changed"),
        withTable: Boolean = true,
    ) = widenForInlining(
        asked, oneModule(dir, "com.acme.Aspect" to now),
        digestRule = DigestRule(
            mapOf("com.acme.Aspect" to Recordability.classDigest(then).value!!),
            bytesAreFresh = true,
            unordered = if (withTable) mapOf("com.acme.Aspect" to Recordability.unorderedDigest(then).value!!) else null,
        ),
        recordedAnnotations = emptyMap(),
    )

    @Test
    fun `a class whose synthetic methods only changed order, with no source change, is no change`(@TempDir dir: File) {
        val widening = aspectWidening(dir, aspectBytes(perform, shouldSkip), aspectBytes(shouldSkip, perform))

        assertFalse(widening.forces)
        assertEquals(emptySet(), widening.digest!!.added)
        assertEquals(emptySet(), widening.changedBytes)
    }

    @Test
    fun `a reordered class is kept when its source changed, when a synthetic body changed, or without the table`(
        @TempDir dir: File,
    ) {
        val then = aspectBytes(perform, shouldSkip)
        val now = aspectBytes(shouldSkip, perform)
        assertEquals(
            setOf("com.acme.Aspect"), aspectWidening(File(dir, "a"), then, now, asked = listOf("com.acme.Aspect")).digest!!.added,
            "a class whose source changed is judged by its class digest",
        )
        assertEquals(
            setOf("com.acme.Aspect"), aspectWidening(File(dir, "b"), then, aspectBytes(shouldSkip, perform.copy(returns = 9))).changedBytes,
            "a changed synthetic method is a change",
        )
        assertEquals(
            setOf("com.acme.Aspect"), aspectWidening(File(dir, "c"), then, now, withTable = false).changedBytes,
            "a map captured before the table compares as it always did",
        )
    }

    @Test
    fun `a class the unordered table does not name, or this build no longer holds, stays changed`(@TempDir dir: File) {
        val then = aspectBytes(perform, shouldSkip)
        fun widening(at: File, now: Pair<String, ByteArray>, unordered: Map<String, String>) = widenForInlining(
            listOf("com.acme.Changed"), oneModule(at, now),
            digestRule = DigestRule(
                mapOf("com.acme.Aspect" to Recordability.classDigest(then).value!!), bytesAreFresh = true, unordered = unordered,
            ),
            recordedAnnotations = emptyMap(),
        )
        val unnamed = mapOf("com.acme.Other" to Recordability.unorderedDigest(then).value!!)
        assertEquals(
            setOf("com.acme.Aspect"), widening(File(dir, "a"), "com.acme.Aspect" to aspectBytes(shouldSkip, perform), unnamed).changedBytes,
            "a class the table does not name is a change",
        )
        val named = mapOf("com.acme.Aspect" to Recordability.unorderedDigest(then).value!!)
        assertEquals(
            setOf("com.acme.Aspect"),
            widening(File(dir, "b"), "com.acme.Other" to aspectBytes(count()), named).digest!!.added - "com.acme.Other",
            "a recorded class this build no longer holds is a change",
        )
    }

    private fun count() = AspectMethod("count", 1, synthetic = false)

    @Test
    fun `methods a person wrote, or a synthetic method that shares a name, keep their order`(@TempDir dir: File) {
        val count = AspectMethod("count", 1, synthetic = false)
        val total = AspectMethod("total", 4, synthetic = false)
        assertEquals(
            setOf("com.acme.Aspect"), aspectWidening(File(dir, "a"), aspectBytes(count, total), aspectBytes(total, count)).changedBytes,
            "the order of written methods is the class digest's to judge",
        )
        // Reflection's order is not specified, so a bridge keeps its place out of caution.
        val bridge = AspectMethod("count", 5, descriptor = "()Ljava/lang/Object;")
        assertEquals(
            setOf("com.acme.Aspect"), aspectWidening(File(dir, "b"), aspectBytes(count, bridge), aspectBytes(bridge, count)).changedBytes,
            "a synthetic method that shares its name with another keeps its place",
        )
    }

    @Test
    fun `a digest-derived name never reaches the change set the selector anchors on`(
        @TempDir dir: File,
    ) {
        // `Selector.isNestedUnder` uses the change set as an anchor: digest-derived names in it
        // would let an unrelated nested class certify a prefix nothing covers, skipping a test.
        // So they travel in a set of their own.
        val facts = oneModule(dir, "com.acme.Other" to javaClassBytes("com.acme.Other", "N", 2))
        val recorded = mapOf(
            "com.acme.Other" to Recordability.classDigest(
                javaClassBytes("com.acme.Other", "N", 1)
            ).value!!
        )

        val widening = widenForInlining(
            listOf("com.acme.Comment"), facts,
            digestRule = DigestRule(recorded, bytesAreFresh = true),
            recordedAnnotations = emptyMap(),
        )

        assertEquals(setOf("com.acme.Other"), widening.digest!!.added,
            "the rule stopped seeing the recompiled consumer, which is the evidence it exists for")
        assertEquals(listOf("com.acme.Comment"), widening.prefixes,
            "a digest-derived name reached the change set, which is also the anchor set for " +
                "Selector.isNestedUnder -- it can certify a prefix nothing covers and suppress a full run")
        assertEquals(setOf("com.acme.Other"), widening.changedBytes)
    }

    @Test
    fun `a class that inlined a file named by a path no class carries is still found`(@TempDir dir: File) {
        // `utils.kt` compiles to `UtilsKt`, its path name `com.acme.utils` is dropped from the
        // prefixes, and the caller's SMAP names the file by that path alone.
        fun klass(name: String, source: String, smap: String?): ByteArray {
            val writer = org.objectweb.asm.ClassWriter(0)
            writer.visit(org.objectweb.asm.Opcodes.V1_8, org.objectweb.asm.Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null)
            writer.visitSource(source, smap)
            writer.visitEnd()
            return writer.toByteArray()
        }
        val smap = listOf(
            "SMAP", "Caller.kt", "Kotlin", "*S Kotlin", "*F",
            "+ 1 Caller.kt", "com/acme/Caller.kt",
            "+ 2 utils.kt", "com/acme/utils.kt",
            "*L", "*E",
        ).joinToString("\n")
        val facts = oneModule(
            dir,
            "com.acme.UtilsKt" to klass("com.acme.UtilsKt", "utils.kt", null),
            "com.acme.Caller" to klass("com.acme.Caller", "Caller.kt", smap),
        )

        val widening = widenForInlining(
            listOf("com.acme.UtilsKt"), facts,
            recordedAnnotations = mapOf("com.acme.UtilsKt" to "", "com.acme.Caller" to ""),
            inlineSources = setOf("com.acme.utils"),
        )

        assertFalse(widening.forces, widening.refusal)
        assertEquals(setOf("com.acme.Caller"), widening.inliners)
    }

    @Test
    fun `a class whose bytecode is exactly what the map recorded is not added`(@TempDir dir: File) {
        // If everything were added, the rule would just run every test.
        val bytes = javaClassBytes("com.acme.Consumer", "N", 1)
        val facts = oneModule(dir, "com.acme.Consumer" to bytes)
        val recorded = mapOf("com.acme.Consumer" to Recordability.classDigest(bytes).value!!)

        val widening = widenForInlining(
            listOf("com.acme.Changed"), facts,
            digestRule = DigestRule(recorded, bytesAreFresh = true),
            recordedAnnotations = emptyMap(),
        )

        assertEquals(emptySet(), widening.digest!!.added)
        assertEquals(listOf("com.acme.Changed"), widening.prefixes)
        assertNull(widening.digest!!.silence, "a comparison that ran must not read as a silence")
        assertEquals(emptySet(), widening.changedBytes)
        assertFalse(widening.forces)
    }

    @Test
    fun `a class the map recorded and the output no longer holds is added, not read as unchanged`(
        @TempDir dir: File,
    ) {
        // A deletion or move: absent from the output is no evidence of a match, so it is added.
        val facts = oneModule(dir, "com.acme.Kept" to javaClassBytes("com.acme.Kept", "N", 1))
        val recorded = mapOf(
            "com.acme.Kept" to Recordability.classDigest(javaClassBytes("com.acme.Kept", "N", 1)).value!!,
            "com.acme.Deleted" to "whatever-it-was",
        )

        val widening = widenForInlining(
            listOf("com.acme.Changed"), facts,
            digestRule = DigestRule(recorded, bytesAreFresh = true),
            recordedAnnotations = emptyMap(),
        )

        assertEquals(setOf("com.acme.Deleted"), widening.digest!!.added)
        assertEquals(setOf("com.acme.Deleted"), widening.changedBytes)
        assertFalse(widening.forces)
    }

    @Test
    fun `a missing table forces, and says it was the table`(@TempDir dir: File) {
        // Nothing to compare against is not agreement: a rewritten class cannot be ruled out.
        val facts = oneModule(dir, "com.acme.Consumer" to javaClassBytes("com.acme.Consumer", "N", 1))

        for (prefixes in listOf(listOf("com.acme.Changed"), emptyList())) {
            val widening = widenForInlining(
                prefixes, facts,
                digestRule = DigestRule(recorded = null, bytesAreFresh = true),
                recordedAnnotations = emptyMap(),
            )

            assertTrue(widening.forces, "a map with no digest table narrowed on $prefixes")
            assertEquals(RefusalKind.BYTES_UNRECORDED, widening.refusalKind)
            assertEquals(DigestSilence.TABLE_ABSENT.token, widening.digest!!.silence)
        }
    }

    @Test
    fun `a walk that could not finish forces, even on an empty change set`(@TempDir dir: File) {
        // Empty, because a change set naming a class sends the inline scan into the same file first.
        val facts = oneModule(dir)
        File(dir, "core/build/classes/com/acme").mkdirs()
        File(dir, "core/build/classes/com/acme/Broken.class").writeBytes(byteArrayOf(1, 2, 3))

        val widening = widenForInlining(
            emptyList(), facts,
            digestRule = DigestRule(mapOf("com.acme.Broken" to "recorded"), bytesAreFresh = true),
            recordedAnnotations = emptyMap(),
        )

        assertTrue(widening.forces, "an unfinished walk read as agreement")
        assertEquals(RefusalKind.SCAN_EXHAUSTED, widening.refusalKind)
    }

    @Test
    fun `a class the build no longer holds is told apart from one that changed`(@TempDir dir: File) {
        val output = File(dir, "classes").also { it.mkdirs() }

        val compared = compareDigests(DigestRule(mapOf("com.acme.Gone" to "recorded"), bytesAreFresh = true), TaskArtifacts(listOf(output), emptyList(), listOf(output)))

        assertEquals(setOf("com.acme.Gone"), compared.added)
        assertEquals(setOf("com.acme.Gone"), compared.gone)
    }

    @Test
    fun `a walk that could not finish is told apart from a missing table, and neither adds anything`(
        @TempDir dir: File,
    ) {
        // Both add nothing, but the record says which: one is fixed by a capture, the other by
        // looking at a file. Asked of the comparison directly, because the inline scan refuses on
        // an unreadable class first.
        val output = File(dir, "classes").also { it.mkdirs() }
        File(output, "com/acme").mkdirs()
        File(output, "com/acme/Broken.class").writeBytes(byteArrayOf(1, 2, 3))
        val artifacts = TaskArtifacts(listOf(output), emptyList(), listOf(output))

        val refused = compareDigests(
            DigestRule(mapOf("com.acme.Broken" to "recorded"), bytesAreFresh = true), artifacts,
        )
        val absent = compareDigests(DigestRule(recorded = null, bytesAreFresh = true), artifacts)

        assertEquals(emptySet(), refused.added)
        assertEquals(emptySet(), absent.added)
        assertEquals(DigestSilence.WALK_UNREADABLE.token, refused.silence)
        assertEquals(DigestSilence.TABLE_ABSENT.token, absent.silence)
        assertNotNull(refused.detail, "a silence that names no cause sends a reader nowhere")
        assertNull(absent.detail)
    }

    @Test
    fun `the explanation carries the rule's counters and whether it ran at all`(@TempDir dir: File) {
        val bytes = javaClassBytes("com.acme.Consumer", "N", 2)
        val facts = oneModule(dir, "com.acme.Consumer" to bytes)
        val recorded = mapOf(
            "com.acme.Consumer" to Recordability.classDigest(
                javaClassBytes("com.acme.Consumer", "N", 1)
            ).value!!
        )
        val widening = widenForInlining(
            listOf("com.acme.Changed"), facts,
            digestRule = DigestRule(recorded, bytesAreFresh = false),
            recordedAnnotations = emptyMap(),
        )
        val decision = io.github.zeuspizza.yoriwake.agent.select.Selector.decide(
            io.github.zeuspizza.yoriwake.agent.select.MapReader.read(File(dir, "absent")),
            ChangeSet.of(widening.prefixes, emptyList()),
            emptyList(),
        )

        writeExplanation(dir, ":core:test", "HEAD~1", scoped(prefixes = setOf("com.acme.Changed")),
                         established(), decision, widening)
        val json = File(dir, YoriwakePlugin.EXPLANATION_FILE).readText()

        assertContains(json, """"digestOn": true""")
        assertContains(json, """"digestAdded": 1""")
        assertContains(json, """"digestRecorded": 1""")
        assertContains(json, """"digestAddedSample": ["com.acme.Consumer"]""")
        // A bare `yoriwakeExplain` digests whatever the build directory held, and the record says
        // so rather than letting a reader assume it agreed with the run.
        assertContains(json, """"digestBytesStale": true""")
    }

    @Test
    fun `an explanation with no comparison says it did not run`(@TempDir dir: File) {
        val facts = oneModule(dir, "com.acme.Consumer" to javaClassBytes("com.acme.Consumer", "N", 1))
        val widening = widenForInlining(listOf("com.acme.Changed"), facts, recordedAnnotations = emptyMap())
        val decision = io.github.zeuspizza.yoriwake.agent.select.Selector.decide(
            io.github.zeuspizza.yoriwake.agent.select.MapReader.read(File(dir, "absent")),
            ChangeSet.of(widening.prefixes, emptyList()),
            emptyList(),
        )

        writeExplanation(dir, ":core:test", "HEAD~1", scoped(prefixes = setOf("com.acme.Changed")),
                         established(), decision, widening)

        assertContains(File(dir, YoriwakePlugin.EXPLANATION_FILE).readText(), """"digestOn": false""")
    }

    @Test
    fun `a run that forces still records what the digest rule saw`(@TempDir dir: File) {
        // A forced run is where the record matters: would the digest rule have named the consumers
        // this forcing protects?
        val holder = javaClassBytes("com.acme.Holder", "LIMIT", 11)
        val facts = oneModule(dir, "com.acme.Holder" to holder)
        val recorded = mapOf(
            "com.acme.Holder" to Recordability.classDigest(
                javaClassBytes("com.acme.Holder", "LIMIT", 10)
            ).value!!
        )

        // The map records no annotations, which forces beside a comparison that ran.
        val widening = widenForInlining(
            listOf("com.acme.Holder"), facts,
            recordedConstants = emptyMap(),
            digestRule = DigestRule(recorded, bytesAreFresh = true),
            recordedAnnotations = null,
        )

        assertTrue(widening.forces, "a map with no annotations table must still force")
        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, widening.refusalKind)
        assertEquals(setOf("com.acme.Holder"), widening.digest!!.added,
            "the forced run recorded nothing about what the digest rule could see")
    }

    @Test
    fun `a constant that moved hands the classes compiled with it to the selector when the bytes were compared`(
        @TempDir dir: File,
    ) {
        // The consumer's source did not change; it was recompiled with the new value.
        val facts = oneModule(
            dir,
            "com.acme.Holder" to javaClassBytes("com.acme.Holder", "LIMIT", 11),
            "com.acme.Consumer" to javaClassBytes("com.acme.Consumer", "COPY", 11),
        )
        val recorded = mapOf(
            "com.acme.Holder" to Recordability.classDigest(javaClassBytes("com.acme.Holder", "LIMIT", 10)).value!!,
            "com.acme.Consumer" to Recordability.classDigest(javaClassBytes("com.acme.Consumer", "COPY", 10)).value!!,
        )

        val widening = widenForInlining(
            listOf("com.acme.Holder"), facts,
            recordedConstants = mapOf("com.acme.Holder" to "a-different-constant-digest"),
            digestRule = DigestRule(recorded, bytesAreFresh = true),
            recordedAnnotations = emptyMap(),
        )

        assertFalse(widening.forces, "a compared build forced on a moved constant: ${widening.refusal}")
        assertEquals(setOf("com.acme.Consumer"), widening.changedBytes)
        assertEquals(listOf("com.acme.Holder"), widening.prefixes)
    }

    @Test
    fun `a constant that moved forces when the map holds no digest table to compare the bytes with`(
        @TempDir dir: File,
    ) {
        val facts = oneModule(dir, "com.acme.Holder" to javaClassBytes("com.acme.Holder", "LIMIT", 11))

        val widening = widenForInlining(
            listOf("com.acme.Holder"), facts,
            recordedConstants = mapOf("com.acme.Holder" to "a-different-constant-digest"),
            digestRule = DigestRule(recorded = null, bytesAreFresh = true),
            recordedAnnotations = emptyMap(),
        )

        assertTrue(widening.forces, "a moved constant narrowed with nothing to name its consumers")
        assertEquals(RefusalKind.CONSTANT_CHANGED, widening.refusalKind)
        assertContains(widening.refusal!!, DigestSilence.TABLE_ABSENT.token)
    }

    @Test
    fun `a constant that moved forces when the walk over the compiled classes stopped`() {
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasConstant"
        for (silence in listOf(DigestSilence.WALK_UNREADABLE, DigestSilence.WALK_BUDGET_SPENT)) {
            val refusal = constantHolderRefusal(
                setOf(name), mapOf(name to "not-the-digest"), DigestWidening(silence = silence.token),
            ) { prefix -> listOf(prefix to bytesOf(prefix)) }

            assertEquals(RefusalKind.CONSTANT_CHANGED, refusal?.refusalKind, "after ${silence.token}")
            assertContains(refusal!!.refusal!!, silence.token)
        }
    }

    @Test
    fun `a constant the map never recorded stands down when the bytes were compared`() {
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasConstant"

        val refusal = constantHolderRefusal(setOf(name), emptyMap(), DigestWidening()) { prefix ->
            listOf(prefix to bytesOf(prefix))
        }

        assertNull(refusal, "a compared build forced on a constant the capture never held: ${refusal?.refusal}")
    }

    @Test
    fun `a constant the map never recorded forces when the bytes were not compared`() {
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasConstant"
        val silences = listOf(DigestSilence.TABLE_ABSENT, DigestSilence.WALK_UNREADABLE, DigestSilence.WALK_BUDGET_SPENT)
        for (comparison in listOf(null) + silences.map { DigestWidening(silence = it.token) }) {
            val refusal = constantHolderRefusal(setOf(name), emptyMap(), comparison) { prefix ->
                listOf(prefix to bytesOf(prefix))
            }

            assertEquals(RefusalKind.CONSTANT_UNRECORDED, refusal?.refusalKind, "after ${comparison?.silence}")
            comparison?.silence?.let { assertContains(refusal!!.refusal!!, it) }
        }
    }

    @Test
    fun `a new constant holder hands the classes compiled with it to the selector when the bytes were compared`(
        @TempDir dir: File,
    ) {
        // The holder is new since the capture, so the map holds no constant digest for it.
        val facts = oneModule(
            dir,
            "com.acme.Holder" to javaClassBytes("com.acme.Holder", "LIMIT", 11),
            "com.acme.Consumer" to javaClassBytes("com.acme.Consumer", "COPY", 11),
        )
        val recorded = mapOf(
            "com.acme.Consumer" to Recordability.classDigest(javaClassBytes("com.acme.Consumer", "COPY", 10)).value!!,
        )

        val widening = widenForInlining(
            listOf("com.acme.Holder"), facts,
            recordedConstants = emptyMap(),
            digestRule = DigestRule(recorded, bytesAreFresh = true),
            recordedAnnotations = emptyMap(),
        )

        assertFalse(widening.forces, "a compared build forced on a new holder: ${widening.refusal}")
        assertEquals(setOf("com.acme.Consumer"), widening.changedBytes)
    }

    @Test
    fun `an empty change set records what the rule saw and is handed none of it`(@TempDir dir: File) {
        // An empty change set nobody accounted for forces on its own account; digest-derived
        // prefixes must not make it non-empty and let the build narrow where it forced before.
        val facts = oneModule(dir, "com.acme.Consumer" to javaClassBytes("com.acme.Consumer", "N", 2))
        val recorded = mapOf(
            "com.acme.Consumer" to Recordability.classDigest(
                javaClassBytes("com.acme.Consumer", "N", 1)
            ).value!!
        )

        val widening = widenForInlining(
            emptyList(), facts,
            digestRule = DigestRule(recorded, bytesAreFresh = true),
            recordedAnnotations = emptyMap(),
        )

        assertEquals(emptyList(), widening.prefixes,
            "the rule handed an empty change set prefixes, which lets a forced run narrow")
        assertEquals(setOf("com.acme.Consumer"), widening.digest!!.added,
            "the run that the rule is most interesting on recorded nothing about it")
        assertEquals(setOf("com.acme.Consumer"), widening.changedBytes)
    }

    /** A class carrying [profile] as a class-level annotation value, or no annotation when null. */
    private fun profiled(name: String, profile: String?): ByteArray {
        val writer = org.objectweb.asm.ClassWriter(0)
        writer.visit(
            org.objectweb.asm.Opcodes.V1_8, org.objectweb.asm.Opcodes.ACC_PUBLIC,
            name.replace('.', '/'), null, "java/lang/Object", null,
        )
        if (profile != null) {
            writer.visitAnnotation("Lcom/acme/Profile;", true).apply {
                visit("value", profile)
                visitEnd()
            }
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    private fun annotationsOf(bytes: ByteArray) = Recordability.annotationDigest(bytes).value!!

    /** A class carrying only what kotlinc writes unasked: its metadata and a not-null parameter. */
    private fun compilerAnnotated(name: String): ByteArray {
        val writer = org.objectweb.asm.ClassWriter(0)
        writer.visit(
            org.objectweb.asm.Opcodes.V1_8, org.objectweb.asm.Opcodes.ACC_PUBLIC,
            name.replace('.', '/'), null, "java/lang/Object", null,
        )
        writer.visitAnnotation("Lkotlin/Metadata;", true).visitEnd()
        writer.visitMethod(org.objectweb.asm.Opcodes.ACC_ABSTRACT, "run", "(Ljava/lang/String;)V", null, null).apply {
            visitParameterAnnotation(0, "Lorg/jetbrains/annotations/NotNull;", false).visitEnd()
            visitEnd()
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    @Test
    fun `a changed annotation on a class the map holds does not force`() {
        // Whoever read the annotation loaded the class or opened its file, and the map holds that.
        val name = "com.acme.Service"
        val recorded = mapOf(name to annotationsOf(profiled(name, "a")))

        assertNull(annotationRefusal(setOf(name), recorded) { listOf(name to profiled(name, "b")) })
        assertNull(annotationRefusal(setOf(name), recorded) { listOf(name to profiled(name, null)) })
    }

    @Test
    fun `identical annotations do not force`() {
        val name = "com.acme.Service"
        val recorded = mapOf(name to annotationsOf(profiled(name, "a")))

        assertNull(annotationRefusal(setOf(name), recorded) { listOf(name to profiled(name, "a")) })
    }

    @Test
    fun `a map without an annotation table forces on every changed class`() {
        val name = "com.acme.Service"

        val refusal = annotationRefusal(setOf(name), null) { listOf(name to profiled(name, null)) }

        assertNotNull(refusal, "a map from before the table narrowed on annotations it never recorded")
        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, refusal.refusalKind)
    }

    @Test
    fun `a class the table does not hold forces only when someone wrote an annotation on it`() {
        // The table holds every own class, so a missing one is new since the capture. A scan can
        // find it by listing a directory, and picks it by an annotation someone wrote.
        val name = "com.acme.Added"

        assertNull(annotationRefusal(setOf(name), emptyMap()) { listOf(name to profiled(name, null)) })
        assertNull(
            annotationRefusal(setOf(name), emptyMap()) { listOf(name to compilerAnnotated(name)) },
            "a class new from a Kotlin body edit forced on the annotations the compiler wrote",
        )
        val refusal = annotationRefusal(setOf(name), emptyMap()) { listOf(name to profiled(name, "a")) }
        assertNotNull(refusal, "a new annotated class narrowed, and a test that finds it by listing is skipped")
        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, refusal.refusalKind)
        assertEquals(name, refusal.refusalDetail)
    }

    @Test
    fun `deleting an annotated class the map holds does not force`() {
        val name = "com.acme.Gone"

        assertNull(
            annotationRefusal(setOf(name), mapOf(name to annotationsOf(profiled(name, "a")))) { emptyList() },
            "every test that read the class touched it at capture, and the change selects those",
        )
    }

    @Test
    fun `a new nested class is judged by its own annotations`() {
        val outer = "com.acme.Service"
        val nested = "com.acme.Service\$Config"
        val recorded = mapOf(outer to annotationsOf(profiled(outer, "a")))

        val refusal = annotationRefusal(setOf(outer), recorded) {
            listOf(outer to profiled(outer, "b"), nested to profiled(nested, "a"))
        }

        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, refusal?.refusalKind)
        assertEquals(nested, refusal?.refusalDetail)
        assertNull(
            annotationRefusal(setOf(outer), recorded) {
                listOf(outer to profiled(outer, "b"), nested to compilerAnnotated(nested))
            }
        )
    }

    @Test
    fun `classes that cannot be established refuse rather than pass`() {
        assertEquals(
            RefusalKind.SCAN_REFUSED,
            annotationRefusal(setOf("com.acme.Service"), emptyMap()) { null }?.refusalKind,
        )
        assertEquals(
            RefusalKind.SCAN_REFUSED,
            annotationRefusal(setOf("com.acme.Service"), emptyMap()) { listOf(it to byteArrayOf(1, 2, 3)) }?.refusalKind,
        )
    }

    @Test
    fun `the annotation refusal reaches explain json by its token`(@TempDir dir: File) {
        val name = "com.acme.Service"
        val changed = annotationRefusal(setOf(name), emptyMap()) { listOf(name to profiled(name, "a")) }!!
        val decision = io.github.zeuspizza.yoriwake.agent.select.Selector.decide(
            io.github.zeuspizza.yoriwake.agent.select.MapReader.read(File(dir, "absent")),
            ChangeSet.of(listOf(name), emptyList()),
            emptyList(),
        )
        writeExplanation(dir, ":core:test", "HEAD~1", scoped(prefixes = setOf(name)), established(),
            decision, changed)

        assertContains(File(dir, YoriwakePlugin.EXPLANATION_FILE).readText(), """"refusalKind": "annotations-unrecorded"""")
    }

    @Test
    fun `widening forces on a new annotated class through the one helper every site calls`(@TempDir dir: File) {
        val name = "com.acme.Service"
        val facts = oneModule(dir, name to profiled(name, "b"))

        val added = widenForInlining(
            listOf(name), facts, inlinableSourceChanged = false,
            recordedAnnotations = emptyMap(),
        )
        val changed = widenForInlining(
            listOf(name), facts, inlinableSourceChanged = false,
            recordedAnnotations = mapOf(name to annotationsOf(profiled(name, "a"))),
        )

        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, added.refusalKind)
        assertFalse(changed.forces, "a changed annotation on a class the map holds forced: ${changed.refusal}")
    }

    // A test class whose bytes moved with no source change runs its own known tests, when its own
    // tests are all that could see it.

    @Test
    fun `a test class whose bytes moved stands for itself when it declares a test`(@TempDir dir: File) {
        val facts = oneModule(dir, "com.acme.LimitsTest" to testClass("com.acme.LimitsTest", "reads"))

        assertEquals(setOf("com.acme.LimitsTest"), ownTestClassesByBytes(facts, mapDir = File(dir, "map"), changedBytes = setOf("com.acme.LimitsTest")))
    }

    @Test
    fun `a test fixture whose bytes moved does not stand for itself`(@TempDir dir: File) {
        val facts = oneModule(dir, "com.acme.Fixture" to javaClassBytes("com.acme.Fixture", "N", 2))

        assertEquals(emptySet(), ownTestClassesByBytes(facts, mapDir = File(dir, "map"), changedBytes = setOf("com.acme.Fixture")))
    }

    @Test
    fun `a nested test class whose bytes moved does not stand for itself`(@TempDir dir: File) {
        // Its tests carry the outer class's id, so its own known tests would select none of them.
        val name = "com.acme.LimitsTest\$Inner"
        val facts = oneModule(dir, name to testClass(name, "reads"))

        assertEquals(emptySet(), ownTestClassesByBytes(facts, mapDir = File(dir, "map"), changedBytes = setOf(name)))
    }

    @Test
    fun `a test class another test extends does not stand for itself`(@TempDir dir: File) {
        // The subclass's tests run the base's methods under the subclass's id.
        val base = "com.acme.BaseTest"
        val facts = oneModule(
            dir, base to testClass(base, "reads"),
            "com.acme.ConcreteTest" to subclassOf("com.acme.ConcreteTest", base),
        )

        assertEquals(emptySet(), ownTestClassesByBytes(facts, mapDir = File(dir, "map"), changedBytes = setOf(base)))
    }

    @Test
    fun `a class outside the test output or in no output does not stand for itself`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        val main = File(dir, "core/build/classes/main").also { it.mkdirs() }
        val test = File(dir, "core/build/classes/test").also { it.mkdirs() }
        File(main, "com/acme/MainTest.class").apply { parentFile.mkdirs() }
            .writeBytes(testClass("com.acme.MainTest", "reads"))
        val facts = ClasspathFacts(
            rootDir = dir,
            moduleDirs = mapOf("core" to ":core"),
            buildDirs = mapOf(":core" to File(dir, "core/build").absolutePath),
            declared = project.provider { setOf(":core") },
            compileTime = project.files(),
            ownPath = ":core",
            testOutputs = project.files(test),
            classpath = project.files(main, test),
        )

        assertEquals(emptySet(), ownTestClassesByBytes(facts, mapDir = File(dir, "map"), changedBytes = setOf("com.acme.MainTest", "com.acme.Gone")))
    }

    @Test
    fun `a test class some test recorded is left to its recorders`(@TempDir dir: File) {
        val facts = oneModule(dir, "com.acme.LimitsTest" to testClass("com.acme.LimitsTest", "reads"))
        val map = File(dir, "map").also { it.mkdirs() }
        File(map, AgentContract.COVERAGE_FILE).writeText("SUCCESSFUL\t1\tcom.acme.LimitsTest\tt\n")
        listOf(AgentContract.POSITIONS_FILE, AgentContract.FIRST_TOUCH_FILE, AgentContract.NAMED_TOUCH_FILE)
            .forEach { File(map, it).writeText("") }
        File(map, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}")
        assertTrue(io.github.zeuspizza.yoriwake.agent.select.MapReader.read(map).isUsable)

        assertEquals(emptySet(), ownTestClassesByBytes(facts, mapDir = map, changedBytes = setOf("com.acme.LimitsTest")))
    }

    @Test
    fun `a task that runs code in JVMs the agent cannot see has no test class standing for itself`(@TempDir dir: File) {
        val facts = oneModule(dir, "com.acme.LimitsTest" to testClass("com.acme.LimitsTest", "reads"))
        // A readable jar that names nothing, so only the runner rule can leave the class out.
        val runner = File(dir, "libs/gradle-testkit-8.14.jar").apply {
            parentFile.mkdirs()
            java.util.zip.ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("META-INF/MANIFEST.MF"))
                zip.write("Manifest-Version: 1.0\n".toByteArray())
                zip.closeEntry()
            }
        }
        val withRunner = ClasspathFacts(
            rootDir = facts.rootDir, moduleDirs = facts.moduleDirs, buildDirs = facts.buildDirs, declared = facts.declared,
            compileTime = facts.compileTime, ownPath = facts.ownPath, testOutputs = facts.testOutputs,
            classpath = facts.classpath + ProjectBuilder.builder().withProjectDir(dir).build().files(runner),
        )

        assertEquals(emptySet(), ownTestClassesByBytes(withRunner, mapDir = File(dir, "map"), changedBytes = setOf("com.acme.LimitsTest")))

        // Every changed class is refused for the task, and one the inline scan added after it, whose own check stands.
        val change = ChangeDetection.Change(setOf("com.acme.LimitsTest"), emptyList())
        val before = establish({}, File(dir, "map"), change, withRunner)
        assertEquals(mapOf("com.acme.LimitsTest" to AbsenceCheck.UNOBSERVED_JVMS), before.refusedBy)
        val after = establishAfterWidening(
            before.copy(refusedBy = mapOf("com.acme.LimitsTest" to AbsenceCheck.KOTLIN)), File(dir, "map"), withRunner,
            InlineWidening.widened(listOf("com.acme.LimitsTest", "com.acme.Caller"), setOf("com.acme.Caller")), inlineOnly = emptySet(),
            change = change, unionFilter = null,
        )
        assertEquals(
            mapOf("com.acme.LimitsTest" to AbsenceCheck.KOTLIN, "com.acme.Caller" to AbsenceCheck.UNOBSERVED_JVMS), after.refusedBy,
        )
    }

    @Test
    fun `without a table of the capture's classes, each class is refused for it`(@TempDir dir: File) {
        val ordinary = "$fixtures.OrdinaryKotlin"
        val map = heldMap(dir, ordinary)
        File(map, CoverageDecoder.CLASS_DIGESTS_FILE).delete()

        val after = establishAfterWidening(
            Established(emptySet(), emptySet()), map, oneModule(dir, compiled(ordinary)),
            InlineWidening.widened(listOf(ordinary), emptySet()), inlineOnly = emptySet(),
            change = ChangeDetection.Change(emptySet(), emptyList()), unionFilter = null,
        )

        assertEquals(mapOf(ordinary to AbsenceCheck.CLASSES_UNRECORDED), after.refusedBy)
    }

    /** A class extending [base] and declaring nothing of its own. */
    private fun subclassOf(name: String, base: String): ByteArray {
        val writer = org.objectweb.asm.ClassWriter(0)
        writer.visit(org.objectweb.asm.Opcodes.V1_8, 0, name.replace('.', '/'), null, base.replace('.', '/'), null)
        writer.visitEnd()
        return writer.toByteArray()
    }

    /** A class declaring one JUnit Jupiter `@Test` method per name in [tests]. */
    private fun testClass(name: String, vararg tests: String): ByteArray {
        val writer = org.objectweb.asm.ClassWriter(0)
        writer.visit(
            org.objectweb.asm.Opcodes.V1_8, 0, name.replace('.', '/'), null, "java/lang/Object", null,
        )
        for (test in tests) {
            writer.visitMethod(0, test, "()V", null, null).apply {
                visitAnnotation("Lorg/junit/jupiter/api/Test;", true).visitEnd()
                visitCode()
                visitInsn(org.objectweb.asm.Opcodes.RETURN)
                visitMaxs(0, 1)
                visitEnd()
            }
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    @Test
    fun `a new test method in a test class this task runs does not force`() {
        val name = "com.acme.ServiceTest"
        val recorded = mapOf(name to annotationsOf(testClass(name, "a")))

        assertNull(
            annotationRefusal(setOf(name), recorded, ownTestClasses = setOf(name)) {
                listOf(name to testClass(name, "a", "b"))
            },
            "the class's own tests are selected anyway, so its annotations cannot hide one",
        )
    }

    @Test
    fun `a new test class this task runs does not force`() {
        val name = "com.acme.AddedTest"

        assertNull(annotationRefusal(setOf(name), emptyMap(), ownTestClasses = setOf(name)) {
            listOf(name to testClass(name, "a"))
        })
    }

    @Test
    fun `a new annotated test helper that declares no test still forces`() {
        // In this task's test output, but nothing selects it: a scan may be what reads it.
        val name = "com.acme.TestConfig"

        val refusal = annotationRefusal(setOf(name), emptyMap(), ownTestClasses = setOf(name)) {
            listOf(name to profiled(name, "a"))
        }

        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, refusal?.refusalKind)
        assertNull(
            annotationRefusal(
                setOf(name), mapOf(name to annotationsOf(profiled(name, "a"))), ownTestClasses = setOf(name),
            ) { listOf(name to profiled(name, "b")) },
            "a helper the map holds forced on a changed annotation",
        )
    }

    @Test
    fun `a new test class this task does not run forces on its annotations`() {
        // Another task's test class on this task's classpath: its tests are not this run's.
        val name = "com.acme.OtherTaskTest"

        val refusal = annotationRefusal(setOf(name), emptyMap(), ownTestClasses = emptySet()) {
            listOf(name to testClass(name, "a"))
        }

        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, refusal?.refusalKind)
    }

    @Test
    fun `a new nested class of a test class is judged on its own`() {
        val outer = "com.acme.ServiceTest"
        val nested = "com.acme.ServiceTest\$Config"
        val recorded = mapOf(outer to annotationsOf(testClass(outer, "a")))

        val refusal = annotationRefusal(setOf(outer), recorded, ownTestClasses = setOf(outer)) {
            listOf(outer to testClass(outer, "a", "b"), nested to profiled(nested, "a"))
        }

        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, refusal?.refusalKind)
        assertEquals(nested, refusal?.refusalDetail)
    }

    /** A Groovy closure class as groovyc writes it: its generated method carries `@Generated`. */
    private fun groovyClosure(name: String): ByteArray {
        val writer = org.objectweb.asm.ClassWriter(0)
        writer.visit(org.objectweb.asm.Opcodes.V1_8, 0, name.replace('.', '/'), null, "groovy/lang/Closure", null)
        writer.visitMethod(org.objectweb.asm.Opcodes.ACC_ABSTRACT, "doCall", "()Ljava/lang/Object;", null, null).apply {
            visitAnnotation("Lgroovy/transform/Generated;", true).visitEnd()
            visitEnd()
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    /**
     * A Spock specification with one feature, or none when [feature] is false; [condition] names a
     * closure class as the feature's `@IgnoreIf` value.
     */
    private fun spockSpec(name: String, feature: Boolean = true, condition: String? = null): ByteArray {
        val writer = org.objectweb.asm.ClassWriter(0)
        writer.visit(org.objectweb.asm.Opcodes.V1_8, 0, name.replace('.', '/'), null, "spock/lang/Specification", null)
        writer.visitMethod(org.objectweb.asm.Opcodes.ACC_ABSTRACT, "\$spock_feature_0_0", "()V", null, null).apply {
            if (feature) visitAnnotation("Lorg/spockframework/runtime/model/FeatureMetadata;", true).visitEnd()
            if (condition != null) {
                visitAnnotation("Lspock/lang/IgnoreIf;", true).apply {
                    visit("value", org.objectweb.asm.Type.getObjectType(condition.replace('.', '/')))
                    visitEnd()
                }
            }
            visitEnd()
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    @Test
    fun `a new closure in a feature of a specification this task runs does not force`() {
        // Only the specification's features reach it, and they run anyway.
        val spec = "com.acme.ServiceSpec"
        val closure = "com.acme.ServiceSpec\$__spock_feature_0_0_closure1"
        val recorded = mapOf(spec to annotationsOf(spockSpec(spec)))

        assertNull(annotationRefusal(setOf(spec), recorded, ownTestClasses = setOf(spec)) {
            listOf(spec to spockSpec(spec), closure to groovyClosure(closure))
        })
    }

    @Test
    fun `a new condition closure of a specification forces`() {
        // Spock runs an @IgnoreIf or @Requires closure at discovery, before any test.
        val spec = "com.acme.ServiceSpec"
        val closure = "com.acme.ServiceSpec\$_closure1"
        val nested = "com.acme.ServiceSpec\$_closure1\$_closure2"
        val recorded = mapOf(spec to annotationsOf(spockSpec(spec)))

        for (added in listOf(closure, nested)) {
            val refusal = annotationRefusal(setOf(spec), recorded, ownTestClasses = setOf(spec)) {
                listOf(spec to spockSpec(spec, condition = closure), added to groovyClosure(added))
            }

            assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, refusal?.refusalKind, added)
            assertEquals(added, refusal?.refusalDetail)
        }
    }

    @Test
    fun `a new closure of a specification whose source names a closure in an annotation forces`() {
        // Adding a condition renumbers the file's closures: the recorded name now holds the
        // condition, and the body closure it used to be turns up new.
        val spec = "com.acme.ServiceSpec"
        val condition = "com.acme.ServiceSpec\$__spock_feature_0_0_closure1"
        val body = "com.acme.ServiceSpec\$__spock_feature_0_0_closure2"
        val recorded = mapOf(spec to annotationsOf(spockSpec(spec)), condition to annotationsOf(groovyClosure(condition)))

        val renumbered = annotationRefusal(setOf(spec), recorded, ownTestClasses = setOf(spec)) {
            listOf(spec to spockSpec(spec, condition = condition), condition to groovyClosure(condition), body to groovyClosure(body))
        }

        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, renumbered?.refusalKind)
        assertEquals(body, renumbered?.refusalDetail)

        // A specification nested in the same file names its own condition on the class.
        val nested = "com.acme.ServiceSpec\$EdgeSpec"
        val nestedCondition = "com.acme.ServiceSpec\$EdgeSpec\$_closure1"
        val writer = org.objectweb.asm.ClassWriter(0)
        writer.visit(org.objectweb.asm.Opcodes.V1_8, 0, nested.replace('.', '/'), null, "spock/lang/Specification", null)
        writer.visitAnnotation("Lspock/lang/Requires;", true).apply {
            visit("value", org.objectweb.asm.Type.getObjectType(nestedCondition.replace('.', '/')))
            visitEnd()
        }
        writer.visitEnd()
        val withNested = recorded + (nested to annotationsOf(writer.toByteArray()))

        val fromNested = annotationRefusal(setOf(spec), withNested, ownTestClasses = setOf(spec)) {
            listOf(spec to spockSpec(spec), nested to writer.toByteArray(), nestedCondition to groovyClosure(nestedCondition))
        }

        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, fromNested?.refusalKind)
        assertEquals(nestedCondition, fromNested?.refusalDetail)
    }

    @Test
    fun `a new closure of a test class that declares no test forces`() {
        val spec = "com.acme.BaseSpec"
        val closure = "com.acme.BaseSpec\$_helper_closure1"

        val refusal = annotationRefusal(setOf(spec), emptyMap(), ownTestClasses = setOf(spec)) {
            listOf(spec to spockSpec(spec, feature = false), closure to groovyClosure(closure))
        }

        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, refusal?.refusalKind)
        assertEquals(closure, refusal?.refusalDetail)
    }

    @Test
    fun `a new closure of a class this task does not run forces`() {
        val spec = "com.acme.ServiceSpec"
        val closure = "com.acme.ServiceSpec\$__spock_feature_0_0_closure1"
        val recorded = mapOf(spec to annotationsOf(spockSpec(spec)))

        val refusal = annotationRefusal(setOf(spec), recorded, ownTestClasses = emptySet()) {
            listOf(spec to spockSpec(spec), closure to groovyClosure(closure))
        }

        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, refusal?.refusalKind)
    }

    // A file of only inline functions whose class no test ran: the classes that inlined it stand
    // in for it, so it leaves the change set the selector checks for coverage.

    private val fixtures = "io.github.zeuspizza.yoriwake.gradle.fixtures"

    private fun compiled(name: String): Pair<String, ByteArray> = name to checkNotNull(
        javaClass.classLoader.getResourceAsStream(name.replace('.', '/') + ".class")
    ) { "no class file for $name" }.use { it.readBytes() }

    /** The inline function's own class and the class that inlined it, as kotlinc compiled them. */
    private fun inlinedPair(dir: File): Pair<ClasspathFacts, Map<String, String>> {
        val fileClass = compiled("$fixtures.KotlinShapesKt")
        val facts = oneModule(dir, fileClass, compiled("$fixtures.InlinesSomethingElse"))
        // KotlinShapes.kt also declares a constant, which forces unless the map recorded it as is.
        return facts to mapOf(fileClass.first to Recordability.constantDigest(fileClass.second)!!)
    }

    /** The file class's annotations as the map recorded them, unchanged, so they force nothing. */
    private val annotations: Map<String, String> by lazy {
        val fileClass = compiled("$fixtures.KotlinShapesKt")
        mapOf(fileClass.first to Recordability.annotationDigest(fileClass.second).value!!)
    }

    /** A map captured under the fixtures' scope that held [held]. */
    private fun heldMap(dir: File, vararg held: String): File = File(dir, "map").apply {
        mkdirs()
        File(this, AgentContract.EFFECTIVE_SCOPE_FILE).writeText(
            io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope(listOf("$fixtures.*"), emptyList()).serialize() + "\n"
        )
        File(this, CoverageDecoder.CLASS_DIGESTS_FILE).writeText(held.joinToString("") { "$it\tabc\n" })
    }

    /** What [establish] and the widening say of one new class of this task's test output. */
    private fun newInTestOutput(dir: File, name: String): Pair<Established, InlineWidening> {
        val facts = oneModule(dir, compiled(name))
        val established = establish(
            {}, heldMap(dir), ChangeDetection.Change(setOf(name), emptyList(), inlinableSourceChanged = false), facts,
        )
        // Recorded as they are now, so the constant's own refusal does not answer first.
        val constants = mapOf(name to Recordability.constantDigest(compiled(name).second)!!)
        return established to widenForInlining(
            listOf(name), facts, constants, inlinableSourceChanged = false, recordedAnnotations = emptyMap(),
            ownTestClasses = established.testClasses, testClassRefusals = established.testClassRefusals,
        )
    }

    @Test
    fun `a new test class with a private constant is exempt from the annotation refusal`(@TempDir dir: File) {
        val name = "$fixtures.TestClassWithPrivateConstant"

        val (established, widening) = newInTestOutput(dir, name)

        assertEquals(setOf(name), established.testClasses)
        assertEquals(setOf(name), established.exemptTestClasses)
        assertEquals(emptyMap(), established.testClassRefusals)
        assertFalse(widening.forces, widening.refusal)
    }

    @Test
    fun `a new test class with a constant others can read forces and says the constant is why`(@TempDir dir: File) {
        val name = "$fixtures.TestClassWithSharedConstant"

        val (established, widening) = newInTestOutput(dir, name)

        assertEquals(emptySet(), established.testClasses)
        assertEquals(setOf(name), established.testClassRefusals.keys)
        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, widening.refusalKind)
        assertContains(widening.refusal!!, "the new-test exemption does not apply: $name cannot be recorded: it declares a compile-time constant")
    }

    @Test
    fun `a test-output helper with a private constant and no test is no test class of the task`(@TempDir dir: File) {
        val name = "$fixtures.HasReturnedPrivateConstant"

        val (established, _) = newInTestOutput(dir, name)

        assertEquals(emptySet(), established.testClasses)
        assertEquals(setOf(name), established.testClassRefusals.keys)
    }

    @Test
    fun `a refused helper that declares no test is not told about the new-test exemption`() {
        val name = "com.acme.TestConfig"

        val refusal = annotationRefusal(setOf(name), emptyMap(), testClassRefusals = mapOf(name to "a reason")) {
            listOf(name to profiled(name, "a"))
        }

        assertEquals(RefusalKind.ANNOTATIONS_UNRECORDED, refusal?.refusalKind)
        assertFalse("exemption" in refusal?.refusal.orEmpty(), refusal?.refusal)
    }

    private val kotlinRefusal = "it is Kotlin, whose inline members are copied into their call sites"

    // Once the scan answered, every class carrying code of a changed Kotlin source is in the change
    // set, so neither the changed class nor its inliner needs the Kotlin refusal any longer.
    @Test
    fun `after widening, a changed Kotlin class and its inliner are vouched for with the Kotlin refusal waived`(
        @TempDir dir: File,
    ) {
        val ordinary = "$fixtures.OrdinaryKotlin"
        val inliner = "$fixtures.InlinesSomethingElse"
        val facts = oneModule(dir, compiled(ordinary), compiled(inliner))
        val before = Established(
            emptySet(), emptySet(), refusals = mapOf(ordinary to kotlinRefusal), refusedBy = mapOf(ordinary to AbsenceCheck.KOTLIN),
        )

        val after = establishAfterWidening(
            before, heldMap(dir, ordinary, inliner), facts,
            InlineWidening.widened(listOf(inliner, ordinary), setOf(inliner)), inlineOnly = emptySet(),
            change = ChangeDetection.Change(emptySet(), emptyList()), unionFilter = null,
        )

        assertEquals(setOf(ordinary, inliner), after.provable)
        assertEquals(emptyMap(), after.refusals)
        assertEquals(emptyMap(), after.refusedBy)
    }

    // An inline-only file is waived only by the inliners found for it; with none, a root whose SMAP
    // was stripped cannot be told from no caller at all.
    @Test
    fun `after widening, an inline-only file keeps the Kotlin refusal`(@TempDir dir: File) {
        val ordinary = "$fixtures.OrdinaryKotlin"
        val facts = oneModule(dir, compiled(ordinary))
        val before = Established(emptySet(), emptySet(), refusals = mapOf(ordinary to kotlinRefusal))

        val after = establishAfterWidening(
            before, heldMap(dir, ordinary), facts,
            InlineWidening.widened(listOf(ordinary), emptySet()), inlineOnly = setOf(ordinary),
            change = ChangeDetection.Change(emptySet(), emptyList()), unionFilter = null,
        )

        assertEquals(emptySet(), after.provable)
        assertEquals(mapOf(ordinary to kotlinRefusal), after.refusals)
    }

    @Test
    fun `after widening, an inliner the capture did not hold is refused and named`(@TempDir dir: File) {
        val ordinary = "$fixtures.OrdinaryKotlin"
        val inliner = "$fixtures.InlinesSomethingElse"
        val facts = oneModule(dir, compiled(ordinary), compiled(inliner))

        val after = establishAfterWidening(
            Established(emptySet(), emptySet()), heldMap(dir, ordinary), facts,
            InlineWidening.widened(listOf(inliner, ordinary), setOf(inliner)), inlineOnly = emptySet(),
            change = ChangeDetection.Change(emptySet(), emptyList()), unionFilter = null,
        )

        assertEquals(setOf(ordinary), after.provable)
        assertEquals(setOf(inliner), after.refusals.keys)
        assertTrue(after.refusals.getValue(inliner).contains("the capture did not hold"))
        assertEquals(mapOf(inliner to AbsenceCheck.NEW_CLASS), after.refusedBy)
    }

    // A moved Kotlin file's lambda is a class the capture held under the old file class's name.
    @Test
    fun `after widening, an inliner the capture held under the name it moved from is vouched for`(@TempDir dir: File) {
        val ordinary = "$fixtures.OrdinaryKotlin"
        val inliner = "$fixtures.InlinesSomethingElse"
        val facts = oneModule(dir, compiled(ordinary), compiled(inliner))

        val after = establishAfterWidening(
            Established(emptySet(), emptySet()), heldMap(dir, ordinary, "pkg.FooKt\$1"), facts,
            InlineWidening.widened(listOf(inliner, ordinary), setOf(inliner)), inlineOnly = emptySet(),
            recordedAs = { if (it == inliner) "pkg.FooKt\$1" else it },
            change = ChangeDetection.Change(emptySet(), emptyList()), unionFilter = null,
        )

        assertEquals(setOf(ordinary, inliner), after.provable)
        assertEquals(emptyMap(), after.refusals)
    }

    @Test
    fun `an inline-only file whose inliners were found leaves the change set and keeps its inliners`(
        @TempDir dir: File,
    ) {
        val (facts, constants) = inlinedPair(dir)

        val widening = widenForInlining(
            listOf("$fixtures.KotlinShapes"), facts, constants,
            recordedAnnotations = annotations,
            inlinedAway = setOf("$fixtures.KotlinShapes"),
        )

        assertFalse(widening.forces, widening.refusal)
        assertEquals(listOf("$fixtures.InlinesSomethingElse"), widening.prefixes)
        assertEquals(setOf("$fixtures.KotlinShapes"), widening.accountedByInliners)
    }

    @Test
    fun `a changed file the daemon did not establish as inlined away keeps its place`(@TempDir dir: File) {
        val (facts, constants) = inlinedPair(dir)

        val widening = widenForInlining(
            listOf("$fixtures.KotlinShapes"), facts, constants, recordedAnnotations = annotations,
        )

        assertEquals(listOf("$fixtures.InlinesSomethingElse", "$fixtures.KotlinShapes"), widening.prefixes)
        assertEquals(emptySet(), widening.accountedByInliners)
    }

    @Test
    fun `an inline-only file that nothing inlined keeps its place, beside one that something did`(
        @TempDir dir: File,
    ) {
        // The scan answers for the whole change set; a file with no inliner of its own has nothing
        // to stand in for it, so its absence from coverage still forces.
        val (facts, constants) = inlinedPair(dir)

        val widening = widenForInlining(
            listOf("$fixtures.KotlinShapes", "$fixtures.Unused"), facts, constants,
            recordedAnnotations = annotations,
            inlinedAway = setOf("$fixtures.KotlinShapes", "$fixtures.Unused"),
        )

        assertEquals(listOf("$fixtures.InlinesSomethingElse", "$fixtures.Unused"), widening.prefixes)
        assertEquals(setOf("$fixtures.KotlinShapes"), widening.accountedByInliners)
    }

    @Test
    fun `an inline-only file inlined away is still a changed source to the bytes comparison`(
        @TempDir dir: File,
    ) {
        // The edit recompiles the file's class; out of the change set, its moved digest would read
        // as bytes that changed with no source behind them, and force.
        val (facts, constants) = inlinedPair(dir)
        val caller = compiled("$fixtures.InlinesSomethingElse")
        val recorded = mapOf(
            "$fixtures.KotlinShapesKt" to "the digest before the edit",
            caller.first to Recordability.classDigest(caller.second).value!!,
        )

        val widening = widenForInlining(
            listOf("$fixtures.KotlinShapes"), facts, constants,
            digestRule = DigestRule(recorded, bytesAreFresh = true),
            recordedAnnotations = annotations,
            inlinedAway = setOf("$fixtures.KotlinShapes"),
        )

        assertEquals(setOf("$fixtures.KotlinShapesKt"), widening.digest!!.added)
        assertEquals(emptySet(), widening.changedBytes)
    }

    @Test
    fun `an inline-only file whose name begins another inlined file's keeps its place`(@TempDir dir: File) {
        // `Kotlin.kt` is not inlined by a class that inlined `KotlinShapes.kt`: a name sharing its
        // start must not stand in for it, or a file nothing inlined leaves the change set.
        val (facts, constants) = inlinedPair(dir)

        val widening = widenForInlining(
            listOf("$fixtures.KotlinShapes", "$fixtures.Kotlin"), facts, constants,
            recordedAnnotations = annotations,
            inlinedAway = setOf("$fixtures.Kotlin"),
        )

        assertFalse(widening.forces, widening.refusal)
        assertTrue("$fixtures.Kotlin" in widening.prefixes, "got ${widening.prefixes}")
        assertEquals(emptySet(), widening.accountedByInliners)
    }

    @Test
    fun `a moved file class's constant is read under the name the map recorded it by`() {
        // The file class `FooMovedKt` of a moved `Foo.kt` holds what `FooKt` held at capture.
        val name = "io.github.zeuspizza.yoriwake.gradle.fixtures.HasConstant"
        val recordedAs = { n: String -> if (n == name) "pkg.FooKt" else n }
        val unchanged = mapOf("pkg.FooKt" to Recordability.constantDigest(bytesOf(name))!!)

        assertNull(constantHolderRefusal(setOf(name), unchanged, recordedAs = recordedAs) { p -> listOf(p to bytesOf(p)) })
        assertEquals(
            RefusalKind.CONSTANT_UNRECORDED,
            constantHolderRefusal(setOf(name), unchanged) { p -> listOf(p to bytesOf(p)) }?.refusalKind,
        )
        assertEquals(
            RefusalKind.CONSTANT_CHANGED,
            constantHolderRefusal(setOf(name), mapOf("pkg.FooKt" to "not-the-digest"), recordedAs = recordedAs) { p ->
                listOf(p to bytesOf(p))
            }?.refusalKind,
        )
    }

    @Test
    fun `a moved file class's annotations are read under the name the map recorded them by`() {
        val name = "com.acme.ServiceMovedKt"
        val recorded = mapOf("com.acme.ServiceKt" to annotationsOf(profiled(name, "a")))

        assertNull(annotationRefusal(setOf(name), recorded, recordedAs = { "com.acme.ServiceKt" }) { listOf(name to profiled(name, "a")) })
        assertEquals(
            RefusalKind.ANNOTATIONS_UNRECORDED,
            annotationRefusal(setOf(name), recorded) { listOf(name to profiled(name, "a")) }?.refusalKind,
        )
    }

    @Test
    fun `a moved file's path name is judged as the old file's only when no class carries it and the map never held its file class`() {
        val nothing: (String) -> List<Pair<String, ByteArray>>? = { listOf("pkg.FooMovedKt" to ByteArray(0)) }
        val classOfThatName: (String) -> List<Pair<String, ByteArray>>? = { listOf("pkg.FooMoved" to ByteArray(0)) }

        assertTrue(movedNamePairable("pkg.FooMoved", nothing, mapOf("pkg.FooKt" to "a")))
        // Another file declares a class of that name: rewriting it would hide that class's tests.
        assertFalse(movedNamePairable("pkg.FooMoved", classOfThatName, mapOf("pkg.FooKt" to "a")))
        // A map captured after the move recorded the new file class under its own name.
        assertFalse(movedNamePairable("pkg.FooMoved", nothing, mapOf("pkg.FooMovedKt" to "a")))
        assertFalse(movedNamePairable("pkg.FooMoved", nothing, null))
        assertFalse(movedNamePairable("pkg.FooMoved", { null }, mapOf("pkg.FooKt" to "a")))
    }

    @Test
    fun `a moved file's name provable under its own name is not provable as a name that was refused`() {
        val change = ChangeDetection.Change(emptySet(), emptyList(), movedNames = mapOf("pkg.FooMoved" to "pkg.Foo"))

        assertEquals(
            listOf("pkg.Foo", "pkg.Other"),
            provableAsJudged(Established(setOf("pkg.FooMoved", "pkg.Other"), emptySet()), change).sorted(),
        )
        assertEquals(
            listOf("pkg.Other"),
            provableAsJudged(
                Established(setOf("pkg.FooMoved", "pkg.Other"), emptySet(), refusals = mapOf("pkg.Foo" to "annotated")),
                change,
            ),
        )
    }

    @Test
    fun `the check that refused a moved file's class goes by the old file's name`() {
        val change = ChangeDetection.Change(emptySet(), emptyList(), movedNames = mapOf("pkg.FooMoved" to "pkg.Foo"))
        val refused = mapOf("pkg.FooMoved" to AbsenceCheck.KOTLIN, "pkg.Limits" to AbsenceCheck.CONSTANT)

        assertEquals(
            mapOf("pkg.Foo" to "kotlin", "pkg.Limits" to "constant"),
            refusedAsJudged(Established(emptySet(), emptySet(), refusedBy = refused), change),
        )
        val both = mapOf("pkg.FooMoved" to AbsenceCheck.KOTLIN, "pkg.Foo" to AbsenceCheck.ANNOTATED)
        assertEquals(
            mapOf("pkg.Foo" to "annotated"), refusedAsJudged(Established(emptySet(), emptySet(), refusedBy = both), change),
            "of two names judged as one, the first stands",
        )
    }

    @Test
    fun `a project that supplies a Scala compiler plugin is a declared dependency`() {
        val root = ProjectBuilder.builder().build()
        val plugin = ProjectBuilder.builder().withName("plugin").withParent(root).build()
        val app = ProjectBuilder.builder().withName("app").withParent(root).build()
        app.configurations.create("scalaCompilerPlugins").dependencies.add(app.dependencies.project(mapOf("path" to plugin.path)))

        assertContains(assertNotNull(resolvedProjectDependencies(app)), plugin.path)
    }
}
