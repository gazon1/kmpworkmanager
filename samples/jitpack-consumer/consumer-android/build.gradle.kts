plugins {
    id("com.android.library")
    kotlin("android")
}

val jitpackVersion = providers.gradleProperty("jitpackVersion").get()

android {
    namespace = "sample.jitpack.android"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager:$jitpackVersion")
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-http:$jitpackVersion")
    testImplementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-testing:$jitpackVersion")
    testImplementation("com.github.gazon1.kmpworkmanager:kmpworker-testing:$jitpackVersion")
}

tasks.register("resolvedClasspath") {
    val compileClasspath = configurations.getByName("debugCompileClasspath")
    val runtimeClasspath = configurations.getByName("debugRuntimeClasspath")
    doLast {
        listOf(
            "debugCompileClasspath" to compileClasspath,
            "debugRuntimeClasspath" to runtimeClasspath,
        ).forEach { (label, configuration) ->
            println("$label:")
            configuration.resolvedConfiguration.resolvedArtifacts
                .sortedBy { it.moduleVersion.id.toString() }
                .forEach { println("  ${it.moduleVersion.id} -> ${it.file.extension}: ${it.file.name}") }
        }
    }
}
