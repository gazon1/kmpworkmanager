import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.w3c.dom.Element

val publicationVersion = (rootProject.findProperty("VERSION_NAME") as? String)
    ?: System.getenv("VERSION_NAME") ?: "0.0.0-SNAPSHOT"
val stagedPublications = rootProject.layout.buildDirectory.dir("maven-central-staging/dev/brewkits")
val facadeArtifact = "kmpworkmanager"
val androidArtifact = "kmpworkmanager-android"
val coreArtifact = "kmpworkmanager-core"
val coreJvmArtifact = "kmpworkmanager-core-jvm"

fun artifactFile(staging: File, artifact: String, version: String, extension: String): File =
    staging.resolve("$artifact/$version/$artifact-$version.$extension")

fun readPom(file: File): Element =
    DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement

fun Element.child(name: String): Element? =
    generateSequence(firstChild) { it.nextSibling }
        .filterIsInstance<Element>().firstOrNull { it.tagName == name }

fun Element.text(name: String): String? = child(name)?.textContent?.trim()

fun directDependencies(pom: Element): List<Element> =
    generateSequence(pom.child("dependencies")?.firstChild) { it.nextSibling }
        .filterIsInstance<Element>().filter { it.tagName == "dependency" }.toList()

fun requirePomDependency(
    file: File, artifact: String, dependency: String, version: String, publicScope: Boolean
) {
    val pom = readPom(file)
    check(pom.text("groupId") == "dev.brewkits" &&
        pom.text("artifactId") == artifact && pom.text("version") == version) {
        "Unexpected publication coordinates in ${file.name}"
    }
    val match = directDependencies(pom).singleOrNull {
        it.text("groupId") == "dev.brewkits" && it.text("artifactId") == dependency &&
            it.text("version") == version && it.text("optional") != "true"
    }
    check(match != null && (!publicScope || match.text("scope") in setOf(null, "compile")) &&
        match.text("scope") !in setOf("test", "provided", "system", "import")) {
        "Missing public dependency dev.brewkits:$dependency:$version in ${file.name}"
    }
}

fun readModule(file: File): Map<*, *> = JsonSlurper().parse(file) as Map<*, *>

fun variants(module: Map<*, *>): List<Map<*, *>> =
    (module["variants"] as List<*>).map { it as Map<*, *> }

fun androidVariant(module: Map<*, *>, usage: String): Map<*, *> =
    variants(module).singleOrNull {
        val attrs = it["attributes"] as Map<*, *>
        attrs["org.gradle.category"] == "library" &&
            attrs["org.jetbrains.kotlin.platform.type"] == "androidJvm" &&
            attrs["org.gradle.usage"] == usage
    } ?: error("Missing Android $usage variant")

fun requireCoreDependency(variant: Map<*, *>, version: String) {
    val dependencies = (variant["dependencies"] as? List<*>).orEmpty().map { it as Map<*, *> }
    check(dependencies.any {
        it["group"] == "dev.brewkits" && it["module"] == coreArtifact &&
            (it["version"] as? Map<*, *>)?.get("requires") == version
    }) { "Missing Core dependency in public variant ${variant["name"]}" }
}

fun jarClasses(jar: File): Set<String> = ZipFile(jar).use { zip ->
    zip.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }.toSet()
}

fun aarClasses(aar: File): Set<String> = ZipFile(aar).use { zip ->
    check(zip.getEntry("classes.jar") != null) { "Missing classes.jar in ${aar.name}" }
    buildSet {
        zip.entries().asSequence()
            .filter { it.name == "classes.jar" || (it.name.startsWith("libs/") && it.name.endsWith(".jar")) }
            .forEach { jar ->
                ZipInputStream(zip.getInputStream(jar)).use { nested ->
                    generateSequence { nested.nextEntry }.filter { it.name.endsWith(".class") }
                        .forEach { add(it.name) }
                }
            }
    }
}

fun verifyFacadeFiles(staging: File, version: String) {
    requirePomDependency(
        artifactFile(staging, facadeArtifact, version, "pom"),
        facadeArtifact, coreArtifact, version, publicScope = false
    )
    requirePomDependency(
        artifactFile(staging, androidArtifact, version, "pom"),
        androidArtifact, coreJvmArtifact, version, publicScope = true
    )
    val rootMetadata = readModule(artifactFile(staging, facadeArtifact, version, "module"))
    val androidMetadata = readModule(artifactFile(staging, androidArtifact, version, "module"))
    for (metadata in listOf(rootMetadata, androidMetadata)) {
        val component = metadata["component"] as Map<*, *>
        check(component["group"] == "dev.brewkits" && component["module"] == facadeArtifact &&
            component["version"] == version) { "Invalid Android facade component coordinates" }
    }
    requireCoreDependency(variants(rootMetadata).single { it["name"] == "metadataApiElements" }, version)
    for (usage in listOf("java-api", "java-runtime")) {
        val target = androidVariant(rootMetadata, usage)["available-at"] as? Map<*, *>
        check(target?.get("group") == "dev.brewkits" && target["module"] == androidArtifact &&
            target["version"] == version) { "Invalid Android publication redirect for $usage" }
        requireCoreDependency(androidVariant(androidMetadata, usage), version)
    }

    val core = jarClasses(artifactFile(staging, coreJvmArtifact, version, "jar"))
    val facade = aarClasses(artifactFile(staging, androidArtifact, version, "aar"))
    check(core.isNotEmpty() && facade.isNotEmpty()) { "Missing Core or Android facade classes" }
    val duplicates = core.intersect(facade)
    check(duplicates.isEmpty()) { "Android AAR duplicates Core classes: ${duplicates.sorted().take(10)}" }
}

val verifyAndroidFacadePublication by tasks.registering {
    group = "publishing"
    description = "Verify the Android facade exports published Core and compiles a facade-only consumer."
    dependsOn(":verifyCorePublication", "publishAllPublicationsToMavenCentralLocalRepository")
    doLast {
        val staging = stagedPublications.get().asFile
        verifyFacadeFiles(staging, publicationVersion)

        // Use Android release compile attributes and a single external module dependency.
        val configuration = configurations.getByName("publishedFacadeApiClasspath")
        val dependency = configuration.allDependencies.singleOrNull()
        check(dependency?.group == "dev.brewkits" && dependency.name == facadeArtifact &&
            dependency.version == publicationVersion) {
            "The published consumer must depend only on the Android facade coordinate"
        }
        val artifacts = configuration.incoming.artifacts.artifacts
        check(artifacts.all { it.id.componentIdentifier is ModuleComponentIdentifier }) {
            "The published consumer resolved project artifacts"
        }
        for ((artifact, extension) in listOf(androidArtifact to "aar", coreJvmArtifact to "jar")) {
            val staged = artifactFile(staging, artifact, publicationVersion, extension)
            // Gradle metadata may name the file differently from its Maven URL.
            val rootArtifact = if (artifact == androidArtifact) facadeArtifact else coreArtifact
            val resolved = artifacts.singleOrNull {
                val id = it.id.componentIdentifier as ModuleComponentIdentifier
                id.group == "dev.brewkits" && id.module in setOf(artifact, rootArtifact) &&
                    id.version == publicationVersion && it.file.extension == extension
            }?.file
            check(resolved != null && Files.mismatch(resolved.toPath(), staged.toPath()) == -1L) {
                "The facade-only compile classpath did not resolve staged ${staged.name}"
            }
        }

        // javac uses the resolved JARs and the Java class JARs inside resolved AARs.
        // No project classes or direct Core dependency are supplied to this consumer.
        val classpath = artifacts.flatMapIndexed { index, artifact ->
            val file = artifact.file
            when (file.extension) {
                "jar" -> listOf(file)
                "aar" -> ZipFile(file).use { zip ->
                    zip.entries().asSequence().filter {
                        it.name == "classes.jar" || (it.name.startsWith("libs/") && it.name.endsWith(".jar"))
                    }.mapIndexed { jarIndex, entry ->
                        temporaryDir.resolve("$index-$jarIndex.jar").also { target ->
                            zip.getInputStream(entry).use { input ->
                                target.outputStream().use { output -> input.copyTo(output) }
                            }
                        }
                    }.toList()
                }
                else -> emptyList()
            }
        }
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "A JDK is required" }
        val output = temporaryDir.resolve("classes").apply { mkdirs() }
        val status = compiler.run(
            null, null, null,
            "--release", "17", "-proc:none",
            "-classpath", classpath.joinToString(File.pathSeparator),
            "-d", output.absolutePath,
            rootProject.file("config/publication/AndroidFacadeConsumer.java").absolutePath
        )
        check(status == 0) { "The facade-only published API consumer failed to compile" }
        logger.lifecycle("Published Android facade exports staged Core; API consumer compiled and no duplicate classes found.")
    }
}

// Exercise the actual verifier on damaged copies of the staged files. Keep the
// real Maven staging repository intact, and require the specific failure for
// each mutation so unrelated errors cannot turn a regression test green.
tasks.register("testAndroidFacadePublicationVerification") {
    group = "verification"
    description = "Regression checks for public Core dependencies and duplicate AAR classes."
    dependsOn(verifyAndroidFacadePublication)
    doLast {
        val staging = stagedPublications.get().asFile
        val version = publicationVersion
        fun expectFailure(name: String, message: String, mutate: (File) -> Unit) {
            val fixture = temporaryDir.resolve(name)
            for (artifact in listOf(facadeArtifact, androidArtifact, coreJvmArtifact)) {
                val coordinate = "$artifact/$version"
                staging.resolve(coordinate).copyRecursively(fixture.resolve(coordinate), overwrite = true)
            }
            verifyFacadeFiles(fixture, version)
            mutate(fixture)
            val error = runCatching { verifyFacadeFiles(fixture, version) }.exceptionOrNull()
            check(error is IllegalStateException && error.message.orEmpty().contains(message)) {
                "Regression $name did not detect $message: $error"
            }
            logger.lifecycle("Publication regression passed: $name")
        }
        fun removePomDependency(file: File, dependency: String) {
            val pom = readPom(file)
            val dep = directDependencies(pom).single { it.text("artifactId") == dependency }
            dep.parentNode.removeChild(dep)
            TransformerFactory.newInstance().newTransformer().transform(
                DOMSource(pom.ownerDocument), StreamResult(file)
            )
        }
        expectFailure("root-pom-missing-core", "Missing public dependency") { fixture ->
            removePomDependency(artifactFile(fixture, facadeArtifact, version, "pom"), coreArtifact)
        }
        expectFailure("android-pom-missing-core", "Missing public dependency") { fixture ->
            removePomDependency(artifactFile(fixture, androidArtifact, version, "pom"), coreJvmArtifact)
        }
        expectFailure("android-pom-runtime-only", "Missing public dependency") { fixture ->
            val file = artifactFile(fixture, androidArtifact, version, "pom")
            val pom = readPom(file)
            val dependency = directDependencies(pom).single { it.text("artifactId") == coreJvmArtifact }
            val scope = dependency.child("scope") ?: pom.ownerDocument.createElement("scope").also {
                dependency.appendChild(it)
            }
            scope.textContent = "runtime"
            TransformerFactory.newInstance().newTransformer().transform(
                DOMSource(pom.ownerDocument), StreamResult(file)
            )
        }
        expectFailure("android-api-redirect-missing", "Invalid Android publication redirect") { fixture ->
            val file = artifactFile(fixture, facadeArtifact, version, "module")
            val module = readModule(file)
            @Suppress("UNCHECKED_CAST")
            val variant = androidVariant(module, "java-api") as MutableMap<String, Any?>
            variant.remove("available-at")
            file.writeText(JsonOutput.toJson(module))
        }
        for (usage in listOf("java-api", "java-runtime")) {
            expectFailure("android-$usage-missing-core", "Missing Core dependency in public variant") { fixture ->
                val file = artifactFile(fixture, androidArtifact, version, "module")
                val module = readModule(file)
                @Suppress("UNCHECKED_CAST")
                val variant = androidVariant(module, usage) as MutableMap<String, Any?>
                variant["dependencies"] = (variant["dependencies"] as List<*>).filterNot {
                    (it as Map<*, *>)["module"] == coreArtifact
                }
                file.writeText(JsonOutput.toJson(module))
            }
        }
        expectFailure("duplicate-core-class", "Android AAR duplicates Core classes") { fixture ->
            val aar = artifactFile(fixture, androidArtifact, version, "aar")
            val replacement = fixture.resolve("duplicate.aar")
            ZipOutputStream(replacement.outputStream()).use { output ->
                ZipFile(aar).use { zip ->
                    zip.entries().asSequence().forEach { entry ->
                        output.putNextEntry(ZipEntry(entry.name))
                        zip.getInputStream(entry).use { it.copyTo(output) }
                        output.closeEntry()
                    }
                }
                output.putNextEntry(ZipEntry("libs/core-copy.jar"))
                artifactFile(fixture, coreJvmArtifact, version, "jar").inputStream().use { it.copyTo(output) }
                output.closeEntry()
            }
            replacement.copyTo(aar, overwrite = true)
        }
    }
}
