import java.util.Base64
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven

plugins {
    kotlin("jvm")
    alias(libs.plugins.detekt)
    alias(libs.plugins.binaryCompatibilityValidator)
    id("maven-publish")
    id("signing")
}

group = "dev.brewkits"
version = (rootProject.findProperty("VERSION_NAME") as? String) ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"

kotlin {
    jvmToolchain(17)
}

detekt {
    // The groups of the suite are named after the guarantee they check, and they live in the
    // published artifact - see config/detekt.yml of this module.
    config.setFrom(rootProject.files("config/detekt/detekt.yml"), file("config/detekt.yml"))
}

dependencies {
    // The conformance suite is written against the published Core/SPI contract and nothing
    // else: no Android facade, no internal Core declarations, no repository source path.
    // `api` because the suite's public signatures expose SPI types (PlatformBackend,
    // BackendCapability, ...).
    api(project(":kmpworker-core"))
    // JUnit 4 is the runner the repository uses. The suite ships its test classes inside
    // the published artifact, so a consumer gets them on its test classpath and the
    // ordinary Gradle test task discovers them - no custom runner, no reflection.
    api(libs.junit)
    api(libs.kotlin.test)
    // The suite drives the backends with virtual time, so the coroutine test artifact is
    // part of the runtime classpath of every consumer that runs the suite.
    implementation(libs.kotlinx.coroutines.test)

    // The built-in JVM backend is the reference implementation the suite is proven against.
    // It is a test-only dependency and never reaches the published POM.
    testImplementation(project(":kmpworker-jvm"))
    testImplementation(libs.kotlinx.coroutines.test)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
    withJavadocJar()
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            // The published coordinate of the reusable conformance suite. It is deliberately
            // a different coordinate from the legacy `kmpworker-testing` artifact (the test
            // doubles of the Android facade): this one depends on Core only.
            artifactId = "kmpworkmanager-testing"

            pom {
                name.set("KMP WorkManager Backend Conformance Suite")
                description.set(
                    "Reusable, capability-aware conformance suite for the KMP WorkManager backend SPI " +
                        "(dev.brewkits:kmpworkmanager-core)."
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
                    connection.set("scm:git:https://github.com/brewkits/kmpworkmanager.git")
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

tasks.withType<AbstractPublishToMaven>().configureEach {
    mustRunAfter(tasks.withType<Sign>())
}

// The fixtures of the suite are subclasses of the suite itself, so the test scan would pick
// them up and run them - and some of them fail on purpose. The tests that use them run single
// groups of them and assert what those groups do.
tasks.test {
    exclude("**/LyingBackendSuite.class")
    exclude("**/TruthFixtureSuite.class")
}
