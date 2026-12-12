package de.pulselibre

import android.content.Context
import android.os.Build
import android.net.Uri
import android.provider.DocumentsContract
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Creates a complete validated archive before pruning any previous automatic backup. */
class DailyBackupWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val context = applicationContext
        // never back up a database that is being rolled back; WorkManager runs the job again later
        if (PendingRestoreRecovery.isRunning) return Result.retry()
        val manual = inputData.getBoolean(DailyBackupScheduler.INPUT_MANUAL, false)
        val state = DailyBackupPreferences.read(context)
        val tree = state.treeUri
        if (!state.settings.enabled && !manual) return Result.failure()
        if (tree == null) {
            DailyBackupPreferences.recordError(context, "folder")
            return Result.failure()
        }
        if (!DailyBackupPreferences.hasPersistedWritePermission(context, tree)) {
            DailyBackupPreferences.recordError(context, "permission")
            return Result.failure()
        }

        return synchronized(DailyBackupFiles.OPERATION_LOCK) {
            try {
                check(!isStopped) { "stopped" }
                if (RestoreQuiescenceGate.isExclusive()) {
                    DailyBackupPreferences.recordError(context, "busy", state.nextRunMs,
                        "attempt ${runAttemptCount + 1}: " + BackupBusyDiagnostics.now())
                    return@synchronized retryOrFinish(context, manual, "busy")
                }
                // #1149: wait for a running band session instead of giving up, then hold it
                val sessionHeld = BackupSessionWait.acquire(
                    tryAcquire = { !RestoreQuiescenceGate.isExclusive() && CirqaBleSessionGate.acquire(sessionToken) },
                    stopped = { isStopped })
                if (!sessionHeld) {
                    DailyBackupPreferences.recordError(context, "busy", state.nextRunMs,
                        "attempt ${runAttemptCount + 1}: " + BackupBusyDiagnostics.now())
                    return@synchronized retryOrFinish(context, manual, "busy")
                }
                // If a prior process died during output, its pending document was never accepted as managed.
                if (!DailyBackupFiles.deletePending(context)) throw IOException("unfinished document could not be removed")
                val managedBefore = if (DailyBackupPreferences.managedTreeUri(context) == tree.toString())
                    DailyBackupPreferences.managedUris(context) else emptySet()
                val stamp = LocalDateTime.now(ZoneId.systemDefault()).format(DailyBackupFiles.STAMP)
                val prefix = if (state.settings.mode == DailyBackupPolicy.Mode.OVERWRITE)
                    "pulselibre_auto_latest_" else "pulselibre_auto_"
                val name = "$prefix$stamp-${UUID.randomUUID().toString().take(8)}.zip"
                val target = DailyBackupFiles.create(context, tree, name)
                    ?: throw IOException("provider could not create document")
                DailyBackupPreferences.setPendingUri(context, target)
                val output = context.contentResolver.openOutputStream(target, "w")
                    ?: throw IOException("provider output stream unavailable").also {
                        DailyBackupPreferences.setPendingUri(context, null)
                        runCatching { DocumentsContract.deleteDocument(context.contentResolver, target) }
                    }
                output.use { DatabaseBackup.write(context, it) }
                check(!isStopped) { "stopped" }
                DailyBackupFiles.validateArchive(context, target)

                val managed = managedBefore + target.toString()
                DailyBackupPreferences.setManagedUris(context, tree, managed)
                DailyBackupPreferences.setPendingUri(context, null)
                val keep = if (state.settings.mode == DailyBackupPolicy.Mode.OVERWRITE) 1 else state.settings.keepCount
                val cleanupComplete = DailyBackupFiles.prune(context, tree, managed, keep)
                if (cleanupComplete) DailyBackupPreferences.setManagedUris(context, tree,
                    DailyBackupFiles.existingManagedUris(context, tree, managed))
                if (state.settings.enabled) DailyBackupScheduler.enqueueFollowingRun(context)

                val nextRun = DailyBackupPreferences.read(context).nextRunMs
                DailyBackupPreferences.recordSuccess(context, System.currentTimeMillis(), nextRun)
                if (!cleanupComplete) DailyBackupPreferences.recordError(context, "storage", nextRun)
                Result.success()
            } catch (failure: Exception) {
                DailyBackupFiles.deletePending(context)
                val code = when (failure) {
                    is SecurityException -> "permission"
                    is IOException -> "storage"
                    is IllegalArgumentException -> "validation"
                    else -> if (RestoreQuiescenceGate.isExclusive()) "busy" else "unknown"
                }
                // #1147: a locked database used to land in "unknown" without saying who held it
                val detail = "attempt ${runAttemptCount + 1}: ${failure.javaClass.simpleName}" +
                    (if (failure is android.database.sqlite.SQLiteDatabaseLockedException ||
                        failure is android.database.sqlite.SQLiteTableLockedException) " · " + BackupBusyDiagnostics.now() else "")
                DailyBackupPreferences.recordError(context, code,
                    DailyBackupPreferences.read(context).nextRunMs, detail)
                retryOrFinish(context, manual, code)
            } finally {
                CirqaBleSessionGate.release(sessionToken)
            }
        }
    }

    /** Names the holder in BackupBusyDiagnostics of other waiters as "DailyBackupSession". */
    private class DailyBackupSession
    private val sessionToken = DailyBackupSession()

    private fun retryOrFinish(context: Context, manual: Boolean, code: String): Result {
        if (runAttemptCount < MAX_RETRIES && !isStopped) return Result.retry()
        if (!manual && code != "permission" && code != "folder") {
            DailyBackupScheduler.enqueueFollowingRun(context)
        }
        return Result.failure()
    }

    companion object { private const val MAX_RETRIES = 3 }
}

/** SAF primitives; only URIs recorded after successful archive validation are eligible for pruning. */
internal object DailyBackupFiles {
    internal val OPERATION_LOCK = Any()
    internal val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")

    fun create(context: Context, tree: Uri, name: String): Uri? {
        val root = rootDocumentUri(tree) ?: return null
        return DocumentsContract.createDocument(context.contentResolver, root, "application/zip", name)
    }

    fun validateArchive(context: Context, uri: Uri) {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("provider input stream unavailable")
        input.use { stream -> DatabaseBackup.prepareRestore(context, stream).use { } }
    }

    fun deletePending(context: Context): Boolean {
        val uri = DailyBackupPreferences.pendingUri(context) ?: return true
        val deleted = runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
            .getOrDefault(false)
        if (deleted || displayName(context, uri) == null) {
            DailyBackupPreferences.setPendingUri(context, null)
            return true
        }
        return false
    }

    /** Deletes only managed IDs and leaves failed deletions recorded for the next cleanup attempt. */
    fun prune(context: Context, tree: Uri, managed: Set<String>, keepCount: Int): Boolean {
        val existing = existingManagedUris(context, tree, managed).mapNotNull { raw ->
            val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return@mapNotNull null
            val name = displayName(context, uri) ?: return@mapNotNull null
            uri to name
        }.sortedBy { it.second }
        val remove = existing.take((existing.size - keepCount).coerceAtLeast(0))
        var allRemoved = true
        val retained = managed.toMutableSet()
        if (existing.size < managed.size) allRemoved = false
        for ((uri, _) in remove) {
            val removed = runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                .getOrDefault(false)
            if (removed) retained.remove(uri.toString()) else allRemoved = false
        }
        DailyBackupPreferences.setManagedUris(context, tree, retained)
        return allRemoved
    }

    fun existingManagedUris(context: Context, tree: Uri, managed: Set<String>): Set<String> = managed.filterTo(mutableSetOf()) { raw ->
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return@filterTo false
        isChildOfTree(context, tree, uri) && displayName(context, uri) != null
    }

    private fun isChildOfTree(context: Context, tree: Uri, uri: Uri): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val root = rootDocumentUri(tree) ?: return false
        return runCatching { DocumentsContract.isChildDocument(context.contentResolver, root, uri) }
            .getOrDefault(false)
    }

    internal fun displayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(
            documentUriForQuery(uri),
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }.getOrNull()

    /**
     * A SAF tree URI grants access to a directory, but is not itself a document URI
     * and cannot be queried on Android providers such as ExternalStorageProvider.
     * Convert tree roots to the corresponding document URI before querying metadata.
     */
    internal fun documentUriForQuery(uri: Uri): Uri = if (DocumentsContract.isTreeUri(uri)) {
        DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
    } else {
        uri
    }

    private fun rootDocumentUri(tree: Uri): Uri? = runCatching {
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    }.getOrNull()
}
