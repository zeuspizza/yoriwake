package io.github.zeuspizza.yoriwake.gradle.wiring

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Which options start a test JVM that may run code beside its tests. */
class JvmStartTest {

    @TempDir
    lateinit var dir: File

    /** Gradle takes none of it for an input, and a heap too small to read the map runs every test. */
    @Test
    fun `whatever of how a test JVM is started is no input of the task has a digest of its own`() {
        var number = 0
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        fun digest(vararg provided: String, change: TestTask.() -> Unit = {}) = JvmStart.digestOf(
            project.tasks.register("t${number++}", TestTask::class.java).get().apply {
                jvmArgumentProviders.add { provided.toList() }
                change()
            },
        )
        val agent = "jacocoagent.jar=destfile=build/jacoco/test.exec"
        assertEquals(digest("-Xmx1g", "-Dport=4711"), digest("-Xmx1g", "-Dport=4712"))
        assertEquals(digest("-Xmx1g", "-javaagent:/a/$agent"), digest("-Xmx1g", "-javaagent:/b/c/$agent"))
        val different = listOf(
            digest(), digest("-Xmx1g"), digest("-Xmx8m"), digest("-Xss1m, -Xmx8m"), digest("-Xss1m", "-Xmx8m"), digest("-javaagent:/a/$agent"),
            digest("-javaagent:/a/$agent,append=false"), digest { maxParallelForks = 2 }, digest { forkEvery = 1 }, digest { workingDir = dir.parentFile },
            digest { workingDir = File(dir, "not there") }.also { File(dir, "not there").mkdirs() }, digest { workingDir = File(dir, "not there") },
        )
        assertEquals(different.size, different.toSet().size)
    }

    private fun unknown(vararg options: String, environment: Map<String, String> = emptyMap()) = JvmStart.unknown(options.toList(), environment)

    @Test
    fun `options that run nothing are known`() {
        assertNull(unknown())
        assertNull(
            unknown(
                "--add-opens=java.base/java.lang=ALL-UNNAMED", "--add-opens", "java.base/java.util=ALL-UNNAMED", "-Xmx512m", "-Xss1m", "-ea", "-da:dev.sample",
                "-XX:+EnableDynamicAgentLoading", "-XX:MaxMetaspaceSize=256m", "-XX:+UseParallelGC", "-Dfile.encoding=UTF-8", "-Duser.language=en",
                "-Djava.io.tmpdir=/tmp", "-Dapp.home=/x", "-Dflag", "--enable-preview", "-javaagent:/p/build/yoriwake/org.jacoco.agent-0.8.13.jar=append=true",
                "-javaagent:/p/build/tmp/expandedArchives/org.jacoco.agent-0.8.12.jar_ab/jacocoagent.jar=destfile=build/jacoco/test.exec,append=true",
                environment = mapOf("PATH" to "/bin", "JAVA_HOME" to "/jdk"),
            ),
        )
    }

    @Test
    fun `an agent, a class the JDK loads by a property and any option not listed are told`() {
        listOf(
            "-javaagent:/m2/mockito-core-5.16.1.jar", "-javaagent:/p/own.jar=jacocoagent.jar", "-javaagent:/p/jacocoagent-own.jar", "-javaagent:/p/own-jacocoagent.jar", "-agentlib:jdwp=transport=dt_socket", "-agentpath:/x.so",
            "-Xbootclasspath/a:/x.jar", "-Djava.util.logging.config.class=dev.Own", "-Djava.system.class.loader=dev.Own", "-Djavax.net.ssl.trustStore=x",
            "-XX:OnOutOfMemoryError=run", "-XX:Flags=x", "-XX:VMOptionsFile=x", "@options", "-cp", "-Xint",
        ).forEach { assertEquals(it, unknown("-ea", it, "-Xmx1g")) }
        listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "OPENJ9_JAVA_OPTIONS", "IBM_JAVA_OPTIONS", "java_tool_options").forEach {
            assertEquals(it.uppercase(), unknown(environment = mapOf(it to "-ea")))
        }
    }
}
