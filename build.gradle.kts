plugins {
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kover) apply false
    alias(libs.plugins.binaryCompatibilityValidator) apply false
    alias(libs.plugins.detekt) apply false
}

// Shared detekt config for every module that applies the plugin (kmpworker-core, kmpworker,
// kmpworker-http, kmpworker-ksp, kmpworker-annotations, kmpworker-testing) — avoids
// repeating the same config{}/baseline{} block in each module's build.gradle.kts. Each
// module still applies `alias(libs.plugins.detekt)` itself since there's no buildSrc/
// convention-plugin layer in this repo.
subprojects {
    plugins.withId("io.gitlab.arturbosch.detekt") {
        extensions.configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension> {
            buildUponDefaultConfig = true
            config.setFrom(rootProject.files("config/detekt/detekt.yml"))
            baseline = file("detekt-baseline.xml")
            // detekt's default task only looks at src/main/kotlin — this repo mixes plain
            // JVM modules (kmpworker-ksp) with Kotlin Multiplatform modules (commonMain/
            // androidMain/jvmMain). Listing every possible source dir here is harmless for
            // modules missing some of them (nonexistent dirs just contribute nothing).
            source.setFrom(
                "src/main/kotlin",
                "src/commonMain/kotlin",
                "src/jvmMain/kotlin",
                "src/androidMain/kotlin",
                "src/jvmCommonMain/kotlin"
            )
        }
    }
}

// Pin Kotlin stdlib to the version matching the Kotlin Gradle plugin.
// Without this, newer AndroidX transitive deps (e.g. lifecycle 2.9+) pull in a
// stdlib klib that is ABI-incompatible with the KGP compiler and causes
// "Could not find kotlin-stdlib-X-commonMain-*.klib" build errors.
val kotlinVersion = libs.versions.kotlin.get()
subprojects {
    configurations.all {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.jetbrains.kotlin" &&
                (requested.name.startsWith("kotlin-stdlib") || requested.name == "kotlin-test")
            ) {
                useVersion(kotlinVersion)
                because("Pin stdlib/test to Kotlin plugin version $kotlinVersion — avoids KGP ABI mismatch")
            }
        }
    }
}

// Task to clean root build directory
tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}

// The platform dependency boundary guard (issue #31). It fails when an Apple or Kotlin/Native
// dependency leaks into the supported Android + JVM artifacts, and it carries its own negative
// and positive regression fixtures so it cannot silently stop checking anything.
apply(from = rootProject.file("gradle/verify-platform-boundary.gradle.kts"))

// The Robolectric runtime jars. Robolectric downloads them itself at test time,
// straight from Maven Central, without a retry: a hundred megabyte artifact
// that several CI jobs pull at the same time comes back as HTTP 429 and takes
// every Robolectric test of the job down with it. The script resolves the same
// jars through Gradle - cached, retried and mirrored - and publishes them into
// the local Maven repository, where Robolectric picks them up instead of
// downloading them. It carries the details.
apply(from = rootProject.file("gradle/robolectric-sdks.gradle.kts"))

// A single entry point for CI and for local verification: the guard plus its regression test.
tasks.register("verifySupportedPlatforms") {
    group = "verification"
    description = "Verify that the supported artifacts carry no Apple or Kotlin/Native dependency."
    dependsOn("verifyPlatformBoundary", "verifyPlatformBoundarySelfTest")
}

// The manifest-merge guard of the exact-alarm recovery path (issue #82).
//
// The library declares the receiver that restores the persisted exact alarms when the user
// grants (or revokes) the SCHEDULE_EXACT_ALARM permission. A library manifest IS merged into
// the manifest of the consumer — but "is merged" is exactly the kind of assumption that has to
// be verified, not believed: a renamed package, a consumer that declares a receiver with the
// same name (the merger rule makes the app's own declaration win) or a change of the manifest
// tooling can all break the recovery silently.
//
// This task builds the merged manifest of the sample app (a real consumer of the library)
// and asserts that the recovery receivers survived the merge, with the attributes the
// recovery depends on.
//
// The receivers are compared by their FULL component name: a receiver that merely has the
// same simple name in another package is a different component and does not restore the
// persisted alarms. A name that the manifest writes relative to the package of the app
// (`.Receiver` or `Receiver`) is resolved against that package before the comparison.
val exactAlarmPermissionReceiverName =
    "dev.brewkits.kmpworkmanager.background.data.ExactAlarmPermissionReceiver"
val defaultAlarmReceiverName =
    "dev.brewkits.kmpworkmanager.background.data.DefaultAlarmReceiver"
val exactAlarmPermissionChangedAction =
    "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"

/**
 * Resolves the name of a component of a manifest against the package of the app.
 *
 * A manifest may name a component relative to the package of the app (`.Receiver` or
 * `Receiver`); the merger writes the resolved name. The comparison has to use the resolved
 * name — the simple name alone would accept a receiver of another package.
 */
fun resolveAndroidComponentName(appPackage: String, name: String): String = when {
    name.startsWith(".") -> appPackage + name
    !name.contains(".") -> "$appPackage.$name"
    else -> name
}

/**
 * Checks a merged manifest for the receivers of the exact-alarm recovery path.
 *
 * @return the problems of the manifest — an empty list means the recovery path is intact.
 */
fun exactAlarmRecoveryProblems(manifestFile: java.io.File): List<String> {
    val document = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(manifestFile)
    val appPackage = document.documentElement.getAttribute("package")
    val receivers = document.getElementsByTagName("receiver")

    fun receiver(fullName: String): org.w3c.dom.Element? {
        for (i in 0 until receivers.length) {
            val element = receivers.item(i) as org.w3c.dom.Element
            val attribute = element.getAttribute("android:name")
            if (resolveAndroidComponentName(appPackage, attribute) == fullName) {
                return element
            }
        }
        return null
    }

    fun actionsOf(element: org.w3c.dom.Element): List<String> {
        val actions = element.getElementsByTagName("action")
        return (0 until actions.length).map {
            (actions.item(it) as org.w3c.dom.Element).getAttribute("android:name")
        }
    }

    val problems = mutableListOf<String>()

    val permissionReceiver = receiver(exactAlarmPermissionReceiverName)
    if (permissionReceiver == null) {
        problems.add(
            "The merged manifest of the consumer app does not contain the ExactAlarmPermissionReceiver " +
                "($exactAlarmPermissionReceiverName) — the exact alarms would not be restored after the " +
                "user grants SCHEDULE_EXACT_ALARM. A consumer that declares a receiver with the same name " +
                "overrides the library's one."
        )
    } else {
        if (permissionReceiver.getAttribute("android:exported") != "false") {
            problems.add(
                "The ExactAlarmPermissionReceiver must not be exported: the broadcast comes from the system."
            )
        }
        if (!actionsOf(permissionReceiver).contains(exactAlarmPermissionChangedAction)) {
            problems.add("The ExactAlarmPermissionReceiver does not listen to the permission-changed broadcast.")
        }
    }

    if (receiver(defaultAlarmReceiverName) == null) {
        problems.add("The merged manifest of the consumer app does not contain the DefaultAlarmReceiver.")
    }

    return problems
}

tasks.register("verifyExactAlarmRecoveryManifest") {
    group = "verification"
    description = "Verify that the merged manifest of a consumer app carries the exact-alarm recovery receivers."
    dependsOn(":composeApp:processDebugMainManifest")
    doLast {
        // The merged manifest of the DEBUG variant of the sample app. The variant is
        // pinned: a fileTree over the whole directory would pick an arbitrary file, and the
        // check would then verify a manifest that nobody ships.
        val merged = fileTree("composeApp/build/intermediates/merged_manifest") {
            include("debug/**/AndroidManifest.xml")
        }.files
        check(merged.size == 1) {
            "Expected exactly one merged debug manifest of the sample app, found ${merged.size}: $merged"
        }

        val problems = exactAlarmRecoveryProblems(merged.single())
        check(problems.isEmpty()) { problems.joinToString("\n") }

        // The negative self-check: a receiver with the same SIMPLE name in another package
        // is a different component. The check above must not accept it — otherwise it would
        // pass for a consumer whose recovery receiver is missing.
        val foreign = file("build/tmp/verifyExactAlarmRecoveryManifest/foreign-receiver.xml")
        foreign.parentFile.mkdirs()
        foreign.writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="dev.brewkits.kmpworkmanager.sample">
                <application>
                    <receiver
                        android:name="com.example.ExactAlarmPermissionReceiver"
                        android:exported="false">
                        <intent-filter>
                            <action android:name="$exactAlarmPermissionChangedAction" />
                        </intent-filter>
                    </receiver>
                    <receiver
                        android:name="com.example.DefaultAlarmReceiver"
                        android:exported="false" />
                </application>
            </manifest>
            """.trimIndent()
        )
        val foreignProblems = exactAlarmRecoveryProblems(foreign)
        check(foreignProblems.isNotEmpty()) {
            "The manifest guard accepted a receiver of another package as the receiver of the library — " +
                "the check has to compare the full component name."
        }

        logger.lifecycle("Exact-alarm recovery receivers are present in the merged consumer manifest.")
    }
}

// Point git at the committed .githooks/ directory so the commit-msg guard
// (rejects accidental Claude/Anthropic attribution) survives a fresh clone.
// The hook file is versioned; this task re-points core.hooksPath after clone.
val installGitHooks by tasks.registering(Exec::class) {
    group = "git hooks"
    description = "Set git core.hooksPath to the committed .githooks directory."
    onlyIf { rootProject.file(".git").exists() }
    commandLine("git", "config", "core.hooksPath", ".githooks")
}

// Wire hook installation into every module's build/check so the first
// `./gradlew build` on a fresh clone activates the hooks automatically.
subprojects {
    afterEvaluate {
        tasks.matching { it.name == "build" || it.name == "check" }
            .configureEach { dependsOn(installGitHooks) }
    }
}

// Wipes the Maven staging dir so a new bundle can never accidentally pick up
// artifacts from a previous run (e.g. the older version's `.module` files when
// you bump from 2.4.3 → 2.5.0 in the same workspace). Must run BEFORE the
// per-module `publishAllPublicationsToMavenCentralLocalRepository` tasks.
val cleanMavenStaging by tasks.registering(Delete::class) {
    group = "publishing"
    description = "Delete build/maven-central-staging and build/distributions before bundling."
    delete(layout.buildDirectory.dir("maven-central-staging"))
    delete(layout.buildDirectory.dir("distributions"))
}

// Force each module's publish task to run AFTER the clean. Without this Gradle
// is free to schedule the publish before the clean wipes the staging dir,
// which would zero out the freshly-published artifacts.
//
// The constraint has to sit on the concrete AbstractPublishToMaven tasks, not on the
// `publishAllPublicationsToMavenCentralLocalRepository` aggregate: that aggregate carries no
// actions, and `mustRunAfter` on a lifecycle task does not propagate to the tasks it depends
// on. With the constraint on the aggregate only, kmpworker-ksp (JVM-only, so it compiles in
// about a second) published before `cleanMavenStaging` ran and was deleted from the bundle —
// the four KMP modules merely happened to finish after the clean because their compilation is
// slow. Nothing failed; the artifact was silently missing from the ZIP.
subprojects {
    tasks.withType<org.gradle.api.publish.maven.tasks.AbstractPublishToMaven>()
        .configureEach { mustRunAfter(cleanMavenStaging) }
}

// Guard the bundle's completeness. This cannot live inside `generateFullMavenZip`: when the
// staging directory is absent Gradle skips that task as NO-SOURCE, so a `doFirst` check never
// runs and the build is green having produced no ZIP at all. A separate task with no declared
// inputs always executes, which is the point.
//
// The failure it catches shipped once: the ordering constraint sat on each module's
// `publishAllPublicationsToMavenCentralLocalRepository` aggregate, which has no actions, so it
// did not propagate to the real publish tasks. kmpworker-ksp is JVM-only and published about a
// second in, before `cleanMavenStaging` deleted the directory underneath it. Exit code 0, one
// module short.
val expectedMavenArtifacts = listOf(
    "kmpworkmanager-core",
    "kmpworkmanager-core-jvm",
    "kmpworkmanager-jvm",
    "kmpworkmanager-jvm-jvm",
    "kmpworkmanager-jvm-durable",
    "kmpworkmanager-room-durable",
    "kmpworkmanager-room-durable-android",
    "kmpworkmanager-room-durable-jvm",
    "kmpworkmanager",
    "kmpworkmanager-android",
    "kmpworkmanager-http",
    "kmpworkmanager-http-android",
    "kmpworkmanager-http-jvm",
    "kmpworker-annotations",
    "kmpworker-annotations-android",
    "kmpworker-annotations-jvm",
    "kmpworker-ksp",
    "kmpworker-testing",
    "kmpworker-testing-android",
    "kmpworker-testing-jvm",
    "kmpworkmanager-koin",
    "kmpworkmanager-koin-android",
    "kmpworkmanager-koin-jvm",
    "kmpworkmanager-testing",
)

// Inspect both Maven coordinates because the root multiplatform publication
// redirects JVM consumers to the JVM artifact through Gradle module metadata.
val verifyCorePublication by tasks.registering {
    group = "publishing"
    description = "Verify the staged Core publication's coordinates, variants and dependencies."
    dependsOn(":kmpworker-core:publishAllPublicationsToMavenCentralLocalRepository")
    val versionName = (rootProject.findProperty("VERSION_NAME") as? String)
        ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"
    val staging = layout.buildDirectory.dir("maven-central-staging/dev/brewkits")
    doLast {
        fun portableDependency(group: String, name: String): Boolean =
            when (group) {
                "org.jetbrains.kotlin" -> name in setOf("kotlin-stdlib", "kotlin-stdlib-common")
                "org.jetbrains.kotlinx" -> name.removeSuffix("-jvm") in setOf(
                    "kotlinx-coroutines-core", "kotlinx-serialization-json",
                    "kotlinx-serialization-core", "atomicfu",
                    // The calendar recurrence contract is part of Core's public API, so the
                    // platform-neutral date and time library travels with it.
                    "kotlinx-datetime"
                )
                // Kermit is the logging engine behind the dev.brewkits Logger facade. It is a
                // pure-Kotlin, platform-neutral artifact without transitive dependencies, so it
                // does not weaken the point of this allowlist: Core must not drag in a platform
                // SDK. The writer that reaches Logcat lives in the host artifact, not here.
                "co.touchlab" -> name.removeSuffix("-jvm") in setOf("kermit")
                // Okio is the cross-platform file I/O library behind Core's public
                // `platformFileSystem` accessor. It is platform-neutral
                // (JVM/Android/Native), so it does not weaken the point of this allowlist:
                // Core must not drag in a platform SDK.
                "com.squareup.okio" -> name.removeSuffix("-jvm") in setOf("okio")
                else -> false
            }
        val artifacts = listOf("kmpworkmanager-core", "kmpworkmanager-core-jvm")
        val modules = artifacts.map { artifact ->
            val directory = staging.get().dir("$artifact/$versionName").asFile
            val base = "$artifact-$versionName"
            val xml = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                .newDocumentBuilder().parse(directory.resolve("$base.pom"))
            val root = xml.documentElement
            check(root.getElementsByTagName("artifactId").item(0).textContent == artifact)
            check(root.getElementsByTagName("groupId").item(0).textContent == "dev.brewkits")
            check(root.getElementsByTagName("version").item(0).textContent == versionName)
            val deps = root.getElementsByTagName("dependency")
            for (index in 0 until deps.length) {
                val dep = deps.item(index) as org.w3c.dom.Element
                val group = dep.getElementsByTagName("groupId").item(0).textContent
                val name = dep.getElementsByTagName("artifactId").item(0).textContent
                check(portableDependency(group, name) || (group == "dev.brewkits" && name in artifacts)) {
                    "Unexpected Core POM dependency $group:$name"
                }
            }
            check(directory.resolve("$base-sources.jar").isFile) { "Missing Core sources for $artifact" }
            val metadata = groovy.json.JsonSlurper().parse(directory.resolve("$base.module")) as Map<*, *>
            val component = metadata["component"] as Map<*, *>
            check(component["group"] == "dev.brewkits" && component["module"] == artifacts.first() &&
                component["version"] == versionName) { "Invalid Core component in $artifact" }
            val variants = (metadata["variants"] as List<*>).map { it as Map<*, *> }
            variants.forEach { variant ->
                val attributes = variant["attributes"] as Map<*, *>
                check(attributes["org.jetbrains.kotlin.platform.type"] in setOf(null, "common", "jvm"))
                (variant["dependencies"] as? List<*>)?.forEach { entry ->
                    val dep = entry as Map<*, *>
                    check(portableDependency(dep["group"].toString(), dep["module"].toString())) {
                        "Unexpected Core module dependency ${dep["group"]}:${dep["module"]}"
                    }
                }
                (variant["available-at"] as? Map<*, *>)?.let { target ->
                    check(target["group"] == "dev.brewkits" && target["module"] in artifacts &&
                        target["version"] == versionName)
                }
            }
            variants
        }
        check(modules.first().any { (it["available-at"] as? Map<*, *>)?.get("module") == artifacts.last() })
        check(modules.last().any { (it["attributes"] as Map<*, *>)["org.jetbrains.kotlin.platform.type"] == "jvm" })
    }
}

tasks.register("verifyAndroidFacadePublication") {
    group = "publishing"
    description = "Verify the published Android facade and its public Core dependency."
    dependsOn(":kmpworker:verifyAndroidFacadePublication")
}

// The JVM backend is a separate artifact on purpose: it must build and run on a plain JVM,
// without an Android SDK and without Apple tooling, and it must depend on the published Core
// contract and nothing else. This task checks the second half of that promise against the
// staged publication instead of against the build script, because the build script is exactly
// the thing that could drift.
// ── The JVM backend publication ─────────────────────────────────────────────────
//
// Kotlin Multiplatform publishes this module twice:
//
//   dev.brewkits:kmpworkmanager-jvm      the root publication (multiplatform metadata)
//   dev.brewkits:kmpworkmanager-jvm-jvm  the JVM variant a JVM consumer resolves
//
// The two artifacts name themselves in different places, and a check that assumes
// otherwise either fails on a healthy publication or passes on a broken one:
//
//   - the root publication names itself in the component block of its Gradle metadata
//     and sends a JVM consumer to the JVM artifact through available-at;
//   - the JVM publication metadata is a redirect back to the root module, so its
//     component block names the ROOT module - the JVM artifact names itself in its
//     POM and in the staged file names.
//
// The verification below therefore derives the expectation per artifact instead of
// reusing one artifact coordinates for both.
//
// The checks live in a function so that the self-test can run the very same code
// against a deliberately corrupted copy of the staging directory. A check that only
// ever sees a healthy publication cannot prove that it would reject a broken one.
private fun verifyJvmBackendArtifacts(staging: File, versionName: String) {
    data class Publication(
        val artifact: String,
        val coreDependency: String,
        /** The module the component block of the Gradle metadata names. */
        val componentModule: String,
        /** The module the component block redirects to, if any. */
        val redirect: String?
    )

    val publications = listOf(
        Publication(
            artifact = "kmpworkmanager-jvm",
            coreDependency = "kmpworkmanager-core",
            componentModule = "kmpworkmanager-jvm",
            redirect = null
        ),
        Publication(
            artifact = "kmpworkmanager-jvm-jvm",
            coreDependency = "kmpworkmanager-core-jvm",
            // Kotlin Multiplatform writes the target publication metadata as a redirect to
            // the root module, so the component block names the root module here.
            componentModule = "kmpworkmanager-jvm",
            redirect = "kmpworkmanager-jvm"
        )
    )

    publications.forEach { publication ->
        val directory = File(staging, publication.artifact + "/" + versionName)
        check(directory.isDirectory) { "Missing staged publication for " + publication.artifact }
        val base = publication.artifact + "-" + versionName

        // ── The POM: this is where the artifact names itself ──────────────────────
        val pom = File(directory, base + ".pom")
        check(pom.isFile) { "Missing POM for " + publication.artifact }
        val xml = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            .newDocumentBuilder().parse(pom)
        val root = xml.documentElement
        check(root.getElementsByTagName("groupId").item(0).textContent == "dev.brewkits") {
            "Wrong groupId in the POM of " + publication.artifact
        }
        check(root.getElementsByTagName("artifactId").item(0).textContent == publication.artifact) {
            "Wrong artifactId in the POM of " + publication.artifact
        }
        check(root.getElementsByTagName("version").item(0).textContent == versionName) {
            "Wrong version in the POM of " + publication.artifact
        }
        val deps = root.getElementsByTagName("dependency")
        val declared = (0 until deps.length).map { index ->
            val dep = deps.item(index) as org.w3c.dom.Element
            dep.getElementsByTagName("groupId").item(0).textContent to
                dep.getElementsByTagName("artifactId").item(0).textContent
        }
        // The Kotlin standard library is the language runtime, not a backend dependency.
        // Anything else - the Android facade, AndroidX, Ktor - would mean this is not the
        // plain JVM artifact it claims to be.
        val allowed = setOf(
            "dev.brewkits" to publication.coreDependency,
            "org.jetbrains.kotlin" to "kotlin-stdlib"
        )
        check(declared.contains("dev.brewkits" to publication.coreDependency)) {
            publication.artifact + " must depend on " + publication.coreDependency + ", found " + declared
        }
        check(declared.all { it in allowed }) {
            publication.artifact + " must depend on " + publication.coreDependency + " and the Kotlin " +
                "standard library only - no Android facade, AndroidX or Ktor - found " + declared
        }
        check(File(directory, base + "-sources.jar").isFile) {
            "Missing sources JAR for " + publication.artifact
        }
        check(File(directory, base + "-javadoc.jar").isFile) {
            "Missing javadoc JAR for " + publication.artifact
        }

        // ── The Gradle module metadata: the variant resolution ────────────────────
        val metadataFile = File(directory, base + ".module")
        check(metadataFile.isFile) { "Missing module metadata for " + publication.artifact }
        val metadata = groovy.json.JsonSlurper().parse(metadataFile) as Map<*, *>
        val component = metadata["component"] as Map<*, *>
        check(component["group"] == "dev.brewkits") {
            "Wrong group in the module metadata of " + publication.artifact
        }
        check(component["module"] == publication.componentModule) {
            "The module metadata of " + publication.artifact + " must name " +
                publication.componentModule + ", found " + component["module"]
        }
        check(component["version"] == versionName) {
            "Wrong version in the module metadata of " + publication.artifact
        }
        val redirect = component["url"]?.toString()
        if (publication.redirect == null) {
            check(redirect == null) {
                "The root publication must not redirect to another module, found " + redirect
            }
        } else {
            check(redirect != null && redirect.endsWith(publication.redirect + "-" + versionName + ".module")) {
                "The JVM publication must redirect to " + publication.redirect + ", found " + redirect
            }
        }
        val variants = (metadata["variants"] as List<*>).map { it as Map<*, *> }
        val jvmVariants = variants.filter {
            (it["attributes"] as Map<*, *>)["org.jetbrains.kotlin.platform.type"] == "jvm"
        }
        check(jvmVariants.isNotEmpty()) {
            "The publication of " + publication.artifact + " has no JVM variant"
        }
        jvmVariants.forEach { variant ->
            // No foreign dependency may sneak in through the metadata either.
            (variant["dependencies"] as? List<*>)?.forEach { entry ->
                val dep = entry as Map<*, *>
                check(
                    (dep["group"].toString() == "dev.brewkits" &&
                        dep["module"].toString() == "kmpworkmanager-core") ||
                        (dep["group"].toString() == "org.jetbrains.kotlin" &&
                            dep["module"].toString() == "kotlin-stdlib")
                ) {
                    "Unexpected dependency " + dep["group"] + ":" + dep["module"] +
                        " in the module metadata of " + publication.artifact
                }
            }
            // A JVM consumer of the root publication must land on the JVM artifact.
            val availableAt = variant["available-at"] as? Map<*, *>
            if (publication.redirect == null) {
                check(availableAt != null) {
                    "The JVM variant of " + publication.artifact +
                        " must point a JVM consumer at the JVM artifact"
                }
                check(
                    availableAt["group"] == "dev.brewkits" &&
                        availableAt["module"] == "kmpworkmanager-jvm-jvm" &&
                        availableAt["version"] == versionName
                ) {
                    "The JVM variant of " + publication.artifact +
                        " must point at kmpworkmanager-jvm-jvm, found " + availableAt
                }
            } else {
                check(availableAt == null) {
                    "The JVM publication must not redirect further, found " + availableAt
                }
            }
            // The files the variant promises must exist.
            (variant["files"] as? List<*>)?.forEach { entry ->
                val file = entry as Map<*, *>
                check(File(directory, file["url"].toString()).isFile) {
                    "The module metadata of " + publication.artifact +
                        " promises the missing file " + file["url"]
                }
            }
        }
    }
}

val verifyJvmBackendPublicationSelfTest by tasks.registering {
    group = "verification"
    description = "Prove that the JVM backend publication check rejects a broken publication."
    dependsOn(":kmpworker-jvm:publishAllPublicationsToMavenCentralLocalRepository")
    val versionName = (rootProject.findProperty("VERSION_NAME") as? String)
        ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"
    val staging = layout.buildDirectory.dir("maven-central-staging/dev/brewkits")
    val scratch = layout.buildDirectory.dir("maven-central-staging-selftest")

    doLast {
        val pristine = staging.get().asFile
        // The healthy publication must pass.
        verifyJvmBackendArtifacts(pristine, versionName)

        fun copyDirectory(source: File, target: File) {
            source.walkTopDown().forEach { file ->
                val destination = File(target, file.relativeTo(source).path)
                if (file.isDirectory) {
                    destination.mkdirs()
                } else {
                    destination.parentFile.mkdirs()
                    file.copyTo(destination, overwrite = true)
                }
            }
        }

        /**
         * A scenario: a corruption of the staged publication and the message the check
         * must answer with. The check has to reject the corrupted copy - a check that
         * accepts it proves nothing.
         */
        data class Scenario(
            val name: String,
            val corrupt: (File) -> Unit,
            val expectedMessage: String
        )

        val scenarios = listOf(
            Scenario(
                name = "the JVM artifact publishes under a wrong artifactId",
                corrupt = { root ->
                    val pom = File(
                        root,
                        "kmpworkmanager-jvm-jvm/" + versionName +
                            "/kmpworkmanager-jvm-jvm-" + versionName + ".pom"
                    )
                    pom.writeText(
                        pom.readText().replace(
                            "<artifactId>kmpworkmanager-jvm-jvm</artifactId>",
                            "<artifactId>kmpworkmanager-jvm-typo</artifactId>"
                        )
                    )
                },
                expectedMessage = "Wrong artifactId in the POM of kmpworkmanager-jvm-jvm"
            ),
            Scenario(
                name = "the root artifact publishes under a wrong version",
                corrupt = { root ->
                    val pom = File(
                        root,
                        "kmpworkmanager-jvm/" + versionName +
                            "/kmpworkmanager-jvm-" + versionName + ".pom"
                    )
                    pom.writeText(
                        pom.readText().replace(
                            "<version>" + versionName + "</version>",
                            "<version>0.0.0-TYPO</version>"
                        )
                    )
                },
                expectedMessage = "Wrong version in the POM of kmpworkmanager-jvm"
            ),
            Scenario(
                name = "the JVM artifact pulls in a foreign dependency",
                corrupt = { root ->
                    val pom = File(
                        root,
                        "kmpworkmanager-jvm/" + versionName +
                            "/kmpworkmanager-jvm-" + versionName + ".pom"
                    )
                    pom.writeText(
                        pom.readText().replace(
                            "</dependencies>",
                            "    <dependency>\n" +
                                "      <groupId>androidx.work</groupId>\n" +
                                "      <artifactId>work-runtime</artifactId>\n" +
                                "      <version>2.9.0</version>\n" +
                                "      <scope>compile</scope>\n" +
                                "    </dependency>\n" +
                                "  </dependencies>"
                        )
                    )
                },
                expectedMessage = "no Android facade, AndroidX or Ktor"
            ),
            Scenario(
                name = "the JVM artifact redirects to the wrong module",
                corrupt = { root ->
                    val module = File(
                        root,
                        "kmpworkmanager-jvm-jvm/" + versionName +
                            "/kmpworkmanager-jvm-jvm-" + versionName + ".module"
                    )
                    module.writeText(
                        module.readText().replace(
                            "\"url\": \"../../kmpworkmanager-jvm/" + versionName +
                                "/kmpworkmanager-jvm-" + versionName + ".module\"",
                            "\"url\": \"../../kmpworkmanager-core/" + versionName +
                                "/kmpworkmanager-core-" + versionName + ".module\""
                        )
                    )
                },
                expectedMessage = "The JVM publication must redirect to kmpworkmanager-jvm"
            ),
            Scenario(
                name = "the root publication sends a JVM consumer to the wrong artifact",
                corrupt = { root ->
                    val module = File(
                        root,
                        "kmpworkmanager-jvm/" + versionName +
                            "/kmpworkmanager-jvm-" + versionName + ".module"
                    )
                    module.writeText(
                        module.readText().replace(
                            "\"module\": \"kmpworkmanager-jvm-jvm\"",
                            "\"module\": \"kmpworkmanager-jvm-typo\""
                        )
                    )
                },
                expectedMessage = "must point at kmpworkmanager-jvm-jvm"
            ),
            Scenario(
                name = "the module metadata of the JVM artifact carries the wrong version",
                corrupt = { root ->
                    val module = File(
                        root,
                        "kmpworkmanager-jvm-jvm/" + versionName +
                            "/kmpworkmanager-jvm-jvm-" + versionName + ".module"
                    )
                    @Suppress("UNCHECKED_CAST")
                    val metadata =
                        groovy.json.JsonSlurper().parse(module) as MutableMap<String, Any?>
                    @Suppress("UNCHECKED_CAST")
                    val component = metadata["component"] as MutableMap<String, Any?>
                    component["version"] = "0.0.0-TYPO"
                    module.writeText(groovy.json.JsonOutput.toJson(metadata))
                },
                expectedMessage = "Wrong version in the module metadata of kmpworkmanager-jvm-jvm"
            ),
            Scenario(
                name = "the JVM variant of the module metadata pulls in a foreign dependency",
                corrupt = { root ->
                    val module = File(
                        root,
                        "kmpworkmanager-jvm/" + versionName +
                            "/kmpworkmanager-jvm-" + versionName + ".module"
                    )
                    @Suppress("UNCHECKED_CAST")
                    val metadata =
                        groovy.json.JsonSlurper().parse(module) as MutableMap<String, Any?>
                    @Suppress("UNCHECKED_CAST")
                    val variants = metadata["variants"] as MutableList<Any?>
                    val jvmVariant = variants.first { variant ->
                        @Suppress("UNCHECKED_CAST")
                        val attributes = variant as Map<String, Any?>
                        @Suppress("UNCHECKED_CAST")
                        val variantAttributes = attributes["attributes"] as Map<String, Any?>
                        variantAttributes[
                            "org.jetbrains.kotlin.platform.type"
                        ] == "jvm"
                    }
                    @Suppress("UNCHECKED_CAST")
                    val jvmVariantMap = jvmVariant as MutableMap<String, Any?>
                    @Suppress("UNCHECKED_CAST")
                    val dependencies = (jvmVariantMap["dependencies"] as? MutableList<Any?>)
                        ?: mutableListOf<Any?>().also { jvmVariantMap["dependencies"] = it }
                    dependencies.add(
                        mapOf(
                            "group" to "androidx.work",
                            "module" to "work-runtime",
                            "version" to mapOf("requires" to "2.9.0")
                        )
                    )
                    module.writeText(groovy.json.JsonOutput.toJson(metadata))
                },
                expectedMessage = "Unexpected dependency androidx.work:work-runtime"
            )
        )

        scenarios.forEach { scenario ->
            val corrupted = File(scratch.get().asFile, scenario.name.replace(" ", "-"))
            corrupted.deleteRecursively()
            copyDirectory(pristine, corrupted)
            scenario.corrupt(corrupted)
            val failure = try {
                verifyJvmBackendArtifacts(corrupted, versionName)
                null
            } catch (failure: IllegalStateException) {
                failure
            }
            check(failure != null) {
                "The publication check accepted a broken publication: " + scenario.name
            }
            check(failure!!.message!!.contains(scenario.expectedMessage)) {
                "The publication check rejected " + scenario.name +
                    " for the wrong reason: " + failure.message
            }
            logger.lifecycle("Rejected as expected: " + scenario.name)
        }
    }
}

val verifyJvmBackendPublication by tasks.registering {
    group = "publishing"
    description = "Verify the staged JVM backend publication coordinates and dependencies."
    dependsOn(":kmpworker-jvm:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(verifyJvmBackendPublicationSelfTest)
    val versionName = (rootProject.findProperty("VERSION_NAME") as? String)
        ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"
    val staging = layout.buildDirectory.dir("maven-central-staging/dev/brewkits")
    doLast {
        verifyJvmBackendArtifacts(staging.get().asFile, versionName)
    }
}

// The isolated consumer check for the JVM backend (issue 62).
//
// The publication checks above look at the staged *files*. This task proves what an
// independent consumer actually gets: a separate Gradle build that declares
// `dev.brewkits:kmpworkmanager-jvm:<VERSION_NAME>` as an ordinary external dependency,
// resolves it from the staging repository, selects the JVM variant through the module
// metadata and compiles against the public API with Core resolved transitively.
//
// The fixture is a build of its own (`samples/jvm-backend`): it never sees a `project(...)`
// dependency, a composite build or an unpublished project output, and it needs neither the
// Android SDK nor Apple tooling.
val verifyJvmBackendConsumer by tasks.registering(GradleBuild::class) {
    group = "publishing"
    description = "Compile and run an isolated consumer against the staged JVM backend."

    dependsOn(":kmpworker-core:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-jvm:publishAllPublicationsToMavenCentralLocalRepository")

    val versionName = (rootProject.findProperty("VERSION_NAME") as? String)
        ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"
    val stagingDir = layout.buildDirectory.dir("maven-central-staging")

    dir = layout.projectDirectory.dir("samples/jvm-backend").asFile
    tasks = listOf("clean", "test", "verifyPublishedJvmVariant")
    startParameter.projectProperties = startParameter.projectProperties + mapOf(
        "backendVersion" to versionName,
        "backendRepository" to stagingDir.get().asFile.absolutePath
    )
}

// The Koin integration is optional, and optional has to mean optional: Koin may appear in
// the publication of the integration artifact and in nothing else. Core, the Android facade
// and the JVM backend must stay usable by an application that has no DI container at all.
val koinArtifacts = setOf("kmpworkmanager-koin", "kmpworkmanager-koin-jvm", "kmpworkmanager-koin-android")
val stagedPublicationProjects = listOf(
    ":kmpworker-core", ":kmpworker", ":kmpworker-jvm", ":kmpworker-http", ":kmpworker-annotations",
    ":kmpworker-ksp", ":kmpworker-testing", ":kmpworker-testing-android", ":kmpworker-koin",
    ":kmpworker-jvm-durable", ":kmpworker-room-durable"
)
val koinVerificationVersion = (rootProject.findProperty("VERSION_NAME") as? String)
    ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"
val koinVerificationStaging = layout.buildDirectory.dir("maven-central-staging/dev/brewkits")

// Remove the files the verifier requires before the existing publishers run. A publisher
// that stops producing module metadata must fail verification even with a warm staging tree.
val cleanKoinVerificationMetadata by tasks.registering(Delete::class) {
    delete(koinVerificationStaging.map { repository ->
        expectedMavenArtifacts.flatMap { artifact ->
            listOf("pom", "module").map { extension ->
                repository.file("$artifact/$koinVerificationVersion/$artifact-$koinVerificationVersion.$extension")
            }
        }
    })
}

subprojects {
    tasks.withType<org.gradle.api.publish.maven.tasks.AbstractPublishToMaven>()
        .configureEach { mustRunAfter(cleanKoinVerificationMetadata) }
}

fun verifyKoinArtifacts(repository: File, versionName: String) {
    val koinCore = "io.insert-koin" to "koin-core"
    fun leaksKoin(dependency: Pair<String, String>): Boolean =
        dependency.first == koinCore.first || (dependency.first == "dev.brewkits" && dependency.second in koinArtifacts)

    fun checkIsolation(location: String, dependencies: List<Pair<String, String>>) {
        check(dependencies.none(::leaksKoin)) { "Koin leaked into $location: $dependencies" }
    }

    expectedMavenArtifacts.forEach { artifact ->
        val base = File(repository, "$artifact/$versionName/$artifact-$versionName")
        val pom = File(base.path + ".pom")
        val metadata = File(base.path + ".module")
        check(pom.isFile) { "Missing POM for $artifact at $pom" }
        check(metadata.isFile) { "Missing Gradle module metadata for $artifact at $metadata" }
        val xml = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pom)
        val root = xml.documentElement
        check(root.getElementsByTagName("groupId").item(0).textContent == "dev.brewkits") {
            "Wrong groupId in the POM of $artifact"
        }
        check(root.getElementsByTagName("artifactId").item(0).textContent == artifact) {
            "Wrong artifactId in the POM of $artifact"
        }
        val deps = root.getElementsByTagName("dependency")
        val declared = (0 until deps.length).map { index ->
            val dep = deps.item(index) as org.w3c.dom.Element
            dep.getElementsByTagName("groupId").item(0).textContent to
                dep.getElementsByTagName("artifactId").item(0).textContent
        }
        val optional = artifact in koinArtifacts
        if (optional) {
            val koinCoreJvm = koinCore.first to "koin-core-jvm"
            check(koinCore in declared || koinCoreJvm in declared) {
                "The POM of $artifact must depend on Koin, found $declared"
            }
            check(declared.all { it.first in setOf(koinCore.first, "dev.brewkits", "org.jetbrains.kotlin") }) {
                "$artifact must depend on Koin, Core and the Kotlin runtime only, found $declared"
            }
        } else {
            checkIsolation(pom.name, declared)
        }

        val model = groovy.json.JsonSlurper().parse(metadata) as Map<*, *>
        val variants = model["variants"] as? List<*>
        check(!variants.isNullOrEmpty()) { "No published variants in $metadata" }
        var koinLibraries = 0
        for (entry in variants) {
            val variant = entry as Map<*, *>
            val location = "${metadata.name} variant ${variant["name"]}"
            fun coordinates(value: Any?): Pair<String, String> {
                val reference = value as Map<*, *>
                return reference["group"].toString() to reference["module"].toString()
            }
            val dependencies = (variant["dependencies"] as? List<*>).orEmpty().map(::coordinates)
            val constraints = (variant["dependencyConstraints"] as? List<*>).orEmpty().map(::coordinates)
            val redirect = variant["available-at"]?.let(::coordinates)
            if (!optional) {
                checkIsolation(location, dependencies + constraints + listOfNotNull(redirect))
            } else if (redirect != null) {
                check(redirect.first == "dev.brewkits" && redirect.second in koinArtifacts) {
                    "$location must redirect to a Koin integration artifact, found $redirect"
                }
            } else if ((variant["attributes"] as? Map<*, *>)?.get("org.gradle.category") == "library") {
                check(koinCore in dependencies) { "$location must depend on Koin, found $dependencies" }
                koinLibraries++
            }
        }
        check(!optional || koinLibraries > 0) { "No library variant in ${metadata.name} declares Koin" }
    }
}

val verifyKoinPublication by tasks.registering {
    group = "publishing"
    description = "Verify Koin isolation in the staged POMs and Gradle module metadata."
    dependsOn(cleanKoinVerificationMetadata)
    dependsOn(stagedPublicationProjects.map { "$it:publishAllPublicationsToMavenCentralLocalRepository" })
    doLast {
        verifyKoinArtifacts(koinVerificationStaging.get().asFile, koinVerificationVersion)
    }
}

val verifyKoinPublicationSelfTest by tasks.registering {
    group = "verification"
    description = "Exercise Koin publication verification on isolated metadata fixtures."
    dependsOn(verifyKoinPublication)
    val versionName = koinVerificationVersion

    doLast {
        val pristine = koinVerificationStaging.get().asFile
        verifyKoinArtifacts(pristine, versionName)
        logger.lifecycle("Accepted the healthy optional Koin publication")

        data class Scenario(val artifact: String, val message: String, val corrupt: (File) -> Unit)

        val scenarios = listOf(
            Scenario("kmpworkmanager-jvm-jvm", "Koin leaked") { metadata ->
                val model = groovy.json.JsonSlurper().parse(metadata) as Map<*, *>
                @Suppress("UNCHECKED_CAST")
                val variants = model["variants"] as List<MutableMap<String, Any?>>
                val runtime = variants.first { it["name"] == "jvmRuntimeElements-published" }
                val dependencies = runtime["dependencies"] as List<*>
                runtime["dependencies"] = dependencies + mapOf(
                    "group" to "io.insert-koin",
                    "module" to "koin-core",
                    "version" to mapOf("requires" to "4.0.0")
                )
                metadata.writeText(groovy.json.JsonOutput.toJson(model))
            },
            Scenario("kmpworkmanager-koin-android", "must depend on Koin") { metadata ->
                val model = groovy.json.JsonSlurper().parse(metadata) as Map<*, *>
                @Suppress("UNCHECKED_CAST")
                val variants = model["variants"] as List<MutableMap<String, Any?>>
                variants.forEach { variant ->
                    val dependencies = variant["dependencies"] as? List<*> ?: return@forEach
                    variant["dependencies"] = dependencies.filterNot { (it as Map<*, *>)["group"] == "io.insert-koin" }
                }
                metadata.writeText(groovy.json.JsonOutput.toJson(model))
            },
            Scenario("kmpworkmanager-core-jvm", "Missing Gradle module metadata") { metadata ->
                check(metadata.delete()) { "Could not prepare the missing metadata fixture" }
            }
        )
        val missed = mutableListOf<String>()
        scenarios.forEach { scenario ->
            val fixture = temporaryDir.resolve(scenario.artifact)
            fixture.deleteRecursively()
            pristine.walkTopDown().filter { it.isFile && it.extension in setOf("pom", "module") }
                .forEach { it.copyTo(File(fixture, it.relativeTo(pristine).path)) }
            scenario.corrupt(File(fixture, "${scenario.artifact}/$versionName/${scenario.artifact}-$versionName.module"))
            val failure = runCatching { verifyKoinArtifacts(fixture, versionName) }.exceptionOrNull()
            if (failure == null) {
                missed += scenario.artifact
                logger.lifecycle("Incorrectly accepted broken metadata for " + scenario.artifact)
            } else {
                check(failure is IllegalStateException && failure.message.orEmpty().contains(scenario.message)) {
                    "Rejected ${scenario.artifact} for the wrong reason: " + failure.message
                }
                logger.lifecycle("Rejected broken metadata for " + scenario.artifact + ": " + failure.message)
            }
        }
        check(missed.isEmpty()) { "Koin publication check accepted broken metadata: " + missed.joinToString() }
    }
}

// ── The durable JVM backend publication ─────────────────────────────────────────────────────
//
// The durable backend is a plain JVM artifact: one publication, one POM, one module metadata
// file. Two things have to be true about it, and both of them are checked against the staged
// publication - not against the build script, because the build script is exactly the thing
// that could drift:
//
//   - the scheduler engine is a **runtime** dependency and never a compile dependency: a
//     consumer that compiles against the artifact must not see a type of the engine;
//   - the artifact does not contain a single class of the engine: the engine is used, not
//     shaded.
private fun verifyDurableBackendArtifacts(staging: File, versionName: String) {
    val artifact = "kmpworkmanager-jvm-durable"
    val directory = File(staging, artifact + "/" + versionName)
    check(directory.isDirectory) { "Missing staged publication for " + artifact }
    val base = artifact + "-" + versionName

    val pom = File(directory, base + ".pom")
    check(pom.isFile) { "Missing POM for " + artifact }
    val xml = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        .newDocumentBuilder().parse(pom)
    val root = xml.documentElement
    check(root.getElementsByTagName("groupId").item(0).textContent == "dev.brewkits") {
        "Wrong groupId in the POM of " + artifact
    }
    check(root.getElementsByTagName("artifactId").item(0).textContent == artifact) {
        "Wrong artifactId in the POM of " + artifact
    }
    check(root.getElementsByTagName("version").item(0).textContent == versionName) {
        "Wrong version in the POM of " + artifact
    }
    val deps = root.getElementsByTagName("dependency")
    val declared = (0 until deps.length).map { index ->
        val dep = deps.item(index) as org.w3c.dom.Element
        Triple(
            dep.getElementsByTagName("groupId").item(0).textContent,
            dep.getElementsByTagName("artifactId").item(0).textContent,
            dep.getElementsByTagName("scope").item(0)?.textContent ?: "compile"
        )
    }
    // The JVM backend is published twice - the root publication and the JVM variant - and the
    // dependency of a project resolves to the variant a JVM consumer gets: either name is fine,
    // as long as it is the JVM backend and not the Android facade.
    check(declared.any { it.first == "dev.brewkits" && it.second.startsWith("kmpworkmanager-jvm") }) {
        artifact + " must depend on the JVM backend, found " + declared
    }
    check(declared.none { it.first == "dev.brewkits" && it.second == "kmpworkmanager" }) {
        artifact + " must not depend on the Android facade, found " + declared
    }
    // The durable JVM artifact delegates to the cross-platform Room Scheduler Engine and must
    // no longer carry db-scheduler/JDBC.
    check(declared.any { it.first == "dev.brewkits" && it.second.startsWith("kmpworkmanager-room-durable") }) {
        artifact + " must depend on the Room scheduler engine, found " + declared
    }
    check(declared.none { it.first == "com.github.kagkarlsson" }) {
        artifact + " must not depend on db-scheduler, found " + declared
    }
    check(File(directory, base + "-sources.jar").isFile) {
        "Missing sources JAR for " + artifact
    }
    check(File(directory, base + "-javadoc.jar").isFile) {
        "Missing javadoc JAR for " + artifact
    }

    // The artifact must not contain a class of the engine: the engine is used, not shaded.
    val jar = File(directory, base + ".jar")
    check(jar.isFile) { "Missing JAR for " + artifact }
    java.util.zip.ZipFile(jar).use { zip ->
        val forbidden = zip.entries().asSequence()
            .map { it.name }
            .filter { it.startsWith("com/github/kagkarlsson/") || it.startsWith("org/sqlite/") }
            .toList()
        check(forbidden.isEmpty()) {
            "The published artifact of " + artifact + " contains " + forbidden.size +
                " class(es) of db-scheduler/JDBC"
        }
    }
}

val verifyDurableBackendPublicationSelfTest by tasks.registering {
    group = "verification"
    description = "Prove that the durable backend publication check rejects a broken publication."
    dependsOn(":kmpworker-jvm-durable:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-room-durable:publishJvmPublicationToMavenCentralLocalRepository")
    dependsOn(":kmpworker-room-durable:publishKotlinMultiplatformPublicationToMavenCentralLocalRepository")
    val versionName = (rootProject.findProperty("VERSION_NAME") as? String)
        ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"
    val staging = layout.buildDirectory.dir("maven-central-staging/dev/brewkits")
    val scratch = layout.buildDirectory.dir("maven-central-staging-selftest-durable")

    doLast {
        val pristine = staging.get().asFile
        // The healthy publication must pass.
        verifyDurableBackendArtifacts(pristine, versionName)

        fun copyDirectory(source: File, target: File) {
            source.walkTopDown().forEach { file ->
                val destination = File(target, file.relativeTo(source).path)
                if (file.isDirectory) {
                    destination.mkdirs()
                } else {
                    destination.parentFile.mkdirs()
                    file.copyTo(destination, overwrite = true)
                }
            }
        }

        data class Scenario(
            val name: String,
            val corrupt: (File) -> Unit,
            val expectedMessage: String
        )

        val pomName = "kmpworkmanager-jvm-durable/" + versionName +
            "/kmpworkmanager-jvm-durable-" + versionName + ".pom"

        val scenarios = listOf(
            Scenario(
                name = "the durable artifact publishes under a wrong artifactId",
                corrupt = { root ->
                    val pom = File(root, pomName)
                    pom.writeText(
                        pom.readText().replace(
                            "<artifactId>kmpworkmanager-jvm-durable</artifactId>",
                            "<artifactId>kmpworkmanager-jvm-durable-typo</artifactId>"
                        )
                    )
                },
                expectedMessage = "Wrong artifactId in the POM of kmpworkmanager-jvm-durable"
            ),
            Scenario(
                name = "the durable artifact leaks db-scheduler",
                corrupt = { root ->
                    val pom = File(root, pomName)
                    pom.writeText(
                        pom.readText().replace(
                            "</dependencies>",
                            "    <dependency>\n" +
                                "      <groupId>com.github.kagkarlsson</groupId>\n" +
                                "      <artifactId>db-scheduler</artifactId>\n" +
                                "      <version>17.3.0</version>\n" +
                                "      <scope>runtime</scope>\n" +
                                "    </dependency>\n" +
                                "  </dependencies>"
                        )
                    )
                },
                expectedMessage = "must not depend on db-scheduler"
            ),
            Scenario(
                name = "the durable artifact loses the Room scheduler engine",
                corrupt = { root ->
                    val pom = File(root, pomName)
                    pom.writeText(
                        pom.readText().replace(
                            Regex("<dependency>\\s*<groupId>dev\\.brewkits</groupId>\\s*<artifactId>kmpworkmanager-room-durable[^<]*</artifactId>[\\s\\S]*?</dependency>"),
                            ""
                        )
                    )
                },
                expectedMessage = "must depend on the Room scheduler engine"
            )
        )

        scenarios.forEach { scenario ->
            val corrupted = File(scratch.get().asFile, scenario.name.replace(" ", "-"))
            corrupted.deleteRecursively()
            copyDirectory(pristine, corrupted)
            scenario.corrupt(corrupted)
            val failure = try {
                verifyDurableBackendArtifacts(corrupted, versionName)
                null
            } catch (failure: IllegalStateException) {
                failure
            }
            check(failure != null) {
                "The publication check accepted a broken publication: " + scenario.name
            }
            check(failure!!.message!!.contains(scenario.expectedMessage)) {
                "The publication check rejected " + scenario.name +
                    " for the wrong reason: " + failure.message
            }
            logger.lifecycle("Rejected as expected: " + scenario.name)
        }
    }
}

val verifyDurableBackendPublication by tasks.registering {
    group = "publishing"
    description = "Verify the staged durable JVM backend publication coordinates and dependencies."
    dependsOn(":kmpworker-jvm-durable:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-room-durable:publishJvmPublicationToMavenCentralLocalRepository")
    dependsOn(":kmpworker-room-durable:publishKotlinMultiplatformPublicationToMavenCentralLocalRepository")
    dependsOn(verifyDurableBackendPublicationSelfTest)
    val versionName = (rootProject.findProperty("VERSION_NAME") as? String)
        ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"
    val staging = layout.buildDirectory.dir("maven-central-staging/dev/brewkits")
    doLast {
        verifyDurableBackendArtifacts(staging.get().asFile, versionName)
    }
}

// Proves that the publication check rejects a broken publication. Without it the
// check is only ever exercised against a healthy staging directory, which is exactly
// the situation in which a check that looks right but checks nothing stays green.
tasks.register("testAndroidFacadePublicationVerification") {
    group = "verification"
    description = "Run the Android publication regression checks."
    dependsOn(":kmpworker:testAndroidFacadePublicationVerification")
}

val verifyMavenStaging by tasks.registering {
    group = "publishing"
    description = "Fail unless every published artifact is present in build/maven-central-staging."
    val stagingDir = layout.buildDirectory.dir("maven-central-staging")

    dependsOn(verifyCorePublication)
    dependsOn(verifyJvmBackendPublication)
    dependsOn(verifyJvmBackendConsumer)
    dependsOn(verifyKoinPublicationSelfTest)
    dependsOn(verifyDurableBackendPublication)
    dependsOn("testAndroidFacadePublicationVerification")

    outputs.upToDateWhen { false }

    doLast {
        val groupDir = java.io.File(stagingDir.get().asFile, "dev/brewkits")
        val versionName = (rootProject.findProperty("VERSION_NAME") as? String)
            ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"
        val missing = expectedMavenArtifacts.filterNot { java.io.File(groupDir, "$it/$versionName").isDirectory }
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Maven staging is missing ${missing.size} of ${expectedMavenArtifacts.size} " +
                    "artifact(s): ${missing.joinToString()}. Expected every module under " +
                    "${groupDir.absolutePath}. This usually means a publish task ran before " +
                    "cleanMavenStaging deleted the directory."
            )
        }
    }
}

// Task to generate a full Maven Central distribution ZIP
tasks.register<Zip>("generateFullMavenZip") {
    group = "publishing"
    description = "Generates a ZIP file containing all Maven artifacts and checksums for manual upload"

    val versionName = (rootProject.findProperty("VERSION_NAME") as? String) ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"
    val stagingDir = layout.buildDirectory.dir("maven-central-staging")
    archiveFileName.set("kmpworkmanager-maven-central-$versionName.zip")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))

    from(stagingDir)

    // Always start from an empty staging dir, then publish every module into it.
    // (Said "all 3 modules" while listing five — kmpworker-annotations, -ksp and -testing
    // were added underneath without the comment being updated.)
    dependsOn(cleanMavenStaging)
    dependsOn(verifyCorePublication)
    dependsOn(verifyJvmBackendPublication)
    dependsOn(verifyDurableBackendPublication)
    dependsOn(":kmpworker:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-jvm:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-jvm-durable:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-room-durable:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-http:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-annotations:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-ksp:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-testing:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-koin:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-testing-android:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(verifyMavenStaging)
    
    // Checksums are handled by each module or a global step
    doFirst {
        val stagingFile = stagingDir.get().asFile

        if (!stagingFile.exists()) return@doFirst

        var checksumCount = 0
        stagingFile.walk().forEach { file ->
            if (file.isFile && !file.name.endsWith(".md5") && !file.name.endsWith(".sha1")
                && !file.name.endsWith(".sha256") && !file.name.endsWith(".sha512")
                && !file.name.endsWith(".asc")
            ) {
                // Generate MD5
                val md5File = java.io.File(file.parentFile, "${file.name}.md5")
                if (!md5File.exists()) {
                    val md5 = java.security.MessageDigest.getInstance("MD5")
                        .digest(file.readBytes())
                        .joinToString("") { byte -> "%02x".format(byte) }
                    md5File.writeText(md5)
                    checksumCount++
                }

                // Generate SHA1
                val sha1File = java.io.File(file.parentFile, "${file.name}.sha1")
                if (!sha1File.exists()) {
                    val sha1 = java.security.MessageDigest.getInstance("SHA-1")
                        .digest(file.readBytes())
                        .joinToString("") { byte -> "%02x".format(byte) }
                    sha1File.writeText(sha1)
                    checksumCount++
                }

                // Generate SHA256
                val sha256File = java.io.File(file.parentFile, "${file.name}.sha256")
                if (!sha256File.exists()) {
                    val sha256 = java.security.MessageDigest.getInstance("SHA-256")
                        .digest(file.readBytes())
                        .joinToString("") { byte -> "%02x".format(byte) }
                    sha256File.writeText(sha256)
                    checksumCount++
                }

                // Generate SHA512
                val sha512File = java.io.File(file.parentFile, "${file.name}.sha512")
                if (!sha512File.exists()) {
                    val sha512 = java.security.MessageDigest.getInstance("SHA-512")
                        .digest(file.readBytes())
                        .joinToString("") { byte -> "%02x".format(byte) }
                    sha512File.writeText(sha512)
                    checksumCount++
                }
            }
        }
        logger.lifecycle("Generated $checksumCount checksum files. Full Maven ZIP generated at: ${archiveFile.get().asFile.absolutePath}")
    }
}
