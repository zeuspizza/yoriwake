package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapLocationTest {

    @Test
    fun `a task path becomes a directory name with no path separators`(@TempDir dir: File) {
        // ':' is legal in a Gradle task path and illegal in a Windows path. Left verbatim this
        // fails at directory creation with an error that says nothing about task paths.
        val map = MapLocation.forTask(dir, ":app:test")

        assertTrue(map.name.startsWith("app-test-"), map.name)
        assertFalse(map.path.contains(':') && map.path.indexOf(':') > 2)
    }

    @Test
    fun `task paths that differ only in punctuation do not collide`() {
        // The readable part is lossy by necessity, and ':app:test' and a root task named 'app-test'
        // both reduce to 'app-test'. Sharing a directory, one task's records would silently be
        // read as the other's.
        assertTrue(MapLocation.sanitize(":app:test") != MapLocation.sanitize(":app-test"))
        assertTrue(MapLocation.sanitize(":a b:test") != MapLocation.sanitize(":a_b:test"))
    }

    @Test
    fun `a task's directory name is the one the replay entry computes on its own`() {
        // The entry jar carries no plugin class, so it repeats this naming; its own test pins the same values.
        assertEquals("app-test-1b5d0cae", MapLocation.sanitize(":app:test"))
        assertEquals("test-7f007aca", MapLocation.sanitize(":test"))
    }

    @Test
    fun `task paths differing only in case do not collide`() {
        // Case-insensitive filesystems would otherwise land both in the same directory.
        assertTrue(MapLocation.sanitize(":App:test") != MapLocation.sanitize(":app:test"))
    }

    @Test
    fun `the same task path always yields the same directory`() {
        // The map must be found again next run; an unstable name means a permanently cold map.
        assertEquals(MapLocation.sanitize(":app:test"), MapLocation.sanitize(":app:test"))
    }

    @Test
    fun `the readable part survives so a human can find the directory`() {
        assertTrue(MapLocation.sanitize(":app:integrationTest").startsWith("app-integrationTest-"))
    }

    @Test
    fun `the root project's test task does not produce an empty directory name`() {
        assertTrue(MapLocation.sanitize(":test").startsWith("test-"))
    }

    @Test
    fun `two test tasks in one project get different directories`(@TempDir dir: File) {
        val unit = MapLocation.forTask(dir, ":app:test")
        val integration = MapLocation.forTask(dir, ":app:integrationTest")

        assertTrue(unit.absolutePath != integration.absolutePath)
    }

    @Test
    fun `unusual characters in a task name are replaced rather than passed through`() {
        assertTrue(MapLocation.sanitize(":app:test foo").startsWith("app-test_foo-"))
    }

    @Test
    fun `a path of only separators still yields a usable name`() {
        assertTrue(MapLocation.sanitize("::").startsWith("root-"))
    }

    @Test
    fun `the map lives under the yoriwake root`(@TempDir dir: File) {
        val map = MapLocation.forTask(dir, ":test")

        assertEquals(AgentContract.MAP_ROOT_DIR, map.parentFile.name)
    }

    private fun file(dir: File, path: String, bytes: Int) =
        File(dir, path).apply { parentFile.mkdirs(); writeBytes(ByteArray(bytes)) }

    @Test
    fun `the size a cache keeps leaves out the top-level raw records and selection file`(@TempDir dir: File) {
        file(dir, AgentContract.COVERAGE_FILE, 1000)
        file(dir, "${AgentContract.RAW_DIR}/w1/x", 5000)
        file(dir, AgentContract.SELECTION_FILE, 200)
        // Deeper down, a directory of that name is map content.
        file(dir, "loaded/${AgentContract.RAW_DIR}/y", 300)

        assertEquals(1300L, MapLocation.cachedSize(dir))
    }

    @Test
    fun `an empty map is zero bytes, and a missing one has no size`(@TempDir dir: File) {
        assertEquals(0L, MapLocation.cachedSize(dir))
        assertNull(MapLocation.cachedSize(File(dir, "absent")))
    }

    @Test
    fun `a size is printed in the largest unit that keeps it at one or more`() {
        assertEquals("1023 B", MapLocation.formatSize(1023))
        assertEquals("1.5 KiB", MapLocation.formatSize(1536))
        assertEquals("5.0 MiB", MapLocation.formatSize(5L * 1024 * 1024))
    }
}
