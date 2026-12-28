import java.io.File
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.Project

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
 *  3. a dependency scan over the resolved runtime classpath of every published artifact of
 *     the supported matrix (Core, the Android facade, the JVM backend, the HTTP workers,
 *     the annotations, the KSP processor, the test doubles and the desktop sample), looking
 *     for Apple/Native artifacts, for Android artifacts on a JVM classpath and for the
 *     Android facade on a JVM classpath, plus a scan over the staged publication metadata
 *     (POM + Gradle module metadata).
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
    "kmpworker-jvm-durable",
    "kmpworker-koin",
    "kmpworker-room-durable",
    "kmpworker-room-durable-testing",
    "kmpworker-testing",
    "kmpworker-testing-android",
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
    Regex("(^|[-._])tvos([-._]|$)"),
    Regex("(^|[-._])watchos([-._]|$)"),
    Regex("uikit"),
    Regex("macos"),
    Regex("(^|[-._])apple([-._]|$)"),
    // Apple's Foundation framework. The pattern is anchored at the end of the name on
    // purpose: Compose Desktop publishes `foundation-desktop`, which is a plain JVM
    // artifact and must not be mistaken for the Apple framework.
    Regex("(^|[-._])foundation$")
)

/** Groups that publish Apple-only artifacts. */
val appleArtifactGroups = setOf("com.apple")

/** A single boundary breach. */
data class BoundaryViolation(val location: String, val message: String) {
    override fun toString(): String = "$location: $message"
}

/** The lexical states the scanner knows about. */
private enum class ScanState {
    CODE,
    LINE_COMMENT,
    BLOCK_COMMENT,
    STRING,
    RAW_STRING,
    CHAR
}

/**
 * True when the quote at [index] opens a Kotlin character literal (`'a'`, `'\n'`).
 *
 * A stray apostrophe (a typo, a quote inside a comment - comments are handled before this
 * is ever consulted) must not turn the rest of the file into a character literal, so the
 * closing quote has to follow within the next two characters.
 */
private fun isCharLiteral(source: String, index: Int): Boolean {
    var cursor = index + 1
    if (cursor < source.length && source[cursor] == '\\') cursor += 2 else cursor += 1
    return cursor < source.length && source[cursor] == '\''
}

/**
 * Removes comments and string literals so that prose is never mistaken for code.
 *
 * A KDoc sentence like "no Foundation/UIKit/Darwin imports may appear in Core" is
 * documentation about the rule, not a violation of it - matching it would make the guard
 * useless. The same holds for a string literal: `"import platform.Foundation"` is a string,
 * not an import.
 *
 * The scanner is a small state machine rather than a chain of `indexOf` lookups. A naive
 * scanner that only looks for line and block comment markers gets two things wrong, both
 * of which this implementation had before:
 *
 *  - a string literal containing a slash-star sequence starts a "comment" that runs to the
 *    end of the file, so every real import after it is never checked (a false negative);
 *  - a line-comment marker inside a string literal starts a comment that swallows the rest
 *    of the line, which can hide an import on that very line (another false negative) - or, if the
 *    literal is scanned as code, a prose mention of an Apple framework inside a string
 *    becomes a false positive.
 *
 * Everything that is not code is blanked out (replaced by spaces) instead of being removed,
 * so the reported line numbers stay the line numbers of the original file. String templates
 * (`${ ... }`) are scanned as code, because they are code.
 */
fun stripComments(source: String): String {
    val result = StringBuilder(source.length)
    var index = 0
    var state = ScanState.CODE
    var blockDepth = 0
    var templateDepth = 0
    // The state to return to when a string template ends.
    val templateStack = ArrayDeque<ScanState>()

    fun blank(count: Int) {
        repeat(count) { result.append(' ') }
    }

    while (index < source.length) {
        val current = source[index]
        val next = if (index + 1 < source.length) source[index + 1] else ' '
        when (state) {
            ScanState.CODE -> {
                // Inside a string template the braces have to be counted, otherwise the
                // first `}` of an inner block would end the template too early.
                if (templateStack.isNotEmpty()) {
                    if (current == '{') {
                        templateDepth++
                    } else if (current == '}') {
                        if (templateDepth == 0) {
                            blank(1)
                            index += 1
                            state = templateStack.removeLast()
                            continue
                        }
                        templateDepth--
                    }
                }
                when {
                    current == '/' && next == '/' -> {
                        blank(2)
                        index += 2
                        state = ScanState.LINE_COMMENT
                    }
                    current == '/' && next == '*' -> {
                        blank(2)
                        index += 2
                        blockDepth = 1
                        state = ScanState.BLOCK_COMMENT
                    }
                    current == '"' && source.startsWith("\"\"\"", index) -> {
                        blank(3)
                        index += 3
                        state = ScanState.RAW_STRING
                    }
                    current == '"' -> {
                        blank(1)
                        index += 1
                        state = ScanState.STRING
                    }
                    current == '\'' && isCharLiteral(source, index) -> {
                        blank(1)
                        index += 1
                        state = ScanState.CHAR
                    }
                    else -> {
                        result.append(current)
                        index += 1
                    }
                }
            }

            ScanState.LINE_COMMENT -> {
                // Keep the newline: dropping it would merge the commented lines into one and
                // shift every reported line number after the comment.
                result.append(if (current == '\n') '\n' else ' ')
                index += 1
                if (current == '\n') state = ScanState.CODE
            }

            ScanState.BLOCK_COMMENT -> when {
                current == '/' && next == '*' -> {
                    // Kotlin block comments nest.
                    blank(2)
                    index += 2
                    blockDepth++
                }
                current == '*' && next == '/' -> {
                    blank(2)
                    index += 2
                    blockDepth--
                    if (blockDepth == 0) state = ScanState.CODE
                }
                else -> {
                    result.append(if (current == '\n') '\n' else ' ')
                    index += 1
                }
            }

            ScanState.STRING -> when {
                current == '\\' -> {
                    blank(2)
                    index += 2
                }
                current == '$' && next == '{' -> {
                    // A string template is code: scan it as code and come back afterwards.
                    blank(2)
                    index += 2
                    templateStack.addLast(ScanState.STRING)
                    templateDepth = 0
                    state = ScanState.CODE
                }
                current == '"' -> {
                    blank(1)
                    index += 1
                    state = ScanState.CODE
                }
                else -> {
                    result.append(if (current == '\n') '\n' else ' ')
                    index += 1
                }
            }

            ScanState.RAW_STRING -> {
                if (current == '"' && source.startsWith("\"\"\"", index)) {
                    blank(3)
                    index += 3
                    state = ScanState.CODE
                } else {
                    result.append(if (current == '\n') '\n' else ' ')
                    index += 1
                }
            }

            ScanState.CHAR -> {
                when {
                    current == '\\' -> {
                        blank(2)
                        index += 2
                    }
                    current == '\'' -> {
                        blank(1)
                        index += 1
                        state = ScanState.CODE
                    }
                    else -> {
                        blank(1)
                        index += 1
                    }
                }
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
    if (group in appleArtifactGroups) return true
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

// ── The resolved classpaths the guard inspects ──────────────────────────────────────────
//
// Every published Android/JVM artifact of the supported matrix has to be represented here.
// A classpath that is not listed is a classpath nobody checks, and a guard that silently
// skips what it cannot find is not a guard at all - see `verifyPlatformBoundarySelfTest`,
// which proves that a missing configuration is an error rather than a skip.
//
// `allowAndroidX` decides whether the AndroidX *coordinates* may appear on the classpath. It
// is false for every published JVM artifact classpath: AndroidX is an Android dependency, and
// a desktop consumer must not have to install an Android SDK to use the JVM artifacts. It is
// true for the Android variants, where AndroidX is exactly what the artifact is for, and for
// the desktop sample, where Compose itself drags AndroidX in.
//
// `allowAndroidArtifacts` is a separate rule: it decides whether an Android archive (an
// `.aar` file) may appear on the classpath at all. An `.aar` is an Android artifact by
// definition, so no JVM classpath may carry one - not even the desktop sample, where the
// AndroidX *coordinates* are allowed. Only the real Android variants may resolve them.
//
// `forbiddenProjects` lists the project dependencies a classpath must not carry: the Android
// facade pulls in AndroidX WorkManager, so no JVM classpath may depend on it - not even
// transitively.
data class BoundaryClasspath(
    val path: String,
    val configuration: String,
    val allowAndroidX: Boolean,
    /** Whether Android archives (`.aar`) may appear on this classpath. */
    val allowAndroidArtifacts: Boolean,
    val forbiddenProjects: Set<String>,
    /** Module coordinates (`group:name`) that must not appear on this classpath at all. */
    val forbiddenModules: Set<String> = emptySet()
)

/**
 * The published coordinates of the Android facade. They are forbidden on every JVM
 * classpath: the facade is an Android artifact, and a JVM consumer must not resolve it -
 * neither as a project dependency nor as a published coordinate.
 */
val androidFacadeCoordinates = setOf(
    "dev.brewkits:kmpworkmanager",
    "dev.brewkits:kmpworkmanager-android"
)

val boundaryClasspaths: List<BoundaryClasspath> = listOf(
    // Core: platform-neutral. No AndroidX, no Android framework, no Android facade.
    BoundaryClasspath(
        path = ":kmpworker-core",
        configuration = "jvmRuntimeClasspath",
        allowAndroidX = false,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates
    ),
    // The JVM backend: a plain JVM artifact that must not drag the Android facade in.
    BoundaryClasspath(
        path = ":kmpworker-jvm",
        configuration = "jvmRuntimeClasspath",
        allowAndroidX = false,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates
    ),
    // The HTTP workers, desktop variant and Android variant.
    BoundaryClasspath(
        path = ":kmpworker-http",
        configuration = "jvmRuntimeClasspath",
        allowAndroidX = false,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates
    ),
    BoundaryClasspath(
        path = ":kmpworker-http",
        configuration = "debugRuntimeClasspath",
        allowAndroidX = true,
        allowAndroidArtifacts = true,
        forbiddenProjects = setOf(":kmpworker")
    ),
    // The annotations: consumed by the KSP processor (JVM) and by Android consumers.
    BoundaryClasspath(
        path = ":kmpworker-annotations",
        configuration = "jvmRuntimeClasspath",
        allowAndroidX = false,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates
    ),
    BoundaryClasspath(
        path = ":kmpworker-annotations",
        configuration = "debugRuntimeClasspath",
        allowAndroidX = true,
        allowAndroidArtifacts = true,
        forbiddenProjects = setOf(":kmpworker")
    ),
    // The test doubles: a plain JVM consumer must be able to use them without AndroidX.
    BoundaryClasspath(
        path = ":kmpworker-testing-android",
        configuration = "jvmRuntimeClasspath",
        allowAndroidX = false,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates
    ),
    BoundaryClasspath(
        path = ":kmpworker-testing-android",
        configuration = "debugRuntimeClasspath",
        allowAndroidX = true,
        allowAndroidArtifacts = true,
        forbiddenProjects = setOf(":kmpworker")
    ),
    // The durable JVM backend: a plain JVM artifact that delegates to the Room Scheduler
    // Engine. Room publishes its cross-platform runtime under AndroidX coordinates
    // (androidx.room3, androidx.sqlite) with dedicated JVM artifacts: AndroidX coordinates
    // are legitimate here, Android archives (.aar) are not, and db-scheduler/JDBC must not
    // return after issue #91.
    BoundaryClasspath(
        path = ":kmpworker-jvm-durable",
        configuration = "runtimeClasspath",
        allowAndroidX = true,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates + setOf("com.github.kagkarlsson:db-scheduler")
    ),
    // The cross-platform Room Scheduler Engine (Android + JVM Desktop).
    BoundaryClasspath(
        path = ":kmpworker-room-durable",
        configuration = "jvmRuntimeClasspath",
        allowAndroidX = true,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates + setOf("com.github.kagkarlsson:db-scheduler")
    ),
    BoundaryClasspath(
        path = ":kmpworker-room-durable",
        configuration = "debugRuntimeClasspath",
        allowAndroidX = true,
        allowAndroidArtifacts = true,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = setOf("com.github.kagkarlsson:db-scheduler")
    ),
    // The unpublished Room test fixture: it shares the Room/SQLite runtime of the Room
    // Scheduler Engine, so AndroidX coordinates are legitimate on both classpaths, but the
    // Android facade and the retired db-scheduler must stay out of it.
    BoundaryClasspath(
        path = ":kmpworker-room-durable-testing",
        configuration = "jvmRuntimeClasspath",
        allowAndroidX = true,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates + setOf("com.github.kagkarlsson:db-scheduler")
    ),
    BoundaryClasspath(
        path = ":kmpworker-room-durable-testing",
        configuration = "debugRuntimeClasspath",
        allowAndroidX = true,
        allowAndroidArtifacts = true,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = setOf("com.github.kagkarlsson:db-scheduler")
    ),
    // The reusable conformance suite: a plain JVM artifact that a backend author
    // depends on, so it must not drag the Android facade into a desktop classpath.
    BoundaryClasspath(
        path = ":kmpworker-testing",
        configuration = "runtimeClasspath",
        allowAndroidX = false,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates
    ),
    // The optional Koin integration: a plain JVM artifact as well. It is the one artifact
    // that may depend on Koin, and it must not drag the Android facade into a desktop
    // classpath either.
    BoundaryClasspath(
        path = ":kmpworker-koin",
        configuration = "jvmRuntimeClasspath",
        allowAndroidX = false,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates
    ),
    // The Android variant of the same artifact: AndroidX is legitimate here.
    BoundaryClasspath(
        path = ":kmpworker-koin",
        configuration = "debugRuntimeClasspath",
        allowAndroidX = true,
        allowAndroidArtifacts = true,
        forbiddenProjects = setOf(":kmpworker")
    ),
    // The KSP processor: a plain JVM artifact (kotlin("jvm")), never an Android one.
    BoundaryClasspath(
        path = ":kmpworker-ksp",
        configuration = "runtimeClasspath",
        allowAndroidX = false,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates
    ),
    // The Android facade. AndroidX is legitimate here - that is what an Android artifact is
    // for - but an Apple artifact leaking into an Android build would still be a breach.
    BoundaryClasspath(
        path = ":kmpworker",
        configuration = "debugRuntimeClasspath",
        allowAndroidX = true,
        allowAndroidArtifacts = true,
        forbiddenProjects = emptySet()
    ),
    // The desktop sample. Compose Desktop is allowed to resolve AndroidX (Compose itself
    // does), but it must not resolve the Android engine or the Android facade: the desktop
    // target drives the in-process JVM backend, not WorkManager. Android archives are
    // forbidden here as well - an `.aar` would pull the Android SDK into a desktop app.
    BoundaryClasspath(
        path = ":composeApp",
        configuration = "jvmRuntimeClasspath",
        allowAndroidX = true,
        allowAndroidArtifacts = false,
        forbiddenProjects = setOf(":kmpworker"),
        forbiddenModules = androidFacadeCoordinates +
            setOf("androidx.work:work-runtime", "androidx.work:work-runtime-ktx")
    )
)

/** One resolved artifact of a classpath, reduced to what the rules need. */
data class ResolvedComponent(
    val group: String,
    val module: String,
    /** The project path, when the component is a project dependency rather than a module. */
    val projectPath: String?,
    val fileName: String
)

/** Reads the resolved artifacts of a configuration into the guard's own representation. */
fun resolveComponents(configuration: Configuration): List<ResolvedComponent> =
    configuration.incoming.artifacts.resolvedArtifacts.get().map { artifact ->
        val identifier = artifact.id.componentIdentifier
        when (identifier) {
            is ModuleComponentIdentifier -> ResolvedComponent(
                group = identifier.group,
                module = identifier.module,
                projectPath = null,
                fileName = artifact.file.name
            )
            is ProjectComponentIdentifier -> ResolvedComponent(
                group = "",
                module = identifier.projectPath,
                projectPath = identifier.projectPath,
                fileName = artifact.file.name
            )
            else -> ResolvedComponent(
                group = "",
                module = identifier.displayName,
                projectPath = null,
                fileName = artifact.file.name
            )
        }
    }

/**
 * Applies the classpath rules of one [check] to the resolved components of that classpath.
 *
 * This is a pure function on purpose: the regression fixtures in the self-test feed it
 * synthetic components, so the rules can be proven to reject a broken classpath without
 * having to build a broken project.
 */
fun checkClasspath(
    check: BoundaryClasspath,
    components: List<ResolvedComponent>
): List<BoundaryViolation> {
    val label = "${check.path}:${check.configuration}"
    val violations = mutableListOf<BoundaryViolation>()
    components.forEach { component ->
        if (component.group.isNotEmpty() && isForbiddenDependency(component.group, component.module)) {
            violations.add(
                BoundaryViolation(
                    label,
                    "resolves the Apple/Native artifact ${component.group}:${component.module}"
                )
            )
        }
        if (component.fileName.endsWith(".klib")) {
            violations.add(
                BoundaryViolation(label, "resolves the Kotlin/Native artifact ${component.fileName}")
            )
        }
        // An Android artifact (.aar) on a JVM classpath would drag the Android SDK into a
        // desktop consumer. Whether the AndroidX *coordinates* are allowed on this classpath
        // is a different question - Compose Desktop legitimately resolves AndroidX jars -
        // but an Android archive is never acceptable outside the Android variants.
        if (!check.allowAndroidArtifacts && component.fileName.endsWith(".aar")) {
            violations.add(
                BoundaryViolation(label, "resolves the Android artifact ${component.fileName}")
            )
        }
        if (!check.allowAndroidX && component.group.startsWith("androidx.")) {
            violations.add(
                BoundaryViolation(
                    label,
                    "resolves the AndroidX artifact ${component.group}:${component.module}"
                )
            )
        }
        if (component.projectPath != null && component.projectPath in check.forbiddenProjects) {
            violations.add(
                BoundaryViolation(
                    label,
                    "depends on the forbidden project ${component.projectPath}"
                )
            )
        }
        val coordinate = "${component.group}:${component.module}"
        if (coordinate in check.forbiddenModules) {
            violations.add(
                BoundaryViolation(label, "resolves the forbidden artifact $coordinate")
            )
        }
    }
    return violations
}

// ── The guard itself ────────────────────────────────────────────────────────────────────
// The classpath checks run inside the module that owns the configuration: resolving another
// project's configuration from a foreign task is rejected by Gradle 9, and resolving it at
// configuration time is impossible - the subprojects have not been evaluated yet when the
// root project applies this script. A task per module is the only shape that both resolves
// the real classpath and stays inside Gradle's locking rules.
val classpathCheckTasks: List<org.gradle.api.tasks.TaskProvider<out org.gradle.api.Task>> =
    rootProject.subprojects.mapNotNull { module ->
        val checks = boundaryClasspaths.filter { it.path == module.path }
        if (checks.isEmpty()) return@mapNotNull null
        module.tasks.register("verifyPlatformBoundaryClasspath") {
            group = "verification"
            description = "Verify that the resolved classpaths of ${module.path} stay inside the " +
                "platform boundary."
            doLast {
                val owner = project
                val violations = mutableListOf<BoundaryViolation>()
                checks.forEach { check ->
                    val configuration = owner.configurations.findByName(check.configuration)
                    if (configuration == null) {
                        throw GradleException(
                            "The platform boundary guard expects the configuration " +
                                "'${check.configuration}' in ${check.path}, but that configuration does not " +
                                "exist. A guard that quietly skips a classpath it cannot resolve checks " +
                                "nothing - fix the module's targets or the guard's expectations."
                        )
                    }
                    val components = resolveComponents(configuration)
                    logger.lifecycle(
                        "Resolved ${components.size} component(s) of ${check.path}:${check.configuration}."
                    )
                    violations.addAll(checkClasspath(check, components))
                }
                if (violations.isNotEmpty()) {
                    throw GradleException(
                        "The platform boundary was breached in ${owner.path} " +
                            "(${violations.size} violation(s)):\n" +
                            violations.joinToString("\n") { "  - $it" }
                    )
                }
                logger.lifecycle(
                    "Platform boundary intact for ${owner.path}: " +
                        checks.joinToString(", ") { "${it.configuration}" } +
                        " resolve no Apple, Kotlin/Native or foreign-Android dependency."
                )
            }
        }
    }

/**
 * The project paths of the modules of the supported matrix, taken from the Gradle project
 * model and not from the text of `settings.gradle.kts`.
 *
 * The model is the only source of truth here: a textual scan of the settings file only sees
 * the `include(":module")` form, so a module added as `include(":a", ":b")` - a perfectly
 * valid spelling - would silently stay outside the guard. The spikes are the one exception
 * that is kept: they are not published artifacts of the supported matrix.
 */
fun matrixProjectPaths(project: Project): Set<String> =
    project.allprojects
        .map { it.path }
        .filter { it != ":" && !it.startsWith(":spikes") }
        .toSet()

/**
 * Compares the modules that really exist in the build with the modules the guard covers.
 *
 * Both directions matter: a module nobody scans is a module whose sources and dependencies
 * nobody checks, and a module that no longer exists is a promise the guard cannot keep.
 */
fun matrixCoverageViolations(included: Set<String>, guarded: List<String>): List<String> {
    val guardedPaths = guarded.map { ":$it" }.toSet()
    val unscanned = included.filterNot { it in guardedPaths }.sorted()
    val unknown = guardedPaths.filterNot { it in included }.sorted()
    return buildList {
        if (unscanned.isNotEmpty()) {
            add(
                "The platform boundary guard does not scan the sources of: " +
                    unscanned.joinToString()
            )
        }
        if (unknown.isNotEmpty()) {
            add(
                "The platform boundary guard scans modules that are not part of the matrix: " +
                    unknown.joinToString()
            )
        }
    }
}

val verifyPlatformBoundary by tasks.registering {
    group = "verification"
    description = "Fail if Apple/Native dependencies leak into the supported Android + JVM artifacts."
    dependsOn(classpathCheckTasks)
    doLast {
        val root = rootProject.projectDir
        val violations = mutableListOf<BoundaryViolation>()

        // The guard has to cover every module of the supported matrix. The matrix is the
        // set of projects the build really contains - taken from the Gradle project model,
        // so that a module added in any `include(...)` spelling is caught - and it has to
        // match the list of modules this guard scans.
        val coverageViolations = matrixCoverageViolations(
            matrixProjectPaths(rootProject),
            boundaryModules
        )
        if (coverageViolations.isNotEmpty()) {
            throw GradleException(
                "The platform boundary guard does not cover the supported matrix " +
                    "(${coverageViolations.size} problem(s)):\n" +
                    coverageViolations.joinToString("\n") { "  - $it" }
            )
        }

        violations.addAll(scanSources(root, boundaryModules))
        violations.addAll(scanBuildScripts(root))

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
    description = "Prove that the platform boundary guard rejects Apple dependencies, foreign Android " +
        "dependencies and broken classpath coverage, and allows the legitimate ones."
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

        // ── The comment scanner must understand string literals ─────────────────────
        //
        // A scanner that only looks for `//` and `/*` gets two things wrong, and both of
        // them hide a real violation:
        //
        //  - `val marker = "/*"` starts a "block comment" that runs to the end of the
        //    file, so every import after it is never checked;
        //  - `val marker = "//"` starts a line comment that swallows the rest of the
        //    line - including an import that follows on that same line.
        //
        // The fixtures below put a real Apple import after such a literal and require the
        // guard to find it.
        val slashInStringFixture = fixture(
            "slash-in-string",
            "kmpworker-core",
            """
            package fixture

            val marker = "/*"
            import platform.Foundation.NSURL

            class Fixture
            """.trimIndent()
        )
        check(scanSources(slashInStringFixture, listOf("kmpworker-core")).isNotEmpty()) {
            "The boundary guard stopped scanning at a `/*` inside a string literal"
        }
        logger.lifecycle("Rejected as expected: an Apple import after a `/*` inside a string literal.")

        val lineCommentInStringFixture = fixture(
            "line-comment-in-string",
            "kmpworker-core",
            """
            package fixture

            val marker = "//" ; import platform.Foundation.NSURL

            class Fixture
            """.trimIndent()
        )
        check(scanSources(lineCommentInStringFixture, listOf("kmpworker-core")).isNotEmpty()) {
            "The boundary guard stopped scanning at a `//` inside a string literal"
        }
        logger.lifecycle("Rejected as expected: an Apple import after a `//` inside a string literal.")

        val rawStringFixture = fixture(
            "raw-string",
            "kmpworker-core",
            // Built from a list: the fixture itself contains a Kotlin raw string, which
            // cannot be written inside the raw string of the build script.
            listOf(
                "package fixture",
                "",
                "val marker = \"\"\"a */ b\"\"\"",
                "import platform.Foundation.NSURL",
                "",
                "class Fixture"
            ).joinToString("\n")
        )
        check(scanSources(rawStringFixture, listOf("kmpworker-core")).isNotEmpty()) {
            "The boundary guard stopped scanning at a `*/` inside a raw string"
        }
        logger.lifecycle("Rejected as expected: an Apple import after a `*/` inside a raw string.")

        // The mirror image: an Apple import that only *looks* like an import - it is a
        // string literal, so it is not a violation.
        val appleImportInStringFixture = fixture(
            "apple-import-in-string",
            "kmpworker-core",
            """
            package fixture

            val text = "import platform.Foundation.NSURL"

            class Fixture
            """.trimIndent()
        )
        check(scanSources(appleImportInStringFixture, listOf("kmpworker-core")).isEmpty()) {
            "The boundary guard matched an Apple import inside a string literal"
        }
        logger.lifecycle("Allowed as expected: an Apple import inside a string literal.")

        // A nested block comment is still a comment.
        val nestedCommentFixture = fixture(
            "nested-block-comment",
            "kmpworker-core",
            """
            package fixture

            /* outer /* import platform.Foundation.NSURL */ still a comment */
            class Fixture
            """.trimIndent()
        )
        check(scanSources(nestedCommentFixture, listOf("kmpworker-core")).isEmpty()) {
            "The boundary guard matched an Apple import inside a nested block comment"
        }
        logger.lifecycle("Allowed as expected: an Apple import inside a nested block comment.")

        // A line comment is a comment, too.
        val lineCommentFixture = fixture(
            "line-comment",
            "kmpworker-core",
            """
            package fixture

            // import platform.Foundation.NSURL
            class Fixture
            """.trimIndent()
        )
        check(scanSources(lineCommentFixture, listOf("kmpworker-core")).isEmpty()) {
            "The boundary guard matched an Apple import inside a line comment"
        }
        logger.lifecycle("Allowed as expected: an Apple import inside a line comment.")

        // A string template is code, so the scanner has to look inside it - and a `}` of an
        // inner block must not end the template early.
        val templateFixture = fixture(
            "string-template",
            "kmpworker-core",
            """
            package fixture

            val text = "value = ${'$'}{ if (true) { "nested" } else { "other" } }"
            import platform.Foundation.NSURL

            class Fixture
            """.trimIndent()
        )
        check(scanSources(templateFixture, listOf("kmpworker-core")).isNotEmpty()) {
            "The boundary guard stopped scanning after a string template"
        }
        logger.lifecycle("Rejected as expected: an Apple import after a string template.")

        // ── The classpath rules must reject a broken classpath ───────────────────────
        //
        // The classpath check is the part of the guard that actually proves the boundary:
        // it inspects the resolved dependencies, not the build script. These fixtures feed
        // it synthetic components - the shape a real resolution produces - and require it to
        // reject the broken ones and to accept the legitimate ones.
        fun component(group: String, module: String, fileName: String = "$module.jar") =
            ResolvedComponent(group, module, null, fileName)

        fun projectComponent(path: String, fileName: String = "${path.substringAfterLast(':')}.jar") =
            ResolvedComponent("", path, path, fileName)

        val coreClasspath = boundaryClasspaths.first { it.path == ":kmpworker-core" }
        val jvmBackendClasspath = boundaryClasspaths.first { it.path == ":kmpworker-jvm" }
        val httpJvmClasspath = boundaryClasspaths.first {
            it.path == ":kmpworker-http" && it.configuration == "jvmRuntimeClasspath"
        }
        val annotationsJvmClasspath = boundaryClasspaths.first {
            it.path == ":kmpworker-annotations" && it.configuration == "jvmRuntimeClasspath"
        }
        val testingJvmClasspath = boundaryClasspaths.first {
            it.path == ":kmpworker-testing-android" && it.configuration == "jvmRuntimeClasspath"
        }
        val kspClasspath = boundaryClasspaths.first { it.path == ":kmpworker-ksp" }
        val facadeClasspath = boundaryClasspaths.first { it.path == ":kmpworker" }
        val desktopClasspath = boundaryClasspaths.first { it.path == ":composeApp" }

        // A JVM classpath that resolves AndroidX is broken: a desktop consumer would have
        // to install an Android SDK.
        check(checkClasspath(coreClasspath, listOf(component("androidx.work", "work-runtime"))).isNotEmpty()) {
            "The classpath check accepted AndroidX on the Core classpath"
        }
        check(checkClasspath(jvmBackendClasspath, listOf(component("androidx.work", "work-runtime"))).isNotEmpty()) {
            "The classpath check accepted AndroidX on the JVM backend classpath"
        }
        check(checkClasspath(httpJvmClasspath, listOf(component("androidx.core", "core-ktx"))).isNotEmpty()) {
            "The classpath check accepted AndroidX on the JVM HTTP classpath"
        }
        check(checkClasspath(annotationsJvmClasspath, listOf(component("androidx.annotation", "annotation"))).isNotEmpty()) {
            "The classpath check accepted AndroidX on the annotations classpath"
        }
        check(checkClasspath(testingJvmClasspath, listOf(component("androidx.work", "work-runtime"))).isNotEmpty()) {
            "The classpath check accepted AndroidX on the testing classpath"
        }
        check(checkClasspath(kspClasspath, listOf(component("androidx.work", "work-runtime"))).isNotEmpty()) {
            "The classpath check accepted AndroidX on the KSP classpath"
        }
        logger.lifecycle("Rejected as expected: AndroidX on every JVM classpath.")

        // The JVM backend must not pull in the Android facade - not even transitively.
        check(checkClasspath(jvmBackendClasspath, listOf(projectComponent(":kmpworker"))).isNotEmpty()) {
            "The classpath check accepted the Android facade on the JVM backend classpath"
        }
        check(
            checkClasspath(
                jvmBackendClasspath,
                listOf(component("dev.brewkits", "kmpworkmanager", "kmpworkmanager-4.0.0.aar"))
            ).isNotEmpty()
        ) {
            "The classpath check accepted the published Android facade on the JVM backend classpath"
        }
        check(checkClasspath(coreClasspath, listOf(projectComponent(":kmpworker"))).isNotEmpty()) {
            "The classpath check accepted the Android facade on the Core classpath"
        }
        check(checkClasspath(testingJvmClasspath, listOf(projectComponent(":kmpworker"))).isNotEmpty()) {
            "The classpath check accepted the Android facade on the testing classpath"
        }
        logger.lifecycle("Rejected as expected: the Android facade on a JVM classpath.")

        // The desktop sample must not resolve the Android engine either.
        check(checkClasspath(desktopClasspath, listOf(component("androidx.work", "work-runtime"))).isNotEmpty()) {
            "The classpath check accepted the Android engine on the desktop classpath"
        }
        check(checkClasspath(desktopClasspath, listOf(projectComponent(":kmpworker"))).isNotEmpty()) {
            "The classpath check accepted the Android facade on the desktop classpath"
        }
        // Compose itself drags AndroidX into the desktop classpath - that is legitimate.
        check(checkClasspath(desktopClasspath, listOf(component("androidx.annotation", "annotation"))).isEmpty()) {
            "The classpath check rejected AndroidX on the desktop classpath"
        }
        // An Android artifact (.aar) has no place on the desktop classpath either, even
        // though AndroidX as such is allowed there.
        check(
            checkClasspath(
                desktopClasspath,
                listOf(component("androidx.core", "core-ktx", "core-ktx.aar"))
            ).isNotEmpty()
        ) {
            "The classpath check accepted an Android AAR on the desktop classpath"
        }
        logger.lifecycle("Rejected as expected: the Android engine on the desktop classpath; allowed: Compose's own AndroidX.")

        // An Apple artifact and a Kotlin/Native artifact are forbidden everywhere.
        check(checkClasspath(coreClasspath, listOf(component("dev.brewkits", "kmpworkmanager-ios"))).isNotEmpty()) {
            "The classpath check accepted an Apple artifact on the Core classpath"
        }
        check(checkClasspath(facadeClasspath, listOf(component("dev.brewkits", "kmpworkmanager-ios"))).isNotEmpty()) {
            "The classpath check accepted an Apple artifact on the Android facade classpath"
        }
        check(checkClasspath(coreClasspath, listOf(component("org.jetbrains.kotlin", "native", "native.klib"))).isNotEmpty()) {
            "The classpath check accepted a Kotlin/Native artifact on the Core classpath"
        }
        // An Android artifact (.aar) has no place on a JVM classpath.
        check(checkClasspath(coreClasspath, listOf(component("androidx.work", "work-runtime", "work-runtime.aar"))).isNotEmpty()) {
            "The classpath check accepted an Android artifact on the Core classpath"
        }
        check(
            checkClasspath(
                jvmBackendClasspath,
                listOf(component("androidx.core", "core-ktx", "core-ktx.aar"))
            ).isNotEmpty()
        ) {
            "The classpath check accepted an Android artifact on the JVM backend classpath"
        }
        logger.lifecycle("Rejected as expected: Apple, Kotlin/Native and Android artifacts on a JVM classpath.")

        // The Android facade is allowed to use AndroidX - that is what an Android artifact
        // is for.
        check(checkClasspath(facadeClasspath, listOf(component("androidx.work", "work-runtime"))).isEmpty()) {
            "The classpath check rejected a legitimate AndroidX dependency in the Android facade"
        }
        // An Android archive is legitimate on the Android variants as well.
        check(
            checkClasspath(
                facadeClasspath,
                listOf(component("androidx.work", "work-runtime", "work-runtime.aar"))
            ).isEmpty()
        ) {
            "The classpath check rejected a legitimate Android artifact in the Android facade"
        }
        logger.lifecycle("Allowed as expected: AndroidX in the Android facade.")

        // ── The guard must cover every published module of the matrix ────────────────
        val checkedPaths = boundaryClasspaths.map { it.path }.toSet()
        val checkedModules = boundaryClasspaths.map { it.path.removePrefix(":") }.toSet()
        val uncovered = boundaryModules.filterNot { it in checkedModules }
        check(uncovered.isEmpty()) {
            "The platform boundary guard does not check the classpath of: ${uncovered.joinToString()}"
        }
        logger.lifecycle("Covered by the classpath guard: ${checkedPaths.sorted().joinToString()} ")

        // ── No JVM classpath may accept an Android archive ──────────────────────────
        //
        // The Android variants of the matrix resolve their dependencies through the
        // `debugRuntimeClasspath` configuration; everything else is a JVM classpath. The
        // rule is checked for every entry, so a newly added JVM variant cannot silently
        // inherit an Android artifact from its neighbours.
        boundaryClasspaths.forEach { cp ->
            val violations = checkClasspath(
                cp,
                listOf(component("androidx.core", "core-ktx", "core-ktx.aar"))
            )
            if (cp.configuration == "debugRuntimeClasspath") {
                check(violations.isEmpty()) {
                    "The classpath check rejected a legitimate Android artifact on the " +
                        "Android classpath ${cp.path}:${cp.configuration}"
                }
            } else {
                check(violations.isNotEmpty()) {
                    "The classpath check accepted an Android artifact on the JVM classpath " +
                        "${cp.path}:${cp.configuration}"
                }
            }
        }
        logger.lifecycle("Rejected as expected: an Android artifact on every JVM classpath; allowed on the Android variants.")

        // ── The guard must scan every module of the supported matrix ─────────────────
        //
        // The list of scanned modules is a list in this file, so it can fall behind the
        // matrix: a new module that nobody adds here is a module whose sources nobody
        // checks, and the guard would still be green. The matrix itself is the set of
        // projects the Gradle build really contains - not the text of `settings.gradle.kts`,
        // which only sees one spelling of `include(...)` and would miss a module added in
        // any other valid form. The spikes are the only exception: they are not published
        // artifacts.
        val included = matrixProjectPaths(rootProject)
        val coverageViolations = matrixCoverageViolations(included, boundaryModules)
        check(coverageViolations.isEmpty()) {
            coverageViolations.joinToString("\n")
        }
        logger.lifecycle("Scanned by the source guard: ${boundaryModules.joinToString()}")

        // The completeness check has to react to a module that the build contains and
        // the guard does not cover, and to a module the guard covers but the build does
        // not have. Both are checked here so that the check cannot silently become a
        // no-op.
        check(matrixCoverageViolations(included + ":kmpworker-new-module", boundaryModules).isNotEmpty()) {
            "The platform boundary guard accepted a module that nobody scans"
        }
        check(matrixCoverageViolations(included, boundaryModules + "kmpworker-removed-module").isNotEmpty()) {
            "The platform boundary guard accepted a module that is not part of the matrix"
        }
        logger.lifecycle("Rejected as expected: an unscanned module and a module that is not in the matrix.")

        // The spikes are excluded from the matrix - they are not published artifacts.
        check(included.none { it.startsWith(":spikes") }) {
            "The platform boundary guard treats a spike module as part of the supported matrix"
        }
        check(matrixProjectPaths(rootProject).none { it.startsWith(":spikes") }) {
            "The platform boundary guard treats a spike module as part of the supported matrix"
        }
        logger.lifecycle("Excluded as expected: the spike modules.")

        // The optional Koin artifact is part of the matrix, so its classpath follows the
        // same rules as every other published JVM artifact.
        val koinClasspath = boundaryClasspaths.first {
            it.path == ":kmpworker-koin" && it.configuration == "jvmRuntimeClasspath"
        }
        check(checkClasspath(koinClasspath, listOf(component("androidx.work", "work-runtime"))).isNotEmpty()) {
            "The classpath check accepted AndroidX on the Koin integration classpath"
        }
        check(checkClasspath(koinClasspath, listOf(projectComponent(":kmpworker"))).isNotEmpty()) {
            "The classpath check accepted the Android facade on the Koin integration classpath"
        }
        check(checkClasspath(koinClasspath, listOf(component("dev.brewkits", "kmpworkmanager-ios"))).isNotEmpty()) {
            "The classpath check accepted an Apple artifact on the Koin integration classpath"
        }
        logger.lifecycle("Rejected as expected: AndroidX, the Android facade and an Apple artifact on the Koin classpath.")
    }
}

