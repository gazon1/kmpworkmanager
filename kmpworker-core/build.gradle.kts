import java.util.Base64
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinx.serialization)
    alias(libs.plugins.kover)
    alias(libs.plugins.binaryCompatibilityValidator)
    alias(libs.plugins.detekt)
    id("maven-publish")
    id("signing")
}

group = "dev.brewkits"
version = (rootProject.findProperty("VERSION_NAME") as? String) ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"

kotlin {
    jvm()
    jvmToolchain(17)
    withSourcesJar()

    targets.all {
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    freeCompilerArgs.add("-Xexpect-actual-classes")
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
            // The calendar recurrence contract is part of Core's public API: a rule names a
            // weekday and a wall-clock time, and the calculation speaks LocalDateTime and
            // TimeZone. The dependency is `api` because those types appear in the signatures
            // a consumer sees - kotlinx-datetime is platform-neutral, like Core itself.
            api(libs.kotlinx.datetime)
            implementation(libs.kotlinx.atomicfu)
            // Okio for cross-platform file I/O. `api` because `platformFileSystem` is part of
            // Core's public API and exposes `okio.FileSystem` in its signature. Okio is
            // platform-neutral (JVM/Android/Native), so Core stays portable.
            api(libs.okio)
            // Kermit: internal multiplatform logging engine (issue #14). `implementation` keeps
            // Kermit types out of the published public API; the dev.brewkits Logger facade wraps
            // it. Kermit is platform-neutral and dependency-free, so Core stays portable: the
            // engine owns severity filtering and the writer list, while the host artifact owns
            // the platform sink (see dev.brewkits.kmpworkmanager.utils.PlatformLogSink).
            implementation(libs.kermit)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

apiValidation {
    nonPublicMarkers.add("dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi")
}

// Empty javadoc JAR required by Maven Central — registered once, shared across all publications.
val mavenCentralJavadocJar by tasks.registering(Jar::class) {
    archiveClassifier.set("javadoc")
}

afterEvaluate {
    publishing {
        publications.withType<MavenPublication> {
            artifactId = artifactId.replace("kmpworker", "kmpworkmanager")
            artifact(mavenCentralJavadocJar)

            pom {
                name.set("KMP WorkManager Core")
                description.set("Platform-neutral backend SPI and runtime for KMP WorkManager.")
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
                    connection.set("scm:git:git://github.com/brewkits/kmpworkmanager.git")
                    developerConnection.set("scm:git:ssh://github.com/brewkits/kmpworkmanager.git")
                    url.set("https://github.com/brewkits/kmpworkmanager")
                }
            }
        }
    }
}

publishing {
    repositories {
        maven {
            name = "MavenCentralLocal"
            url = uri(rootProject.layout.buildDirectory.dir("maven-central-staging"))
        }
    }
}

// Workaround for Gradle implicit dependency false-positive between sign and publish tasks
// when using the signing plugin with KMP multi-target publications.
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
