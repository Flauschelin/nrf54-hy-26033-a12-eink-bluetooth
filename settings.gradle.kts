pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "nrf54-hy-26033-a12-eink-bluetooth"
include(":inkcard-a12")
include(":a12-device-test")
project(":a12-device-test").projectDir = file("verification/a12-device-test")
