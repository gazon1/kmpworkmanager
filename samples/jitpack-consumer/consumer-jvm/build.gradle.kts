import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(17)
}

val jitpackVersion = providers.gradleProperty("jitpackVersion").get()
val jitpackGroup = "com.github.gazon1.kmpworkmanager"

dependencies {
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm:$jitpackVersion")
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-core:$jitpackVersion")
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-jvm-durable:$jitpackVersion")
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-room-durable:$jitpackVersion")
    implementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-http:$jitpackVersion")
    implementation("com.github.gazon1.kmpworkmanager:kmpworker-annotations:$jitpackVersion")

    testImplementation("com.github.gazon1.kmpworkmanager:kmpworkmanager-testing:$jitpackVersion")
    testImplementation("com.github.gazon1.kmpworkmanager:kmpworker-testing:$jitpackVersion")
    testImplementation("junit:junit:4.13.2")
}

data class ResolvedExternalModule(
    val group: String,
    val module: String,
    val version: String,
    val file: File,
)

fun resolveExternalArtifacts(configurationName: String): List<ResolvedExternalModule> {
    val configuration: Configuration = configurations.getByName(configurationName)
    return configuration.incoming.artifactView {
        componentFilter { it !is ProjectComponentIdentifier }
    }.artifacts.artifacts.mapNotNull { artifact ->
        val id = artifact.id.componentIdentifier as? ModuleComponentIdentifier ?: return@mapNotNull null
        ResolvedExternalModule(id.group, id.module, id.version, artifact.file)
    }
}

fun verifyJitpackClasspath(
    configurationName: String,
    requiredJitpackModules: Map<String, String>,
    requiredTransitive: Map<String, String>,
    forbiddenJitpackModules: Set<String>,
) {
    val modules = resolveExternalArtifacts(configurationName)
    val byCoordinate = modules.associateBy { "${it.group}:${it.module}" }
    fun requireArtifact(coordinate: String, extension: String) {
        val resolved = byCoordinate[coordinate]
            ?: error("$configurationName did not resolve $coordinate; resolved=${modules.map { "${it.group}:${it.module}" }.sorted()}")
        check(resolved.file.extension == extension) {
            "$configurationName resolved $coordinate as ${resolved.file.name}, expected .$extension"
        }
    }
    requiredJitpackModules.forEach { (module, extension) ->
        requireArtifact("$jitpackGroup:$module", extension)
    }
    requiredTransitive.forEach { (coordinate, extension) ->
        requireArtifact(coordinate, extension)
    }
    val jitpackModules = modules.filter { it.group == jitpackGroup }
    for (module in jitpackModules) {
        check(module.version == jitpackVersion) {
            "$configurationName resolved $jitpackGroup:${module.module}:${module.version}, expected $jitpackVersion"
        }
    }
    val forbidden = forbiddenJitpackModules.intersect(jitpackModules.map { it.module }.toSet())
    check(forbidden.isEmpty()) {
        "$configurationName resolved forbidden Android/test module(s): $forbidden"
    }
    val resolvedJitpack = jitpackModules.map { "${it.module}:${it.version}" }.sorted().joinToString(", ")
    println(
        "$configurationName: verified ${requiredJitpackModules.size} JitPack coordinate variants and " +
            "${requiredTransitive.size} transitive dependencies (${modules.size} external artifacts total; " +
            "JitPack modules: $resolvedJitpack)"
    )
}

val mainJitpackModules = mapOf(
    "kmpworkmanager-core-jvm" to "jar",
    "kmpworkmanager-jvm-jvm" to "jar",
    "kmpworkmanager-jvm-durable" to "jar",
    "kmpworkmanager-room-durable-jvm" to "jar",
    "kmpworkmanager-http-jvm" to "jar",
    "kmpworker-annotations-jvm" to "jar",
)
val testJitpackModules = mainJitpackModules + mapOf(
    "kmpworkmanager-testing" to "jar",
    "kmpworker-testing-jvm" to "jar",
)
val forbiddenJvmModules = setOf(
    "kmpworkmanager-android",
    "kmpworkmanager-room-durable-android",
    "kmpworkmanager-http-android",
    "kmpworker-annotations-android",
    "kmpworker-testing-android",
)
val compileTransitiveDependencies = mapOf(
    "org.jetbrains.kotlin:kotlin-stdlib" to "jar",
    "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm" to "jar",
    "org.jetbrains.kotlinx:kotlinx-serialization-json-jvm" to "jar",
    "org.jetbrains.kotlinx:kotlinx-datetime-jvm" to "jar",
    "com.squareup.okio:okio-jvm" to "jar",
    "androidx.room3:room3-runtime-jvm" to "jar",
)
val runtimeTransitiveDependencies = mapOf(
    "io.ktor:ktor-client-okhttp-jvm" to "jar",
    "co.touchlab:kermit-jvm" to "jar",
    "org.jetbrains.kotlinx:atomicfu-jvm" to "jar",
    "org.slf4j:slf4j-api" to "jar",
)
val testCompileTransitiveDependencies = mapOf(
    "junit:junit" to "jar",
)
val testRuntimeTransitiveDependencies = mapOf(
    "junit:junit" to "jar",
    "org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm" to "jar",
)

tasks.register("verifyJitpackClasspaths") {
    group = "verification"
    description = "Resolve and verify all JVM JitPack classpaths, variants, transitive dependencies and versions."
    doLast {
        verifyJitpackClasspath("compileClasspath", mainJitpackModules, compileTransitiveDependencies, forbiddenJvmModules)
        verifyJitpackClasspath("runtimeClasspath", mainJitpackModules, runtimeTransitiveDependencies, forbiddenJvmModules)
        verifyJitpackClasspath("testCompileClasspath", testJitpackModules, testCompileTransitiveDependencies, forbiddenJvmModules)
        verifyJitpackClasspath("testRuntimeClasspath", testJitpackModules, testRuntimeTransitiveDependencies, forbiddenJvmModules)
    }
}
