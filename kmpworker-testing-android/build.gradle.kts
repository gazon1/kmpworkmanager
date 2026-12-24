import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Base64
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven

plugins {
    kotlin("multiplatform")
    id("com.android.library")
    alias(libs.plugins.detekt)
    alias(libs.plugins.binaryCompatibilityValidator)
    id("maven-publish")
    id("signing")
}

group = "dev.brewkits"
version = (rootProject.findProperty("VERSION_NAME") as? String) ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"

kotlin {
    // Android target
    androidTarget {
        publishLibraryVariants("release")
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    jvmTarget.set(JvmTarget.JVM_1_8)
                }
            }
        }
    }

    // A real JVM target: the fake scheduler is a test double for the Core SPI, so it must
    // be usable from a plain JVM (desktop) test suite — not only from an Android one.
    jvm()
    jvmToolchain(17)

    // Support Maven Central requirements
    withSourcesJar()

    sourceSets {
        val commonMain by getting {
            dependencies {
                // FakeBackgroundTaskScheduler implements BackgroundTaskScheduler and returns
                // TaskChain/ExecutionRecord/etc. — those types are part of this module's own
                // public API surface, so the dependency is `api`, not `implementation`.
                // The dependency is Core, not the Android facade: the fake must not drag
                // AndroidX WorkManager into a plain JVM test suite.
                api(project(":kmpworker-core"))
            }
        }

        // This module ships to consumers as a published artifact but had no test source set
        // at all until v3.5.0 — the one thing every user of it relies on (that the fake
        // records what they assert against) was itself unverified.
        val commonTest by getting {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}

android {
    namespace = "dev.brewkits.kmpworkmanager.testing"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

val mavenCentralJavadocJar by tasks.registering(Jar::class) {
    archiveClassifier.set("javadoc")
}

afterEvaluate {
    publishing {
        publications {
            withType<MavenPublication> {
                // The module was renamed to `:kmpworker-testing-android` when the reusable
                // conformance suite took over `:kmpworker-testing`, but the published
                // coordinates of the test doubles did not change: the root publication stays
                // `kmpworker-testing`, the Android variant stays `kmpworker-testing-android`
                // and the JVM variant stays `kmpworker-testing-jvm`.
                artifactId = when {
                    name == "kotlinMultiplatform" -> "kmpworker-testing"
                    name.startsWith("android") -> "kmpworker-testing-android"
                    name.startsWith("jvm") -> "kmpworker-testing-jvm"
                    else -> name
                }
                pom {
                    name.set("KMP WorkManager Testing")
                    description.set("Test doubles for KMP WorkManager — FakeBackgroundTaskScheduler and friends.")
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

                artifact(mavenCentralJavadocJar)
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
