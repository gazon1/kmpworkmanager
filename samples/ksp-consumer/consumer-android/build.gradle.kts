plugins {
    id("com.android.library")
    kotlin("android")
    id("com.google.devtools.ksp")
}

val backendVersion = providers.gradleProperty("backendVersion").orElse(
    providers.fileContents(layout.projectDirectory.file("../../gradle.properties")).asText.map { content ->
        content.lineSequence().first { it.startsWith("VERSION_NAME=") }.substringAfter('=')
    }
)
val backendGroup = providers.gradleProperty("backendGroup").getOrElse("dev.brewkits")

android {
    namespace = "example.kspconsumer.android"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // The published Android facade (WorkManager/AlarmManager backed) plus the annotations.
    implementation("${backendGroup}:kmpworkmanager:${backendVersion.get()}")
    implementation("${backendGroup}:kmpworker-annotations:${backendVersion.get()}")

    // The published KSP processor. It generates the Android worker factory.
    ksp("${backendGroup}:kmpworker-ksp:${backendVersion.get()}")

    testImplementation("junit:junit:4.13.2")
}
