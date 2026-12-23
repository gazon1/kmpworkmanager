plugins {
    kotlin("jvm") version "2.1.21"
}

kotlin {
    jvmToolchain(17)
}

val coreVersion = providers.gradleProperty("coreVersion").orElse(
    providers.fileContents(layout.projectDirectory.file("../../gradle.properties")).asText.map { content ->
        content.lineSequence().first { it.startsWith("VERSION_NAME=") }.substringAfter('=')
    }
)

dependencies {
    implementation("dev.brewkits:kmpworkmanager-core:${coreVersion.get()}")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
