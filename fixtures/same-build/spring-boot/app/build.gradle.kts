plugins {
    java
    jacoco
    id("org.springframework.boot") version "4.1.2"
    id("io.spring.dependency-management") version "1.1.7"
    id("org.gradle.test-retry") version "1.6.4"
    // yoriwake goes here
}
dependencies {
    implementation(project(":lib"))
    implementation("org.springframework.boot:spring-boot-starter")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test {
    useJUnitPlatform()
    retry {
        maxRetries = 1
    }
}
tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports.xml.required = true
}
