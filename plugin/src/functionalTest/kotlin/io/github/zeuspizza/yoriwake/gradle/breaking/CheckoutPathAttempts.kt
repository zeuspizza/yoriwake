package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

/**
 * Attempts on the checkout's own path: what the build hands the tests names another module by a path that is
 * spelled otherwise than the module's own.
 */
class CheckoutPathAttempts : StagedAttempt() {

    /** Records and selects with every build started in [named], a name of the checkout at [checkout]. */
    private fun namedAs(checkout: File, named: File, handing: String) {
        build(
            checkout, "build.gradle.kts" to testTask(handing), *sample.toTypedArray(),
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"lib\")\n", "lib/build.gradle.kts" to "plugins { `java-library` }\n",
            "lib/src/limits/most.txt" to "10\n", limitTest("Files.readString(Path.of(System.getProperty(\"limits\").split(\";\")[0], \"most.txt\"))"),
        )
        committed(checkout)
        val gradle = { arguments: Array<out String> -> runner(checkout, "-p", named.path, *arguments) }
        val captured = recorded(checkout, "dev.sample.A1LimitTest", gradle = gradle)
        File(checkout, "lib/src/limits/most.txt").writeText("11\n")

        assertOutcome(
            Outcome.HELD_BY_FORCE, judged(checkout, "dev.sample.A1LimitTest", Aim.Forced("unmappable-paths"), captured, gradle = gradle),
        )
    }

    // Track: code reading. Boundary: the value is a list, and the checkout's path holds what stands between the parts of one.
    @Test
    fun `another module's file handed over in a list counts where the checkout's path holds a space, a comma and a bracket`(@TempDir dir: File) =
        File(dir, "First Last, Inc (new)").apply { mkdirs() }
            .let { namedAs(it, it, "systemProperty(\"limits\", listOf(file(\"lib/src/limits\").path, \"none\").joinToString(\";\"))") }

    // Track: code reading. Boundary: Gradle is started in a link to the checkout, and the build hands over the path the link gives.
    @Test
    fun `another module's file counts where the build is started through a link to the checkout`(@TempDir dir: File) {
        val checkout = File(dir, "checkout").apply { mkdirs() }
        val link = File(dir, "link")
        assumeTrue(runCatching { Files.createSymbolicLink(link.toPath(), checkout.toPath()) }.isSuccess, "this system makes no symbolic link")
        namedAs(checkout, link, "systemProperty(\"limits\", \"${link.invariantSeparatorsPath}/lib/src/limits\")")
    }

    // Track: code reading. Boundary: the build is started, and hands the path over, in other letter case than the disk's.
    @Test
    fun `another module's file counts where the checkout is named in another letter case`(@TempDir dir: File) {
        val checkout = File(dir, "checkout").apply { mkdirs() }
        val named = File(dir, "Checkout")
        assumeTrue(named.exists(), "this file system tells letter cases apart")
        namedAs(checkout, named, "systemProperty(\"limits\", \"${named.invariantSeparatorsPath}/Lib/src/limits\")")
    }
}
