package io.github.zeuspizza.yoriwake.agent.engines

import io.github.zeuspizza.yoriwake.agent.host.GradleHost
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The rewrite of the host's JUnit 4 executor, Gradle's or Surefire's, which asks the agent whether to leave a class out.
 *
 * Its bytecode lands in the host's own worker, so a class the verifier rejects fails the host's build
 * outright. Each case loads the rewritten class and runs it, which is what verifies it; with no
 * judgement active the agent leaves nothing out.
 */
class JUnit4ExecutorRewriteTest {

    private fun rewritten(type: Class<*>, method: String, descriptor: String): ByteArray? {
        return JUnit4Hook.rewriteExecutor(bytesOf(type), method, descriptor)
    }

    private fun bytesOf(type: Class<*>): ByteArray =
        type.getResourceAsStream("/" + type.name.replace('.', '/') + ".class")!!.readBytes()

    private fun load(type: Class<*>, bytes: ByteArray): Any {
        val loader = object : ClassLoader(type.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == type.name) defineClass(name, bytes, 0, bytes.size) else super.loadClass(name, resolve)
        }
        return loader.loadClass(type.name).getDeclaredConstructor().newInstance()
    }

    @Test
    fun `Gradle 8's executor is rewritten to ask, verifies, and still runs the class`() {
        val bytes = assertNotNull(rewritten(ExecutorStandIns.Gradle8::class.java, "runTestClass", "(Ljava/lang/String;)V"))
        assertContains(String(bytes, Charsets.ISO_8859_1), "io.github.zeuspizza.yoriwake.agent.engines.JUnit4Selection")

        val executor = load(ExecutorStandIns.Gradle8::class.java, bytes)
        executor.javaClass.getMethod("execute", String::class.java).invoke(executor, TwoTests::class.java.name)

        @Suppress("UNCHECKED_CAST")
        val ran = executor.javaClass.getField("ran").get(executor) as List<String>
        assertTrue(TwoTests::class.java.name in ran)
    }

    @Test
    fun `Gradle 9's executor is rewritten to ask, verifies, and still builds the request`() {
        val bytes = assertNotNull(rewritten(ExecutorStandIns.Gradle9::class.java, "buildFilteredRequest",
            "(Ljava/lang/Class;)Lorg/junit/runner/Request;"))

        val executor = load(ExecutorStandIns.Gradle9::class.java, bytes)
        assertNotNull(executor.javaClass.getMethod("request", Class::class.java).invoke(executor, TwoTests::class.java))
    }

    @Test
    fun `the executor of Gradle 9 before 9_10 and from it on is rewritten by whichever of its methods it has`() {
        val methods = GradleHost.junit4Executor("org/gradle/api/internal/tasks/testing/junit/JUnitTestExecutor")
        for (type in listOf(ExecutorStandIns.Gradle9::class.java, ExecutorStandIns.Gradle910::class.java)) {
            val bytes = assertNotNull(JUnit4Hook.rewriteExecutor(bytesOf(type), methods), type.simpleName)
            assertContains(String(bytes, Charsets.ISO_8859_1), "io.github.zeuspizza.yoriwake.agent.engines.JUnit4Selection")

            val executor = load(type, bytes)
            assertNotNull(executor.javaClass.getMethod("request", Class::class.java).invoke(executor, TwoTests::class.java))
        }
        assertNull(JUnit4Hook.rewriteExecutor(bytesOf(ExecutorStandIns.Unknown::class.java), methods))
    }

    @Test
    fun `an executor without the shape is left as it was`() {
        assertNull(rewritten(ExecutorStandIns.Unknown::class.java, "runTestClass", "(Ljava/lang/String;)V"))
    }

    private val surefireProvider = "org.apache.maven.surefire.junit4.JUnit4Provider"
    private val surefireExecute =
        "(Ljava/lang/Class;Lorg/apache/maven/surefire/common/junit4/Notifier;Lorg/junit/runner/manipulation/Filter;)V"

    @Test
    fun `Surefire's JUnit 4 provider is rewritten to ask, verifies, and still runs the class`() {
        val provider = Class.forName(surefireProvider)
        val original = provider.getResourceAsStream("/" + provider.name.replace('.', '/') + ".class")!!.readBytes()
        val bytes = assertNotNull(JUnit4Hook.rewriteSurefireExecutor(original, "execute", surefireExecute))
        assertContains(String(bytes, Charsets.ISO_8859_1), "io.github.zeuspizza.yoriwake.agent.engines.JUnit4Selection")

        val loader = object : ClassLoader(provider.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> =
                if (name == provider.name) defineClass(name, bytes, 0, bytes.size) else super.loadClass(name, resolve)
        }
        val rewritten = loader.loadClass(provider.name)
        val notifierType = Class.forName("org.apache.maven.surefire.common.junit4.Notifier")
        val notifier = notifierType.getMethod("pureNotifier").invoke(null) as org.junit.runner.notification.RunNotifier
        val result = org.junit.runner.Result()
        notifier.addListener(result.createListener())
        rewritten.getDeclaredMethod("execute", Class::class.java, notifierType, org.junit.runner.manipulation.Filter::class.java)
            .apply { isAccessible = true }
            .invoke(null, TwoTests::class.java, notifier, null)
        kotlin.test.assertEquals(2, result.runCount)
    }

    @Test
    fun `a provider method without Surefire's shape is left as it was`() {
        val bytes = ExecutorStandIns.Gradle8::class.java
            .getResourceAsStream("/" + ExecutorStandIns.Gradle8::class.java.name.replace('.', '/') + ".class")!!.readBytes()
        assertNull(JUnit4Hook.rewriteSurefireExecutor(bytes, "runTestClass", "(Ljava/lang/String;)V"))
    }
}
