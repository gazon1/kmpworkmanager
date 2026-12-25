package sample.jitpack

import dev.brewkits.kmpworkmanager.background.domain.BackgroundTaskScheduler
import dev.brewkits.kmpworkmanager.testing.FakeBackgroundTaskScheduler

// Compile-only probe for the published JVM test-double artifact. It is intentionally not
// executed: the existing 3d14579 JitPack build of kmpworker-testing-jvm was compiled for
// Java 21, while this consumer compiles and runs with the documented Java 17 toolchain.
@Suppress("unused")
fun jvmTestDoubleContract(scheduler: FakeBackgroundTaskScheduler): BackgroundTaskScheduler =
    scheduler
