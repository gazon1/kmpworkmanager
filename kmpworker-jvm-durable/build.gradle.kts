import java.util.Base64
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    alias(libs.plugins.detekt)
    // The public API of the durable backend is dumped: the dump is the proof that no scheduler
    // engine type leaks into the published artifact.
    alias(libs.plugins.binaryCompatibilityValidator)
    id("maven-publish")
    id("signing")
}

group = "dev.brewkits"
version = (rootProject.findProperty("VERSION_NAME") as? String) ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"

dependencies {
    // The published SPI and the in-process JVM backend: the durable backend implements the very
    // same SPI and reuses the same worker execution and chain orchestration policy.
    api(project(":kmpworker-jvm"))

    // The cross-platform Room Scheduler Engine (Android + JVM Desktop, issues #87-#91). This
    // artifact is the JVM-facing facade over it: the caller supplies its own RoomDatabase, so
    // the Room runtime is part of the API classpath. No db-scheduler/JDBC dependency remains.
    api(project(":kmpworker-room-durable"))

    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    // The shared conformance suite of the backend SPI: the durable backend is proven against
    // the very same suite as the in-process backend.
    testImplementation(project(":kmpworker-testing"))
    // The Room test fixture used by the conformance run.
    testImplementation(project(":kmpworker-room-durable-testing"))
    testImplementation("androidx.sqlite:sqlite-bundled:2.7.1")
}

kotlin {
    jvmToolchain(17)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
    withJavadocJar()
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        // The driver seam of the JVM backend is an internal API: this module uses it on purpose,
        // and the opt-in is declared once here instead of in every file.
        freeCompilerArgs.add(
            "-opt-in=dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi"
        )
    }
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            artifactId = "kmpworkmanager-jvm-durable"
            from(components["java"])

            pom {
                name.set("KMP WorkManager Durable JVM Backend")
                description.set(
                    "Opt-in durable JVM backend for the KMP WorkManager backend SPI " +
                        "(dev.brewkits:kmpworkmanager-jvm-durable), backed by the Room Scheduler Engine."
                )
                url.set("https://github.com/brewkits/kmpworkmanager")
                licenses {
                    license {
                        name.set("The Apache License, Version 2.0")
                        url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
                    }
                }
                developers {
                    developer {
                        id.set("brewkits")
                        name.set("Brewkits Team")
                        email.set("vietnguyentuan@gmail.com")
                    }
                }
                scm {
                    url.set("https://github.com/brewkits/kmpworkmanager")
                    connection.set("scm:git:git://github.com/brewkits/kmpworkmanager.git")
                    developerConnection.set("scm:git:ssh://github.com/brewkits/kmpworkmanager.git")
                }
            }
        }
    }

    repositories {
        maven {
            name = "MavenCentralLocal"
            url = uri(rootProject.layout.buildDirectory.dir("maven-central-staging"))
        }
    }
}

// Workaround for Gradle implicit dependency false-positive between sign and publish tasks
// when using the signing plugin.
tasks.withType<AbstractPublishToMaven>().configureEach {
    mustRunAfter(tasks.withType<Sign>())
}

signing {
    val signingKeyBase64 = project.findProperty("signing.key") as String?
    val signingPassword = project.findProperty("signing.password") as String? ?: ""
    isRequired = signingKeyBase64 != null
    if (signingKeyBase64 != null) {
        val signingKey = String(Base64.getDecoder().decode(signingKeyBase64))
        useInMemoryPgpKeys(signingKey, signingPassword)
    }
    sign(publishing.publications)
}

tasks.test {
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
