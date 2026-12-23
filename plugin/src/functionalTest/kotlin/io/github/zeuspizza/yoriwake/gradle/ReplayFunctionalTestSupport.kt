package io.github.zeuspizza.yoriwake.gradle

import java.io.File
import kotlin.test.assertTrue
import org.gradle.testkit.runner.GradleRunner

/** The repositories the replay's functional tests walk, and the build that replays them. */
abstract class ReplayFunctionalTestSupport : FunctionalTestSupport() {

    /** A JVM build with JUnit 5 tests and no yoriwake or JaCoCo of its own. */
    protected val plainBuild = minimalBuild
        .replace("    jacoco\n", "")
        .replace("    id(\"io.github.zeuspizza.yoriwake\")\n", "")

    /** A repository with a Gradle wrapper, so every replayed commit runs its own wrapper. */
    protected fun repository(dir: File, vararg files: Pair<String, String> = arrayOf(oneClass, oneTest, secondClass, secondTest)): File {
        val repo = File(dir, "repo").apply { mkdirs() }
        build(repo, "build.gradle.kts" to plainBuild, *files)
        val root = File("..").absoluteFile
        listOf("gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties").forEach {
            File(root, it).copyTo(File(repo, it))
        }
        File(repo, "gradlew").setExecutable(true)
        // The Gradle this suite tests, not the checkout's, whose checksum names one version: an older
        // one may not run on this JDK.
        File(repo, "gradle/wrapper/gradle-wrapper.properties").apply {
            val pinned = readText().replace(Regex("gradle-[^/]+?-bin\\.zip"), "gradle-${FunctionalGradle.version}-bin.zip")
                .replace(Regex("(?m)^distributionSha256Sum=.*\\R"), "")
            assertTrue("gradle-${FunctionalGradle.version}-bin.zip" in pinned, "the wrapper's distributionUrl moved")
            writeText(pinned)
        }
        committed(repo)
        return repo
    }

    protected fun edit(repo: File, path: String, content: String, message: String) {
        File(repo, path).writeText(content)
        commit(repo, message)
    }

    protected val localRepository = requireNotNull(System.getProperty("yoriwake.localRepository")) {
        "yoriwake.localRepository is not set; run through the functionalTest task"
    }
    protected val version = requireNotNull(System.getProperty("yoriwake.pluginVersion")) {
        "yoriwake.pluginVersion is not set; run through the functionalTest task"
    }

    /**
     * The shipped init script resolving the plugin this build published. Every replayed commit is a
     * build of its own outside TestKit, so it cannot take the plugin-under-test classpath, whose
     * classes are instrumented for the TestKit daemons' coverage.
     */
    protected fun publishedInitScript(dir: File): File {
        // A Windows checkout may hold it with CRLF line endings.
        val text = File("../scripts/yoriwake.init.gradle.kts").absoluteFile.readText().replace("\r\n", "\n")
        val repositories = "initscript {\n    repositories {\n"
        assertTrue(repositories in text, "the init script's repositories block moved")
        val local = "        maven { url = uri(\"" + File(localRepository).toURI() + "\") }\n"
        return File(dir, "yoriwake-published.init.gradle.kts").apply { writeText(text.replace(repositories, repositories + local)) }
    }

    protected fun replayArgs(dir: File, vararg extra: String) =
        arrayOf("-I", publishedInitScript(dir).absolutePath, "-Dyoriwake.initScriptVersion=$version", "yoriwakeReplay", *extra)

    /**
     * A home of the replay's own. Each replayed build inherits the environment of the daemon that
     * ran the replay, and a TestKit daemon on macOS keeps a variable an earlier test's build set,
     * emptied (`ORG_GRADLE_PROJECT_yoriwake.mode` made every replayed build refuse to start).
     */
    private val home = FunctionalGradle.testKitDir(name = "-replay")

    protected fun replayRunner(dir: File, vararg args: String): GradleRunner = runner(dir, *args).withTestKitDir(home)
}
