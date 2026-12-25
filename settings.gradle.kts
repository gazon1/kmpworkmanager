rootProject.name = "KMPWorkManager"
// Temporarily disabled to avoid accessor generation issues
// enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        maven {
            name = "FacadePublicationStaging"
            url = uri(rootDir.resolve("build/maven-central-staging"))
            content {
                includeGroup("dev.brewkits")
                onlyForConfigurations("publishedFacadeApiClasspath")
            }
        }
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

include(":kmpworker-core")
include(":kmpworker-jvm")
// The opt-in durable JVM backend (issues #42-#46). It is a separate artifact on purpose:
// the default in-process JVM backend must keep its "Core and the Kotlin standard library
// only" dependency promise, and db-scheduler belongs to the durable backend alone.
include(":kmpworker-jvm-durable")
include(":kmpworker")
include(":kmpworker-http")
include(":kmpworker-annotations")
include(":kmpworker-ksp")
include(":kmpworker-testing-android")
include(":kmpworker-testing")
// Optional DI integration: Koin lives here and nowhere else. Core, the Android facade and
// the JVM backend must never acquire a transitive Koin dependency.
include(":kmpworker-koin")
include(":composeApp")

// Spike modules are not published. They exist to evaluate candidate engines before a
// production dependency is taken (see issue #39 -> docs/decisions/2026-12-23-db-scheduler-spike.md).
include(":spikes:db-scheduler-spike")
include(":spikes:room-scheduler-spike")
