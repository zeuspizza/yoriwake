package io.github.zeuspizza.yoriwake.gradle.capture

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a test JVM that is told no time zone takes from the machine, whatever the build's own JVM was told. */
class MachineDefaultsTest {

    @TempDir
    lateinit var dir: File

    @Test
    fun `the zone is the one the system's file links to, else its content's`() {
        assumeTrue(File.separatorChar == '/', "Windows has no such file, and turns the link's slashes round")
        val link = File(dir, "localtime")
        assumeTrue(runCatching { Files.createSymbolicLink(link.toPath(), File("/usr/share/zoneinfo/Europe/Vienna").toPath()) }.isSuccess)
        val none = File(dir, "absent")
        assertEquals("Europe/Vienna", MachineDefaults.zoneOf(link, none))
        // An older JDK asks the other file first, so one that disagrees is told too.
        val timezone = File(dir, "timezone").apply { writeText("Europe/Vienna\n") }
        assertEquals("Europe/Vienna", MachineDefaults.zoneOf(link, timezone))
        timezone.writeText("Etc/UTC\n")
        assertEquals("Europe/Vienna, Etc/UTC in timezone", MachineDefaults.zoneOf(link, timezone))

        val copy = File(dir, "copy").apply { writeText("rules") }
        val byContent = assertNotNull(MachineDefaults.zoneOf(copy, none))
        copy.writeText("other rules")
        assertNotEquals(byContent, MachineDefaults.zoneOf(copy, none))
        assertNull(MachineDefaults.zoneOf(none, none))
    }

    @Test
    fun `a time zone the build's own JVM was given is not the machine's`() {
        assumeTrue(File("/etc/localtime").exists())
        val before = TimeZone.getDefault()
        val asked = MachineDefaults().zone()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(if (before.id == "Asia/Tokyo") "UTC" else "Asia/Tokyo"))
            assertEquals(asked, MachineDefaults().zone())
        } finally {
            TimeZone.setDefault(before)
        }
    }

    @Test
    fun `the locale is told for formats too where it is another than for texts`() {
        val before = Locale.Category.values().associateWith(Locale::getDefault)
        try {
            Locale.setDefault(Locale.Category.DISPLAY, Locale.US)
            Locale.setDefault(Locale.Category.FORMAT, Locale.US)
            assertEquals("en-US", MachineDefaults.localeOf(listOf("-Xmx1g")))
            Locale.setDefault(Locale.Category.FORMAT, Locale.GERMANY)
            assertEquals("en-US, formats de-DE", MachineDefaults.localeOf(emptyList()))
            // A JVM told a language does not know the machine's.
            assertTrue(MachineDefaults.localeOf(listOf("-Duser.language=en")).startsWith("LC_ALL="))
        } finally {
            before.forEach { (category, locale) -> Locale.setDefault(category, locale) }
        }
    }

    private val machine = MachineDefaults({ "machine" }, { "machine" })

    private fun view(properties: List<String> = emptyList(), arguments: List<String> = properties, environment: Map<String, String> = emptyMap()) =
        EnvironmentFingerprint.View("21", "v", null, "Linux", "amd64", properties, environment, arguments = arguments)

    @Test
    fun `a zone or locale set where no comparison shows it is told itself`() {
        val tools = mapOf("JAVA_TOOL_OPTIONS" to "-Xss2m -Duser.timezone=Europe/Vienna '-Duser.language=de'")
        assertEquals("user.timezone=Europe/Vienna", machine.zoneOf(view(environment = tools)))
        assertEquals("user.language=de machine", machine.localeOf(view(environment = tools)))
        assertEquals("user.timezone=UTC", machine.zoneOf(view(arguments = listOf("-Duser.timezone=UTC"))), "from a file Maven's argLine names")
        assertEquals(emptyList(), machine.taken(view(environment = tools)))
    }

    @Test
    fun `a language Surefire sets once the JVM runs leaves the locale the machine's, a zone does not`() {
        val late = view(properties = listOf("-Duser.language=en", "-Duser.timezone=UTC"), arguments = emptyList())
        assertEquals("machine", machine.localeOf(late))
        assertNull(machine.zoneOf(late))
        assertEquals("machine", machine.localeOf(view(listOf("-Duser.language=en"))), "the country is still the machine's")
    }

    @Test
    fun `a listed variable's zone, and what is no name of one, are not shown`() {
        val tools = view(environment = mapOf("JAVA_TOOL_OPTIONS" to "'-Duser.timezone=UTC -Ddb.password=hunter2' -Duser.language=de"))
        assertEquals("user.timezone=(no name)", machine.zoneOf(tools))
        assertEquals("set by JAVA_TOOL_OPTIONS", machine.zoneOf(tools) { it == "JAVA_TOOL_OPTIONS" })
        assertEquals("user.language=(listed) machine", machine.localeOf(tools) { it == "user.language" })
        // The build's own JVM told a language: what is left are the variables, a listed one's value left out.
        val told = MachineDefaults.localeOf(listOf("-Duser.language=en")) { true }
        assertTrue(told.split(' ').all { it.endsWith("=") || it.endsWith("=(listed)") }, told)
        val alone = view(environment = mapOf("LC_ALL" to "a b", "LANG" to "de_DE.UTF-8@euro")).copy(localeFrom = MachineDefaults.LocaleFrom.VARIABLES)
        assertEquals("LC_ALL=(no name) LC_CTYPE= LC_MESSAGES= LANG=de_DE.UTF-8@euro", machine.localeOf(alone))
    }
}
