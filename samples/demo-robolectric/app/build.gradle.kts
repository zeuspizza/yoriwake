plugins {
    id("com.android.application")
    jacoco
}

// Two ways a generated Android project runs its tests: JUnit 4's own runner, as AGP ships it, or
// the JUnit Platform through the vintage engine (`-Pvintage`).
val vintage = providers.gradleProperty("vintage").isPresent
val hiddenSignature = providers.gradleProperty("hiddenSignature").isPresent

android {
    namespace = "dev.demorobolectric"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.demorobolectric"
        minSdk = 24
        targetSdk = 36
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
    // A helper whose signature names a type only Robolectric's sandbox has (`-PhiddenSignature`).
    if (hiddenSignature) sourceSets["test"].java.srcDir("src/testHidden/java")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("androidx.test.ext:junit:1.3.0")
    if (hiddenSignature) testCompileOnly(project(":hidden-stubs"))
    if (vintage) {
        // 5.12 and older fail discovering the whole suite on the `-PhiddenSignature` helper.
        testRuntimeOnly("org.junit.vintage:junit-vintage-engine:5.13.4")
        testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.13.4")
    }
}

tasks.withType<Test>().configureEach {
    if (vintage) useJUnitPlatform()
    // Robolectric's SQLite and graphics modes, LEGACY (Java shadows) or NATIVE (native code), for
    // a run that compares them.
    providers.gradleProperty("sqliteMode").orNull?.let { systemProperty("robolectric.sqliteMode", it) }
    providers.gradleProperty("graphicsMode").orNull?.let { systemProperty("robolectric.graphicsMode", it) }
}
