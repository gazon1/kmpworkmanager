// Standalone external consumer of the public JitPack coordinates.
// Used by scripts/test-jitpack-consumer.sh; no repository module is on the classpath.
plugins {
    kotlin("jvm") version "2.1.21" apply false
    kotlin("android") version "2.1.21" apply false
    id("com.android.library") version "8.13.2" apply false
}
