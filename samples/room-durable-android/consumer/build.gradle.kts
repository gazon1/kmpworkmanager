plugins {
    id("com.android.library")
    kotlin("android")
    id("com.google.devtools.ksp")
}

val roomVersion = "3.0.3"
val sqliteVersion = "2.7.1"

val backendVersion = providers.gradleProperty("backendVersion").orElse(
    providers.fileContents(layout.projectDirectory.file("../../../gradle.properties")).asText.map { content ->
        content.lineSequence().first { it.startsWith("VERSION_NAME=") }.substringAfter('=')
    }
)

android {
    namespace = "example.roomdurable"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // The published Android variant of the Room Scheduler Engine.
    implementation("dev.brewkits:kmpworkmanager-room-durable:${backendVersion.get()}")

    // The consumer owns its RoomDatabase and supplies the Android Room driver.
    implementation("androidx.room3:room3-runtime:$roomVersion")
    implementation("androidx.sqlite:sqlite-framework:$sqliteVersion")
    ksp("androidx.room3:room3-compiler:$roomVersion")

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.sqlite:sqlite-framework:$sqliteVersion")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
}
