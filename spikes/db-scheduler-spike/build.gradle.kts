import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.time.Duration

plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlinx.serialization)
}

// Deliberately NOT published: this module is a compatibility spike, not a release artifact.
group = "dev.brewkits.spike"
version = (rootProject.findProperty("VERSION_NAME") as? String) ?: "0.0.0-SNAPSHOT"

dependencies {
    // The engine under evaluation (Apache-2.0). Latest stable at the time of the spike: 17.3.0.
    implementation("com.github.kagkarlsson:db-scheduler:17.3.0")

    // SQLite JDBC driver used for the embedded Desktop storage.
    implementation("org.xerial:sqlite-jdbc:3.55.0.0")

    // The versioned JSON payload contract under evaluation (never Java serialization).
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)

    // The real Core SPI is used so the spike maps the shipped contract, not a mock of it.
    implementation(project(":kmpworker-core"))

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    testRuntimeOnly("org.slf4j:slf4j-simple:1.7.36")

    // Research dependency of issue #73 (spike only, never published): the target application
    // stores its data with Room on top of the AndroidX SQLite driver, so the question "can the
    // engine share a transaction with the library's own storage?" has to be answered for that
    // stack too - not only for JDBC. Room 3.0.3 / AndroidX SQLite 2.7.0 are the versions the
    // target application pins.
    testImplementation("androidx.room3:room3-runtime-jvm:3.0.3")
    testImplementation("androidx.sqlite:sqlite-bundled-jvm:2.7.0")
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
    // Several spike scenarios kill a real JVM to prove crash behaviour. The child process needs
    // the same runtime classpath as the test JVM, so it is handed over explicitly instead of
    // relying on `java.class.path` (which Gradle does not guarantee to be the real classpath).
    systemProperty("spike.testClasspath", sourceSets["test"].runtimeClasspath.asPath)
    systemProperty("spike.workDir", layout.buildDirectory.dir("spike-work").get().asFile.absolutePath)
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = false
    }
    // The subprocess tests wait for scheduler polling intervals; give them room.
    timeout.set(Duration.ofMinutes(10))
}

// Debug helper: prints the runtime classpath so the spike harness can be started by hand.
tasks.register("printTestClasspath") {
    doLast { println(sourceSets["test"].runtimeClasspath.asPath) }
}
