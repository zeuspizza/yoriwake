package io.github.zeuspizza.yoriwake.gradle.wiring

import org.junit.jupiter.api.Test
import java.io.File
import java.net.URL
import java.security.CodeSource
import java.security.ProtectionDomain
import java.security.cert.Certificate
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which classes count as the Develocity plugin's own test task actions on a build edit. */
class DevelocityActionTest {

    private val internal = "com.gradle.enterprise.gradleplugin.testacceleration.internal."

    private fun type(name: String): Class<*> = Class.forName(internal + name)

    @Test
    fun `an action under a known name from the executer's jar is trusted, a retry action by its superclass`() {
        assertTrue(isDevelocityAction(type("f.a\$b")))
        assertTrue(isDevelocityAction(type("task.b")))
    }

    @Test
    fun `the subclass Gradle generates for a known action is trusted`() {
        assertTrue(isDevelocityAction(type("task.c\$b_Decorated")))
    }

    @Test
    fun `a class under another name from the same jar is not trusted`() {
        assertFalse(isDevelocityAction(DevelocityActionTest::class.java))
    }

    @Test
    fun `a retry action's name on a class not extending the pair's superclass is not trusted`() {
        assertFalse(isDevelocityAction(type("f.a\$c")))
    }

    @Test
    fun `a known name whose loader cannot load the bundled executer is not trusted`() {
        val here = DevelocityActionTest::class.java.protectionDomain.codeSource.location
        assertFalse(isDevelocityAction(Defining(internal + "task.b", here, executer = false).loadClass(internal + "task.b")))
    }

    @Test
    fun `a known name from another jar than the executer's is not trusted`() {
        val elsewhere = File("elsewhere.jar").absoluteFile.toURI().toURL()
        assertFalse(isDevelocityAction(Defining(internal + "task.b", elsewhere, executer = true).loadClass(internal + "task.b")))
    }

    @Test
    fun `a subclass named as Gradle's generated one but from another jar is not trusted`() {
        val elsewhere = File("elsewhere.jar").absoluteFile.toURI().toURL()
        val name = internal + "task.c\$b_Decorated"
        assertFalse(isDevelocityAction(Defining(name, elsewhere, executer = true).loadClass(name)))
    }

    /** Defines [defined] itself from [location], and finds the bundled executer only when [executer]. */
    private class Defining(private val defined: String, private val location: URL, private val executer: Boolean) :
        ClassLoader(DevelocityActionTest::class.java.classLoader) {

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name == DEVELOCITY_RETRY_EXECUTER && !executer) throw ClassNotFoundException(name)
            if (name != defined) return super.loadClass(name, resolve)
            synchronized(getClassLoadingLock(name)) {
                findLoadedClass(name)?.let { return it }
                val bytes = parent.getResourceAsStream(name.replace('.', '/') + ".class")!!.use { it.readBytes() }
                val domain = ProtectionDomain(CodeSource(location, null as Array<Certificate>?), null)
                return defineClass(name, bytes, 0, bytes.size, domain)
            }
        }
    }
}
