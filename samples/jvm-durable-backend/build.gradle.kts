plugins {
    kotlin("jvm") version "2.1.21"
    id("com.google.devtools.ksp") version "2.1.21-2.0.1"
}

kotlin {
    jvmToolchain(17)
}

val roomVersion = "3.0.3"
val sqliteVersion = "2.7.1"

val backendVersion = providers.gradleProperty("backendVersion").orElse(
    providers.fileContents(layout.projectDirectory.file("../../gradle.properties")).asText.map { content ->
        content.lineSequence().first { it.startsWith("VERSION_NAME=") }.substringAfter('=')
    }
)

dependencies {
    // The published durable JVM backend (Room Scheduler Engine by default). It brings the Core
    // SPI, the in-process JVM backend and the cross-platform Room scheduler engine transitively.
    implementation("dev.brewkits:kmpworkmanager-jvm-durable:${backendVersion.get()}")

    // The consumer owns its RoomDatabase: it constructs the database, supplies the Room driver
    // and closes the database itself. No JDBC/Xerial driver is needed any more.
    implementation("androidx.room3:room3-runtime:$roomVersion")
    implementation("androidx.sqlite:sqlite-bundled:$sqliteVersion")
    ksp("androidx.room3:room3-compiler:$roomVersion")

    // The published conformance suite: the consumer runs the *same* suite the backends of
    // this repository are proven against, against the published artifact.
    testImplementation("dev.brewkits:kmpworkmanager-testing:${backendVersion.get()}")

    testImplementation(kotlin("test"))
}
