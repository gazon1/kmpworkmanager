import java.util.Base64
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kover)
    alias(libs.plugins.binaryCompatibilityValidator)
    alias(libs.plugins.detekt)
    id("maven-publish")
    id("signing")
}

group = "dev.brewkits"
version = (rootProject.findProperty("VERSION_NAME") as? String) ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"

kotlin {
    // A real JVM target, not an Android or Native variant: the backend runs in a desktop
    // JVM process, so it needs no Android SDK and no Apple toolchain to build.
    jvm()
    jvmToolchain(17)
    withSourcesJar()

    sourceSets {
        commonMain.dependencies {
            // The backend is built on the published SPI and nothing else: no Android facade,
            // no internal Core declarations. `api` because the backend's public signatures
            // expose SPI types (PlatformBackend, BackendResult, WorkerResult, ...).
            api(project(":kmpworker-core"))
        }
        jvmMain.dependencies {
        }
        jvmTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            // The shared backend contract suite: the very same checks the Android backend
            // runs, so the two backends cannot drift apart.
            implementation(project(":kmpworker-testing-android"))
        }
    }

    // The scheduling-driver seam (JvmSchedulingDriver, JvmTaskPlan, JvmWorkExecutor, ...) is
    // published for the durable backend module, but it is not a stable API: it carries the
    // [InternalKmpWorkManagerApi] marker and is therefore excluded from the API dump below.
    // The module opts in once, so that neither the production code nor the tests have to
    // repeat the annotation on every file.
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
}

apiValidation {
    // The driver seam is an implementation detail of the JVM backends: it is public only so
    // that the durable backend module can implement it, and it is not part of the stable API.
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
                name.set("KMP WorkManager JVM Backend")
                description.set("In-process JVM backend for the KMP WorkManager backend SPI (dev.brewkits:kmpworkmanager-jvm).")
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
