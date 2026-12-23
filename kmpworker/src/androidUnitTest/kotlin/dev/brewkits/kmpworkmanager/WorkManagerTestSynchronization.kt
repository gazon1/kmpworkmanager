package dev.brewkits.kmpworkmanager

import android.content.Context
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

internal fun awaitWorkManagerStartup(context: Context) {
    // Real initialization queues database recovery on WorkManager's serial executor.
    // A query on that executor waits for recovery before Robolectric removes native ICU files.
    if (WorkManager.isInitialized()) {
        WorkManager.getInstance(context).getWorkInfosByTag("test-teardown")
            .get(30, TimeUnit.SECONDS)
    }
}
