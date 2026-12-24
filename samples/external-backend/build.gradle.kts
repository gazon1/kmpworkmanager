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
    // The reusable backend conformance suite (issue #10). It is a test-only dependency:
    // it ships the test classes the consumer's own Gradle test task discovers.
    testImplementation("dev.brewkits:kmpworkmanager-testing:${coreVersion.get()}")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

// The negative fixture of the conformance suite is a subclass of the suite itself, so the
// test scan would pick it up and run it - and it fails on purpose. The test that uses it runs
// one of its groups and asserts that the group fails.
tasks.test {
    exclude("**/LyingBackendSuite.class")
}
