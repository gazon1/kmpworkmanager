plugins {
    kotlin("android") version "2.1.21" apply false
    id("com.android.library") version "8.13.2" apply false
    id("com.google.devtools.ksp") version "2.1.21-2.0.1" apply false
}

// The Robolectric runtime jars. This sample runs its consumer test on
// Robolectric, which downloads the ~100 MB runtime jar of the API level from
// Maven Central at test time - without a retry, and Maven Central rate-limits
// that artifact. The script resolves the jar through Gradle instead - cached,
// retried and mirrored - and publishes it into the local Maven repository,
// where Robolectric picks it up instead of downloading it. It carries the
// details.
apply(from = rootProject.file("../../gradle/robolectric-sdks.gradle.kts"))
