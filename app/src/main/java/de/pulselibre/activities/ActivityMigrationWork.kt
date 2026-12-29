package de.pulselibre.activities

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import de.pulselibre.PendingRestoreRecovery
import de.pulselibre.RestoreQuiescenceGate
import java.util.concurrent.TimeUnit

/** Durable background migration/synchronisation for the separate activity database. */
internal object ActivityMigrationWork {
    const val UNIQUE_WORK = "activity-database-migration"

    fun enqueue(context: Context, delayMs: Long = 0L) {
        require(delayMs >= 0L)
        val request = OneTimeWorkRequestBuilder<ActivityMigrationWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            UNIQUE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request
        )
    }
}

/** Performs bounded migration batches; never deletes legacy data and resumes from its durable cursor. */
class ActivityMigrationWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val context = applicationContext
        if (PendingRestoreRecovery.isRunning || RestoreQuiescenceGate.isExclusive()) return retryOrFinish()
        val lease = RestoreQuiescenceGate.beginWriter() ?: return retryOrFinish()
        try {
            var info = ActivityMigration.status(context)
            repeat(MAX_BATCHES_PER_RUN) {
                if (info.complete && !ActivityMigration.isStale(context)) return Result.success()
                if (RestoreQuiescenceGate.isExclusive()) return retryOrFinish()
                info = ActivityMigration.migrateBatch(context, BATCH_SIZE)
                if (isStopped) return retryOrFinish()
                if (info.complete) return Result.success()
                if (info.failed) return retryOrFinish()
            }
            if (!info.complete && !isStopped) ActivityMigrationWork.enqueue(context, FOLLOW_UP_MS)
            return Result.success()
        } catch (_: Exception) {
            return retryOrFinish()
        } finally {
            lease.release()
        }
    }

    private fun retryOrFinish(): Result =
        if (runAttemptCount < MAX_RETRIES && !isStopped) Result.retry() else Result.failure()

    companion object {
        private const val BATCH_SIZE = 32
        private const val MAX_BATCHES_PER_RUN = 4
        private const val MAX_RETRIES = 5
        private const val FOLLOW_UP_MS = 2_000L
    }
}
