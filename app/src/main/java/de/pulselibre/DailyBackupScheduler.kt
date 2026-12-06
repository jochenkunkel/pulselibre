package de.pulselibre

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/** Registers one durable, uniquely named next occurrence; each run schedules the following local day. */
object DailyBackupScheduler {
    const val SCHEDULED_WORK = "pulselibre-daily-backup"
    const val MANUAL_WORK = "pulselibre-daily-backup-manual"
    const val INPUT_MANUAL = "manual"

    fun refresh(context: Context, replacePending: Boolean = false) {
        val app = context.applicationContext
        val work = WorkManager.getInstance(app)
        val state = DailyBackupPreferences.read(app)
        if (!state.settings.enabled) {
            work.cancelUniqueWork(SCHEDULED_WORK)
            return
        }
        val folder = state.treeUri
        if (folder == null) {
            work.cancelUniqueWork(SCHEDULED_WORK)
            DailyBackupPreferences.recordError(app, "folder")
            return
        }
        if (!DailyBackupPreferences.hasPersistedWritePermission(app, folder)) {
            work.cancelUniqueWork(SCHEDULED_WORK)
            DailyBackupPreferences.recordError(app, "permission")
            return
        }
        val now = ZonedDateTime.now(ZoneId.systemDefault())
        val next = DailyBackupPolicy.nextRunAfter(now, state.settings)
        val delay = DailyBackupPolicy.delayUntilNext(now, state.settings)
        DailyBackupPreferences.recordNextRun(app, next.toInstant().toEpochMilli())
        val request = OneTimeWorkRequestBuilder<DailyBackupWorker>()
            .setInputData(Data.Builder().putBoolean(INPUT_MANUAL, false).build())
            .setInitialDelay(delay.toMillis(), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        work.enqueueUniqueWork(SCHEDULED_WORK,
            if (replacePending) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request)
    }

    /** Re-check wall time after a clock/time-zone change; the worker's temp-file path is interruption safe. */
    fun rescheduleAfterClockChange(context: Context) = refresh(context, replacePending = true)

    fun enqueueManual(context: Context) {
        val app = context.applicationContext
        val state = DailyBackupPreferences.read(app)
        val folder = state.treeUri
        require(folder != null &&
            DailyBackupPreferences.hasPersistedWritePermission(app, folder))
        val request = OneTimeWorkRequestBuilder<DailyBackupWorker>()
            .setInputData(Data.Builder().putBoolean(INPUT_MANUAL, true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork(MANUAL_WORK, ExistingWorkPolicy.KEEP, request)
    }

    internal fun enqueueFollowingRun(context: Context) {
        val app = context.applicationContext
        val state = DailyBackupPreferences.read(app)
        val folder = state.treeUri ?: return
        if (!state.settings.enabled || !DailyBackupPreferences.hasPersistedWritePermission(app, folder)) return
        val now = ZonedDateTime.now(ZoneId.systemDefault())
        val next = DailyBackupPolicy.nextRunAfter(now, state.settings)
        val request = OneTimeWorkRequestBuilder<DailyBackupWorker>()
            .setInputData(Data.Builder().putBoolean(INPUT_MANUAL, false).build())
            .setInitialDelay(DailyBackupPolicy.delayUntilNext(now, state.settings).toMillis(), TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        DailyBackupPreferences.recordNextRun(app, next.toInstant().toEpochMilli())
        WorkManager.getInstance(app).enqueueUniqueWork(SCHEDULED_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }
}

internal class DailyBackupClockReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        if (PendingRestoreRecovery.isRunning) return
        if (intent.action in setOf(android.content.Intent.ACTION_TIME_CHANGED,
                android.content.Intent.ACTION_TIMEZONE_CHANGED,
                android.content.Intent.ACTION_DATE_CHANGED)) {
            DailyBackupScheduler.rescheduleAfterClockChange(context)
        }
    }
}
