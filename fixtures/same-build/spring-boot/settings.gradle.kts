pluginManagement {
    repositories {
        // yoriwake's repository goes here
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}
rootProject.name = "spring-boot"
include("app", "lib")
