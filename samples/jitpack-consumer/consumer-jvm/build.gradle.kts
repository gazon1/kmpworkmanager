plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(17)
}

val jitpackVersion = providers.gradleProperty("jitpackVersion").get()

dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:$jitpackVersion")
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-core:$jitpackVersion")
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable:$jitpackVersion")
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-http:$jitpackVersion")
}

tasks.register("resolvedClasspath") {
    val compileClasspath = configurations.compileClasspath
    val runtimeClasspath = configurations.runtimeClasspath
    doLast {
        listOf("compileClasspath" to compileClasspath, "runtimeClasspath" to runtimeClasspath).forEach { (label, configuration) ->
            println("$label:")
            configuration.get().resolvedConfiguration.resolvedArtifacts
                .sortedBy { it.moduleVersion.id.toString() }
                .forEach { println("  ${it.moduleVersion.id} -> ${it.file.name}") }
        }
    }
}
