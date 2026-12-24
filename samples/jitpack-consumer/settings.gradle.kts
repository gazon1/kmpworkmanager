rootProject.name = "jitpack-consumer-sample"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // The sample resolves the published coordinates only from JitPack; no local
        // staging repository, Maven Local, project dependency or checkout is consulted.
        exclusiveContent {
            forRepository {
                maven { url = uri("https://jitpack.io") }
            }
            filter {
                includeGroup("com.github.gazon1.kmpworkmanager")
            }
        }
    }
}

include(":consumer-jvm")
include(":consumer-android")
