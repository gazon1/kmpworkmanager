plugins {
    kotlin("jvm")
    id("com.google.devtools.ksp")
}

kotlin {
    jvmToolchain(17)
}

val backendVersion = providers.gradleProperty("backendVersion").orElse(
    providers.fileContents(layout.projectDirectory.file("../../gradle.properties")).asText.map { content ->
        content.lineSequence().first { it.startsWith("VERSION_NAME=") }.substringAfter('=')
    }
)

dependencies {
    // The published Core artifact (SPI + shared contracts) and the annotations artifact.
    implementation("dev.brewkits:kmpworkmanager-core:${backendVersion.get()}")
    implementation("dev.brewkits:kmpworker-annotations:${backendVersion.get()}")

    // The published KSP processor. It generates the portable worker factory.
    ksp("dev.brewkits:kmpworker-ksp:${backendVersion.get()}")

    testImplementation(kotlin("test"))
}
