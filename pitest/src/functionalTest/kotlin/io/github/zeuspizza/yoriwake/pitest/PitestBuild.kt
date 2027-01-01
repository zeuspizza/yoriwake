package io.github.zeuspizza.yoriwake.pitest

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** A Gradle home per version, which on CI asks Central's mirror before Central, as the job itself does. */
private fun home(gradle: String): File = File(System.getProperty("org.gradle.internal.worker.tmpdir"), "test-kit-$gradle").also { home ->
    val init = System.getenv("YORIWAKE_CENTRAL_MIRROR_INIT")?.let(::File)?.takeIf(File::isFile)
    val mirror = File(home, "init.d/yoriwake-central-mirror.gradle")
    if (init == null) mirror.delete() else if (!mirror.isFile) init.copyTo(mirror)
}

/** One supported set of tools: what a test's build runs on. */
data class Tools(val gradle: String, val pitestPlugin: String, val pit: String, val junit5Plugin: String) {
    companion object {
        val OLDEST = Tools("8.14", "1.15.0", "1.15.0", "1.2.1")
        val NEWEST = Tools("9.8.0", "1.19.0", "1.31.1", "1.2.3")

        @JvmStatic
        fun both() = listOf(OLDEST, NEWEST)
    }
}

/** What PIT made of one mutant, and the tests it ran against it. */
data class Mutant(val name: String, val status: String, val killingTests: Set<String>, val succeedingTests: Set<String>)

/** A copy of a sample under git, built with the plugins as published and PIT beside them. */
class PitestBuild(val dir: File, sample: String, private val tools: Tools, extra: String = "", plugin: String = "java") {

    private val version = System.getProperty("yoriwake.pluginVersion")

    init {
        File(System.getProperty("yoriwake.samples"), "$sample/src").copyRecursively(file("src"))
        write(".gitignore", ".gradle/\nbuild/\n")
        // Watching files can miss an edit made just before a build, which then compiles nothing.
        write("gradle.properties", "org.gradle.jvmargs=-Xmx1g\norg.gradle.vfs.watch=false\n")
        val repositories = System.getProperty("yoriwake.repositories").split(",").joinToString("\n") { "maven { url = uri(\"${File(it).invariantSeparatorsPath}\") }" }
        write("settings.gradle.kts", "pluginManagement { repositories {\n$repositories\ngradlePluginPortal() } }\nrootProject.name = \"sample\"\n")
        write(
            "build.gradle.kts",
            """
            plugins {
                $plugin
                jacoco
                id("io.github.zeuspizza.yoriwake") version "$version"
                id("info.solidsoft.pitest") version "${tools.pitestPlugin}"
                id("io.github.zeuspizza.yoriwake-pitest") version "$version"
            }
            repositories {
                $repositories
                mavenCentral()
            }
            dependencies {
                testImplementation(platform("org.junit:junit-bom:5.11.4"))
                testImplementation("org.junit.jupiter:junit-jupiter")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            tasks.test { useJUnitPlatform() }
            pitest {
                pitestVersion = "${tools.pit}"
                junit5PluginVersion = "${tools.junit5Plugin}"
                targetClasses = (findProperty("mutated") as String? ?: "dev.*").split(",").toSet()
                targetTests = setOf("dev.*")
                outputFormats = setOf("XML")
                fullMutationMatrix = true
                exportLineCoverage = true
                timestampedReports = false
            }
            $extra
            """.trimIndent(),
        )
    }

    fun file(path: String) = File(dir, path)

    fun write(path: String, text: String) = file(path).apply { parentFile.mkdirs() }.writeText(text)

    fun edit(path: String, from: String, to: String) {
        val text = file(path).readText()
        check(from in text) { "$path holds no $from" }
        write(path, text.replaceFirst(from, to))
    }

    /** Commits the sample and records the map of its whole suite. */
    fun recorded(): PitestBuild = apply {
        git("init", "-q")
        git("add", ".")
        git("commit", "-q", "-m", "sample")
        run("test")
    }

    private fun git(vararg arguments: String) {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(dir).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
    }

    private fun runner(vararg arguments: String): GradleRunner = GradleRunner.create().withProjectDir(dir).withGradleVersion(tools.gradle)
        .withTestKitDir(home(tools.gradle)).withArguments(*arguments, "--stacktrace")

    fun run(vararg arguments: String): BuildResult = runner(*arguments).build()

    fun fail(vararg arguments: String): BuildResult = runner(*arguments).buildAndFail()

    /** PIT over every test, for the classes [mutated] alone, without yoriwake's answer. */
    fun runWithEveryTest(mutated: Collection<String>): BuildResult =
        run("pitest", "-x", "yoriwakeQueryTest", "-Pmutated=${mutated.joinToString(",")}")

    fun mutants(): Map<String, Mutant> = mutantsOf(file("build/reports/pitest/mutations.xml"))

    /** The tests PIT's own coverage found for each block of [classes]. */
    fun coverage(classes: Set<String>): Map<String, Set<String>> =
        coverageOf(file("build/reports/pitest/linecoverage.xml"), classes)
}

private fun elements(file: File, tag: String): List<Element> {
    val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName(tag)
    return (0 until nodes.length).map { nodes.item(it) as Element }
}

private fun Element.text(tag: String) = getElementsByTagName(tag).item(0)?.textContent.orEmpty()

private fun Element.tests(tag: String) = text(tag).split("|").filter(String::isNotEmpty).toSet()

/** PIT's `mutations.xml`, each mutant by everything that tells it from the others. */
fun mutantsOf(report: File): Map<String, Mutant> = elements(report, "mutation").map { mutation ->
    Mutant(
        listOf("mutatedClass", "mutatedMethod", "methodDescription", "lineNumber", "mutator", "indexes", "blocks").joinToString(" ") { mutation.text(it) },
        mutation.getAttribute("status"), mutation.tests("killingTests"), mutation.tests("succeedingTests"),
    )
}.associateBy { it.name }.also { check(it.size == elements(report, "mutation").size) { "two mutants share a name" } }

fun coverageOf(report: File, classes: Set<String>): Map<String, Set<String>> = elements(report, "block")
    .filter { it.getAttribute("classname").replace('/', '.') in classes }
    .associate { block ->
        listOf("classname", "method", "number").joinToString(" ") { block.getAttribute(it) } to
            block.getElementsByTagName("test").let { tests -> (0 until tests.length).map { (tests.item(it) as Element).getAttribute("name") }.toSet() }
    }
