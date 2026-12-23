plugins {
    java
    jacoco
    id("org.gradlex.extra-java-module-info") version "1.9"
    // yoriwake goes here
}
extraJavaModuleInfo {
    failOnMissingModuleInfo = false
    // Without a name to write, the plugin hands a jar on as it is, and nothing is rewritten.
    automaticModule("lib.jar", "lib")
}
testing {
    suites {
        val test by getting(JvmTestSuite::class) {
            useJUnitJupiter("5.11.4")
        }
        register<JvmTestSuite>("integrationTest") {
            useJUnitJupiter("5.11.4")
            dependencies {
                implementation(project())
                implementation(project(":lib"))
            }
            targets.all { testTask { mustRunAfter(test) } }
        }
    }
}
dependencies {
    implementation(project(":lib"))
}
tasks.jacocoTestReport {
    val integrationTest = tasks.named<Test>("integrationTest")
    dependsOn(tasks.test, integrationTest)
    executionData(integrationTest.get())
    reports.xml.required = true
}
tasks.jacocoTestCoverageVerification {
    dependsOn(tasks.test)
    violationRules { rule { limit { minimum = "0.5".toBigDecimal() } } }
}
tasks.check {
    dependsOn(testing.suites.named("integrationTest"), tasks.jacocoTestCoverageVerification)
}
