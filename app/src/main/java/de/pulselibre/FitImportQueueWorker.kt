package de.pulselibre

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Durable scheduler for queue work that must outlive the Activity and its process. */
internal object FitImportQueueWork {
    const val UNIQUE_WORK = "fit-import-queue-drain"

    fun enqueue(context: Context, delayMs: Long = 0L) {
        require(delayMs >= 0L)
        val request = OneTimeWorkRequestBuilder<FitImportQueueWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .setRequiresStorageNotLow(true)
                .build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 60L, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            UNIQUE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request
        )
    }
}

/** One bounded FIT queue batch. Durable queue state and the active SQLite generation remain authoritative. */
class FitImportQueueWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val context = applicationContext
        if (PendingRestoreRecovery.isRunning || RestoreQuiescenceGate.isExclusive()) return retryOrFinish()

        val finished = CountDownLatch(1)
        val failure = AtomicReference<Exception?>()
        val followUpDelayMs = AtomicReference<Long?>()
        val accepted = DashboardWorkerWatch.runMaintenanceOnce("fit-import-workmanager") {
            try {
                val fitRoot = File(context.filesDir, "verified_fit")
                val queue = FitImportQueue(fitRoot, File(context.filesDir, "fit_import_queue"))
                CirqaDatabase(context).use { database ->
                    val storeFields = FitStorageSettings.keepFields(context)
                    database.storeFitParserFields = storeFields
                    val currentSources = database.fitSourcesWithActiveGeneration(
                        FitHistoricalObservations.DECODER_VERSION,
                        FitHistoricalObservations.PROFILE_VERSION
                    )
                    var truncated = false
                    if (fitRoot.isDirectory) {
                        val backfill = CirqaFitBackfill(
                            fitRoot,
                            database,
                            auditDb = database.writableDatabase,
                            storeFields = storeFields,
                            currentSources = currentSources,
                            importQueue = queue
                        ).run {
                            isStopped || Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()
                        }
                        truncated = backfill.truncated
                        if (isStopped || Thread.currentThread().isInterrupted || RestoreQuiescenceGate.isExclusive()) {
                            return@use
                        }
                    }
                    val activeSources = database.fitSourcesWithActiveGeneration(
                        FitHistoricalObservations.DECODER_VERSION,
                        FitHistoricalObservations.PROFILE_VERSION
                    )
                    var remaining = queue.reconcile(activeSources)
                    // A source can already have a validated generation for the current decoder/profile target while
                    // fit_active_generations still points at the old target (e.g. an interrupted/older requeue). A
                    // completed import does not replace an existing active pointer, so reconcile would otherwise keep
                    // returning PENDING and re-enqueue this worker every 2 seconds forever. Activate the validated
                    // current generation once through the existing digest/retention checks.
                    var activated = false
                    for (job in remaining) {
                        if (job.state != FitImportQueue.State.PENDING) continue
                        val generationId = database.fitDecoderGenerationId(
                            job.sha256,
                            FitHistoricalObservations.DECODER_VERSION,
                            FitHistoricalObservations.PROFILE_VERSION
                        ) ?: continue
                        database.activateFitDecoderGeneration(job.sha256, generationId)
                        activated = true
                    }
                    if (activated) {
                        val refreshedSources = database.fitSourcesWithActiveGeneration(
                            FitHistoricalObservations.DECODER_VERSION,
                            FitHistoricalObservations.PROFILE_VERSION
                        )
                        remaining = queue.reconcile(refreshedSources)
                    }
                    followUpDelayMs.set(FitImportQueueWorkPolicy.nextDelayMs(
                        remaining.map { it.state to it.retryAtEpochMillis }, truncated
                    ))
                }
            } catch (error: Exception) {
                AggregationMaintenanceDiagnostics.recordFailure(
                    context, "FIT-import-queue/worker", error
                )
                failure.set(error)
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
        if (failure.get() != null) return retryOrFinish()

        followUpDelayMs.get()?.let { FitImportQueueWork.enqueue(context, it) }
        de.pulselibre.activities.ActivityMigrationWork.enqueue(context, 500L)
        return Result.success()
    }

    private fun retryOrFinish(): Result = if (runAttemptCount < MAX_RETRIES && !isStopped) {
        Result.retry()
    } else {
        Result.failure()
    }

    companion object {
        private const val MAX_RETRIES = 5
        private const val MAX_WAIT_MS = 8 * 60_000L
    }
}

/** Pure queue scheduling rule, shared by worker tests and the durable scheduler. */
internal object FitImportQueueWorkPolicy {
    fun nextDelayMs(states: List<Pair<FitImportQueue.State, Long>>, truncated: Boolean, nowMs: Long = System.currentTimeMillis()): Long? {
        if (truncated || states.any { it.first == FitImportQueue.State.PENDING }) return FOLLOW_UP_MS
        return states.asSequence()
            .filter { it.first == FitImportQueue.State.RETRY }
            .map { (it.second - nowMs).coerceAtLeast(1_000L) }
            .minOrNull()
    }

    private const val FOLLOW_UP_MS = 2_000L
}
