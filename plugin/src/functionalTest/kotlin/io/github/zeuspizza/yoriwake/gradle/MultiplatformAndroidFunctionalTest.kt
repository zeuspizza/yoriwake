package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.fail

/**
 * A Kotlin Multiplatform module with an Android target beside its JVM target, through both ways in:
 * each build stores its configuration-cache entry, reuses it, and attaches to both test tasks.
 *
 * On Gradle 8 with AGP 8, `jacoco` applied before `com.android.library` fails storing the entry,
 * and the init script used to apply it at the first host plugin it saw, which for a module that
 * lists `kotlin("multiplatform")` first is before AGP.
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

    /** One module; [plugins] is its `plugins {}` block in the order a scenario needs. */
    private fun droid(dir: File, vararg plugins: String): File {
        val sdk = requireSdk()
        fun test(sourceSet: String, name: String) = "src/$sourceSet/kotlin/dev/droid/$name.kt" to """
            package dev.droid
            import kotlin.test.Test
            import kotlin.test.assertEquals
            class $name { @Test fun passes() { assertEquals(4, twice(2)) } }
        """.trimIndent()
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
            "src/commonMain/kotlin/dev/droid/Shared.kt" to """
                package dev.droid
                fun twice(n: Int) = listOf(n).map { it * 2 }.single()
            """.trimIndent(),
            test("jvmTest", "JvmTwiceTest"),
            test("androidUnitTest", "AndroidTwiceTest"),
            "local.properties" to "sdk.dir=${sdk.absolutePath.replace("\\", "\\\\")}\n",
            "gradle.properties" to if (gradle9) "android.builtInKotlin=false\nandroid.newDsl=false\n" else "",
        )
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

    /** Stores the entry with both tasks attached, then reuses it. */
    private fun assertStoresAndReuses(dir: File, vararg extra: String) {
        File(dir, "build/android-user-home/cache").mkdirs()
        val first = androidRunner(dir, "jvmTest", "testDebugUnitTest", *extra).build().output
        assertContains(first, "Configuration cache entry stored")
        assertContains(first, ":jvmTest map updated")
        assertContains(first, ":testDebugUnitTest map updated")

        val second = androidRunner(dir, "jvmTest", "testDebugUnitTest", *extra).build().output
        assertContains(second, "Configuration cache entry reused")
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
}
