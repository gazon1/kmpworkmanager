rootProject.name = "ksp-consumer-sample"

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
        google()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

val backendGroup = providers.gradleProperty("backendGroup").getOrElse("dev.brewkits")

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    url = uri(providers.gradleProperty("backendRepository")
                        .getOrElse("../../build/maven-central-staging"))
                }
            }
            filter { includeGroup(backendGroup) }
        }
        mavenCentral()
        google()
    }
}

include(":consumer-jvm")
include(":consumer-android")
