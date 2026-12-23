import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinx.serialization)
}

kotlin {
    androidTarget()

    // The desktop sample target. It runs the sample UI on a plain JVM and drives the JVM
    // backend (dev.brewkits:kmpworkmanager-jvm) - never the Android backend, which needs
    // an Android device.
    jvm()

    jvmToolchain(17)

    targets.all {
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    freeCompilerArgs.add("-Xexpect-actual-classes")
                }
            }
        }
    }
    
    sourceSets {
        androidMain.dependencies {
            implementation(libs.kotlinx.serialization.json)
            implementation(compose.uiTooling)
            implementation(compose.preview)
            implementation(libs.androidx.activity.compose)
            // Koin for Android
            implementation(libs.koin.android)
            // AndroidX WorkManager for native background tasks
            implementation(libs.androidx.work.runtime.ktx)
            // Coroutines support for Guava ListenableFuture
            implementation(libs.kotlinx.coroutines.guava)
            // The Android facade: WorkManager/AlarmManager backend plus the Android-specific
            // worker factory. It is deliberately NOT a dependency of commonMain - the desktop
            // target cannot use it, and pulling it in would drag AndroidX into a JVM build.
            api(project(":kmpworker"))
        }

        jvmMain.dependencies {
            // The desktop backend: an in-process JVM implementation of the Core SPI.
            implementation(project(":kmpworker-jvm"))
            // Compose Desktop (Skiko, AWT/Swing). `currentOs` keeps the dependency honest:
            // it resolves to the desktop artifact for the machine that builds it.
            implementation(compose.desktop.currentOs)
        }

        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.materialIconsExtended)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation(compose.components.uiToolingPreview)
            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.lifecycle.runtimeCompose)

            // Koin for dependency injection
            implementation(libs.koin.core)
            implementation(libs.koin.compose)
            // Kotlinx Datetime for handling dates and times
            implementation(libs.kotlinx.datetime)
            // Kotlinx Serialization for JSON processing
            implementation(libs.kotlinx.serialization.json)
            // The platform-neutral Core: the scheduler SPI, the worker contracts and the
            // worker configs the shared UI code talks about.
            api(project(":kmpworker-core"))
            // Ktor-based built-in HTTP workers (split out of core in v3.0.0)
            api(project(":kmpworker-http"))
            // Kermit LogWriter/Logger API for the sample's own logging facade and the LogStore
            // bridge (issue #15). Same catalog version as :kmpworker; sample-only, never shipped
            // in the published library artifact.
            implementation(libs.kermit)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        val androidInstrumentedTest by getting {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.androidx.testExt.junit)
                implementation(libs.androidx.test.runner)
                implementation(libs.compose.ui.test.junit4.android)
                // Force a newer espresso-core than the 3.5.0 that ui-test-junit4-android:1.7.5
                // pulls transitively — 3.5.0's reflection-based motion-event injection targets
                // an InputManager API shape that newer Android versions removed, failing every
                // test with NoSuchMethodException before it even reaches app code.
                implementation(libs.androidx.espresso.core)
            }
        }
    }
}

compose.desktop {
    application {
        mainClass = "dev.brewkits.kmpworkmanager.sample.MainKt"
        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "KMPWorkManagerSample"
            packageVersion = "1.0.0"
        }
    }
}

android {
    namespace = "dev.brewkits.kmpworkmanager.sample"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "dev.brewkits.kmpworkmanager.sample"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    debugImplementation(compose.uiTooling)
    // ComposeTestRule needs an Activity to host each test's composable content — this
    // manifest provides a bare-bones one (androidx.compose.ui.test.junit4's
    // ComponentActivity), added on the same debug variant the instrumented tests build against.
    debugImplementation(libs.compose.ui.test.manifest)
}

