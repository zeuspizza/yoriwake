package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.report.Json
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * A Kotlin Multiplatform module with an Android target beside its JVM target, through both ways in:
 * each build stores its configuration-cache entry, reuses it, and attaches to both test tasks.
 *
 * On Gradle 8 with AGP 8, `jacoco` applied before `com.android.library` fails storing the entry,
 * and the init script used to apply it at the first host plugin it saw, which for a module that
 * lists `kotlin("multiplatform")` first is before AGP.
 *
 * The Android target comes from `com.android.library`, or from its replacement
 * `com.android.kotlin.multiplatform.library`, which a module may use with no JVM target at all.
 */
class MultiplatformAndroidFunctionalTest : FunctionalTestSupport() {

    /** GitHub's Ubuntu image sets it; a CI image without it must fail here, not skip the test. */
    private val sdk: File? = System.getenv("ANDROID_HOME")?.let(::File)?.takeIf(File::isDirectory)

    /**
     * AGP 9 refuses `com.android.library` beside Kotlin Multiplatform unless these two are off, and
     * AGP 8 does not apply on Gradle 9.8.
     */
    private val gradle9 = FunctionalGradle.atLeast(9, 0)
    private val agp = if (gradle9) "9.5.2" else "8.13.2"
    private val kgp = if (gradle9) "2.3.21" else "2.1.20"

    private fun requireSdk(): File {
        if (sdk == null && System.getenv("CI") != null) fail("ANDROID_HOME is unset or missing on CI")
        assumeTrue(sdk != null, "no Android SDK: ANDROID_HOME is unset")
        return sdk!!
    }

    private fun testOf(sourceSet: String, name: String, assertion: String) =
        "src/$sourceSet/kotlin/dev/droid/$name.kt" to """
            package dev.droid
            import kotlin.test.Test
            import kotlin.test.assertEquals
            class $name { @Test fun passes() { $assertion } }
        """.trimIndent()

    private val twice = "src/commonMain/kotlin/dev/droid/Shared.kt" to """
        package dev.droid
        fun twice(n: Int) = listOf(n).map { it * 2 }.single()
    """.trimIndent()

    /** A module on `com.android.library`; [plugins] is its `plugins {}` block in the order a scenario needs. */
    private fun droid(dir: File, vararg plugins: String): File {
        build(
            dir,
            "build.gradle.kts" to """
                plugins {
                    ${plugins.joinToString("\n                    ")}
                }
                repositories { google(); mavenCentral() }
                kotlin {
                    // Kotlin 2.1.20 targets at most Java 23, so the fixture keeps to 21 on any daemon JDK.
                    jvmToolchain(21)
                    androidTarget()
                    jvm { testRuns["test"].executionTask.configure { useJUnitPlatform() } }
                    sourceSets { commonTest.dependencies { implementation(kotlin("test")) } }
                }
                android {
                    namespace = "dev.droid"
                    compileSdk = 35
                    defaultConfig { minSdk = 24 }
                }
            """.trimIndent(),
            twice,
            testOf("jvmTest", "JvmTwiceTest", "assertEquals(4, twice(2))"),
            testOf("androidUnitTest", "AndroidTwiceTest", "assertEquals(4, twice(2))"),
            "gradle.properties" to if (gradle9) "android.builtInKotlin=false\nandroid.newDsl=false\n" else "",
        )
        return finishModule(dir)
    }

    /**
     * A module on `com.android.kotlin.multiplatform.library`, which needs no AGP 9 opt-out. Its test
     * tasks run on the JUnit Platform, in class-name order: `ATwiceTest`, then `BThriceTest`, the
     * only one that reaches `thrice`. The order matters: a change selects every test that ran after
     * its class was first loaded in the same JVM. [jvm] names the module's JVM target; null adds none.
     */
    private fun droidOnMultiplatformLibrary(dir: File, vararg plugins: String, jvm: String?): File {
        val (androidBlock, hostTests) =
            if (gradle9) "android" to "withHostTest {}" else "androidLibrary" to "withHostTestBuilder {}"
        val jvmTarget = if (jvm != null) "jvm(\"$jvm\")" else ""
        val order = "\"junit.jupiter.testclass.order.default\", \"org.junit.jupiter.api.ClassOrderer\\\$ClassName\""
        fun tests(sourceSet: String) = arrayOf(
            testOf(sourceSet, "ATwiceTest", "assertEquals(4, twice(2))"),
            testOf(sourceSet, "BThriceTest", "assertEquals(6, thrice(2))"),
        )
        build(
            dir,
            "build.gradle.kts" to """
                plugins {
                    ${plugins.joinToString("\n                    ")}
                }
                repositories { google(); mavenCentral() }
                kotlin {
                    jvmToolchain(21)
                    $jvmTarget
                    $androidBlock {
                        namespace = "dev.droid"
                        compileSdk = 35
                        minSdk = 24
                        $hostTests
                    }
                    sourceSets {
                        commonTest.dependencies { implementation(kotlin("test")) }
                        getByName("androidHostTest").dependencies {
                            implementation(kotlin("test-junit5"))
                            runtimeOnly("org.junit.platform:junit-platform-launcher")
                        }
                    }
                }
                tasks.withType<Test>().configureEach {
                    useJUnitPlatform()
                    systemProperty($order)
                }
            """.trimIndent(),
            twice,
            "src/commonMain/kotlin/dev/droid/Thrice.kt" to THRICE,
            *(if (jvm != null) tests("${jvm}Test") else emptyArray()),
            *tests("androidHostTest"),
        )
        return finishModule(dir)
    }

    private fun finishModule(dir: File): File {
        File(dir, "local.properties").writeText("sdk.dir=${requireSdk().absolutePath.replace("\\", "\\\\")}\n")
        File(dir, "settings.gradle.kts").writeText(
            """
            pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
            rootProject.name = "droid"
            """.trimIndent()
        )
        ignoreBuildOutputs(dir)
        // `.kotlin/` left unignored, as in many Kotlin builds: what the Kotlin plugin writes there
        // must not cost the next build its configuration-cache entry.
        File(dir, ".gitignore").appendText(System.lineSeparator() + "local.properties")
        git(dir, "init")
        commit(dir, "base")
        return dir
    }

    private val kmp get() = "kotlin(\"multiplatform\") version \"$kgp\""
    private val android get() = "id(\"com.android.library\") version \"$agp\""
    private val multiplatformLibrary get() = "id(\"com.android.kotlin.multiplatform.library\") version \"$agp\""
    private val yoriwake = "id(\"io.github.zeuspizza.yoriwake\")"

    /**
     * AGP creates its user home's cache on the first build that finds none, which costs the next
     * build its configuration-cache entry. Here it is one the fixture made, under the ignored build
     * directory.
     */
    private fun androidRunner(dir: File, vararg args: String) =
        runner(dir, *args).withEnvironment(
            System.getenv() + ("ANDROID_USER_HOME" to File(dir, "build/android-user-home").absolutePath),
        )

    /** Stores the entry with every one of [tasks] attached, then reuses it. */
    private fun assertStoresAndReuses(
        dir: File,
        vararg extra: String,
        tasks: List<String> = listOf("jvmTest", "testDebugUnitTest"),
    ) {
        File(dir, "build/android-user-home/cache").mkdirs()
        val first = androidRunner(dir, *tasks.toTypedArray(), *extra).build().output
        assertContains(first, "Configuration cache entry stored")
        tasks.forEach { assertContains(first, ":$it map updated") }

        val second = androidRunner(dir, *tasks.toTypedArray(), *extra).build().output
        assertContains(second, "Configuration cache entry reused")
    }

    /** A change to `thrice` runs `BThriceTest` in each of [tasks], and leaves `ATwiceTest` out. */
    private fun assertNarrows(dir: File, vararg extra: String, tasks: List<String>) {
        File(dir, "src/commonMain/kotlin/dev/droid/Thrice.kt").writeText(THRICE.replace("n * 3", "n + n + n"))
        File(dir, "build/test-results").deleteRecursively()
        val output = androidRunner(
            dir, *tasks.toTypedArray(), *extra, "-Pyoriwake.select", "-Pyoriwake.base=HEAD",
        ).build().output
        tasks.forEach { task ->
            val ran = File(dir, "build/test-results/$task").listFiles { f: File -> f.name.endsWith(".xml") }
                .orEmpty().map { it.name }.toSet()
            assertEquals(setOf("TEST-dev.droid.BThriceTest.xml"), ran, "$task: $output")
        }
    }

    @Test
    fun `the init script attaches to a multiplatform module that lists Kotlin before AGP`(
        @TempDir dir: File,
        @TempDir scripts: File,
    ) {
        // The script lives outside the project: inside it, even ignored, it would count as a change.
        droid(dir, kmp, android)

        assertStoresAndReuses(dir, "-I", initScriptUnderTest(scripts).absolutePath)
    }

    @Test
    fun `the init script attaches to a multiplatform module that lists AGP before Kotlin`(
        @TempDir dir: File,
        @TempDir scripts: File,
    ) {
        droid(dir, android, kmp)

        assertStoresAndReuses(dir, "-I", initScriptUnderTest(scripts).absolutePath)
    }

    @Test
    fun `the plugin applied before AGP attaches to a multiplatform module with an Android target`(@TempDir dir: File) {
        droid(dir, kmp, yoriwake, android, "jacoco")

        assertStoresAndReuses(dir)
    }

    @Test
    fun `the plugin applied after AGP attaches to a multiplatform module with an Android target`(@TempDir dir: File) {
        droid(dir, kmp, android, yoriwake, "jacoco")

        assertStoresAndReuses(dir)
    }

    @Test
    fun `an Android unit test on plain JUnit 4 that fails is listed with the change it ran`(@TempDir dir: File) {
        droid(dir, kmp, android, yoriwake, "jacoco")
        File(dir, "build/android-user-home/cache").mkdirs()
        androidRunner(dir, "testDebugUnitTest").build()
        File(dir, "src/commonMain/kotlin/dev/droid/Shared.kt").writeText(twice.second.replace("it * 2", "it * 3"))

        androidRunner(dir, "testDebugUnitTest", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").buildAndFail()

        val file = File(dir, ".gradle/yoriwake").walk().single { it.name == "last-run.json" }
        val run = Json.parse(file.readText()) as Map<*, *>
        val failure = (run["failures"] as List<*>).single() as Map<*, *>
        assertEquals(listOf<Any?>(true, "[engine:junit4]/[class:dev.droid.AndroidTwiceTest]/[method:passes]", "coverage"), listOf(run["complete"], failure["id"], failure["link"]))
        assertContains(failure["changedClasses"].toString(), "src/commonMain/kotlin/dev/droid/Shared.kt")
    }

    /** Turns red when a new version of either plugin's test task type overrides a method the plugin has not seen it override. */
    @Test
    fun `a build edit that leaves the test tasks as recorded runs nothing extra, an Android unit test task among them`(@TempDir dir: File) {
        droidOnMultiplatformLibrary(dir, kmp, multiplatformLibrary, yoriwake, "jacoco", jvm = "jvm")
        File(dir, "build/android-user-home/cache").mkdirs()
        val tasks = arrayOf("jvmTest", "testAndroidHostTest")
        androidRunner(dir, *tasks).build()
        File(dir, "build/test-results").deleteRecursively()
        File(dir, "build.gradle.kts").appendText("\n// a comment the build ignores\n")

        val output = androidRunner(dir, *tasks, "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        tasks.forEach { assertEquals(false, File(dir, "build/test-results/$it").walk().any { file -> file.extension == "xml" }, "$it: $output") }
        assertContains(output, "build.gradle.kts leave what the test task runs its tests with as the map recorded it")
    }

    @Test
    fun `the plugin attaches to a multiplatform library module with no JVM target`(@TempDir dir: File) {
        droidOnMultiplatformLibrary(dir, kmp, yoriwake, multiplatformLibrary, "jacoco", jvm = null)
        val tasks = listOf("testAndroidHostTest")

        assertStoresAndReuses(dir, tasks = tasks)
        assertNarrows(dir, tasks = tasks)
    }

    @Test
    fun `the init script attaches to a multiplatform library module with no JVM target`(
        @TempDir dir: File,
        @TempDir scripts: File,
    ) {
        droidOnMultiplatformLibrary(dir, kmp, multiplatformLibrary, jvm = null)
        val script = initScriptUnderTest(scripts).absolutePath
        val tasks = listOf("testAndroidHostTest")

        assertStoresAndReuses(dir, "-I", script, tasks = tasks)
        assertNarrows(dir, "-I", script, tasks = tasks)
    }

    @Test
    fun `the init script attaches to a multiplatform library module beside a JVM target`(
        @TempDir dir: File,
        @TempDir scripts: File,
    ) {
        droidOnMultiplatformLibrary(dir, kmp, multiplatformLibrary, jvm = "jvm")
        val script = initScriptUnderTest(scripts).absolutePath
        val tasks = listOf("jvmTest", "testAndroidHostTest")

        assertStoresAndReuses(dir, "-I", script, tasks = tasks)
        assertNarrows(dir, "-I", script, tasks = tasks)
    }

    /** Android's own transform takes the JVM module's jar, which a clean build has not made when it is configured. */
    @Test
    fun `an Android module on a plain JVM module runs its tests in a clean build, on the jar the build makes, and reuses its configuration`(@TempDir dir: File) {
        for (kind in listOf("application", "library")) {
            val project = File(dir, kind).apply { mkdirs() }
            fun value(n: Int) = "package dev.jvm;\npublic class Value { public int get() { return $n; } }\n"
            build(
                project,
                "build.gradle.kts" to "",
                "gradle.properties" to "android.useAndroidX=true\n",
                "jvm/build.gradle.kts" to "plugins { `java-library` }\n" +
                    "java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }",
                "jvm/src/main/java/dev/jvm/Value.java" to value(1),
                "app/build.gradle.kts" to """
                    plugins { id("com.android.$kind") version "$agp"; jacoco; $yoriwake }
                    android {
                        namespace = "dev.droid"
                        compileSdk = 35
                        defaultConfig { minSdk = 24 }
                        compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
                        testOptions { unitTests.all { it.useJUnitPlatform() } }
                    }
                    dependencies {
                        implementation(project(":jvm"))
                        testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
                        testRuntimeOnly("org.junit.platform:junit-platform-launcher")
                    }
                """.trimIndent(),
                "app/src/main/AndroidManifest.xml" to
                    "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"><application/></manifest>",
                "app/src/main/java/dev/droid/App.java" to "package dev.droid;\npublic class App { }\n",
                "app/src/test/java/dev/droid/JvmTest.java" to """
                    package dev.droid;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertEquals;
                    class JvmTest { @Test void value() { assertEquals(1, new dev.jvm.Value().get()); } }
                """.trimIndent(),
            )
            finishModule(project)
            File(project, "settings.gradle.kts").writeText(
                "pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }\n" +
                    "dependencyResolutionManagement { repositories { google(); mavenCentral() } }\n" +
                    "rootProject.name = \"droid\"\ninclude(\"jvm\", \"app\")\n",
            )
            commit(project, "modules")
            fun uncached(vararg args: String) = androidRunner(project).withArguments(":app:testDebugUnitTest", *args, "--stacktrace", "--no-watch-fs")

            assertContains(uncached().build().output, ":app:testDebugUnitTest map updated")
            File(project, "build/android-user-home/cache").mkdirs()
            androidRunner(project, ":app:testDebugUnitTest").build()
            // Android's variants leave a choice that fails among what yoriwake asks for; stored, no later build could read its entry.
            repeat(2) { assertContains(androidRunner(project, ":app:testDebugUnitTest").build().output, "Configuration cache entry reused") }
            File(project, "jvm/src/main/java/dev/jvm/Value.java").writeText(value(2))
            assertContains(uncached("-Pyoriwake.select", "-Pyoriwake.base=HEAD").buildAndFail().output, "JvmTest > value() FAILED")
        }
    }

    @Test
    fun `the plugin attaches to a multiplatform library module whose JVM target has a name of its own`(@TempDir dir: File) {
        // The shape is the same on either Gradle; one of them is enough for it.
        assumeTrue(gradle9, "runs on Gradle 9")
        droidOnMultiplatformLibrary(dir, kmp, yoriwake, multiplatformLibrary, "jacoco", jvm = "desktop")
        val tasks = listOf("desktopTest")

        assertStoresAndReuses(dir, tasks = tasks)
        assertNarrows(dir, tasks = tasks)
    }

    private companion object {
        const val THRICE = "package dev.droid\nfun thrice(n: Int) = n * 3\n"
    }
}
