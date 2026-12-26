// The Robolectric runtime jars.
//
// Robolectric does not resolve its Android runtime jars through Gradle. At test
// time it downloads the jar of every API level the tests select straight from
// repo1.maven.org into the local Maven repository. Every one of those jars is
// ~100-150 MB, the download is neither retried nor shared between the jobs of
// a run, and Maven Central rate-limits the large artifacts: when the jobs pull
// the same jar at the same time Central answers HTTP 429 and every Robolectric
// test of the job fails with
// "Failed to fetch maven artifact org.robolectric:android-all-instrumented".
// That is what turned the "Common + KSP unit tests" job of PR #93 red, and
// the failure has nothing to do with the code under test.
//
// This script resolves the very same jars through Gradle instead. Gradle
// retries a failed download, the Google mirror of Maven Central does not
// rate-limit the large artifacts, and gradle/actions/setup-gradle restores the
// resolved files from its dependency cache, so the transfer is paid once
// instead of on every run. The resolved jars are then published into the local
// Maven repository, which is where Robolectric looks first: a jar that is
// already there is used as is and is never downloaded.
//
// The versions are the ones Robolectric 4.12.2 asks for. They follow
// `<android version>-robolectric-<robolectric version>-i6` and are taken from
// DefaultSdkProvider of robolectric-4.12.2.jar: one entry per API level the
// test sources select with @Config(sdk = ...) plus the default SDK, which is
// the target SDK of the merged test manifest (API 26).
//
// A new API level in a @Config(sdk = ...) therefore needs a new entry here.
// Robolectric keeps working without it - it downloads the jar itself - but the
// download is exactly the failure this script exists to remove.

import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity

// API level -> the Robolectric runtime jar of that level.
val robolectricSdkVersions = mapOf(
    26 to "8.0.0_r4-robolectric-r1-i6",
    28 to "9-robolectric-4913185-2-i6",
    30 to "11-robolectric-6757853-i6",
    33 to "13-robolectric-9030017-i6",
    34 to "14-robolectric-10818077-i6"
)

// The local Maven repository Robolectric reads. Robolectric takes it from the
// <localRepository> element of ~/.m2/settings.xml and falls back to
// ~/.m2/repository, so the jars are published into the same place.
val robolectricMavenLocalRepository: File = run {
    val home = File(System.getProperty("user.home"))
    val settings = File(home, ".m2/settings.xml")
    val declared = if (settings.isFile) {
        Regex("<localRepository>\\s*([^<]+?)\\s*</localRepository>")
            .find(settings.readText())
            ?.groupValues
            ?.get(1)
    } else {
        null
    }
    File(declared ?: File(home, ".m2/repository").path)
}

// The jars are resolved from the Google mirror of Maven Central first: it
// serves the same artifacts and does not rate-limit them the way Central does
// for a hundred megabyte artifact. Central stays in the list as the fallback.
//
// Every API level needs its own configuration: the runtime jars are the same
// module in different versions, and one configuration would collapse them into
// the highest version it can find.
val robolectricSdkConfigurations = robolectricSdkVersions.mapValues { (apiLevel, version) ->
    configurations.create("robolectricSdkApi$apiLevel") {
        isCanBeConsumed = false
        isCanBeResolved = true
        repositories {
            maven {
                name = "MavenCentralMirror"
                url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            }
            mavenCentral()
        }
        dependencies.add(
            project.dependencies.create("org.robolectric:android-all-instrumented:$version")
        )
    }
}

abstract class FetchRobolectricSdks : DefaultTask() {
    /** The resolved runtime jars, in the Maven layout of the local repository. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val sdkJars: ConfigurableFileCollection

    /** The root of the local Maven repository the jars are published into. */
    @get:Internal
    abstract val localMavenRepository: DirectoryProperty

    @TaskAction
    fun publish() {
        val repository = localMavenRepository.get().asFile
        sdkJars.files.sortedBy { it.name }.forEach { jar ->
            val version = jar.name.removePrefix("android-all-instrumented-").removeSuffix(".jar")
            val target = File(
                repository,
                "org/robolectric/android-all-instrumented/$version/${jar.name}"
            )
            if (target.isFile && target.length() == jar.length()) {
                return@forEach
            }
            target.parentFile.mkdirs()
            jar.copyTo(target, overwrite = true)
            logger.lifecycle("Published the Robolectric runtime jar ${jar.name} into the local Maven repository.")
        }
    }
}

val fetchRobolectricSdks = tasks.register<FetchRobolectricSdks>("fetchRobolectricSdks") {
    group = "verification"
    description = "Resolve the Robolectric runtime jars and publish them into the local Maven repository."
    robolectricSdkConfigurations.values.forEach { sdkJars.from(it) }
    localMavenRepository.set(robolectricMavenLocalRepository)
}

// Every Android unit test task of this project and of its subprojects needs the
// jars: the Robolectric runtime of an API level is resolved while the first
// test of that level starts.
fun wireRobolectricTests(project: Project) {
    project.tasks.matching { it.name == "testDebugUnitTest" || it.name == "testReleaseUnitTest" }
        .configureEach { dependsOn(fetchRobolectricSdks) }
}

wireRobolectricTests(project)
subprojects { wireRobolectricTests(this) }
