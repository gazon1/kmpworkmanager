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
            // androidMain/iosMain). Listing every possible source dir here is harmless for
            // modules missing some of them (nonexistent dirs just contribute nothing).
            source.setFrom(
                "src/main/kotlin",
                "src/commonMain/kotlin",
                "src/jvmMain/kotlin",
                "src/androidMain/kotlin",
                "src/iosMain/kotlin"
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
    "kmpworkmanager",
    "kmpworkmanager-android",
    "kmpworkmanager-http",
    "kmpworkmanager-http-android",
    "kmpworker-annotations",
    "kmpworker-annotations-android",
    "kmpworker-ksp",
    "kmpworker-testing",
    "kmpworker-testing-android",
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
                    "kotlinx-serialization-core", "atomicfu"
                )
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
val verifyJvmBackendPublication by tasks.registering {
    group = "publishing"
    description = "Verify the staged JVM backend publication's coordinates and dependencies."
    dependsOn(":kmpworker-jvm:publishAllPublicationsToMavenCentralLocalRepository")
    val versionName = (rootProject.findProperty("VERSION_NAME") as? String)
        ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"
    val staging = layout.buildDirectory.dir("maven-central-staging/dev/brewkits")
    doLast {
        // The root publication carries the multiplatform metadata (its dependency is the Core
        // root artifact); the JVM publication carries the JVM variant (its dependency is the
        // Core JVM artifact). Both must depend on Core and on nothing else but the stdlib.
        val artifacts = listOf(
            "kmpworkmanager-jvm" to "kmpworkmanager-core",
            "kmpworkmanager-jvm-jvm" to "kmpworkmanager-core-jvm"
        )
        artifacts.forEach { (artifact, coreDependency) ->
            val directory = staging.get().dir("$artifact/$versionName").asFile
            val base = "$artifact-$versionName"
            val xml = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                .newDocumentBuilder().parse(directory.resolve("$base.pom"))
            val root = xml.documentElement
            check(root.getElementsByTagName("artifactId").item(0).textContent == artifact)
            check(root.getElementsByTagName("groupId").item(0).textContent == "dev.brewkits")
            val deps = root.getElementsByTagName("dependency")
            val declared = (0 until deps.length).map { index ->
                val dep = deps.item(index) as org.w3c.dom.Element
                dep.getElementsByTagName("groupId").item(0).textContent to
                    dep.getElementsByTagName("artifactId").item(0).textContent
            }
            // The Kotlin standard library is the language runtime, not a backend dependency.
            val allowed = setOf(
                "dev.brewkits" to coreDependency,
                "org.jetbrains.kotlin" to "kotlin-stdlib"
            )
            check(declared.contains("dev.brewkits" to coreDependency)) {
                "The JVM backend must depend on $coreDependency, found $declared"
            }
            check(declared.all { it in allowed }) {
                "The JVM backend must depend on $coreDependency only, found $declared"
            }
            check(directory.resolve("$base-sources.jar").isFile) { "Missing JVM backend sources for $artifact" }
            val metadata = groovy.json.JsonSlurper().parse(directory.resolve("$base.module")) as Map<*, *>
            val component = metadata["component"] as Map<*, *>
            check(component["group"] == "dev.brewkits" && component["module"] == artifacts.first().first &&
                component["version"] == versionName) { "Invalid JVM backend component in $artifact" }
            val variants = (metadata["variants"] as List<*>).map { it as Map<*, *> }
            check(variants.any { (it["attributes"] as Map<*, *>)["org.jetbrains.kotlin.platform.type"] == "jvm" }) {
                "The JVM backend publication has no JVM variant"
            }
            variants.forEach { variant ->
                (variant["dependencies"] as? List<*>)?.forEach { entry ->
                    val dep = entry as Map<*, *>
                    // Gradle module metadata always names the Core root artifact; the JVM
                    // variant of Core redirects to the Core JVM artifact on its own.
                    check(
                        (dep["group"].toString() == "dev.brewkits" &&
                            dep["module"].toString() == "kmpworkmanager-core") ||
                            (dep["group"].toString() == "org.jetbrains.kotlin" &&
                                dep["module"].toString() == "kotlin-stdlib")
                    ) {
                        "Unexpected JVM backend module dependency ${dep["group"]}:${dep["module"]}"
                    }
                }
            }
        }
    }
}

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
    dependsOn("testAndroidFacadePublicationVerification")
    dependsOn(":kmpworker:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-jvm:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-http:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-annotations:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-ksp:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-testing:publishAllPublicationsToMavenCentralLocalRepository")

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
    dependsOn(":kmpworker:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-jvm:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-http:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-annotations:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-ksp:publishAllPublicationsToMavenCentralLocalRepository")
    dependsOn(":kmpworker-testing:publishAllPublicationsToMavenCentralLocalRepository")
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
