package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The project's directories a read may reach under another name, and the names a machine gives them. */
class InnerDirectoriesTest {

    @TempDir
    lateinit var root: File

    private fun dir(path: String) = File(root, path).apply { mkdirs() }

    private fun around(own: List<String>, max: Int = InnerDirectories.MAX_BELOW) =
        InnerDirectories.around(own, root, max).map { it.relativeTo(root).invariantSeparatorsPath }

    @Test
    fun `the classpath's own directories are those the build writes it to, a jar's the one it lies in`() {
        val resources = dir("build/resources/test")
        val jar = File(dir("lib/build/libs"), "lib.jar").apply { writeText("x") }
        val outside = File(root.parentFile, "elsewhere.jar")
        assertEquals(
            listOf("build/resources/test", "lib/build/libs"),
            InnerDirectories.ofClasspath(listOf(resources, jar, File(root, "build/classes/java/test"), outside), listOf(File(root, "build").path), root, emptyMap()),
        )
    }

    @Test
    fun `they are listed with those above them and, up to the bound, those below, the nearest first and no link followed`() {
        dir("build/resources/test/a/deep")
        dir("build/resources/test/b")
        runCatching { Files.createSymbolicLink(File(root, "build/resources/test/link").toPath(), dir("src").toPath()) }
        val own = listOf("build/resources/test")
        val above = listOf("build/resources/test", "build/resources", "build")
        assertEquals(above + listOf("build/resources/test/a", "build/resources/test/b", "build/resources/test/a/deep"), around(own))
        assertEquals(above + "build/resources/test/a", around(own, max = 1))
        assertEquals(above, around(own, max = 0))
    }

    @Test
    fun `a directory below one that lies above another of the classpath's own is listed too`() {
        dir("build/out/a/b")
        dir("build/out/a/z")
        assertEquals(
            listOf("build/out", "build", "build/out/a/b", "build/out/a", "build/out/a/z"), around(listOf("build/out", "build/out/a/b")),
        )
    }

    private val mountinfo = """
        24 1 259:2 / / rw,relatime shared:1 - ext4 /dev/nvme0n1p2 rw
        30 24 0:27 / /proc rw - proc proc rw
        40 24 259:3 / /home rw - ext4 /dev/nvme0n1p3 rw
        50 24 259:3 /me/my\040app/build/resources/test /mnt/res rw - ext4 /dev/nvme0n1p3 rw
        51 24 259:3 /me/my\040app /mnt/app rw - ext4 /dev/nvme0n1p3 rw
        52 24 259:2 /me/my\040app/build /mnt/other rw - ext4 /dev/nvme0n1p2 rw
        53 40 259:3 /me/my\040app/build/libs /home/me/my\040app/build/libs rw - ext4 /dev/nvme0n1p3 rw
    """.trimIndent()

    @Test
    fun `a Linux mount of a directory inside the project is told from one of the project, of another disk or onto itself`() {
        assertEquals(listOf("/mnt/res" to "build/resources/test"), InnerDirectories.mounted(mountinfo, "/home/me/my app"))
        assertTrue(InnerDirectories.mounted("garbage", "/home/me/my app").isEmpty())
    }

    @Test
    fun `in a container the project's place on its disk comes from its own mount`() {
        val container = """
            1 0 0:50 / / rw - overlay overlay rw
            2 1 259:3 /me/app /work rw - ext4 /dev/nvme0n1p3 rw
            3 1 259:3 /me/app/build/resources /res rw - ext4 /dev/nvme0n1p3 rw
        """.trimIndent()
        assertEquals(listOf("/res" to "build/resources"), InnerDirectories.mounted(container, "/work"))
    }

    @Test
    fun `only an alias at, above or below one of the classpath's own directories counts`() {
        val counted = listOf("a" to "build", "b" to "build/resources/test", "c" to "build/resources/test/deep")
        assertEquals(counted, InnerDirectories.showing(counted + ("d" to "src/main") + ("e" to "build/resources/tests"), listOf("build/resources/test")))
    }

    @Test
    fun `a drive subst gives a directory inside the project is told from one of the project or elsewhere`() {
        val listing = "X:\\: => C:\\proj\r\nY:\\: => D:\\other\\build\r\nZ:\\: => c:\\Proj\\build\\resources\\test\r\n"
        assertEquals(listOf("Z:" to "build/resources/test"), InnerDirectories.substituted(listing, "C:\\proj"))
        assertTrue(InnerDirectories.substituted("", "C:\\proj").isEmpty())
    }
}
