// A minimal Android app tested under Robolectric, to check what the plugin captures and selects
// when tests run inside Robolectric's sandbox loader: Robolectric defines every class it runs from
// bytes it read itself, loads native code, and runs one test once per SDK.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        mavenLocal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "demo-robolectric"
include(":app")
// Only for the run that needs it: its package, android.app, would otherwise join the derived scope.
if (providers.gradleProperty("hiddenSignature").isPresent) include(":hidden-stubs")
