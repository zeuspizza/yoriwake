package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertFalse

/** A map another build records while a selecting run's forks are still starting. */
class MapReplacedFunctionalTest : SelectionFunctionalFixture() {

    /**
     * `lib` with a fork per class, in name order: AaSwapTest, which puts `target/swap-map` in place
     * of the map when it is there, then ZzDataTest, which reads a file only git names. The map is
     * the second commit's; the one saved is the first's, before that file changed.
     */
    private fun swapping(dir: File): File {
        val project = committed(dir)
        intoPom(
            project, "lib",
            "<properties><surefire.runOrder>alphabetical</surefire.runOrder></properties>\n" +
                "  <build><plugins><plugin><artifactId>maven-surefire-plugin</artifactId>" +
                "<configuration><forkCount>1</forkCount><reuseForks>false</reuseForks></configuration></plugin></plugins></build>",
        )
        File(project, "lib/fixtures").mkdirs()
        File(project, "lib/fixtures/data.txt").writeText("one")
        File(project, "lib/src/test/java/dev/demo/lib/AaSwapTest.java").writeText(
            """
            package dev.demo.lib;
            import java.nio.file.*;
            class AaSwapTest {
                @org.junit.jupiter.api.Test void swaps() throws Exception {
                    Path saved = Paths.get("target/swap-map");
                    if (!Files.isDirectory(saved)) return;
                    try (DirectoryStream<Path> files = Files.newDirectoryStream(saved)) {
                        for (Path file : files) {
                            Files.copy(file, Paths.get(new String(Files.readAllBytes(Paths.get("target/map-dir")))).resolve(file.getFileName()),
                                StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }
            }
            """.trimIndent()
        )
        File(project, "lib/src/test/java/dev/demo/lib/ZzDataTest.java").writeText(
            """
            package dev.demo.lib;
            class ZzDataTest {
                @org.junit.jupiter.api.Test void reads() {
                    org.junit.jupiter.api.Assertions.assertTrue(new java.io.File("fixtures/data.txt").isFile());
                }
            }
            """.trimIndent()
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "first")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        val saved = File(project, "lib/target/saved-map").apply { mkdirs() }
        // The map's own files, not what one run hands its forks.
        map.listFiles().orEmpty().filter { it.isFile && !it.name.startsWith("run-") && !it.name.startsWith("change-set") }
            .forEach { it.copyTo(File(saved, it.name)) }
        File(project, "lib/target/map-dir").writeText(map.absolutePath)
        File(project, "lib/fixtures/data.txt").writeText("two")
        git(project, "commit", "-q", "-am", "second")
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib").succeeded()
        File(project, "lib/src/test/java/dev/demo/lib/AaSwapTest.java").edit { it.replace("if (!Files", "if (saved == null || !Files") }
        return project
    }

    private fun selecting(project: File) =
        FunctionalMaven.run(maven, project, "verify", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD").succeeded().output

    @Test
    fun `a map replaced while the forks run is not selected from by the later ones`(@TempDir dir: File) {
        val project = swapping(dir)
        File(project, "lib/target/saved-map").renameTo(File(project, "lib/target/swap-map"))

        val output = selecting(project)

        assertContains(output, "Running dev.demo.lib.AaSwapTest")
        assertContains(output, "Running dev.demo.lib.ZzDataTest")
    }

    @Test
    fun `forks that all read the same map still narrow`(@TempDir dir: File) {
        val output = selecting(swapping(dir))

        assertContains(output, "Running dev.demo.lib.AaSwapTest")
        assertFalse("Running dev.demo.lib.ZzDataTest" in output, output)
    }
}
