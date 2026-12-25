package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.AbsenceCheck
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A new class is let through only when nothing a test JVM did could have found it: each case is the
 * passing one, `a.New` beside `a.Held`, with one thing changed.
 */
class UnfoundClassesTest {

    @TempDir
    lateinit var root: File

    private val output get() = File(root, "build/classes")
    private val map get() = File(root, "map")
    private var classpath = listOf<File>()
    private var buildDirs = mapOf<String, String>()
    private var directoriesAsked = 0
    private var moduleDirs = mapOf("" to ":")
    private var held = setOf("a.Held")
    private var unionFilter: String? = null
    private var letterCase = LetterCase.TOLD_APART
    private var change = ChangeDetection.Change(
        setOf("a.New"), emptyList(), prefixesByPath = mapOf("src/main/java/a/New.java" to setOf("a.New")),
    )

    @BeforeEach
    fun `a map of one JVM that listed nothing, and a new class beside a held one`() {
        classpath = listOf(output)
        buildDirs = mapOf(":" to File(root, "build").path)
        compile("a.Held")
        compile("a.New")
        map.mkdirs()
        table("coverage.tsv", "SUCCESSFUL\t1\ta.Held\t[class:a.T]/[method:t()]")
        table(AgentContract.MAP_SCHEMA_VERSION_FILE, "${AgentContract.MAP_SCHEMA_VERSION}")
        table(AgentContract.POSITIONS_FILE, "j\t1\t[class:a.T]/[method:t()]")
        table(AgentContract.JVM_MODE_FILE, "j\tshared")
        table(AgentContract.FIRST_TOUCH_FILE, "j\t1\ta.Held")
        table(AgentContract.NAMED_TOUCH_FILE, "j\t1\ta.Held")
        table(AgentContract.RESOURCE_TOUCH_FILE, "j\t0\trecorded\tsources")
        table(AgentContract.LISTING_TOUCH_FILE, "j\t0\trecorded\t")
        table(AgentContract.LOADED_FILE, "a.Held")
        table(AgentContract.LOADED_PROVENANCE_FILE, "full")
        table(AgentContract.LOADED_SCOPE_FILE, "a")
    }

    private fun table(name: String, vararg rows: String) = File(map, name).writeText(rows.joinToString("") { "$it\n" })

    private fun add(name: String, vararg columns: String) = File(map, name).appendText(Tsv.join(*columns) + "\n")

    private fun listed(kind: String, value: String) = add(AgentContract.LISTING_TOUCH_FILE, "j", "1", kind, value)

    private fun bytes(name: String, source: String? = name.substringAfterLast('.').substringBefore('$') + ".java", body: ClassWriter.() -> Unit = {}): ByteArray =
        ClassWriter(0).apply {
            visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null)
            if (source != null) visitSource(source, null)
            body()
            visitEnd()
        }.toByteArray()

    private fun compile(name: String, into: File = output, source: String? = name.substringAfterLast('.').substringBefore('$') + ".java", body: ClassWriter.() -> Unit = {}) =
        File(into, name.replace('.', '/') + ".class").apply { parentFile.mkdirs() }.writeBytes(bytes(name, source, body))

    /** A class with a method that loads [text] as a literal. */
    private fun literal(text: String): ClassWriter.() -> Unit = {
        visitMethod(Opcodes.ACC_STATIC, "m", "()Ljava/lang/String;", null, null).run {
            visitCode()
            visitLdcInsn(text)
            visitInsn(Opcodes.ARETURN)
            visitMaxs(1, 0)
            visitEnd()
        }
    }

    private fun facts(testOutputs: Set<File> = emptySet()): ClasspathView = object : ClasspathView {
        override val rootDir = root
        override val moduleDirs get() = this@UnfoundClassesTest.moduleDirs.also { directoriesAsked++ }
        override val buildDirs get() = this@UnfoundClassesTest.buildDirs.also { directoriesAsked++ }
        override val dependencyHomes = emptyMap<String, File>()
        override val ownPath = ":"
        override fun classpathFiles() = classpath.toSet()
        override fun testOutputFiles() = testOutputs
        override fun compileTimeFiles() = emptySet<File>()
        override fun declaredModules() = emptySet<String>()
        override fun jacocoVersion(): String? = null
        override fun jacocoSetting() = ""
        override fun testJvm(): Int? = null
        override fun agentCeiling(): String? = null
    }

    private fun judge(prefix: String = "a.New"): UnfoundClasses.Verdict =
        UnfoundClasses.judge(
            setOf(prefix), map, TaskArtifacts(classpath, buildDirs.values), change, facts(), unionFilter, held.associateWith { "digest" }, letterCase,
        )

    /** Why the class is not let through; null when it is. */
    private fun reason(prefix: String = "a.New"): String? = judge(prefix).let { verdict ->
        assertEquals(verdict.reasons.isEmpty(), prefix in verdict.unfound)
        verdict.reasons[prefix]
    }

    private fun assertFound(why: String, prefix: String = "a.New") = assertContains(reason(prefix) ?: "let through", why)

    @Test
    fun `a new class nothing could have found is let through, and one the capture held is not asked`() {
        assertEquals(setOf("a.New"), judge().newClasses)
        assertNull(reason())

        held = setOf("a.Held", "a.New")
        assertEquals(emptySet(), judge().unfound)
        assertEquals(emptyMap(), judge().reasons)
    }

    @Test
    fun `any directory listed below the root could have found it, one that is gone now included`() {
        listed(AgentContract.LISTING_DIRECTORY, "gen/exploded")
        assertFound("listed the directory gen/exploded")

        listed(AgentContract.LISTING_DIRECTORY, "build/exploded")
        assertFound("listed build/exploded, which the build writes")
    }

    @Test
    fun `an archive listed below the root could have found it, and one outside it only while it exists`() {
        listed(AgentContract.LISTING_ARCHIVE, File(root, "fat.jar").absolutePath)
        assertNull(reason(), "recorded by its absolute path, as one outside the root is, and not there")
        File(root, "fat.jar").writeText("x")
        assertFound("listed the entries of")

        table(AgentContract.LISTING_TOUCH_FILE, "j\t0\trecorded\t")
        listed(AgentContract.LISTING_ARCHIVE, "libs/own-1.2.jar")
        assertFound("listed the entries of libs/own-1.2.jar")
    }

    @Test
    fun `its class or source file asked for as a resource could have found it, and another file could not`() {
        listed(AgentContract.LISTING_NAME, "a/Newer.class")
        listed(AgentContract.LISTING_NAME, "a/BrandNew.class")
        assertNull(reason())

        listed(AgentContract.LISTING_NAME, "META-INF/versions/9/a/New.class")
        assertFound("asked for the file META-INF/versions/9/a/New.class")

        table(AgentContract.LISTING_TOUCH_FILE, "j\t0\trecorded\t")
        listed(AgentContract.LISTING_NAME, "New.java")
        assertFound("asked for the file New.java")
    }

    @Test
    fun `where the file system ignores case, a lookup or a read of its name in another letter case could have found it`() {
        fun assertOnlyThere(why: String) {
            letterCase = LetterCase.TOLD_APART
            assertNull(reason())
            letterCase = LetterCase.IGNORED
            assertFound(why)
        }
        add(AgentContract.FIRST_TOUCH_FILE, "j", "1", "A.new")
        assertOnlyThere("looked for a.New")

        table(AgentContract.FIRST_TOUCH_FILE, "j\t1\ta.Held")
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "lists/A.new.txt")
        assertOnlyThere("a file a test read names it")
    }

    @Test
    fun `a lookup that missed it, before the plan or after, could have found it`() {
        add(AgentContract.FIRST_TOUCH_FILE, "j", "1", "a.New")
        assertFound("looked for a.New")

        table(AgentContract.FIRST_TOUCH_FILE, "j\t1\ta.Held")
        add(AgentContract.NAMED_TOUCH_FILE, "j", "1", "a.New")
        assertFound("looked for a.New")
    }

    @Test
    fun `whatever could have seen every class could have found it, in any table`() {
        for ((file, row) in listOf(
            AgentContract.FIRST_TOUCH_FILE to "j\t1\t*", AgentContract.NAMED_TOUCH_FILE to "j\t1\t*",
            AgentContract.RESOURCE_TOUCH_FILE to "j\t1\tread\t*", AgentContract.LISTING_TOUCH_FILE to "j\t1\tname\t*",
            AgentContract.LISTING_TOUCH_FILE to "j\t1\tarchive\t*", AgentContract.LISTING_TOUCH_FILE to "j\t1\tdirectory\t*",
        )) {
            val before = File(map, file).readText()
            File(map, file).appendText("$row\n")
            assertFound("could have seen every class")
            File(map, file).writeText(before)
        }
        assertNull(reason())
    }

    @Test
    fun `a JVM whose listings or reads were not recorded could have found it`() {
        // Each of the two JVMs lacks one of the two records.
        add(AgentContract.JVM_MODE_FILE, "k", "shared")
        add(AgentContract.RESOURCE_TOUCH_FILE, "k", "0", "recorded", "sources")
        assertFound("were not recorded")
        add(AgentContract.LISTING_TOUCH_FILE, "k", "0", "recorded", "")
        assertNull(reason())

        add(AgentContract.JVM_MODE_FILE, "m", "shared")
        add(AgentContract.LISTING_TOUCH_FILE, "m", "0", "recorded", "")
        assertFound("were not recorded")
        add(AgentContract.RESOURCE_TOUCH_FILE, "m", "0", "recorded", "sources")
        assertNull(reason())

        add(AgentContract.POSITIONS_FILE, "l", "1", "[class:a.U]/[method:u()]")
        assertFound("were not recorded")
    }

    @Test
    fun `a table that is missing or malformed says nothing`() {
        for ((file, why) in listOf(
            AgentContract.LISTING_TOUCH_FILE to "does not record what the test JVMs listed",
            AgentContract.RESOURCE_TOUCH_FILE to "does not record what the test JVMs read",
        )) {
            val before = File(map, file).readText()
            File(map, file).appendText("j\t1\tnew-kind\tx\n")
            assertFound(why)
            File(map, file).delete()
            assertFound(why)
            File(map, file).writeText(before)
        }
        File(map, AgentContract.JVM_MODE_FILE).delete()
        assertFound("which test JVMs it holds")
        File(map, "coverage.tsv").delete()
        assertFound("could not be read")
    }

    @Test
    fun `a loaded-class list this run cannot trust, or that does not speak for the class, vouches for nothing`() {
        table(AgentContract.LOADED_SCOPE_FILE, "b")
        assertFound("does not speak for it")

        table(AgentContract.LOADED_SCOPE_FILE, "a")
        unionFilter = "another filter"
        assertFound("no loaded-class list")
    }

    @Test
    fun `an output outside the root project leaves no listing to go by`(@TempDir elsewhere: File) {
        buildDirs = buildDirs + (":lib" to File(elsewhere, "lib").path)
        assertFound("lies outside the root project")

        buildDirs = mapOf(":" to File(root, "build").path)
        compile("a.Held", into = elsewhere)
        compile("a.New", into = elsewhere)
        classpath = listOf(elsewhere)
        assertFound("the output that holds a.New lies outside")
    }

    @Test
    fun `a source file outside the root project leaves no listing to go by`() {
        change = change.copy(prefixesByPath = mapOf("../shared/a/New.java" to setOf("a.New")))
        assertFound("its source file lies outside")
    }

    @Test
    fun `an annotation a program can read could have it found, and one kept in the class file cannot`() {
        compile("a.New") { visitAnnotation("Lorg/x/Internal;", false).visitEnd() }
        assertNull(reason())

        compile("a.New") { visitField(0, "f", "I", null, null).apply { visitAnnotation("Lorg/x/Inject;", true).visitEnd() }.visitEnd() }
        assertFound("can be read at run time")
    }

    @Test
    fun `a test class of another module may carry its engine's annotations`() {
        compile("a.New") {
            visitAnnotation("Lorg/x/Tagged;", true).visitEnd()
            visitMethod(0, "t", "()V", null, null).run {
                visitAnnotation("Lorg/junit/jupiter/api/Test;", true).visitEnd()
                visitCode()
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 1)
                visitEnd()
            }
        }
        assertNull(reason())
    }

    @Test
    fun `a package with no other class the capture held may not have existed`() {
        held = setOf("b.Held")
        assertFound("no class of its package that the capture held")

        held = setOf("a.Held")
        change = change.copy(classPrefixes = setOf("a.New", "a.Held"))
        assertFound("no class of its package that the capture held")
    }

    @Test
    fun `each output that holds the class needs a held one beside it, a jar's too`() {
        val jar = File(root, "build/libs/own.jar").apply { parentFile.mkdirs() }
        val zip = { entries: List<String> ->
            ZipOutputStream(jar.outputStream()).use { out ->
                for (name in entries) {
                    out.putNextEntry(ZipEntry(name.replace('.', '/') + ".class"))
                    out.write(bytes(name.replace('/', '.').removePrefix("META-INF.versions.9.")))
                    out.closeEntry()
                }
            }
        }
        classpath = listOf(output, jar)
        zip(listOf("a.New", "b.Held"))
        assertFound("sits beside a.New")

        zip(listOf("a.New", "a.Held"))
        assertNull(reason())

        zip(listOf("a.New", "a.Held", "META-INF/versions/9/a/New"))
        assertFound("sits beside a.New")
        zip(listOf("a.New", "a.Held", "META-INF/versions/9/a/New", "META-INF/versions/9/a/Held"))
        assertNull(reason())
    }

    @Test
    fun `a class judged under the name it moved from is not let through`() {
        compile("a.NewKt", source = "New.kt")
        change = change.copy(movedNames = mapOf("a.New" to "a.Old"))
        assertFound("the file it moved from")
    }

    @Test
    fun `a class that does not say its source file is not let through`() {
        compile("a.New", source = null)
        assertFound("does not say which file")
    }

    @Test
    fun `an unchanged class that writes its name down could have found it`() {
        for (text in listOf("a.New", "a/New", "La/New;", "build/classes/a/New.class", "\u0001New.class", "src/main/java/a/New.java")) {
            compile("a.Probe", body = literal(text))
            assertFound("Probe.class names it")
        }
        compile("a.Probe") { visitAnnotation("Lorg/x/Exists;", true).run { visit("value", "a/New.class"); visitEnd() } }
        assertFound("Probe.class names it")
    }

    @Test
    fun `a longer name, a changed class and a class of a file with the same name do not name it`() {
        compile("a.Probe") {
            literal("a.Newer BrandNew.java a/News")()
        }
        assertNull(reason())

        compile("b.New")
        change = change.copy(classPrefixes = setOf("a.New", "a.Caller"))
        compile("a.Caller", body = literal("a.New"))
        compile("a.Caller\$Nested", source = "Caller.java", body = literal("a.New"))
        assertNull(reason())

        compile("b.New", body = literal("New.java"))
        assertFound("New.class names it")
    }

    @Test
    fun `a resource that names it, by its content or its own path, could have found it`() {
        val resource = File(output, "META-INF/index").apply { parentFile.mkdirs() }
        resource.writeText("a.Held\na.New\n")
        assertFound("index names it")

        resource.delete()
        File(output, "META-INF/beans/a.New").apply { parentFile.mkdirs() }.writeText("")
        assertFound("a.New names it")
    }

    @Test
    fun `a file a test read that names it could have found it, and a changed source or a file that is gone could not`() {
        val list = File(root, "docs/classes.txt").apply { parentFile.mkdirs() }
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "docs/classes.txt")
        assertNull(reason())
        list.writeText("a.Held\n")
        assertNull(reason())
        list.writeText("a.Held\na.New\n")
        assertFound("a file a test read names it")

        list.delete()
        change = change.copy(prefixesByPath = change.prefixesByPath + ("src/main/java/a/Caller.java" to setOf("a.Caller")))
        File(root, "src/main/java/a/Caller.java").apply { parentFile.mkdirs() }.writeText("import a.New;")
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "src/main/java/a/Caller.java")
        assertNull(reason())
    }

    /** What the step that vouches for absent classes makes of the change. */
    private fun established(facts: ClasspathView = facts()): Established {
        table(AgentContract.EFFECTIVE_SCOPE_FILE, EffectiveScope(listOf("a.*"), emptyList()).serialize())
        table(CoverageDecoder.CLASS_DIGESTS_FILE, "a.Held\tdigest")
        // A line to fire a probe on.
        compile("a.New") { visitAnnotation("Lorg/x/Internal;", false).visitEnd(); literal("x")() }
        return establish({}, map, change, facts)
    }

    @Test
    fun `a new class nothing could have found is vouched for, and one a test could have found is refused, saying how`() {
        assertEquals(setOf("a.New"), established().provable)

        listed(AgentContract.LISTING_DIRECTORY, "src/main/java")
        val listed = established()
        assertEquals(emptySet(), listed.provable)
        assertEquals(setOf("a.New"), listed.unfound.reasons.keys)
    }

    @Test
    fun `a class refused before the widening keeps its reason after it`() {
        listed(AgentContract.LISTING_DIRECTORY, "src/main/java")
        val before = established()

        table(AgentContract.LISTING_TOUCH_FILE, "j\t0\trecorded\t")
        val after = establishAfterWidening(
            before, map, facts(), InlineWidening.widened(listOf("a.New"), emptySet()), inlineOnly = emptySet(), change = change, unionFilter = null,
        )

        assertEquals(emptySet(), after.provable)
        assertContains(before.unfound.reasons.getValue("a.New"), "listed the directory src/main/java")
    }

    @Test
    fun `a new class of this task's own test output is not asked`() {
        assertEquals(emptySet(), established(facts(testOutputs = setOf(output))).unfound.unfound)
    }

    private fun marker(visible: Boolean = false, value: Int = 1): ClassWriter.() -> Unit =
        { visitAnnotation("Lorg/x/Marker;", visible).run { visit("value", value); visitEnd() } }

    private val kotlinMetadata: ClassWriter.() -> Unit = { visitAnnotation("Lkotlin/Metadata;", true).visitEnd() }

    /**
     * What is made of an edited class the capture held and no test loaded: [captured] is what it declared
     * then, [now] what it does, under the name [recordedAs] says.
     */
    private fun edited(
        captured: ClassWriter.() -> Unit = marker(),
        now: ClassWriter.() -> Unit = captured,
        testOutputs: Set<File> = emptySet(),
        recordedAs: String = "a.Marked",
    ): Established {
        table(AgentContract.EFFECTIVE_SCOPE_FILE, EffectiveScope(listOf("a.*"), emptyList()).serialize())
        table(CoverageDecoder.CLASS_DIGESTS_FILE, "a.Held\tdigest", "$recordedAs\tdigest")
        if (captured !== unrecorded) {
            val digest = Recordability.annotationDigest(bytes("a.Marked", body = captured)).value
            table(CoverageDecoder.ANNOTATION_DIGESTS_FILE, "a.Held\tdigest", "$recordedAs\t$digest")
        }
        compile("a.Marked") { now(); literal("edited")() }
        change = ChangeDetection.Change(
            setOf("a.Marked"), emptyList(), prefixesByPath = mapOf("src/main/java/a/Marked.java" to setOf("a.Marked")),
            movedNames = if (recordedAs == "a.Marked") emptyMap() else mapOf("a.Marked" to recordedAs),
        )
        return judgedAgain(testOutputs)
    }

    /** What is made of the change [edited] left, before the inline scan and after it. */
    private fun judgedAgain(testOutputs: Set<File> = emptySet()): Established = establishAfterWidening(
        establish({}, map, change, facts(testOutputs), unionFilter, recordedAs = change::movedFrom),
        map, facts(testOutputs), InlineWidening.widened(listOf("a.Marked"), emptySet()), inlineOnly = emptySet(),
        recordedAs = change::movedFrom, change = change, unionFilter = unionFilter,
    )

    /** Stands for a map with no annotation digests. */
    private val unrecorded: ClassWriter.() -> Unit = {}

    private fun assertJudgedByAbsence(established: Established) =
        assertEquals(setOf("a.Marked") to emptyMap(), established.provable to established.refusals)

    private fun assertRefused(why: String, established: Established) {
        assertEquals(emptySet(), established.provable)
        assertContains(established.refusals.getValue("a.Marked"), why)
        assertEquals(AbsenceCheck.ANNOTATED, established.refusedBy["a.Marked"])
    }

    @Test
    fun `an edited class annotated in its class file only is judged by its absence, a moved one and a Kotlin one too`() {
        assertJudgedByAbsence(edited())
        assertJudgedByAbsence(edited(captured = { visitTypeAnnotation(0x10000000, null, "Lorg/x/Marker;", false).visitEnd() }))
        assertJudgedByAbsence(edited(recordedAs = "a.Before"))
        assertJudgedByAbsence(edited({ kotlinMetadata(); marker()() }))
    }

    @Test
    fun `an annotation a program can read holds an edited class back, beside one it cannot too`() {
        assertRefused("@org.x.Marker, which a framework can act on", edited(marker(visible = true)))
        val both: ClassWriter.() -> Unit = { visitAnnotation("Lorg/x/Internal;", false).visitEnd(); marker(visible = true)() }
        assertRefused("@org.x.Marker, which a framework can act on", edited(both))
    }

    @Test
    fun `annotations that differ from the capture's hold an edited class back`() {
        val differ = "its annotations, or those of its members, differ from the capture's"
        assertRefused(differ, edited(captured = {}, now = marker()))
        assertRefused(differ, edited(now = marker(value = 2)))
        assertRefused(differ, edited(captured = marker(visible = true), now = marker()))
        val member: ClassWriter.() -> Unit =
            { marker()(); visitField(0, "f", "I", null, null).run { visitAnnotation("Lorg/x/Inject;", true).visitEnd(); visitEnd() } }
        assertRefused(differ, edited(now = member))
        assertRefused(differ, edited(captured = { kotlinMetadata(); marker()() }, now = marker()))
    }

    @Test
    fun `a map without the class's annotations holds it back`() {
        assertRefused("the map records no annotations", edited(captured = unrecorded, now = marker()))
        table(CoverageDecoder.ANNOTATION_DIGESTS_FILE, "a.Held\tdigest")
        assertRefused("recorded without this class", edited(captured = unrecorded, now = marker()))
    }

    @Test
    fun `an annotated class of this task's own test output is held back, since nothing asks who loaded it`() {
        assertRefused("a class of the test output", edited(testOutputs = setOf(output)))
    }

    @Test
    fun `a build file a test read, or could have, holds an edited class with an annotation back`(@TempDir elsewhere: File) {
        val reads = File(map, AgentContract.RESOURCE_TOUCH_FILE).readText()
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "docs/notes.txt")
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "build/classes/application.properties")
        assertJudgedByAbsence(edited())

        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "build/contracts.txt")
        assertRefused("a test JVM read build/contracts.txt, which the build writes", edited())

        File(map, AgentContract.RESOURCE_TOUCH_FILE).writeText(reads)
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "*")
        assertRefused("a test JVM could have seen every class", edited())

        File(map, AgentContract.RESOURCE_TOUCH_FILE).delete()
        assertRefused("does not record what the test JVMs read", edited())
        File(map, AgentContract.RESOURCE_TOUCH_FILE).writeText(reads)
        add(AgentContract.JVM_MODE_FILE, "k", "shared")
        add(AgentContract.LISTING_TOUCH_FILE, "k", "0", "recorded", "")
        assertRefused("a test JVM's listings or reads were not recorded", edited())
        File(map, AgentContract.JVM_MODE_FILE).delete()
        assertRefused("which test JVMs it holds", edited())
        table(AgentContract.JVM_MODE_FILE, "j\tshared")

        buildDirs = buildDirs + (":lib" to File(elsewhere, "lib").path)
        assertRefused("lies outside the root project", edited())
    }

    @Test
    fun `a build directory or jar a test listed holds an edited class with an annotation back, and a source directory does not`() {
        val listings = File(map, AgentContract.LISTING_TOUCH_FILE).readText()
        listed(AgentContract.LISTING_DIRECTORY, "src/main/java")
        listed(AgentContract.LISTING_DIRECTORY, "build/classes/a")
        listed(AgentContract.LISTING_DIRECTORY, "build/surefire")
        assertJudgedByAbsence(edited())

        listed(AgentContract.LISTING_DIRECTORY, "build/stubs")
        assertRefused("a test JVM listed build/stubs, which the build writes", edited())

        File(map, AgentContract.LISTING_TOUCH_FILE).writeText(listings)
        listed(AgentContract.LISTING_ARCHIVE, "build/libs/stubs.jar")
        assertRefused("a test JVM listed build/libs/stubs.jar, which the build writes", edited())
    }

    @Test
    fun `what a test read or listed in no module this run knows holds the class back, but for what lies outside the root`(@TempDir elsewhere: File) {
        moduleDirs = mapOf("app" to "app")
        buildDirs = mapOf("app" to File(root, "app/target").path)
        val reads = File(map, AgentContract.RESOURCE_TOUCH_FILE).readText()
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "app/src/test/resources/a.txt")
        listed(AgentContract.LISTING_ARCHIVE, File(elsewhere, "tool.jar").absolutePath)
        assertJudgedByAbsence(edited())

        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "target/contracts.txt")
        assertRefused("a test JVM read target/contracts.txt, which the build writes", edited())

        File(map, AgentContract.RESOURCE_TOUCH_FILE).writeText(reads)
        listed(AgentContract.LISTING_DIRECTORY, "lib/target/stubs")
        assertRefused("a test JVM listed lib/target/stubs, which the build writes", edited())
    }

    @Test
    fun `an annotated nested class that is gone holds the class it was in back`() {
        fun withNested(nested: ClassWriter.() -> Unit): Established {
            edited()
            val digest = Recordability.annotationDigest(bytes("a.Marked\$Inner", body = nested)).value
            add(CoverageDecoder.ANNOTATION_DIGESTS_FILE, "a.Marked\$Inner", digest!!)
            return judgedAgain()
        }
        assertRefused("a.Marked\$Inner, which carried an annotation, is gone or carries another", withNested(marker()))
        assertJudgedByAbsence(withNested {})
        compile("a.Marked\$Inner") { literal("x")() }
        assertRefused("a.Marked\$Inner, which carried an annotation, is gone or carries another", withNested(marker()))

        table(CoverageDecoder.CLASS_DIGESTS_FILE, "a.Held\tdigest", "a.Marked\tdigest", "a.Marked\$Inner\tdigest")
        compile("a.Marked\$Inner") { marker()(); literal("x")() }
        add(CoverageDecoder.ANNOTATION_DIGESTS_FILE, "a.Marked\$Inner", Recordability.annotationDigest(bytes("a.Marked", body = marker())).value!!)
        assertJudgedByAbsence(judgedAgain())
    }

    @Test
    fun `a file of only inline functions annotated in its class file only is not left to the classes that inlined it`() {
        val annotated: ClassWriter.() -> Unit = { kotlinMetadata(); marker()() }
        edited(annotated)
        change = change.copy(inlineOnly = setOf("a.Marked"))
        fun inlinedAway() = establish({}, map, change, facts()).inlinedAway
        assertEquals(emptySet(), inlinedAway())

        compile("a.Marked") { kotlinMetadata(); literal("edited")() }
        assertEquals(setOf("a.Marked"), inlinedAway(), "the annotation is what kept it")
    }

    @Test
    fun `an entry of an archive a test read that names it could have found it`() {
        val zip = File(root, "docs/index.zip").apply { parentFile.mkdirs() }
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("classes.txt"))
            out.write("a.New".toByteArray())
            out.closeEntry()
        }
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "docs/index.zip!/classes.txt")
        assertFound("a file a test read names it")
    }

    @Test
    fun `any build file a test read off the classpath could list it by the time the tests run, there now or not`() {
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "build/surefire/surefire_0-1tmp")
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "build/classes/application.properties")
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "build/tmp/.cache/expanded/zip_1/jacocoagent.jar!/org/jacoco/jacoco.properties")
        assertNull(reason(), "Surefire's own files, Gradle's JaCoCo agent, and what lies on the classpath")

        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "build/index/classes.txt")
        assertFound("a test JVM read build/index/classes.txt, which the build writes")
    }

    @Test
    fun `beside a build file a test read, a directory a test listed is the reason given`() {
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "build/index/classes.txt")
        listed(AgentContract.LISTING_DIRECTORY, "gen/exploded")
        assertFound("listed the directory gen/exploded")

        listed(AgentContract.LISTING_DIRECTORY, "build/exploded")
        assertFound("listed build/exploded, which the build writes")
    }

    @Test
    fun `however many files a test read, the build's directories are resolved once`() {
        fun asked(reads: Int): Int {
            table(AgentContract.RESOURCE_TOUCH_FILE, "j\t0\trecorded\tsources")
            repeat(reads) { add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "docs/$it.txt") }
            directoriesAsked = 0
            assertNull(reason())
            return directoriesAsked
        }
        assertEquals(asked(reads = 1), asked(reads = 40))
    }

    @Test
    fun `a build file read through a link, or by a path this system cannot name, holds the class back too`() {
        java.nio.file.Files.createSymbolicLink(File(root, "link").toPath(), File(root, "build").toPath())
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "link/index.txt")
        assertFound("a test JVM read link/index.txt")

        table(AgentContract.RESOURCE_TOUCH_FILE, "j\t0\trecorded\tsources")
        add(AgentContract.RESOURCE_TOUCH_FILE, "j", "1", "read", "docs/a\u0000b")
        assertFound("which the build writes")
    }

    @Test
    fun `a class named with no letter is looked for all the same`() {
        compile("a.$", source = "$.java")
        change = change.copy(classPrefixes = setOf("a.$"), prefixesByPath = emptyMap())
        compile("a.Probe", body = literal("$.class"))

        assertFound("a/Probe.class names it", "a.$")
    }

    @Test
    fun `more new files than are looked for one by one hold each other back`() {
        val many = (1..51).map { "a.New$it" }
        many.forEach { compile(it) }
        change = change.copy(classPrefixes = many.toSet(), prefixesByPath = emptyMap())
        val judge = { names: List<String> ->
            UnfoundClasses.judge(names, map, TaskArtifacts(classpath, buildDirs.values), change, facts(), null, mapOf("a.Held" to "digest"))
        }

        assertEquals(50, judge(many.drop(1)).unfound.size)
        assertEquals(emptySet(), judge(many).unfound)
        assertContains(judge(many).reasons.getValue("a.New1"), "more than 50")
    }

    @Test
    fun `what cannot be searched counts as naming it, and says so`() {
        File(output, "big.bin").writeBytes(ByteArray(5 * 1024 * 1024))
        assertFound("big.bin could not be searched for its name")
        File(output, "big.bin").delete()

        File(output, "a/Broken.class").writeText("no class")
        assertFound("Broken.class could not be searched for its name")
        File(output, "a/Broken.class").delete()

        compile("a.Néw", source = "Néw.java")
        change = change.copy(classPrefixes = setOf("a.Néw"), prefixesByPath = emptyMap())
        assertFound("is not ASCII", "a.Néw")
    }

    @Test
    fun `each new file is judged on its own`() {
        compile("a.Second", body = literal("x"))
        compile("a.Probe", body = literal("a.Second"))
        change = change.copy(classPrefixes = setOf("a.New", "a.Second"))

        assertNull(reason())
        assertFound("Probe.class names it", "a.Second")
    }
}
