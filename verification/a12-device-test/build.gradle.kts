plugins {
    id("com.android.application") version "8.7.3"
    kotlin("android") version "2.0.21"
}

android {
    namespace = "de.ringmilo.inkcard.verification"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.ringmilo.inkcard.verification"
        minSdk = 31
        targetSdk = 35
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

val libraryBuild = project(":inkcard-a12").layout.buildDirectory

dependencies {
    implementation(files(libraryBuild.file("outputs/aar/inkcard-a12-release.aar"))
        .builtBy(":inkcard-a12:bundleReleaseAar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
}
