import java.util.Base64
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlinx.serialization)
    alias(libs.plugins.detekt)
    // The public API of the durable backend is dumped: the dump is the proof that no type of
    // the scheduler engine leaks into the API of the published artifact.
    alias(libs.plugins.binaryCompatibilityValidator)
    id("maven-publish")
    id("signing")
}

group = "dev.brewkits"
version = (rootProject.findProperty("VERSION_NAME") as? String) ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"

// The version of the scheduler engine that this backend is pinned to.
//
// The version is a single constant: the dependency and the compatibility test use it, so that
// a change of the engine is a change of one line - and the test that proves the compatibility
// of the engine has to be re-evaluated with it (see the engine version test of the durable
// backend).
val dbSchedulerVersion = "17.3.0"

dependencies {
    // The published SPI and the in-process JVM backend: the durable backend implements the very
    // same SPI and reuses the same worker execution and chain orchestration policy.
    api(project(":kmpworker-jvm"))

    // The scheduler engine under the hood (Apache-2.0). Pinned to 17.3.0 - the version the
    // spike evaluated (see docs/decisions/2026-12-23-db-scheduler-spike.md). It is an
    // `implementation` dependency on purpose: no db-scheduler type may appear in a public
    // signature of this artifact.
    implementation("com.github.kagkarlsson:db-scheduler:$dbSchedulerVersion")

    // The versioned JSON payload contract. It is `implementation`: the persisted payload is an
    // internal detail of this backend.
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    // The shared conformance suite of the backend SPI: the durable backend is proven against
    // the very same suite as the in-process backend.
    testImplementation(project(":kmpworker-testing"))
    // The SQLite driver is a *test* convenience: the consumer supplies the JDBC driver of the
    // database it uses (see docs/jvm-backend.md).
    testImplementation("org.xerial:sqlite-jdbc:3.55.0.0")
    testRuntimeOnly("org.slf4j:slf4j-simple:1.7.36")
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
                        "(dev.brewkits:kmpworkmanager-jvm-durable)."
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
                    developerConnection.set("scm:git:ssh://git@github.com/brewkits/kmpworkmanager.git")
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
    // The crash scenarios kill a real child JVM, so the child needs the same runtime classpath
    // as the test JVM.
    systemProperty("durable.testClasspath", sourceSets["test"].runtimeClasspath.asPath)
    systemProperty("durable.workDir", layout.buildDirectory.dir("durable-work").get().asFile.absolutePath)
    // The compatibility test of the engine compares the version on the classpath with the
    // version that is pinned here.
    systemProperty("durable.pinnedEngineVersion", dbSchedulerVersion)
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
