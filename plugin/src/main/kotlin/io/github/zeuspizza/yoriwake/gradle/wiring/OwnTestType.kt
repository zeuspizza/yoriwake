package io.github.zeuspizza.yoriwake.gradle.wiring

import org.gradle.api.tasks.testing.Test
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * A test task type that overrides a method of Gradle's `Test`, such as `executeTests`. As it runs it can hand
 * its tests anything its inputs, its fields or its code hold, and the text a build edit is compared by need not
 * say so; as for an action of the build's, no record shows it.
 */
internal object OwnTestType {

    /**
     * The published types whose code was read, by the methods they override: none hands its tests anything but
     * what the task's inputs show. A version that overrides another method is not one that was read, and a type
     * that extends one of these is judged by what it overrides itself.
     */
    private val READ = mapOf(
        // Android Gradle plugin 7.4.2 to 9.5.2.
        "com.android.build.gradle.tasks.factory.AndroidUnitTest" to setOf("executeTests", "getIgnoreFailures"),
        // Kotlin Gradle plugin 1.9.22 to 2.4.21.
        "org.jetbrains.kotlin.gradle.targets.jvm.tasks.KotlinJvmTest" to setOf("createTestExecuter"),
        // IntelliJ Platform Gradle plugin 2.17.0.
        "org.jetbrains.intellij.platform.gradle.tasks.TestIdeTask" to setOf("executeTests"),
    )

    /** Gradle's own action of a test task, by name: a build's type can bring one of the same name and other parameters. */
    private const val RUN = "executeTests"

    /** Named as the action it is, since Gradle calls the run of any test task `Execute executeTests`; null for any other type. */
    fun action(test: Test): String? {
        val types = generateSequence<Class<*>>(declared(test.javaClass)) { it.superclass }.takeWhile { it != Test::class.java }.toList()
        // Of several, the one the tests are run in, which is the one the setting for what it sets there is offered for.
        val overridden = types.flatMap { type -> overriddenBy(type) - READ[type.name].orEmpty() }
            .minWithOrNull(compareBy({ it != RUN }, { it })) ?: return null
        return "Execute executeTests of the task type ${types.first().name}, which overrides $overridden"
    }

    /** The methods of `Test`, or of a type in [READ], that [type] overrides; one of its own parent's is no more than its own code. */
    private fun overriddenBy(type: Class<*>): Set<String> {
        val inherited = generateSequence(type.superclass) { it.superclass }
            .filter { it.isAssignableFrom(Test::class.java) && it != Any::class.java || it.name in READ }
            .flatMap { it.declaredMethods.asSequence() }.filterNot { Modifier.isPrivate(it.modifiers) }.mapTo(HashSet(), ::signature)
        return type.declaredMethods.filter { hasBody(it) && (signature(it) in inherited || it.name == RUN) }.mapTo(HashSet()) { it.name }
    }

    /** Not an abstract one, which Gradle fills in, as it does an input's. */
    private fun hasBody(method: Method) = !method.isSynthetic && method.modifiers and (Modifier.STATIC or Modifier.ABSTRACT or Modifier.PRIVATE) == 0

    private fun signature(method: Method) = method.name to method.parameterTypes.toList()

    /** The type a person wrote, of one Gradle generated a subclass for. */
    private fun declared(type: Class<*>): Class<*> = type.superclass?.takeIf { type.name == it.name + "_Decorated" } ?: type
}
