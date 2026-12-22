plugins {
    kotlin("multiplatform") version "2.1.21"
    id("com.android.library") version "8.13.2"
}

kotlin {
    androidTarget()
    iosArm64()
    iosSimulatorArm64()
    iosX64()
    jvmToolchain(17)

    sourceSets.commonMain.dependencies {
        implementation("dev.brewkits:kmpworkmanager:${providers.gradleProperty("coreVersion").getOrElse("0.0.0-spi-local")}")
    }
}

android {
    namespace = "example.backend"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
