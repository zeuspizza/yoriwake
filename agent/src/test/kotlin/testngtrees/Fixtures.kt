package testngtrees

import org.testng.annotations.BeforeMethod
import org.testng.annotations.Factory
import org.testng.annotations.Test

// Top-level classes: TestNG finds no dependency in a nested one. Nothing here runs: a dry run lists it.

class Login {
    @Test(groups = ["login"]) fun logsIn() {}
    @Test fun looksAround() {}
}

class Steps {
    @Test fun opens() {}
    @Test(dependsOnMethods = ["opens"]) fun fills() {}
    @Test(dependsOnMethods = ["fills"]) fun closes() {}
    @Test fun alone() {}
}

class Order {
    @Test(dependsOnGroups = ["log.*"]) fun byGroupPattern() {}
    @Test(dependsOnMethods = ["testngtrees.Steps.fills"]) fun byOtherClass() {}
    @Test(dependsOnMethods = ["testngtrees.Login.log.*"]) fun byMethodPattern() {}
    @Test(dependsOnMethods = ["testngtrees.Login.logsIn"], alwaysRun = true) fun whateverHappens() {}
    @Test(dependsOnGroups = ["login", "nowhere"], ignoreMissingDependencies = true) fun withOneMissing() {}
    @Test fun alone() {}
}

/** Names another class's method and has one of that name itself. */
class SameName {
    @Test fun opens() {}
    @Test(dependsOnMethods = ["testngtrees.Steps.opens"]) fun pays() {}
    @Test(dependsOnMethods = ["testngtrees.Steps.(opens|fills)"]) fun ships() {}
}

/** As [SameName], for a method a superclass declares and [FirstSub] and [SecondSub] run. */
class SameNameInherited {
    @Test fun prepares() {}
    @Test(dependsOnMethods = ["testngtrees.Base.prepares"]) fun pays() {}
}

class AddsDependencies : org.testng.IAnnotationTransformer {
    override fun transform(
        annotation: org.testng.annotations.ITestAnnotation, type: Class<*>?,
        constructor: java.lang.reflect.Constructor<*>?, method: java.lang.reflect.Method?,
    ) {
        if (method?.name == "alone") annotation.dependsOnMethods = arrayOf("opens")
    }
}

class AddsGroups : org.testng.IAnnotationTransformer {
    override fun transform(
        annotation: org.testng.annotations.ITestAnnotation, type: Class<*>?,
        constructor: java.lang.reflect.Constructor<*>?, method: java.lang.reflect.Method?,
    ) {
        annotation.groups = arrayOf("login")
    }
}

class AddsNone : org.testng.IAnnotationTransformer

@Test(dependsOnGroups = ["login"])
class WholeClass {
    fun inherits() {}
}

open class Base {
    @Test open fun prepares() {}
    @Test(dependsOnMethods = ["prepares"]) fun uses() {}
}

class FirstSub : Base()

class SecondSub : Base()

class Overriding : Base() {
    @Test override fun prepares() {}
}

class Made(@Suppress("unused") private val of: Int) {
    @Test fun first() {}
    @Test(dependsOnMethods = ["first"]) fun second() {}
}

class Maker {
    @Factory fun make(): Array<Any> = arrayOf(Made(1), Made(2))
}

/** Its configuration method depends on another, and no test does. */
class Configured {
    @BeforeMethod fun first() {}
    @BeforeMethod(dependsOnMethods = ["first"]) fun second() {}
    @Test fun runs() {}
    @Test fun other() {}
}

/** Never given to the dry run, as a class the listener did not hear of. */
class Unheard {
    @Test fun runs() {}
    @Test fun other() {}
}

/** As [Unheard], with a dependency its superclass declares. */
class UnheardDeclaring : UnheardBase()

open class UnheardBase {
    @Test fun runs() {}
    @Test(dependsOnMethods = ["runs"]) fun follows() {}
}
