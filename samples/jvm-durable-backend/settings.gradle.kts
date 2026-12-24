rootProject.name = "jvm-durable-backend-sample"

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    url = uri(providers.gradleProperty("backendRepository")
                        .getOrElse("../../build/maven-central-staging"))
                }
            }
            filter { includeGroup("dev.brewkits") }
        }
        mavenCentral()
    }
}
