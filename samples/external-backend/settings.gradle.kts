rootProject.name = "external-backend-sample"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    url = uri(providers.gradleProperty("coreRepository")
                        .getOrElse("../../build/maven-central-staging"))
                }
            }
            filter { includeGroup("dev.brewkits") }
        }
        google()
        mavenCentral()
    }
}
