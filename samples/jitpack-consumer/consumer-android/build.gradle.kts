import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    id("com.android.library")
    kotlin("android")
}

val jitpackVersion = providers.gradleProperty("jitpackVersion").get()
val jitpackGroup = "com.github.gazon1.kmpworkmanager"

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
        // Android unit-test configurations include the module's own main output as a project
        // dependency; exclude it so only the external (JitPack + transitive) artifacts are
        // resolved and checked here.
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
        "$configurationName resolved forbidden module(s): $forbidden"
    }
    val resolvedJitpack = jitpackModules.map { "${it.module}:${it.version}" }.sorted().joinToString(", ")
    println(
        "$configurationName: verified ${requiredJitpackModules.size} JitPack coordinate variants and " +
            "${requiredTransitive.size} transitive dependencies (${modules.size} external artifacts total; " +
            "JitPack modules: $resolvedJitpack)"
    )
}

val mainJitpackModules = mapOf(
    "kmpworkmanager-android" to "aar",
    "kmpworkmanager-core-jvm" to "jar",
    "kmpworkmanager-http-android" to "aar",
    "kmpworker-annotations-android" to "aar",
)
val unitTestJitpackModules = mainJitpackModules + mapOf(
    "kmpworkmanager-testing" to "jar",
    "kmpworker-testing-android" to "aar",
)
val forbiddenMainJitpackModules = setOf(
    "kmpworkmanager-testing",
    "kmpworker-testing-android",
)
val mainCompileTransitiveDependencies = mapOf(
    "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm" to "jar",
    "org.jetbrains.kotlinx:kotlinx-datetime-jvm" to "jar",
    "org.jetbrains.kotlinx:kotlinx-serialization-json-jvm" to "jar",
    "com.squareup.okio:okio-jvm" to "jar",
)
val mainRuntimeTransitiveDependencies = mapOf(
    "androidx.work:work-runtime-ktx" to "aar",
    "androidx.core:core-ktx" to "aar",
    "androidx.work:work-runtime" to "aar",
    "io.ktor:ktor-client-okhttp-jvm" to "jar",
)
val unitTestCompileTransitiveDependencies = mapOf(
    "junit:junit" to "jar",
)
val unitTestRuntimeTransitiveDependencies = mapOf(
    "junit:junit" to "jar",
    "org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm" to "jar",
)

tasks.register("verifyJitpackClasspaths") {
    group = "verification"
    description = "Resolve and verify Android main/test classpaths, AAR variants, transitive dependencies and versions."
    doLast {
        verifyJitpackClasspath(
            "debugCompileClasspath",
            mainJitpackModules,
            mainCompileTransitiveDependencies,
            forbiddenMainJitpackModules,
        )
        verifyJitpackClasspath(
            "debugRuntimeClasspath",
            mainJitpackModules,
            mainRuntimeTransitiveDependencies,
            forbiddenMainJitpackModules,
        )
        verifyJitpackClasspath(
            "debugUnitTestCompileClasspath",
            unitTestJitpackModules,
            unitTestCompileTransitiveDependencies,
            emptySet(),
        )
        verifyJitpackClasspath(
            "debugUnitTestRuntimeClasspath",
            unitTestJitpackModules,
            unitTestRuntimeTransitiveDependencies,
            emptySet(),
        )
    }
}
