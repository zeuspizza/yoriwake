plugins {
    alias(libs.plugins.android.application)
    jacoco
    // yoriwake goes here
}

android {
    namespace = "sample.app"
    compileSdk = 35
    defaultConfig {
        minSdk = 24
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.all { it.useJUnitPlatform() }
    }
}

dependencies {
    implementation(project(":library"))
    implementation(project(":jvm"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
val coverageReport by tasks.registering(JacocoReport::class) {
    val tests = tasks.named<Test>("testDebugUnitTest")
    dependsOn(tests)
    executionData(tests.map { it.extensions.getByType<JacocoTaskExtension>().destinationFile!! })
    sourceDirectories.from("src/main/java")
    classDirectories.from(layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes"))
    reports.xml.required = true
}
