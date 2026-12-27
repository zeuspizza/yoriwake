package io.github.zeuspizza.yoriwake.gradle.wiring

import groovy.lang.Closure
import org.gradle.api.tasks.testing.AbstractTestTask
import org.gradle.api.tasks.testing.Test
import java.lang.reflect.Proxy

/**
 * The listeners a build or a plugin adds to a test task itself. One can write a file as the tests run
 * that a test reads, and no input of the task or record of the map shows what its code does. Gradle has
 * no way to list them, so its own lists are read; a listener of the whole build (`gradle.addListener`)
 * is in none of them.
 */
internal object TestListeners {

    /** Gradle's lists of a task's listeners, by the method that adds to each. */
    private val LISTS = mapOf(
        "addTestListener" to "testListenerSubscriptions",
        "addTestOutputListener" to "testOutputListenerSubscriptions",
        // Since Gradle 9.
        "addTestMetadataListener" to "testMetadataListenerSubscriptions",
    )

    /** The published listeners whose code was read: each reports the results to its plugin, and writes nothing a test could read. */
    private val READ = setOf(
        // Android Gradle plugin 7.4.2 to 9.5.2, on every unit test task.
        "com.android.build.gradle.tasks.AndroidAnalyticsTestListener",
        // Kotlin Gradle plugin 1.9.22 to 2.4.21, on a multiplatform module's test tasks.
        "org.jetbrains.kotlin.gradle.testing.internal.KotlinTestReport\$FailedTestListener",
    )

    const val UNREAD = "listeners that could not be read"

    /**
     * What names [test]'s listeners but yoriwake's and those of [READ], as the build writes them
     * (`beforeSuite {}`, `addTestListener(com.acme.Marker)`); null when it has none, and [UNREAD] where
     * Gradle keeps them otherwise than expected.
     */
    fun of(test: Test): String? = runCatching {
        LISTS.flatMap { (method, field) -> listeners(test, field).mapNotNull { named(it, method) } }
    }.getOrElse { return UNREAD }.distinct().sorted().ifEmpty { null }
        ?.let { (if (it.size == 1) "listener " else "listeners ") + it.joinToString() }

    private fun listeners(test: Test, field: String): List<Any> {
        val declared = AbstractTestTask::class.java.declaredFields.firstOrNull { it.name == field }
        // Every version supported has the first two lists.
            ?: return if (field == LISTS["addTestMetadataListener"]) emptyList() else throw NoSuchFieldException(field)
        val subscriptions = declared.apply { isAccessible = true }.get(test)
        return (subscriptions.field("subscribedListeners") as Collection<*>).filterNotNull()
    }

    private fun named(listener: Any, method: String): String? {
        // How Gradle keeps `beforeSuite {}` and its like, whose own class is Gradle's.
        runCatching { listener.field("closure") as Closure<*> }.getOrNull()?.let { return "${listener.field("methodName")} {}" }
        val type = listener.javaClass
        return when {
            type.name.startsWith("io.github.zeuspizza.yoriwake.") || type.name in READ -> null
            Proxy.isProxyClass(type) || type.isSynthetic || listener is Closure<*> -> "$method {}"
            else -> "$method(${ActionOrigin.classBehind(type.name)})"
        }
    }

    private fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
}
