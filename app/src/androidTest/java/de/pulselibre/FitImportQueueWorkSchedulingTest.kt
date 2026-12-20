package de.pulselibre

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class FitImportQueueWorkSchedulingTest {
    @Test fun delayedQueueDrainIsPersistedAsUniqueWork() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val workManager = WorkManager.getInstance(context)
        try {
            workManager.cancelUniqueWork(FitImportQueueWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
            FitImportQueueWork.enqueue(context, TimeUnit.DAYS.toMillis(1))

            val work = workManager.getWorkInfosForUniqueWork(FitImportQueueWork.UNIQUE_WORK)
                .get(10, TimeUnit.SECONDS)
            assertEquals(1, work.size)
            assertEquals(WorkInfo.State.ENQUEUED, work.single().state)
            assertEquals(FitImportQueueWorker::class.java.name, work.single().workerClassName)
            assertTrue(work.single().constraints.requiresBatteryNotLow())
            assertTrue(work.single().constraints.requiresStorageNotLow())
        } finally {
            workManager.cancelUniqueWork(FitImportQueueWork.UNIQUE_WORK).result.get(10, TimeUnit.SECONDS)
        }
    }

    @Test fun workerCompletesAnEmptyQueueWithoutActivityLifecycle() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val deadline = android.os.SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(30)
        while ((PendingRestoreRecovery.isRunning || DashboardWorkerWatch.isMaintenanceBusy() ||
                RestoreQuiescenceGate.isExclusive()) &&
            android.os.SystemClock.elapsedRealtime() < deadline) android.os.SystemClock.sleep(100L)
        assertTrue("maintenance did not become idle", !PendingRestoreRecovery.isRunning &&
            !DashboardWorkerWatch.isMaintenanceBusy() && !RestoreQuiescenceGate.isExclusive())
        val worker = TestListenableWorkerBuilder<FitImportQueueWorker>(context).build()
        val result = worker.doWork()
        assertEquals("diagnostics=${AggregationMaintenanceDiagnostics.read(context)}",
            androidx.work.ListenableWorker.Result.success(), result)
    }
}
