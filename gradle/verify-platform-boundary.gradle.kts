import java.io.File

/**
 * The platform dependency boundary guard.
 *
 * The library publishes Android and JVM artifacts. Nothing in the supported matrix may depend
 * on an Apple framework, a Kotlin/Native artifact, or a Kotlin/Native platform library - the
 * moment one does, Core stops being consumable without Apple tooling and the JVM consumer's
 * classpath stops being portable.
 *
 * The guard has three parts:
 *
 *  1. a source scan over the supported source sets, looking for Apple imports and Apple-only
 *     APIs (Foundation/UIKit/Darwin imports, BGTaskScheduler, NSURLSession, Kotlin/Native
 *     interop) and, for the platform-neutral Core, for Android imports as well;
 *  2. a build-configuration scan, looking for a leftover iOS/Apple target, source set, framework
 *     or linker flag;
 *  3. a dependency-metadata scan over the resolved JVM classpaths and over the staged
 *     publication metadata (POM + Gradle module metadata), looking for Apple/Native artifacts.
 *
 * Comments are stripped before the source is matched, so a KDoc sentence that mentions
 * "Foundation" is not a violation - only code is. The Android facade is explicitly allowed to
 * depend on AndroidX; that is a legitimate Android dependency, not a boundary breach.
 */

// ── The modules that make up the supported matrix ──────────────────────────────────────
val boundaryModules = listOf(
    "kmpworker-core",
    "kmpworker",
    "kmpworker-http",
    "kmpworker-jvm",
    "kmpworker-testing",
    "kmpworker-annotations",
    "kmpworker-ksp",
    "composeApp"
)

/** Modules whose sources must not mention Android either: they are platform-neutral. */
val platformNeutralModules = setOf("kmpworker-core")

// ── What counts as an Apple dependency ──────────────────────────────────────────────────
val appleImportPatterns = listOf(
    "import platform." to "an Apple platform framework (Foundation/UIKit/Darwin/...)",
    "import kotlin.native." to "a Kotlin/Native-only declaration",
    "import kotlinx.cinterop." to "Kotlin/Native C interop",
    "import platform.Foundation" to "the Apple Foundation framework",
    "import platform.UIKit" to "the Apple UIKit framework",
    "import platform.Darwin" to "the Apple Darwin framework"
)

val appleApiPatterns = listOf(
    "BGTaskScheduler" to "BGTaskScheduler (Apple background task scheduling)",
    "BGAppRefreshTask" to "BGAppRefreshTask (Apple background task scheduling)",
    "BGProcessingTask" to "BGProcessingTask (Apple background task scheduling)",
    "NSURLSession" to "NSURLSession (Apple background URLSession)",
    "URLSessionConfiguration" to "URLSessionConfiguration (Apple background URLSession)",
    "ExperimentalForeignApi" to "ExperimentalForeignApi (Kotlin/Native interop)",
    "ObjCName" to "ObjCName (Kotlin/Native Objective-C export)"
)

val androidImportPatterns = listOf(
    "import androidx." to "an AndroidX dependency",
    "import android." to "an Android framework dependency"
)

/** Build-configuration fragments that mean an Apple target crept back in. */
val appleBuildFragments = listOf(
    "iosX64(",
    "iosArm64(",
    "iosSimulatorArm64(",
    "macosX64(",
    "macosArm64(",
    "watchos",
    "tvos",
    "iosMain",
    "iosTest",
    "appleMain",
    "appleTest",
    "nativeMain",
    "nativeTest",
    "binaries.framework",
    "binaries {",
    "XCFramework",
    "xcframework",
    "-framework ",
    "linkerOpts"
)

/** Dependency coordinates that would drag Apple or Native code into a supported artifact. */
val forbiddenArtifactPatterns = listOf(
    Regex("darwin", RegexOption.IGNORE_CASE),
    Regex("iosarm64|iosx64|iossimulatorarm64"),
    Regex("(^|[-._])ios([-._]|$)"),
    Regex("uikit"),
    Regex("foundation"),
    Regex("macos"),
    Regex("apple")
)

/** A single boundary breach. */
data class BoundaryViolation(val location: String, val message: String) {
    override fun toString(): String = "$location: $message"
}

/**
 * Removes comments so that prose is never mistaken for code.
 *
 * A KDoc sentence like "no Foundation/UIKit/Darwin imports may appear in Core" is documentation
 * about the rule, not a violation of it - matching it would make the guard useless.
 */
fun stripComments(source: String): String {
    val result = StringBuilder(source.length)
    var index = 0
    var inBlock = false
    while (index < source.length) {
        val next = source[index]
        val after = if (index + 1 < source.length) source[index + 1] else ' '
        when {
            inBlock && next == '*' && after == '/' -> {
                inBlock = false
                result.append("  ")
                index += 2
            }
            inBlock -> {
                // Keep the newline: dropping it would merge the commented lines into one and
                // shift every reported line number after the comment.
                result.append(if (next == '\n') '\n' else ' ')
                index += 1
            }
            !inBlock && next == '/' && after == '/' -> {
                // Line comment: drop to the end of the line.
                while (index < source.length && source[index] != '\n') {
                    result.append(' ')
                    index += 1
                }
            }
            !inBlock && next == '/' && after == '*' -> {
                inBlock = true
                result.append("  ")
                index += 2
            }
            else -> {
                result.append(next)
                index += 1
            }
        }
    }
    return result.toString()
}

/** The Kotlin source directories of a module, excluding generated/build output. */
fun sourceDirectoriesOf(moduleDir: File): List<File> {
    val src = moduleDir.resolve("src")
    if (!src.isDirectory) return emptyList()
    return src.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.flatMap { variant ->
        listOf(variant.resolve("kotlin"), variant.resolve("java")).filter { it.isDirectory }
    } ?: emptyList()
}

/**
 * Scans one source file for boundary violations.
 *
 * [module] decides whether Android imports are allowed: the Android facade may use AndroidX
 * (that is what an Android artifact is for), Core may not.
 */
fun scanSourceFile(file: File, module: String): List<BoundaryViolation> {
    val violations = mutableListOf<BoundaryViolation>()
    val code = stripComments(file.readText())
    code.lines().forEachIndexed { index, line ->
        val location = "${file.path}:${index + 1}"
        for ((pattern, description) in appleImportPatterns) {
            if (line.contains(pattern)) {
                violations.add(BoundaryViolation(location, "found $description - Apple dependencies may not appear in $module"))
            }
        }
        for ((pattern, description) in appleApiPatterns) {
            if (line.contains(pattern)) {
                violations.add(BoundaryViolation(location, "found $description - Apple dependencies may not appear in $module"))
            }
        }
        if (module in platformNeutralModules) {
            for ((pattern, description) in androidImportPatterns) {
                if (line.contains(pattern)) {
                    violations.add(BoundaryViolation(location, "found $description - $module must stay platform-neutral"))
                }
            }
        }
    }
    return violations
}

/** Scans every supported source directory of every module. */
fun scanSources(root: File, modules: List<String>): List<BoundaryViolation> {
    val violations = mutableListOf<BoundaryViolation>()
    modules.forEach { module ->
        val moduleDir = root.resolve(module)
        if (!moduleDir.isDirectory) return@forEach
        sourceDirectoriesOf(moduleDir).forEach { directory ->
            directory.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                violations.addAll(scanSourceFile(file, module))
            }
        }
    }
    return violations
}

/** Scans the build scripts for a leftover Apple target, source set, framework or linker flag. */
fun scanBuildScripts(root: File): List<BoundaryViolation> {
    val violations = mutableListOf<BoundaryViolation>()
    root.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".gradle.kts") }
        .filterNot { it.toPath().any { segment -> segment.toString() in setOf("build", ".git", "buildSrc") } }
        // This file names every forbidden fragment it looks for, so scanning it would report
        // the guard's own pattern list as a violation.
        .filterNot { it.name == "verify-platform-boundary.gradle.kts" }
        .forEach { file ->
            file.readLines().forEachIndexed { index, line ->
                for (fragment in appleBuildFragments) {
                    if (line.contains(fragment)) {
                        violations.add(
                            BoundaryViolation(
                                "${file.path}:${index + 1}",
                                "found '$fragment' - the supported matrix is Android + JVM only"
                            )
                        )
                    }
                }
            }
        }
    return violations
}

/** Flags an Apple or Native dependency coordinate. */
fun isForbiddenDependency(group: String, name: String): Boolean {
    if (forbiddenArtifactPatterns.any { it.containsMatchIn(name) }) return true
    if (group == "io.ktor" && name.contains("darwin", ignoreCase = true)) return true
    return false
}

/** Scans the staged publication metadata (POM + Gradle module metadata) for Apple artifacts. */
fun scanPublishedMetadata(staging: File): List<BoundaryViolation> {
    if (!staging.isDirectory) return emptyList()
    val violations = mutableListOf<BoundaryViolation>()
    staging.walkTopDown().filter { it.isFile && (it.extension == "pom" || it.name.endsWith(".module")) }
        .forEach { file ->
            file.readLines().forEachIndexed { index, line ->
                for (match in forbiddenArtifactPatterns) {
                    val hit = match.find(line)
                    if (hit != null) {
                        violations.add(
                            BoundaryViolation(
                                "${file.path}:${index + 1}",
                                "published metadata mentions the Apple/Native artifact '${hit.value}'"
                            )
                        )
                    }
                }
            }
        }
    return violations
}

// ── The guard itself ────────────────────────────────────────────────────────────────────
// The classpaths the guard inspects. They are captured as providers during configuration and
// resolved inside the task: resolving a configuration directly during execution is unsafe in
// Gradle 9 and is rejected there.
val resolvedClasspaths: List<
    Pair<String, org.gradle.api.provider.Provider<Set<org.gradle.api.artifacts.result.ResolvedArtifactResult>>>
> = listOf(
    ":kmpworker-core" to "jvmRuntimeClasspath",
    ":kmpworker-http" to "jvmRuntimeClasspath",
    ":kmpworker-jvm" to "jvmRuntimeClasspath",
    ":kmpworker-testing" to "jvmRuntimeClasspath",
    // The Android facade's own classpath. AndroidX is legitimate here - the guard only rejects
    // Apple/Native coordinates - but an Apple artifact leaking into an Android build would
    // still be a breach of the boundary.
    ":kmpworker" to "debugRuntimeClasspath"
).mapNotNull { (path, name) ->
    val configuration = project(path).configurations.findByName(name) ?: return@mapNotNull null
    path to configuration.incoming.artifacts.resolvedArtifacts
}

val verifyPlatformBoundary by tasks.registering {
    group = "verification"
    description = "Fail if Apple/Native dependencies leak into the supported Android + JVM artifacts."
    doLast {
        val root = rootProject.projectDir
        val violations = mutableListOf<BoundaryViolation>()

        violations.addAll(scanSources(root, boundaryModules))
        violations.addAll(scanBuildScripts(root))

        // The resolved runtime classpaths of the supported artifacts. Resolving them is what
        // makes this a dependency check rather than a grep of the build scripts: a transitive
        // Apple artifact shows up here even when no build file mentions it.
        resolvedClasspaths.forEach { (label, artifacts) ->
            artifacts.get().forEach { artifact ->
                val id = artifact.id.componentIdentifier
                    as? org.gradle.api.artifacts.component.ModuleComponentIdentifier ?: return@forEach
                if (isForbiddenDependency(id.group, id.module)) {
                    violations.add(
                        BoundaryViolation(
                            label,
                            "resolves the Apple/Native artifact ${id.group}:${id.module}"
                        )
                    )
                }
                if (artifact.file.extension == "klib") {
                    violations.add(
                        BoundaryViolation(
                            label,
                            "resolves the Kotlin/Native artifact ${artifact.file.name}"
                        )
                    )
                }
            }
        }

        violations.addAll(scanPublishedMetadata(rootProject.layout.buildDirectory.dir("maven-central-staging").get().asFile))

        if (violations.isNotEmpty()) {
            throw GradleException(
                "The platform boundary was breached (${violations.size} violation(s)):\n" +
                    violations.joinToString("\n") { "  - $it" } +
                    "\n\nApple and Kotlin/Native dependencies may not appear in the supported " +
                    "Android + JVM artifacts. See docs/future-backends/ios-backend-guide.md."
            )
        }
        logger.lifecycle("Platform boundary intact: no Apple or Kotlin/Native dependency in the supported artifacts.")
    }
}

// ── The guard's own regression test ─────────────────────────────────────────────────────
//
// A check that is only ever exercised against a healthy tree cannot prove that it would
// reject a broken one. These fixtures inject exactly the two things the guard must react to -
// an Apple import and an Android import in Core - and the one it must not react to.
val verifyPlatformBoundarySelfTest by tasks.registering {
    group = "verification"
    description = "Prove that the platform boundary guard rejects Apple dependencies and allows Android ones."
    dependsOn(verifyPlatformBoundary)
    doLast {
        /**
         * Builds a throw-away module tree: `<tmp>/<name>/<module>/src/commonMain/kotlin`.
         * The scanner looks for `<root>/<module>/src/...`, so the fixture has to have that
         * shape - otherwise the negative test would pass for the wrong reason (an empty
         * scan finds nothing, which looks exactly like a clean tree).
         */
        fun fixture(name: String, module: String, source: String): File {
            val root = temporaryDir.resolve(name)
            val directory = root.resolve(module).resolve("src/commonMain/kotlin")
            directory.mkdirs()
            directory.resolve("Fixture.kt").writeText(source)
            return root
        }

        val appleFixture = fixture(
            "apple-import",
            "kmpworker-core",
            """
            package fixture

            import platform.Foundation.NSURL
            import platform.UIKit.UIApplication

            class Fixture
            """.trimIndent()
        )
        val appleViolations = scanSources(appleFixture, listOf("kmpworker-core"))
        check(appleViolations.isNotEmpty()) {
            "The boundary guard accepted a fixture that imports platform.Foundation"
        }
        logger.lifecycle("Rejected as expected: an Apple framework import.")

        val nativeFixture = fixture(
            "native-interop",
            "kmpworker-core",
            """
            package fixture

            import kotlinx.cinterop.alloc

            class Fixture
            """.trimIndent()
        )
        check(scanSources(nativeFixture, listOf("kmpworker-core")).isNotEmpty()) {
            "The boundary guard accepted a fixture that uses Kotlin/Native interop"
        }
        logger.lifecycle("Rejected as expected: a Kotlin/Native interop import.")

        val androidFixture = fixture(
            "android-dependency",
            "kmpworker",
            """
            package fixture

            import androidx.work.WorkManager

            class Fixture
            """.trimIndent()
        )
        // The same import is legitimate in the Android facade and forbidden in Core.
        check(scanSources(androidFixture, listOf("kmpworker")).isEmpty()) {
            "The boundary guard rejected a legitimate AndroidX dependency in the Android facade"
        }
        check(scanSources(androidFixture, listOf("kmpworker-core")).isEmpty()) {
            "The boundary guard scanned a fixture as if it were the Core module"
        }
        val androidInCore = fixture(
            "android-in-core",
            "kmpworker-core",
            """
            package fixture

            import androidx.work.WorkManager

            class Fixture
            """.trimIndent()
        )
        check(scanSources(androidInCore, listOf("kmpworker-core")).isNotEmpty()) {
            "The boundary guard accepted an AndroidX dependency in the platform-neutral Core"
        }
        logger.lifecycle("Allowed as expected: an AndroidX dependency in the Android facade; rejected in Core.")

        val documentationFixture = fixture(
            "documentation-text",
            "kmpworker-core",
            """
            package fixture

            /**
             * Core must not import platform.Foundation, platform.UIKit or platform.Darwin.
             * This sentence mentions them on purpose - prose is not a violation.
             */
            class Fixture
            """.trimIndent()
        )
        check(scanSources(documentationFixture, listOf("kmpworker-core")).isEmpty()) {
            "The boundary guard matched ordinary documentation text"
        }
        logger.lifecycle("Allowed as expected: documentation that merely mentions an Apple framework.")
    }
}

