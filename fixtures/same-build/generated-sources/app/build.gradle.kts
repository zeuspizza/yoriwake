plugins {
    id("sample.java-conventions")
    // yoriwake goes here
}
val generate by tasks.registering(Copy::class) {
    from("src/templates")
    into(layout.buildDirectory.dir("generated/sources/sample"))
}
sourceSets.main {
    java.srcDir(generate)
}
dependencies {
    implementation(project(":lib"))
}
tasks.check {
    dependsOn(tasks.jacocoTestCoverageVerification)
}
