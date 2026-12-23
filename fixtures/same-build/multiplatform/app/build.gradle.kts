plugins {
    kotlin("multiplatform") version "2.2.21"
    id("com.android.kotlin.multiplatform.library") version "@android@"
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
    jacoco
    // yoriwake goes here
}
kotlin {
    jvm()
    @block@ {
        namespace = "sample.app"
        compileSdk = 35
        minSdk = 24
        @hostTest@ {}
    }
    sourceSets {
        commonTest.dependencies { implementation(kotlin("test")) }
        jvmMain.dependencies { implementation(project(":lib")) }
        getByName("androidHostTest").dependencies {
            implementation(kotlin("test-junit5"))
            runtimeOnly("org.junit.platform:junit-platform-launcher")
        }
    }
}
val coverageReport by tasks.registering(JacocoReport::class) {
    val tests = tasks.named<Test>("jvmTest")
    dependsOn(tests)
    executionData(tests.get())
    sourceDirectories.from("src/commonMain/kotlin")
    classDirectories.from(layout.buildDirectory.dir("classes/kotlin/jvm/main"))
    reports.xml.required = true
}
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("junit.jupiter.testclass.order.default", "org.junit.jupiter.api.ClassOrderer\$ClassName")
}
