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
    // The published durable JVM backend. It brings the Core SPI and the in-process JVM
    // backend transitively - nothing else.
    implementation("dev.brewkits:kmpworkmanager-jvm-durable:${backendVersion.get()}")

    // The published conformance suite: the consumer runs the *same* suite the backends of
    // this repository are proven against, against the published artifact.
    testImplementation("dev.brewkits:kmpworkmanager-testing:${backendVersion.get()}")

    // The JDBC driver of the database the consumer owns. The backend never brings one:
    // the database of the consumer is the database of the consumer.
    testImplementation("org.xerial:sqlite-jdbc:3.55.0.0")

    testImplementation(kotlin("test"))
}
