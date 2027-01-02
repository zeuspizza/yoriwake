package io.github.zeuspizza.yoriwake.maven

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlin.test.fail

/**
 * Real Maven over a copy of a fixture, with the plugin as this build published it.
 *
 * Each distribution is downloaded once from Maven Central into the Gradle user home, which CI keeps
 * between runs, and checked against the SHA-512 Apache publishes, pinned here. Every build gets a `user.home` of its own, so nothing in the
 * machine's `~/.m2` reaches it; the local repository is shared, so each library downloads once.
 */
object FunctionalMaven {

    /** The supported matrix: the floor, the latest 3.9.x, the latest 3.x and Maven 4. */
    val MATRIX = listOf("3.9.0", "3.9.16", "3.10.0", "4.0.0-rc-7")

    /** Runs before its release only when a build asks, as this suite does for the matrix. */
    const val PRE_RELEASE = "4.0.0-rc-7"

    /** The newest Maven below the floor, for the decline. */
    const val BELOW_FLOOR = "3.8.8"

    /**
     * `strict` over a map recorded without it: off are the settings under which such a map is not
     * trusted, so that every test would run whatever the change.
     */
    val STRICT_AFTER_PLAIN_RECORDING = arrayOf(
        "-Dyoriwake.strict",
        "-Dyoriwake.lineEndingsStrict=false",
        "-Dyoriwake.javaAgentStrict=false",
        "-Dyoriwake.nestedLauncherStrict=false",
        "-Dyoriwake.buildOutputStrict=false",
        "-Dyoriwake.aliasReadsStrict=false",
        "-Dyoriwake.jvmArgumentsStrict=false",
        "-Dyoriwake.zoneAndLocaleStrict=false",
        "-Dyoriwake.environmentReadsStrict=false",
        "-Dyoriwake.attributeReadsStrict=false",
        "-Dyoriwake.jdkInternalsStrict=false",
    )

    private val sha512 = mapOf(
        "3.8.8" to "332088670d14fa9ff346e6858ca0acca304666596fec86eea89253bd496d3c90deae2be5091be199f48e09d46cec817c6419d5161fb4ee37871503f472765d00",
        "3.9.0" to "1ea149f4e48bc7b34d554aef86f948eca7df4e7874e30caf449f3708e4f8487c71a5e5c072a05f17c60406176ebeeaf56b5f895090c7346f8238e2da06cf6ecd",
        "3.9.16" to "831a8591fe20c8243b1dbe7d71e3244f31d1665b0804b2e825e38cbbe5ce0cafb8338851f90780735568773e0a6cd07bbec107cda0b896b008b861075358b6f6",
        "3.10.0" to "908b1501bfb420bf7c8affb855534a9c407fd6099367bfb9f2f2dcb8e9799102bffb84518cde74c679bd76870247c6528683abdd620581bffa90f95d92d175aa",
        "4.0.0-rc-7" to "17b886c0ffb7ec225e514afa8179b3143d855d196cfbb4607ece6272a9b4f51501a389438ab6841b393a4b1391a1b714f07f450daba1951f53f732b400338184",
    )

    private fun property(name: String) = requireNotNull(System.getProperty(name)) {
        "the build did not pass $name; run this through Gradle"
    }

    private val distributions = File(property("yoriwake.mavenDistributions"))
    private val functionalRepo = File(property("yoriwake.functionalRepo"))
    private val pitestRepo = File(property("yoriwake.pitestRepo"))
    /** The local repository every build shares; a test that installs into it removes what it installed. */
    val localRepo = File(property("yoriwake.localRepo"))
    /** Read-only local repositories Maven reads after [localRepo], comma-separated; empty for none. */
    private val localRepoTail = System.getProperty("yoriwake.localRepoTail").orEmpty()
    private val tailDirectories = localRepoTail.split(',').filter { it.isNotEmpty() }.map(::File)
    val pluginVersion = property("yoriwake.pluginVersion")
    val demo = File(property("yoriwake.demo"))

    /**
     * The file at [path] in the local repository, or in the first read-only one behind it that holds
     * it: an artifact a build read from those is not copied into [localRepo].
     */
    fun resolved(path: String): File =
        (listOf(localRepo) + tailDirectories)
            .map { File(it, path) }.firstOrNull { it.exists() } ?: File(localRepo, path)

    class Result(val exitCode: Int, val output: String) {
        fun succeeded(): Result = apply { if (exitCode != 0) fail("Maven failed ($exitCode):\n$output") }
    }

    /** A copy of [fixture] in [dir], to run and edit without touching the original. */
    fun copy(fixture: File, dir: File): File = File(dir, "fixture").also { fixture.copyRecursively(it) }

    /**
     * Runs Maven [version] in [project] with [arguments], [environment] added to Maven's own; the
     * plugin resolves from this build.
     */
    fun run(version: String, project: File, vararg arguments: String, environment: Map<String, String> = emptyMap()): Result =
        runPlain(version, project, "-Dyoriwake.internal.mavenPreRelease=true", *arguments, environment = environment)

    // Outside the fixture's own path, which may hold a space that MAVEN_OPTS would split on.
    private fun home() = Files.createTempDirectory("maven-home").toFile()

    private fun command(version: String, home: File): List<String> {
        val settings = File(home, "settings.xml").apply { writeText(settingsXml(version)) }
        val windows = System.getProperty("os.name").startsWith("Windows")
        val mvn = File(distribution(version), if (windows) "bin/mvn.cmd" else "bin/mvn")
        return listOf(
            mvn.path, "-B", "-s", settings.path, "-Dmaven.repo.local=${localRepo.path}",
            *(if (localRepoTail.isEmpty()) emptyArray() else arrayOf("-Dmaven.repo.local.tail=$localRepoTail")),
            // Surefire's default order is the file system's listing, which differs between runner
            // images; a test that ran before the changed class was loaded is what a narrowed run
            // leaves out, so the order is pinned. A test's own runOrder still wins.
            "-Dyoriwake.version=$pluginVersion", "-Dsurefire.runOrder=alphabetical",
        )
    }

    /** Gives [project] a wrapper that runs Maven [version] as [run] does, for what starts the build's own. */
    fun wrapper(version: String, project: File) {
        val home = home()
        File(project, "mvnw").apply {
            writeText(
                "#!/bin/sh\nexport JAVA_HOME='${System.getProperty("java.home")}' MAVEN_OPTS='-Duser.home=${home.path}' MAVEN_SKIP_RC=true\nunset MAVEN_ARGS\nexec " +
                    (command(version, home) + "-Dyoriwake.internal.mavenPreRelease=true").joinToString(" ") { "'$it'" } + " \"$@\"\n",
            )
            setExecutable(true)
        }
    }

    /** As [run], without allowing a Maven that is not released. */
    fun runPlain(version: String, project: File, vararg arguments: String, environment: Map<String, String> = emptyMap()): Result {
        val home = home()
        val command = command(version, home) + arguments
        val process = ProcessBuilder(command).directory(project).redirectErrorStream(true).apply {
            environment()["JAVA_HOME"] = System.getProperty("java.home")
            environment()["MAVEN_OPTS"] = "-Duser.home=${home.path}"
            // The machine's ~/.mavenrc would set its own options for every build.
            environment()["MAVEN_SKIP_RC"] = "true"
            environment().remove("MAVEN_ARGS")
            environment().putAll(environment)
        }.start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(10, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            fail("Maven $version did not finish in ten minutes:\n$output")
        }
        return Result(process.exitValue(), output)
    }

    /**
     * Central, asked again for an artifact it did not serve rather than failing every later build of
     * the shared local repository from Maven's record of that miss: Central's 404 for an artifact
     * that exists once failed a whole shard's builds. An artifact already present is not fetched again.
     */
    private const val CENTRAL = "https://repo.maven.apache.org/maven2"

    /**
     * On CI, Central's mirror, asked before Central: Central's 429s for a runner pool's shared
     * address failed whole shards. Maven tries the next repository when one fails or misses.
     */
    private val mirror = System.getenv("YORIWAKE_CENTRAL_MIRROR").orEmpty()

    private fun mirrored(element: String) = if (mirror.isEmpty()) "" else """
                <$element>
                  <id>yoriwake-central-mirror</id>
                  <url>$mirror</url>
                  <releases><updatePolicy>always</updatePolicy></releases>
                  <snapshots><enabled>false</enabled></snapshots>
                </$element>"""

    /**
     * Whether Maven [version] reads `maven.repo.local.tail`, which arrived in 3.9.0. An older one
     * ignores it and would ask Central for everything the read-only local repositories hold.
     */
    internal fun readsTail(version: String): Boolean {
        val (major, minor) = version.split('.', '-').take(2).map { it.toInt() }
        return major > 3 || (major == 3 && minor >= 9)
    }

    /** For a Maven that ignores the tail, each tail directory as a repository ahead of the others. */
    private fun seeds(element: String, version: String, tail: List<File>) =
        if (readsTail(version)) "" else tail.withIndex().joinToString("") { (index, dir) -> """
                <$element>
                  <id>yoriwake-seed-${index + 1}</id>
                  <url>${dir.toURI()}</url>
                  <snapshots><enabled>false</enabled></snapshots>
                </$element>""" }

    internal fun settingsXml(version: String, tail: List<File> = tailDirectories) = """
        <settings>
          <profiles>
            <profile>
              <id>yoriwake-functional</id>
              <repositories>${seeds("repository", version, tail)}${mirrored("repository")}
                <repository>
                  <id>central</id>
                  <url>$CENTRAL</url>
                  <releases><updatePolicy>always</updatePolicy></releases>
                  <snapshots><enabled>false</enabled></snapshots>
                </repository>
              </repositories>
              <pluginRepositories>
                <pluginRepository>
                  <id>yoriwake-functional</id>
                  <url>${functionalRepo.toURI()}</url>
                  <snapshots><enabled>true</enabled><updatePolicy>always</updatePolicy></snapshots>
                </pluginRepository>
                <pluginRepository>
                  <id>yoriwake-pitest</id>
                  <url>${pitestRepo.toURI()}</url>
                  <snapshots><enabled>true</enabled><updatePolicy>always</updatePolicy></snapshots>
                </pluginRepository>${seeds("pluginRepository", version, tail)}${mirrored("pluginRepository")}
                <pluginRepository>
                  <id>central</id>
                  <url>$CENTRAL</url>
                  <releases><updatePolicy>always</updatePolicy></releases>
                  <snapshots><enabled>false</enabled></snapshots>
                </pluginRepository>
              </pluginRepositories>
            </profile>
          </profiles>
          <activeProfiles><activeProfile>yoriwake-functional</activeProfile></activeProfiles>
        </settings>
    """.trimIndent()

    /**
     * What each test class's result file below [project] holds as printed, by class; empty for a class
     * that printed nothing.
     */
    fun printedByTests(project: File): Map<String, String> =
        project.walkTopDown().filter { it.name.startsWith("TEST-") && it.extension == "xml" }.associate { file ->
            file.name.removePrefix("TEST-").removeSuffix(".xml") to
                file.readText().substringAfter("<system-out>", "").substringBeforeLast("</system-out>")
        }

    /** The versions whose archive this JVM has checked against its SHA-512. */
    private val checked = mutableSetOf<String>()

    /**
     * The unpacked distribution of [version]. Its archive, kept beside it, is checked against the
     * pinned SHA-512 before first use, whether just downloaded or restored from a cache; one that
     * does not match is fetched again and the distribution unpacked afresh. It is unpacked into a
     * directory of its own and moved into place whole, so an unpacking cut short, or one racing
     * another worktree's, never leaves a half distribution to be reused.
     */
    @Synchronized
    private fun distribution(version: String): File {
        val home = File(distributions, "apache-maven-$version")
        if (version in checked) return home
        val expected = requireNotNull(sha512[version]) { "no SHA-512 pinned for Maven $version" }
        distributions.mkdirs()
        val archive = File(distributions, "apache-maven-$version-bin.tar.gz")
        DistributionFetch.ensureArchive(version, archive, home, expected)
        if (!home.isDirectory) {
            val staging = Files.createTempDirectory(distributions.toPath(), "unpack-").toFile()
            try {
                val unpacked = ProcessBuilder("tar", "xzf", archive.path).directory(staging).inheritIO().start().waitFor()
                val tree = File(staging, home.name)
                check(unpacked == 0 && File(tree, "bin").isDirectory) { "could not unpack ${archive.name}" }
                try {
                    Files.move(tree.toPath(), home.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (raced: java.nio.file.FileAlreadyExistsException) {
                    // Another worktree's build put the same distribution in place first.
                } catch (raced: java.nio.file.DirectoryNotEmptyException) {
                    // As above, on a platform that reports it this way.
                }
            } finally {
                staging.deleteRecursively()
            }
        }
        checked += version
        return home
    }
}
