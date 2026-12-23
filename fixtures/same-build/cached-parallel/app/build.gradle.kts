plugins {
    java
    jacoco
    // yoriwake goes here
}
dependencies {
    implementation(project(":lib"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
val directory = layout.buildDirectory.dir("own")
tasks.test {
    useJUnitPlatform()
    setForkEvery(1)
    maxParallelForks = 2
    outputs.dir(directory).withPropertyName("own")
    val own = directory
    doFirst { own.get().file("before.txt").asFile.writeText("before the tests") }
    doLast { own.get().file("after.txt").asFile.writeText("after the tests") }
}
tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports.xml.required = true
}
