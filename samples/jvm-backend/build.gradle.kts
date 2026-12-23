plugins {
    kotlin("jvm") version "2.1.21"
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
    // The published JVM backend. It brings the Core SPI transitively - nothing else.
    implementation("dev.brewkits:kmpworkmanager-jvm:${backendVersion.get()}")
    testImplementation(kotlin("test"))
}
