plugins {
    `java-library`
    `java-test-fixtures`
    jacoco
    id("com.gradleup.shadow") version "9.2.2"
    id("com.diffplug.spotless") version "8.4.0"
    id("net.ltgt.errorprone") version "5.2.0"
    // yoriwake goes here
}
dependencies {
    implementation(project(":lib"))
    errorprone("com.google.errorprone:error_prone_core:2.50.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
spotless {
    java {
        trimTrailingWhitespace()
        endWithNewline()
    }
}
tasks.test {
    useJUnitPlatform()
}
tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports.xml.required = true
}
