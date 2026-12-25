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

// Proves that the *root* coordinate resolved to the JVM variant and that Core came in
// transitively. The consumer declares `dev.brewkits:kmpworkmanager-jvm`, never the
// `-jvm` artifact: the variant is selected by Gradle module metadata, and this task is
// what proves that it happened.
val verifyPublishedJvmVariant by tasks.registering {
    group = "verification"
    description = "Fail unless the staged JVM backend resolves to its JVM variant with Core transitively."

    val runtimeClasspath = configurations.named("runtimeClasspath")
    val expectedVersion = backendVersion

    doLast {
        val version = expectedVersion.get()
        val components = runtimeClasspath.get().incoming.resolutionResult.allComponents
            .map { it.id.displayName }
            .toSet()

        // The consumer declares the *root* coordinate. The JVM variant is selected through
        // the redirect in the root publication's Gradle module metadata.
        check("dev.brewkits:kmpworkmanager-jvm:$version" in components) {
            "The root coordinate was not resolved from the staged repository: $components"
        }
        check("dev.brewkits:kmpworkmanager-jvm-jvm:$version" in components) {
            "The root coordinate did not resolve to the JVM variant " +
                "(dev.brewkits:kmpworkmanager-jvm-jvm:$version). Resolved: $components"
        }
        // Core comes in transitively - the consumer never declares it.
        check("dev.brewkits:kmpworkmanager-core-jvm:$version" in components) {
            "The JVM backend did not resolve the Core artifact transitively. Resolved: $components"
        }

        // The boundary of the artifact: the JVM backend brings Core and the Kotlin runtime
        // in - never the Android facade or AndroidX.
        val foreign = components.filter {
            it.startsWith("androidx.") || it.contains("kmpworkmanager-android")
        }
        check(foreign.isEmpty()) {
            "The JVM backend pulled a foreign dependency into a plain JVM consumer: " +
                foreign.joinToString()
        }

        logger.lifecycle(
            "The consumer resolved the JVM variant of dev.brewkits:kmpworkmanager-jvm:$version " +
                "with dev.brewkits:kmpworkmanager-core-jvm:$version transitively."
        )
    }
}
