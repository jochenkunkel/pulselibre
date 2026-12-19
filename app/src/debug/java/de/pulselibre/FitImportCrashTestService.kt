package de.pulselibre

import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Build
import android.os.Process
import android.os.ResultReceiver
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Debug-only second process used to kill FIT import after its SQLite commit but before queue completion. */
class FitImportCrashTestService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val root = intent?.getStringExtra(EXTRA_ROOT)?.let(::File)
        val sha = intent?.getStringExtra(EXTRA_SHA)
        val receiver = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RECEIVER, ResultReceiver::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra<ResultReceiver>(EXTRA_RECEIVER)
        }
        if (root == null || sha == null || receiver == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        Thread({
            try {
                receiver.send(RESULT_STARTED, Bundle().apply { putInt(EXTRA_PID, Process.myPid()) })
                val originals = File(root, "verified_fit")
                val queue = FitImportQueue(originals, File(root, "fit_import_queue"))
                CirqaDatabase(isolatedContext(File(root, "database"))).use { database ->
                    queue.process(sha) { original ->
                        CirqaFitBackfill.importVerifiedFile(
                            original,
                            database,
                            deviceKey = "fit-process-crash-test",
                            onAfterSqliteCommit = {
                                val persisted = database.readableDatabase.rawQuery(
                                    "SELECT COUNT(*) FROM fit_active_generations WHERE source_sha256 = ?",
                                    arrayOf(sha)
                                ).use { it.moveToFirst() && it.getInt(0) == 1 }
                                check(persisted) { "SQLite commit callback fired without an active generation" }
                                receiver.send(RESULT_SQLITE_COMMITTED, Bundle().apply {
                                    putInt(EXTRA_PID, Process.myPid())
                                })
                                // The instrumentation process SIGKILLs this service process while the queue
                                // is still RUNNING. Reaching this barrier proves SQLite commit returned.
                                CountDownLatch(1).await(2, TimeUnit.MINUTES)
                            }
                        )
                    }
                }
                receiver.send(RESULT_FINISHED, Bundle())
            } catch (failure: Throwable) {
                receiver.send(RESULT_FAILED, Bundle().apply {
                    putString(EXTRA_FAILURE, failure.javaClass.name)
                })
            } finally {
                stopSelf(startId)
            }
        }, "fit-import-crash-test").start()
        return START_NOT_STICKY
    }

    private fun isolatedContext(root: File): Context {
        check(root.isDirectory || root.mkdirs())
        return object : ContextWrapper(this) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = root
            override fun getDatabasePath(name: String): File = File(root, name)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
                openOrCreateDatabase(name, mode, factory, null)

            override fun openOrCreateDatabase(
                name: String,
                mode: Int,
                factory: SQLiteDatabase.CursorFactory?,
                errorHandler: DatabaseErrorHandler?
            ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        }
    }

    companion object {
        const val EXTRA_ROOT = "fit_import_crash_root"
        const val EXTRA_SHA = "fit_import_crash_sha"
        const val EXTRA_RECEIVER = "fit_import_crash_receiver"
        const val EXTRA_PID = "fit_import_crash_pid"
        const val EXTRA_FAILURE = "fit_import_crash_failure"
        const val RESULT_STARTED = 1
        const val RESULT_SQLITE_COMMITTED = 2
        const val RESULT_FINISHED = 3
        const val RESULT_FAILED = 4
    }
}
