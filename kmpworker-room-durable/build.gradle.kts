import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Base64
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.gradle.api.tasks.testing.Test
import java.time.Duration

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlinx.serialization)
    alias(libs.plugins.binaryCompatibilityValidator)
    alias(libs.plugins.detekt)
    id("maven-publish")
    id("signing")
}

group = "dev.brewkits"
version = (rootProject.findProperty("VERSION_NAME") as? String) ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"

val roomVersion = "3.0.3"

kotlin {
    androidTarget {
        publishLibraryVariants("release")
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    jvmTarget.set(JvmTarget.JVM_17)
                }
            }
        }
    }

    jvm()

    withSourcesJar()
    jvmToolchain(17)

    targets.all {
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    freeCompilerArgs.add(
                        "-opt-in=dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi"
                    )
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":kmpworker-core"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            // Room is the persistence layer (ADR-005). The Core/SPI durable work contract
            // stays Room-free; the caller-owned RoomDatabase is the integration point of
            // this artifact (the public constructor takes it), and the engine uses only
            // Room's public connection/transaction API internally.
            api("androidx.room3:room3-runtime:$roomVersion")
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation("androidx.room3:room3-testing:$roomVersion")
            implementation(project(":kmpworker-room-durable-testing"))
        }

        val jvmTest by getting {
            dependencies {
                implementation(libs.kotlin.test.junit)
                implementation(libs.junit)
                implementation(project(":kmpworker-testing"))
            }
        }

        val androidUnitTest by getting {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.androidx.test.core)
                implementation(libs.robolectric)
                implementation("androidx.sqlite:sqlite-framework:2.7.1")
                implementation(libs.kotlin.test.junit)
                implementation(libs.junit)
                implementation(project(":kmpworker-testing"))
            }
        }
    }
}

android {
    namespace = "dev.brewkits.kmpworkmanager.durable.room"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

apiValidation {
    nonPublicMarkers.add("dev.brewkits.kmpworkmanager.background.domain.InternalKmpWorkManagerApi")
}

afterEvaluate {
    tasks.withType<Test>().configureEach {
        if (name == "jvmTest") {
            // The crash scenarios kill a real child JVM; the child needs the same test classpath.
            systemProperty("roomDurable.testClasspath", classpath.asPath)
            systemProperty(
                "roomDurable.workDir",
                layout.buildDirectory.dir("room-durable-work").get().asFile.absolutePath
            )
            testLogging {
                events("passed", "failed", "skipped")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
            timeout.set(Duration.ofMinutes(10))
        }
    }
}



val mavenCentralJavadocJar by tasks.registering(Jar::class) {
    archiveClassifier.set("javadoc")
}

afterEvaluate {
    publishing {
        publications.withType<MavenPublication> {
            artifactId = when {
                artifactId.endsWith("kmpworker-room-durable-android") -> "kmpworkmanager-room-durable-android"
                artifactId.endsWith("kmpworker-room-durable-jvm") -> "kmpworkmanager-room-durable-jvm"
                artifactId == "kmpworker-room-durable" -> "kmpworkmanager-room-durable"
                else -> artifactId.replace("kmpworker", "kmpworkmanager")
            }
            artifact(mavenCentralJavadocJar)
            pom {
                name.set("KMP WorkManager Room Durable Backend")
                description.set(
                    "Cross-platform Room-backed durable scheduler engine and backend for the " +
                        "KMP WorkManager backend SPI (Android and JVM Desktop)."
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
}

publishing {
    repositories {
        maven {
            name = "MavenCentralLocal"
            url = uri(rootProject.layout.buildDirectory.dir("maven-central-staging"))
        }
    }
}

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
