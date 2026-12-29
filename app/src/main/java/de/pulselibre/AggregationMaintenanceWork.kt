package de.pulselibre

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Durable continuation for bounded fine-tier backfill and the retention pass that depends on it. */
internal object AggregationMaintenanceWork {
    const val UNIQUE_WORK = "aggregation-maintenance-backfill"

    fun enqueue(context: Context, delayMs: Long = 0L) {
        require(delayMs >= 0L)
        val request = OneTimeWorkRequestBuilder<AggregationMaintenanceWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder()
                .setRequiresStorageNotLow(true)
                .build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            UNIQUE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request
        )
    }
}

/**
 * Runs one bounded post-sync maintenance pass and appends a follow-up while historical
 * backfill remains unfinished. Raw deletion is blocked by the maintenance proof until
 * the required aggregates for the affected days are durable.
 */
class AggregationMaintenanceWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val context = applicationContext
        if (PendingRestoreRecovery.isRunning || RestoreQuiescenceGate.isExclusive()) return retryOrFinish()
        val finished = CountDownLatch(1)
        val outcome = AtomicReference<AggregationMaintenance.PostSyncOutcome?>()
        val accepted = DashboardWorkerWatch.runMaintenanceOnce("aggregation-backfill") {
            try {
                outcome.set(AggregationMaintenance.runPostSyncMaintenance(context))
            } finally {
                finished.countDown()
            }
        }
        if (!accepted) return retryOrFinish()
        try {
            if (!finished.await(MAX_WAIT_MS, TimeUnit.MILLISECONDS)) return retryOrFinish()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return Result.retry()
        }
        if (isStopped) return Result.retry()
        val result = outcome.get() ?: return retryOrFinish()
        if (result.pendingBackfill && !result.failed && !RestoreQuiescenceGate.isExclusive()) {
            AggregationMaintenanceWork.enqueue(context, FOLLOW_UP_MS)
        }
        return if (result.failed) retryOrFinish() else Result.success()
    }

    private fun retryOrFinish(): Result =
        if (runAttemptCount < MAX_RETRIES && !isStopped) Result.retry() else Result.failure()

    companion object {
        private const val MAX_RETRIES = 5
        private const val MAX_WAIT_MS = 8 * 60_000L
        private const val FOLLOW_UP_MS = 2_000L
    }
}
