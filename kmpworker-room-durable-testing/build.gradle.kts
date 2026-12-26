plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary)
    id("com.google.devtools.ksp") version "2.1.21-2.0.1"
}

// Unpublished test fixture: a Room database with an application entity and DAO, shared by the
// JVM and Android test suites of :kmpworker-room-durable. A test source set cannot run KSP on
// its own for Android unit tests, so the fixture is a tiny main-source module of its own.
val roomVersion = "3.0.3"
val sqliteVersion = "2.7.1"

kotlin {
    androidTarget {
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
                }
            }
        }
    }
    jvm()
    jvmToolchain(17)

    sourceSets {
        commonMain.dependencies {
            api("androidx.room3:room3-runtime:$roomVersion")
            api("androidx.sqlite:sqlite-bundled:$sqliteVersion")
        }
    }
}

android {
    namespace = "dev.brewkits.kmpworkmanager.durable.room.testing"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    add("kspAndroid", "androidx.room3:room3-compiler:$roomVersion")
    add("kspJvm", "androidx.room3:room3-compiler:$roomVersion")
}
