// Plugin versions are declared once here and applied (`apply false`) in the modules, so the
// Kotlin plugin is not loaded twice in the same build (the Kotlin Gradle plugin does not
// support being loaded from multiple subprojects).
plugins {
    kotlin("jvm") version "2.1.21" apply false
    kotlin("android") version "2.1.21" apply false
    id("com.android.library") version "8.13.2" apply false
    id("com.google.devtools.ksp") version "2.1.21-2.0.1" apply false
}
