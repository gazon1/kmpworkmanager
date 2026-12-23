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
include(":kmpworker")
include(":kmpworker-http")
include(":kmpworker-annotations")
include(":kmpworker-ksp")
include(":kmpworker-testing-android")
include(":kmpworker-testing")
include(":composeApp")
