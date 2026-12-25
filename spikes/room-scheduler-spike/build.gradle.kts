import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.time.Duration

plugins {
    kotlin("jvm")
    id("com.google.devtools.ksp") version "2.1.21-2.0.1"
}

// Deliberately NOT published: issue #83 evaluates a candidate Room-based scheduler engine.
group = "dev.brewkits.spike"
version = (rootProject.findProperty("VERSION_NAME") as? String) ?: "0.0.0-SNAPSHOT"

val roomVersion = "3.0.3"
val sqliteVersion = "2.7.1"

dependencies {
    // The real Core SPI types are used so the prototype maps the shipped contract, not a mock.
    implementation(project(":kmpworker-core"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    // Candidate storage stack: Room 3.0.3 on the bundled AndroidX SQLite driver.
    implementation("androidx.room3:room3-runtime:$roomVersion")
    implementation("androidx.sqlite:sqlite-bundled-jvm:$sqliteVersion")
    ksp("androidx.room3:room3-compiler:$roomVersion")

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    kspTest("androidx.room3:room3-compiler:$roomVersion")
}

ksp {
    arg("room.schemaLocation", layout.buildDirectory.dir("room-schemas").get().asFile.absolutePath)
    arg("room.generateKotlin", "true")
}

kotlin {
    jvmToolchain(17)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

tasks.test {
    systemProperty("room.testClasspath", sourceSets["test"].runtimeClasspath.asPath)
    systemProperty("room.workDir", layout.buildDirectory.dir("room-spike-work").get().asFile.absolutePath)
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = false
    }
    timeout.set(Duration.ofMinutes(10))
}

tasks.register("printTestClasspath") {
    doLast { println(sourceSets["test"].runtimeClasspath.asPath) }
}
